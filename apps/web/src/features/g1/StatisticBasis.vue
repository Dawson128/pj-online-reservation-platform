<script setup lang="ts">
import { stamp, rateText } from './format'
import { sliceLabel, useStatisticBasis } from './statistic-basis'
import Feedback from '../../shared/ui/Feedback.vue'
import Pager from '../../shared/ui/Pager.vue'
const props = defineProps<{ roomId: string; date: string }>()
const { state, open, page, permitted, load, toggle } = useStatisticBasis(() => props)
</script>
<template>
  <section v-if="permitted" class="stack divider statistic-basis">
    <button type="button" class="link" :aria-expanded="open" @click="toggle">
      {{ open ? '收起统计依据' : '查看统计依据' }}
    </button>
    <template v-if="open">
      <h4>{{ date }} · 统计依据</h4>
      <Feedback :state="state" loading="正在获取统计依据…" @retry="load(page)" />
      <template v-if="state.value">
        <p class="hint">本页截至 {{ stamp(state.value.asOf) }} · 口径版本 {{ state.value.definitionVersion }} · Asia/Shanghai</p>
        <p class="hint">每次翻页或刷新均重新取快照，汇总可能与统计卡或上一页不同。请以当前页的时间和汇总核对，不要累加不同页快照。</p>
        <button type="button" class="button button-secondary" @click="load(page)">刷新统计依据</button>
        <dl class="facts">
          <dt>当日窗口</dt><dd>{{ stamp(state.value.windowStart) }} 至 {{ stamp(state.value.windowEnd) }}</dd>
          <dt>已发生统计截止</dt><dd>{{ stamp(state.value.measuredUntil) }}</dd>
          <dt>分子 / 分母（座位分钟）</dt><dd>{{ state.value.summary.numeratorSeatMinutes }} / {{ state.value.summary.denominatorSeatMinutes }}</dd>
          <dt>占用率</dt><dd>{{ rateText(state.value.summary.occupancyRate) }}</dd>
        </dl>
        <p>分母：逐座统计当时开放区间，扣除有效停用、维修、管理限制和整室占用的并集。分子：同一可用区间内有效个人占用的并集。重叠部分只计算一次；分子 ÷ 分母 × 100%，分母为零时不适用。</p>
        <h4>当日有效开放区间</h4>
        <p class="hint">以下为截至统计截止、至少一个座位开放的区间并集，尚未扣除限制，不能直接作为座位分钟分母。所有区间左闭右开。</p>
        <p v-if="!state.value.openingIntervals.length" class="empty">已发生区间内无有效开放记录；未来日期尚无已发生区间。</p>
        <p v-for="(interval, i) in state.value.openingIntervals" :key="i">{{ stamp(interval.from) }} 至 {{ stamp(interval.to) }}</p>
        <h4>座位历史分片</h4>
        <p class="hint">按座位、作用区间、来源和版本排序。汇总使用全部分片计算，不是仅当前页。个人占用的计量区间额外按未签到截止截断，取消后已生效的历史仍保留。签到不证明实际在座。</p>
        <p v-if="!state.value.slices.items.length" class="empty">本页无历史分片。</p>
        <article v-for="(slice, i) in state.value.slices.items" :key="i" class="stack divider">
          <h4>{{ sliceLabel(slice) }}</h4>
          <dl class="facts">
            <dt>座位</dt><dd>{{ slice.seatId }}</dd>
            <dt>来源编号</dt><dd>{{ slice.sourceId || '开放规则 / 座位历史' }}</dd>
            <dt>历史版本</dt><dd>{{ slice.version }}</dd>
            <dt>实际作用区间</dt><dd>{{ stamp(slice.from) }} 至 {{ stamp(slice.to) }}</dd>
            <dt>统计计量区间</dt><dd>{{ stamp(slice.measuredFrom) }} 至 {{ stamp(slice.measuredTo) }}</dd>
          </dl>
          <p v-if="slice.checkinDeadlineApplied" class="hint">已应用未签到截止；空计量区间不计入占用。</p>
        </article>
        <Pager :data="state.value.slices" @change="load" />
        <p class="hint">实际作用区间已按当日及查询时刻截断，不是原始建立或解除事件时间。精确建立、解除时间请使用下方“追溯占用与维修记录”，该功能单独检查资源追溯或审计权限。来源编号不授予预约或个人资料访问权限。</p>
      </template>
    </template>
  </section>
</template>
<style scoped>
.statistic-basis { min-width: 0; overflow-wrap: anywhere; }
.statistic-basis .facts { grid-template-columns: minmax(0, 1fr); }
.statistic-basis dd { margin: 0 0 .5rem; min-width: 0; }
.statistic-basis button { white-space: normal; }
</style>
