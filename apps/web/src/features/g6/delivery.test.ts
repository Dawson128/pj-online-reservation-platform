import { it, expect } from 'vitest'
import { listUrl, retryAllowed } from './delivery'
import { claimsUrl, dayTarget, relevant } from '../g1/trace'
const filters = { status:'FAILED', roomId:'R', sourceId:'A', start:'2026-10-24',end:'2026-10-24', attention:'true', outcome:'UNKNOWN' }
it('G6-UI-P01 本人清单仅带状态和页码', () => {
  expect(listUrl('mine',2,filters)).toBe('/api/m3/notifications?page=2&status=FAILED')
})
it('G6-UI-P02 时间范围使用北京时间次日零点，发送未知可筛选', () => {
  const query = new URLSearchParams(listUrl('mail',1,filters).split('?')[1])
  expect(query.get('createdTo')).toBe('2026-10-25T00:00:00.000+08:00')
  expect(query.get('lastDeliveryOutcome')).toBe('UNKNOWN')
  expect(query.has('needsAttention')).toBe(false)
})
it('G6-UI-P04 仅允许服务端授权的 FAILED 原通知重试', () => {
  const item = {status:'FAILED',allowedActions:['notification:retry']}
  expect(retryAllowed('mail',item,()=>true)).toBe(true)
  expect(retryAllowed('mine',item,()=>true)).toBe(false)
  expect(retryAllowed('mail',{...item,allowedActions:[]},()=>true)).toBe(false)
  for (const status of ['UNKNOWN','QUEUED','SENDING','SENT'])
    expect(retryAllowed('mail',{...item,status},()=>true)).toBe(false)
})
it('G1-UI-P16c 仅恢复 G1 阻塞或等待操作，通知授权不能代替业务恢复', () => {
  const item = {status:'BLOCKED',ownerGroup:'G1',allowedActions:['operation:recover']}
  expect(retryAllowed('m1',item,()=>true)).toBe(true)
  expect(retryAllowed('m1',{...item,status:'RETRY_WAIT'},()=>true)).toBe(true)
  expect(retryAllowed('m1',{...item,allowedActions:[]},()=>true)).toBe(false)
  expect(retryAllowed('m1',{...item,allowedActions:['notification:retry']},()=>true)).toBe(false)
  expect(retryAllowed('m1',item,a=>a.startsWith('notification:'))).toBe(false)
  expect(retryAllowed('m1',{...item,ownerGroup:'G4'},()=>true)).toBe(false)
  expect(retryAllowed('m1',{...item,status:'RUNNING'},()=>true)).toBe(false)
  expect(listUrl('m1',1,{...filters,status:'BLOCKED'})).toContain('ownerGroup=G1')
})
it('G6-UI-ROUTE 解析失败允许通知管理员通过 G6 通知操作重排', () => {
  const item = {status:'RETRY_WAIT',ownerGroup:'G6',allowedActions:['notification:retry']}
  expect(retryAllowed('m3',item,a=>a.startsWith('notification:'))).toBe(true)
  expect(retryAllowed('m3',item,a=>a==='notification:read')).toBe(false)
})
it('G3-UI-P14 m3 清单包含维修资源操作，恢复须同时具备读取与恢复授权', () => {
  const item = {status:'RETRY_WAIT',ownerGroup:'G3',allowedActions:['operation:recover']}
  expect(listUrl('m3',1,{...filters,status:'',start:'',end:''})).not.toContain('category=')
  expect(retryAllowed('m3',item,a=>a.startsWith('operation:'))).toBe(true)
  expect(retryAllowed('m3',item,a=>a==='operation:recover')).toBe(false)
})
it('G1-UI-P13 原预约证据保留整室维修，排除不同空间、其他预约和其他座位', () => {
  const target = {...dayTarget('R','2026-10-24'),id:'A',seatId:'S'}
  const claim = {roomId:'R', seatId:null,source:{type:'REPAIR',id:'W'}}
  expect(relevant(target,claim)).toBe(true)
  expect(relevant(target,{...claim,seatId:'other'})).toBe(false)
  expect(relevant(target,{...claim,roomId:'other'})).toBe(false)
  expect(relevant(target,{...claim,source:{type:'PERSONAL',id:'other'}})).toBe(false)
  expect(relevant(target,{...claim,source:{type:'PERSONAL',id:'A'}})).toBe(true)
  expect(claimsUrl(target,2,'REPAIR')).not.toContain('seatId')
  expect(claimsUrl(target,2,'REPAIR')).toContain('page=2&sourceType=REPAIR')
})
