import type { Page } from '../../shared/ui/model'
export type { Page }
export const statuses: Record<string,string> = {
  SUBMITTED:'已提交', ASSIGNED:'已派单', STARTING:'开始处理中', REPAIRING:'维修中',
  PENDING_ACCEPTANCE:'待验收', ACCEPTING:'验收处理中', ACCEPTED:'已验收', CANCELLED:'已取消', CLOSED:'已关闭'
}
export const categories: Record<string,string> = { FACILITY:'设施', ELECTRICITY:'电力', ENVIRONMENT:'环境', OTHER:'其他' }
export const phases: Record<string,string> = { NONE:'—', STARTING:'正在确认维修封锁', ACCEPTING:'正在确认解除封锁', VERIFYING:'正在核验资源' }
export interface WorkOrder {
  id:string; version:string; createdAt:string; updatedAt:string; reporterId:string; roomId:string; roomCode:string; roomName:string
  seatId:string|null; seatCode:string|null; category:string; description:string; contact:{name:string;value:string}
  status:string; processingPhase:string; assigneeId:string|null; firstRepairStartedAt:string|null; acceptedAt:string|null
  sourceVersion:string; currentOperationId:string|null; allowedActions:string[]
  claim:{state:string; claimId:string|null; effectiveApprovedAt:string|null; effectiveAt:string|null; checkedAt:string|null; verified:boolean; reason:string|null; sourceVersion:string|null}
  escalations:{type:string; dueAt:string; recordedAt:string; eventId:string}[]
  evaluation:{score:number; comment:string; evaluatedAt:string; reporterId:string}|null
}
export interface Pending { record: WorkOrder; operation: { id:string; status:string; statusUrl:string } }
export interface History { id:string; actorId:string|null; actorKind:string; action:string; fromStatus:string|null; toStatus:string; effectiveAt:string; processedAt:string; reason:string|null; operationId:string|null }
export interface Room { id:string; code:string; name:string; location:string; area:string }
export interface Seat { id:string; code:string; roomId:string; enabled:boolean }
export interface Candidate { userId:string; displayName:string; qualificationSummary:string }
export function endpoint(path:string, query:Record<string,string|number|undefined>={}) {
  const params=new URLSearchParams()
  for(const [key,value] of Object.entries(query)) if(value!==undefined && String(value)!=='') params.set(key, String(value))
  return '/api/m3/'+path+(params.size?'?'+params:'')
}
export function frozen(order:WorkOrder) { return order.processingPhase!=='NONE' || order.status==='STARTING' || order.status==='ACCEPTING' }
export function verifiedRepair(order:WorkOrder) {
  return order.status==='REPAIRING' || order.status==='PENDING_ACCEPTANCE'
    ? order.claim.verified && order.claim.state==='ACTIVE' : true
}
