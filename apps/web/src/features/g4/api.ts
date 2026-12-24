/**
 * G4 管理端的接口形状与展示规则。
 *
 * <p>这个文件只做三件事：把契约（`contracts/openapi/g4.yaml` +
 * `contracts/common/resource-types.yaml`）翻译成 TypeScript 类型、把契约里的
 * `Minute` / `Time` / `Version` 转成页面上能直接显示的中文，以及提供一个
 * 不自动重发写请求的读取/写入入口。
 *
 * <p><b>版本号一律按字符串处理</b>：契约 `Version` 是十进制字符串，
 * 超过 2^53 时 `number` 会静默丢精度，正好丢在"提交时比对版本"这件事上。
 * 因此这里不做 `Number(version)` 的便利转换，连排序比较都保持字符串。
 */

import { ref } from 'vue';
import { ApiError, request } from '../../app/http';
import { clearSession } from '../../app/session';

// ---------------------------------------------------------------------------
// 契约类型
// ---------------------------------------------------------------------------

export interface Page<T> {
  items: T[];
  page: number;
  pageSize: number;
  total: number;
  asOf: string;
}

export type RoomType = 'CLASSROOM' | 'LIBRARY' | 'OTHER';
export type SocketType = 'NONE' | 'FIXED' | 'RAIL';
export type ClaimState = 'ACTIVE' | 'RELEASED' | 'INVALIDATED' | 'REJECTED' | 'EXPIRED';
export type ResourceSourceType = 'PERSONAL' | 'WHOLE' | 'REPAIR' | 'ADMIN';
export type ImpactEffect = 'CANCELLED' | 'SHORTENED' | 'BLOCKED' | 'UNAFFECTED';

/** 周规则中的一段。`start`/`end` 是 `HH:mm`，`end` 可能是 `24:00`。 */
export interface WeeklyRule {
  weekday: number;
  start: string;
  end: string;
}

export interface DayInterval {
  start: string;
  end: string;
}

/** 例外日整体覆盖周规则；`intervals` 为空表示当日关闭。 */
export interface ExceptionDay {
  date: string;
  intervals: DayInterval[];
}

export interface Opening {
  version: string;
  weekly: WeeklyRule[];
  exceptions: ExceptionDay[];
}

export interface Room {
  id: string;
  version: string;
  createdAt: string;
  updatedAt: string;
  code: string;
  name: string;
  location: string;
  area: string;
  type: RoomType;
  capacity: number;
  schoolWide: boolean;
  deptId: string | null;
  enabled: boolean;
  opening: Opening;
  allowedActions: string[];
}

export interface Seat {
  id: string;
  version: string;
  createdAt: string;
  updatedAt: string;
  code: string;
  roomId: string;
  roomVersion: string;
  socketType: SocketType;
  enabled: boolean;
  /** 空数组在未传区间的查询里表示"未评估"，绝不代表可预约。 */
  reasons: string[];
  allowedActions: string[];
}

export interface ClaimRef {
  type: ResourceSourceType;
  id: string;
}

export interface ClaimHistory {
  eventId: string;
  state: ClaimState;
  effectiveAt: string;
  processedAt: string;
  reason: string;
  operationId: string;
  auditEventId: string | null;
  sourceVersion: string;
}

export interface Claim {
  id: string;
  version: string;
  createdAt: string;
  updatedAt: string;
  source: ClaimRef;
  roomId: string;
  seatId: string | null;
  start: string;
  end: string | null;
  state: ClaimState;
  effectiveAt: string;
  releasedAt: string | null;
  reason: string;
  releaseReason: string | null;
  sourceVersion: string;
  operationId: string;
  history: ClaimHistory[];
}

export interface ImpactItem {
  source: ClaimRef;
  roomId: string;
  seatId: string | null;
  effect: ImpactEffect;
  reason: string;
  effectiveAt: string | null;
}

export interface ImpactPreview {
  token: string;
  roomVersion: string;
  affectedCount: number;
  digest: string;
  expiresAt: string;
  impacts: Page<ImpactItem>;
}

// ---------------------------------------------------------------------------
// 展示规则
// ---------------------------------------------------------------------------

export const WEEKDAYS = ['周一', '周二', '周三', '周四', '周五', '周六', '周日'];

const ROOM_TYPE_TEXT: Record<RoomType, string> = {
  CLASSROOM: '教室',
  LIBRARY: '图书馆空间',
  OTHER: '其他空间',
};

const SOCKET_TEXT: Record<SocketType, string> = {
  NONE: '无插座',
  FIXED: '固定插座',
  RAIL: '移动导轨插座',
};

const CLAIM_STATE_TEXT: Record<ClaimState, string> = {
  ACTIVE: '生效中',
  RELEASED: '已释放',
  INVALIDATED: '已失效',
  REJECTED: '已拒绝',
  EXPIRED: '已过期',
};

const SOURCE_TEXT: Record<ResourceSourceType, string> = {
  PERSONAL: '个人预约',
  WHOLE: '整室审批',
  REPAIR: '维修封锁',
  ADMIN: '管理员停用',
};

const EFFECT_TEXT: Record<ImpactEffect, string> = {
  CANCELLED: '整条取消',
  SHORTENED: '缩短',
  BLOCKED: '不再可用',
  UNAFFECTED: '不受影响',
};

const MINUTE_PATTERN = /^(([01][0-9]|2[0-3]):[0-5][0-9]|24:00)$/;

export function roomTypeText(type: RoomType): string {
  return ROOM_TYPE_TEXT[type] ?? type;
}

export function socketText(socket: SocketType): string {
  return SOCKET_TEXT[socket] ?? socket;
}

export function claimStateText(state: ClaimState): string {
  return CLAIM_STATE_TEXT[state] ?? state;
}

export function sourceText(type: ResourceSourceType): string {
  return SOURCE_TEXT[type] ?? type;
}

export function effectText(effect: ImpactEffect): string {
  return EFFECT_TEXT[effect] ?? effect;
}

export function weekdayText(weekday: number): string {
  return WEEKDAYS[weekday - 1] ?? `第 ${weekday} 天`;
}

/** `HH:mm` 校验；`24:00` 只允许作为结束位（契约 Minute）。 */
export function isValidMinute(value: string): boolean {
  return MINUTE_PATTERN.test(value);
}

/** `HH:mm` → 分钟数，用于比较与排序；非法返回 `null`。 */
export function minuteOf(value: string): number | null {
  if (!isValidMinute(value)) return null;
  const [hour, minute] = value.split(':').map(Number) as [number, number];
  return hour * 60 + minute;
}

/**
 * 周规则按"同一时段的星期"合并，避免 7 行重复同样两段时间。
 *
 * <p>不能简单按 weekday 排序后逐行拼接：周一到周五 08:00–22:00 会被写成 5 行，
 * 管理员要自己比对 5 行才知道它们其实一样。
 */
export function weeklyGroups(opening: Opening): { days: string; period: string }[] {
  const byPeriod = new Map<string, number[]>();
  for (const rule of opening.weekly) {
    const period = `${rule.start}–${rule.end}`;
    const days = byPeriod.get(period) ?? [];
    days.push(rule.weekday);
    byPeriod.set(period, days);
  }
  return [...byPeriod.entries()]
    .map(([period, weekdays]) => {
      const sorted = [...weekdays].sort((a, b) => a - b);
      return { days: compressWeekdays(sorted), period, order: sorted[0] ?? 0 };
    })
    .sort((a, b) => a.order - b.order || a.period.localeCompare(b.period))
    .map(({ days, period }) => ({ days, period }));
}

/** 连续星期压成区间：1,2,3,4,5 → 周一–周五；1,3 → 周一、周三。 */
function compressWeekdays(weekdays: number[]): string {
  const runs: number[][] = [];
  for (const day of weekdays) {
    const last = runs[runs.length - 1];
    if (last && last[last.length - 1] === day - 1) last.push(day);
    else runs.push([day]);
  }
  return runs
    .map(run => (run.length >= 3
      ? `${weekdayText(run[0]!)}–${weekdayText(run[run.length - 1]!)}`
      : run.map(weekdayText).join('、')))
    .join('、');
}

/** 一句话概括开放规则；空规则表示"从不开放"，不是"全天开放"。 */
export function openingSummary(opening: Opening): string {
  const groups = weeklyGroups(opening);
  if (!groups.length) {
    return opening.exceptions.length ? '周规则已清空，仅例外日开放' : '从不开放（未配置周规则）';
  }
  const weekly = groups.map(group => `${group.days} ${group.period}`).join('；');
  return opening.exceptions.length ? `${weekly}；另有 ${opening.exceptions.length} 天例外` : weekly;
}

/** 例外日一行文案；空区间是"整日关闭"。 */
export function exceptionText(day: ExceptionDay): string {
  if (!day.intervals.length) return `${day.date} 整日关闭`;
  return `${day.date} ${day.intervals.map(interval => `${interval.start}–${interval.end}`).join('、')}`;
}

/** 台账区间文案；`end` 为 null 表示"直到显式解除"。 */
export function claimPeriod(start: string, end: string | null): string {
  const from = shortDateTime(start);
  return end ? `${from} → ${shortDateTime(end)}` : `${from} 起，无固定结束`;
}

function shortDateTime(value: string): string {
  return new Intl.DateTimeFormat('zh-CN', {
    timeZone: 'Asia/Shanghai',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    hour12: false,
  }).format(new Date(value));
}

export function shortId(id: string): string {
  return id.length > 8 ? id.slice(0, 8) : id;
}

// ---------------------------------------------------------------------------
// 时间输入
// ---------------------------------------------------------------------------

/**
 * `datetime-local` 的值（`YYYY-MM-DDTHH:mm`）按北京时间解释成 RFC3339。
 *
 * <p>不能直接 `new Date(value).toISOString()`：那会按浏览器本地时区解释，
 * 而本系统所有区间都按 Asia/Shanghai 判定，换一台时区不同的机器就会整体偏移。
 */
export function beijingInstant(localValue: string): string | null {
  const match = /^(\d{4}-\d{2}-\d{2})T(\d{2}:\d{2})(?::(\d{2}))?$/.exec(localValue);
  if (!match) return null;
  const [, date, hm, seconds] = match as unknown as [string, string, string, string | undefined];
  return `${date}T${hm}:${seconds ?? '00'}.000+08:00`;
}

/** `datetime-local` 初值，取北京时间的整点。 */
export function beijingLocalInput(at: Date): string {
  const parts = new Intl.DateTimeFormat('en-CA', {
    timeZone: 'Asia/Shanghai',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    hourCycle: 'h23',
  }).formatToParts(at);
  const pick = (type: string) => parts.find(part => part.type === type)?.value ?? '00';
  return `${pick('year')}-${pick('month')}-${pick('day')}T${pick('hour')}:${pick('minute')}`;
}

/** 追溯默认窗口：今天 00:00 起 7 天，覆盖学生最多提前 14 天的申请周期内的近期记录。 */
export function defaultTraceWindow(now = new Date()): { start: string; end: string } {
  const start = new Date(now);
  start.setHours(0, 0, 0, 0);
  const end = new Date(start);
  end.setDate(end.getDate() + 7);
  return { start: beijingLocalInput(start), end: beijingLocalInput(end) };
}

// ---------------------------------------------------------------------------
// 查询串
// ---------------------------------------------------------------------------

/** 空字符串与 undefined 不写入查询串：`enabled=` 会被服务端判成非法布尔。 */
export function queryPath(path: string, params: Record<string, string | number | boolean | undefined>): string {
  const query = new URLSearchParams();
  for (const [name, value] of Object.entries(params)) {
    if (value === undefined || value === '') continue;
    query.set(name, String(value));
  }
  const text = query.toString();
  return text ? `${path}?${text}` : path;
}

// ---------------------------------------------------------------------------
// 房间表单
// ---------------------------------------------------------------------------

export interface RoomForm {
  code: string;
  name: string;
  location: string;
  area: string;
  type: RoomType;
  capacity: string;
  schoolWide: boolean;
  deptId: string;
}

export function emptyRoomForm(): RoomForm {
  return { code: '', name: '', location: '', area: '', type: 'CLASSROOM', capacity: '40', schoolWide: true, deptId: '' };
}

const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

/** 客户端只做"提交前就一定能判错"的检查；服务端仍是最终判定。 */
export function roomFormErrors(form: RoomForm): Record<string, string> {
  const errors: Record<string, string> = {};
  const required: [keyof RoomForm, string, number][] = [
    ['code', '房间编号', 40],
    ['name', '房间名称', 100],
    ['location', '所在位置', 200],
    ['area', '所属区域', 100],
  ];
  for (const [field, label, max] of required) {
    const value = String(form[field]).trim();
    if (!value) errors[field] = `请填写${label}`;
    else if (value.length > max) errors[field] = `${label}不能超过 ${max} 个字符`;
  }
  const capacity = Number(form.capacity);
  if (!/^[0-9]+$/.test(form.capacity.trim()) || !Number.isInteger(capacity) || capacity < 1 || capacity > 10000) {
    errors.capacity = '容量必须是 1–10000 的整数';
  }
  if (form.schoolWide !== (form.deptId.trim() === '')) {
    errors.deptId = form.schoolWide ? '全校开放的房间不填归属院系' : '院系专属房间必须填写院系 ID';
  } else if (!form.schoolWide && !UUID_PATTERN.test(form.deptId.trim().toLowerCase())) {
    errors.deptId = '院系 ID 应为 36 位 UUID';
  }
  return errors;
}

export interface CreateRoomBody {
  code: string;
  name: string;
  location: string;
  area: string;
  type: RoomType;
  capacity: number;
  schoolWide: boolean;
  deptId: string | null;
}

export function roomFormBody(form: RoomForm): CreateRoomBody {
  return {
    code: form.code.trim(),
    name: form.name.trim(),
    location: form.location.trim(),
    area: form.area.trim(),
    type: form.type,
    capacity: Number(form.capacity.trim()),
    schoolWide: form.schoolWide,
    deptId: form.schoolWide ? null : form.deptId.trim().toLowerCase(),
  };
}

export interface SeatCreateBody {
  code: string;
  socketType: SocketType;
  expectedVersion: string;
}

/** 新增座位的提交正文（G4-P09）。expectedVersion 是**房间**版本，保持字符串传输。 */
export function seatCreateBody(code: string, socketType: SocketType, roomVersion: string): SeatCreateBody {
  return { code: code.trim(), socketType, expectedVersion: roomVersion };
}

/** 新增座位的前端校验；服务端仍会校验编号唯一与房间版本。 */
export function seatCodeError(code: string): string | null {
  const value = code.trim();
  if (!value) return '请填写座位编号';
  if (Array.from(value).length > 40) return '座位编号不能超过 40 个字符';
  return null;
}

/** 管理员停用的预览正文（G4-P06 的 `RESTRICT`）。start 是北京时间即时值。 */
export function restrictChange(seatId: string | null, start: string, end: string | null, reason: string) {
  return { kind: 'RESTRICT' as const, seatId, start, end, reason };
}

// ---------------------------------------------------------------------------
// 请求入口
// ---------------------------------------------------------------------------

/**
 * 读取 + 写入的最小封装。
 *
 * <p>写入遇到"结果未知"（超时、502/503/504）时保留同一个幂等键，
 * 重试才是重放原操作而不是发起第二次创建。这里不做自动重试：页面必须让操作者
 * 看到"结果待确认"，否则会出现"看起来失败、其实已经成功"的第二次停用。
 */
export function useAdmin() {
  let pending: { path: string; body: object; key: string } | undefined;
  let state: 'idle' | 'busy' = 'idle';
  const error = ref<unknown>(null);
  const busy = ref(false);
  const uncertain = ref(false);

  function reset(): void {
    pending = undefined;
    error.value = null;
    uncertain.value = false;
  }

  async function read<T>(path: string): Promise<T> {
    try {
      return await request<T>(path);
    } catch (failure) {
      if (failure instanceof ApiError && failure.status === 401) clearSession();
      throw failure;
    }
  }

  /** 逐页读全量目录；超过 100 页仍未取完说明数据异常，宁可报错也不返回半份名单。 */
  async function all<T>(path: string, params: Record<string, string | number | undefined> = {}): Promise<T[]> {
    const items: T[] = [];
    for (let page = 1; page <= 100; page++) {
      const data = await read<Page<T>>(queryPath(path, { ...params, page, pageSize: 100 }));
      items.push(...data.items);
      if (items.length >= data.total) return items;
      if (!data.items.length) throw new Error('目录读取不完整，请刷新后重试。');
    }
    throw new Error('目录超过可读取范围，请缩小筛选条件。');
  }

  async function write<T>(path: string, body: object): Promise<T | undefined> {
    if (state === 'busy') return undefined;
    state = 'busy';
    busy.value = true;
    error.value = null;
    if (!pending) pending = { path, body: JSON.parse(JSON.stringify(body)) as object, key: crypto.randomUUID() };
    const intent = pending;
    try {
      const data = await request<T>(intent.path, {
        method: 'POST',
        body: intent.body,
        idempotencyKey: intent.key,
      });
      reset();
      return data;
    } catch (failure) {
      if (failure instanceof ApiError && (failure.status === 0 || [502, 503, 504].includes(failure.status))) {
        uncertain.value = true;
      } else {
        pending = undefined;
        uncertain.value = false;
      }
      error.value = failure;
      if (failure instanceof ApiError && failure.status === 401) clearSession();
      return undefined;
    } finally {
      state = 'idle';
      busy.value = false;
    }
  }

  return { error, busy, uncertain, reset, read, all, write };
}
