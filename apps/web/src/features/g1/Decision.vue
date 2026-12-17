<script setup lang="ts">
import { computed, ref } from 'vue'
import { hasAction } from '../../app/session'
import { dateOf, isId, period, uuidPattern, validText } from './format'
import { path, useWrite } from '../../shared/ui/requests'
import { evidenceLabels, type Appeal, type Evidence, type Reservation, type Violation } from './model'
import AuditEvidence from './AuditEvidence.vue'
import Trace from './Trace.vue'
import Feedback from '../../shared/ui/Feedback.vue'
const props = defineProps<{ violation: Violation; appeal?: Appeal; reservation?: Reservation | null }>()
const emit = defineEmits<{ refresh: [message: string] }>()
type ExtraKind = Exclude<Evidence['kind'], 'RESERVATION'>
const kinds: ExtraKind[] = ['CLAIM', 'AUDIT', 'WORK_ORDER']
const evidenceIdPattern = uuidPattern.replaceAll('a-f', 'a-fA-F')
const decision = ref(''), reason = ref('')
const complete = ref(false)
const includeReservation = ref(true)
const extras = ref<{ key: number; kind: ExtraKind; id: string }[]>([])
let nextKey = 0
const mayTrace = computed(() => hasAction('resource:trace') || hasAction('audit:read'))
const mayAudit = computed(() => hasAction('audit:read'))
const mayWorkOrder = computed(() => hasAction('workorder:read'))
function canAttach(kind: ExtraKind) {
  return { CLAIM: mayTrace.value, AUDIT: mayAudit.value, WORK_ORDER: mayWorkOrder.value }[kind]
}
const original = computed(() => props.appeal?.reservation ?? props.reservation)
const target = computed(() => original.value ?? {
  id: props.violation.reservationId,
  roomId: props.violation.roomId,
  ...period(dateOf(Date.parse(props.violation.occurredAt)), -24, 72),
})
const evidence = computed<Evidence[]>(() => {
  const references: Evidence[] = extras.value.map(({ kind, id }) => ({ kind, id: id.trim().toLowerCase() }))
  if (includeReservation.value) references.unshift({ kind: 'RESERVATION', id: props.violation.reservationId })
  return references
})
const full = computed(() => evidence.value.length >= 20)
const valid = computed(() => evidence.value.length > 0 && evidence.value.length <= 20 &&
  extras.value.every(({ kind, id }) => canAttach(kind) && isId(id.trim().toLowerCase())) &&
  new Set(evidence.value.map(({ kind, id }) => kind + ':' + id)).size === evidence.value.length)
function attach(kind: ExtraKind, id = '') {
  if (full.value || !canAttach(kind)) return
  if (id && evidence.value.some(ref => ref.kind === kind && ref.id === id.toLowerCase())) return
  extras.value.push({ key: ++nextKey, kind, id })
}
const { state, send } = useWrite<Appeal | Violation>()
async function submit() {
  if (complete.value) return
  const { violation, appeal } = props
  if (!state.unknown && (!validText(reason.value) || !valid.value || (appeal && !decision.value))) return
  const data = state.unknown ? await send() : await send(
    path(appeal ? 'admin/appeals/' + appeal.id + '/decision' : 'admin/violations/' + violation.id + '/correct'),
    { expectedVersion: (appeal ?? violation).version, reason: reason.value.trim(), evidence: evidence.value,
      ...(appeal ? { decision: decision.value } : {}) })
  if (data) {
    complete.value = true
    emit('refresh', (appeal ? '已处理申诉 ' : '已冲正违约 ') + data.id)
  } else if (state.status === 409 && !state.unknown) {
    emit('refresh', state.error)
  }
}
</script>
<template>
  <form class="stack divider" @submit.prevent="submit">
    <h3>{{ appeal ? '审核申诉' : '直接纠错' }}</h3>
    <fieldset class="stack" :disabled="state.busy || state.unknown || complete">
      <label v-if="appeal">审核决定<select required v-model="decision">
        <option value="" disabled>请选择决定</option><option value="KEEP">保留违约</option><option value="CORRECT">冲正违约</option>
      </select></label>
      <p v-else class="hint">将保留原始记录，同时冲正该违约的待审核申诉。</p>
      <label>处理理由<textarea required v-model="reason" placeholder="请填写 1 至 1000 字的核实依据"></textarea></label>
      <p role="alert" v-if="reason && !validText(reason)">处理理由须为 1 至 1000 字。</p>
      <div class="stack">
        <h3>关联证据 · {{ evidence.length }} / 20</h3>
        <label class="choice"><input type="checkbox" v-model="includeReservation" :disabled="!includeReservation && full">原预约 {{ violation.reservationId }}</label>
        <p class="hint">至少选择 1 条证据。提交时将核验可见范围与关联关系。</p>
        <p v-if="!mayTrace || !mayAudit || !mayWorkOrder" class="hint">
          <template v-if="!mayTrace">占用证据需要资源追溯或审计查看权限。 </template>
          <template v-if="!mayAudit">审计证据需要审计查看权限。 </template>
          <template v-if="!mayWorkOrder">工单证据需要工单查看权限。</template>
        </p>
      </div>
      <Trace v-if="mayTrace" :target="target" :selected="evidence.filter(e => e.kind === 'CLAIM').map(e => e.id)"
        :selected-work-orders="mayWorkOrder ? evidence.filter(e => e.kind === 'WORK_ORDER').map(e => e.id) : undefined"
        :full="full" @choose="attach('CLAIM', $event)" @choose-work-order="attach('WORK_ORDER', $event)" />
      <AuditEvidence v-if="mayAudit" :reservation-id="violation.reservationId" :room-id="violation.roomId"
        :processed-at="violation.processedAt" :selected="evidence.filter(e => e.kind === 'AUDIT').map(e => e.id)"
        :full="full" @choose="attach('AUDIT', $event)" />
      <p v-if="mayWorkOrder" class="hint">可选取维修占用关联的工单，也可填写已知的工单编号。工单须与原空间和座位的维修限制相关。</p>
      <div class="fields" v-for="(entry, index) in extras" :key="entry.key">
        <label>{{ evidenceLabels[entry.kind] }}记录 ID {{ index + 1 }}<input v-model.trim="entry.id"
          :pattern="evidenceIdPattern" :title="'请输入' + evidenceLabels[entry.kind] + ' UUID'" required @change="entry.id = entry.id.toLowerCase()"></label>
        <button type="button" class="link" @click="extras.splice(index, 1)">移除记录</button>
      </div>
      <p v-if="!valid" role="alert">请提供 1 至 20 条不重复的有效证据。</p>
      <div class="row">
        <template v-for="kind in kinds" :key="kind">
          <button v-if="canAttach(kind)" type="button" class="button button-secondary" :disabled="full" @click="attach(kind)">添加{{ evidenceLabels[kind] }}证据</button>
        </template>
        <button class="button button-primary" :disabled="!validText(reason) || !valid || (!!appeal && !decision)">{{ appeal ? '提交审核决定' : '确认冲正' }}</button>
      </div>
    </fieldset>
    <Feedback :state="state" loading="正在提交处理结果…" @retry="submit" />
    <p v-if="state.status === 403" class="hint">请核对当前处理权限，以及每条证据是否可见并关联本次预约。</p>
  </form>
</template>
