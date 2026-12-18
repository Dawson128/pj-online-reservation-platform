<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { dateOf, rateText, stamp, validRange } from './format'
import { path, useRead } from '../../shared/ui/requests'
import type { Page, StatisticRoom, Statistics } from './model'
import Feedback from '../../shared/ui/Feedback.vue'
import Trace from './Trace.vue'
import StatisticBasis from './StatisticBasis.vue'
import { dayTarget } from './trace'
import Pager from '../../shared/ui/Pager.vue'
const dates = reactive({ startDate: dateOf(), endDate: dateOf() })
const roomId = ref(''), current = ref(1)
const names = reactive(new Map<string, string>())
const rooms = useRead<Page<StatisticRoom>>()
const stats = useRead<Statistics>()
const valid = computed(() => validRange(dates.startDate, dates.endDate))
async function directory() {
  roomId.value = ''
  stats.clear()
  rooms.clear()
  names.clear()
  if (!valid.value) return
  // P17 pages are independent of P15 pages. Never use a partial catalog on failure.
  for (let page = 1; ; page++) {
    const data = await rooms.load(path('statistics/rooms', { ...dates, page, pageSize: 100 }))
    if (!data) { if (rooms.state.error) names.clear(); return }
    for (const r of data.items) names.set(r.roomId, r.name + ' · ' + r.code + (r.enabled ? '' : '（当前停用）'))
    if (page * data.pageSize >= data.total) break
    if (!data.items.length) { names.clear(); rooms.state.error = '目录已变化，请重新加载。'; return }
  }
  fetchPage()
}
function fetchPage(page = 1) {
  current.value = page
  void stats.load(path('statistics', { ...dates, roomId: roomId.value, page }))
}
watch(dates, directory, { immediate: true })
</script>
<template>
  <div class="stack">
    <form class="panel stack" @submit.prevent="fetchPage()">
      <div class="fields">
        <label>开始日期<input type="date" required v-model="dates.startDate"></label>
        <label>结束日期<input type="date" required v-model="dates.endDate"></label>
        <label>空间<select v-model="roomId" :disabled="!!rooms.state.error || rooms.state.busy || !valid" @change="fetchPage()">
          <option value="">全部授权空间</option>
          <option v-for="[id, name] in names" :key="id" :value="id">{{ name }}</option>
        </select></label>
        <button class="button button-primary" :disabled="!valid || !!rooms.state.error || rooms.state.busy || stats.state.busy">查询统计</button>
        <button class="button button-secondary" type="button" @click="directory">刷新空间目录</button>
      </div>
      <p v-if="!valid" role="alert">开始日期不能晚于结束日期，含首尾最多 31 天。</p>
      <Feedback :state="rooms.state" loading="正在获取授权空间…" @retry="directory" />
    </form>
    <section class="panel highlight stack">
      <h2>预约占用率</h2>
      <p>按日、按空间统计截至查询时刻的有效个人预约占用分钟，占历史可供个人预约座位分钟的比例。分母按当时开放规则扣除停用、维修及整室占用，分母为零时不适用。</p>
      <p class="hint">预约次数和“尚未开始”均排除本人取消、未签到取消和系统取消的预约。明细保留所有记录，已发生的签到、违约和占用仍按历史统计。</p>
      <p class="hint">签到仅表示完成签到，不代表实际在座时长。未来日期仅显示预约数量和明细。</p>
    </section>
    <Feedback :state="stats.state" @retry="fetchPage(current)" />
    <template v-if="stats.state.value">
      <div class="row apart">
        <span class="hint">截至 {{ stamp(stats.state.value.asOf) }} · 口径版本 {{ stats.state.value.definitionVersion }}</span>
        <RouterLink class="link" to="/admin/reservations">查询授权范围预约明细</RouterLink>
      </div>
      <p v-if="!stats.state.value.rows.items.length" class="empty">暂无统计记录，请调整日期或选择其他空间。</p>
      <div class="cards">
        <article v-for="r in stats.state.value.rows.items" :key="r.date + r.roomId" class="panel stack">
          <div><p class="hint">{{ r.date }}</p><h3>{{ names.get(r.roomId) || r.roomId }}</h3></div>
          <div class="row apart">
            <span>预约 {{ r.reservationCount }} 次</span>
            <RouterLink class="link" :to="{name:'g1-managed',query:{date:r.date,roomId:r.roomId}}">预约明细 →</RouterLink>
          </div>
          <template v-if="r.date <= stamp(stats.state.value.asOf).slice(0,10)">
            <dl class="facts divider">
              <dt>已签到</dt><dd>{{ r.checkedInCount }}</dd>
              <dt>有效违约</dt><dd>{{ r.activeViolationCount }}</dd>
              <dt>已冲正违约</dt><dd>{{ r.correctedViolationCount }}</dd>
              <dt>系统取消</dt><dd>{{ r.systemCancelledCount }}</dd>
              <dt>尚未开始</dt><dd>{{ r.futureReservationCount }}</dd>
            </dl>
            <div class="divider">
              <p class="hint">占用 / 可用座位分钟 · {{ r.numeratorSeatMinutes }} / {{ r.denominatorSeatMinutes }}</p>
              <strong class="primary-number">{{ rateText(r.occupancyRate) }}</strong>
            </div>
            <StatisticBasis :room-id="r.roomId" :date="r.date" />
            <Trace :target="dayTarget(r.roomId, r.date)" />
          </template>
        </article>
      </div>
      <Pager :data="stats.state.value.rows" @change="fetchPage" />
    </template>
  </div>
</template>
