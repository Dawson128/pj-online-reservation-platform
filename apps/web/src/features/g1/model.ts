import type { Page } from '../../shared/ui/model'
export type { Page } from '../../shared/ui/model'
export { reasons } from '../../shared/ui/model'
export type Rules = { maxHours: number; advanceDays: number; earlyMinutes: number; lateMinutes: number }
export type RulesView = { configVersion: string; effectiveAt: string; asOf: string; rules: Rules }
export type Period = { start: string; end: string }
export type Opening = {
  weekly: (Period & { weekday: number })[]
  exceptions: { date: string; intervals: Period[] }[]
}
export type RoomResult = Period & {
  room: { id: string; code: string; name: string; location: string; area: string; schoolWide: boolean;
    deptId: string | null; enabled: boolean; opening: Opening }
  availableSeatCount: number; reasons: string[]
}
export const sockets = { FIXED: '固定插座', RAIL: '移动导轨插座', NONE: '无插座' }
export type SeatResult = Period & {
  seat: { id: string; code: string; roomId: string; socketType: keyof typeof sockets; allowedActions: string[] }
  roomName: string; available: true
}
export const statuses = {
  RESERVED: '已预约', CHECKED_IN: '已签到', COMPLETED: '已完成',
  CANCELLED_USER: '本人取消', CANCELLED_NO_SHOW: '未签到取消', CANCELLED_SYSTEM: '系统取消',
}
type Meta = { id: string; version: string; createdAt: string }
export type Reservation = Meta & Period & {
  ownerId: string; roomId: string; roomCode: string; roomName: string; seatId: string; seatCode: string
  status: keyof typeof statuses; checkinDeadline: string; checkedInAt: string | null
  cancelledAt: string | null; cancelReason: string | null; configVersion: string
  violationId: string | null; ruleSnapshot: Rules; allowedActions: string[]
}
export type DisplayCode = { roomId: string; date: string; code: string; validFrom: string; validUntil: string }
export function rebookLocation(record: Reservation) {
  return {
    name: 'g1-search', query: { seatId: record.seatId },
    state: { rebookSeatId: record.seatId, rebookOwnerId: record.ownerId,
      rebookRoomName: record.roomName, rebookSeatCode: record.seatCode },
  }
}
export type Evidence = { kind: 'RESERVATION' | 'CLAIM' | 'WORK_ORDER' | 'AUDIT'; id: string }
export const evidenceLabels = { RESERVATION: '预约', CLAIM: '占用', WORK_ORDER: '工单', AUDIT: '审计记录' }
export const violationStates = { ACTIVE: '有效', CORRECTED: '已冲正' }
export type Violation = Meta & {
  ownerId: string; reservationId: string; roomId: string; occurredAt: string; processedAt: string
  status: keyof typeof violationStates; reason: string; appealId: string | null
  correction: null | { correctedAt: string; reason: string; evidence: Evidence[] }
}
export const appealStates = { PENDING: '待审核', KEPT: '保留违约', CORRECTED: '已冲正' }
export type Appeal = Meta & {
  violation: Violation; reservation: Reservation; text: string; status: keyof typeof appealStates
  decisionReason: string | null; decidedAt: string | null; evidence: Evidence[]; allowedActions: string[]
}
export type StatisticRoom = { roomId: string; code: string; name: string; enabled: boolean }
export type StatisticRow = {
  date: string; roomId: string; reservationCount: number; checkedInCount: number
  activeViolationCount: number; correctedViolationCount: number; systemCancelledCount: number
  numeratorSeatMinutes: number; denominatorSeatMinutes: number; occupancyRate: number | null; futureReservationCount: number
}
export type Statistics = { asOf: string; rows: Page<StatisticRow>; definitionVersion: number }
export type StatisticBasisSlice = {
  seatId: string; from: string; to: string; open: boolean
  sourceType: 'PERSONAL' | 'WHOLE' | 'REPAIR' | 'ADMIN' | null; sourceId: string | null
  active: boolean; version: string; measuredFrom: string; measuredTo: string; checkinDeadlineApplied: boolean
}
export type StatisticBasis = {
  date: string; roomId: string; asOf: string; definitionVersion: number
  windowStart: string; windowEnd: string; measuredUntil: string
  openingIntervals: { from: string; to: string }[]; summary: StatisticRow; slices: Page<StatisticBasisSlice>
}
