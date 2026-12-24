<script setup lang="ts">
import { reactive, ref } from 'vue'
import { useRoute } from 'vue-router'
import { hasAction } from '../../app/session'
import { useRead } from '../../shared/ui/requests'
import { stamp } from '../../shared/ui/format'
import Feedback from '../../shared/ui/Feedback.vue'
import Pager from '../../shared/ui/Pager.vue'
import { endpoint, statuses, categories, frozen, type WorkOrder, type Page } from './model'
const route=useRoute()
const view=route.name==='g3-assigned'?'ASSIGNED':route.name==='g3-managed'||route.name==='g3-dispatch'||route.name==='g3-acceptance'?'MANAGED':'OWN'
const form=reactive({ status: route.name==='g3-acceptance'?'PENDING_ACCEPTANCE':route.name==='g3-dispatch'?'SUBMITTED':'', roomId:'', date:'', escalationType:'' })
let filters={...form}; const current=ref(1), read=useRead<Page<WorkOrder>>()
function load(page=1){ current.value=page; void read.load(endpoint('work-orders', { ...filters, view, page })) }
function search(){ filters={...form}; load() }
load()
</script>
<template>
  <div class="stack">
    <div class="row">
      <RouterLink v-if="hasAction('workorder:report')" class="button button-primary" to="/repairs/new">上报故障</RouterLink>
      <RouterLink v-if="view!=='OWN' && hasAction('workorder:read-own')" class="link" to="/repairs">我的报修</RouterLink>
    </div>
    <form class="panel fields" @submit.prevent="search">
      <label>工单状态<select v-model="form.status"><option value="">全部状态</option><option v-for="(name,key) in statuses" :key="key" :value="key">{{ name }}</option></select></label>
      <label>上报日期<input v-model="form.date" type="date"></label>
      <label>房间ID<input v-model.trim="form.roomId" placeholder="全部授权房间"></label>
      <label>升级类型<select v-model="form.escalationType"><option value="">全部</option><option value="UNASSIGNED">派单超时</option><option value="REPAIR_OVERDUE">维修超时</option></select></label>
      <button class="button button-secondary" :disabled="read.state.busy">查询工单</button>
    </form>
    <Feedback :state="read.state" @retry="load(current)" />
    <template v-if="read.state.value">
      <p class="empty" v-if="!read.state.value.items.length">暂无符合条件的工单。</p>
      <article v-for="order in read.state.value.items" :key="order.id" class="panel row apart">
        <div>
          <h2>{{ order.roomName }} · {{ order.roomCode }}<span v-if="order.seatCode"> · {{ order.seatCode }}</span></h2>
          <p>{{ categories[order.category] }} · {{ statuses[order.status] }}<strong v-if="frozen(order)"> · 处理中，请等待原操作确认</strong></p>
          <p class="hint">上报 {{ stamp(order.createdAt) }} · {{ order.description }}</p>
          <p v-if="order.escalations.length" class="notice notice-error">已记录超时升级：{{ order.escalations.map(item=>item.type==='UNASSIGNED'?'派单超时':'维修超时').join('、') }}</p>
        </div>
        <RouterLink class="button button-secondary" :to="'/repairs/'+order.id">查看详情</RouterLink>
      </article>
      <Pager :data="read.state.value" @change="load" />
    </template>
  </div>
</template>
