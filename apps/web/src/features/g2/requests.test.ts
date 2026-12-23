import { effectScope,type EffectScope } from 'vue'
import { afterEach,describe,expect,it,vi } from 'vitest'
import { useApprovalWrite } from './requests'
let scope:EffectScope
function writer(){scope=effectScope();return scope.run(()=>useApprovalWrite<{id:string}|{record:{id:string};operation:{id:string}} >())!}
const success=(data:object,status=200)=>new Response(JSON.stringify({data,traceId:'synthetic-trace'}),{status,headers:{'Content-Type':'application/json'}})
afterEach(()=>{scope?.stop();vi.unstubAllGlobals()})
describe('G2 uncertain commands',()=>{
  it('freezes the original key and body across an unknown response',async()=>{
    const fetch=vi.fn().mockRejectedValueOnce(new TypeError('connection lost')).mockResolvedValueOnce(success({id:'accepted-application'}))
    vi.stubGlobal('fetch',fetch)
    const write=writer()
    await write.send('/api/m2/applications',{purpose:'original private text'})
    expect(write.state.unknown).toBe(true)
    const result=await write.send('/api/m2/applications',{purpose:'changed text'})
    expect(result).toEqual({id:'accepted-application'})
    const first=fetch.mock.calls[0]![1] as RequestInit,second=fetch.mock.calls[1]![1] as RequestInit
    expect(first.body).toBe(second.body)
    expect(new Headers(first.headers).get('Idempotency-Key')).toBe(new Headers(second.headers).get('Idempotency-Key'))
    expect(write.state.unknown).toBe(false)
  })
  it('does not silently repeat a definitively refused version',async()=>{
    const fetch=vi.fn().mockResolvedValueOnce(new Response(JSON.stringify({code:'VERSION_CONFLICT',message:'refresh',traceId:'trace',details:{fields:[],conflicts:[],currentVersion:'2',operationId:null,retryAfterSeconds:null}}),{status:409})).mockResolvedValueOnce(success({id:'accepted'}))
    vi.stubGlobal('fetch',fetch)
    const write=writer()
    await write.send('/api/m2/applications/id/withdraw',{expectedVersion:'1',reason:'original'})
    expect(write.state.unknown).toBe(false)
    await write.send()
    expect(fetch).toHaveBeenCalledTimes(1)
    await write.send('/api/m2/applications/id/withdraw',{expectedVersion:'2',reason:'reviewed current version'})
    expect(new Headers((fetch.mock.calls[0]![1] as RequestInit).headers).get('Idempotency-Key')).not.toBe(new Headers((fetch.mock.calls[1]![1] as RequestInit).headers).get('Idempotency-Key'))
  })
  it('returns a real accepted operation without reporting approval success',async()=>{
    const accepted={record:{id:'application'},operation:{id:'operation',status:'PENDING',statusUrl:'/api/m2/operations/operation'}}
    const fetch=vi.fn().mockResolvedValueOnce(success(accepted,202))
    vi.stubGlobal('fetch',fetch)
    const write=writer()
    expect(await write.send('/api/m2/applications/id/decisions',{level:2})).toEqual(accepted)
    expect(fetch).toHaveBeenCalledTimes(1)
    expect(write.state.unknown).toBe(false)
  })
  it('keeps the original command unknown if an accepted response omits its durable operation',async()=>{
    const fetch=vi.fn().mockResolvedValueOnce(success({record:{id:'application'}},202)).mockResolvedValueOnce(success({id:'current-application'}))
    vi.stubGlobal('fetch',fetch)
    const write=writer()
    expect(await write.send('/api/m2/applications/id/withdraw',{expectedVersion:'2',reason:'original'})).toBeUndefined()
    expect(write.state.unknown).toBe(true)
    await write.send()
    expect(new Headers((fetch.mock.calls[0]![1] as RequestInit).headers).get('Idempotency-Key')).toBe(new Headers((fetch.mock.calls[1]![1] as RequestInit).headers).get('Idempotency-Key'))
  })
})
