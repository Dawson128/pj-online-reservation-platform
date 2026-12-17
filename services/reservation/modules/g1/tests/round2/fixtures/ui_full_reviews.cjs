// node ui_full_reviews.cjs 1280 and 390 on two separately seeded, disposable instances.
const {chromium,expect,assert,randomUUID,base,stamp,day,btn,link,field,card,observe,read,go,signin,fresh,layout}=require('./ui_full.cjs')
async function apply(p){
  const current=await go(p,'/study/violations','violations',{view:'OWN'})
  const old=current.items.find(x=>x.status==='ACTIVE'&&!x.appealId)
  assert(old)
  const item=card(p,old.id)
  await field(item,'申诉内容').fill('模拟历史误记，请核对原预约。')
  const pending=observe(p,'violations/'+old.id+'/appeals','POST')
  await btn(item,'提交申诉').click()
  const a=await read(pending,201)
  assert.equal(a.violation.id,old.id)
  assert.equal(a.violation.occurredAt,old.occurredAt)
  assert.equal(a.reservation.id,old.reservationId)
  assert.equal(a.status,'PENDING')
  await expect(card(p,a.id)).toContainText('待审核')
  return a
}
async function scoped(browser,pending){
  const ops=await signin(browser,'g1ops')
  const params=new URLSearchParams({start:day(1)+'T09:00:00+08:00',end:day(1)+'T10:00:00+08:00'})
  const room=(await (await signin(browser,'g1room')).call('m1/rooms?'+params)).items.find(v=>v.room.code==='TEST-1').room
  assert.notEqual(room.id,pending.violation.roomId)
  const key='UIREVIEW'+randomUUID().slice(0,8).toUpperCase()
  const grants=['violation:review','violation:read'].map(action=>({action,scope:{kind:'ROOM',roomId:room.id}}))
  const role=await ops.call('m2/admin/roles','POST',{key,name:key,grants},201)
  const p=await fresh(browser,ops,1280,[role.id])
  const list=await go(p,'/admin/appeals','admin/appeals')
  assert(!list.items.some(t=>t.id===pending.id))
  await field(p,'空间 ID').fill(room.id)
  await field(p,'申诉状态').selectOption('PENDING')
  const request=observe(p,'admin/appeals','GET',{roomId:room.id,status:'PENDING'})
  await btn(p,'查询').click()
  assert.equal((await read(request)).total,0)
  await expect(p.getByText('暂无符合条件的申诉')).toBeVisible()
  await expect(field(p,'申诉状态')).toHaveValue('PENDING')
  await expect(btn(p,'清除筛选并刷新')).toBeEnabled()
  await expect(p.getByRole('article')).toHaveCount(0)
  const text=await p.locator('body').innerText()
  for(const value of [pending.id,pending.reservation.roomName,pending.violation.roomId])assert(!text.includes(value))
  console.log('PASS UI-19',room.id,'outside pending',pending.id)
}
async function filter(p,roomId,status){
  await field(p,'空间 ID').fill(roomId)
  await field(p,'违约状态').selectOption(status)
  const pending=observe(p,'violations','GET',{view:'MANAGED',roomId,status})
  await btn(p,'查询').click()
  return read(pending)
}
async function review(browser,width){
  const m=await signin(browser,'g1review',width),u=await signin(browser,'g1student',width)
  const a=await apply(u),v=a.violation
  const list=await go(m,'/admin/appeals','admin/appeals')
  assert(list.items.some(t=>t.id===a.id&&t.status==='PENDING'))
  const counts={P09:0,P12:0,P14:0}
  for(const p of [m,u])p.on('request',r=>{
    const path=new URL(r.url()).pathname
    if(path==='/api/m1/violations')counts.P09++
    if(path==='/api/m1/appeals/'+a.id)counts.P12++
    if(path.endsWith('/correct')&&r.method()==='POST')counts.P14++
  })
  const initial=observe(m,'violations','GET',{view:'MANAGED'})
  await link(m,'查看违约与直接纠错').click()
  await read(initial)
  await expect(m).toHaveURL(base+'/admin/violations')
  const row=(await filter(m,v.roomId,'ACTIVE')).items.find(x=>x.id===v.id)
  assert.equal(row.appealId,a.id)
  assert.equal(typeof row.version,'string')
  const c=card(m,v.id)
  await expect(c.getByText('直接纠错',{exact:true})).toBeVisible()
  await expect(c.getByRole('checkbox',{name:'原预约 '+v.reservationId})).toBeChecked()
  await layout(m,c,btn(c,'确认冲正'))
  const reason='核实误记',evidence=[{kind:'RESERVATION',id:v.reservationId}]
  await field(c,'处理理由').fill(reason)
  await m.waitForTimeout(1600)
  const identity=m.waitForResponse(r=>r.url().endsWith('/api/m2/auth/me'))
  await m.evaluate(()=>window.dispatchEvent(new Event('focus')))
  assert.equal((await identity).status(),200)
  await expect(field(c,'处理理由')).toHaveValue(reason)
  console.log('CHECK correction reason retained after focus')
  const correction=observe(m,'admin/violations/'+v.id+'/correct','POST')
  const refresh=observe(m,'violations','GET',{roomId:v.roomId,view:'MANAGED',status:'ACTIVE'})
  await btn(c,'确认冲正').click()
  const response=await correction
  assert.deepEqual(response.request().postDataJSON(),{reason,expectedVersion:row.version,evidence})
  const updated=await read(response)
  assert.equal(updated.status,'CORRECTED')
  assert.equal(updated.id,v.id)
  assert(!(await read(refresh)).items.some(x=>x.id===v.id))
  await expect(c).toHaveCount(0)
  await expect(m.getByRole('status')).toContainText('已冲正违约 '+v.id)
  await m.reload()
  for(const p of [m,u]){
    const records=p===m?await filter(m,v.roomId,'CORRECTED'):await go(p,'/study/violations','violations',{view:'OWN'})
    const current=records.items.find(x=>x.id===v.id)
    assert.equal(current.status,'CORRECTED')
    assert.equal(current.occurredAt,v.occurredAt)
    assert.equal(current.correction.reason,reason)
    assert.deepEqual(current.correction.evidence,evidence)
    const item=card(p,v.id)
    await expect(item).toContainText(reason)
    await expect(item).toContainText('预约 · '+v.reservationId)
    await expect(item.getByRole('button',{name:/提交申诉|确认冲正/})).toHaveCount(0)
    const final=await go(p,'/appeals/'+a.id,'appeals/'+a.id)
    assert.equal(final.status,'CORRECTED')
    assert.equal(final.violation.occurredAt,v.occurredAt)
    assert.equal(final.violation.correction.reason,reason)
    assert.deepEqual(final.violation.correction.evidence,evidence)
    const appeal=card(p,a.id)
    await expect(appeal).toContainText('已冲正')
    await expect(appeal).toContainText(reason)
    await expect(appeal).toContainText('预约 · '+v.reservationId)
    await expect(appeal).toContainText(stamp(Date.parse(v.occurredAt)))
    await expect(appeal).not.toContainText('待审核')
    await expect(appeal.getByRole('button',{name:/确认冲正|提交审核决定/})).toHaveCount(0)
    await layout(p,appeal)
    console.log('CHECK',p===u?'U':'M',v.id,row.version,current.version,v.reservationId,a.id,a.version,final.version)
  }
  assert.equal(counts.P14,1)
  console.log('CHECK UI-28 width',width,'CORRECTED',counts)
}
async function run(){
  const browser=await chromium.launch({executablePath:process.env.G1_CHROME,env:{HOME:process.env.HOME,PATH:process.env.PATH,TMPDIR:process.env.TMPDIR}})
  try{
    if(process.argv[2]==='scoped')return await scoped(browser,await apply(await signin(browser,'g1other')))
    const width=Number(process.argv[2])
    assert([1280,390].includes(width))
    await review(browser,width)
  }finally{await browser.close()}
}
run().catch(e=>{console.error(e.name,e.stack.match(/ui_full\w*.cjs:\d+/g));process.exitCode=1})
