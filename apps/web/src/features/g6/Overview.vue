<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { hasAction } from '../../app/session'
import { useRead } from '../../shared/ui/requests'
import { stamp, uuidPattern } from '../../shared/ui/format'
import { useRuntime, componentNames } from './runtime'
import Feedback from '../../shared/ui/Feedback.vue'
type Pending = { kind:string; id:string; since:string; detailUrl:string }
type Queue = { oldestPendingAgeSeconds:number|null; oldestPendingRef:Pending|null }
type Metrics = {
  asOf:string
  operations: null | Queue & {pendingCount:number;attentionCount:number;outboxCount:number;oldestOutboxAgeSeconds:number|null}
  notifications: null | Queue & {failedCount:number;unknownCount:number;routingBlockedCount:number}
}
type Domain = {module:string; available:boolean; error:{message:string}|null; metrics:Metrics|null}
type Outbox = {id:string; eventId:string; destination:string; attemptCount:number; occurredAt:string; nextRetryAt:string|null; acceptedAt:string|null; error:{message:string}|null}
const canReadMetrics = computed(() => hasAction('operation:read') || hasAction('notification:read'))
const canReadRuntime = computed(() => hasAction('runtime:read'))
const runtime = useRuntime()
const room = ref('')
const {state,load,clear} = useRead<{domains:Domain[]}>()
const outbox = useRead<Outbox>()
const link = ref('')
function refresh(){
  outbox.clear()
  // The aggregator bounds each remote query at five seconds before local metrics.
  void load('/api/m3/admin/overview' + (room.value ? '?roomId=' + encodeURIComponent(room.value) : ''),false,20000)
}
function inspect(url:string){
  if (!/^\/api\/m3\/admin\/outbox-references\/[a-f0-9-]{36}\?module=(m1&ownerGroup=G[14]|m2&ownerGroup=G[25])$/.test(url)) return
  link.value = url
  void outbox.load(url)
}
watch(canReadMetrics, enabled => {
  if (enabled) refresh()
  else { clear(); outbox.clear() }
}, { immediate:true })
watch(canReadRuntime, enabled => {
  if (enabled) runtime.refresh()
  else runtime.clear()
}, { immediate:true })
</script>
<template>
  <div class="stack">
    <p v-if="!canReadMetrics && !canReadRuntime" role="alert">当前账号无运行概览权限。</p>
    <template v-if="canReadMetrics">
      <form class="panel fields" @submit.prevent="refresh">
        <label>空间 ID<input v-model.trim="room" :pattern="uuidPattern" placeholder="全部授权空间"></label>
        <button class="button button-primary" :disabled="state.busy">刷新概览</button>
        <RouterLink class="link" v-if="hasAction('operation:read')" to="/admin/operations">预约操作清单</RouterLink>
        <RouterLink class="link" v-if="hasAction('notification:read')" to="/admin/notifications">通知管理</RouterLink>
      </form>
      <Feedback :state="state" @retry="refresh" />
      <div class="cards" v-if="state.value">
        <article v-for="d in state.value.domains" :key="d.module" class="panel stack">
          <h2>{{ d.module === 'm1' ? '预约与空间' : d.module === 'm3' ? '维修与通知' : '审批与身份' }}</h2>
          <p v-if="!d.available || !d.metrics">未知 · {{ d.error?.message || '暂不可用' }}</p>
          <template v-else>
            <p class="hint">截至 {{ stamp(d.metrics.asOf) }}</p>
            <div v-if="d.metrics.operations">
              <p>待处理 {{ d.metrics.operations.pendingCount }} · 需关注 {{ d.metrics.operations.attentionCount }}</p>
              <p>待投递事件 {{ d.metrics.operations.outboxCount }}</p>
              <p v-if="d.metrics.operations.oldestOutboxAgeSeconds != null">最早事件已等待 {{ d.metrics.operations.oldestOutboxAgeSeconds }} 秒</p>
            </div>
            <div v-if="d.metrics.notifications">
              <p>投递失败 {{ d.metrics.notifications.failedCount }} · 结果未知 {{ d.metrics.notifications.unknownCount }}</p>
              <p>收件人解析阻塞 {{ d.metrics.notifications.routingBlockedCount }}</p>
            </div>
            <template v-for="(q,index) in [d.metrics.operations,d.metrics.notifications]" :key="index">
              <div class="divider" v-if="q?.oldestPendingRef">
                <p>最早待处理{{ index ? '通知' : '操作' }} · 已等待 {{ q.oldestPendingAgeSeconds }} 秒</p>
                <p class="hint">{{ stamp(q.oldestPendingRef.since) }} · {{ q.oldestPendingRef.id }}</p>
                <button v-if="q.oldestPendingRef.kind === 'OUTBOX' && ['m1','m2'].includes(d.module)" type="button" class="link" @click="inspect(q.oldestPendingRef.detailUrl)">查看事件</button>
                <RouterLink v-else-if="q.oldestPendingRef.kind === 'NOTIFICATION'" class="link" :to="'/admin/notifications/' + q.oldestPendingRef.id + '/attempts'">核验投递</RouterLink>
                <RouterLink v-else class="link" :to="'/operations/' + d.module + '/' + q.oldestPendingRef.id">核验操作</RouterLink>
              </div>
            </template>
          </template>
        </article>
      </div>
      <Feedback :state="outbox.state" @retry="inspect(link)" />
      <section class="panel stack" v-if="outbox.state.value">
        <h3>事件 {{ outbox.state.value.eventId }}</h3>
        <p>目标 {{ outbox.state.value.destination }} · 已尝试 {{ outbox.state.value.attemptCount }} 次</p>
        <p>发生 {{ stamp(outbox.state.value.occurredAt) }} · 接收 {{ stamp(outbox.state.value.acceptedAt) }} · 下次重试 {{ stamp(outbox.state.value.nextRetryAt) }}</p>
        <p v-if="outbox.state.value.error">{{ outbox.state.value.error.message }}</p>
      </section>
    </template>
    <section v-if="canReadRuntime" class="stack">
      <div class="row apart">
        <h2>运行版本</h2>
        <button class="button button-secondary" :disabled="runtime.state.busy" @click="runtime.refresh()">刷新版本</button>
      </div>
      <Feedback :state="runtime.state" loading="正在核验组件版本…" @retry="runtime.refresh()" />
      <template v-if="runtime.state.value">
        <p class="hint">核验时间 {{ stamp(runtime.state.value.asOf) }}</p>
        <div class="cards">
          <article v-for="c in runtime.state.value.components" :key="c.name" class="panel stack">
            <div class="row apart">
              <h3>{{ componentNames[c.name] }} · {{ c.name }}</h3>
              <span :class="c.available ? 'tag' : 'notice notice-error'">{{ c.available ? '可用' : '不可用' }}</span>
            </div>
            <p v-if="!c.available">{{ c.error?.message || '当前无法核验该组件的版本。' }}</p>
            <template v-else>
              <dl class="facts">
                <dt>版本标签</dt><dd>{{ c.tag || '未知' }}</dd>
                <dt>提交</dt><dd>{{ c.commit || '未知' }}</dd>
                <dt>镜像摘要</dt><dd>{{ c.imageDigest || '未知' }}</dd>
                <dt>启动时间</dt><dd>{{ stamp(c.startedAt) }}</dd>
              </dl>
              <details v-if="c.migrationVersions?.length">
                <summary>数据库迁移版本（{{ c.migrationVersions.length }}）</summary>
                <p class="hint">{{ c.migrationVersions.join('、') }}</p>
              </details>
            </template>
          </article>
        </div>
      </template>
    </section>
  </div>
</template>
