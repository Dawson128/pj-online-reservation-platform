export type Page<T> = { items: T[]; page: number; pageSize: number; total: number; asOf: string }
export const reasons: Record<string, string> = {
  ROOM_DISABLED: '空间停用', SEAT_DISABLED: '座位停用', DEPARTMENT_RESTRICTED: '院系限制',
  CLOSED_HOURS: '未开放', ADMIN_RESTRICTION: '管理限制', REPAIR_RESTRICTION: '维修中',
  WHOLE_OCCUPIED: '整室占用', PERSONAL_OCCUPIED: '个人占用',
}
