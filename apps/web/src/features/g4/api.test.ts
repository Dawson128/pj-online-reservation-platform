import { describe, expect, it } from 'vitest';
import {
  beijingInstant,
  beijingLocalInput,
  claimPeriod,
  defaultTraceWindow,
  emptyRoomForm,
  exceptionText,
  minuteOf,
  openingSummary,
  queryPath,
  roomFormBody,
  roomFormErrors,
  seatCodeError,
  seatCreateBody,
  weeklyGroups,
} from './api';
import type { Opening, RoomForm } from './api';

function opening(weekly: Opening['weekly'], exceptions: Opening['exceptions'] = []): Opening {
  return { version: '1', weekly, exceptions };
}

describe('G4 开放规则展示', () => {
  it('把连续星期压成区间，避免五行重复同一时段', () => {
    const groups = weeklyGroups(opening([1, 2, 3, 4, 5].map(weekday => ({ weekday, start: '08:00', end: '22:00' }))));
    expect(groups).toEqual([{ days: '周一–周五', period: '08:00–22:00' }]);
  });

  it('不连续的星期用顿号分隔且保持先后顺序', () => {
    const groups = weeklyGroups(opening([
      { weekday: 7, start: '00:00', end: '24:00' },
      { weekday: 1, start: '08:00', end: '12:00' },
      { weekday: 3, start: '08:00', end: '12:00' },
    ]));
    expect(groups).toEqual([
      { days: '周一、周三', period: '08:00–12:00' },
      { days: '周日', period: '00:00–24:00' },
    ]);
  });

  it('空周规则表示从不开放，不是全天开放', () => {
    expect(openingSummary(opening([]))).toBe('从不开放（未配置周规则）');
    expect(openingSummary(opening([], [{ date: '2026-12-25', intervals: [] }])))
      .toBe('周规则已清空，仅例外日开放');
  });

  it('有例外日时在摘要里提示天数', () => {
    const summary = openingSummary(opening([{ weekday: 1, start: '08:00', end: '22:00' }], [
      { date: '2026-12-25', intervals: [] },
      { date: '2026-12-26', intervals: [{ start: '09:00', end: '12:00' }] },
    ]));
    expect(summary).toBe('周一 08:00–22:00；另有 2 天例外');
  });

  it('空区间的例外日就是整日关闭', () => {
    expect(exceptionText({ date: '2026-12-25', intervals: [] })).toBe('2026-12-25 整日关闭');
    expect(exceptionText({ date: '2026-12-26', intervals: [{ start: '09:00', end: '12:00' }] }))
      .toBe('2026-12-26 09:00–12:00');
  });

  it('只接受契约 Minute 的写法，24:00 也算合法', () => {
    expect(minuteOf('08:00')).toBe(480);
    expect(minuteOf('24:00')).toBe(1440);
    expect(minuteOf('8:00')).toBeNull();
    expect(minuteOf('24:01')).toBeNull();
    expect(minuteOf('')).toBeNull();
  });
});

describe('G4 台账文案', () => {
  it('无固定结束的占用明确说“无固定结束”', () => {
    expect(claimPeriod('2026-12-14T09:00:00.000+08:00', null)).toContain('无固定结束');
    expect(claimPeriod('2026-12-14T09:00:00.000+08:00', '2026-12-14T11:00:00.000+08:00'))
      .toContain('→');
  });
});

describe('G4 北京时间输入', () => {
  it('datetime-local 的值按 +08:00 解释，不受运行机器时区影响', () => {
    expect(beijingInstant('2026-12-14T09:00')).toBe('2026-12-14T09:00:00.000+08:00');
    expect(beijingInstant('2026-12-14T09:00:30')).toBe('2026-12-14T09:00:30.000+08:00');
    expect(beijingInstant('2026-12-14')).toBeNull();
    expect(beijingInstant('')).toBeNull();
  });

  it('回填值使用北京时间且午夜是 00:00', () => {
    // 2026-12-13T16:00Z 正好是北京时间 2026-12-14 00:00
    expect(beijingLocalInput(new Date('2026-12-13T16:00:00Z'))).toBe('2026-12-14T00:00');
    expect(beijingLocalInput(new Date('2026-12-14T01:05:00Z'))).toBe('2026-12-14T09:05');
  });

  it('默认窗口是今天 00:00 起七天', () => {
    const window = defaultTraceWindow(new Date('2026-12-14T01:05:00Z'));
    expect(window).toEqual({ start: '2026-12-14T00:00', end: '2026-12-21T00:00' });
  });
});

describe('G4 查询串与表单', () => {
  it('省略空值，避免服务端收到空布尔或空 UUID', () => {
    expect(queryPath('/api/m1/admin/rooms', { keyword: '', enabled: '', type: 'LIBRARY', page: 1 }))
      .toBe('/api/m1/admin/rooms?type=LIBRARY&page=1');
    expect(queryPath('/api/m1/admin/rooms', {})).toBe('/api/m1/admin/rooms');
  });

  it('必填、容量与归属范围都在提交前拦住', () => {
    const form: RoomForm = { ...emptyRoomForm(), code: ' ', name: '302', location: '三教', area: '东区', capacity: '0' };
    const errors = roomFormErrors(form);
    expect(errors.code).toContain('房间编号');
    expect(errors.capacity).toContain('1–10000');
    expect(roomFormErrors({ ...emptyRoomForm(), code: 'R1', name: 'n', location: 'l', area: 'a' })).toEqual({});
  });

  it('全校开放不得填院系，院系房间必须是 UUID', () => {
    const base = { ...emptyRoomForm(), code: 'R1', name: 'n', location: 'l', area: 'a' };
    expect(roomFormErrors({ ...base, schoolWide: true, deptId: '11111111-1111-4111-8111-111111111111' }).deptId)
      .toContain('不填归属院系');
    expect(roomFormErrors({ ...base, schoolWide: false, deptId: 'not-a-uuid' }).deptId).toContain('UUID');
    expect(roomFormErrors({ ...base, schoolWide: false, deptId: '11111111-1111-4111-8111-111111111111' })).toEqual({});
  });

  it('提交正文去掉首尾空白并按小写发送 UUID', () => {
    const body = roomFormBody({
      ...emptyRoomForm(),
      code: ' R302 ', name: ' 302 自习室 ', location: ' 三教 ', area: ' 东区 ',
      schoolWide: false, deptId: 'AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAAAAAA',
    });
    expect(body).toEqual({
      code: 'R302', name: '302 自习室', location: '三教', area: '东区',
      type: 'CLASSROOM', capacity: 40, schoolWide: false, deptId: 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',
    });
  });
});

describe('G4 新增座位', () => {
  it('提交正文以房间版本作为 expectedVersion，且保持字符串不转数字', () => {
    const body = seatCreateBody('  S302-02 ', 'RAIL', '9223372036854775807');
    expect(body).toEqual({ code: 'S302-02', socketType: 'RAIL', expectedVersion: '9223372036854775807' });
    expect(typeof body.expectedVersion).toBe('string');
  });

  it('座位编号必填且不超过 40 个字符', () => {
    expect(seatCodeError('   ')).toContain('请填写座位编号');
    expect(seatCodeError('x'.repeat(41))).toContain('40');
    expect(seatCodeError('S302-02')).toBeNull();
  });
});
