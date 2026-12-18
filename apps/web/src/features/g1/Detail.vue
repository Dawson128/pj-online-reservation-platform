<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { hasAction, session } from '../../app/session'
import { canAct, checkinOpensAt, dateOf, validText } from './format'
import { path, useRead, useWrite } from '../../shared/ui/requests'
import { rebookLocation, statuses, type Reservation } from './model'
import Feedback from '../../shared/ui/Feedback.vue'
import ReservationFacts from './ReservationFacts.vue'
const route = useRoute()
const id = encodeURIComponent(String(route.params.id))
const checkin = route.name === 'g1-checkin'
const managed = route.query.view === 'MANAGED'
const { state, load } = useRead<Reservation>()
const { state: write, send } = useWrite<Reservation>()
const now = ref(Date.now()), cooldown = ref(0)
const reason = ref(''), code = ref(''), notice = ref('')
const endpoint = path('reservations/' + id)
// Keep the local cutoff for stale pages. A fresh grant received after that
// cutoff is evidence of a fast device clock. Polling and POST use database time.
const receivedAt = ref(0)
watch(() => state.value, () => { receivedAt.value = Date.now() }, { flush: 'sync' })
function recheck() {
  if (!document.hidden && !write.busy && !write.unknown && !state.busy) void load(endpoint, true)
}
function tick() {
  const previous = now.value
  now.value = Date.now()
  if (checkin && dateOf(previous) !== dateOf(now.value) && !write.unknown && !write.busy) code.value = ''
}
function resume() {
  tick()
  recheck()
}
// Only a fresh server response can grant check-in. Re-read at opening even if
// an earlier poll is still in flight. useRead discards superseded responses.
watch(() => state.value, (r, _, cleanup) => {
  if (!checkin || r?.status !== 'RESERVED' || r.ownerId !== session.state.principal?.userId ||
      !hasAction('reservation:checkin') || r.allowedActions?.includes('reservation:checkin')) return
  const remaining = checkinOpensAt(r) - Date.now()
  // Bound retries for small clock differences or a response straddling opening.
  if (remaining < -3000) return
  const timer = setTimeout(() => {
    tick()
    if (!document.hidden && !write.busy && !write.unknown) void load(endpoint, true)
  }, remaining > 0 ? remaining : 1000)
  cleanup(() => clearTimeout(timer))
})
const clock = setInterval(tick, 1000)
const poll = setInterval(() => {
  const status = state.value?.status
  if (status === 'RESERVED' || status === 'CHECKED_IN') recheck()
}, 15000)
document.addEventListener('visibilitychange', resume)
if (checkin) window.addEventListener('focus', resume)
onUnmounted(() => {
  clearInterval(clock)
  clearInterval(poll)
  document.removeEventListener('visibilitychange', resume)
  window.removeEventListener('focus', resume)
})
const own = computed(() => state.value?.ownerId === session.state.principal?.userId)
function eligible(action: 'reservation:cancel'|'reservation:checkin') {
  const r = state.value
  if (!r || !canAct(r, action, session.state.principal?.userId, hasAction(action))) return false
  const deadline = Date.parse(action === 'reservation:cancel' ? r.start : r.checkinDeadline)
  return now.value < deadline || receivedAt.value >= deadline
}
function refresh() { return load(endpoint) }
void refresh()
async function submit() {
  const r = state.value
  if (!r || state.busy) return
  now.value = Date.now()
  if (!write.unknown && !eligible(checkin ? 'reservation:checkin' : 'reservation:cancel')) return
  if (!write.unknown && (checkin ? Array.from(code.value.trim()).length !== 8 || cooldown.value > now.value : !validText(reason.value))) return
  const data = write.unknown ? await send() : await send(endpoint + (checkin ? '/check-in' : '/cancel'),
    { expectedVersion: r.version, ...(checkin ? { roomCode: code.value.trim() } : { reason: reason.value.trim() }) })
  if (data) {
    code.value = reason.value = ''
    notice.value = '预约 ' + data.id + ' · 操作结果为' + statuses[data.status] + '，当前状态见详情。'
    await refresh()
  } else if (!write.unknown && (write.status === 403 || write.status === 404 || write.status === 409 || write.code === 'CHECKIN_WINDOW_CLOSED')) await refresh()
  else if (write.status === 429) cooldown.value = Date.now() + (write.retryAfter ?? 300) * 1000
}
</script>
<template>
  <div class="stack frame">
    <div class="row apart">
      <RouterLink class="link" v-if="checkin" :to="'/study/reservations/' + id">返回预约详情</RouterLink>
      <RouterLink class="link" v-else :to="managed ? '/admin/reservations' : '/study/reservations'">{{ managed ? '预约明细' : '我的预约' }}</RouterLink>
      <button type="button" class="link" :disabled="state.busy || write.busy || write.unknown" @click="refresh">刷新详情</button>
    </div>
    <p role="status" v-if="notice" class="notice notice-info">{{ notice }}</p>
    <Feedback v-if="!state.value" :state="state" @retry="refresh" />
    <Feedback :state="write" loading="正在提交…" @retry="submit" />
    <article v-if="state.value" class="panel stack">
      <ReservationFacts :record="state.value" />
      <div v-if="own && !managed" class="stack divider">
        <div v-if="!checkin" class="row">
          <RouterLink v-if="state.value.status === 'RESERVED' && hasAction('reservation:checkin')" class="button button-primary" :to="'/study/reservations/' + id + '/checkin'">预约签到</RouterLink>
          <RouterLink v-if="hasAction('reservation:create')" class="button button-secondary" :to="rebookLocation(state.value)">再次预约</RouterLink>
          <RouterLink v-if="state.value.violationId && hasAction('violation:read-own')" class="link" :to="{ name: 'g1-violations', query: { roomId: state.value.roomId, violationId: state.value.violationId } }">查看关联违约</RouterLink>
        </div>
        <form v-if="checkin && state.value.status === 'RESERVED' && hasAction('reservation:checkin')" class="stack" @submit.prevent="submit">
          <label>教室签到码<input v-model="code" required maxlength="16" autocomplete="off" autocapitalize="off"
            spellcheck="false" placeholder="请输入 8 位编码" :disabled="write.busy || write.unknown"></label>
          <p class="hint">使用签到当天的教室编码，午夜后需换新码。5 分钟内错 5 次将暂停 5 分钟。</p>
          <p v-if="!eligible('reservation:checkin')">当前无法签到，请核对签到窗口和预约状态，以服务器时间为准。</p>
          <button class="button button-primary" :disabled="state.busy || !eligible('reservation:checkin') || write.busy || write.unknown || Array.from(code.trim()).length !== 8 || cooldown > now">
            {{ cooldown > now ? Math.ceil((cooldown - now) / 1000) + ' 秒后重试' : '确认签到' }}
          </button>
        </form>
        <form v-if="!checkin && eligible('reservation:cancel')" class="stack" @submit.prevent="submit">
          <label>取消原因<textarea required v-model="reason" :disabled="write.busy || write.unknown" placeholder="如需取消，请填写 1 至 1000 字的原因"></textarea></label>
          <p v-if="reason && !validText(reason)" role="alert">取消原因须为 1 至 1000 字。</p>
          <button class="button button-secondary" :disabled="state.busy || write.busy || write.unknown || !validText(reason)">取消预约</button>
        </form>
      </div>
      <p v-else-if="checkin" role="alert">仅预约人可以签到。</p>
    </article>
  </div>
</template>
