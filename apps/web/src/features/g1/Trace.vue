<script setup lang="ts">
import { computed, ref } from 'vue'
import { hasAction } from '../../app/session'
import { useRead, path } from '../../shared/ui/requests'
import { stamp } from './format'
import type { Page } from './model'
import { claimStates, claimsUrl, planText, relevant, sourceNames, type Change, type Claim, type TraceTarget } from './trace'
import Feedback from '../../shared/ui/Feedback.vue'
import Pager from '../../shared/ui/Pager.vue'
const props = defineProps<{ target: TraceTarget; selected?: string[]; selectedWorkOrders?: string[]; full?: boolean }>()
defineEmits<{ choose: [string]; chooseWorkOrder: [string] }>()
const open = ref(false), kind = ref(''), selectedId = ref('')
const claimsPage = ref(1), historyPage = ref(1)
const claims = useRead<Page<Claim>>(), history = useRead<Page<Change>>()
const visible = computed(() => claims.state.value?.items.filter(c => relevant(props.target, c)))
function search(page = 1) {
  claimsPage.value = page
  selectedId.value = ''
  history.clear()
  void claims.load(claimsUrl(props.target, page, kind.value))
}
function readHistory(id: string, page = 1) {
  historyPage.value = page
  selectedId.value = id
  void history.load(path('admin/claims/' + id + '/history', { page }))
}
</script>
<template>
  <div class="stack divider" v-if="hasAction('resource:trace') || hasAction('audit:read')">
    <button class="link" type="button" :aria-expanded="open" @click="open = !open; if (open) search()">
      {{ open ? '收起占用记录' : '追溯占用与维修记录' }}
    </button>
    <template v-if="open">
      <label>占用来源<select v-model="kind" @change="search()">
        <option value="">全部来源</option>
        <option v-for="(name,key) in sourceNames" :key="key" :value="key">{{ name }}</option>
      </select></label>
      <Feedback :state="claims.state" @retry="search(claimsPage)" />
      <template v-if="claims.state.value">
        <p v-if="!visible?.length" class="hint">本页无相关记录，可更换来源或继续翻页。</p>
        <article v-for="c in visible" :key="c.id" class="stack divider">
          <div>
            <h3>{{ sourceNames[c.source.type] || c.source.type }} · {{ claimStates[c.state] || c.state }}</h3>
            <p>来源 {{ c.source.id }}</p><p>占用编号 {{ c.id }}</p>
            <p>{{ c.seatId ? '座位 ' + c.seatId : '整个空间' }}</p>
            <p>计划区间 {{ planText(c) }}</p>
            <p>建立 {{ stamp(c.effectiveAt) }} · {{ c.reason }}</p>
            <p>解除 {{ stamp(c.releasedAt) }} {{ c.releaseReason }}</p>
          </div>
          <div class="row">
            <button type="button" class="link" @click="readHistory(c.id)">查看变更历史</button>
            <button type="button" v-if="selected" class="button button-secondary" :disabled="full || selected.includes(c.id)" @click="$emit('choose', c.id)">
              {{ selected.includes(c.id) ? '已选作证据' : '选作证据' }}
            </button>
            <button v-if="selectedWorkOrders && c.source.type === 'REPAIR' && (!c.seatId || c.seatId === target.seatId) &&
              ['ACTIVE', 'RELEASED', 'INVALIDATED'].includes(c.state)"
              type="button" class="button button-secondary" :disabled="full || selectedWorkOrders.includes(c.source.id)"
              @click="$emit('chooseWorkOrder', c.source.id)">
              {{ selectedWorkOrders.includes(c.source.id) ? '工单已选作证据' : '选作工单证据' }}
            </button>
          </div>
          <template v-if="selectedId === c.id">
            <Feedback :state="history.state" @retry="readHistory(c.id, historyPage)" />
            <template v-if="history.state.value">
              <p v-if="!history.state.value.items.length">暂无变更历史</p>
              <p v-for="h in history.state.value.items" :key="h.eventId" class="hint">
                {{ claimStates[h.state] || h.state }} · 生效 {{ stamp(h.effectiveAt) }} · 处理 {{ stamp(h.processedAt) }} · {{ h.reason }}
              </p>
              <Pager :data="history.state.value" @change="readHistory(c.id, $event)" />
            </template>
          </template>
        </article>
        <p class="hint" v-if="target.id">按房间分页，仅展示当前预约及相关限制。</p>
        <Pager :data="claims.state.value" @change="search" />
      </template>
    </template>
  </div>
</template>
