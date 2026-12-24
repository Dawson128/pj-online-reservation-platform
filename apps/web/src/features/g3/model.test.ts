import { describe, it, expect } from 'vitest'
import { endpoint, frozen, verifiedRepair, type WorkOrder } from './model'
describe('G3 work order view rules', () => {
  const order = {
    status: 'REPAIRING', processingPhase: 'NONE',
    claim: { verified: true, state: 'ACTIVE', sourceVersion: '2', effectiveAt: '2026-12-23T10:00:00.000+08:00' }
  } as WorkOrder
  it('treats STARTING and ACCEPTING as frozen and never as a confirmed repair credential', () => {
    expect(frozen({ ...order, status: 'STARTING', processingPhase: 'STARTING' })).toBe(true)
    expect(frozen({ ...order, status: 'ACCEPTING', processingPhase: 'ACCEPTING' })).toBe(true)
    expect(frozen(order)).toBe(false)
    expect(verifiedRepair(order)).toBe(true)
    expect(verifiedRepair({ ...order, claim: { ...order.claim, verified: false } })).toBe(false)
    expect(verifiedRepair({ ...order, claim: { ...order.claim, state: 'ABSENT' } })).toBe(false)
  })
  it('encodes list filters without empty values', () => {
    expect(endpoint('work-orders', { view: 'OWN', roomId: '', page: 2 })).toBe('/api/m3/work-orders?view=OWN&page=2')
  })
  it('keeps dispatch assigned and acceptance on managed or assigned views', () => {
    expect(endpoint('work-orders', { view: 'MANAGED', status: 'SUBMITTED', page: 1 })).toBe('/api/m3/work-orders?view=MANAGED&status=SUBMITTED&page=1')
    expect(endpoint('work-orders', { view: 'ASSIGNED', page: 1 })).toBe('/api/m3/work-orders?view=ASSIGNED&page=1')
  })
})
