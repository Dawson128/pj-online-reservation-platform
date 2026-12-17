// Real Chromium + services; explicitly synthetic historical SQL fixtures.
const {chromium,expect,assert,base,signin,btn,field,go,observe,read,layout}=require('../../round2/fixtures/ui_full.cjs')
const {execFileSync}=require('node:child_process')
const path=require('node:path')
const meta=require(process.argv[2])
function time(at){execFileSync('python3',['-B',path.join(__dirname,'window_bridge.py')],{input:JSON.stringify({action:'clock',time:Date.parse(at)}),encoding:'utf8'})}
const query=o=>new URLSearchParams(o).toString()
async function get(p,endpoint,status=200){
 const response=await p.request.get(base+'/api/m1/'+endpoint)
 const body=await response.json()
 assert.equal(response.status(),status,'HTTP '+endpoint.split('?')[0]+' '+body.code)
 assert(body.traceId)
 if(status>=400)assert(!body.data)
 return body
}
function measure(slices){
 let numerator=0,denominator=0
 for(const seat of new Set(slices.map(s=>s.seatId))){
  const parts=slices.filter(s=>s.seatId===seat)
  const edges=[...new Set(parts.flatMap(s=>[Date.parse(s.measuredFrom),Date.parse(s.measuredTo)]))].sort((a,b)=>a-b)
  for(let i=1;i<edges.length;i++){
   const lo=edges[i-1],hi=edges[i]
   const active=parts.filter(s=>Date.parse(s.measuredFrom)<=lo&&Date.parse(s.measuredTo)>=hi)
   if(!active.some(s=>s.sourceType===null&&s.open))continue
   if(active.some(s=>s.active&&s.sourceType!==null&&s.sourceType!=='PERSONAL'))continue
   denominator+=(hi-lo)/60000
   if(active.some(s=>s.sourceType==='PERSONAL'&&s.active))numerator+=(hi-lo)/60000
  }
 }
 return {numerator,denominator}
}
async function selected(p,c){
 await p.clock.setFixedTime(Date.parse(c.asOf))
 await go(p,'/statistics','statistics')
 if((await field(p,'开始日期').inputValue())!==c.date||(await field(p,'结束日期').inputValue())!==c.date){
  await field(p,'结束日期').fill(c.date)
  const directory=observe(p,'statistics/rooms','GET',{startDate:c.date,endDate:c.date})
  await field(p,'开始日期').fill(c.date)
  await read(directory)
 }
 const pending=observe(p,'statistics','GET',{roomId:c.roomId,startDate:c.date,endDate:c.date})
 await field(p,'空间').selectOption(c.roomId)
 const stats=await read(pending)
 const card=p.locator('.cards > article').filter({hasText:c.code})
 await expect(card).toHaveCount(1)
 await layout(p,card,btn(card,'查看统计依据'))
 const expanded=observe(p,'statistics/basis','GET',{roomId:c.roomId,date:c.date})
 await btn(card,'查看统计依据').click()
 const basis=await read(expanded)
 const section=card.locator('.statistic-basis')
 await expect(section.getByText(c.used+' / '+c.available,{exact:true})).toBeVisible()
 await expect(section.getByText(c.available===0?'不适用':Number((100*c.used/c.available).toFixed(2))+'%',{exact:true})).toBeVisible()
 return {card,section,basis,stats}
}
async function main(){
 const browser=await chromium.launch({executablePath:process.env.G1_CHROME})
 try{
 for(const width of [1280,390]){
  const p=await signin(browser,meta.reader,width)
  for(const c of meta.rows){
   time(c.asOf)
   const {card,section,basis,stats}=await selected(p,c)
   assert.equal(basis.summary.numeratorSeatMinutes,c.used)
   assert.equal(basis.summary.denominatorSeatMinutes,c.available)
   assert.equal(basis.summary.occupancyRate,c.available?c.used/c.available:null)
   assert.equal(Date.parse(basis.asOf),Date.parse(c.asOf))
   assert.equal(basis.asOf,basis.slices.asOf)
   assert.deepEqual(stats.rows.items[0],basis.summary)
   const all=(await get(p,'statistics/basis?'+query({roomId:c.roomId,date:c.date,pageSize:100}))).data
   assert.equal(all.slices.total,all.slices.items.length)
   const independent=measure(all.slices.items)
   assert.equal(independent.numerator,c.used)
   assert.equal(independent.denominator,c.available)
   for(const source of c.sources){
    if(Date.parse(source.fromAt)>=Date.parse(c.asOf))continue
    assert(all.slices.items.some(s=>s.sourceType===source.type&&s.sourceId===source.id&&s.active),'historical source missing')
    await expect(section).toContainText(source.id)
   }
   if(c.n===1){
    assert.equal(all.openingIntervals.length,1)
    assert.equal(new Date(all.openingIntervals[0].to).getUTCHours(),2)
    assert(all.slices.items.filter(s=>s.sourceType===null).every(s=>s.version==='1'))
    const tomorrow=new Date(Date.parse(c.date+'T00:00:00+08:00')+86400000+28800000).toISOString().slice(0,10)
    const current=(await get(p,'statistics/basis?'+query({roomId:c.roomId,date:tomorrow}))).data
    assert.equal(current.summary.denominatorSeatMinutes,120)
   }
   if(c.n===2){assert.equal(all.openingIntervals.length,2);await expect(section).toContainText('14:00')}
   if(c.n===3){assert.equal(all.openingIntervals.length,0);await expect(card).toContainText('不适用')}
   if(c.n===5)assert.equal(new Set(all.slices.items.filter(s=>s.sourceType==='WHOLE').map(s=>s.seatId)).size,2)
   if(c.n===6)assert.equal(new Set(all.slices.items.filter(s=>s.sourceType).map(s=>s.sourceType)).size,2)
   if([4,7].includes(c.n)){
    const claims=observe(p,'admin/rooms/'+c.roomId+'/claims')
    await btn(card,'追溯占用与维修记录').click()
    const traced=await read(claims)
    for(const source of c.sources){
     const actual=traced.items.find(s=>s.source.id===source.id)
     assert(actual);assert.equal(actual.state,'RELEASED')
     assert.equal(Date.parse(actual.effectiveAt),Date.parse(source.fromAt))
     assert.equal(Date.parse(actual.releasedAt),Date.parse(source.releasedAt))
     assert.equal(actual.releaseReason,source.releaseReason)
     const article=card.locator('article').filter({hasText:'来源 '+source.id})
     await expect(article).toContainText(source.reason)
     await expect(article).toContainText(source.releaseReason)
     const history=observe(p,'admin/claims/'+source.claimId+'/history')
     await btn(article,'查看变更历史').click()
     const rows=await read(history)
     assert.equal(rows.total,2)
     assert.deepEqual(new Set(rows.items.map(s=>s.state)),new Set(['ACTIVE','RELEASED']))
     await expect(article).toContainText('已建立');await expect(article).toContainText('已解除')
    }
   }
   if(c.n===8){
    const nextDay=new Date(Date.parse(c.date+'T00:00:00+08:00')+115200000).toISOString().slice(0,10)
    const next=(await get(p,'statistics/basis?'+query({roomId:c.roomId,date:nextDay,pageSize:100}))).data
    assert.equal(next.summary.numeratorSeatMinutes,60);assert.equal(next.summary.denominatorSeatMinutes,60)
    assert.equal(all.windowEnd,next.windowStart)
   }
   if(c.n===9){
    const scoped=await signin(browser,meta.scoped,width)
    const authorized=await get(scoped,'statistics/basis?'+query({roomId:c.roomId,date:c.date}))
    assert.equal(authorized.data.roomId,c.roomId)
    const outside=meta.rows.find(x=>x.n===11)
    for(const endpoint of [
     'statistics/basis?'+query({roomId:outside.roomId,date:c.date}),
     'statistics?'+query({roomId:outside.roomId,startDate:c.date,endDate:c.date}),
     'admin/rooms/'+c.roomId+'/claims?'+query({start:c.date+'T00:00:00+08:00',end:c.date+'T23:59:59+08:00'})]){
     const rejected=await get(scoped,endpoint,403)
     assert.equal(rejected.code,'FORBIDDEN')
     const bytes=JSON.stringify(rejected)
     assert(!bytes.includes('合成私密取消描述'))
     assert(!bytes.includes(outside.sources[0].id))
    }
    await get(scoped,'reservations/'+outside.sources[0].id,404)
    const scopedView=await selected(scoped,c)
    assert.equal(scopedView.basis.roomId,c.roomId)
    const options=await field(scoped,'空间').locator('option').evaluateAll(items=>items.map(x=>x.value).filter(Boolean))
    assert.deepEqual(options,[c.roomId])
    await expect(btn(scoped,'追溯占用与维修记录')).toHaveCount(0)
    await scoped.close()
    const student=await signin(browser,'g1other',width)
    await get(student,'statistics/basis?'+query({roomId:c.roomId,date:c.date}),403)
    await student.close()
    const anonymous=await browser.newContext({ignoreHTTPSErrors:true})
    const response=await anonymous.request.get(base+'/api/m1/statistics/basis?'+query({roomId:c.roomId,date:c.date}))
    assert.equal(response.status(),401);assert(!(await response.json()).data)
    await anonymous.close()
   }
   if(c.n===10){
    // Failure must be explicit; retry re-fetches actual data and preserves the summary.
    const pattern='**/api/m1/statistics/basis?*'
    await p.route(pattern,r=>r.fulfill({status:503,contentType:'application/json',body:JSON.stringify({traceId:'00000000-0000-4000-8000-000000000001',code:'TEST_UNAVAILABLE'})}))
    await btn(section,'刷新统计依据').click()
    await expect(section.getByRole('alert')).toContainText('服务暂不可用')
    await p.unroute(pattern)
    const retried=observe(p,'statistics/basis')
    await btn(section,'重新加载').click()
    assert.equal((await read(retried)).summary.numeratorSeatMinutes,60)
    await expect(section.getByText('60 / 120',{exact:true})).toBeVisible()
    const paged=(await get(p,'statistics/basis?'+query({roomId:c.roomId,date:c.date,pageSize:1}))).data
    assert.equal(paged.slices.items.length,1);assert(paged.slices.total>1)
    assert.equal(paged.summary.denominatorSeatMinutes,120)
    const page2=(await get(p,'statistics/basis?'+query({roomId:c.roomId,date:c.date,pageSize:1,page:2}))).data
    assert.deepEqual(page2.summary,paged.summary)
    assert.notDeepEqual(page2.slices.items,paged.slices.items)
   }
   if(c.n===11){
    assert.equal(all.summary.reservationCount,0)
    assert.equal(all.summary.systemCancelledCount,1)
    const detail=(await p.call('m1/reservations/'+c.sources.find(s=>s.type==='PERSONAL').id)).status
    assert.equal(detail,'CANCELLED_SYSTEM')
   }
   if(c.n===12){
    assert.equal(Date.parse(all.measuredUntil),Date.parse(c.asOf))
    assert.equal(all.summary.futureReservationCount,1);assert.equal(all.summary.reservationCount,2)
    assert(all.slices.items.every(s=>Date.parse(s.measuredTo)<=Date.parse(c.asOf)))
    await expect(card).toContainText('尚未开始')
    // The future personal claim has no elapsed slice, so it is intentionally absent.
   }
   console.log('PASS F-H'+String(c.n).padStart(2,'0'),width)
  }
  await p.close()
 }
 }finally{await browser.close()}
}
main().catch(e=>{console.error('FAIL H browser regression',e.name,String(e.message).split('\n')[0].slice(0,90),e.stack?.match(/basis_final.cjs:\d+/g));process.exitCode=1})
