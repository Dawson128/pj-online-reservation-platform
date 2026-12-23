import { onScopeDispose, reactive } from 'vue'
import { ApiError, errorMessage, request } from '../../app/http'

/** Unknown writes retain their original serialized body and key in memory. Never auto-retry a decision. */
export function useRepairWrite<T>() {
  const state=reactive({ busy:false, unknown:false, error:'', code:'', status:0 })
  let pending:{ url:string; body:string; key:string }|undefined
  const controller=new AbortController()
  onScopeDispose(()=>{ controller.abort(); pending=undefined })
  async function send(url?:string, body?:object):Promise<T|undefined> {
    if(state.busy || controller.signal.aborted) return
    if(!state.unknown && url && body) pending={ url, body:JSON.stringify(body), key:crypto.randomUUID() }
    if(!pending) return
    state.busy=true; state.error=state.code=''; state.status=0
    try {
      const value=await request<T>(pending.url, { method:'POST', body:JSON.parse(pending.body), idempotencyKey:pending.key, signal:controller.signal })
      if(controller.signal.aborted) return
      if(!value || typeof value!=='object' || !('id' in value || 'record' in value)) throw new Error('尚不能核验提交结果')
      if('record' in value) {
        const result=value as { record?:{ id?:unknown }; operation?:{ id?:unknown; statusUrl?:unknown; status?:unknown } }
        if(typeof result.record?.id!=='string' || typeof result.operation?.id!=='string' || typeof result.operation.statusUrl!=='string' || typeof result.operation.status!=='string')
          throw new Error('缺少可查询的原操作，提交结果尚未确认')
      }
      pending=undefined; state.unknown=false; return value
    } catch(error) {
      if(controller.signal.aborted) return
      if(error instanceof ApiError) { state.status=error.status; state.code=error.code }
      state.unknown=state.status===0 || state.status>=500 || state.status===408
      state.error=error instanceof DOMException && ['AbortError','TimeoutError'].includes(error.name)?'请求超时，结果尚未确认，请用原键重试。':errorMessage(error)
      if(!state.unknown) pending=undefined
    } finally { state.busy=false }
  }
  return { state, send }
}
