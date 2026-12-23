import { describe,it,expect } from 'vitest'
import { verifiedApproval,endpoint,type Application } from './model'
describe('G2 current resource evidence',()=>{
  const app={status:'APPROVED',processingPhase:'NONE',sourceVersion:'2',deadline:'2026-12-24T10:00:00+08:00',claim:{verified:true,state:'ACTIVE',sourceVersion:'2',effectiveApprovedAt:'2026-12-24T09:59:59+08:00'}} as Application
  it('requires current verified ACTIVE facts and a strict pre-deadline decision',()=>{
    expect(verifiedApproval(app)).toBe(true)
    for(const change of [{verified:false},{state:'INVALIDATED'},{sourceVersion:'1'},{sourceVersion:null},{effectiveApprovedAt:null},{effectiveApprovedAt:app.deadline}])expect(verifiedApproval({...app,claim:{...app.claim,...change}})).toBe(false)
    expect(verifiedApproval({...app,processingPhase:'VERIFYING'})).toBe(false)
    expect(verifiedApproval({...app,status:'CANCELLED_SYSTEM'})).toBe(false)
  })
  it('encodes filters and never adds an empty level to OWN lists',()=>{
    expect(endpoint('applications',{view:'OWN',level:undefined,roomId:'',page:2})).toBe('/api/m2/applications?view=OWN&page=2')
  })
})
