<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { useRoute } from 'vue-router'
import { hasAction } from '../../app/session'
import { useRead } from '../../shared/ui/requests'
import { stamp, uuidPattern, validRange } from '../../shared/ui/format'
import type { Page } from '../../shared/ui/model'
import Feedback from '../../shared/ui/Feedback.vue'
import Pager from '../../shared/ui/Pager.vue'
import { labels, listUrl, mailStates, operationStates, type Kind, type Delivery } from './delivery'
const route = useRoute()
const kind: Kind = route.name === 'g6-mine' ? 'mine' : route.name === 'g6-mail' ? 'mail' : route.query.module === 'm3' ? 'm3' : route.query.module === 'm2' ? 'm2' : 'm1'
const operation = kind === 'm1' || kind === 'm2' || kind === 'm3'
const form = reactive({status:'', start:'', end:'', roomId:'', sourceId:'', attention:'', outcome:''})
const valid = computed(() => (!form.start && !form.end) || validRange(form.start,form.end))
const current = ref(1)
const {state, load} = useRead<Page<Delivery>>()
let filters = {...form}
function fetchPage(page=1) {
  current.value = page
  void load(listUrl(kind,page,filters))
}
function search() { if (valid.value) { filters = {...form}; fetchPage() } }
fetchPage()
</script>
<template>
  <div class="stack">
    <div class="row">
      <RouterLink class="link" v-if="hasAction('notification:read')" to="/admin/notifications">通知管理</RouterLink>
      <RouterLink class="link" v-if="hasAction('operation:read')" to="/admin/operations">预约操作</RouterLink>
      <RouterLink class="link" v-if="hasAction('operation:read')" to="/admin/operations?module=m2">审批与身份操作</RouterLink>
      <template v-if="hasAction('notification:read') || hasAction('operation:read')">
        <RouterLink class="link" to="/admin/operations?module=m3">维修与通知操作</RouterLink>
        <RouterLink class="link" to="/admin/overview">运行概览</RouterLink>
      </template>
    </div>
    <form class="panel stack" @submit.prevent="search">
      <h2 v-if="operation">{{ kind === 'm1' ? '个人预约操作' : kind === 'm2' ? '审批与身份操作' : '维修与通知操作' }}</h2>
      <div class="fields">
        <label>状态<select v-model="form.status"><option value="">全部状态</option>
          <option v-for="(text,key) in (operation ? operationStates : mailStates)" :key="key" :value="key">{{ text }}</option>
        </select></label>
        <template v-if="kind !== 'mine'">
          <label v-if="operation">需人工关注<select v-model="form.attention"><option value="">不限</option><option value="true">是</option><option value="false">否</option></select></label>
          <label v-else>最近投递结果<select v-model="form.outcome"><option value="">全部</option><option v-for="key in ['ACCEPTED','FAILED','UNKNOWN']" :key="key" :value="key">{{ labels[key] }}</option></select></label>
          <label>空间 ID<input v-model.trim="form.roomId" :pattern="uuidPattern" placeholder="全部授权空间"></label>
          <label>来源 ID<input v-model.trim="form.sourceId" :pattern="uuidPattern" placeholder="例如预约编号"></label>
          <label>开始日期<input v-model="form.start" type="date"></label>
          <label>结束日期<input v-model="form.end" type="date"></label>
        </template>
        <button class="button button-primary" :disabled="state.busy || !valid">查询记录</button>
      </div>
      <p class="hint" v-if="kind !== 'mine'">默认查询最近 7 天，也可同时填写首尾日期，最多 31 天。</p>
      <p v-if="!valid" role="alert">日期范围无效，请检查首尾日期。</p>
    </form>
    <Feedback :state="state" @retry="fetchPage(current)" />
    <template v-if="state.value">
      <div class="empty" v-if="!state.value.items.length">暂无符合条件的记录，请调整状态或重新查询。</div>
      <article class="panel stack" v-for="item in state.value.items" :key="item.id">
        <div class="row apart"><h3>{{ item.subject || (kind === 'm1' ? '预约操作' : kind === 'm2' ? '审批与身份操作' : item.ownerGroup === 'G3' ? '维修资源操作' : '收件人解析') }}</h3>
          <span class="tag">{{ labels[item.status] || item.status }} {{ item.needsAttention ? ' · 需关注' : '' }}</span></div>
        <div>
          <p>{{ stamp(item.createdAt) }} · {{ item.maskedEmail }}</p>
          <p class="hint">编号 {{ item.id }} · 来源 {{ item.source.type }} / {{ item.source.id }}</p>
          <p v-if="item.lastDeliveryOutcome === 'UNKNOWN' || item.status === 'UNKNOWN'">发送结果未知，后续重发可能重复。</p>
          <p v-if="item.error">{{ item.error.message }}</p>
          <p v-if="item.nextRetryAt">下次重试 {{ stamp(item.nextRetryAt) }}</p>
        </div>
        <div class="row">
          <RouterLink v-if="kind === 'mail'" class="button button-secondary" :to="'/admin/notifications/' + item.id + '/attempts'">查看投递尝试</RouterLink>
          <RouterLink v-if="operation" class="button button-secondary" :to="'/operations/' + kind + '/' + item.id">操作详情与恢复</RouterLink>
          <RouterLink v-if="item.source.type === 'WHOLE'" class="link" :to="'/applications/'+item.source.id">整室申请详情</RouterLink>
          <RouterLink v-if="item.source.type === 'PERSONAL' && (kind === 'mine' ? hasAction('reservation:read-own') : hasAction('statistics:read'))"
            class="link" :to="'/study/reservations/' + item.source.id + (kind === 'mine' ? '' : '?view=MANAGED')">预约详情</RouterLink>
        </div>
      </article>
      <Pager :data="state.value" @change="fetchPage" />
    </template>
  </div>
</template>
