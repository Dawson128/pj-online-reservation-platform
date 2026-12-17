import { effectScope } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '../../app/http'
import { clearSession, setCsrfToken } from '../../app/session'
import { explain, path, useRead, useWrite } from '../../shared/ui/requests'

function defer() {
  let resolve!: (r: Response) => void
  let reject!: (error: Error) => void
  const promise = new Promise<Response>((yes, no) => { resolve = yes; reject = no })
  return { promise, resolve, reject }
}
const response = (data: unknown) => Response.json({ data, traceId: 'synthetic' })
let scope: ReturnType<typeof effectScope>
beforeEach(() => {
  scope = effectScope()
  setCsrfToken('synthetic-csrf')
})
afterEach(() => { scope.stop(); clearSession(); vi.unstubAllGlobals() })

describe('G1-UI 请求协议和恢复', () => {
  it('G1-UI-P02-02 插座用逗号集，去掉空值，保留偏移正号及编码', () => {
    const url = new URL(path('seats', { start: '2026-10-24T08:00:00+08:00', socketTypes: ['FIXED', 'RAIL'],
      area: '  三区 & 北  ', seatCode: 'A+B', roomId: '' }), 'https://example.test')
    expect(Object.fromEntries(url.searchParams)).toEqual({ start: '2026-10-24T08:00:00+08:00', socketTypes: 'FIXED,RAIL', area: '三区 & 北', seatCode: 'A+B' })
    expect(path('seats', { socketTypes: [] })).toBe('/api/m1/seats')
  })
  it('G1-UI-P04-01 管理明细保留日期、空间、视角和页码', () => {
    expect(path('reservations', { view: 'MANAGED', date: '2026-10-24', roomId: 'room', page: 2 }))
      .toBe('/api/m1/reservations?view=MANAGED&date=2026-10-24&roomId=room&page=2')
  })
  it('G1-UI-P03-08 提交超时与 503 时不自动重试，禁止双击，冻结原始键正文，恢复后显示当前状态', async () => {
    const deferred = defer()
    const fetch = vi.fn().mockReturnValueOnce(deferred.promise).mockResolvedValueOnce(Response.json({}, { status: 503 }))
      .mockResolvedValueOnce(response({id: 'record', status: 'CANCELLED_USER'}))
    vi.stubGlobal('fetch', fetch)
    const form = scope.run(() => useWrite())!
    const data = { seatId: 'seat', start: 'from', end: 'until' }
    const first = form.send(path('reservations'), data)
    expect(form.state.busy).toBe(true)
    await form.send(path('reservations'), data)
    deferred.reject(new TypeError('lost response'))
    await first
    expect(fetch).toHaveBeenCalledTimes(1)
    expect(form.state.unknown).toBe(true)
    data.seatId = 'different'
    await form.send(path('reservations'), data)
    expect(form.state.unknown).toBe(true)
    expect(await form.send()).toEqual({id:'record', status:'CANCELLED_USER'})
    expect(form.state.unknown).toBe(false)
    const key = fetch.mock.calls[0]![1].headers.get('Idempotency-Key')
    expect(key).toMatch(/^[a-f0-9-]{36}$/)
    expect(fetch).toHaveBeenCalledTimes(3)
    for (const [url, init] of fetch.mock.calls) {
      expect(url).toBe('/api/m1/reservations')
      expect(init.method).toBe('POST')
      expect(init.headers.get('Idempotency-Key')).toBe(key)
      expect(init.headers.get('X-CSRF-Token')).toBe('synthetic-csrf')
      expect(JSON.parse(init.body)).toEqual({seatId:'seat',start:'from',end:'until'})
    }
  })
  it('G1-UI-P07-06 明确错误后更换编码使用新键，版本保持字符串，编码不在 URL', async () => {
    const fetch = vi.fn().mockResolvedValueOnce(Response.json({ code:'CODE_INVALID' },{ status:422 }))
      .mockResolvedValueOnce(response({id:'record'}))
    vi.stubGlobal('fetch', fetch)
    const form = scope.run(() => useWrite())!
    for (const roomCode of ['12345678', 'ABCDEFGH']) await form.send(path('reservations/id/check-in'), {roomCode,expectedVersion:'9223372036854775807'})
    const [first, last] = fetch.mock.calls
    expect(last![0]).toBe('/api/m1/reservations/id/check-in')
    expect(last![1].headers.get('Idempotency-Key')).not.toBe(first![1].headers.get('Idempotency-Key'))
    expect(JSON.parse(last![1].body)).toEqual({roomCode:'ABCDEFGH',expectedVersion:'9223372036854775807'})
  })
  it('G1-UI-P09-01 旧读请求后到不能覆盖新筛选，卸载清空数据', async () => {
    const late = defer()
    const fetch = vi.fn().mockReturnValueOnce(late.promise).mockResolvedValueOnce(response({items:['corrected']}))
    vi.stubGlobal('fetch', fetch)
    const records = scope.run(() => useRead())!
    const first = records.load(path('violations', {status:'ACTIVE'}))
    await records.load(path('violations', {status:'CORRECTED'}))
    late.resolve(response({items:['active']}))
    await first
    expect(records.state.value).toEqual({items:['corrected']})
    expect(fetch.mock.calls[0]![1].signal.aborted).toBe(true)
    scope.stop()
    expect(records.state.value).toBeNull()
  })
  it('G1-UI-P16-02 规则失败不能回退到旧值', async () => {
    const fetch = vi.fn().mockResolvedValueOnce(response({configVersion:'1'})).mockResolvedValueOnce(Response.json({}, {status:503}))
    vi.stubGlobal('fetch', fetch)
    const rules = scope.run(() => useRead())!
    const url = path('reservation-rules')
    await rules.load(url)
    expect(rules.state.value).toEqual({configVersion:'1'})
    await rules.load(url)
    expect(fetch.mock.calls[0]![1].cache).toBe('no-store')
    expect(rules.state.value).toBeNull()
    expect(rules.state.error).toContain('暂不可用')
  })
  it.each([
    ['P03-09',409,'RESOURCE_CONFLICT','座位'], ['P03-10',409,'USER_TIME_CONFLICT','重叠'],
    ['P07-07',429,'RATE_LIMITED','300 秒'], ['P10-03',409,'DUPLICATE_APPEAL','已有申诉'],
    ['P11-01',403,'FORBIDDEN','权限'], ['P12-01',404,'NOT_FOUND','不可见'],
    ['P13-02',409,'VERSION_CONFLICT','最新内容'], ['P14-02',409,'STATE_CONFLICT','当前状态'],
  ] as const)('G1-UI-%s 错误 %d %s', (_, status, code, expected) => {
    expect(explain(new ApiError(status,code,'error'))).toContain(expected)
  })
})
