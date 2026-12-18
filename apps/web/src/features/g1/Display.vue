<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { hasAction } from '../../app/session'
import { dateOf, stamp, uuidPattern } from './format'
import { path, useRead } from '../../shared/ui/requests'
import type { DisplayCode } from './model'
import Feedback from '../../shared/ui/Feedback.vue'
const roomId = String(useRoute().params.id || '')
const input = ref('')
const { state, clear, load } = useRead<DisplayCode>()
const authorized = computed(() => hasAction('room:display'))
function current(code: DisplayCode) {
  const now = Date.now()
  return code.roomId === roomId && code.date === dateOf(now)
    && Date.parse(code.validFrom) <= now && now < Date.parse(code.validUntil)
}
const visibleCode = computed(() => state.value && current(state.value) ? state.value : null)
let poll: number, midnight: number
function stop() {
  clearInterval(poll)
  clearTimeout(midnight)
  clear()
}
async function refresh() {
  if (document.hidden || !roomId || !authorized.value || state.busy) return
  const data = await load(path('rooms/' + encodeURIComponent(roomId) + '/display-code'), !!visibleCode.value)
  if (data && !current(data)) {
    clear()
    state.error = '编码已过期，请刷新并检查设备时间。'
  }
}
function restart() {
  stop()
  if (!roomId || document.hidden || !authorized.value) return
  const now = Date.now()
  const nextMidnight = Date.parse(dateOf(now) + 'T00:00:00+08:00') + 86400000
  midnight = window.setTimeout(restart, nextMidnight - now)
  poll = window.setInterval(refresh, 30000)
  void refresh()
}
watch(authorized, restart)
onMounted(() => { document.addEventListener('visibilitychange', restart); restart() })
onUnmounted(() => { document.removeEventListener('visibilitychange', restart); stop() })
</script>
<template>
  <div class="frame stack">
    <p v-if="!authorized" role="alert">当前账户没有展示教室签到码的权限。</p>
    <template v-else-if="roomId">
      <div class="row apart"><RouterLink class="link" to="/rooms/display">更换教室</RouterLink><span>每 30 秒自动刷新</span></div>
      <p>空间 ID · {{ roomId }}</p>
      <Feedback v-if="!visibleCode" :state="state" @retry="refresh" />
      <section v-if="visibleCode" class="panel stack banner">
        <h2>{{ visibleCode.date }} · 当日签到码</h2>
        <p class="code">{{ visibleCode.code }}</p>
        <small>有效至 {{ stamp(visibleCode.validUntil) }} 前，午夜自动换码。</small>
      </section>
    </template>
    <form v-else class="panel stack" @submit.prevent="$router.push({name:'g1-display',params:{id:input}})">
      <label>空间 ID<input v-model.trim="input" :pattern="uuidPattern" title="请输入教室 UUID" required></label>
      <button class="button button-primary">展示签到码</button>
      <RouterLink v-if="hasAction('room:read')" to="/study/search" class="link">从自习空间选择教室</RouterLink>
    </form>
  </div>
</template>
