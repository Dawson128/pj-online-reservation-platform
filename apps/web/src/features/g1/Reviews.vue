<script setup lang="ts">
import { reactive, ref } from 'vue'
import { useRoute } from 'vue-router'
import { hasAction } from '../../app/session'
import { path, useRead } from '../../shared/ui/requests'
import { stamp, uuidPattern } from './format'
import { violationStates, appealStates, type Violation, type Appeal, type Page } from './model'
import Pager from '../../shared/ui/Pager.vue'
import Feedback from '../../shared/ui/Feedback.vue'
import ViolationCard from './ViolationCard.vue'
const route = useRoute()
const managed = route.name === 'g1-corrections'
const reviews = route.name === 'g1-reviews'
const target = String(route.query.violationId || '')
const form = reactive({ roomId: String(route.query.roomId || ''), status: '', date: '' })
let filters = { ...form }
const notice = ref(''), current = ref(1)
const { state, load } = useRead<Page<Violation | Appeal>>()
async function fetchPage(page = 1, locate = false) {
  current.value = page
  const data = await load(reviews ? path('admin/appeals', { roomId: filters.roomId, status: filters.status, page })
    : path('violations', { ...filters, view: managed ? 'MANAGED' : 'OWN', page }))
  if (locate && data && !data.items.some(v => v.id === target)) {
    if (data.items.length && page * data.pageSize < data.total) void fetchPage(page + 1, true)
    else notice.value = '未找到关联违约，请重新查询。'
  }
}
function search() { filters = { ...form }; notice.value = ''; void fetchPage() }
function refresh(message: string) { notice.value = message; void fetchPage(current.value) }
void fetchPage(1, !!target && !managed && !reviews)
</script>
<template>
  <div class="frame stack">
    <div class="row" v-if="reviews && hasAction('violation:read')"><RouterLink to="/admin/violations" class="link">查看违约与直接纠错</RouterLink></div>
    <form class="panel fields" @submit.prevent="search">
      <label v-if="!reviews">发生日期<input type="date" v-model="form.date"></label>
      <label>空间 ID<input v-model.trim="form.roomId" :pattern="uuidPattern" placeholder="全部空间" title="请输入空间 UUID"></label>
      <label>{{ reviews ? '申诉状态' : '违约状态' }}
        <select v-model="form.status">
          <option value="">全部状态</option>
          <option v-for="(label, key) in (reviews ? appealStates : violationStates)" :key="key" :value="key">{{ label }}</option>
        </select>
      </label>
      <button class="button button-primary" :disabled="state.busy">查询</button>
    </form>
    <p v-if="notice" role="status" class="notice notice-info">{{ notice }}</p>
    <Feedback :state="state" @retry="fetchPage(current)" />
    <template v-if="state.value">
      <div class="empty" v-if="!state.value.items.length">
        <p>{{ reviews ? '暂无符合条件的申诉' : '暂无符合条件的违约记录' }}</p>
        <button class="link" type="button" @click="form.roomId = form.date = form.status = ''; search()">清除筛选并刷新</button>
      </div>
      <template v-for="item in state.value.items" :key="item.id">
        <article v-if="'violation' in item" class="stack panel">
          <div class="row apart"><h3>{{ item.reservation.roomName }} · {{ item.reservation.seatCode }} 座</h3><span class="tag">{{ appealStates[item.status] }}</span></div>
          <p>{{ item.text }}</p>
          <div class="row apart"><p class="hint">{{ stamp(item.createdAt) }} 提交 · {{ item.id }}</p><RouterLink :to="'/appeals/' + item.id" class="button button-secondary">申诉详情</RouterLink></div>
        </article>
        <ViolationCard v-else :violation="item" :managed="managed" :expanded="item.id === target" @refresh="refresh" />
      </template>
      <Pager :data="state.value" @change="fetchPage" />
    </template>
  </div>
</template>
