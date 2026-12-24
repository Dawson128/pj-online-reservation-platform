<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue';
import { ApiError, request } from '../../../app/http';
import { hasAction } from '../../../app/session';
import { displayTime } from '../../../app/types';
import ErrorNotice from '../../../shared/ui/ErrorNotice.vue';
import G4Dialog from '../components/G4Dialog.vue';
import OpeningTable from '../components/OpeningTable.vue';
import {
  beijingInstant,
  beijingLocalInput,
  emptyRoomForm,
  effectText,
  queryPath,
  restrictChange,
  roomFormBody,
  roomFormErrors,
  roomTypeText,
  seatCodeError,
  seatCreateBody,
  shortId,
  socketText,
  sourceText,
  useAdmin,
} from '../api';
import type { ImpactItem, ImpactPreview, Page, Room, RoomForm, Seat, SocketType } from '../api';
import '../g4.css';

const admin = useAdmin();
const { error, busy, uncertain, reset } = admin;

/** 管理动作按当前主体的授权求值；后端每次仍独立校验，这里只决定"能不能看到入口"。 */
const allowed = computed(() => hasAction('room:manage'));

// ---------------------------------------------------------------------------
// 房间列表
// ---------------------------------------------------------------------------

const filters = reactive({ keyword: '', enabled: '', type: '' });
let applied = { ...filters };
const rooms = ref<Room[]>([]);
const total = ref(0);
const page = ref(1);
const pageSize = 20;
const pages = computed(() => Math.max(1, Math.ceil(total.value / pageSize)));
const loading = ref(true);
const notice = ref('');

let listGeneration = 0;
async function load(next = page.value): Promise<void> {
  const generation = ++listGeneration;
  loading.value = true;
  rooms.value = [];
  error.value = null;
  try {
    const data = await admin.read<Page<Room>>(queryPath('/api/m1/admin/rooms', {
      keyword: applied.keyword,
      enabled: applied.enabled,
      type: applied.type,
      page: next,
      pageSize,
    }));
    if (generation !== listGeneration) return;
    // 页越界时服务端返回空 items 但保留 total：往回收一页，而不是显示空列表
    const lastPage = Math.max(1, Math.ceil(data.total / pageSize));
    if (data.page > lastPage) {
      await load(lastPage);
      return;
    }
    rooms.value = data.items;
    page.value = data.page;
    total.value = data.total;
  } catch {
    /* 读取失败由 ErrorNotice 呈现，列表保持空态而不是旧数据 */
  } finally {
    if (generation === listGeneration) loading.value = false;
  }
}

function search(): void {
  applied = { ...filters, keyword: filters.keyword.trim() };
  void load(1);
}

function clearFilters(): void {
  Object.assign(filters, { keyword: '', enabled: '', type: '' });
  search();
}

// ---------------------------------------------------------------------------
// 详情（含座位）
// ---------------------------------------------------------------------------

const detailOpen = ref(false);
const detail = ref<Room | null>(null);
const detailLoading = ref(false);
const seats = ref<Seat[]>([]);
const seatTotal = ref(0);
const seatPage = ref(1);
const seatLoading = ref(false);
const seatFilter = reactive({ seatCode: '', enabled: '' });
const seatPageSize = 10;
const seatPages = computed(() => Math.max(1, Math.ceil(seatTotal.value / seatPageSize)));

async function openRoom(room: Room): Promise<void> {
  reset();
  detailOpen.value = true;
  detail.value = null;
  seats.value = [];
  seatTotal.value = 0;
  seatPage.value = 1;
  Object.assign(seatFilter, { seatCode: '', enabled: '' });
  detailLoading.value = true;
  try {
    detail.value = await admin.read<Room>(`/api/m1/admin/rooms/${room.id}`);
    await loadSeats(1);
  } catch {
    /* 错误已记录 */
  } finally {
    detailLoading.value = false;
  }
}

function closeDetail(): void {
  if (busy.value) return;
  detailOpen.value = false;
  detail.value = null;
  reset();
}

async function loadSeats(next = seatPage.value): Promise<void> {
  if (!detail.value) return;
  seatLoading.value = true;
  try {
    const data = await admin.read<Page<Seat>>(queryPath('/api/m1/admin/seats', {
      roomId: detail.value.id,
      seatCode: seatFilter.seatCode.trim(),
      enabled: seatFilter.enabled,
      page: next,
      pageSize: seatPageSize,
    }));
    seats.value = data.items;
    seatTotal.value = data.total;
    seatPage.value = data.page;
  } catch {
    /* 错误已记录 */
  } finally {
    seatLoading.value = false;
  }
}

// ---------------------------------------------------------------------------
// 新建房间
// ---------------------------------------------------------------------------

const createOpen = ref(false);
const form = reactive<RoomForm>(emptyRoomForm());
const formErrors = ref<Record<string, string>>({});

function openCreate(): void {
  reset();
  Object.assign(form, emptyRoomForm());
  formErrors.value = {};
  createOpen.value = true;
}

function closeCreate(): void {
  if (busy.value) return;
  createOpen.value = false;
  reset();
}

async function submitCreate(): Promise<void> {
  formErrors.value = roomFormErrors(form);
  if (Object.keys(formErrors.value).length) return;
  const created = await admin.write<Room>('/api/m1/admin/rooms', roomFormBody(form));
  if (!created) return;
  createOpen.value = false;
  notice.value = `房间 ${created.code} 已登记。新建房间默认不开放，需要配置开放规则后才可被预约。`;
  await load(1);
}

// ---------------------------------------------------------------------------
// 新增座位（G4-P09）
// ---------------------------------------------------------------------------

const seatOpen = ref(false);
const seatForm = reactive({ code: '', socketType: 'NONE' as SocketType });
const seatCodeMessage = ref('');

function openSeatCreate(): void {
  reset();
  Object.assign(seatForm, { code: '', socketType: 'NONE' });
  seatCodeMessage.value = '';
  seatOpen.value = true;
}

function closeSeatCreate(): void {
  if (busy.value) return;
  seatOpen.value = false;
  reset();
  // 版本冲突或重复编号都要看到最新状态才能继续，关闭时统一重读
  if (detail.value) void refreshRoom();
}

async function refreshRoom(): Promise<void> {
  if (!detail.value) return;
  try {
    detail.value = await admin.read<Room>(`/api/m1/admin/rooms/${detail.value.id}`);
    await loadSeats(1);
  } catch {
    /* 错误由 ErrorNotice 呈现 */
  }
}

async function submitSeatCreate(): Promise<void> {
  const message = seatCodeError(seatForm.code);
  seatCodeMessage.value = message ?? '';
  if (message || !detail.value) return;
  const created = await admin.write<Seat>(
    `/api/m1/admin/rooms/${detail.value.id}/seats`,
    seatCreateBody(seatForm.code, seatForm.socketType, detail.value.version),
  );
  if (!created) return;
  seatOpen.value = false;
  notice.value = `座位 ${created.code} 已登记，房间版本更新为 ${created.roomVersion}。新座位自动继承整间已有的整室占用与维修限制。`;
  await refreshRoom();
  reset();
}

const seatConflict = computed(() => {
  const failure = error.value;
  return failure instanceof ApiError && (failure.code === 'CONFLICT_WITH_VERSION' || failure.code === 'DUPLICATE_CODE');
});

// ---------------------------------------------------------------------------
// 影响评估（G4-P06，只读）
// ---------------------------------------------------------------------------

const impactOpen = ref(false);
const impactBusy = ref(false);
/** 影响评估需要房间的全部座位（详情里那页可能已被编号/状态筛选过）。 */
const impactSeats = ref<Seat[]>([]);
const impactError = ref<unknown>(null);
const impactResult = ref<ImpactPreview | null>(null);
const impactItems = ref<ImpactItem[]>([]);
const impactTotal = ref(0);
const impactPage = ref(1);
/** P06 首屏固定 100 条；翻页必须沿用同一页大小，否则第二页会与首屏重叠。 */
const impactPageSize = ref(100);
const impactForm = reactive({
  kind: 'ROOM' as 'ROOM' | 'SEAT',
  seatId: '',
  start: '',
  end: '',
  reason: '',
});

async function openImpact(): Promise<void> {
  impactError.value = null;
  impactResult.value = null;
  impactItems.value = [];
  impactTotal.value = 0;
  impactPage.value = 1;
  Object.assign(impactForm, {
    kind: 'ROOM',
    seatId: '',
    start: beijingLocalInput(new Date()),
    end: '',
    reason: '',
  });
  impactSeats.value = seats.value;
  impactOpen.value = true;
  if (detail.value) {
    try {
      impactSeats.value = await admin.all<Seat>('/api/m1/admin/seats', { roomId: detail.value.id });
    } catch {
      /* 目录读取失败时保留已加载的一页，选择器仍可用 */
    }
  }
}

function closeImpact(): void {
  if (impactBusy.value) return;
  impactOpen.value = false;
}

async function submitImpact(target = 1): Promise<void> {
  if (!detail.value || impactBusy.value) return;
  const start = beijingInstant(impactForm.start);
  const end = impactForm.end ? beijingInstant(impactForm.end) : null;
  impactError.value = null;
  if (!start) {
    impactError.value = new Error('请填写停用开始时间。');
    return;
  }
  if (impactForm.end && !end) {
    impactError.value = new Error('结束时间格式不正确。');
    return;
  }
  if (!impactForm.reason.trim()) {
    impactError.value = new Error('请填写停用原因，它会写入台账与通知。');
    return;
  }
  if (impactForm.kind === 'SEAT' && !impactForm.seatId) {
    impactError.value = new Error('请选择要停用的座位。');
    return;
  }
  impactBusy.value = true;
  try {
    if (!impactResult.value) {
      // P06 是只读语义：不带幂等键，也不产生 operationId
      const preview = await request<ImpactPreview>(`/api/m1/admin/rooms/${detail.value.id}/impact-preview`, {
        method: 'POST',
        body: {
          expectedVersion: detail.value.version,
          change: restrictChange(
            impactForm.kind === 'SEAT' ? impactForm.seatId : null,
            start,
            end,
            impactForm.reason.trim(),
          ),
        },
      });
      impactResult.value = preview;
      impactItems.value = preview.impacts.items;
      impactTotal.value = preview.impacts.total;
      impactPage.value = preview.impacts.page;
      impactPageSize.value = preview.impacts.pageSize;
    } else {
      const data = await request<Page<ImpactItem>>(queryPath(`/api/m1/admin/impact-previews/${impactResult.value.token}/items`, {
        page: target,
        pageSize: impactPageSize.value,
      }));
      impactItems.value = data.items;
      impactTotal.value = data.total;
      impactPage.value = data.page;
    }
  } catch (failure) {
    impactError.value = failure;
  } finally {
    impactBusy.value = false;
  }
}

// ---------------------------------------------------------------------------

const roomTypeOptions = [
  { value: 'CLASSROOM', label: '教室' },
  { value: 'LIBRARY', label: '图书馆空间' },
  { value: 'OTHER', label: '其他空间' },
];

function ownership(room: Room): string {
  return room.schoolWide ? '全校开放' : `院系 ${shortId(room.deptId ?? '')}`;
}

onMounted(() => {
  // 没有 room:manage 时不发必然 403 的列表请求，只呈现无权限说明
  if (allowed.value) void load(1);
});
</script>

<template>
  <section v-if="!allowed" class="surface g4-empty">
    <h2>没有房间管理权限</h2>
    <p>这里需要 <code>room:manage</code>（全校、院系或指定房间范围）。如需管理资源，请联系资源管理员授权。</p>
  </section>

  <template v-else>
    <section class="page-heading">
      <div>
        <p class="eyebrow">ROOMS &amp; SEATS</p>
        <h1>房间与座位</h1>
        <p>维护房间登记、开放规则与座位清单；停用前可先评估会影响哪些已批准占用。</p>
      </div>
      <div class="g4-actions">
        <button class="button button-secondary" type="button" :disabled="loading" @click="load()">刷新列表</button>
        <button class="button button-primary" type="button" @click="openCreate">登记房间</button>
      </div>
    </section>

    <div v-if="notice" class="notice notice-info" role="status">{{ notice }}</div>
    <ErrorNotice v-if="!detailOpen && !createOpen" :error="error" />

    <form class="g4-toolbar" aria-label="房间筛选" @submit.prevent="search">
      <div class="g4-field g4-field--grow">
        <label for="g4-room-keyword">搜索</label>
        <input id="g4-room-keyword" v-model="filters.keyword" placeholder="房间编号、名称或位置" autocomplete="off" />
      </div>
      <div class="g4-field">
        <label for="g4-room-enabled">状态</label>
        <select id="g4-room-enabled" v-model="filters.enabled">
          <option value="">全部（含停用）</option>
          <option value="true">启用</option>
          <option value="false">停用</option>
        </select>
      </div>
      <div class="g4-field">
        <label for="g4-room-type">类型</label>
        <select id="g4-room-type" v-model="filters.type">
          <option value="">全部类型</option>
          <option v-for="option in roomTypeOptions" :key="option.value" :value="option.value">{{ option.label }}</option>
        </select>
      </div>
      <div class="g4-actions">
        <button class="button button-primary" type="submit" :disabled="loading">查询</button>
        <button class="text-button" type="button" @click="clearFilters">重置</button>
      </div>
    </form>

    <section class="g4-panel" aria-label="房间列表" :aria-busy="loading">
      <div class="g4-panel-heading">
        <div>
          <h2>房间目录</h2>
          <p>{{ loading ? '正在读取房间…' : `共 ${total} 个房间（含停用）` }}</p>
        </div>
        <span class="g4-caption">停用即注销：历史保留，恢复不复活旧记录</span>
      </div>

      <div v-if="loading" class="g4-empty" role="status">正在读取房间…</div>
      <div v-else-if="!rooms.length" class="g4-empty">
        <h2>{{ error ? '暂时无法读取房间' : '没有匹配的房间' }}</h2>
        <p>{{ error ? '请稍后重试；错误编号见上方提示。' : '调整筛选条件，或先登记一个房间。' }}</p>
      </div>
      <table v-else class="g4-table">
        <caption class="g4-caption" style="text-align: left; padding: 0 18px 10px">房间列表</caption>
        <thead>
          <tr>
            <th scope="col">房间</th>
            <th scope="col">类型 / 容量</th>
            <th scope="col">归属</th>
            <th scope="col">开放规则</th>
            <th scope="col">状态</th>
            <th scope="col">最近更新</th>
            <th scope="col">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="room in rooms" :key="room.id">
            <td data-label="房间">
              <strong>{{ room.code }} · {{ room.name }}</strong>
              <span class="g4-subline">{{ room.location }} · {{ room.area }}</span>
            </td>
            <td data-label="类型 / 容量">{{ roomTypeText(room.type) }} · {{ room.capacity }} 人</td>
            <td data-label="归属">{{ ownership(room) }}</td>
            <td data-label="开放规则">
              <span v-if="!room.opening.weekly.length" class="g4-state g4-state--warn"><i></i>从不开放</span>
              <span v-else class="g4-caption">
                {{ room.opening.weekly.length }} 段周规则{{ room.opening.exceptions.length ? ` · ${room.opening.exceptions.length} 天例外` : '' }}
              </span>
            </td>
            <td data-label="状态">
              <span class="g4-state" :class="{ 'g4-state--muted': !room.enabled }"><i></i>{{ room.enabled ? '启用' : '停用' }}</span>
            </td>
            <td data-label="最近更新">{{ displayTime(room.updatedAt) }}</td>
            <td data-label="操作">
              <button class="text-button" type="button" @click="openRoom(room)">查看详情</button>
            </td>
          </tr>
        </tbody>
      </table>

      <div class="g4-pagination">
        <span>第 {{ page }} / {{ pages }} 页 · 每页 {{ pageSize }} 条</span>
        <div class="g4-actions">
          <button class="button button-secondary" type="button" :disabled="loading || page <= 1" @click="load(page - 1)">上一页</button>
          <button class="button button-secondary" type="button" :disabled="loading || page >= pages" @click="load(page + 1)">下一页</button>
        </div>
      </div>
    </section>

    <G4Dialog
      :open="createOpen"
      title="登记房间"
      description="新建房间默认不开放；开放规则需在建立后单独配置。"
      @close="closeCreate"
    >
      <ErrorNotice :error="error" />
      <p v-if="uncertain" class="notice notice-info" role="status">提交结果尚未确认。请重试本次操作，或关闭后刷新列表核实。</p>
      <form novalidate @submit.prevent="submitCreate">
        <div class="g4-form-grid">
          <div class="g4-field" :class="{ 'g4-field--error': formErrors.code }">
            <label for="g4-create-code">房间编号</label>
            <input id="g4-create-code" v-model="form.code" autocomplete="off" placeholder="例如 R302" />
            <span v-if="formErrors.code" class="g4-field-error">{{ formErrors.code }}</span>
          </div>
          <div class="g4-field" :class="{ 'g4-field--error': formErrors.name }">
            <label for="g4-create-name">房间名称</label>
            <input id="g4-create-name" v-model="form.name" autocomplete="off" placeholder="例如 302 自习室" />
            <span v-if="formErrors.name" class="g4-field-error">{{ formErrors.name }}</span>
          </div>
          <div class="g4-field" :class="{ 'g4-field--error': formErrors.location }">
            <label for="g4-create-location">所在位置</label>
            <input id="g4-create-location" v-model="form.location" autocomplete="off" placeholder="例如 三教 3 层" />
            <span v-if="formErrors.location" class="g4-field-error">{{ formErrors.location }}</span>
          </div>
          <div class="g4-field" :class="{ 'g4-field--error': formErrors.area }">
            <label for="g4-create-area">所属区域</label>
            <input id="g4-create-area" v-model="form.area" autocomplete="off" placeholder="例如 东区" />
            <span v-if="formErrors.area" class="g4-field-error">{{ formErrors.area }}</span>
          </div>
          <div class="g4-field">
            <label for="g4-create-type">类型</label>
            <select id="g4-create-type" v-model="form.type">
              <option v-for="option in roomTypeOptions" :key="option.value" :value="option.value">{{ option.label }}</option>
            </select>
          </div>
          <div class="g4-field" :class="{ 'g4-field--error': formErrors.capacity }">
            <label for="g4-create-capacity">整室容量</label>
            <input id="g4-create-capacity" v-model="form.capacity" inputmode="numeric" autocomplete="off" />
            <span v-if="formErrors.capacity" class="g4-field-error">{{ formErrors.capacity }}</span>
          </div>
          <div class="g4-field g4-field--full">
            <label for="g4-create-schoolwide">开放范围</label>
            <label class="g4-check">
              <input id="g4-create-schoolwide" v-model="form.schoolWide" type="checkbox" />
              全校开放（不归属具体院系）
            </label>
          </div>
          <div v-if="!form.schoolWide" class="g4-field g4-field--full" :class="{ 'g4-field--error': formErrors.deptId }">
            <label for="g4-create-dept">归属院系 ID</label>
            <input id="g4-create-dept" v-model="form.deptId" autocomplete="off" placeholder="36 位 UUID，由身份模块校验有效性" />
            <span v-if="formErrors.deptId" class="g4-field-error">{{ formErrors.deptId }}</span>
            <span v-else class="g4-caption">院系目录由 G5 维护；本页暂不做选择器，需填写院系 ID，服务端会校验。</span>
          </div>
        </div>
        <p class="g4-note">编号全局唯一且创建后不可修改；容量只用于整室申请的人数上限，不限制座位数。</p>
        <div class="g4-dialog-actions">
          <button class="button button-secondary" type="button" :disabled="busy" @click="closeCreate">取消</button>
          <button class="button button-primary" type="submit" :disabled="busy">
            {{ busy ? '正在提交…' : uncertain ? '重试本次登记' : '登记房间' }}
          </button>
        </div>
      </form>
    </G4Dialog>

    <G4Dialog
      :open="detailOpen"
      :title="detail ? `${detail.code} · ${detail.name}` : '房间详情'"
      :description="detail ? `${detail.location} · ${detail.area} · 版本 ${detail.version}` : '正在读取房间与座位…'"
      @close="closeDetail"
    >
      <ErrorNotice :error="error" />
      <div v-if="detailLoading" class="g4-empty" role="status">正在读取房间…</div>
      <template v-else-if="detail">
        <section class="g4-section">
          <h3>基本信息</h3>
          <dl class="g4-facts">
            <div><dt>类型</dt><dd>{{ roomTypeText(detail.type) }}</dd></div>
            <div><dt>整室容量</dt><dd>{{ detail.capacity }} 人</dd></div>
            <div><dt>归属</dt><dd>{{ ownership(detail) }}</dd></div>
            <div><dt>状态</dt><dd>{{ detail.enabled ? '启用' : '停用（历史保留）' }}</dd></div>
            <div><dt>登记时间</dt><dd>{{ displayTime(detail.createdAt) }}</dd></div>
            <div><dt>最近更新</dt><dd>{{ displayTime(detail.updatedAt) }}</dd></div>
          </dl>
          <p v-if="detail.allowedActions.length" class="g4-note">
            当前身份可执行：<span v-for="action in detail.allowedActions" :key="action" class="g4-chip">{{ action }}</span>
          </p>
        </section>

        <section class="g4-section">
          <h3>开放规则</h3>
          <OpeningTable :opening="detail.opening" />
        </section>

        <section class="g4-section">
          <div class="g4-actions" style="justify-content: space-between">
            <h3 style="margin: 0">座位（{{ seatTotal }}）</h3>
            <div class="g4-actions">
              <button class="button button-secondary" type="button" @click="openSeatCreate">新增座位</button>
              <button class="button button-secondary" type="button" @click="openImpact()">评估停用影响</button>
            </div>
          </div>
          <form class="g4-toolbar" style="margin: 12px 0 0; padding: 15px 16px" aria-label="座位筛选" @submit.prevent="loadSeats(1)">
            <div class="g4-field g4-field--grow">
              <label for="g4-seat-code">座位编号</label>
              <input id="g4-seat-code" v-model="seatFilter.seatCode" autocomplete="off" placeholder="例如 S302-01" />
            </div>
            <div class="g4-field">
              <label for="g4-seat-enabled">座位状态</label>
              <select id="g4-seat-enabled" v-model="seatFilter.enabled">
                <option value="">全部</option>
                <option value="true">启用</option>
                <option value="false">停用</option>
              </select>
            </div>
            <button class="button button-primary" type="submit" :disabled="seatLoading">筛选</button>
          </form>
          <div v-if="seatLoading" class="g4-empty" role="status">正在读取座位…</div>
          <div v-else-if="!seats.length" class="g4-empty">
            <p>该房间还没有登记座位；可点击上方“新增座位”登记第一个座位。</p>
          </div>
          <table v-else class="g4-table">
            <caption class="g4-caption" style="text-align: left; padding: 0 0 8px">座位清单（含停用与占用中的座位）</caption>
            <thead>
              <tr>
                <th scope="col">座位编号</th>
                <th scope="col">插座</th>
                <th scope="col">状态</th>
                <th scope="col">不可用原因</th>
                <th scope="col">最近更新</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="seat in seats" :key="seat.id">
                <td data-label="座位编号"><strong>{{ seat.code }}</strong><span class="g4-subline">{{ shortId(seat.id) }}</span></td>
                <td data-label="插座">{{ socketText(seat.socketType) }}</td>
                <td data-label="状态">
                  <span class="g4-state" :class="{ 'g4-state--muted': !seat.enabled }"><i></i>{{ seat.enabled ? '启用' : '停用' }}</span>
                </td>
                <td data-label="不可用原因">
                  <span v-if="!seat.reasons.length" class="g4-caption">未评估（未按区间查询）</span>
                  <span v-else>{{ seat.reasons.join('、') }}</span>
                </td>
                <td data-label="最近更新">{{ displayTime(seat.updatedAt) }}</td>
              </tr>
            </tbody>
          </table>
          <div v-if="seatTotal > seatPageSize" class="g4-pagination">
            <span>第 {{ seatPage }} / {{ seatPages }} 页</span>
            <div class="g4-actions">
              <button class="button button-secondary" type="button" :disabled="seatLoading || seatPage <= 1" @click="loadSeats(seatPage - 1)">上一页</button>
              <button class="button button-secondary" type="button" :disabled="seatLoading || seatPage >= seatPages" @click="loadSeats(seatPage + 1)">下一页</button>
            </div>
          </div>
        </section>

        <div class="g4-dialog-actions">
          <button class="button button-secondary" type="button" :disabled="busy" @click="closeDetail">关闭</button>
        </div>
      </template>
    </G4Dialog>

    <G4Dialog
      :open="seatOpen"
      title="新增座位"
      :description="detail ? `登记到 ${detail.code} · ${detail.name}；提交时以房间版本 ${detail.version} 校验` : '新增座位'"
      @close="closeSeatCreate"
    >
      <ErrorNotice :error="error" />
      <p v-if="uncertain" class="notice notice-info" role="status">提交结果尚未确认。请重试本次操作，或关闭后重新打开详情核实。</p>
      <p v-if="seatConflict" class="notice notice-info" role="status">
        房间可能已被他人改动（版本变化）或座位编号已存在。请关闭本窗口，页面会重新读取房间与座位后再提交。
      </p>
      <form novalidate @submit.prevent="submitSeatCreate">
        <div class="g4-form-grid">
          <div class="g4-field" :class="{ 'g4-field--error': seatCodeMessage }">
            <label for="g4-seat-create-code">座位编号</label>
            <input id="g4-seat-create-code" v-model="seatForm.code" autocomplete="off" placeholder="例如 S302-02" />
            <span v-if="seatCodeMessage" class="g4-field-error">{{ seatCodeMessage }}</span>
          </div>
          <div class="g4-field">
            <label for="g4-seat-create-socket">插座类型</label>
            <select id="g4-seat-create-socket" v-model="seatForm.socketType">
              <option value="NONE">无插座</option>
              <option value="FIXED">固定插座</option>
              <option value="RAIL">移动导轨插座</option>
            </select>
          </div>
        </div>
        <p class="g4-note">
          座位编号全局唯一；已产生历史的座位不能改编号或迁室。新增会递增房间版本，
          但不复制现有占用记录——整室占用与维修限制自动覆盖新座位。
        </p>
        <div class="g4-dialog-actions">
          <button class="button button-secondary" type="button" :disabled="busy" @click="closeSeatCreate">取消</button>
          <button class="button button-primary" type="submit" :disabled="busy || seatConflict">
            {{ busy ? '正在登记…' : uncertain ? '重试本次登记' : '登记座位' }}
          </button>
        </div>
      </form>
    </G4Dialog>

    <G4Dialog
      :open="impactOpen"
      title="停用影响评估"
      description="只评估会受影响的已批准占用，不修改任何记录；正式执行在停用流程中完成。"
      @close="closeImpact"
    >
      <ErrorNotice :error="impactError" />
      <div class="g4-form-grid">
        <div class="g4-field">
          <label for="g4-impact-kind">停用范围</label>
          <select id="g4-impact-kind" v-model="impactForm.kind" :disabled="Boolean(impactResult)">
            <option value="ROOM">整间停用</option>
            <option value="SEAT">单个座位</option>
          </select>
        </div>
        <div v-if="impactForm.kind === 'SEAT'" class="g4-field">
          <label for="g4-impact-seat">座位</label>
          <select id="g4-impact-seat" v-model="impactForm.seatId" :disabled="Boolean(impactResult)">
            <option value="">请选择座位</option>
            <option v-for="seat in impactSeats" :key="seat.id" :value="seat.id">{{ seat.code }}{{ seat.enabled ? '' : '（已停用）' }}</option>
          </select>
        </div>
        <div class="g4-field">
          <label for="g4-impact-start">开始时间（北京时间）</label>
          <input id="g4-impact-start" v-model="impactForm.start" type="datetime-local" :disabled="Boolean(impactResult)" />
        </div>
        <div class="g4-field">
          <label for="g4-impact-end">结束时间（可空表示持续到显式解除）</label>
          <input id="g4-impact-end" v-model="impactForm.end" type="datetime-local" :disabled="Boolean(impactResult)" />
        </div>
        <div class="g4-field g4-field--full">
          <label for="g4-impact-reason">停用原因</label>
          <input id="g4-impact-reason" v-model="impactForm.reason" maxlength="1000" autocomplete="off" placeholder="例如 空调检修，恢复后另行解除" :disabled="Boolean(impactResult)" />
        </div>
      </div>

      <div v-if="impactResult" class="g4-section">
        <h3>评估结果</h3>
        <dl class="g4-facts">
          <div><dt>受影响记录</dt><dd>{{ impactResult.affectedCount }} 条</dd></div>
          <div><dt>房间版本</dt><dd>{{ impactResult.roomVersion }}</dd></div>
          <div><dt>凭证有效期至</dt><dd>{{ displayTime(impactResult.expiresAt) }}</dd></div>
          <div><dt>变更摘要</dt><dd class="g4-mono">{{ impactResult.digest.slice(0, 16) }}…</dd></div>
        </dl>
        <p class="g4-note">评估只说明"会取消哪些时段"；具体是谁的预约属于另一道权限，本页不展示。</p>
        <div v-if="!impactTotal" class="g4-note">没有已批准占用落在该停用区间内。</div>
        <template v-else>
          <table class="g4-table">
            <thead>
              <tr>
                <th scope="col">来源</th>
                <th scope="col">座位</th>
                <th scope="col">影响</th>
                <th scope="col">原因</th>
                <th scope="col">生效时刻</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(item, index) in impactItems" :key="`${item.source.type}-${item.source.id}-${index}`">
                <td data-label="来源">{{ sourceText(item.source.type) }}<span class="g4-subline">{{ shortId(item.source.id) }}</span></td>
                <td data-label="座位">{{ item.seatId ? shortId(item.seatId) : '整间' }}</td>
                <td data-label="影响">{{ effectText(item.effect) }}</td>
                <td data-label="原因">{{ item.reason }}</td>
                <td data-label="生效时刻">{{ item.effectiveAt ? displayTime(item.effectiveAt) : '—' }}</td>
              </tr>
            </tbody>
          </table>
          <div v-if="impactTotal > impactItems.length || impactPage > 1" class="g4-pagination">
            <span>共 {{ impactTotal }} 条 · 第 {{ impactPage }} 页 · 每页 {{ impactPageSize }} 条</span>
            <div class="g4-actions">
              <button class="button button-secondary" type="button" :disabled="impactBusy || impactPage <= 1" @click="submitImpact(impactPage - 1)">上一页</button>
              <button class="button button-secondary" type="button" :disabled="impactBusy || impactPage * impactPageSize >= impactTotal" @click="submitImpact(impactPage + 1)">下一页</button>
            </div>
          </div>
        </template>
      </div>

      <div class="g4-dialog-actions">
        <button class="button button-secondary" type="button" :disabled="impactBusy" @click="closeImpact">关闭</button>
        <button v-if="!impactResult" class="button button-primary" type="button" :disabled="impactBusy" @click="submitImpact(1)">
          {{ impactBusy ? '正在评估…' : '生成评估' }}
        </button>
      </div>
    </G4Dialog>
  </template>
</template>
