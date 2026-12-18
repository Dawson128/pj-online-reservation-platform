// Run only on a disposable HTTPS loopback instance containing demo students.
const {chromium,expect,assert,base,btn,field,signin,selectSeat}=require('./fixtures/ui_full.cjs')
const {createHash}=require('node:crypto')
const {readFileSync}=require('node:fs')
console.log('identity probe',createHash('sha256').update(readFileSync(__filename)).digest('hex'))
async function run(browser,width){
  const page=await signin(browser,'g1student',width)
  const second=await signin(browser,'g1other',width)
  await selectSeat(page,{hour:13})
  let submissions=0
  await page.route(base+'/api/m1/reservations',async route=>{
    if(route.request().method()!=='POST')return route.continue()
    submissions++
    return route.fulfill({status:503,json:{code:'DEPENDENCY_UNAVAILABLE'}})
  })
  await btn(page,'确认提交预约').click()
  await expect(btn(page,'原键重试')).toBeVisible()
  const endpoint=base+'/api/m2/auth/me'
  const who=async p=>(await (await p.request.get(endpoint)).json()).data.userId
  const u=await who(page),v=await who(second)
  assert(u && v && u!==v)
  await page.waitForTimeout(1600)
  await page.route(endpoint,r=>r.fulfill({status:503,json:{code:'DEPENDENCY_UNAVAILABLE'}}),{times:1})
  await page.evaluate(()=>window.dispatchEvent(new Event('focus')))
  await expect(page.getByText('暂时无法核实登录状态')).toBeVisible()
  await expect(btn(page,'原键重试')).toHaveCount(0)
  // A different user has signed in from another tab of the same browser.
  await page.context().clearCookies()
  await page.context().addCookies(await second.context().cookies(base))
  const result=page.waitForResponse(r=>r.url()===endpoint)
  await page.getByRole('button',{name:/重新连接/}).click()
  assert.equal((await (await result).json()).data.userId,v)
  await expect(field(page,'校内账号')).toBeVisible()
  await expect(page.getByText('原键重试')).toHaveCount(0)
  await expect(page.getByText('确认提交预约')).toHaveCount(0)
  await expect(field(page,'预约日期')).toHaveCount(0)
  assert.equal(submissions,1)
  await page.close()
  await second.close()
  console.log('CHECK switched identity',width,'writes=1 old form absent')
}
async function main(){
  const browser=await chromium.launch({executablePath:process.env.G1_CHROME,env:{HOME:process.env.HOME,PATH:process.env.PATH,TMPDIR:process.env.TMPDIR}})
  try {for(const width of [1280,390])await run(browser,width)}
  finally {await browser.close()}
  console.log('PASS UI-32')
}
main().catch(e=>{console.error(e.name,e.stack.match(/(?:identity_probe|ui_full)[.]cjs:\d+/g));process.exitCode=1})
