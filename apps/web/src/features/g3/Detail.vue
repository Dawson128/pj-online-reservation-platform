<script setup lang="ts">
import { computed, onScopeDispose, ref } from 'vue'
import { useRoute } from 'vue-router'
import { hasAction } from '../../app/session'
import { useRead } from '../../shared/ui/requests'
import { stamp } from '../../shared/ui/format'
import Feedback from '../../shared/ui/Feedback.vue'
import Pager from '../../shared/ui/Pager.vue'
import { endpoint, statuses, categories, phases, frozen, verifiedRepair, type WorkOrder, type Pending, type History, type Page, type Candidate } from './model'
import { useRepairWrite } from './requests'
const route=useRoute(), id=encodeURIComponent(String(route.params.id))
const read=useRead<WorkOrder>(), history=useRead<Page<History>>(), candidates=useRead<Page<Candidate>>()
const write=useRepairWrite<WorkOrder|Pending>()
const reason=ref(''), note=ref(''), assignee=ref(''), keyword=ref(''), score=ref(5), comment=ref(''), notice=ref(''), historyPage=ref(1), candidatePage=ref(1)
const frozenWrite=computed(()=>write.state.busy||write.state.unknown)
function loadHistory(page=1, keep=false){ historyPage.value=page; void history.load(endpoint('work-orders/'+id+'/history',{ page }), keep) }
function loadCandidates(page=1){ candidatePage.value=page; void candidates.load(endpoint('work-orders/'+id+'/assignee-candidates',{ page, keyword:keyword.value.trim()||undefined })) }
async function refresh(){
  const order=await read.load(endpoint('work-orders/'+id), true)
  if(!order) return
  loadHistory(historyPage.value, true)
  if(order.allowedActions.includes('workorder:assign')) loadCandidates()
}
void refresh()
const timer=setInterval(()=>{ const order=read.state.value; if(order && !document.hidden && frozen(order)) void refresh() }, 5000)
onScopeDispose(()=>clearInterval(timer))
function allowed(action:string){ return !!read.state.value?.allowedActions.includes(action) && !frozen(read.state.value) }
async function act(kind:string){
  let result:WorkOrder|Pending|undefined
  if(write.state.unknown) result=await write.send()
  else {
    const order=read.state.value; if(!order || frozenWrite.value) return
    if(kind==='cancel'||kind==='close') result=await write.send(endpoint('work-orders/'+id+'/'+kind), { expectedVersion:order.version, reason:reason.value.trim() })
    if(kind==='assign') result=await write.send(endpoint('work-orders/'+id+'/assign'), { expectedVersion:order.version, reason:reason.value.trim(), assigneeId:assignee.value })
    if(kind==='start') result=await write.send(endpoint('work-orders/'+id+'/start'), { expectedVersion:order.version })
    if(kind==='progress') result=await write.send(endpoint('work-orders/'+id+'/progress'), { expectedVersion:order.version, note:note.value.trim() })
    if(kind==='complete') result=await write.send(endpoint('work-orders/'+id+'/complete'), { expectedVersion:order.version, completionNote:note.value.trim() })
    if(kind==='accept'||kind==='reject') result=await write.send(endpoint('work-orders/'+id+'/acceptance'), { expectedVersion:order.version, passed:kind==='accept', reason:reason.value.trim() })
    if(kind==='evaluate') result=await write.send(endpoint('work-orders/'+id+'/evaluation'), { score:Number(score.value), comment:comment.value.trim() })
  }
  if(result){ notice.value='record' in result?'已受理，正在核验原操作；最终状态以服务器确认结果为准。':'操作已记录。'; reason.value=''; note.value=''; await refresh() }
  else if(!write.state.unknown) await refresh()
}
</script>
<template>
  <div class="stack">
    <div class="row">
      <RouterLink v-if="hasAction('workorder:read-own')" class="link" to="/repairs">我的报修</RouterLink>
      <button type="button" class="link" :disabled="read.state.busy||write.state.busy" @click="refresh()">刷新核验</button>
    </div>
    <Feedback :state="read.state" @retry="refresh()" />
    <Feedback :state="write.state" loading="正在提交操作…" @retry="act('')" />
    <p v-if="notice" role="status" class="notice notice-info">{{ notice }}</p>
    <article v-if="read.state.value" class="panel stack">
      <h2>{{ read.state.value.roomName }} · {{ statuses[read.state.value.status] }}</h2>
      <p v-if="frozen(read.state.value)" role="alert" class="notice notice-error">开始或验收仍在处理中，不能发起新的业务操作。请等待原操作确认。</p>
      <p v-else-if="(read.state.value.status==='REPAIRING'||read.state.value.status==='PENDING_ACCEPTANCE') && !verifiedRepair(read.state.value)" role="alert">当前维修封锁尚未核实，请勿视为已经安全限制整室。</p>
      <dl class="facts">
        <dt>工单编号</dt><dd>{{ read.state.value.id }}</dd>
        <dt>房间</dt><dd>{{ read.state.value.roomName }} · {{ read.state.value.roomCode }}</dd>
        <dt>座位</dt><dd>{{ read.state.value.seatCode || '未指定' }}</dd>
        <dt>类别</dt><dd>{{ categories[read.state.value.category] }}</dd>
        <dt>描述</dt><dd>{{ read.state.value.description }}</dd>
        <dt>联系人</dt><dd>{{ read.state.value.contact.name }} · {{ read.state.value.contact.value }}</dd>
        <dt>处理阶段</dt><dd>{{ phases[read.state.value.processingPhase] }}</dd>
        <dt>维修人</dt><dd>{{ read.state.value.assigneeId || '尚未派单' }}</dd>
        <dt>首次开始</dt><dd>{{ stamp(read.state.value.firstRepairStartedAt) }}</dd>
        <dt>验收时间</dt><dd>{{ stamp(read.state.value.acceptedAt) }}</dd>
        <dt>资源记录</dt><dd>{{ read.state.value.claim.state }} · {{ read.state.value.claim.verified?'已核验':'当前待核验' }}</dd>
      </dl>
      <p v-for="item in read.state.value.escalations" :key="item.eventId" class="notice notice-error">{{ item.type==='UNASSIGNED'?'派单超时':'维修超时' }} · 应到期 {{ stamp(item.dueAt) }}</p>
      <p v-if="read.state.value.evaluation">评价 {{ read.state.value.evaluation.score }} 分 · {{ read.state.value.evaluation.comment || '无文字' }}</p>
      <form v-if="read.state.value.allowedActions.length && !frozen(read.state.value)" class="stack divider" @submit.prevent>
        <label v-if="allowed('workorder:assign')">搜索候选人<input v-model.trim="keyword" maxlength="100" @change="loadCandidates()"><button type="button" class="button button-secondary" @click="loadCandidates()">查询候选</button></label>
        <Feedback v-if="allowed('workorder:assign')" :state="candidates.state" @retry="loadCandidates(candidatePage)" />
        <label v-if="allowed('workorder:assign')">选择维修人<select v-model="assignee" :disabled="frozenWrite"><option value="">请选择</option><option v-for="item in candidates.state.value?.items||[]" :key="item.userId" :value="item.userId">{{ item.displayName }} · {{ item.qualificationSummary }}</option></select></label>
        <Pager v-if="allowed('workorder:assign') && candidates.state.value" :data="candidates.state.value" @change="loadCandidates" />
        <label v-if="allowed('workorder:cancel')||allowed('workorder:assign')||allowed('workorder:accept')">操作理由<textarea v-model="reason" maxlength="1000" :disabled="frozenWrite" /></label>
        <label v-if="allowed('workorder:repair') && read.state.value.status==='REPAIRING'">进度或完工说明<textarea v-model="note" maxlength="1000" :disabled="frozenWrite" /></label>
        <label v-if="allowed('workorder:evaluate')">评分<select v-model="score" :disabled="frozenWrite"><option v-for="n in 5" :key="n" :value="n">{{ n }}</option></select></label>
        <label v-if="allowed('workorder:evaluate')">评价文字<textarea v-model="comment" maxlength="500" :disabled="frozenWrite" /></label>
        <div class="row">
          <button v-if="allowed('workorder:cancel')" type="button" class="button" :disabled="frozenWrite||!reason.trim()" @click="act('cancel')">取消报修</button>
          <button v-if="allowed('workorder:assign')" type="button" class="button" :disabled="frozenWrite||!reason.trim()" @click="act('close')">关闭误报</button>
          <button v-if="allowed('workorder:assign')" type="button" class="button button-primary" :disabled="frozenWrite||!reason.trim()||!assignee" @click="act('assign')">确认派单</button>
          <button v-if="allowed('workorder:repair') && read.state.value.status==='ASSIGNED'" type="button" class="button button-primary" :disabled="frozenWrite" @click="act('start')">开始维修</button>
          <button v-if="allowed('workorder:repair') && read.state.value.status==='REPAIRING'" type="button" class="button" :disabled="frozenWrite||!note.trim()" @click="act('progress')">提交进度</button>
          <button v-if="allowed('workorder:repair') && read.state.value.status==='REPAIRING'" type="button" class="button button-primary" :disabled="frozenWrite||!note.trim()" @click="act('complete')">提交完工</button>
          <button v-if="allowed('workorder:accept')" type="button" class="button button-primary" :disabled="frozenWrite||!reason.trim()" @click="act('accept')">验收通过</button>
          <button v-if="allowed('workorder:accept')" type="button" class="button" :disabled="frozenWrite||!reason.trim()" @click="act('reject')">验收不通过</button>
          <button v-if="allowed('workorder:evaluate')" type="button" class="button button-primary" :disabled="frozenWrite" @click="act('evaluate')">提交评价</button>
        </div>
      </form>
    </article>
    <section class="panel stack">
      <h2>工单轨迹</h2>
      <Feedback :state="history.state" @retry="loadHistory(historyPage)" />
      <template v-if="history.state.value">
        <article class="divider" v-for="item in history.state.value.items" :key="item.id">
          <p>{{ item.fromStatus?statuses[item.fromStatus]+' → ':'' }}{{ statuses[item.toStatus] }} · {{ item.actorKind==='SYSTEM'?'系统任务':'用户操作 · '+item.actorId }}</p>
          <p>{{ item.reason }}</p>
          <p class="hint">记录 {{ stamp(item.processedAt) }}</p>
        </article>
        <Pager :data="history.state.value" @change="loadHistory" />
      </template>
    </section>
  </div>
</template>
