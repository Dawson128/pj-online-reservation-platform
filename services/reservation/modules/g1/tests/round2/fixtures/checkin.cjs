// Dedicated local fixture only. Run between :45 and :58 in Asia/Shanghai.
const { chromium } = require('playwright')
const assert = require('node:assert/strict')
const base = process.env.G1_E2E_ORIGIN || 'https://127.0.0.1:15173'
if (!/^https:\/\/127\.0\.0\.1:\d+$/.test(base)) throw Error('Loopback origin required')
async function signin(browser, name) {
  const page = await browser.newPage({ ignoreHTTPSErrors: true, timezoneId: 'Asia/Shanghai', serviceWorkers: 'block' })
  await page.route('**/*', route => new URL(route.request().url()).origin === base ? route.continue() : route.abort())
  page.setDefaultTimeout(9000)
  await page.goto(base + '/login')
  await page.getByLabel('校内账号', { exact: true }).fill(name)
  await page.getByLabel('密码', { exact: true }).fill(process.env.G5_BOOTSTRAP_PASSWORD)
  await page.getByRole('button', { name: '登录校园空间' }).click()
  await page.waitForURL(base + '/')
  return page
}

async function run() {
  if (process.env.G1_REAL_E2E !== '1' || !process.env.G5_BOOTSTRAP_PASSWORD) throw Error('Dedicated fixture required')
  const minute = new Date().getUTCMinutes()
  assert(minute >= 45 && minute < 59, 'Run at :45–:58')
  const browser = await chromium.launch({
    executablePath: process.env.G1_CHROME || undefined,
    env: { HOME: process.env.HOME, PATH: process.env.PATH, TMPDIR: process.env.TMPDIR }
  })
  try {
    const user = await signin(browser, 'g1student')
    const display = await signin(browser, 'g1room')
    await user.goto(base + '/study/search')
    await user.getByLabel('区域').fill('东区')
    await user.getByRole('button', { name: '查询空间与座位' }).click()
    await user.getByRole('button', { name: '选择座位' }).first().click()
    const created = user.waitForResponse(r => r.request().method() === 'POST' && r.url().endsWith('/reservations'))
    await user.getByRole('button', { name: '确认提交预约' }).click()
    const response = await created
    assert.equal(response.status(), 201)
    const row = (await response.json()).data
    assert.equal(row.status, 'RESERVED')
    assert.equal(row.roomCode, 'TEST-1')
    await user.getByRole('link', { name: '查看预约详情' }).click()
    await user.getByRole('link', { name: '预约签到' }).click()
    await display.goto(base + '/rooms/' + row.roomId + '/display')
    const code = await display.locator('.code').innerText()
    assert.equal(code.length, 8)
    await user.getByLabel('教室签到码').fill(code)
    const checked = user.waitForResponse(r => r.url().endsWith('/' + row.id + '/check-in'))
    await user.getByRole('button', { name: '确认签到' }).click()
    const answer = await checked
    assert.equal(answer.status(), 200)
    const data = (await answer.json()).data
    assert.equal(data.status, 'CHECKED_IN')
    assert.equal(data.id, row.id)
    assert(Date.parse(data.checkedInAt) >= Date.parse(row.start) - 900000)
    assert(Date.parse(data.checkedInAt) < Date.parse(row.checkinDeadline))
    await user.reload()
    await user.locator('article').getByText('已签到', { exact: true }).waitFor()
    console.log('PASS browser login -> search -> book -> separate room admin display -> check in -> reload CHECKED_IN')
  } finally {
    await browser.close()
  }
}
run().catch(() => { console.error('Check-in scenario failed. Inspect fixture availability and time window.'); process.exitCode = 1 })
