import type { Page } from '../../shared/ui/model'
export type { Page }
export const statuses: Record<string,string> = {PENDING_L1:'待一级审批',PENDING_L2:'待二级审批',ACQUIRING:'正在确认占用',APPROVED:'已批准',REJECTED:'已驳回',RESOURCE_CONFLICT:'资源冲突',WITHDRAWING:'正在撤销',WITHDRAWN:'已撤销',TERMINATING:'正在终止',TERMINATED:'已终止',EXPIRED:'已过期',CANCELLED_SYSTEM:'维护取消',FINISHING:'正在结束',FINISHED:'已结束'}
export const claimStates:Record<string,string>={ACTIVE:'占用记录有效',RELEASED:'已释放',INVALIDATED:'维护失效',REJECTED:'资源裁决未通过',EXPIRED:'已过期',ABSENT:'尚无占用'}
export const phases:Record<string,string>={NONE:'—',ACQUIRING:'正在确认占用',VERIFYING:'正在核验资源',RELEASING:'正在释放占用'}
export interface Application {
  id:string;version:string;createdAt:string;updatedAt:string;applicantId:string;roomId:string;roomCode:string;roomName:string
  start:string;end:string;purpose:string;attendeeCount:number;contact:{name:string;value:string};deadline:string;configVersion:string
  status:string;processingPhase:string;sourceVersion:string;reason:string|null;currentOperationId:string|null;allowedActions:string[]
  decisions:{level:number;decision:string;actorId:string;reason:string;decidedAt:string}[]
  claim:{state:string;claimId:string|null;effectiveApprovedAt:string|null;effectiveAt:string|null;checkedAt:string|null;verified:boolean;reason:string|null;sourceVersion:string|null}
}
export interface Pending {record:Application;operation:Operation}
export interface History {id:string;actorId:string|null;actorKind:string;action:string;fromStatus:string|null;toStatus:string;effectiveAt:string;processedAt:string;reason:string|null;operationId:string|null}
export interface Operation {id:string;version:string;status:string;statusUrl:string;phase:string;needsAttention:boolean;attemptCount:number;nextRetryAt:string|null;error:{message:string}|null;allowedActions:string[]}
export interface Room {id:string;version:string;code:string;name:string;location:string;area:string;capacity:number;enabled:boolean}
export interface Rules {configVersion:string;effectiveAt:string;asOf:string;rules:{advanceDays:number;minHours:1;maxHours:8;minAdvanceMinutes:60;approvalHours:24;approvalLevels:2}}
export function endpoint(path:string,query:Record<string,string|number|undefined>={}){const params=new URLSearchParams();for(const [key,value] of Object.entries(query))if(value!==undefined&&String(value)!=='')params.set(key,String(value));return '/api/m2/'+path+(params.size?'?'+params:'')}
export function verifiedApproval(app:Application){return app.status==='APPROVED'&&app.processingPhase==='NONE'&&app.claim.verified&&app.claim.state==='ACTIVE'&&app.claim.sourceVersion===app.sourceVersion&&!!app.claim.effectiveApprovedAt&&Date.parse(app.claim.effectiveApprovedAt)<Date.parse(app.deadline)}
