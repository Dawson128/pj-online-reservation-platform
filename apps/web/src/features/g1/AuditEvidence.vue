<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { useRead } from '../../shared/ui/requests'
import { dateOf, period, stamp, validRange } from './format'
import type { Page } from './model'
import Feedback from '../../shared/ui/Feedback.vue'
import Pager from '../../shared/ui/Pager.vue'
type Audit = {
  id: string; producer: string; roomId: string | null; source: { type: string; id: string };
  action: string; reason: string; processedAt: string;
}
const props = defineProps<{ reservationId: string; roomId: string; processedAt: string; selected: string[]; full: boolean }>()
defineEmits<{ choose: [string] }>()
const open = ref(false)
const processed = Date.parse(props.processedAt)
const dates = reactive({ from: dateOf(processed - 7 * 86400000), to: dateOf(processed) })
const { state, clear, load } = useRead<Page<Audit>>()
const current = ref(1)
const visible = computed(() => state.value?.items.filter(row => row.producer === 'G1' &&
  row.roomId === props.roomId && row.source.type === 'PERSONAL' && row.source.id === props.reservationId))
function search(page = 1) {
  if (!validRange(dates.from, dates.to)) return
  current.value = page
  const query = new URLSearchParams({
    roomId: props.roomId, sourceType: 'PERSONAL', sourceId: props.reservationId,
    from: period(dates.from, 0, 24).start, to: period(dates.to, 0, 24).end, page: String(page),
  })
  void load('/api/m3/audit-events?' + query)
}
</script>

<template>
  <div class="stack divider">
    <button type="button" class="link" :aria-expanded="open" @click="open = !open; if (open) search()">
      {{ open ? '收起审计记录' : '查询关联审计记录' }}
    </button>
    <template v-if="open">
      <div class="fields">
        <label>审计起始日期<input type="date" v-model="dates.from" @change="clear"></label>
        <label>审计结束日期<input type="date" v-model="dates.to" @change="clear"></label>
        <button type="button" class="button button-secondary" :disabled="state.busy || !validRange(dates.from, dates.to)" @click="search()">查询审计</button>
      </div>
      <p v-if="!validRange(dates.from, dates.to)" class="hint">请选择有效日期，查询区间最多 31 天。</p>
      <Feedback :state="state" @retry="search(current)" />
      <template v-if="state.value">
        <p v-if="!visible?.length" class="hint">本页暂无这笔预约的审计记录，可更改日期或继续翻页。</p>
        <div v-for="row in visible" :key="row.id" class="stack divider">
          <p>{{ stamp(row.processedAt) }} · {{ row.reason }}</p>
          <p class="hint">{{ row.action }} · {{ row.id }}</p>
          <button type="button" class="button button-secondary" :disabled="full || selected.includes(row.id)" @click="$emit('choose', row.id)">
            {{ selected.includes(row.id) ? '已选作审计证据' : '选作审计证据' }}
          </button>
        </div>
        <Pager :data="state.value" @change="search" />
      </template>
    </template>
  </div>
</template>
