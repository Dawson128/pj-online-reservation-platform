import { describe, expect, it, vi } from 'vitest'
import { canAct, checkinOpensAt, dateOf, initialTime, openHours, period, periodError, rateText, span, validRange, validText } from './format'
import type { Reservation } from './model'

const now = Date.parse('2026-10-24T08:00:00+08:00')
const rules = { maxHours: 4, advanceDays: 7, earlyMinutes: 15, lateMinutes: 15 }
const record = {
  start: '2026-10-24T09:00:00+08:00', checkinDeadline: '2026-10-24T09:15:00+08:00',
  ownerId: 'owner', allowedActions: ['reservation:cancel', 'reservation:checkin'], status: 'RESERVED' as const,
}
describe('G1-UI 北京时间与可用性', () => {
  it('签到开放时间按预约快照计算，零点预约提前到前一天', () => {
    expect(checkinOpensAt({ ...record, ruleSnapshot: rules })).toBe(now + 45 * 60000)
    expect(checkinOpensAt({ start: '2026-10-25T00:00:00+08:00', ruleSnapshot: rules }))
      .toBe(Date.parse('2026-10-24T23:45:00+08:00'))
  })
  it('G1-UI-P01-01 当日关闭例外覆盖周六正常开放', () => {
    const opening = { weekly: [{weekday: 6, start: '08:00', end: '24:00'}], exceptions: [{date: '2026-10-24', intervals: []}] }
    expect(openHours(opening, '2026-10-24')).toBe('全天关闭')
    expect(openHours(opening, '2026-10-31')).toBe('08:00–24:00')
  })
  it('G1-UI-P02-01 跨日整点和显示区间', () => {
    const time = period('2026-10-24', 23, 2)
    expect(time).toEqual({start: '2026-10-24T23:00:00.000+08:00', end: '2026-10-25T01:00:00.000+08:00'})
    expect(span(time)).toBe('2026-10-24 23:00 至 2026-10-25 01:00')
    expect(initialTime(Date.parse('2026-10-24T15:01:00Z'))).toEqual({ date: '2026-10-25', startHour: 0, hours: 1 })
  })
  it.each([
    ['P03-01', '2026-10-24', 8, 1, '晚于当前'],
    ['P03-02', '2026-10-24', 9, 0, '1 至 4'],
    ['P03-03', '2026-10-24', 9, 4, ''],
    ['P03-04', '2026-10-31', 8, 1, ''],
    ['P03-05', '2026-10-31', 9, 1, '最多提前 7 天'],
    ['P03-06', '2026-10-24', 9, 5, '1 至 4'],
    ['P03-07', '2026-10-24', 9.5, 1, '整点'],
  ] as const)('G1-UI-%s 开始日期 %s %i 时，时长 %i', (_, date, start, hours, expected) => {
    const error = periodError(period(date, start, hours), rules, now)
    if (expected) expect(error).toContain(expected)
    else expect(error).toBe('')
  })
  it('G1-UI-P16-01 重新读取的配置替换旧限制，不自动改时长', () => {
    const selected = period('2026-10-24', 9, 4)
    expect(periodError(selected, {...rules, maxHours: 3}, now)).toContain('1 至 3')
    expect(selected.end).toBe('2026-10-24T13:00:00.000+08:00')
  })
  it.each([
    ['P05-01', 'other', true, 'RESERVED', record.allowedActions],
    ['P05-02', 'owner', false, 'RESERVED', record.allowedActions],
    ['P05-03', 'owner', true, 'CHECKED_IN', record.allowedActions],
    ['P05-04', 'owner', true, 'CANCELLED_SYSTEM', record.allowedActions],
    ['P05-05', 'owner', true, 'RESERVED', ['reservation:checkin']],
  ] as [string, string, boolean, Reservation['status'], string[]][])('G1-UI-%s %s 授权 %s 状态 %s 禁止取消', (_, actor, grant, status, actions) => {
    expect(canAct({ ...record, status, allowedActions: actions }, 'reservation:cancel', actor, grant)).toBe(false)
  })
  it.each([
    ['reservation:cancel', '08:55:00'],
    ['reservation:checkin', '09:10:00'],
  ] as const)('设备快十分钟时 %s 仍由服务端结果决定', (action, serverTime) => {
    const clientNow = Date.parse(`2026-10-24T${serverTime}+08:00`) + 600000
    const clock = vi.spyOn(Date, 'now').mockReturnValue(clientNow)
    try {
      expect(canAct({ ...record, allowedActions: [action] }, action, 'owner', true)).toBe(true)
      expect(canAct({ ...record, allowedActions: [] }, action, 'owner', true)).toBe(false)
    } finally {
      clock.mockRestore()
    }
  })
  it('G1-UI-P08-01 上海午夜轮换日期', () => {
    expect(dateOf(Date.parse('2026-10-24T15:59:59.999Z'))).toBe('2026-10-24')
    expect(dateOf(Date.parse('2026-10-24T16:00:00.000Z'))).toBe('2026-10-25')
  })
  it.each([['P10-01', '  ', false], ['P10-02', '字', true], ['P13-01', '𠮷'.repeat(1000), true],
    ['P14-01', '字'.repeat(1001), false]] as const)('G1-UI-%s 申诉和理由按 Unicode 码点校验', (_, value, expected) => {
    expect(validText(value)).toBe(expected)
  })
  it('G1-UI-P15-01 零分母与零占用区分，历史占用率按接口显示', () => {
    expect([null, 0, 0.5, 1, 1/3].map(rateText)).toEqual(['不适用', '0%', '50%', '100%', '33.33%'])
  })
  it('G1-UI-P17-01 含首尾 31 天，拒绝反向、32 天与缺失日期', () => {
    const first = '2026-12-16'
    expect(validRange(first, first)).toBe(true)
    expect(validRange(first, '2027-01-15')).toBe(true)
    expect(validRange(first, '2027-01-16')).toBe(false)
    expect(validRange(first, '2026-12-15')).toBe(false)
    expect(validRange(first, '')).toBe(false)
  })
})
