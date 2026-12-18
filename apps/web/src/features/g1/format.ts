import type { Opening, Period, Reservation, Rules } from './model'

import { beijing, dateOf, stamp, hour, day } from '../../shared/ui/format'
export * from '../../shared/ui/format'
export function checkinOpensAt({ start, ruleSnapshot }: Pick<Reservation, 'start' | 'ruleSnapshot'>) {
  return Date.parse(start) - ruleSnapshot.earlyMinutes * 60000
}
export function span({ start, end }: Period) {
  const a = stamp(start), b = stamp(end)
  return a.slice(0, 16) + ' 至 ' + b.slice(a.slice(0, 10) === b.slice(0, 10) ? 11 : 0, 16)
}
export function initialTime(now = Date.now()) {
  const next = (Math.floor(now / hour) + 1) * hour
  return { date: dateOf(next), startHour: Number(beijing(next).slice(11, 13)), hours: 1 }
}
export function periodError(window: Period, rules: Rules, now: number) {
  const start = Date.parse(window.start), end = Date.parse(window.end)
  if (!Number.isFinite(start + end) || start % hour || end % hour) return '请选择有效日期和整点时段。'
  if (start <= now) return '开始时间必须晚于当前时间。'
  if (start > now + day * rules.advanceDays) return '开始时间最多提前 ' + rules.advanceDays + ' 天。'
  if (end <= start || end - start > hour * rules.maxHours) return '单次预约须为 1 至 ' + rules.maxHours + ' 小时。'
  return ''
}
export function openHours(opening: Opening, date: string) {
  const weekday = new Date(date).getUTCDay() || 7
  const intervals = opening.exceptions.find(e => e.date === date)?.intervals
    ?? opening.weekly.filter(i => i.weekday === weekday)
  return intervals.map(i => i.start + '–' + i.end).join('、') || '全天关闭'
}
export function canAct(r: Pick<Reservation, 'status'|'ownerId'|'allowedActions'>,
  action: 'reservation:checkin'|'reservation:cancel', actor: string | undefined, granted: boolean) {
  return r.ownerId === actor && granted && r.status === 'RESERVED' && r.allowedActions?.includes(action) === true
}
export function rateText(rate: number | null) {
  return rate == null ? '不适用' : Number((rate * 100).toFixed(2)) + '%'
}
