import { effectScope, type EffectScope } from 'vue'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { useRepairWrite } from './requests'
let scope: EffectScope
function writer() { scope = effectScope(); return scope.run(() => useRepairWrite<{ id: string } | { record: { id: string }; operation: { id: string; statusUrl: string; status: string } }>())! }
const success = (data: object, status = 200) => new Response(JSON.stringify({ data, traceId: 'synthetic-trace' }), { status, headers: { 'Content-Type': 'application/json' } })
afterEach(() => { scope?.stop(); vi.unstubAllGlobals() })
describe('G3 uncertain commands', () => {
  it('freezes the original key and body across an unknown response', async () => {
    const fetch = vi.fn().mockRejectedValueOnce(new TypeError('connection lost')).mockResolvedValueOnce(success({ id: 'accepted-order' }))
    vi.stubGlobal('fetch', fetch)
    const write = writer()
    await write.send('/api/m3/work-orders', { description: 'original private text' })
    expect(write.state.unknown).toBe(true)
    const result = await write.send('/api/m3/work-orders', { description: 'changed text' })
    expect(result).toEqual({ id: 'accepted-order' })
    const first = fetch.mock.calls[0]![1] as RequestInit, second = fetch.mock.calls[1]![1] as RequestInit
    expect(first.body).toBe(second.body)
    expect(new Headers(first.headers).get('Idempotency-Key')).toBe(new Headers(second.headers).get('Idempotency-Key'))
    expect(write.state.unknown).toBe(false)
  })
  it('does not silently repeat a definitively refused version', async () => {
    const fetch = vi.fn().mockResolvedValueOnce(new Response(JSON.stringify({ code: 'VERSION_CONFLICT', message: 'refresh', traceId: 'trace', details: { fields: [], conflicts: [], currentVersion: '2', operationId: null, retryAfterSeconds: null } }), { status: 409 })).mockResolvedValueOnce(success({ id: 'accepted' }))
    vi.stubGlobal('fetch', fetch)
    const write = writer()
    await write.send('/api/m3/work-orders/id/cancel', { expectedVersion: '1', reason: 'original' })
    expect(write.state.unknown).toBe(false)
    await write.send()
    expect(fetch).toHaveBeenCalledTimes(1)
  })
})
