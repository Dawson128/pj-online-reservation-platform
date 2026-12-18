<script setup lang="ts">
import { stamp } from './format'
import { evidenceLabels, violationStates, type Violation } from './model'
defineProps<{ violation: Violation }>()
</script>
<template>
  <section class="stack">
    <div class="row apart">
      <h3>{{ violation.reason }}</h3><span class="tag">{{ violationStates[violation.status] }}</span>
    </div>
    <dl class="facts">
      <dt>违约编号</dt><dd>{{ violation.id }}</dd>
      <dt>发生时间</dt><dd>{{ stamp(violation.occurredAt) }}</dd>
      <dt>处理时间</dt><dd>{{ stamp(violation.processedAt) }}</dd>
      <dt>原预约</dt><dd>{{ violation.reservationId }}</dd>
      <template v-if="violation.correction">
        <dt>冲正时间</dt><dd>{{ stamp(violation.correction.correctedAt) }}</dd>
        <dt>冲正理由</dt><dd>{{ violation.correction.reason }}</dd>
        <dt>冲正证据</dt><dd><p v-for="e in violation.correction.evidence" :key="e.kind + e.id">{{ evidenceLabels[e.kind] }} · {{ e.id }}</p></dd>
      </template>
    </dl>
  </section>
</template>
