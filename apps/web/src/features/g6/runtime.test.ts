import { effectScope } from 'vue'
import { it, expect, vi } from 'vitest'
import { useRuntime } from './runtime'
import { planText } from '../g1/trace'

it('G4-UI-P14 计划区间保留跨日时间；未定结束时间时不拿解除时间替代', () => {
  const start = '2026-10-24T15:00:00Z'
  expect(planText({start,end:'2026-10-24T16:30:00Z'})).toBe('2026-10-24 23:00:00 至 2026-10-25 00:30:00')
  expect(planText({start,end:null})).toBe('2026-10-24 23:00:00 至 未指定结束时间')
})
it('G6-UI-P07 单独读取运行版本，保留部分失败；重新核验失败不沿用旧版本', async () => {
  const scope = effectScope()
  const data = { asOf:'2026-10-24T08:00:00+08:00', components: [
    {name:'web', available:true, tag:'v2', migrationVersions:null},
    {name:'reservation', available:false, error:{message:'暂不可用'}},
    {name:'approval', available:true, migrationVersions:['123']},
    {name:'maintenance', available:false, error:{message:'依赖故障'}},
  ]}
  const fetch = vi.fn().mockResolvedValueOnce(Response.json({data,traceId:'test'}))
    .mockResolvedValueOnce(Response.json({}, {status:403}))
  vi.stubGlobal('fetch',fetch)
  try {
    const runtime = scope.run(useRuntime)!
    await runtime.refresh()
    expect(fetch.mock.calls[0]![0]).toBe('/api/m3/admin/runtime')
    expect(runtime.state.value).toEqual(data)
    await runtime.refresh()
    expect(runtime.state.value).toBeNull()
    expect(runtime.state.error).toContain('权限')
  } finally { scope.stop(); vi.unstubAllGlobals() }
})
