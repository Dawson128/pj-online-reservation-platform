import { effectScope, ref } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { hasAction } from '../../app/session'
import { sliceLabel, useStatisticBasis } from './statistic-basis'
import type { StatisticBasis, StatisticBasisSlice } from './model'

vi.mock('../../app/session', () => ({ hasAction: vi.fn(), csrfToken: () => null, clearSession: vi.fn() }))
let scope: ReturnType<typeof effectScope>
const permitted = ref(true)
const target = ref({ roomId: 'synthetic-room', date: '2026-10-24' })
const response = (data: unknown) => Response.json({ data, traceId: 'synthetic' })
function fixture(page = 1, asOf = '2026-10-24T10:00:00+08:00'): StatisticBasis {
  return {
    ...target.value, asOf, definitionVersion: 1,
    windowStart: '2026-10-24T00:00:00+08:00', windowEnd: '2026-10-25T00:00:00+08:00', measuredUntil: asOf,
    openingIntervals: [], summary: { ...target.value, reservationCount: 1, checkedInCount: 0,
      activeViolationCount: 0, correctedViolationCount: 0, systemCancelledCount: 0,
      numeratorSeatMinutes: 30, denominatorSeatMinutes: 30, occupancyRate: 1, futureReservationCount: 0 },
    slices: { items: [], page, pageSize: 20, total: 21, asOf },
  }
}
function setup() { return scope.run(() => useStatisticBasis(() => target.value))! }
beforeEach(() => {
  scope = effectScope(); permitted.value = true
  target.value = { roomId: 'synthetic-room', date: '2026-10-24' }
  vi.mocked(hasAction).mockImplementation(action => action === 'statistics:read' && permitted.value)
})
afterEach(() => { scope.stop(); vi.unstubAllGlobals(); vi.clearAllMocks() })

describe('G1-P18 统计依据前端状态与独立权限', () => {
  it('P15-27-UI-01 仅显式展开取数；请求精确限定房间、日期和分页', async () => {
    const fetch = vi.fn().mockResolvedValue(response(fixture()))
    vi.stubGlobal('fetch', fetch)
    const basis = setup()
    expect(fetch).not.toHaveBeenCalled()
    await basis.load()
    expect(fetch.mock.calls[0]![0]).toBe('/api/m1/statistics/basis?roomId=synthetic-room&date=2026-10-24&page=1')
    expect(basis.state.value?.summary).toMatchObject({ numeratorSeatMinutes: 30, denominatorSeatMinutes: 30, occupancyRate: 1 })
    expect(vi.mocked(hasAction)).toHaveBeenCalledWith('statistics:read')
  })
  it('P15-27-UI-02 仅有其他权限不请求统计；撤权清除历史数据并关闭', async () => {
    const fetch = vi.fn().mockResolvedValue(response(fixture()))
    vi.stubGlobal('fetch', fetch)
    const basis = setup()
    basis.toggle()
    await basis.load()
    expect(basis.open.value).toBe(true)
    permitted.value = false
    expect(basis.state.value).toBeNull()
    expect(basis.open.value).toBe(false)
    const count = fetch.mock.calls.length
    basis.toggle(); await basis.load()
    expect(fetch).toHaveBeenCalledTimes(count)
  })
  it('P15-27-UI-03 翻页整体替换快照和汇总，不累计不同时间的分片', async () => {
    const first = fixture(), second = fixture(2, '2026-10-24T11:00:00+08:00')
    second.summary.numeratorSeatMinutes = 45
    const fetch = vi.fn().mockResolvedValueOnce(response(first)).mockResolvedValueOnce(response(second))
    vi.stubGlobal('fetch', fetch)
    const basis = setup()
    await basis.load(); await basis.load(2)
    expect(basis.page.value).toBe(2)
    expect(fetch.mock.calls[1]![0]).toContain('page=2')
    expect(basis.state.value).toEqual(second)
    expect(basis.state.value?.asOf).toBe(second.slices.asOf)
  })
  it.each([[403, 'FORBIDDEN', '权限'], [404, 'NOT_FOUND', '不可见'], [503, 'DEPENDENCY_UNAVAILABLE', '暂不可用']] as const)(
    'P15-27-UI-04 错误 %s 清除旧依据并允许原页重试', async (status, code, message) => {
      vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(response(fixture(2)))
        .mockResolvedValueOnce(Response.json({ code }, { status })).mockResolvedValueOnce(response(fixture(2))))
      const basis = setup()
      await basis.load(2); await basis.load(2)
      expect(basis.state.value).toBeNull()
      expect(basis.state.error).toContain(message)
      await basis.load(basis.page.value)
      expect(basis.state.value?.slices.page).toBe(2)
      expect(basis.state.error).toBe('')
    })
  it('P15-27-UI-05 断网显示错误，空快照保留零分母和空开放区间', async () => {
    const empty = fixture(); empty.slices.total = 0
    empty.summary.denominatorSeatMinutes = 0; empty.summary.numeratorSeatMinutes = 0; empty.summary.occupancyRate = null
    vi.stubGlobal('fetch', vi.fn().mockRejectedValueOnce(new TypeError('offline')).mockResolvedValueOnce(response(empty)))
    const basis = setup()
    await basis.load()
    expect(basis.state.error).toContain('连接中断')
    await basis.load()
    expect(basis.state.value).toEqual(empty)
  })
  it('P15-27-UI-06 更换目标或收起会中止在途请求，晚响应不得泄漏旧房间', async () => {
    let resolve!: (r: Response) => void
    vi.stubGlobal('fetch', vi.fn().mockReturnValue(new Promise<Response>(r => { resolve = r })))
    const basis = setup(), pending = basis.load()
    target.value = { roomId: 'other-room', date: '2026-10-25' }
    resolve(response(fixture()))
    await pending
    expect(basis.state.value).toBeNull()
    expect(basis.page.value).toBe(1)
    basis.toggle(); expect(basis.open.value).toBe(true)
    basis.toggle(); expect(basis.open.value).toBe(false)
    expect(basis.state.busy).toBe(false)
  })
  it('P15-27-UI-07 历史来源和无效状态不混同于当前记录终态，版本保持字符串', () => {
    const slice: StatisticBasisSlice = { seatId: 'seat', from: 'from', to: 'to', open: true,
      sourceType: 'PERSONAL', sourceId: 'record', active: true, version: '9223372036854775807',
      measuredFrom: 'from', measuredTo: 'to', checkinDeadlineApplied: true }
    expect(sliceLabel(slice)).toBe('个人预约 · 有效作用片段')
    expect(sliceLabel({ ...slice, active: false })).toContain('不计入')
    expect(sliceLabel({ ...slice, sourceType: 'REPAIR' })).toContain('维修')
    expect(sliceLabel({ ...slice, sourceType: 'WHOLE' })).toContain('整室预约')
    expect(sliceLabel({ ...slice, sourceType: 'ADMIN' })).toContain('管理限制')
    expect(sliceLabel({ ...slice, sourceType: null })).toBe('座位开放')
    expect(sliceLabel({ ...slice, sourceType: null, open: false })).toContain('未开放')
    expect(slice.version).toBe('9223372036854775807')
  })
})
