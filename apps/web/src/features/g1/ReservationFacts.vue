<script setup lang="ts">
import { checkinOpensAt, stamp, span } from './format'
import { statuses, type Reservation } from './model'
import { sourceNames, type Source } from './trace'
defineProps<{ record: Reservation & { source?: Source | null } }>()
</script>
<template>
  <section class="stack">
    <div class="row apart">
      <h2>{{ record.roomName }} · {{ record.seatCode }} 座</h2>
      <span class="tag">{{ statuses[record.status] }}</span>
    </div>
    <p>{{ span(record) }}</p>
    <dl class="facts divider">
      <dt>预约编号</dt><dd>{{ record.id }}</dd>
      <dt>空间编号</dt><dd>{{ record.roomCode }} · {{ record.roomId }}</dd>
      <dt>预约时间</dt><dd>{{ stamp(record.createdAt) }}</dd>
      <dt>签到开始</dt><dd>{{ stamp(new Date(checkinOpensAt(record)).toISOString()) }}</dd>
      <dt>签到截止</dt><dd>{{ stamp(record.checkinDeadline) }} 之前</dd>
      <dt>签到时间</dt><dd>{{ record.checkedInAt ? stamp(record.checkedInAt) : '未签到' }}</dd>
      <template v-if="record.cancelledAt">
        <dt>取消时间</dt><dd>{{ stamp(record.cancelledAt) }}</dd>
        <dt>取消原因</dt><dd>{{ record.cancelReason }}</dd>
      </template>
      <template v-if="record.source">
        <dt>关联来源</dt><dd>{{ sourceNames[record.source.type] || record.source.type }} · {{ record.source.id }}</dd>
      </template>
      <dt>规则版本</dt><dd>{{ record.configVersion }} · 最长 {{ record.ruleSnapshot.maxHours }} 小时，最多提前 {{ record.ruleSnapshot.advanceDays }} 天</dd>
      <template v-if="record.violationId"><dt>关联违约</dt><dd>{{ record.violationId }}</dd></template>
    </dl>
  </section>
</template>
