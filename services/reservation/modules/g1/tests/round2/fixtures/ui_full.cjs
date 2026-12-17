// Only for disposable, freshly seeded demo.sql + due.sql environments. Destroy fixture DB after use.
const { chromium } = require('playwright')
const { expect } = require('@playwright/test')
const assert = require('node:assert/strict')
const { randomUUID } = require('node:crypto')
const base = process.env.G1_E2E_ORIGIN
const password = process.env.G5_BOOTSTRAP_PASSWORD
if (!/^https:\/\/127\.0\.0\.1:\d+$/.test(base) || process.env.G1_REAL_E2E !== '1' || !password)
  throw Error('Dedicated loopback fixture required')
const api = '/api/m1/'
const now = () => process.env.G1_UI_AT ? Date.parse(process.env.G1_UI_AT) : Date.now()
const stamp = ms => new Date(ms+28800000).toISOString().slice(0,19).replace('T',' ')
const day = n => stamp(now()+n*86400000).slice(0,10)
const btn = (p,name) => p.getByRole('button',{name,exact:true})
const link = (p,name) => p.getByRole('link',{name,exact:true})
const field = (p,name) => p.getByLabel(name,{exact:name==='密码'||name==='校内账号'})
const card = (p,id) => p.getByRole('article').filter({hasText:id})
const observe = (p,path,method='GET',query={}) => p.waitForResponse(r=>{
  const url = new URL(r.url())
  return url.pathname === api+path && r.request().method()===method &&
    Object.entries(query).every(([k,v])=>url.searchParams.get(k)===v)
})
async function read(res,status=200){
  const r=await res, out=await r.json()
  console.log(stamp(now()),r.status(),new URL(r.url()).pathname,out.traceId,out.code||'')
  assert.equal(r.status(),status)
  assert(out.traceId)
  return out.data
}
async function go(p,path,target,query){
  const pending=observe(p,target,'GET',query)
  await p.goto(base+path)
  return read(pending)
}
async function signin(browser,name,width=1280){
  const p=await browser.newPage({ignoreHTTPSErrors:true,timezoneId:'Asia/Shanghai',serviceWorkers:'block',viewport:{width,height:860}})
  await p.route('**/*',r=>new URL(r.request().url()).origin===base?r.continue():r.abort())
  p.setDefaultTimeout(9000)
  if(process.env.G1_UI_AT)await p.clock.setFixedTime(now())
  await p.goto(base+'/login')
  await field(p,'校内账号').fill(name)
  await field(p,'密码').fill(password)
  const login=p.waitForResponse(r=>r.url().endsWith('/auth/login'))
  await btn(p,'登录校园空间').click()
  const csrf=(await (await login).json()).data.csrfToken
  await p.waitForURL(base+'/')
  p.call=async (path,method='GET',data,status=200)=>read(p.request.fetch(base+'/api/'+path,{
    method,data,maxRedirects:0,headers:method==='GET'?{}:{'X-CSRF-Token':csrf,'Idempotency-Key':randomUUID()}
  }),status)
  return p
}
async function fresh(browser,ops,width,roles){
  const template=(await ops.call('m2/admin/accounts?pageSize=100')).items.find(t=>t.userCode==='g1student')
  const userCode='g1ui'+randomUUID().slice(0,8)
  await ops.call('m2/admin/accounts','POST',{userCode,displayName:userCode,email:userCode+'@example.test',
    departmentId:template.departmentId,initialPassword:password,roleIds:roles||template.roleIds},201)
  return signin(browser,userCode,width)
}
async function layout(p,...locators){
  for(const loc of locators){
    await expect(loc).toBeVisible()
    assert(await loc.evaluate(el=>{
      const box=el.getBoundingClientRect()
      return box.left>=-0.5 && box.right<=innerWidth+0.5 && document.documentElement.scrollWidth<=innerWidth
    }))
  }
}
async function selectSeat(p,{date=day(1),hour=9,hours=1,room=1,seatCode=''}={}){
  await go(p,'/study/search','reservation-rules')
  await field(p,'预约日期').fill(date)
  await field(p,'开始时间').selectOption(String(hour))
  await field(p,'预约时长').selectOption(String(hours))
  await field(p,'座位编号').fill('TEST-'+room+'-'+seatCode)
  const query=btn(p,'查询空间与座位')
  await layout(p,query,field(p,'预约日期'),field(p,'开始时间'),field(p,'预约时长'))
  await query.click()
  const seat=btn(p,'选择座位').first()
  await layout(p,seat)
  await seat.click()
  await layout(p,btn(p,'确认提交预约'),p.getByText('确认预约',{exact:true}))
}
async function book(p){
  const pending=observe(p,'reservations','POST')
  await btn(p,'确认提交预约').click()
  const row=await read(pending,201)
  assert.equal(row.status,'RESERVED')
  await expect(p.getByRole('status')).toContainText(row.id)
  await link(p,'查看预约详情').click()
  const one=card(p,row.id)
  await expect(one).toContainText(row.seatCode)
  await expect(one).toContainText(row.roomName)
  await layout(p,one,one.getByText(row.id,{exact:true}),one.getByText('签到截止',{exact:true}))
  return row
}
async function cancel(p,row){
  await layout(p,field(p,'取消原因'),btn(p,'取消预约'))
  await field(p,'取消原因').fill('本机测试取消')
  const pending=observe(p,'reservations/'+row.id+'/cancel','POST')
  await btn(p,'取消预约').click()
  const current=await read(pending)
  assert.equal(current.status,'CANCELLED_USER')
  assert.equal(current.id,row.id)
  await expect(card(p,row.id)).toContainText('本人取消')
}
async function empty(p){
  await go(p,'/study/reservations','reservations',{view:'OWN'})
  await field(p,'预约日期').fill(day(1))
  const pending=observe(p,'reservations','GET',{view:'OWN'})
  await btn(p,'重置筛选').click()
  const r=await pending
  for(const key of ['date','roomId','status'])assert(!new URL(r.url()).searchParams.has(key))
  assert.equal((await read(r)).total,0)
  await expect(p.getByText(/无本人历史/)).toBeVisible()
  await expect(link(p,'查找自习座位')).toHaveAttribute('href','/study/search')
  await expect(link(p,'查找自习座位')).toBeVisible()
  await expect(p.getByRole('alert')).toHaveCount(0)
  console.log('PASS UI-18')
}
async function stats(browser,row){
  const m=await signin(browser,'g1review')
  await go(m,'/statistics','statistics')
  const pending=observe(m,'statistics','GET',{startDate:day(0),endDate:day(0),roomId:row.roomId})
  await field(m,'空间').selectOption(row.roomId)
  const items=(await read(pending)).rows.items
  assert.equal(items.length,1)
  assert.equal(items[0].roomId,row.roomId)
  assert.equal(items[0].checkedInCount,1)
  await expect(card(m,row.roomCode).locator('dt').filter({hasText:'已签到'}).locator('+ dd')).toHaveText('1')
  await expect(m.getByText(/签到仅表示完成签到，不代表实际在座时长/)).toBeVisible()
  assert(!/实际在座人数/.test(await m.locator('body').innerText()))
  console.log('PASS UI-25')
}
async function checkin(browser){
  assert(new Date(now()).getUTCMinutes()>=45,'Run at :45 to :58')
  const ops=await signin(browser,'g1ops'),display=await signin(browser,'g1room')
  for(const width of [1280,390]){
    const p=await fresh(browser,ops,width)
    if(width===1280)await empty(p)
    const room=width===1280?1:2
    await selectSeat(p,{room})
    const a=await book(p)
    await cancel(p,a)
    const next=(Math.floor(now()/3600000)+1)*3600000
    await selectSeat(p,{room,date:stamp(next).slice(0,10),hour:Number(stamp(next).slice(11,13))})
    const b=await book(p)
    assert.equal(b.roomCode,'TEST-'+room)
    assert.notEqual(a.id,b.id)
    await link(p,'预约签到').click()
    await layout(p,field(p,'教室签到码'),btn(p,'确认签到'))
    await display.goto(base+'/rooms/'+b.roomId+'/display')
    const code=await display.locator('.code').innerText()
    assert(code.length===8)
    await field(p,'教室签到码').fill('ABCDEF😀')
    await expect(btn(p,'确认签到')).toBeDisabled()
    await field(p,'教室签到码').fill('ABCDEFG😀')
    await expect(btn(p,'确认签到')).toBeEnabled()
    await field(p,'教室签到码').fill(code)
    if(process.env.G1_UI_AT){
      await p.clock.setFixedTime(next+900000)
      await expect(btn(p,'确认签到')).toBeDisabled()
      await p.clock.setFixedTime(now())
      await expect(btn(p,'确认签到')).toBeEnabled()
      console.log('CHECK local checkin deadline and Unicode',width)
    }
    const pending=observe(p,'reservations/'+b.id+'/check-in','POST')
    await btn(p,'确认签到').click()
    const checked=await read(pending)
    assert.equal(checked.status,'CHECKED_IN')
    assert.equal(checked.id,b.id)
    assert(Date.parse(checked.checkedInAt)>=next-900000 && Date.parse(checked.checkedInAt)<next+900000)
    await expect(card(p,b.id)).toContainText('已签到')
    assert(!/实际在座/.test(await card(p,b.id).innerText()))
    const history=await go(p,'/study/reservations','reservations',{view:'OWN'})
    assert.equal(history.total,2)
    for(const [r,status] of [[a,'本人取消'],[b,'已签到']]){
      const item=card(p,r.id)
      await expect(item).toContainText(status)
      await expect(item).toContainText(r.seatCode)
      await layout(p,item,link(item,'预约详情'))
    }
    assert(!/实际在座/.test(await card(p,b.id).innerText()))
    console.log('CHECK UI-10',width,a.id,b.id,checked.checkedInAt)
    if(width===1280)await stats(browser,b)
  }
  console.log('PASS UI-10')
}
async function run(){
  const browser=await chromium.launch({executablePath:process.env.G1_CHROME,env:{HOME:process.env.HOME,PATH:process.env.PATH,TMPDIR:process.env.TMPDIR}})
  try{
    for(const name of process.argv.slice(2))await ({checkin})[name](browser)
  }finally{await browser.close()}
}
if(require.main===module)run().catch(e=>{console.error(e.name,e.stack.match(/ui_full.cjs:\d+/g));process.exitCode=1})
module.exports={chromium,expect,assert,randomUUID,base,api,stamp,day,btn,link,field,card,observe,read,go,signin,fresh,layout,selectSeat,book,cancel}
