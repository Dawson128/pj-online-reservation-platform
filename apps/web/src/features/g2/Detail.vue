<script setup lang="ts">
import { computed,onScopeDispose,ref } from 'vue'
import { useRoute } from 'vue-router'
import { hasAction } from '../../app/session'
import { useRead } from '../../shared/ui/requests'
import { stamp } from '../../shared/ui/format'
import Feedback from '../../shared/ui/Feedback.vue'
import Pager from '../../shared/ui/Pager.vue'
import { endpoint,statuses,claimStates,phases,verifiedApproval,type Application,type Pending,type Operation,type History,type Page } from './model'
import { useApprovalWrite } from './requests'
const route=useRoute(),id=encodeURIComponent(String(route.params.id)),read=useRead<Application>(),history=useRead<Page<History>>(),operation=useRead<Operation>(),write=useApprovalWrite<Application|Pending>()
const reason=ref(''),choice=ref('APPROVE'),notice=ref(''),operationId=ref(''),historyPage=ref(1),now=ref(Date.now())
const frozen=computed(()=>write.state.busy||write.state.unknown)
const displayNotice=computed(()=>{
  const app=read.state.value,original=operation.state.value
  if(operationId.value&&app?.processingPhase==='NONE'&&original?.id===operationId.value&&original.status==='SUCCEEDED')return '原操作已完成，申请当前状态：'+statuses[app.status]+'。'
  return notice.value
})
function loadHistory(page=1,keep=false){historyPage.value=page;void history.load(endpoint('applications/'+id+'/history',{page}),keep)}
async function refresh(forceDetails=true){
  const previousVersion=read.state.value?.version
  const app=await read.load(endpoint('applications/'+id),true)
  if(!app)return
  if(app.currentOperationId)operationId.value=app.currentOperationId
  const changed=app.version!==previousVersion
  // A periodic claim check must not cancel a slower history/operation read.
  if(operationId.value&&!operation.state.busy&&(forceDetails||changed||operation.state.value?.status!=='SUCCEEDED'))void operation.load(endpoint('operations/'+operationId.value),true)
  if(forceDetails||changed)loadHistory(historyPage.value,true)
}
void refresh()
const timer=setInterval(()=>{now.value=Date.now();const app=read.state.value;if(app&&!document.hidden&&!write.state.busy&&!read.state.busy&&(app.processingPhase!=='NONE'||app.status==='APPROVED'))void refresh(false)},5000)
onScopeDispose(()=>clearInterval(timer))
function allowed(action:string){const app=read.state.value;if(!app?.allowedActions.includes(action))return false;if(action==='application:withdraw')return now.value<Date.parse(app.start);return action.startsWith('approval:')?now.value<Date.parse(app.deadline):true}
async function act(action?:string){
  let result:Application|Pending|undefined
  if(write.state.unknown)result=await write.send()
  else{
    const app=read.state.value;if(!app||!action||!reason.value.trim()||frozen.value||!allowed(action))return
    const decisions=action.startsWith('approval:'),level=action.endsWith('1')?1:2
    result=await write.send(endpoint('applications/'+id+'/'+(decisions?'decisions':action==='application:withdraw'?'withdraw':'terminate')),{expectedVersion:app.version,reason:reason.value.trim(),...(decisions?{level,decision:choice.value}:{})})
  }
  if(result){if('record' in result){operationId.value=result.operation.id;notice.value='已受理，正在核验原操作；最终状态以服务器确认结果为准。'}else notice.value='审批决定已记录。';reason.value='';await refresh()}
  else if(!write.state.unknown)await refresh()
}
</script>
<template>
  <div class="stack">
    <div class="row"><RouterLink v-if="hasAction('application:read-own')" class="link" to="/applications">我的申请</RouterLink><RouterLink v-if="hasAction('approval:level1')||hasAction('approval:level2')" class="link" to="/approval/tasks">审批工作台</RouterLink><button type="button" class="link" :disabled="read.state.busy||write.state.busy" @click="refresh()">刷新核验</button></div>
    <Feedback :state="read.state" @retry="refresh()" /><Feedback :state="write.state" loading="正在提交决定…" @retry="act()" />
    <p v-if="displayNotice" role="status" class="notice notice-info">{{ displayNotice }}</p>
    <article v-if="read.state.value" class="panel stack">
      <h2>{{ read.state.value.roomName }} · {{ statuses[read.state.value.status] }}</h2>
      <p v-if="read.state.value.status==='APPROVED'&&!verifiedApproval(read.state.value)" role="alert" class="notice notice-error">当前批准占用尚未核实，请勿将此页面作为使用凭据。{{ read.state.value.claim.reason }}</p>
      <p v-else-if="verifiedApproval(read.state.value)" class="notice notice-info">当前已核验整室占用有效，使用时段以申请记录为准。核验 {{ stamp(read.state.value.claim.checkedAt) }}</p>
      <dl class="facts">
        <dt>申请编号</dt><dd>{{ read.state.value.id }}</dd><dt>申请人ID</dt><dd>{{ read.state.value.applicantId }}</dd>
        <dt>使用时段</dt><dd>{{ stamp(read.state.value.start) }} 至 {{ stamp(read.state.value.end) }}</dd>
        <dt>审批截止</dt><dd>{{ stamp(read.state.value.deadline) }}</dd><dt>用途</dt><dd>{{ read.state.value.purpose }}</dd>
        <dt>人数</dt><dd>{{ read.state.value.attendeeCount }}</dd><dt>联系人</dt><dd>{{ read.state.value.contact.name }} · {{ read.state.value.contact.value }}</dd>
        <dt>处理阶段</dt><dd>{{ phases[read.state.value.processingPhase] }}</dd>
        <dt>资源记录</dt><dd>{{ claimStates[read.state.value.claim.state] }} · {{ read.state.value.claim.verified?'已核验':'当前待核验' }}</dd>
        <dt>核验时间</dt><dd>{{ stamp(read.state.value.claim.checkedAt) }}</dd>
        <dt>资源生效时间</dt><dd>{{ stamp(read.state.value.claim.effectiveAt) }}</dd><dt>原因</dt><dd>{{ read.state.value.reason||'—' }}</dd>
      </dl>
      <section v-if="read.state.value.decisions.length" class="stack"><h3>审批决定</h3><div v-for="decision in read.state.value.decisions" :key="decision.level"><p>{{ decision.level }}级 · {{ decision.decision==='APPROVE'?'同意':'驳回' }} · {{ stamp(decision.decidedAt) }}</p><p>审批人ID：{{ decision.actorId }}</p><p>{{ decision.reason }}</p></div></section>
      <form v-if="read.state.value.allowedActions.length" class="stack divider" @submit.prevent>
        <label>操作理由<textarea v-model="reason" required :maxlength="read.state.value.allowedActions.some(a=>a.startsWith('approval:'))?500:1000" :disabled="frozen" /></label>
        <label v-if="allowed('approval:level1')||allowed('approval:level2')">审批决定<select v-model="choice" :disabled="frozen"><option value="APPROVE">同意</option><option value="REJECT">驳回</option></select></label>
        <div class="row"><button v-for="action in read.state.value.allowedActions" :key="action" type="button" class="button button-primary" :disabled="frozen||!reason.trim()||!allowed(action)" @click="act(action)">{{ action==='application:withdraw'?'撤销本人申请':action==='application:terminate'?'终止整室使用':action==='approval:level1'?'提交一级决定':'提交二级决定' }}</button></div>
        <p v-if="read.state.value.allowedActions.includes('application:withdraw')" class="hint">新的撤销只在预约开始前受理。已受理操作会持续恢复，无需再次创建操作。</p>
      </form>
    </article>
    <section v-if="operationId" class="panel stack"><h2>资源处理进度</h2><Feedback :state="operation.state" @retry="refresh()" /><template v-if="operation.state.value"><p>原操作 {{ operation.state.value.id }} · {{ operation.state.value.status }} · 已尝试 {{ operation.state.value.attemptCount }} 次</p><p v-if="operation.state.value.error">{{ operation.state.value.error.message }}</p><p v-if="operation.state.value.needsAttention">需要管理员检查原操作，请提供此操作编号。</p></template></section>
    <section class="panel stack"><h2>申请轨迹</h2><Feedback :state="history.state" @retry="loadHistory(historyPage)" /><template v-if="history.state.value"><article class="divider" v-for="item in history.state.value.items" :key="item.id"><p>{{ item.fromStatus?statuses[item.fromStatus]+' → ':'' }}{{ statuses[item.toStatus] }} · {{ item.actorKind==='SYSTEM'?'系统任务':'用户操作 · '+item.actorId }}</p><p>{{ item.reason }}</p><p class="hint">生效 {{ stamp(item.effectiveAt) }} · 记录 {{ stamp(item.processedAt) }}</p></article><Pager :data="history.state.value" @change="loadHistory" /></template></section>
  </div>
</template>
