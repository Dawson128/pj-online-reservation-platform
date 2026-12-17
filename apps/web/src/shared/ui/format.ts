export const hour = 3600000
export const day = 24 * hour
// The contract uses modern UTC+08 dates. Never infer the offset from the browser.
export function beijing(ms = Date.now()) {
  return new Date(ms + 8 * hour).toISOString().slice(0, 19)
}
export function dateOf(ms = Date.now()) { return beijing(ms).slice(0, 10) }
export function stamp(time: string | null) {
  return time ? beijing(Date.parse(time)).replace('T', ' ') : '—'
}
export function period(date: string, startHour: number, hours: number) {
  const start = Date.parse(date + 'T00:00:00+08:00') + startHour * hour
  return { start: beijing(start) + '.000+08:00', end: beijing(start + hours * hour) + '.000+08:00' }
}
export function validRange(first: string, last: string) {
  const delta = Date.parse(last) - Date.parse(first)
  return delta >= 0 && delta < 31 * day
}
export function validText(value: string) {
  const length = Array.from(value.trim()).length
  return length >= 1 && length <= 1000
}
export const uuidPattern = '[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}'
export const isId = (id: string) => new RegExp('^' + uuidPattern + '$').test(id)
