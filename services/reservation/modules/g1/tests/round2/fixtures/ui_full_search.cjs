const {chromium,expect,assert,base,api,stamp,day,btn,link,field,card,observe,read,go,signin,fresh,selectSeat,book,cancel}=require('./ui_full.cjs')
const {createHash}=require('node:crypto')
const {execFileSync}=require('node:child_process')
function visibility(p,hidden){
  return p.evaluate(value=>{
    Object.defineProperty(document,'hidden',{configurable:true,value})
    Object.defineProperty(document,'visibilityState',{configurable:true,value:value?'hidden':'visible'})
    document.dispatchEvent(new Event('visibilitychange'))
  },hidden)
}
async function outage(p,id){
  const list=await go(p,'/study/reservations','reservations',{view:'OWN'})
  assert(list.items.some(x=>x.id===id))
  await expect(card(p,id)).toBeVisible()
  const match=url=>url.origin===base&&url.pathname===api+'reservations'&&url.searchParams.get('view')==='OWN'
  let blocked=0
  await p.route(match,route=>{blocked++;return route.abort('internetdisconnected')})
  await btn(p,'查询预约').click()
  await expect(p.getByRole('alert')).toContainText('连接中断或响应异常，请检查网络后重试')
  await expect(p.getByText(/无本人历史/)).toHaveCount(0)
  await expect(btn(p,'重新加载')).toBeEnabled()
  assert.equal(blocked,1)
  await p.unroute(match)
  const retry=observe(p,'reservations','GET',{view:'OWN'})
  await btn(p,'重新加载').click()
  assert((await read(retry)).items.some(x=>x.id===id))
  await expect(card(p,id)).toBeVisible()
  await expect(p.getByRole('alert')).toHaveCount(0)
  console.log('PASS UI-20',id)
}
async function toggle(admin,row,enabled){
  const room='m1/admin/rooms/'+row.roomId,seat='m1/admin/seats/'+row.seatId
  const roomVersion=(await admin.call(room)).version,expectedVersion=(await admin.call(seat)).version
  const values={enabled}
  const preview=await admin.call(room+'/impact-preview','POST',{
    expectedVersion:roomVersion,change:{kind:'SEAT_UPDATE',seatId:row.seatId,values}})
  assert.equal(preview.affectedCount,enabled?0:1)
  if(!enabled)assert.equal(preview.impacts.items[0].source.id,row.id)
  const changed=await admin.call(seat,'PATCH',{expectedVersion,roomVersion,values,impactToken:preview.token})
  assert.equal(changed.enabled,enabled)
}
async function again(p,old,hour){
  await go(p,'/study/reservations','reservations',{view:'OWN'})
  const rules=observe(p,'reservation-rules')
  await link(card(p,old.id),'再次预约').click()
  await read(rules)
  await expect(p).toHaveURL(base+'/study/search?seatId='+old.seatId)
  await expect(field(p,'预约日期')).toHaveValue('')
  await field(p,'预约日期').fill(day(1))
  await field(p,'开始时间').selectOption(String(hour))
  await field(p,'预约时长').selectOption('1')
  await btn(p,'核对新时段').click()
  const created=observe(p,'reservations','POST')
  await btn(p,'确认提交预约').click()
  const response=await created
  const body=response.request().postDataJSON()
  assert.deepEqual(Object.keys(body).sort(),['end','seatId','start'])
  assert.equal(body.seatId,old.seatId)
  assert.equal(Date.parse(body.start),Date.parse(day(1)+'T00:00:00+08:00')+hour*3600000)
  assert.equal(Date.parse(body.end),Date.parse(body.start)+3600000)
  return response
}
function claims(old,next){
  const script=`from lab import *
old,seat,new=sys.argv[1:]
UUID(old); UUID(seat)
assert sql(f"select count(*) from m1.resource_claim where source_id='{old}' and state='RELEASED' and seat_id='{seat}'")=='1'
assert sql(f"select count(*) from m1.resource_claim where source_id='{old}'")=='1'
if new:
    UUID(new)
    assert sql(f"select count(*) from m1.resource_claim where source_id='{new}' and seat_id='{seat}' and state='ACTIVE'")=='1'
assert sql(f"select count(*) from m1.resource_claim where seat_id='{seat}' and state='ACTIVE'")==('1' if new else '0')
print('CHECK G4 claims RELEASED=1 ACTIVE='+('1' if new else '0'))`
  execFileSync('python3',['-B','-c',script,old.id,old.seatId,next?.id||''],{cwd:__dirname,stdio:'inherit'})
}
async function rebook(browser){
  const ops=await signin(browser,'g1ops'),admin=await signin(browser,'g1room'),p=await fresh(browser,ops,1280)
  await selectSeat(p,{hour:8,seatCode:'19'})
  const old=await book(p)
  await outage(p,old.id)
  await toggle(admin,old,false)
  try{
    const prior=await p.call('m1/reservations/'+old.id)
    assert.equal(prior.status,'CANCELLED_SYSTEM')
    assert(prior.source?.id)
    const response=await again(p,old,10)
    const error=await response.json()
    console.log('CHECK disabled',response.status(),error.code,error.traceId)
    assert([404,409].includes(response.status()))
    await expect(p.getByRole('alert').filter({hasText:/座位停用|原座位已不可见或不可用/})).toBeVisible()
    await expect(p.getByText(/预约成功/)).toHaveCount(0)
    assert.equal((await p.call('m1/reservations?view=OWN')).total,1)
    claims(old)
    console.log('PASS UI-03',old.id)
  }finally{await toggle(admin,old,true)}
  const prior=await p.call('m1/reservations/'+old.id)
  const next=await read(await again(p,old,11),201)
  assert.notEqual(next.id,old.id)
  assert.equal(next.seatId,old.seatId)
  assert.equal(next.status,'RESERVED')
  assert.equal(next.source,null)
  assert.equal(next.cancelReason,null)
  assert.equal(stamp(Date.parse(next.start)),day(1)+' 11:00:00')
  await expect(p.getByRole('status')).toContainText(next.id)
  assert.deepEqual(await p.call('m1/reservations/'+old.id),prior)
  const records=await go(p,'/study/reservations','reservations',{view:'OWN'})
  assert.equal(records.total,2)
  await expect(card(p,old.id)).toContainText('系统取消')
  await expect(card(p,next.id)).toContainText('已预约')
  claims(old,next)
  console.log('PASS UI-02',old.id,next.id)
  await link(card(p,next.id),'预约详情').click()
  await cancel(p,next)
}
async function recovery(browser){
  const p=await fresh(browser,await signin(browser,'g1ops'),1280)
  const before=await p.call('m1/reservations?view=OWN')
  assert.equal(before.total,0)
  await selectSeat(p)
  const writes=[],details=[]
  let accepted,failures=0
  p.on('request',req=>{
    const path=new URL(req.url()).pathname
    if(path.startsWith(api+'reservations/'))details.push(path.slice((api+'reservations/').length))
  })
  await p.route(base+api+'reservations',async r=>{
    if(r.request().method()!=='POST')return r.fallback()
    const key=await r.request().headerValue('idempotency-key')
    assert(/^[0-9a-f-]{36}$/.test(key))
    writes.push(createHash('sha256').update(key+'\n'+r.request().postData()).digest('hex'))
    if(writes.length>1)return r.continue()
    accepted=await read(r.fetch({maxRetries:0}),201)
    await r.abort('failed')
  })
  await btn(p,'确认提交预约').click()
  await expect(p.getByText(/结果尚未确认/)).toBeVisible()
  assert.equal(accepted.status,'RESERVED')
  await p.route(base+api+'reservation-rules',r=>{failures++;return r.abort('internetdisconnected')})
  await visibility(p,true)
  await visibility(p,false)
  await expect(p.getByText('规则暂不可用，已暂停新预约。')).toBeVisible()
  await expect(btn(p,'确认提交预约')).toBeDisabled()
  await expect(p.getByRole('button',{name:'查询空间与座位',includeHidden:true})).toBeDisabled()
  await btn(p,'确认提交预约').evaluate(el=>el.click())
  assert.equal(writes.length,1)
  await expect(btn(p,'原键重试')).toBeEnabled()
  const replay=observe(p,'reservations','POST'),detail=observe(p,'reservations/'+accepted.id)
  await btn(p,'原键重试').click()
  const res=await replay
  assert.equal(res.headers()['idempotency-replayed'],'true')
  assert([200,201].includes(res.status()))
  assert.equal((await read(res,res.status())).id,accepted.id)
  const final=await read(detail)
  assert.equal(final.id,accepted.id)
  assert.equal(final.status,'RESERVED')
  assert.deepEqual(details,[accepted.id])
  assert.equal(writes.length,2)
  assert.equal(writes[0],writes[1])
  assert.equal(failures,1)
  await expect(p.getByRole('status')).toContainText(accepted.id)
  const after=await go(p,'/study/reservations','reservations',{view:'OWN'})
  assert.equal(after.total,before.total+1)
  assert.equal(after.items[0].id,accepted.id)
  console.log('PASS UI-22',accepted.id,'same key+body digest, attempts=2 P05=1 P04=+1')
  await link(card(p,accepted.id),'预约详情').click()
  await cancel(p,accepted)
}
async function rules(browser){
  const ops=await signin(browser,'g1ops'),p=await fresh(browser,ops,1280),q=await fresh(browser,ops,1280)
  const cfg=await ops.call('m2/admin/config')
  assert.equal(cfg.values.reservationMaxHours,4)
  await selectSeat(p,{hours:4})
  const current=await go(q,'/study/search','reservation-rules')
  assert.equal(current.configVersion,cfg.version)
  for(const page of [p,q])await expect(page.getByText(/每次 1 至 4 小时/)).toBeVisible()
  await visibility(q,true)
  const updated=await ops.call('m2/admin/config','PATCH',{expectedVersion:cfg.version,values:{...cfg.values,reservationMaxHours:3}})
  async function verify(page,pending){
    const v=await read(pending)
    assert.equal(v.configVersion,updated.version)
    assert.notEqual(v.configVersion,cfg.version)
    assert.equal(Date.parse(v.effectiveAt),Date.parse(updated.effectiveAt))
    assert.equal(v.rules.maxHours,3)
    assert.equal(v.rules.lateMinutes,15)
    await expect(page.getByText(/每次 1 至 3 小时/)).toBeVisible()
    await expect(page.getByText('规则版本 '+updated.version+' · '+stamp(Date.parse(updated.effectiveAt))+' 生效')).toBeVisible()
    await expect(page.getByText(/到开始后 15 分钟前截止/)).toBeVisible()
  }
  try{
    const active=observe(q,'reservation-rules')
    await visibility(q,false)
    await verify(q,active)
    console.log('PASS P16-06',cfg.version,updated.version,updated.effectiveAt)
    const order=[]
    p.on('request',req=>{
      if(req.url()===base+api+'reservation-rules')order.push('P16')
      if(req.url()===base+api+'reservations'&&req.method()==='POST')order.push('P03')
    })
    p.on('response',r=>{if(r.url()===base+api+'reservations')order.push(r.status())})
    const denied=observe(p,'reservations','POST'),refresh=observe(p,'reservation-rules')
    const started=Date.now()
    await btn(p,'确认提交预约').click()
    const response=await denied
    const error=await response.json()
    assert.equal(response.status(),422)
    assert.equal(error.code,'TIME_RULE_VIOLATION')
    await verify(p,refresh)
    await expect(p.getByRole('alert')).toContainText('所选时段不符合当前规则')
    await p.waitForTimeout(10000)
    assert.deepEqual(order,['P03',422,'P16'])
    await expect(field(p,'预约日期')).toHaveValue(day(1))
    await expect(field(p,'开始时间')).toHaveValue('9')
    await expect(field(p,'预约时长')).toHaveValue('4')
    await expect(p.getByText(day(1)+' 09:00 至 13:00',{exact:true})).toBeVisible()
    console.log('PASS UI-21',error.traceId,error.code,order,Date.now()-started,'ms')
  }finally{
    const restored=await ops.call('m2/admin/config','PATCH',{expectedVersion:updated.version,values:cfg.values})
    assert.deepEqual(restored.values,cfg.values)
  }
}
async function run(){
  const browser=await chromium.launch({executablePath:process.env.G1_CHROME,env:{HOME:process.env.HOME,PATH:process.env.PATH,TMPDIR:process.env.TMPDIR}})
  try{
    for(const name of process.argv.slice(2))await ({rebook,recovery,rules})[name](browser)
  }finally{await browser.close()}
}
run().catch(e=>{console.error(e.name,e.stack.match(/ui_full\w*.cjs:\d+/g));process.exitCode=1})
