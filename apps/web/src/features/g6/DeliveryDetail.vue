<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRoute } from 'vue-router'
import { hasAction } from '../../app/session'
import { useRead, useWrite } from '../../shared/ui/requests'
import { stamp, validText } from '../../shared/ui/format'
import Feedback from '../../shared/ui/Feedback.vue'
import Pager from '../../shared/ui/Pager.vue'
import { labels, retryAllowed, root, type Kind, type Delivery, type Attempts } from './delivery'
const route = useRoute()
const kind: Kind = route.name === 'g6-attempts' ? 'mail' : route.params.module === 'm3' ? 'm3' : route.params.module === 'm2' ? 'm2' : 'm1'
const id = encodeURIComponent(String(route.params.id))
const {state, load} = useRead<Delivery|Attempts>()
const {state:write, send} = useWrite<Delivery>()
const item = computed(() => state.value && ('notification' in state.value ? state.value.notification : state.value))
const attempts = computed(() => state.value && 'attempts' in state.value ? state.value.attempts : null)
const reason = ref(''), notice = ref('')
function refresh(page=1) {
  if (write.unknown || write.busy) return
  void load(kind === 'mail' ? root(kind) + '/' + id + '/attempts?page=' + page : '/api/' + kind + '/operations/' + id)
}
refresh()
async function retry() {
  if (!item.value || write.busy) return
  if (!write.unknown && (!retryAllowed(kind,item.value,hasAction) || !validText(reason.value))) return
  const data = write.unknown ? await send() : await send(root(kind) + '/' + id + '/retry',
    {expectedVersion:item.value.version, reason:reason.value.trim()})
  if (data) {
    notice.value = '已受理原记录 ' + data.id + ' 的重试，请刷新核验最终结果。'
    reason.value = ''
    refresh()
  } else if (write.status === 409) refresh()
}
</script>
<template>
  <div class="stack frame">
    <div class="row apart">
      <RouterLink class="link" :to="kind === 'mail' ? '/admin/notifications' : '/admin/operations?module=' + kind">返回列表</RouterLink>
      <button type="button" class="link" :disabled="write.unknown || write.busy || state.busy" @click="refresh()">刷新详情</button>
    </div>
    <Feedback :state="state" @retry="refresh()" />
    <Feedback :state="write" loading="正在提交重试…" @retry="retry" />
    <p v-if="notice" role="status" class="notice notice-info">{{ notice }}</p>
    <article v-if="item" class="panel stack">
      <h2>{{ item.subject || item.category }} · {{ labels[item.status] || item.status }}</h2>
      <dl class="facts">
        <dt>编号</dt><dd>{{ item.id }}</dd>
        <dt>来源</dt><dd>{{ item.source.type }} · {{ item.source.id }}</dd>
        <template v-if="item.eventId"><dt>原事件</dt><dd>{{ item.eventId }}</dd></template>
        <template v-if="item.maskedEmail"><dt>收件邮箱</dt><dd>{{ item.maskedEmail }}</dd></template>
        <dt>创建时间</dt><dd>{{ stamp(item.createdAt) }}</dd>
        <dt>尝试次数</dt><dd>{{ attempts?.total ?? item.attemptCount }}</dd>
        <dt>下次重试</dt><dd>{{ stamp(item.nextRetryAt) }}</dd>
        <template v-if="item.error"><dt>错误</dt><dd>{{ item.error.message }}</dd></template>
      </dl>
      <p v-if="item.status === 'UNKNOWN' || item.lastDeliveryOutcome === 'UNKNOWN'">投递结果未知，重发可能造成重复收件。</p>
      <form v-if="retryAllowed(kind,item,hasAction)" class="stack divider" @submit.prevent="retry">
        <p v-if="kind === 'mail'">只重排原通知，收件人可能重复收到邮件。</p>
        <label>重试理由<input v-model="reason" :disabled="write.busy || write.unknown" required placeholder="填写 1 至 1000 字"></label>
        <button class="button button-primary" :disabled="write.unknown || write.busy || !validText(reason)">重试原记录</button>
      </form>
      <template v-if="attempts">
        <p v-if="!attempts.items.length">暂无投递尝试。</p>
        <div class="divider" v-for="a in attempts.items" :key="a.id">
          <h3>第 {{ a.sequence }} 次 · {{ a.outcome ? labels[a.outcome] : '进行中' }} {{ a.possibleDuplicate ? ' · 可能重复' : '' }}</h3>
          <p>{{ stamp(a.attemptedAt) }} 至 {{ stamp(a.finishedAt) }}</p><p>{{ a.error?.message }}</p>
        </div>
        <Pager :data="attempts" @change="refresh" />
      </template>
    </article>
  </div>
</template>
