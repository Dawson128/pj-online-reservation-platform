// Synthetic dedicated stack only. Codes, credentials and request bodies stay in memory.
const {chromium,expect,assert,randomUUID,base,signin,btn,field,go,observe,read,layout}=require('../../round2/fixtures/ui_full.cjs')
const {execFileSync}=require('node:child_process')
const path=require('node:path')
const start=Date.parse(process.env.G1_WINDOW_START), opening=start-900000, deadline=start+900000
assert(Number.isFinite(start))
function bridge(data){return JSON.parse(execFileSync('python3',['-B',path.join(__dirname,'window_bridge.py')],{input:JSON.stringify(data),encoding:'utf8'}))}
function time(t){bridge({action:'clock',time:t})}
const facts=r=>bridge({action:'facts',id:r.id})
async function auth(browser,name,width){
  // signin's public API helper checks exact HTTP status but intentionally discards error bodies.
  const p=await browser.newPage({ignoreHTTPSErrors:true,timezoneId:'Asia/Shanghai',serviceWorkers:'block',viewport:{width,height:860}})
  await p.route('**/*',r=>new URL(r.request().url()).origin===base?r.continue():r.abort())
  p.setDefaultTimeout(10000)
  await p.goto(base+'/login')
  await field(p,'校内账号').fill(name)
  await field(p,'密码').fill(process.env.G5_BOOTSTRAP_PASSWORD)
  const logged=p.waitForResponse(r=>r.url().endsWith('/auth/login'))
  await btn(p,'登录校园空间').click()
  const csrf=(await (await logged).json()).data.csrfToken
  await p.waitForURL(base+'/')
  p.req=async(url,method='GET',data,statuses=[200])=>{
    const response=await p.request.fetch(base+'/api/'+url,{method,data,maxRedirects:0,
      headers:method==='GET'?{}:{'X-CSRF-Token':csrf,'Idempotency-Key':randomUUID()}})
    const body=await response.json()
    assert(statuses.includes(response.status()),'unexpected HTTP '+response.status()+' '+body.code)
    assert(body.traceId)
    if(response.status()>=400)assert(!body.data)
    return {status:response.status(),...body}
  }
  return p
}
async function main(){
 const browser=await chromium.launch({executablePath:process.env.G1_CHROME})
 try{
  const ops=await auth(browser,'g1ops',1280), admin=await auth(browser,'g1room',1280)
  const accounts=(await ops.req('m2/admin/accounts?pageSize=100')).data.items
  const model=accounts.find(a=>a.userCode==='g1student')
  const rooms=(await admin.req('m1/admin/rooms?pageSize=100')).data.items
  for(const width of [1280,390]){
   const room=rooms.find(r=>r.code==='TEST-'+(width===1280?1:2))
   assert(room)
   const seats=(await admin.req('m1/admin/seats?roomId='+room.id+'&pageSize=100')).data.items
   let sequence=0
   async function fixture(createdAt=start-3600000){
    time(createdAt)
    const userCode='g1win'+randomUUID().slice(0,8)
    const account=(await ops.req('m2/admin/accounts','POST',{userCode,displayName:userCode,
      email:userCode+'@example.test',departmentId:model.departmentId,
      initialPassword:process.env.G5_BOOTSTRAP_PASSWORD,roleIds:model.roleIds},[201])).data
    const p=await auth(browser,userCode,width)
    const seat=seats[sequence++]
    assert(seat,'fixture exhausted room seats')
    const row=(await p.req('m1/reservations','POST',{seatId:seat.id,start:new Date(start).toISOString(),end:new Date(start+3600000).toISOString()},[201])).data
    const secret=(await admin.req('m1/rooms/'+room.id+'/display-code')).data.code
    assert(typeof secret==='string'&&secret.length===8)
    let submissions=0
    p.on('request',r=>{if(r.method()==='POST'&&r.url().endsWith('/check-in'))submissions++})
    return {p,row,secret,account,userCode,seat,path:'reservations/'+row.id,count:()=>submissions}
   }
   async function open(f,t=opening-1000,local=t){
    time(t)
    await f.p.clock.install({time:local-10000})
    await f.p.clock.pauseAt(local)
    const row=await go(f.p,'/study/'+f.path+'/checkin',f.path)
    assert.equal(row.id,f.row.id)
    await field(f.p,'教室签到码').fill(f.secret)
    return row
   }
   async function focus(f){
    const next=observe(f.p,f.path)
    await f.p.evaluate(()=>window.dispatchEvent(new Event('focus')))
    return read(next)
   }
   async function submit(f,t){
    await expect(btn(f.p,'确认签到')).toBeEnabled()
    const next=observe(f.p,f.path+'/check-in','POST')
    await btn(f.p,'确认签到').click()
    const result=await read(next)
    assert.equal(result.status,'CHECKED_IN')
    assert.equal(Date.parse(result.checkedInAt),t)
    assert.equal(f.count(),1)
    const after=facts(f.row)
    assert.equal(after.checkins,1)
    assert.equal(after.violations,0)
    await expect(f.p.getByRole('article')).toContainText('已签到')
   }
   async function noEffect(f,operation){
    const before=facts(f.row)
    await operation()
    assert.deepEqual(facts(f.row),before,'refused operation changed reservation/source/history/success events')
   }
   const pass=n=>console.log('PASS F-W'+String(n).padStart(2,'0'),width)
   {
    const f=await fixture();const initial=await open(f)
    assert(!initial.allowedActions.includes('reservation:checkin'))
    await expect(f.p.getByText(/当前无法签到/)).toBeVisible()
    await expect(btn(f.p,'确认签到')).toBeDisabled()
    await layout(f.p,field(f.p,'教室签到码'),btn(f.p,'确认签到'))
    await noEffect(f,async()=>{
      const r=await f.p.req('m1/'+f.path+'/check-in','POST',{expectedVersion:f.row.version,roomCode:f.secret},[422])
      assert.equal(r.code,'CHECKIN_WINDOW_CLOSED')
    })
    pass(1);await f.p.close()
   }
   for(const n of [2,3]){
    const f=await fixture();await open(f)
    await expect(btn(f.p,'确认签到')).toBeDisabled()
    time(opening)
    const pending=observe(f.p,f.path)
    await f.p.clock.runFor(1000)
    assert((await read(pending)).allowedActions.includes('reservation:checkin'))
    assert((await field(f.p,'教室签到码').inputValue())===f.secret,'prefill lost')
    await submit(f,opening)
    pass(n);await f.p.close()
   }
   {
    const f=await fixture();await open(f)
    // A real background tab changes visibility; foregrounding must trigger a new read.
    const background=await browser.newPage();await background.goto('about:blank');await background.bringToFront()
    time(opening+1000);await f.p.clock.setSystemTime(opening+1000)
    await f.p.bringToFront();const latest=await focus(f)
    assert(latest.allowedActions.includes('reservation:checkin'))
    assert((await field(f.p,'教室签到码').inputValue())===f.secret,'focus lost input')
    await submit(f,opening+1000)
    pass(4);await background.close();await f.p.close()
   }
   for(const skew of [-300000,300000]){
    const f=await fixture();await open(f,opening-1000,opening-1000+skew)
    await expect(btn(f.p,'确认签到')).toBeDisabled()
    await noEffect(f,()=>f.p.req('m1/'+f.path+'/check-in','POST',{expectedVersion:f.row.version,roomCode:f.secret},[422]))
    time(opening);await f.p.clock.setSystemTime(opening+skew)
    assert((await focus(f)).allowedActions.includes('reservation:checkin'))
    await expect(btn(f.p,'确认签到')).toBeEnabled()
    // Leave the page stale at its valid local time while the server crosses deadline.
    time(deadline)
    const next=observe(f.p,f.path+'/check-in','POST')
    await btn(f.p,'确认签到').click()
    const response=await next,body=await response.json()
    assert([409,422].includes(response.status()))
    assert(['CHECKIN_WINDOW_CLOSED','STATE_CONFLICT','VERSION_CONFLICT'].includes(body.code))
    assert.equal(facts(f.row).checkins,0)
    assert.equal(facts(f.row).checkedInAt,null)
    console.log('CHECK W05 skew minutes',skew/60000,'server opening and deadline authoritative')
    await f.p.close()
   }
   // A fast clock must not hide actions that the server has just granted.
   for(const skew of [300000,-300000]){
    const late=await fixture()
    await open(late,deadline-300000,deadline-300000+skew)
    await submit(late,deadline-300000)
    await late.p.close()
    const early=await fixture()
    time(start-300000)
    await early.p.clock.install({time:start-310000+skew})
    await early.p.clock.pauseAt(start-300000+skew)
    const details=await go(early.p,'/study/'+early.path,early.path)
    assert(details.allowedActions.includes('reservation:cancel'))
    await field(early.p,'取消原因').fill('合成时钟边界验证')
    const cancelled=observe(early.p,early.path+'/cancel','POST')
    await btn(early.p,'取消预约').click()
    assert.equal((await read(cancelled)).status,'CANCELLED_USER')
    await early.p.close()
    console.log('CHECK W05 legal last five minutes',width,skew/60000)
   }
   pass(5)
   {
    const f=await fixture();await open(f)
    let release,started,finished
    const held=new Promise(r=>release=r), ready=new Promise(r=>started=r)
    const done=new Promise(r=>finished=r)
    let first=true
    const pattern='**/api/m1/'+f.path
    await f.p.route(pattern,async route=>{
      if(!first)return route.continue()
      first=false
      const old=await route.fetch();const oldBody=await old.json()
      assert(!oldBody.data.allowedActions.includes('reservation:checkin'))
      started();await held
      try{await route.fulfill({response:old})}catch(e){/* Expected if fetch abort reached transport. */}finally{finished()}
    })
    await f.p.evaluate(()=>window.dispatchEvent(new Event('focus')));await ready
    time(opening)
    const fresh=observe(f.p,f.path)
    await f.p.clock.runFor(1000)
    assert((await read(fresh)).allowedActions.includes('reservation:checkin'))
    release()
    await done;await f.p.unroute(pattern)
    await expect(btn(f.p,'确认签到')).toBeEnabled()
    assert((await field(f.p,'教室签到码').inputValue())===f.secret,'reordered response lost input')
    await submit(f,opening)
    pass(6);await f.p.close()
   }
   {
    const f=await fixture();await open(f)
    let faults=0
    const pattern='**/api/m1/'+f.path
    await f.p.route(pattern,r=>{faults++;return r.fulfill({status:503,contentType:'application/json',body:JSON.stringify({code:'TEST_UNAVAILABLE',traceId:randomUUID()})})})
    time(opening);await f.p.clock.runFor(1000)
    await expect(f.p.getByRole('alert')).toContainText('服务暂不可用')
    await expect(btn(f.p,'重新加载')).toBeVisible()
    assert(faults>=1);assert.equal(f.count(),0)
    await f.p.unroute(pattern)
    const retry=observe(f.p,f.path);await btn(f.p,'重新加载').click()
    assert((await read(retry)).allowedActions.includes('reservation:checkin'))
    assert((await field(f.p,'教室签到码').inputValue())===f.secret,'retry lost prefill')
    await submit(f,opening)
    pass(7);await f.p.close()
   }
   {
    const f=await fixture();await open(f,opening)
    await expect(btn(f.p,'确认签到')).toBeEnabled()
    const endpoint='m2/admin/accounts/'+f.account.id+'/roles'
    const current=(await ops.req('m2/admin/accounts/'+f.account.id)).data
    const removed=(await ops.req(endpoint,'PUT',{expectedVersion:current.version,roleIds:[]})).data
    try{
      // App's focus listener restores /auth/me as well. Its 401 can unmount the
      // detail view and abort the parallel reservation read before any response.
      const expired=f.p.waitForResponse(r=>r.request().method()==='GET'&&
        ['/api/m2/auth/me','/api/m1/'+f.path].includes(new URL(r.url()).pathname)&&r.status()===401)
      await f.p.evaluate(()=>window.dispatchEvent(new Event('focus')))
      const response=await expired,body=await response.json()
      assert.equal(response.status(),401);assert.equal(body.code,'UNAUTHENTICATED')
      console.log('CHECK W08 focus rejection',new URL(response.url()).pathname,response.status(),body.code)
      await f.p.waitForURL(url=>url.pathname==='/login')
      await expect(btn(f.p,'登录校园空间')).toBeVisible()
      await expect(btn(f.p,'确认签到')).toHaveCount(0)
      await noEffect(f,async()=>{
        const stale=await f.p.req('m1/'+f.path+'/check-in','POST',{expectedVersion:f.row.version,roomCode:f.secret},[401])
        assert.equal(stale.code,'UNAUTHENTICATED')
        // G5 revokes existing sessions on role changes. Re-authentication must also
        // read the new empty grants rather than resurrect the previous permission.
        const currentSession=await auth(browser,f.userCode,width)
        try{
          const denied=await currentSession.req('m1/'+f.path+'/check-in','POST',{expectedVersion:f.row.version,roomCode:f.secret},[403])
          assert.equal(denied.code,'FORBIDDEN')
        }finally{await currentSession.close()}
      })
      assert.equal(facts(f.row).checkins,0)
      console.log('CHECK W08 revoked session=401, fresh session without grants=403, no business effects')
    }finally{await ops.req(endpoint,'PUT',{expectedVersion:removed.version,roleIds:current.roleIds})}
    pass(8);await f.p.close()
   }
   // Three independent records preserve a clickable pre-deadline page for late requests.
   for(const delta of [-1,0,1]){
    const f=await fixture();await open(f,deadline-1000)
    await expect(btn(f.p,'确认签到')).toBeEnabled()
    time(deadline+delta)
    if(delta<0)await submit(f,deadline-1)
    else{
      const pending=observe(f.p,f.path+'/check-in','POST')
      await btn(f.p,'确认签到').click()
      const response=await pending,body=await response.json()
      assert([409,422].includes(response.status()))
      assert(['CHECKIN_WINDOW_CLOSED','STATE_CONFLICT','VERSION_CONFLICT'].includes(body.code))
      const result=facts(f.row)
      assert.equal(result.checkedInAt,null);assert.equal(result.checkins,0)
      await expect(btn(f.p,'确认签到')).toHaveCount(0)
    }
    console.log('CHECK W10 deadline delta milliseconds',delta)
    await f.p.close()
   }
   pass(10)
   {
    // Maintenance qualification is tied to real G5 time. This record is created
    // at real time so its later real-time release cannot precede claim creation.
    const f=await fixture(Date.now());await open(f,opening)
    f.secret=(await admin.req('m1/rooms/'+room.id+'/display-code')).data.code
    await field(f.p,'教室签到码').fill(f.secret)
    async function enabled(value){
      // G4 impact preview qualifications use real G5 time; align only this maintenance call.
      bridge({action:'clock',time:Date.now(),moving:true})
      const endpoint='m1/admin/rooms/'+room.id
      const current=(await admin.req(endpoint)).data
      const seat=(await admin.req('m1/admin/seats/'+f.seat.id)).data
      const preview=(await admin.req(endpoint+'/impact-preview','POST',{expectedVersion:current.version,change:{kind:'SEAT_UPDATE',seatId:f.seat.id,values:{enabled:value}}})).data
      await admin.req('m1/admin/seats/'+f.seat.id,'PATCH',{expectedVersion:seat.version,roomVersion:current.version,impactToken:preview.token,values:{enabled:value}})
      time(opening)
    }
    await enabled(false)
    try{
      assert.equal((await focus(f)).status,'CANCELLED_SYSTEM')
      await expect(f.p.getByRole('article')).toContainText('系统取消')
      await expect(btn(f.p,'确认签到')).toHaveCount(0)
      await noEffect(f,async()=>{
        const current=(await f.p.req('m1/'+f.path)).data
        const refused=await f.p.req('m1/'+f.path+'/check-in','POST',{expectedVersion:current.version,roomCode:f.secret},[409])
        assert.equal(refused.code,'STATE_CONFLICT')
      })
      assert.equal(facts(f.row).checkins,0)
    }finally{await enabled(true)}
    pass(9);await f.p.close()
   }
  }
 }finally{await browser.close()}
}
main().catch(e=>{console.error('FAIL W browser regression',e.name,String(e.message||'').split('\n')[0],e.stack?.match(/window_final.cjs:\d+/g));process.exitCode=1})
