import { expect, test, type Page, type Response } from '@playwright/test'

// Only for the isolated local stack with g1student, g1other, g1review and g1room.
// Set G1_REAL_E2E=1, G5_BOOTSTRAP_PASSWORD and G1_VIOLATION_IDS (two fresh comma-separated IDs).
// Run only g1-real.spec.ts with one worker. Optional G1_UI_EVIDENCE stores non-secret pages.
const origin = process.env.G1_E2E_ORIGIN ?? 'https://127.0.0.1:15173'
if (!/^https:\/\/127\.0\.0\.1:[0-9]+$/.test(origin)) throw new Error('G1 E2E requires a loopback HTTPS origin')
const violations = (process.env.G1_VIOLATION_IDS ?? '').split(',')
const appealText = '本机联调，请核对原预约和签到截止时间。'
const shanghaiStamp = (ms: number) => new Date(ms + 8 * 3600000).toISOString().slice(0, 19).replace('T', ' ')
const today = () => shanghaiStamp(Date.now()).slice(0, 10)
const tomorrow = () => shanghaiStamp(Date.now() + 86400000).slice(0, 10)

test.skip(process.env.G1_REAL_E2E !== '1', 'Requires a dedicated G1 integration stack')
test.use({ baseURL: origin, timezoneId: 'Asia/Shanghai', ignoreHTTPSErrors: true,
  trace: 'off', screenshot: 'off', video: 'off', serviceWorkers: 'block' })

test.beforeEach(async ({ page }) => {
  await page.context().route('**/*', route =>
    new URL(route.request().url()).origin === origin ? route.continue() : route.abort())
})

async function login(page: Page, user: 'g1student' | 'g1other' | 'g1review' | 'g1room') {
  const password = process.env.G5_BOOTSTRAP_PASSWORD
  if (!password) throw new Error('Missing local fixture credentials')
  await page.goto('/login')
  await page.getByLabel('校内账号', { exact: true }).fill(user)
  await page.getByLabel('密码', { exact: true }).fill(password)
    .catch(() => { throw new Error('Password field unavailable') })
  await page.getByRole('button', { name: '登录校园空间' }).click()
  await expect(page).toHaveURL(origin + '/')
}

async function logout(page: Page) {
  await page.getByRole('button', { name: '退出', exact: true }).click()
  await expect(page).toHaveURL(/\/login/)
}

function nav(page: Page, name: string) {
  return page.getByRole('navigation').getByRole('link', { name, exact: true }).click()
}

async function layout(page: Page, name: string) {
  const width = page.viewportSize()!.width
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth), { message: name }).toBeLessThanOrEqual(width)
  const folder = process.env.G1_UI_EVIDENCE
  if (folder && !page.url().includes('/rooms/') && !(await page.locator('input[type=password], .code').count())) {
    await page.screenshot({ path: folder + '/' + name + '-' + width + '.png', fullPage: true,
      animations: 'disabled', mask: [page.locator('.account-controls')] })
  }
}

async function search(page: Page, date: string, hour = '09:00') {
  await nav(page, '自习空间')
  await page.getByLabel('预约日期').fill(date)
  await page.getByLabel('开始时间').selectOption({ label: hour })
  await page.getByLabel('预约时长').selectOption({ label: '1 小时' })
  await page.getByRole('button', { name: '查询空间与座位' }).click()
  await expect(page.getByText(/席可约/).first()).toBeVisible()
}

function responseFor(page: Page, path: string, query: Record<string, string> = {}, method = 'GET') {
  return page.waitForResponse(r => {
    const url = new URL(r.url())
    return url.origin === origin && url.pathname === '/api/m1/' + path && r.request().method() === method &&
      Object.entries(query).every(([key, value]) => url.searchParams.get(key) === value)
  })
}

const post = (page: Page, path: string) => responseFor(page, path, {}, 'POST')

async function dataFrom(response: Response, status: number) {
  expect(response.status()).toBe(status)
  return (await response.json()).data
}

async function cancelBooking(page: Page, id: string, reason: string) {
  const cancel = page.getByRole('button', { name: '取消预约', exact: true })
  await expect(cancel).toBeDisabled()
  await page.getByLabel('取消原因').fill(reason)
  const [result] = await Promise.all([post(page, 'reservations/' + id + '/cancel'), cancel.click()])
  expect(await dataFrom(result, 200)).toMatchObject({ id, status: 'CANCELLED_USER', cancelReason: reason, violationId: null })
  await expect(page.getByRole('article')).toContainText('本人取消')
  await expect(cancel).toHaveCount(0)
}

for (const width of [1280, 390]) {
  test.describe(width + 'px', () => {
    test.use({ viewport: { width, height: width === 390 ? 844 : 920 } })

    test('G1-UI-01 学生搜索、预约、详情、取消、历史和再次预约', async ({ page }) => {
      await login(page, 'g1student')
      const date = tomorrow()
      const rooms = responseFor(page, 'rooms')
      await search(page, date)
      // Technical spec §4 defines Minute as HH:mm. Both fixture rooms are open all day.
      const directory = (await dataFrom(await rooms, 200)).items
      expect(directory.length).toBeGreaterThan(0)
      for (const { room } of directory) {
        expect(room.opening.weekly).toContainEqual(expect.objectContaining({ start: '00:00', end: '24:00' }))
        const space = page.getByRole('article').filter({ has: page.getByRole('heading', { name: room.name + ' · ' + room.code }) })
        await expect(space).toContainText(date + ' · 00:00–24:00')
      }
      await expect(page.getByRole('link', { name: /签到码/ })).toHaveCount(0)
      const seat = page.getByRole('article').filter({ has: page.getByRole('button', { name: '选择座位' }) }).first()
      await expect(seat).toBeVisible()
      const seatCode = await seat.getByRole('heading').innerText()
      await layout(page, 'search')
      await seat.getByRole('button', { name: '选择座位' }).click()
      await expect(page.getByRole('heading', { name: '确认预约' })).toBeVisible()
      const created = post(page, 'reservations')
      await page.getByRole('button', { name: '确认提交预约' }).click()
      const response = await created
      expect(response.status()).toBe(201)
      const { data } = await response.json()
      expect(data).toMatchObject({ status: 'RESERVED', seatCode })
      const id = data.id
      await expect(page.getByRole('status')).toContainText(id)
      await page.getByRole('link', { name: '查看预约详情' }).click()
      await expect(page).toHaveURL(origin + '/study/reservations/' + id)
      const detail = page.getByRole('article')
      await expect(detail).toContainText(id)
      await expect(detail).toContainText(data.roomName)
      await expect(detail).toContainText(data.seatCode)
      await expect(detail).toContainText(date + ' 09:00 至 10:00')
      await expect(detail).toContainText('已预约')
      await layout(page, 'detail')
      const reason = '本机预约流程验证完成'
      // A stale page cannot grant an action across a clock jump. A fresh server
      // read can confirm it even when the device thinks the booking has started.
      await expect(page.getByRole('button', { name: '取消预约' })).toBeVisible()
      await page.clock.setFixedTime(Date.parse(data.start) + 600000)
      await expect(page.getByRole('button', { name: '取消预约' })).toHaveCount(0)
      const refreshed = responseFor(page, 'reservations/' + id)
      await page.getByRole('button', { name: '刷新详情' }).click()
      expect((await dataFrom(await refreshed, 200)).allowedActions).toContain('reservation:cancel')
      await expect(page.getByRole('button', { name: '取消预约' })).toBeVisible()
      await page.clock.setFixedTime(Date.now())
      await expect(page.getByRole('button', { name: '取消预约' })).toBeVisible()
      await cancelBooking(page, id, reason)
      await nav(page, '我的预约')
      await expect(page).toHaveURL(origin + '/study/reservations')
      await page.reload()
      await page.getByLabel('预约日期').fill(date)
      await page.getByLabel('预约状态').selectOption('CANCELLED_USER')
      const filtered = responseFor(page, 'reservations', { view: 'OWN', status: 'CANCELLED_USER', date })
      await page.getByRole('button', { name: '查询预约' }).click()
      expect((await filtered).status()).toBe(200)
      const record = page.getByRole('article').filter({ hasText: id })
      await expect(record).toContainText(reason)
      await expect(record).toContainText(data.roomName)
      await expect(record).toContainText(data.seatCode)
      await expect(record).toContainText('本人取消')
      await layout(page, 'history')
      await record.getByRole('link', { name: '再次预约' }).click()
      await expect(page).toHaveURL(origin + '/study/search?seatId=' + data.seatId)
      await expect(page.getByLabel('预约日期')).toHaveValue('')
      await page.getByLabel('预约日期').fill(date)
      await page.getByLabel('开始时间').selectOption({ label: '10:00' })
      await page.getByLabel('预约时长').selectOption({ label: '1 小时' })
      await page.getByRole('button', { name: '核对新时段' }).click()
      await expect(page.getByRole('heading', { name: '原座位 · ' + data.roomName + ' · ' + data.seatCode + ' 座' })).toBeVisible()
      const [bookAgain] = await Promise.all([post(page, 'reservations'), page.getByRole('button', { name: '确认提交预约' }).click()])
      const newBooking = await dataFrom(bookAgain, 201)
      expect(newBooking).toMatchObject({ seatId: data.seatId, status: 'RESERVED' })
      expect(newBooking.id).not.toBe(id)
      expect(Date.parse(newBooking.start)).toBe(Date.parse(date + 'T10:00:00+08:00'))
      await page.getByRole('link', { name: '查看预约详情' }).click()
      await expect(detail).toContainText(newBooking.id)
      await expect(detail).toContainText(date + ' 10:00 至 11:00')
      await cancelBooking(page, newBooking.id, reason)
      const [original] = await Promise.all([responseFor(page, 'reservations/' + id), page.goto('/study/reservations/' + id)])
      expect(await dataFrom(original, 200)).toMatchObject({ id, status: 'CANCELLED_USER', start: data.start, end: data.end })
      await expect(detail).toContainText(reason)

      await logout(page)
      await login(page, 'g1other')
      const [hidden] = await Promise.all([responseFor(page, 'reservations/' + id), page.goto('/study/reservations/' + id)])
      expect(hidden.status()).toBe(404)
      await expect(page.getByRole('alert').filter({ hasText: '记录不存在或当前不可见' })).toBeVisible()
      await expect(detail).toHaveCount(0)
    })

    test('签到开放时立即重读详情，设备快于服务器时仍须等待授权', async ({ page }) => {
      await login(page, 'g1student')
      await search(page, tomorrow(), '14:00')
      await page.getByRole('button', { name: '选择座位', exact: true }).first().click()
      const [created] = await Promise.all([post(page, 'reservations'), page.getByRole('button', { name: '确认提交预约' }).click()])
      const booking = await dataFrom(created, 201)
      const endpoint = 'reservations/' + booking.id
      const opening = Date.parse(booking.start) - 15 * 60000
      await page.clock.install({ time: opening - 60000 })
      await page.clock.pauseAt(opening - 4000)
      await page.goto('/study/' + endpoint + '/checkin')
      const input = page.getByLabel('教室签到码')
      await input.fill('ABCDEFGH')
      const button = page.getByRole('button', { name: '确认签到' })
      await expect(button).toBeDisabled()
      await page.clock.runFor(3999)
      const refresh = responseFor(page, endpoint)
      await page.clock.runFor(1)
      expect((await dataFrom(await refresh, 200)).allowedActions).not.toContain('reservation:checkin')
      await expect(input).toHaveValue('ABCDEFGH')
      await expect(button).toBeDisabled()
      await page.clock.resume()
      await page.goto('/study/' + endpoint)
      await cancelBooking(page, booking.id, '签到窗口测试结束')
    })

    test('G1-UI-02 违约原始依据、单次申诉及运营管理员处置', async ({ page }) => {
      const violation = violations[width === 1280 ? 0 : 1]!
      expect(new Set(violations).size).toBe(2)
      expect(violation).toMatch(/^[0-9a-f-]{36}$/)
      await login(page, 'g1student')
      await page.goto('/study/violations?violationId=' + violation)
      const card = page.getByRole('article').filter({ hasText: violation })
      await expect(card.getByRole('button', { name: '收起原预约' })).toHaveAttribute('aria-expanded', 'true')
      const originalFacts = card.locator('section').filter({ has: page.getByText('签到截止', { exact: true }) })
      await expect(originalFacts).toBeVisible()
      await expect(card).toContainText('未签到取消')
      const submit = card.getByRole('button', { name: '提交申诉' })
      await expect(submit).toBeDisabled()
      await card.getByLabel('申诉内容').fill(appealText)
      const created = post(page, 'violations/' + violation + '/appeals')
      await submit.click()
      const submitted = await created
      expect(submitted.status()).toBe(201)
      const submittedAppeal = (await submitted.json()).data
      const appealId = submittedAppeal.id
      const reservation = submittedAppeal.reservation
      const reservationId = submittedAppeal.violation.reservationId
      expect(reservation.id).toBe(reservationId)
      expect(reservation.violationId).toBe(violation)
      const originalDeadline = shanghaiStamp(Date.parse(reservation.checkinDeadline)) + ' 之前'
      const originalOccurrence = shanghaiStamp(Date.parse(submittedAppeal.violation.occurredAt))
      await expect(page).toHaveURL(new RegExp('/appeals/' + appealId + '$'))
      const appeal = page.getByRole('article')
      await expect(appeal).toContainText(appealText)
      await expect(appeal).toContainText(violation)
      await expect(appeal).toContainText('待审核')
      await expect(appeal.getByText(originalDeadline, { exact: true })).toBeVisible()
      const [original] = await Promise.all([responseFor(page, 'reservations/' + reservationId), page.goto('/study/reservations/' + reservationId)])
      expect(await dataFrom(original, 200)).toMatchObject({ id: reservationId, violationId: violation, checkinDeadline: reservation.checkinDeadline })
      await expect(page.getByRole('article').getByText(originalDeadline, { exact: true })).toBeVisible()
      await page.goto('/appeals/' + appealId)
      await expect(appeal).toContainText(appealText)
      const url = page.url()
      await layout(page, 'student-appeal')
      await page.goto('/study/violations?violationId=' + violation)
      await expect(card.getByRole('link', { name: '查看申诉详情' })).toBeVisible()
      await expect(submit).toHaveCount(0)
      await logout(page)
      await login(page, 'g1other')
      const [hidden] = await Promise.all([responseFor(page, 'appeals/' + appealId), page.goto(url)])
      expect(hidden.status()).toBe(404)
      await expect(page.getByRole('alert').filter({ hasText: '记录不存在或当前不可见' })).toBeVisible()
      await expect(appeal).toHaveCount(0)
      await logout(page)
      await login(page, 'g1review')
      await nav(page, '申诉管理')
      await page.locator('article a[href="' + new URL(url).pathname + '"]').click()
      await expect(page).toHaveURL(url)
      await expect(appeal).toContainText(appealText)
      await expect(appeal).toContainText(violation)
      await expect(appeal.getByRole('button', { name: '提交审核决定' })).toBeDisabled()
      await layout(page, 'admin-appeal')
      const decision = width === 1280 ? 'KEEP' : 'CORRECT'
      const expectedStatus = decision === 'KEEP' ? 'KEPT' : 'CORRECTED'
      const statusLabel = decision === 'KEEP' ? '保留违约' : '已冲正'
      const decisionReason = '已复核本机测试的原预约及签到截止时刻。'
      await appeal.getByLabel('审核决定').selectOption(decision)
      await appeal.getByLabel('处理理由').fill(decisionReason)
      const evidence = appeal.getByRole('checkbox', { name: '原预约 ' + reservationId })
      await evidence.uncheck()
      await expect(appeal.getByRole('button', { name: '提交审核决定' })).toBeDisabled()
      await evidence.check()
      const decisionUrl = origin + '/api/m1/admin/appeals/' + appealId + '/decision'
      const actions: { key: string | null; body: string | null }[] = []
      await page.route(decisionUrl, async route => {
        const req = route.request()
        actions.push({ key: await req.headerValue('idempotency-key'), body: req.postData() })
        if (actions.length === 1) return route.fulfill({ status: 503, json: { code: 'DEPENDENCY_UNAVAILABLE' } })
        return route.continue()
      })
      await appeal.getByRole('button', { name: '提交审核决定' }).click()
      await expect(appeal.getByRole('button', { name: '原键重试' })).toBeVisible()
      await page.waitForTimeout(1600)
      const [verified] = await Promise.all([page.waitForResponse(r => r.url().endsWith('/api/m2/auth/me')),
        page.evaluate(() => window.dispatchEvent(new Event('focus')))])
      expect(verified.status()).toBe(200)
      await expect(appeal.getByLabel('处理理由')).toHaveValue(decisionReason)
      const reviewed = post(page, 'admin/appeals/' + appealId + '/decision')
      await appeal.getByRole('button', { name: '原键重试' }).click()
      expect(await dataFrom(await reviewed, 200)).toMatchObject({ id: appealId, status: expectedStatus, decisionReason,
        violation: { id: violation, reservationId, occurredAt: submittedAppeal.violation.occurredAt }, evidence: [{ kind: 'RESERVATION', id: reservationId }] })
      expect(actions).toHaveLength(2)
      expect(actions[0]?.key).toMatch(/^[0-9a-f-]{36}$/)
      expect(actions[1]).toEqual(actions[0])
      await expect(appeal).toContainText(statusLabel)
      await expect(appeal.getByRole('button', { name: '提交审核决定' })).toHaveCount(0)
      await logout(page)
      await login(page, 'g1student')
      await page.goto(url)
      await expect(appeal).toContainText(statusLabel)
      await expect(appeal).toContainText(violation)
      await expect(appeal).toContainText(decisionReason)
      await expect(appeal).toContainText('预约 · ' + reservationId)
      await expect(appeal.getByText(originalDeadline, { exact: true })).toBeVisible()
      await expect(appeal.locator('dt').filter({ hasText: /^发生时间$/ }).locator('xpath=following-sibling::dd[1]')).toHaveText(originalOccurrence)
    })

    test('G1-UI-03 管理员统计和授权空间预约明细', async ({ page }) => {
      const date = tomorrow()
      const hour = width === 1280 ? '11:00' : '12:00'
      await login(page, 'g1student')
      await search(page, date, hour)
      await page.getByRole('button', { name: '选择座位', exact: true }).first().click()
      const [created] = await Promise.all([post(page, 'reservations'), page.getByRole('button', { name: '确认提交预约' }).click()])
      const booking = await dataFrom(created, 201)
      await expect(page.getByRole('status').filter({ hasText: booking.id })).toBeVisible()
      await logout(page)
      await login(page, 'g1review')
      const now = today()
      const [historical] = await Promise.all([responseFor(page, 'statistics', { startDate: now, endDate: now, page: '1' }), nav(page, '预约统计')])
      const stats = await dataFrom(historical, 200)
      const historicalRoom = page.getByRole('article').filter({ has: page.getByRole('heading', { name: booking.roomName + ' · ' + booking.roomCode, exact: true }) })
      const historicalRow = stats.rows.items.find((row: { roomId: string }) => row.roomId === booking.roomId)
      expect(historicalRow).toBeDefined()
      await expect(historicalRoom).toContainText(`占用 / 可用座位分钟 · ${historicalRow.numeratorSeatMinutes} / ${historicalRow.denominatorSeatMinutes}`)
      await expect(historicalRoom).toContainText('有效违约')
      await expect(historicalRoom.getByRole('button', { name: '查看统计依据' })).toBeVisible()
      await expect(page.getByText(/分母为零时不适用/)).toBeVisible()
      await expect(page.getByText(/不代表实际在座时长/)).toBeVisible()
      await layout(page, 'statistics')
      await page.getByLabel('开始日期').fill(date)
      await expect(page.getByRole('button', { name: '查询统计' })).toBeDisabled()
      const filters = { startDate: date, endDate: date, page: '1' }
      const [directory, future] = await Promise.all([responseFor(page, 'statistics/rooms', filters),
        responseFor(page, 'statistics', filters), page.getByLabel('结束日期').fill(date)])
      expect((await dataFrom(directory, 200)).items).toContainEqual(expect.objectContaining({ roomId: booking.roomId }))
      const futureRow = (await dataFrom(future, 200)).rows.items.find((row: { roomId: string }) => row.roomId === booking.roomId)
      expect(futureRow).toMatchObject({ roomId: booking.roomId, date, numeratorSeatMinutes: 0, denominatorSeatMinutes: 0, occupancyRate: null })
      expect(futureRow.reservationCount).toBeGreaterThan(0)
      await expect(historicalRoom).toContainText('预约 ' + futureRow.reservationCount + ' 次')
      await expect(historicalRoom.getByText(/占用 \/ 可用座位分钟/)).toHaveCount(0)
      await expect(historicalRoom.getByRole('button', { name: '查看统计依据' })).toHaveCount(0)
      await expect(historicalRoom.getByRole('button', { name: '追溯占用与维修记录' })).toHaveCount(0)
      const [managed] = await Promise.all([responseFor(page, 'reservations', { view: 'MANAGED', roomId: booking.roomId, date, page: '1' }),
        historicalRoom.getByRole('link', { name: /预约明细/ }).click()])
      expect((await dataFrom(managed, 200)).items).toContainEqual(expect.objectContaining({ id: booking.id, roomId: booking.roomId }))
      const row = page.getByRole('article').filter({ hasText: booking.id })
      await expect(row).toContainText(booking.seatCode)
      const [detail] = await Promise.all([responseFor(page, 'reservations/' + booking.id), row.getByRole('link', { name: '预约详情' }).click()])
      expect(await dataFrom(detail, 200)).toMatchObject({ id: booking.id, roomId: booking.roomId, status: 'RESERVED' })
      await expect(page.getByRole('article')).toContainText(booking.id)
      await expect(page.getByRole('button', { name: '取消预约' })).toHaveCount(0)
      await expect(page.getByRole('link', { name: '预约签到' })).toHaveCount(0)
      await logout(page)
      await login(page, 'g1student')
      const [denied] = await Promise.all([responseFor(page, 'statistics/rooms'), page.goto('/statistics')])
      expect(denied.status()).toBe(403)
      await expect(page.getByRole('alert').filter({ hasText: '权限' })).toBeVisible()
      await expect(page.getByRole('article')).toHaveCount(0)
      await page.goto('/study/reservations/' + booking.id)
      await cancelBooking(page, booking.id, '统计浏览器用例清理预约')
    })

    test('G1-UI-04 教室管理员展示当日八位签到码，响应禁止缓存', async ({ page }) => {
      await login(page, 'g1room')
      await search(page, tomorrow())
      const link = page.getByRole('link', { name: '展示签到码' }).first()
      const href = await link.getAttribute('href')
      const roomId = href?.split('/')[2]
      expect(roomId).toMatch(/^[0-9a-f-]{36}$/)
      const response = responseFor(page, 'rooms/' + roomId + '/display-code')
      try {
        await link.click()
        const result = await response
        expect(result.status()).toBe(200)
        expect(result.headers()['cache-control']).toContain('no-store')
        await page.locator('.code').waitFor({ state: 'visible' })
        // Return only a boolean. Do not include a code in assertion output or screenshots.
        const current = (await result.json()).data
        expect(current.date).toBe(today())
        const matches = await page.locator('.code').evaluate((el, code) =>
          el.textContent === code && el.textContent?.length === 8, current.code)
        expect(matches).toBe(true)
        expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width)
        await logout(page)
        await login(page, 'g1student')
        await page.goto(href!)
        await expect(page.getByRole('alert').filter({ hasText: '没有展示教室签到码的权限' })).toBeVisible()
        await expect(page.locator('.code')).toHaveCount(0)
        const denied = await page.request.get(origin + '/api/m1/rooms/' + roomId + '/display-code')
        expect(denied.status()).toBe(404)
      } finally {
        await page.close()
      }
    })

    test('G1-UI-05 区分空态和断网，确认预约时规则读取失败及恢复', async ({ page }) => {
      await login(page, 'g1student')
      const date = tomorrow()
      await search(page, date)
      const area = page.getByLabel('区域', { exact: true })
      const keyword = '无匹配-' + crypto.randomUUID()
      const lookup = page.getByRole('button', { name: '查询空间与座位' })
      await area.fill(keyword)
      const [rooms, seats] = await Promise.all([responseFor(page, 'rooms', { area: keyword }),
        responseFor(page, 'seats', { area: keyword }), lookup.click()])
      expect(await dataFrom(rooms, 200)).toMatchObject({ items: [], total: 0 })
      expect(await dataFrom(seats, 200)).toMatchObject({ items: [], total: 0 })
      await expect(page.getByText(/没有符合条件的空间/)).toBeVisible()
      await expect(page.getByText(/无可预约座位/)).toBeVisible()
      await expect(page.getByRole('button', { name: '选择座位' })).toHaveCount(0)
      const networkError = page.getByRole('alert').filter({ hasText: '连接中断或响应异常' })
      await expect(networkError).toHaveCount(0)
      await expect(area).toBeEditable()
      await expect(lookup).toBeEnabled()

      const seatsQuery = (url: URL) => url.origin === origin && url.pathname === '/api/m1/seats' &&
        url.searchParams.get('area') === keyword
      await page.route(seatsQuery, route => route.abort('internetdisconnected'))
      await lookup.click()
      await expect(networkError).toBeVisible()
      await expect(page.getByText(/无可预约座位/)).toHaveCount(0)
      await expect(area).toHaveValue(keyword)
      await page.unroute(seatsQuery)
      const retry = page.getByRole('button', { name: '重新加载' })
      const [retried] = await Promise.all([responseFor(page, 'seats', { area: keyword }), retry.click()])
      expect(await dataFrom(retried, 200)).toMatchObject({ items: [], total: 0 })
      await expect(networkError).toHaveCount(0)
      await expect(page.getByText(/无可预约座位/)).toBeVisible()
      await area.clear()
      await lookup.click()
      const seat = page.getByRole('article').filter({ has: page.getByRole('button', { name: '选择座位' }) }).first()
      await expect(seat).toBeVisible()
      await expect(page.getByText(/无可预约座位/)).toHaveCount(0)
      const seatCode = await seat.getByRole('heading').innerText()
      await seat.getByRole('button', { name: '选择座位' }).click()
      const confirmation = page.locator('section').filter({ has: page.getByRole('heading', { name: '确认预约', exact: true }) })
      const submit = confirmation.getByRole('button', { name: '确认提交预约' })
      await expect(submit).toBeEnabled()

      const rulesUrl = origin + '/api/m1/reservation-rules'
      let createAttempts = 0
      // Prevent the failure scenario from writing an appointment even if the UI regresses.
      await page.route(origin + '/api/m1/reservations', route => {
        if (route.request().method() !== 'POST') return route.fallback()
        createAttempts++
        return route.abort('failed')
      })
      await page.route(rulesUrl, route => route.fulfill({ status: 503, json: { code: 'DEPENDENCY_UNAVAILABLE' } }))
      const [failed] = await Promise.all([responseFor(page, 'reservation-rules'),
        page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')))])
      expect(failed.status()).toBe(503)
      await expect(page.getByText('规则暂不可用，已暂停新预约。')).toBeVisible()
      await expect(page.getByRole('button', { name: '查询空间与座位', includeHidden: true })).toBeDisabled()
      await expect(submit).toBeDisabled()
      await expect(confirmation).toContainText(seatCode + ' 座')
      await expect(confirmation).toContainText(date + ' 09:00 至 10:00')
      await expect(page.getByLabel('预约日期')).toHaveValue(date)
      await expect(page.getByLabel('开始时间')).toHaveValue('9')
      await expect(page.getByLabel('预约时长')).toHaveValue('1')
      await submit.dispatchEvent('click')
      await page.unroute(rulesUrl)
      const [recovered] = await Promise.all([responseFor(page, 'reservation-rules'), retry.click()])
      expect(recovered.status()).toBe(200)
      await expect(page.getByText(/规则版本/)).toBeVisible()
      await expect(confirmation).toContainText(seatCode + ' 座')
      await expect(confirmation).toContainText(date + ' 09:00 至 10:00')
      await expect(submit).toBeEnabled()
      expect(createAttempts).toBe(0)
      await confirmation.getByRole('button', { name: '返回修改' }).click()
      await expect(lookup).toBeEnabled()
      await layout(page, 'recovered-search')
    })

    test('G1-UI-06 提交已落库但响应丢失，原键恢复并读取原记录', async ({ page }) => {
      await login(page, 'g1student')
      await search(page, tomorrow(), '13:00')
      await page.getByRole('button', { name: '选择座位', exact: true }).first().click()
      const attempts: { key: string | null; body: string | null }[] = []
      let accepted: { id: string; status: string } | undefined
      let serverStatus: number | undefined
      await page.route(origin + '/api/m1/reservations', async route => {
        const req = route.request()
        if (req.method() !== 'POST') return route.fallback()
        attempts.push({ key: await req.headerValue('idempotency-key'), body: req.postData() })
        if (attempts.length > 1) return route.continue()
        const server = await route.fetch({ maxRetries: 0 })
        serverStatus = server.status()
        accepted = (await server.json()).data
        await route.abort('failed')
      })

      const submit = page.getByRole('button', { name: '确认提交预约' })
      await submit.evaluate(element => {
        const button = element as HTMLButtonElement
        button.click()
        button.click()
      })
      await expect(page.getByText(/结果尚未确认/)).toBeVisible()
      await expect(page.getByText(/预约成功/)).toHaveCount(0)
      await expect(submit).toBeDisabled()
      expect(serverStatus).toBe(201)
      expect(accepted?.status).toBe('RESERVED')
      expect(attempts).toHaveLength(1)
      expect(attempts[0]?.key).toMatch(/^[0-9a-f-]{36}$/)

      const me = origin + '/api/m2/auth/me'
      await page.waitForTimeout(1600)
      await page.route(me, route => route.fulfill({ status: 503, json: { code: 'DEPENDENCY_UNAVAILABLE' } }), { times: 1 })
      await page.evaluate(() => window.dispatchEvent(new Event('focus')))
      await expect(page.getByText('暂时无法核实登录状态')).toBeVisible()
      await expect(page.getByRole('button', { name: '原键重试' })).toHaveCount(0)
      await page.getByRole('button', { name: /重新连接/ }).click()
      await expect(page.getByRole('button', { name: '原键重试' })).toBeVisible()
      expect(attempts).toHaveLength(1)
      const [replay, detail] = await Promise.all([post(page, 'reservations'), responseFor(page, 'reservations/' + accepted!.id),
        page.getByRole('button', { name: '原键重试' }).click()])
      expect([200, 201]).toContain(replay.status())
      expect((await replay.json()).data.id).toBe(accepted!.id)
      expect(await dataFrom(detail, 200)).toMatchObject({ id: accepted!.id, status: 'RESERVED' })
      expect(attempts).toHaveLength(2)
      expect(attempts[1]).toEqual(attempts[0])
      await expect(page.getByRole('status').filter({ hasText: accepted!.id })).toContainText('预约成功')
      await page.getByRole('link', { name: '查看预约详情' }).click()
      await cancelBooking(page, accepted!.id, '原键恢复浏览器用例清理预约')
    })

    for (const scenario of [
      { id: '11', status: 401, code: 'UNAUTHENTICATED', message: '请重新登录' },
      { id: '12', status: 403, code: 'FORBIDDEN', message: '授权可能已变化' },
      { id: '13', status: 404, code: 'NOT_FOUND', message: '记录不存在或当前不可见' },
      { id: '14', status: 409, code: 'RESOURCE_CONFLICT', message: '该座位在所选时段已被占用或不可用' },
      { id: '15', status: 422, code: 'VALIDATION_ERROR', message: 'start · 必须为整点' },
      { id: '16', status: 503, code: 'DEPENDENCY_UNAVAILABLE', message: '服务暂不可用' },
    ]) {
      test(`G1-UI-${scenario.id} 创建返回 ${scenario.status} 时的反馈`, async ({ page }) => {
        await login(page, 'g1student')
        const date = tomorrow()
        await search(page, date, '14:00')
        await page.getByRole('button', { name: '选择座位' }).first().click()
        const submit = page.getByRole('button', { name: '确认提交预约' })
        const refreshSeats = scenario.status === 409 ? responseFor(page, 'seats') : undefined
        const attempts: { key: string | null; body: string | null }[] = []
        // Only the failing write response is injected. Session and all reads use the real stack.
        await page.route(origin + '/api/m1/reservations', async route => {
          const req = route.request()
          if (req.method() !== 'POST') return route.fallback()
          attempts.push({ key: await req.headerValue('idempotency-key'), body: req.postData() })
          await route.fulfill({ status: scenario.status, json: { code: scenario.code, message: scenario.status === 422 ? '请求字段无效' : scenario.message,
            traceId: 'browser-test', details: { fields: scenario.status === 422 ? [{ field: 'start', reason: '必须为整点' }] : [] } } })
        })
        const [failure] = await Promise.all([post(page, 'reservations'), submit.click()])
        expect(failure.status()).toBe(scenario.status)
        if (scenario.status === 401) {
          await expect(page).toHaveURL(origin + '/login?reason=expired')
          await expect(page.getByLabel('校内账号', { exact: true })).toBeVisible()
          await expect(page.getByRole('button', { name: '退出', exact: true })).toHaveCount(0)
        } else {
          await expect(page.getByRole('alert').filter({ hasText: scenario.message })).toBeVisible()
        }
        await expect(page.getByText(/预约成功/)).toHaveCount(0)
        expect(attempts).toHaveLength(1)
        if (refreshSeats) {
          expect((await refreshSeats).status()).toBe(200)
          await expect(page.getByRole('button', { name: '选择座位' }).first()).toBeVisible()
        }
        if (scenario.status === 503) {
          await expect(page.getByText(date + ' 14:00 至 15:00', { exact: true })).toBeVisible()
          await expect(submit).toBeDisabled()
          const [retry] = await Promise.all([post(page, 'reservations'), page.getByRole('button', { name: '原键重试' }).click()])
          expect(retry.status()).toBe(503)
          expect(attempts).toHaveLength(2)
          expect(attempts[0]?.key).toMatch(/^[0-9a-f-]{36}$/)
          expect(attempts[1]).toEqual(attempts[0])
          await expect(page.getByText(/结果尚未确认/)).toBeVisible()
        }
      })
    }
  })
}
