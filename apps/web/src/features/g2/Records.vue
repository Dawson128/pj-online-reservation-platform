<script setup lang="ts">
import { reactive,ref } from 'vue'
import { useRoute } from 'vue-router'
import { hasAction } from '../../app/session'
import { useRead } from '../../shared/ui/requests'
import { stamp,uuidPattern } from '../../shared/ui/format'
import Feedback from '../../shared/ui/Feedback.vue'
import Pager from '../../shared/ui/Pager.vue'
import { endpoint,statuses,verifiedApproval,type Application,type Page } from './model'
const route=useRoute(),view=route.name==='g2-tasks'?'TASKS':route.name==='g2-managed'?'MANAGED':'OWN'
const form=reactive({status:'',roomId:'',date:'',level:String(route.query.level||'')})
let filters={...form};const current=ref(1),read=useRead<Page<Application>>()
function load(page=1){current.value=page;void read.load(endpoint('applications',{...filters,level:view==='TASKS'?filters.level:undefined,view,page}))}
function search(){filters={...form};load()}
load()
</script>
<template>
  <div class="stack">
    <div class="row"><RouterLink v-if="hasAction('room:apply')" class="button button-primary" to="/applications/new">新建整室申请</RouterLink><RouterLink v-if="view!=='OWN'&&hasAction('application:read-own')" class="link" to="/applications">我的申请</RouterLink><RouterLink v-if="hasAction('operation:read')" class="link" to="/admin/operations?module=m2">审批与身份异常</RouterLink></div>
    <form class="panel fields" @submit.prevent="search">
      <label>申请状态<select v-model="form.status"><option value="">全部状态</option><option v-for="(name,key) in statuses" :key="key" :value="key">{{ name }}</option></select></label>
      <label>使用日期<input v-model="form.date" type="date"></label><label>房间ID<input v-model.trim="form.roomId" :pattern="uuidPattern" placeholder="全部授权房间"></label>
      <label v-if="view==='TASKS'">审批级次<select v-model="form.level"><option value="">全部级次</option><option v-if="hasAction('approval:level1')" value="1">一级</option><option v-if="hasAction('approval:level2')" value="2">二级</option></select></label>
      <button class="button button-secondary" :disabled="read.state.busy">查询申请</button>
    </form>
    <p v-if="view==='TASKS'" class="hint">仅显示当前可以处理的待办，自动排除本人申请和已由本人完成一级审批的二级待办。</p>
    <Feedback :state="read.state" @retry="load(current)" />
    <template v-if="read.state.value"><p class="empty" v-if="!read.state.value.items.length">暂无符合条件的申请。</p>
      <article v-for="app in read.state.value.items" :key="app.id" class="panel row apart">
        <div><h2>{{ app.roomName }} · {{ app.roomCode }}</h2><p>{{ stamp(app.start) }} 至 {{ stamp(app.end) }}</p><p>{{ statuses[app.status] }}<strong v-if="app.status==='APPROVED'&&!verifiedApproval(app)"> · 当前占用待核验，不可作为使用凭据</strong></p><p class="hint">审批截止 {{ stamp(app.deadline) }} · {{ app.purpose }}</p><p v-if="app.reason">{{ app.reason }}</p></div>
        <RouterLink class="button button-secondary" :to="'/applications/'+app.id">{{ view==='TASKS'?'查看并审批':'查看详情' }}</RouterLink>
      </article><Pager :data="read.state.value" @change="load" />
    </template>
  </div>
</template>
