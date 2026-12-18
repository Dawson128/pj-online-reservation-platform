<script setup lang="ts">
import { ref } from 'vue'
import { useRoute } from 'vue-router'
import { hasAction, session } from '../../app/session'
import { path, useRead } from '../../shared/ui/requests'
import { stamp } from './format'
import { appealStates, evidenceLabels, type Appeal } from './model'
import Trace from './Trace.vue'
import Feedback from '../../shared/ui/Feedback.vue'
import Decision from './Decision.vue'
import ReservationFacts from './ReservationFacts.vue'
import ViolationFacts from './ViolationFacts.vue'
const id = encodeURIComponent(String(useRoute().params.id))
const { state, load } = useRead<Appeal>()
const notice = ref('')
function refresh(message?: string) {
  if (message !== undefined) notice.value = message
  void load(path('appeals/' + id), true)
}
refresh()
</script>
<template>
  <div class="stack frame">
    <div class="row">
      <RouterLink v-if="hasAction('violation:read-own')" to="/study/violations" class="link">我的违约</RouterLink>
      <RouterLink v-if="hasAction('violation:review')" to="/admin/appeals" class="link">申诉管理</RouterLink>
    </div>
    <p role="status" class="notice notice-info" v-if="notice">{{ notice }}</p>
    <Feedback :state="state" @retry="refresh()" />
    <template v-if="state.value">
      <article class="panel stack">
        <div class="row apart"><h2>申诉处理</h2><span class="tag">{{ appealStates[state.value.status] }}</span></div>
        <dl class="facts">
          <dt>申诉编号</dt><dd>{{ state.value.id }}</dd>
          <dt>提交时间</dt><dd>{{ stamp(state.value.createdAt) }}</dd>
          <dt>申诉内容</dt><dd>{{ state.value.text }}</dd>
          <template v-if="state.value.decidedAt">
            <dt>决定时间</dt><dd>{{ stamp(state.value.decidedAt) }}</dd>
            <dt>决定理由</dt><dd>{{ state.value.decisionReason }}</dd>
            <dt>关联证据</dt><dd><p v-for="e in state.value.evidence" :key="e.kind + e.id">{{ evidenceLabels[e.kind] }} · {{ e.id }}</p></dd>
          </template>
        </dl>
        <ViolationFacts class="divider" :violation="state.value.violation" />
        <ReservationFacts class="divider" :record="state.value.reservation" />
        <Trace v-if="state.value.status !== 'PENDING' || !state.value.allowedActions.includes('violation:review')" :target="state.value.reservation" />
        <Decision v-if="state.value.status === 'PENDING' &&
          session.state.principal?.grants.some(g => g.action === 'violation:review') &&
          state.value.allowedActions.includes('violation:review')"
          :violation="state.value.violation" :appeal="state.value" @refresh="refresh" />
      </article>
    </template>
  </div>
</template>
