<script setup lang="ts">
import { reactive, ref } from 'vue'
import { useRoute } from 'vue-router'
import { hasAction } from '../../app/session'
import { path, useRead } from '../../shared/ui/requests'
import { uuidPattern, span, stamp } from './format'
import { rebookLocation, statuses, type Reservation, type Page } from './model'
import Feedback from '../../shared/ui/Feedback.vue'
import Pager from '../../shared/ui/Pager.vue'
const route = useRoute()
const managed = route.name === 'g1-managed'
const form = reactive({ date: String(route.query.date || ''), roomId: String(route.query.roomId || ''), status: '' })
let filters = { ...form }
const { state, load } = useRead<Page<Reservation>>()
const current = ref(1)
function fetchPage(page = 1) {
  current.value = page
  void load(path('reservations', { ...filters, page, view: managed ? 'MANAGED' : 'OWN' }))
}
function search() { filters = { ...form }; fetchPage() }
fetchPage()
</script>
<template>
  <div class="stack">
    <div class="row" v-if="managed"><RouterLink to="/statistics" class="link">返回运营统计</RouterLink></div>
    <form class="fields panel" @submit.prevent="search">
      <label>预约日期<input type="date" v-model="form.date"></label>
      <label>空间 ID<input placeholder="全部空间" v-model.trim="form.roomId" :pattern="uuidPattern" title="请输入空间 UUID"></label>
      <label>预约状态<select v-model="form.status"><option value="">全部状态</option>
        <option v-for="(label, key) in statuses" :key="key" :value="key">{{ label }}</option></select></label>
      <button class="button button-primary" :disabled="state.busy">查询预约</button>
      <button type="button" class="button button-secondary" @click="form.date = form.roomId = form.status = ''; search()">重置筛选</button>
    </form>
    <Feedback :state="state" @retry="fetchPage(current)" />
    <template v-if="state.value">
      <div v-if="!state.value.items.length" class="empty">
        <p>{{ managed ? '无符合条件的预约明细' : '无本人历史' }}，请调整筛选条件。</p>
        <RouterLink v-if="!managed && hasAction('room:read')" class="link" to="/study/search">查找自习座位</RouterLink>
      </div>
      <article v-for="r in state.value.items" :key="r.id" class="panel row apart">
        <div>
          <div class="row"><h3>{{ r.roomName }} · {{ r.seatCode }} 座</h3><span class="tag">{{ statuses[r.status] }}</span></div>
          <p>{{ span(r) }}</p>
          <p class="hint">预约编号 {{ r.id }} · {{ r.checkedInAt ? '签到于 ' + stamp(r.checkedInAt) : '未签到' }}</p>
          <p class="hint" v-if="r.cancelledAt">{{ stamp(r.cancelledAt) }} 取消 · {{ r.cancelReason }}</p>
          <p class="hint" v-if="r.violationId">关联违约 {{ r.violationId }}</p>
        </div>
        <div class="row">
          <button class="link" type="button" @click="form.roomId = r.roomId; search()">同一空间</button>
          <RouterLink class="button button-secondary" :to="{ name: 'g1-detail', params: { id: r.id }, query: managed ? { view: 'MANAGED' } : {} }">预约详情</RouterLink>
          <RouterLink v-if="!managed && hasAction('reservation:create')" class="link" :to="rebookLocation(r)">再次预约</RouterLink>
        </div>
      </article>
      <Pager :data="state.value" @change="fetchPage" />
    </template>
  </div>
</template>
