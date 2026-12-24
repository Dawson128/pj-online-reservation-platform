<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue';
import { useRoute } from 'vue-router';
import { ApiError } from '../../../app/http';
import { hasAction } from '../../../app/session';
import { displayTime } from '../../../app/types';
import ErrorNotice from '../../../shared/ui/ErrorNotice.vue';
import G4Dialog from '../components/G4Dialog.vue';
import {
  beijingInstant,
  claimPeriod,
  claimStateText,
  defaultTraceWindow,
  queryPath,
  shortId,
  sourceText,
  useAdmin,
} from '../api';
import type { Claim, ClaimHistory, Page, Room } from '../api';
import '../g4.css';

const route = useRoute();
const admin = useAdmin();
const { error, busy, uncertain, reset } = admin;

/**
 * 追溯读的门禁契约允许 `resource:trace` 或 `audit:read`。
 *
 * <p>服务端已用 `ApiAccessRule.anyOf` 同时登记两个动作（P14/P15），应用层再按每个
 * 目标房间匹配这两个动作的授权范围并集；因此页面按"任一动作"放行，不能再只查前者。
 * 注意 `audit:read` 不隐含 `resource:trace`，只是两者都能进这道门。
 */
const canTrace = computed(() => hasAction('resource:trace') || hasAction('audit:read'));

const rooms = ref<Room[]>([]);
const roomsLoading = ref(true);
const notice = ref('');

const filters = reactive({
  roomId: '',
  start: '',
  end: '',
  state: '',
  sourceType: '',
  seatId: '',
});

const claims = ref<Claim[]>([]);
const total = ref(0);
const page = ref(1);
const pageSize = 20;
const pages = computed(() => Math.max(1, Math.ceil(total.value / pageSize)));
const loading = ref(false);

const stateOptions = [
  { value: 'ACTIVE', label: '生效中' },
  { value: 'RELEASED', label: '已释放' },
  { value: 'INVALIDATED', label: '已失效' },
  { value: 'REJECTED', label: '已拒绝' },
  { value: 'EXPIRED', label: '已过期' },
];

const sourceOptions = [
  { value: 'PERSONAL', label: '个人预约' },
  { value: 'WHOLE', label: '整室审批' },
  { value: 'REPAIR', label: '维修封锁' },
  { value: 'ADMIN', label: '管理员停用' },
];

let generation = 0;

async function loadRooms(): Promise<void> {
  roomsLoading.value = true;
  try {
    rooms.value = await admin.all<Room>('/api/m1/admin/rooms');
  } catch (failure) {
    rooms.value = [];
    // 房间目录（P01）要求 room:manage；只持 audit:read 的审计角色读不到它不是故障，
    // 改用手填房间 ID 或从其他页面带 ?roomId= 进入。其他失败仍按错误呈现。
    if (!(failure instanceof ApiError && (failure.status === 403 || failure.status === 404))) {
      error.value = failure;
    }
  } finally {
    roomsLoading.value = false;
  }
}

async function load(next = 1): Promise<void> {
  if (!filters.roomId) return;
  const start = beijingInstant(filters.start);
  const end = beijingInstant(filters.end);
  error.value = null;
  if (!start || !end) {
    error.value = new Error('请填写查询区间的开始与结束时间。');
    return;
  }
  if (new Date(start).getTime() >= new Date(end).getTime()) {
    error.value = new Error('开始时间必须早于结束时间。');
    return;
  }
  const current = ++generation;
  loading.value = true;
  claims.value = [];
  try {
    const data = await admin.read<Page<Claim>>(queryPath(`/api/m1/admin/rooms/${filters.roomId}/claims`, {
      start,
      end,
      state: filters.state,
      sourceType: filters.sourceType,
      seatId: filters.seatId.trim().toLowerCase(),
      page: next,
      pageSize,
    }));
    if (current !== generation) return;
    claims.value = data.items;
    total.value = data.total;
    page.value = data.page;
  } catch {
    /* 错误由 ErrorNotice 呈现 */
  } finally {
    if (current === generation) loading.value = false;
  }
}

// ---------------------------------------------------------------------------
// 历史
// ---------------------------------------------------------------------------

const historyOpen = ref(false);
const historyClaim = ref<Claim | null>(null);
const historyItems = ref<ClaimHistory[]>([]);
const historyTotal = ref(0);
const historyPage = ref(1);
const historyLoading = ref(false);
const historyPageSize = 20;
const historyPages = computed(() => Math.max(1, Math.ceil(historyTotal.value / historyPageSize)));

async function openHistory(claim: Claim): Promise<void> {
  reset();
  historyClaim.value = claim;
  historyOpen.value = true;
  historyItems.value = claim.history;
  historyTotal.value = claim.history.length;
  historyPage.value = 1;
  await loadHistory(1);
}

async function loadHistory(next = 1): Promise<void> {
  if (!historyClaim.value) return;
  historyLoading.value = true;
  try {
    const data = await admin.read<Page<ClaimHistory>>(queryPath(`/api/m1/admin/claims/${historyClaim.value.id}/history`, {
      page: next,
      pageSize: historyPageSize,
    }));
    historyItems.value = data.items;
    historyTotal.value = data.total;
    historyPage.value = data.page;
  } catch {
    /* 错误由 ErrorNotice 呈现 */
  } finally {
    historyLoading.value = false;
  }
}

function closeHistory(): void {
  historyOpen.value = false;
  historyClaim.value = null;
  reset();
}

// ---------------------------------------------------------------------------
// 解除管理员停用（G4-P13）
// ---------------------------------------------------------------------------

const releaseOpen = ref(false);
const releaseClaim = ref<Claim | null>(null);
const releaseReason = ref('');

function openRelease(claim: Claim): void {
  reset();
  releaseClaim.value = claim;
  releaseReason.value = '';
  releaseOpen.value = true;
}

function closeRelease(): void {
  if (busy.value) return;
  releaseOpen.value = false;
  releaseClaim.value = null;
  reset();
}

async function submitRelease(): Promise<void> {
  const claim = releaseClaim.value;
  if (!claim) return;
  if (!releaseReason.value.trim()) {
    admin.error.value = new Error('请填写解除原因，它会写入台账历史。');
    return;
  }
  const released = await admin.write<Claim>(`/api/m1/admin/restrictions/${claim.id}/release`, {
    expectedVersion: claim.version,
    reason: releaseReason.value.trim(),
  });
  if (!released) return;
  const index = claims.value.findIndex(item => item.id === released.id);
  if (index >= 0) claims.value[index] = released;
  releaseOpen.value = false;
  releaseClaim.value = null;
  notice.value = `已解除该管理员停用（${claim.id.slice(0, 8)}）。维修、其他停用与预约占用不受影响。`;
}

// ---------------------------------------------------------------------------

function canRelease(claim: Claim): boolean {
  return claim.state === 'ACTIVE' && claim.source.type === 'ADMIN';
}

function stateClass(state: Claim['state']): string {
  if (state === 'ACTIVE') return 'g4-state';
  if (state === 'INVALIDATED' || state === 'EXPIRED') return 'g4-state g4-state--warn';
  if (state === 'REJECTED') return 'g4-state g4-state--danger';
  return 'g4-state g4-state--muted';
}

onMounted(async () => {
  const window = defaultTraceWindow();
  // 审计角色没有 room:manage，无法从 P01 得到房间目录；允许从路由带入房间 ID
  const fromQuery = typeof route.query.roomId === 'string' ? route.query.roomId.trim() : '';
  Object.assign(filters, { start: window.start, end: window.end, roomId: fromQuery });
  if (!canTrace.value) {
    return;
  }
  await loadRooms();
  if (!filters.roomId && rooms.value[0]) filters.roomId = rooms.value[0].id;
  if (filters.roomId) await load(1);
});
</script>

<template>
  <section v-if="!canTrace" class="surface g4-empty">
    <h2>没有台账追溯权限</h2>
    <p>这里需要 <code>resource:trace</code> 或 <code>audit:read</code>，且授权范围覆盖要查询的房间。</p>
    <p>若刚被调整过授权，请重新登录后刷新当前页面。</p>
  </section>

  <template v-else>
    <section class="page-heading">
      <div>
        <p class="eyebrow">RESOURCE LEDGER</p>
        <h1>资源台账追溯</h1>
        <p>按房间与区间查看占用来源、状态与完整历史；可解除本来源的管理员停用。</p>
      </div>
      <div class="g4-actions">
        <button class="button button-secondary" type="button" :disabled="loading" @click="load(page)">刷新</button>
      </div>
    </section>

    <div v-if="notice" class="notice notice-info" role="status">{{ notice }}</div>
    <ErrorNotice v-if="!historyOpen && !releaseOpen" :error="error" />

    <form class="g4-toolbar" aria-label="台账筛选" @submit.prevent="load(1)">
      <div class="g4-field g4-field--grow">
        <label for="g4-trace-room">房间</label>
        <input
          id="g4-trace-room"
          v-model="filters.roomId"
          list="g4-trace-rooms"
          autocomplete="off"
          placeholder="36 位房间 UUID"
        />
        <datalist id="g4-trace-rooms">
          <option v-for="room in rooms" :key="room.id" :value="room.id">{{ room.code }} · {{ room.name }}</option>
        </datalist>
        <span v-if="!roomsLoading && !rooms.length && canTrace" class="g4-caption">
          当前身份读不到房间目录（需要 room:manage）；可填写房间 ID，或在地址后加 ?roomId=…
        </span>
      </div>
      <div class="g4-field">
        <label for="g4-trace-start">开始（北京时间）</label>
        <input id="g4-trace-start" v-model="filters.start" type="datetime-local" />
      </div>
      <div class="g4-field">
        <label for="g4-trace-end">结束（北京时间）</label>
        <input id="g4-trace-end" v-model="filters.end" type="datetime-local" />
      </div>
      <div class="g4-field">
        <label for="g4-trace-state">状态</label>
        <select id="g4-trace-state" v-model="filters.state">
          <option value="">全部状态</option>
          <option v-for="option in stateOptions" :key="option.value" :value="option.value">{{ option.label }}</option>
        </select>
      </div>
      <div class="g4-field">
        <label for="g4-trace-source">来源</label>
        <select id="g4-trace-source" v-model="filters.sourceType">
          <option value="">全部来源</option>
          <option v-for="option in sourceOptions" :key="option.value" :value="option.value">{{ option.label }}</option>
        </select>
      </div>
      <div class="g4-field">
        <label for="g4-trace-seat">座位 ID（可选）</label>
        <input id="g4-trace-seat" v-model="filters.seatId" autocomplete="off" placeholder="36 位 UUID" />
      </div>
      <div class="g4-actions">
        <button class="button button-primary" type="submit" :disabled="loading || !filters.roomId">查询</button>
      </div>
    </form>

    <section class="g4-panel" aria-label="占用台账" :aria-busy="loading">
      <div class="g4-panel-heading">
        <div>
          <h2>占用记录</h2>
          <p>{{ loading ? '正在读取台账…' : `区间内共 ${total} 条记录（含已解除的历史）` }}</p>
        </div>
        <span class="g4-caption">终态墓碑永久保留，不因释放而删除</span>
      </div>

      <div v-if="loading" class="g4-empty" role="status">正在读取台账…</div>
      <div v-else-if="!claims.length" class="g4-empty">
        <h2>{{ error ? '暂时无法读取台账' : '该区间没有占用记录' }}</h2>
        <p>{{ error ? '请稍后重试；错误编号见上方提示。' : '可以扩大查询区间，或确认房间选择是否正确。' }}</p>
      </div>
      <table v-else class="g4-table">
        <caption class="g4-caption" style="text-align: left; padding: 0 18px 10px">占用台账</caption>
        <thead>
          <tr>
            <th scope="col">来源</th>
            <th scope="col">座位</th>
            <th scope="col">区间</th>
            <th scope="col">状态</th>
            <th scope="col">生效时刻</th>
            <th scope="col">来源版本</th>
            <th scope="col">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="claim in claims" :key="claim.id">
            <td data-label="来源">
              <strong>{{ sourceText(claim.source.type) }}</strong>
              <span class="g4-subline">{{ shortId(claim.source.id) }} · 台账 {{ shortId(claim.id) }}</span>
            </td>
            <td data-label="座位">{{ claim.seatId ? shortId(claim.seatId) : '整间' }}</td>
            <td data-label="区间">{{ claimPeriod(claim.start, claim.end) }}</td>
            <td data-label="状态"><span :class="stateClass(claim.state)"><i></i>{{ claimStateText(claim.state) }}</span></td>
            <td data-label="生效时刻">{{ displayTime(claim.effectiveAt) }}</td>
            <td data-label="来源版本">{{ claim.sourceVersion }}</td>
            <td data-label="操作">
              <div class="g4-actions">
                <button class="text-button" type="button" @click="openHistory(claim)">历史</button>
                <button v-if="canRelease(claim)" class="text-button" type="button" @click="openRelease(claim)">解除停用</button>
              </div>
            </td>
          </tr>
        </tbody>
      </table>

      <div class="g4-pagination">
        <span>第 {{ page }} / {{ pages }} 页 · 每页 {{ pageSize }} 条</span>
        <div class="g4-actions">
          <button class="button button-secondary" type="button" :disabled="loading || page <= 1" @click="load(page - 1)">上一页</button>
          <button class="button button-secondary" type="button" :disabled="loading || page >= pages" @click="load(page + 1)">下一页</button>
        </div>
      </div>
    </section>

    <G4Dialog
      :open="historyOpen"
      :title="historyClaim ? `台账历史 · ${shortId(historyClaim.id)}` : '台账历史'"
      description="只追加记录：每次状态变化都保留生效时刻、处理时刻与操作编号。"
      @close="closeHistory"
    >
      <ErrorNotice :error="error" />
      <div v-if="historyClaim" class="g4-section">
        <dl class="g4-facts">
          <div><dt>来源</dt><dd>{{ sourceText(historyClaim.source.type) }} · {{ shortId(historyClaim.source.id) }}</dd></div>
          <div><dt>当前状态</dt><dd>{{ claimStateText(historyClaim.state) }}</dd></div>
          <div><dt>区间</dt><dd>{{ claimPeriod(historyClaim.start, historyClaim.end) }}</dd></div>
          <div><dt>建立原因</dt><dd>{{ historyClaim.reason }}</dd></div>
          <div v-if="historyClaim.releaseReason"><dt>释放原因</dt><dd>{{ historyClaim.releaseReason }}</dd></div>
          <div v-if="historyClaim.releasedAt"><dt>释放时刻</dt><dd>{{ displayTime(historyClaim.releasedAt) }}</dd></div>
        </dl>
      </div>
      <div v-if="historyLoading" class="g4-empty" role="status">正在读取历史…</div>
      <table v-else class="g4-table">
        <caption class="g4-caption" style="text-align: left; padding: 0 0 8px">历史记录（共 {{ historyTotal }} 条）</caption>
        <thead>
          <tr>
            <th scope="col">状态</th>
            <th scope="col">生效时刻</th>
            <th scope="col">处理时刻</th>
            <th scope="col">原因</th>
            <th scope="col">操作编号</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="item in historyItems" :key="item.eventId">
            <td data-label="状态">{{ claimStateText(item.state) }}</td>
            <td data-label="生效时刻">{{ displayTime(item.effectiveAt) }}</td>
            <td data-label="处理时刻">{{ displayTime(item.processedAt) }}</td>
            <td data-label="原因">{{ item.reason }}</td>
            <td data-label="操作编号"><span class="g4-mono">{{ shortId(item.operationId) }}</span></td>
          </tr>
        </tbody>
      </table>
      <div v-if="historyTotal > historyPageSize" class="g4-pagination">
        <span>第 {{ historyPage }} / {{ historyPages }} 页</span>
        <div class="g4-actions">
          <button class="button button-secondary" type="button" :disabled="historyLoading || historyPage <= 1" @click="loadHistory(historyPage - 1)">上一页</button>
          <button class="button button-secondary" type="button" :disabled="historyLoading || historyPage >= historyPages" @click="loadHistory(historyPage + 1)">下一页</button>
        </div>
      </div>
      <div class="g4-dialog-actions">
        <button class="button button-secondary" type="button" @click="closeHistory">关闭</button>
      </div>
    </G4Dialog>

    <G4Dialog
      :open="releaseOpen"
      :title="releaseClaim ? `解除停用 · ${shortId(releaseClaim.id)}` : '解除停用'"
      description="只解除这一项管理员停用；维修、其他停用与预约占用不受影响，原记录不复活。"
      @close="closeRelease"
    >
      <ErrorNotice :error="error" />
      <p v-if="uncertain" class="notice notice-info" role="status">提交结果尚未确认。请重试本次操作，或关闭后刷新台账核实。</p>
      <div v-if="releaseClaim" class="g4-section">
        <dl class="g4-facts">
          <div><dt>范围</dt><dd>{{ releaseClaim.seatId ? `座位 ${shortId(releaseClaim.seatId)}` : '整间' }}</dd></div>
          <div><dt>停用区间</dt><dd>{{ claimPeriod(releaseClaim.start, releaseClaim.end) }}</dd></div>
          <div><dt>台账版本</dt><dd>{{ releaseClaim.version }}</dd></div>
          <div><dt>停用原因</dt><dd>{{ releaseClaim.reason }}</dd></div>
        </dl>
      </div>
      <div class="g4-field g4-field--full" style="margin-top: 18px">
        <label for="g4-release-reason">解除原因</label>
        <input id="g4-release-reason" v-model="releaseReason" maxlength="1000" autocomplete="off" placeholder="例如 检修完成，恢复开放" />
      </div>
      <div class="g4-dialog-actions">
        <button class="button button-secondary" type="button" :disabled="busy" @click="closeRelease">取消</button>
        <button class="button button-primary" type="button" :disabled="busy" @click="submitRelease">
          {{ busy ? '正在解除…' : uncertain ? '重试本次解除' : '确认解除' }}
        </button>
      </div>
    </G4Dialog>
  </template>
</template>
