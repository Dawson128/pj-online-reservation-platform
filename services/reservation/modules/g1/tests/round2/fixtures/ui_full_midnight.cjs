// Use clock_lab.clock() on a disposable environment before running this file.
const {chromium,expect,assert,base,api,day,stamp,observe,read,signin}=require('./ui_full.cjs')
const {execFileSync}=require('node:child_process')
const midnight=Date.parse(day(2)+'T00:00:00+08:00')
function setDb(ms){
  execFileSync('python3',['-B','-c',`from clock_lab import *
t=datetime.fromtimestamp(int(sys.argv[1])/1000,tz)
at(t)
assert sql('set search_path=m1,pg_catalog; select floor(extract(epoch from clock_timestamp())*1000)')==sys.argv[1]`,String(ms)],{cwd:__dirname,stdio:'inherit'})
}
function visibility(p,hidden){
  return p.evaluate(value=>{
    Object.defineProperty(document,'hidden',{configurable:true,value})
    Object.defineProperty(document,'visibilityState',{configurable:true,value:value?'hidden':'visible'})
    document.dispatchEvent(new Event('visibilitychange'))
  },hidden)
}
async function midnightTest(browser){
  const p=await signin(browser,'g1room')
  const query=new URLSearchParams({start:day(3)+'T09:00:00+08:00',end:day(3)+'T10:00:00+08:00'})
  const room=(await p.call('m1/rooms?'+query)).items[0].room
  const target='rooms/'+room.id+'/display-code'
  const start=midnight-130000
  await p.clock.install({time:start-10000})
  await p.clock.pauseAt(start)
  let count=0,old
  p.on('request',r=>{if(r.url()===base+api+target)count++})
  async function check(time,n,trigger){
    setDb(time)
    const pending=observe(p,target)
    await trigger()
    const res=await pending
    assert(res.headers()['cache-control'].includes('no-store'))
    const data=await read(res)
    assert.equal(data.roomId,room.id)
    assert.equal(data.date,stamp(time).slice(0,10))
    assert.equal(await p.evaluate(()=>Date.now()),time)
    assert.equal(count,n)
    assert(data.code.length===8)
    if(!old)old=data.code
    assert((old===data.code)===(time<midnight))
    await expect(p.getByText(data.date+' · 当日签到码')).toBeVisible()
    await expect.poll(async()=>p.locator('.code').evaluate(el=>el.textContent.length===8)).toBe(true)
    assert(await p.locator('.code').evaluate((el,expected)=>el.textContent===expected,data.code))
    console.log('CHECK P08',stamp(time),count,'page matches=true')
  }
  await check(start,1,()=>p.goto(base+'/rooms/'+room.id+'/display'))
  for(const n of [2,3]){
    await p.clock.runFor(29999)
    assert.equal(count,n-1)
    await check(start+(n-1)*30000,n,()=>p.clock.runFor(1))
  }
  await visibility(p,true)
  await expect(p.locator('.code')).toHaveCount(0)
  await p.clock.runFor(60000)
  assert.equal(count,3)
  await check(midnight-10000,4,()=>visibility(p,false))
  await p.clock.runFor(9999)
  assert.equal(count,4)
  await check(midnight,5,()=>p.clock.runFor(1))
  console.log('PASS UI-08')
  console.log('PASS P08-08')
}
async function run(){
  const browser=await chromium.launch({executablePath:process.env.G1_CHROME,env:{HOME:process.env.HOME,PATH:process.env.PATH,TMPDIR:process.env.TMPDIR}})
  try{await midnightTest(browser)}finally{await browser.close()}
}
run().catch(e=>{console.error(e.name,e.stack.match(/ui_full\w*.cjs:\d+/g));process.exitCode=1})
