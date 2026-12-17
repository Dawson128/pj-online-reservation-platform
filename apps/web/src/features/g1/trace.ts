import type { Reservation } from './model'
import { period, stamp } from './format'
import { path } from '../../shared/ui/requests'

export type Source = { type: string; id: string }
export type TraceTarget = Pick<Reservation, 'roomId'|'start'|'end'> & Partial<Pick<Reservation, 'id'|'seatId'>>
export type Claim = {
  id: string; roomId: string; seatId: string | null; source: Source; state: string
  start: string; end: string | null; effectiveAt: string; releasedAt: string | null; reason: string; releaseReason: string | null
}
export type Change = { eventId: string; state: string; reason: string; effectiveAt: string; processedAt: string }
export const sourceNames: Record<string,string> = { REPAIR: '维修', WHOLE: '整室预约', ADMIN: '管理限制', PERSONAL: '个人预约' }
export const claimStates: Record<string,string> = { ACTIVE: '已建立', RELEASED: '已解除', INVALIDATED: '已失效', REJECTED: '已拒绝', EXPIRED: '已到期' }

export function planText({start, end}: Pick<Claim, 'start'|'end'>) {
  return stamp(start) + ' 至 ' + (end ? stamp(end) : '未指定结束时间')
}
export function dayTarget(roomId: string, date: string): TraceTarget {
  return { roomId, ...period(date, 0, 24) }
}
export function claimsUrl(target: TraceTarget, page: number, sourceType: string) {
  // A seat-only search can omit a room-wide maintenance claim.
  return path('admin/rooms/' + target.roomId + '/claims', { start: target.start, end: target.end, page, sourceType })
}
export function relevant(target: TraceTarget, claim: Pick<Claim,'roomId'|'seatId'|'source'>) {
  if (target.roomId !== claim.roomId) return false
  if (target.seatId && claim.seatId && target.seatId !== claim.seatId) return false
  return !target.id || claim.source.type !== 'PERSONAL' || claim.source.id === target.id
}
