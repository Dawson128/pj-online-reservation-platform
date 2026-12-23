import type { Page } from '../../shared/ui/model'
import { period } from '../../shared/ui/format'

export type Kind = 'mine'|'mail'|'m1'|'m2'|'m3'
export type Delivery = {
  id: string; version: string; source: {type:string; id:string}; eventId: string | null; createdAt: string
  roomId: string | null; status: string; ownerGroup?: string; allowedActions: string[]; needsAttention: boolean
  error: {message:string} | null; nextRetryAt: string | null; maskedEmail?: string; subject?: string
  lastDeliveryOutcome?: string; retryCount?: number; attemptCount?: number; category?: string
}
export type Attempts = { notification: Delivery; attempts: Page<{
  id:string; sequence:number; attemptedAt:string; finishedAt:string|null; outcome:string|null
  possibleDuplicate:boolean; error:{message:string}|null
}> }
export const mailStates = {QUEUED:'排队中', SENDING:'发送中', SENT:'已发送', FAILED:'失败', UNKNOWN:'结果未知', SKIPPED_SCOPE:'已跳过'}
export const operationStates = {PENDING:'待处理', RUNNING:'执行中', RETRY_WAIT:'等待重试', BLOCKED:'阻塞', SUCCEEDED:'已完成'}
export const labels: Record<string,string> = {...mailStates, ...operationStates, ACCEPTED:'邮件服务已接收'}
export function root(kind: Kind) {
  if (kind === 'mine') return '/api/m3/notifications'
  return kind === 'mail' ? '/api/m3/admin/notifications' : '/api/' + kind + '/admin/operations'
}
export function listUrl(kind: Kind, page: number, filter: {
  status:string; roomId:string; sourceId:string; start:string; end:string; attention:string; outcome:string
}) {
  const query = new URLSearchParams({ page: String(page) })
  if (filter.status) query.set('status', filter.status)
  if (kind !== 'mine') {
    if (filter.roomId) query.set('roomId', filter.roomId)
    if (filter.sourceId) query.set('sourceId', filter.sourceId)
    if (kind === 'm1') query.set('ownerGroup','G1')
    if (kind === 'm3') query.set('category','NOTIFICATION_ROUTE')
    if (kind === 'mail' && filter.outcome) query.set('lastDeliveryOutcome', filter.outcome)
    if (kind !== 'mail' && filter.attention) query.set('needsAttention', filter.attention)
    if (filter.start && filter.end) {
      query.set('createdFrom', period(filter.start,0,24).start)
      query.set('createdTo', period(filter.end,0,24).end)
    }
  }
  return root(kind) + '?' + query
}
export function retryAllowed(kind: Kind, item: Pick<Delivery,'allowedActions'|'status'|'ownerGroup'>, granted:(action:string)=>boolean) {
  const mail = granted('notification:read') && granted('notification:retry') && item.allowedActions.includes('notification:retry')
  if (kind === 'mine') return false
  if (kind === 'mail') return item.status === 'FAILED' && mail
  if (!['BLOCKED','RETRY_WAIT'].includes(item.status)) return false
  const recover = granted('operation:read') && granted('operation:recover') && item.allowedActions.includes('operation:recover')
  if (kind === 'm1') return item.ownerGroup === 'G1' && recover
  if (kind === 'm2') return ['G2','G5'].includes(item.ownerGroup ?? '') && recover
  return item.ownerGroup === 'G6' && (mail || recover)
}
