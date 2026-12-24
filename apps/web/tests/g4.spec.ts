import { test, expect } from '@playwright/test';
import type { Page, Route } from '@playwright/test';

/**
 * G4 管理端两页的浏览器行为验收。
 *
 * <p>这里<b>不发真实业务请求</b>：`/api/m1/**` 由本用例按契约形状应答，
 * 目的是验证页面自己的行为（筛选串、版本号的字符串传递、幂等键、停用的解禁条件、
 * 空规则不等于全天开放、无权限说明），而不是重复验证后端——后端行为在
 * `services/reservation` 的 JUnit 与真机 SQL 脚本里覆盖。
 *
 * <p>真实端到端（reservation + approval + PostgreSQL）尚未在本批执行，
 * 因此本用例不构成"接口已联通"的证据。
 */

const CSRF = 'c'.repeat(48);
const ROOM_A = '11111111-1111-4111-8111-111111111111';
const ROOM_B = '22222222-2222-4222-8222-222222222222';
const SEAT_A = '33333333-3333-4333-8333-333333333333';
const CLAIM_ADMIN = '44444444-4444-4444-8444-444444444444';

const principal = {
  userId: '55555555-5555-4555-8555-555555555555',
  displayName: '教室管理员',
  deptId: '66666666-6666-4666-8666-666666666666',
  accountVersion: '4',
  permissionVersion: '9',
  grants: [
    { action: 'room:manage', scope: { kind: 'SYSTEM' } },
    { action: 'resource:trace', scope: { kind: 'SYSTEM' } },
  ],
  mustChangePassword: false,
  expiresAt: '2030-01-01T00:00:00.000+08:00',
};

function room(overrides: Record<string, unknown>) {
  return {
    id: ROOM_A,
    version: '3',
    createdAt: '2026-12-01T08:00:00.000+08:00',
    updatedAt: '2026-12-02T09:30:00.000+08:00',
    code: 'R302',
    name: '302 自习室',
    location: '三教 3 层',
    area: '东区',
    type: 'CLASSROOM',
    capacity: 40,
    schoolWide: true,
    deptId: null,
    enabled: true,
    opening: {
      version: '2',
      weekly: [
        { weekday: 1, start: '08:00', end: '22:00' },
        { weekday: 2, start: '08:00', end: '22:00' },
        { weekday: 3, start: '08:00', end: '22:00' },
        { weekday: 4, start: '08:00', end: '22:00' },
        { weekday: 5, start: '08:00', end: '22:00' },
      ],
      exceptions: [{ date: '2026-12-25', intervals: [] }],
    },
    allowedActions: ['room:manage'],
    ...overrides,
  };
}

const roomA = room({});
const roomB = room({
  id: ROOM_B,
  version: '1',
  code: 'R101',
  name: '101 研讨室',
  location: '一教 1 层',
  enabled: false,
  schoolWide: false,
  deptId: '77777777-7777-4777-8777-777777777777',
  opening: { version: '1', weekly: [], exceptions: [] },
  allowedActions: [],
});

const seatA = {
  id: SEAT_A,
  version: '2',
  createdAt: '2026-12-01T08:00:00.000+08:00',
  updatedAt: '2026-12-03T10:00:00.000+08:00',
  code: 'S302-01',
  roomId: ROOM_A,
  roomVersion: '3',
  socketType: 'RAIL',
  enabled: true,
  reasons: [],
  allowedActions: ['room:manage'],
};

const claimAdmin = {
  id: CLAIM_ADMIN,
  version: '5',
  createdAt: '2026-12-10T08:00:00.000+08:00',
  updatedAt: '2026-12-10T08:00:00.000+08:00',
  source: { type: 'ADMIN', id: CLAIM_ADMIN },
  roomId: ROOM_A,
  seatId: null,
  start: '2026-12-14T09:00:00.000+08:00',
  end: null,
  state: 'ACTIVE',
  effectiveAt: '2026-12-10T08:00:00.000+08:00',
  releasedAt: null,
  reason: '空调检修',
  releaseReason: null,
  sourceVersion: '1',
  operationId: '88888888-8888-4888-8888-888888888888',
  history: [
    {
      eventId: '99999999-9999-4999-8999-999999999999',
      state: 'ACTIVE',
      effectiveAt: '2026-12-14T09:00:00.000+08:00',
      processedAt: '2026-12-10T08:00:00.000+08:00',
      reason: '空调检修',
      operationId: '88888888-8888-4888-8888-888888888888',
      auditEventId: null,
      sourceVersion: '1',
    },
  ],
};

const releasedAdmin = {
  ...claimAdmin,
  version: '6',
  state: 'RELEASED',
  releasedAt: '2026-12-14T10:00:00.000+08:00',
  releaseReason: '检修完成，恢复开放',
  history: [
    ...claimAdmin.history,
    {
      eventId: 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',
      state: 'RELEASED',
      effectiveAt: '2026-12-14T10:00:00.000+08:00',
      processedAt: '2026-12-14T10:00:00.000+08:00',
      reason: '检修完成，恢复开放',
      operationId: 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb',
      auditEventId: null,
      sourceVersion: '2',
    },
  ],
};

interface Recorded {
  method: string;
  path: string;
  query: URLSearchParams;
  body: unknown;
  idempotencyKey: string | null;
}

function json(route: Route, data: unknown, status = 200) {
  return route.fulfill({
    status,
    contentType: 'application/json; charset=utf-8',
    body: JSON.stringify({ data, traceId: 'ffffffff-ffff-4fff-8fff-ffffffffffff' }),
  });
}

function failure(route: Route, status: number, code: string, message: string) {
  return route.fulfill({
    status,
    contentType: 'application/json; charset=utf-8',
    body: JSON.stringify({
      code,
      message,
      traceId: 'ffffffff-ffff-4fff-8fff-ffffffffffff',
      details: { fields: [], conflicts: [], currentVersion: null, operationId: null, retryAfterSeconds: null },
    }),
  });
}

async function stubApi(page: Page, records: Recorded[], identity: typeof principal = principal): Promise<void> {
  await page.route('**/api/m2/**', route => {
    const path = new URL(route.request().url()).pathname;
    if (path === '/api/m2/auth/login') {
      return json(route, { principal: identity, csrfToken: CSRF });
    }
    if (path === '/api/m2/auth/me') return json(route, identity);
    return failure(route, 404, 'RESOURCE_NOT_FOUND', `未预设的身份接口 ${path}`);
  });

  await page.route('**/api/m1/**', route => {
    const request = route.request();
    const url = new URL(request.url());
    const path = url.pathname;
    const method = request.method();
    records.push({
      method,
      path,
      query: url.searchParams,
      body: request.postData() ? (JSON.parse(request.postData()!) as unknown) : null,
      idempotencyKey: request.headers()['idempotency-key'] ?? null,
    });

    const canManage = identity.grants.some(grant => grant.action === 'room:manage');
    const canTrace = identity.grants.some(grant => grant.action === 'resource:trace' || grant.action === 'audit:read');
    if (method === 'GET' && path === '/api/m1/admin/rooms') {
      if (!canManage) return failure(route, 403, 'FORBIDDEN', '没有 room:manage 权限');
      const keyword = url.searchParams.get('keyword') ?? '';
      const items = [roomA, roomB].filter(item => !keyword || item.code.includes(keyword) || item.name.includes(keyword));
      return json(route, { items, page: 1, pageSize: 20, total: items.length, asOf: '2026-12-14T00:00:00.000+08:00' });
    }
    if (method === 'POST' && path === '/api/m1/admin/rooms') {
      const body = JSON.parse(request.postData()!) as { code: string; capacity: number };
      if (body.code === 'R999') return failure(route, 409, 'DUPLICATE_CODE', '房间编号已存在');
      return json(route, room({ id: 'cccccccc-cccc-4ccc-8ccc-cccccccccccc', code: body.code, capacity: body.capacity }), 201);
    }
    if (method === 'GET' && new RegExp(`^/api/m1/admin/rooms/[0-9a-f-]{36}$`).test(path)) {
      return json(route, path.endsWith(ROOM_B) ? roomB : roomA);
    }
    if (method === 'POST' && new RegExp(`^/api/m1/admin/rooms/[0-9a-f-]{36}/seats$`).test(path)) {
      if (!canManage) return failure(route, 403, 'FORBIDDEN', '没有 room:manage 权限');
      const body = JSON.parse(request.postData()!) as { code: string; socketType: string };
      return json(route, {
        ...seatA,
        id: '33333333-3333-4333-8333-333333333392',
        code: body.code,
        socketType: body.socketType,
        roomVersion: '4',
        version: '1',
      }, 201);
    }
    if (method === 'POST' && new RegExp(`^/api/m1/admin/rooms/[0-9a-f-]{36}/seats$`).test(path)) {
      if (!canManage) return failure(route, 403, 'FORBIDDEN', '没有 room:manage 权限');
      const body = JSON.parse(request.postData()!) as { code: string; socketType: string };
      return json(route, {
        ...seatA,
        id: '33333333-3333-4333-8333-333333333392',
        code: body.code,
        socketType: body.socketType,
        roomVersion: '4',
        version: '1',
      }, 201);
    }
    if (method === 'GET' && path === '/api/m1/admin/seats') {
      return json(route, { items: [seatA], page: 1, pageSize: 10, total: 1, asOf: '2026-12-14T00:00:00.000+08:00' });
    }
    if (method === 'POST' && new RegExp(`^/api/m1/admin/rooms/[0-9a-f-]{36}/impact-preview$`).test(path)) {
      return json(route, {
        token: 'dddddddd-dddd-4ddd-8ddd-dddddddddddd',
        roomVersion: '3',
        affectedCount: 0,
        digest: 'e'.repeat(64),
        expiresAt: '2026-12-14T00:05:00.000+08:00',
        impacts: { items: [], page: 1, pageSize: 20, total: 0, asOf: '2026-12-14T00:00:00.000+08:00' },
      });
    }
    if (method === 'GET' && new RegExp(`^/api/m1/admin/rooms/[0-9a-f-]{36}/claims$`).test(path)) {
      if (!canTrace) return failure(route, 403, 'FORBIDDEN', '没有追溯权限');
      return json(route, { items: [claimAdmin], page: 1, pageSize: 20, total: 1, asOf: '2026-12-14T00:00:00.000+08:00' });
    }
    if (method === 'GET' && new RegExp(`^/api/m1/admin/claims/[0-9a-f-]{36}/history$`).test(path)) {
      return json(route, { items: claimAdmin.history, page: 1, pageSize: 20, total: claimAdmin.history.length, asOf: '2026-12-14T00:00:00.000+08:00' });
    }
    if (method === 'POST' && new RegExp(`^/api/m1/admin/restrictions/[0-9a-f-]{36}/release$`).test(path)) {
      return json(route, releasedAdmin);
    }
    return failure(route, 404, 'RESOURCE_NOT_FOUND', `未预设的业务接口 ${method} ${path}`);
  });
}

async function signIn(page: Page): Promise<void> {
  await page.goto('/login');
  await page.getByLabel('校内账号', { exact: true }).fill('room-admin');
  await page.getByLabel('密码', { exact: true }).fill('test-password');
  await page.getByRole('button', { name: '登录校园空间', exact: true }).click();
  await expect(page).toHaveURL(/\/$/);
}

test('教室管理员能看到菜单并浏览房间、座位与开放规则', async ({ page }) => {
  const records: Recorded[] = [];
  const problems: string[] = [];
  page.on('pageerror', error => problems.push(error.message));
  await stubApi(page, records);
  await signIn(page);

  // ROOM_ADMIN 没有 system:manage；菜单若是按 systemManager 过滤就会消失
  await expect(page.getByRole('link', { name: '房间与座位' })).toBeVisible();
  await expect(page.getByRole('link', { name: '资源台账' })).toBeVisible();

  await page.getByRole('link', { name: '房间与座位' }).click();
  await expect(page.getByRole('heading', { name: '房间与座位', level: 1 })).toBeVisible();
  await expect(page.getByText('R302 · 302 自习室')).toBeVisible();
  await expect(page.getByText('R101 · 101 研讨室')).toBeVisible();
  await expect(page.getByText('从不开放').first()).toBeVisible();

  // 详情：连续星期合并成一行，例外日说明整日关闭，座位带房间版本
  await page.getByRole('button', { name: '查看详情' }).first().click();
  const detail = page.getByRole('dialog');
  await expect(detail).toBeVisible();
  await expect(detail.getByText('302 自习室')).toBeVisible();
  await expect(detail.getByText('周一–周五', { exact: true })).toBeVisible();
  await expect(detail.getByText('08:00–22:00', { exact: true })).toBeVisible();
  await expect(detail.getByText('2026-12-25')).toBeVisible();
  await expect(detail.getByText('整日关闭')).toBeVisible();
  await expect(detail.getByText('S302-01')).toBeVisible();
  await expect(detail.getByText('移动导轨插座')).toBeVisible();
  await expect(detail.getByText('未评估（未按区间查询）')).toBeVisible();
  await detail.locator('.g4-dialog-actions').getByRole('button', { name: '关闭' }).click();

  // 筛选串只带非空条件
  await page.getByLabel('搜索').fill('R101');
  await page.getByRole('button', { name: '查询', exact: true }).click();
  await expect.poll(() => records.filter(item => item.path === '/api/m1/admin/rooms').at(-1)?.query.get('keyword'))
    .toBe('R101');
  const lastList = records.filter(item => item.path === '/api/m1/admin/rooms').at(-1)!;
  expect(lastList.query.get('enabled')).toBeNull();
  expect(lastList.query.get('type')).toBeNull();
  await expect(page.getByText('R101 · 101 研讨室')).toBeVisible();
  expect(problems).toEqual([]);
});

test('登记房间先做前端校验、再按契约提交且带幂等键', async ({ page }) => {
  const records: Recorded[] = [];
  await stubApi(page, records);
  await signIn(page);
  await page.goto('/admin/rooms');

  await page.getByRole('button', { name: '登记房间' }).click();
  const dialog = page.getByRole('dialog');
  await expect(dialog).toBeVisible();

  // 空表单不发请求
  await dialog.getByRole('button', { name: '登记房间' }).click();
  await expect(dialog.getByText('请填写房间编号')).toBeVisible();
  expect(records.filter(item => item.method === 'POST')).toEqual([]);

  await dialog.getByLabel('房间编号').fill('R999');
  await dialog.getByLabel('房间名称').fill('999 研讨室');
  await dialog.getByLabel('所在位置').fill('四教 9 层');
  await dialog.getByLabel('所属区域').fill('西区');
  await dialog.getByLabel('整室容量').fill('30');
  await dialog.getByRole('button', { name: '登记房间' }).click();

  await expect(dialog.getByText('房间编号已存在')).toBeVisible();
  const created = records.filter(item => item.method === 'POST' && item.path === '/api/m1/admin/rooms').at(-1)!;
  expect(created.body).toEqual({
    code: 'R999',
    name: '999 研讨室',
    location: '四教 9 层',
    area: '西区',
    type: 'CLASSROOM',
    capacity: 30,
    schoolWide: true,
    deptId: null,
  });
  expect(created.idempotencyKey).toMatch(/^[0-9a-f-]{36}$/);
});

test('停用影响评估是只读预览：说明受影响条数且不产生写操作', async ({ page }) => {
  const records: Recorded[] = [];
  await stubApi(page, records);
  await signIn(page);
  await page.goto('/admin/rooms');
  await page.getByRole('button', { name: '查看详情' }).first().click();
  await page.getByRole('button', { name: '评估停用影响' }).click();

  const dialog = page.getByRole('dialog', { name: '停用影响评估' });
  await expect(dialog).toBeVisible();
  await dialog.getByLabel('停用原因').fill('空调检修');
  await dialog.getByRole('button', { name: '生成评估' }).click();

  await expect(dialog.getByText('评估结果')).toBeVisible();
  await expect(dialog.getByText('0 条')).toBeVisible();
  await expect(dialog.getByText(/凭证有效期至/)).toBeVisible();
  const preview = records.find(item => item.path.endsWith('/impact-preview'))!;
  expect(preview.method).toBe('POST');
  expect(preview.body).toMatchObject({
    expectedVersion: '3',
    change: { kind: 'RESTRICT', seatId: null, reason: '空调检修', end: null },
  });
  expect((preview.body as { change: { start: string } }).change.start).toMatch(/\+08:00$/);
  // P06 是只读语义：不带幂等键，避免被误当成"可提交的变更"
  expect(preview.idempotencyKey).toBeNull();
});

test('台账追溯：按区间查询、查看历史，并只对 ADMIN 生效记录提供解除', async ({ page }) => {
  const records: Recorded[] = [];
  await stubApi(page, records);
  await signIn(page);
  await page.goto('/admin/resource-trace');

  // 页面上还有“来源”下拉里的同名选项，断言必须限定在台账表格内
  // 只看台账表格本身：关闭着的历史对话框仍在 DOM 里，按 table 全局匹配会算进它的行
  const ledger = page.locator('section[aria-label="占用台账"] table');
  await expect(ledger.getByText('管理员停用', { exact: true })).toBeVisible();
  await expect(ledger.getByText('生效中', { exact: true })).toBeVisible();
  await expect(ledger.getByText(/无固定结束/)).toBeVisible();

  const claimsRequest = records.find(item => item.path.endsWith('/claims'))!;
  expect(claimsRequest.query.get('start')).toMatch(/\+08:00$/);
  expect(claimsRequest.query.get('end')).toMatch(/\+08:00$/);

  await page.getByRole('button', { name: '历史' }).click();
  const history = page.getByRole('dialog', { name: /台账历史/ });
  await expect(history.getByText('空调检修').first()).toBeVisible();
  await history.locator('.g4-dialog-actions').getByRole('button', { name: '关闭' }).click();

  await page.getByRole('button', { name: '解除停用' }).click();
  const release = page.getByRole('dialog', { name: /解除停用/ });
  await expect(release.getByText('台账版本')).toBeVisible();
  await release.getByLabel('解除原因').fill('检修完成，恢复开放');
  await release.getByRole('button', { name: '确认解除' }).click();

  await expect(page.getByText(/已解除该管理员停用/)).toBeVisible();
  await expect(ledger.getByText('已释放', { exact: true })).toBeVisible();
  await expect(ledger.getByText('生效中', { exact: true })).toHaveCount(0);
  const releaseRequest = records.find(item => item.path.endsWith('/release'))!;
  expect(releaseRequest.body).toEqual({ expectedVersion: '5', reason: '检修完成，恢复开放' });
  expect(releaseRequest.idempotencyKey).toMatch(/^[0-9a-f-]{36}$/);
});

test('只有 audit:read 的审计角色看不到管理菜单，但带房间 ID 可查看台账', async ({ page }) => {
  const records: Recorded[] = [];
  const auditor = {
    ...principal,
    displayName: '系统管理员',
    grants: [
      { action: 'system:manage', scope: { kind: 'SYSTEM' } },
      { action: 'audit:read', scope: { kind: 'SYSTEM' } },
    ],
  };
  await stubApi(page, records, auditor);
  await signIn(page);

  // 菜单按单动作过滤：没有 room:manage / resource:trace 就不显示这两个入口
  await expect(page.getByRole('link', { name: '房间与座位' })).toHaveCount(0);
  await expect(page.getByRole('link', { name: '资源台账' })).toHaveCount(0);

  // 契约允许 resource:trace 或 audit:read 进入追溯读；审计角色没有 room:manage，
  // 读不到房间目录（403），必须能靠地址里的房间 ID 完成查询
  await page.goto(`/admin/resource-trace?roomId=${ROOM_A}`);
  await expect(page.getByRole('heading', { name: '资源台账追溯', level: 1 })).toBeVisible();
  const ledger = page.locator('section[aria-label="占用台账"] table');
  await expect(ledger.getByText('管理员停用', { exact: true })).toBeVisible();
  expect(records.find(item => item.path.endsWith('/claims'))?.query.get('start')).toMatch(/\+08:00$/);

  // 房间与座位仍要求 room:manage：不因为持有 audit:read 而放行，也不发必然 403 的请求
  const before = records.length;
  await page.goto('/admin/rooms');
  await expect(page.getByRole('heading', { name: '没有房间管理权限' })).toBeVisible();
  expect(records.length).toBe(before);
});

test('新增座位：以房间版本作为 expectedVersion 并带幂等键，成功后刷新详情与座位', async ({ page }) => {
  const records: Recorded[] = [];
  await stubApi(page, records);
  await signIn(page);
  await page.goto('/admin/rooms');
  await page.getByRole('button', { name: '查看详情' }).first().click();
  const detail = page.getByRole('dialog').first();
  await expect(detail.getByText('S302-01')).toBeVisible();

  await detail.getByRole('button', { name: '新增座位' }).click();
  const create = page.getByRole('dialog', { name: '新增座位' });
  await expect(create).toBeVisible();

  // 空编号不发请求
  await create.getByRole('button', { name: '登记座位' }).click();
  await expect(create.getByText('请填写座位编号')).toBeVisible();
  expect(records.filter(item => item.method === 'POST' && item.path.endsWith('/seats'))).toEqual([]);

  await create.getByLabel('座位编号').fill('S302-02');
  await create.getByLabel('插座类型').selectOption('RAIL');
  await create.getByRole('button', { name: '登记座位' }).click();

  await expect(page.getByText(/座位 S302-02 已登记/)).toBeVisible();
  const sent = records.filter(item => item.method === 'POST' && item.path.endsWith('/seats')).at(-1)!;
  expect(sent.path).toBe(`/api/m1/admin/rooms/${ROOM_A}/seats`);
  expect(sent.body).toEqual({ code: 'S302-02', socketType: 'RAIL', expectedVersion: '3' });
  expect(sent.idempotencyKey).toMatch(/^[0-9a-f-]{36}$/);
  // 成功后重新读取房间详情与座位列表，而不是沿用提交前的版本
  const detailReads = records.filter(item => item.method === 'GET' && item.path === `/api/m1/admin/rooms/${ROOM_A}`);
  expect(detailReads.length).toBeGreaterThanOrEqual(2);
});
