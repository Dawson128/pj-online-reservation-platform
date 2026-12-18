<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRouter } from 'vue-router'
import { hasAction, session } from '../../app/session'
import { path, useRead, useWrite } from '../../shared/ui/requests'
import { validText } from './format'
import type { Appeal, Reservation, Violation } from './model'
import Decision from './Decision.vue'
import ViolationFacts from './ViolationFacts.vue'
import ReservationFacts from './ReservationFacts.vue'
import Feedback from '../../shared/ui/Feedback.vue'
const { violation, managed, expanded } = defineProps<{ violation: Violation; managed: boolean; expanded: boolean }>()
const emit = defineEmits<{ refresh: [message: string] }>()
const router = useRouter()
const text = ref(''), open = ref(expanded)
const { state, load } = useRead<Reservation>()
const { state: write, send } = useWrite<Appeal>()
// Department membership depends on current room ownership and is checked by the service.
function mayActHere(action: string) {
  return session.state.principal?.grants.some(({ action: granted, scope }) =>
    granted === action && (scope.kind === 'SCHOOL' || scope.kind === 'DEPARTMENT' ||
      (scope.kind === 'ROOM' && scope.roomId === violation.roomId)))
}
const mayAppeal = computed(() => !managed && violation.ownerId === session.state.principal?.userId &&
  violation.status === 'ACTIVE' && !violation.appealId && hasAction('violation:appeal'))
function refresh() { void load(path('reservations/' + violation.reservationId)) }
if (open.value) refresh()
async function submit() {
  if (!write.unknown && (!mayAppeal.value || !validText(text.value))) return
  const data = write.unknown ? await send() : await send(path('violations/' + violation.id + '/appeals'), { text: text.value.trim() })
  if (data) await router.push({ name: 'g1-appeal', params: { id: data.id } })
  else if (write.status === 409 && !write.unknown) emit('refresh', write.error)
}
</script>
<template>
  <article class="stack panel" :class="{highlight: expanded}">
    <ViolationFacts :violation="violation" />
    <div class="row">
      <button class="button button-secondary" type="button" :aria-expanded="open" @click="open = !open; if (open) refresh()">
        {{ open ? '收起原预约' : '查看认定依据与签到截止' }}
      </button>
      <RouterLink v-if="violation.appealId && (!managed || mayActHere('violation:review'))" class="link" :to="'/appeals/' + violation.appealId">查看申诉详情</RouterLink>
    </div>
    <template v-if="open">
      <Feedback :state="state" @retry="refresh" />
      <ReservationFacts v-if="state.value" :record="state.value" class="divider" />
    </template>
    <form v-if="mayAppeal" class="stack divider" @submit.prevent="submit">
      <label>申诉内容<textarea required :disabled="write.busy || write.unknown" v-model="text" placeholder="请说明需复核的情况，勿填写无关的个人信息"></textarea></label>
      <div class="row apart">
        <span class="hint">每条违约仅可申诉一次 · {{ Array.from(text.trim()).length }} / 1000 字</span>
        <button class="button button-primary" :disabled="!validText(text) || write.busy || write.unknown">提交申诉</button>
      </div>
      <Feedback :state="write" loading="正在提交申诉…" @retry="submit" />
    </form>
    <Decision v-if="managed && violation.status === 'ACTIVE' && mayActHere('violation:correct')" :violation="violation" :reservation="state.value" @refresh="emit('refresh', $event)" />
  </article>
</template>
