import { describe,it,expect } from 'vitest'
import { retryAllowed,root } from '../g6/delivery'
describe('m2 operation recovery capability',()=>{
  it('uses the real m2 aggregate and only its declared owners',()=>{
    expect(root('m2')).toBe('/api/m2/admin/operations')
    for(const ownerGroup of ['G2','G5'])expect(retryAllowed('m2',{ownerGroup,status:'RETRY_WAIT',allowedActions:['operation:recover']},()=>true)).toBe(true)
    expect(retryAllowed('m2',{ownerGroup:'G6',status:'RETRY_WAIT',allowedActions:['operation:recover']},()=>true)).toBe(false)
  })
  it('requires both current coarse permissions and the scoped server action',()=>{
    const item={ownerGroup:'G2',status:'BLOCKED',allowedActions:['operation:recover']}
    expect(retryAllowed('m2',item,action=>action==='operation:read')).toBe(false)
    expect(retryAllowed('m2',{...item,allowedActions:[]},()=>true)).toBe(false)
    expect(retryAllowed('m2',{...item,status:'SUCCEEDED'},()=>true)).toBe(false)
  })
})
