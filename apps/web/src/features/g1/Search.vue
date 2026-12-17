<script setup lang="ts">
import { computed, onMounted, onUnmounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { hasAction, session } from '../../app/session'
import { path, useRead, useWrite } from '../../shared/ui/requests'
import { initialTime, isId, openHours, period, periodError, span, stamp } from './format'
import { reasons, sockets, statuses, type Page, type Reservation, type RoomResult, type RulesView, type SeatResult } from './model'
import Pager from '../../shared/ui/Pager.vue'
import Feedback from '../../shared/ui/Feedback.vue'

const route = useRoute()
const original = String(route.query.seatId ?? '')
const historyState = useRouter().options.history.state
const originalLabel = historyState.rebookSeatId === original &&
  historyState.rebookOwnerId === session.state.principal?.userId &&
  typeof historyState.rebookRoomName === 'string' && typeof historyState.rebookSeatCode === 'string'
  ? '原座位 · ' + historyState.rebookRoomName + ' · ' + historyState.rebookSeatCode + ' 座'
  : '原座位'
const { state: rules, load: readRules } = useRead<RulesView>()
const rooms = useRead<Page<RoomResult>>(), seats = useRead<Page<SeatResult>>()
const departments = useRead<Page<{id: string; name: string}>>()
const names = reactive(new Map<string, string>())
const { state: write, send, clear } = useWrite<Reservation>()
const current = useRead<Reservation>()
const verified = ref(false)
const locked = computed(() => write.busy || write.unknown || current.state.busy)
const form = reactive({ ...initialTime(), area: '', seatCode: '', socketTypes: [] as string[] })
if (original) form.date = ''
const windowTime = computed(() => form.date ? period(form.date, form.startHour, form.hours) : null)
const selected = ref<{ id: string; label: string } | null>(null)
const room = ref<RoomResult['room'] | null>(null)
const error = ref(''), notice = ref('')
const result = ref<Reservation | null>(null)
const confirmation = ref<HTMLElement>()
const seatList = ref<HTMLElement>()
let offset = 0, version = ''
async function refresh() {
  if (document.hidden) return
  const view = await readRules(path('reservation-rules'))
  if (!view) return
  offset = Date.parse(view.asOf) - Date.now()
  if (version && version !== view.configVersion) notice.value = '预约规则已更新，请核对原时段后再提交。'
  version = view.configVersion
}
async function readNames() {
  for (let page = 1; ; page++) {
    const response = await departments.load('/api/m2/departments?pageSize=100&page=' + page)
    if (!response) return
    for (const dept of response.items) names.set(dept.id, dept.name)
    if (page * response.pageSize >= response.total || !response.items.length) return
  }
}
onMounted(() => {
  void refresh()
  if (!original) void readNames()
  document.addEventListener('visibilitychange', refresh)
  window.addEventListener('focus', refresh)
})
onUnmounted(() => {
  document.removeEventListener('visibilitychange', refresh)
  window.removeEventListener('focus', refresh)
})
watch(form, () => {
  error.value = ''
  selected.value = null
  room.value = null
  rooms.clear()
  seats.clear()
  clear()
})
watch(selected, v => { if (v) confirmation.value?.focus() }, { flush: 'post' })
const roomsPage = ref(1), seatsPage = ref(1)
function browse(page = 1) {
  roomsPage.value = page
  void rooms.load(path('rooms', { ...windowTime.value, area: form.area, page, pageSize: 6 }))
}
function findSeats(page = 1) {
  seatsPage.value = page
  void seats.load(path('seats', { ...windowTime.value, area: form.area, roomId: room.value?.id,
    seatCode: form.seatCode, socketTypes: form.socketTypes, page, pageSize: 10 }))
}
function restrict(target: typeof room.value) {
  room.value = target
  findSeats()
  seatList.value?.focus()
}
function validate() {
  error.value = rules.value && windowTime.value
    ? periodError(windowTime.value, rules.value.rules, Date.now() + offset) : '请选择预约时段并获取当前规则。'
  return !error.value
}
function search() {
  if (!validate() || locked.value) return
  clear()
  selected.value = null
  if (original) {
    if (!isId(original)) { error.value = '座位编号无效，请从预约详情重新进入。'; return }
    selected.value = { id: original, label: originalLabel }
  } else {
    room.value = null
    browse()
    findSeats()
  }
}
async function book() {
  if (current.state.busy) return
  if (!write.unknown && (!validate() || !selected.value || !hasAction('reservation:create'))) return
  const data = write.unknown ? await send() : await send(path('reservations'), { seatId: selected.value!.id, ...windowTime.value })
  if (data) {
    const detail = hasAction('reservation:read-own') ? await current.load(path('reservations/' + data.id)) : null
    result.value = detail || data
    verified.value = !!detail
    selected.value = null
    window.scrollTo(0, 0)
  } else if (write.code === 'TIME_RULE_VIOLATION') {
    void refresh()
  } else if (original && write.status === 404 && !write.unknown) {
    error.value = '原座位已不可见或不可用，请换座位后再试。'
  } else if (write.status === 409 && !original && !write.unknown) {
    selected.value = null
    browse(roomsPage.value)
    findSeats(seatsPage.value)
  }
}
</script>
<template>
  <div v-if="result" class="panel stack frame" role="status">
    <h2 v-if="!verified">预约已受理，暂时无法核实当前状态，请查看预约详情。</h2>
    <h2 v-else>{{ result.status === 'RESERVED' ? '预约成功' : '已找到原预约' }} · {{ statuses[result.status] }}</h2>
    <p>{{ result.roomName }} · {{ result.seatCode }} 座</p>
    <p>{{ span(result) }}</p>
    <p>预约编号 {{ result.id }}</p>
    <div v-if="hasAction('reservation:read-own')" class="row">
      <RouterLink :to="'/study/reservations/' + result.id" class="button button-primary">查看预约详情</RouterLink>
      <RouterLink to="/study/reservations" class="link">我的预约</RouterLink>
    </div>
    <button type="button" class="link" @click="result = null; rooms.clear(); seats.clear()">继续选择时段</button>
  </div>
  <div v-else class="stack">
    <section class="panel stack highlight" aria-live="polite">
      <Feedback :state="rules" loading="正在获取当前规则" @retry="refresh" />
      <p v-if="rules.error">规则暂不可用，已暂停新预约。</p>
      <template v-if="rules.value">
        <div class="row apart">
          <h2>整点起止 · 每次 1 至 {{ rules.value.rules.maxHours }} 小时</h2>
          <span>最多提前 {{ rules.value.rules.advanceDays }} 天</span>
        </div>
        <div class="row apart hint">
          <span>签到从开始前 {{ rules.value.rules.earlyMinutes }} 分钟起，到开始后 {{ rules.value.rules.lateMinutes }} 分钟前截止。</span>
          <span>规则版本 {{ rules.value.configVersion }} · {{ stamp(rules.value.effectiveAt) }} 生效</span>
        </div>
        <p v-if="notice">{{ notice }}</p>
      </template>
    </section>
    <template v-if="hasAction('room:read') || (original && hasAction('reservation:create'))">
      <form v-show="!selected" class="panel stack" @submit.prevent="search">
        <div v-if="original" class="row apart"><h2>再次预约 · 请选择新时段</h2><RouterLink class="link" to="/study/search">换座位</RouterLink></div>
        <p v-if="original && originalLabel !== '原座位'">{{ originalLabel }}</p>
        <fieldset class="stack" :disabled="locked">
          <div class="fields">
            <label>预约日期<input type="date" v-model="form.date" required></label>
            <label>开始时间<select v-model="form.startHour">
              <option v-for="n in 24" :key="n" :value="n - 1">{{ String(n - 1).padStart(2, '0') }}:00</option>
            </select></label>
            <label>预约时长<select v-model="form.hours">
              <option v-for="n in 8" :key="n" :value="n" :disabled="!!rules.value && n > rules.value.rules.maxHours">{{ n }} 小时</option>
            </select></label>
            <template v-if="!original">
              <label>区域<input v-model="form.area" maxlength="100" placeholder="全部区域"></label>
              <label>座位编号<input v-model="form.seatCode" maxlength="40" placeholder="输入部分编号"></label>
            </template>
          </div>
          <div class="row apart">
            <div class="row" v-if="!original">
              <label class="choice" v-for="(label, key) in sockets" :key="key">
                <input type="checkbox" v-model="form.socketTypes" :value="key">{{ label }}
              </label>
              <span class="hint">不选即不限</span>
            </div>
            <button class="button button-primary" :disabled="!rules.value">{{ original ? '核对新时段' : '查询空间与座位' }}</button>
          </div>
          <p class="hint" v-if="windowTime">{{ span(windowTime) }} · 提交时会重新核验可用性与规则。</p>
        </fieldset>
      </form>
      <section v-if="selected && windowTime" ref="confirmation" tabindex="-1" class="panel stack frame">
        <h2>确认预约</h2>
        <h3>{{ selected.label }}</h3>
        <p>{{ span(windowTime) }}</p>
        <p class="hint">到场后请在签到窗口内输入教室当日编码。逾期未签到将取消预约并记录违约。</p>
        <div class="row">
          <button class="button button-primary" type="button" :disabled="locked || !rules.value" @click="book">确认提交预约</button>
          <button class="button button-secondary" type="button" :disabled="locked" @click="selected = null; clear(); error = ''">返回修改</button>
        </div>
      </section>
      <p v-if="error" role="alert" class="notice notice-error">{{ error }}</p>
      <Feedback :state="write" loading="正在提交预约…" @retry="book" />
      <template v-if="!selected && !original">
        <Feedback :state="rooms.state" @retry="browse(roomsPage)" />
        <section v-if="rooms.state.value" class="stack">
          <div class="row apart"><h2>自习空间</h2><span class="hint">可预约数量按所选时段计算，不含插座和座位编号筛选。</span></div>
          <p v-if="!rooms.state.value.items.length" class="empty">没有符合条件的空间，请调整区域或时段。</p>
          <div class="cards">
            <article v-for="item in rooms.state.value.items" :key="item.room.id" class="stack panel" :class="{highlight: room?.id === item.room.id}">
              <div class="row apart"><h3>{{ item.room.name }} · {{ item.room.code }}</h3><span class="tag">{{ item.availableSeatCount }} 席可约</span></div>
              <div class="hint">
                <p>{{ item.room.area }} · {{ item.room.location }}</p>
                <p>开放范围 · {{ item.room.schoolWide ? '全校' : (names.get(item.room.deptId!) || '指定院系 ' + item.room.deptId) }}</p>
                <p>{{ form.date }} · {{ openHours(item.room.opening, form.date) }}</p>
                <p v-if="form.startHour + form.hours > 24 && windowTime">次日 · {{ openHours(item.room.opening, windowTime.end.slice(0,10)) }}</p>
                <p v-if="item.reasons.length">{{ item.reasons.map(r => reasons[r] || r).join('、') }}</p>
                <p v-else-if="!item.availableSeatCount">该时段暂无空座</p>
              </div>
              <div class="row">
                <button type="button" class="button button-secondary" :disabled="!item.availableSeatCount" @click="restrict(item.room)">查看该空间座位</button>
                <RouterLink v-if="hasAction('room:display')" class="link" :to="'/rooms/' + item.room.id + '/display'">展示签到码</RouterLink>
              </div>
            </article>
          </div>
          <Pager :data="rooms.state.value" @change="browse" />
        </section>
        <section ref="seatList" tabindex="-1" class="stack">
          <Feedback :state="seats.state" @retry="findSeats(seatsPage)" />
          <template v-if="seats.state.value">
            <div class="row apart">
              <h2>{{ room?.name || '全部空间' }} · 可预约座位</h2>
              <button class="link" type="button" v-if="room" @click="restrict(null)">查看全部空间座位</button>
            </div>
            <p class="empty" v-if="!seats.state.value.items.length">无可预约座位，请更换时段或放宽筛选条件。</p>
            <div class="results">
              <article class="panel stack" v-for="{seat, roomName} in seats.state.value.items" :key="seat.id">
                <div><p class="hint">{{ roomName }}</p><h3 class="primary-number">{{ seat.code }}</h3><p>{{ sockets[seat.socketType] }}</p></div>
                <button v-if="hasAction('reservation:create') && seat.allowedActions.includes('reservation:create')" class="button button-primary" type="button"
                  @click="clear(); selected = { id: seat.id, label: roomName + ' · ' + seat.code + ' 座 · ' + sockets[seat.socketType] }">选择座位</button>
              </article>
            </div>
            <Pager :data="seats.state.value" @change="findSeats" />
          </template>
        </section>
      </template>
    </template>
    <p v-else class="notice notice-error" role="alert">当前账户没有空间查询权限。</p>
  </div>
</template>
