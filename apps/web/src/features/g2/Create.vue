<script setup lang="ts">
import { computed, onScopeDispose, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { hasAction } from '../../app/session'
import { useRead } from '../../shared/ui/requests'
import { dateOf, period, stamp } from '../../shared/ui/format'
import Feedback from '../../shared/ui/Feedback.vue'
import Pager from '../../shared/ui/Pager.vue'
import { endpoint,type Application,type Rules,type Room,type Page } from './model'
import { useApprovalWrite } from './requests'
const router=useRouter(),rules=useRead<Rules>(),rooms=useRead<Page<Room>>()
const write=useApprovalWrite<Application>(),selected=ref<Room|null>(null),keyword=ref(''),current=ref(1)
const form=reactive({date:dateOf(Date.now()+7200000),hour:Math.min(23,new Date(Date.now()+8*3600000+7200000).getUTCHours()),hours:1,purpose:'',count:1,name:'',contact:''})
const frozen=computed(()=>write.state.busy||write.state.unknown)
function loadRooms(page=1){current.value=page;void rooms.load('/api/m1/rooms/catalog?'+new URLSearchParams({purpose:'APPLICATION',page:String(page),keyword:keyword.value.trim()}).toString().replace(/&keyword=$/,''))}
const ruleNotice=ref('')
let ruleVersion='',serverOffset=0
async function loadRules(){
  if(document.hidden||rules.state.busy)return
  const current=await rules.load(endpoint('application-rules'))
  if(current){
    if(ruleVersion&&ruleVersion!==current.configVersion)ruleNotice.value='申请规则已更新，请核对所选时段后再提交。'
    ruleVersion=current.configVersion;serverOffset=Date.parse(current.asOf)-Date.now()
  }
}
document.addEventListener('visibilitychange',loadRules);window.addEventListener('focus',loadRules)
onScopeDispose(()=>{document.removeEventListener('visibilitychange',loadRules);window.removeEventListener('focus',loadRules)})
loadRules();if(hasAction('room:apply'))loadRooms()
const problem=ref('')
const createdId=ref('')
async function accepted(result:Application){if(hasAction('application:read-own'))await router.push('/applications/'+result.id);else createdId.value=result.id}
async function submit(){
  if(write.state.unknown){const result=await write.send();if(result)await accepted(result);return}
  if(!selected.value||!rules.state.value||frozen.value)return
  const window=period(form.date,Number(form.hour),Number(form.hours)),start=Date.parse(window.start),now=Date.now()+serverOffset
  problem.value=''
  if(!Number.isFinite(start)||start<now+3600000||start>now+rules.state.value.rules.advanceDays*86400000){problem.value='开始时间须至少提前1小时，并在当前提前窗口内。';return}
  if(form.count>selected.value.capacity){problem.value='申请人数超过所选房间容量。';return}
  const result=await write.send(endpoint('applications'),{roomId:selected.value.id,...window,purpose:form.purpose.trim(),attendeeCount:Number(form.count),contact:{name:form.name.trim(),value:form.contact.trim()}})
  if(result)await accepted(result)
  else if(write.state.code==='TIME_RULE_VIOLATION')await loadRules()
}
</script>
<template>
  <div class="stack">
    <p v-if="!hasAction('room:apply')" role="alert">当前账号没有整室申请权限。</p>
    <template v-else>
      <Feedback :state="rules.state" loading="正在获取当前规则…" @retry="loadRules" />
      <p v-if="rules.state.error" role="alert">规则暂不可用，请重试读取后再提交新申请。</p>
      <p v-if="ruleNotice" role="status">{{ ruleNotice }}</p>
      <section v-if="rules.state.value" class="panel stack">
        <h2>申请规则</h2><p>至少提前1小时，最多提前 {{ rules.state.value.rules.advanceDays }} 天；整点开始，使用1—8小时。</p>
        <p>需两级不同人员审批，截止为提交后24小时或预约开始时刻中的较早者。提交申请不会占用房间，最终以资源核验结果为准。</p>
        <p class="hint">规则版本 {{ rules.state.value.configVersion }} · 生效 {{ stamp(rules.state.value.effectiveAt) }}</p>
      </section>
      <form class="panel fields" @submit.prevent="loadRooms()">
        <label>房间名称、编号或地点<input v-model="keyword" maxlength="100" :disabled="frozen"></label>
        <button class="button button-secondary" :disabled="frozen||rooms.state.busy">查找房间</button>
        <RouterLink v-if="hasAction('application:read-own')" class="link" to="/applications">我的申请</RouterLink>
      </form>
      <Feedback :state="rooms.state" @retry="loadRooms(current)" />
      <section v-if="rooms.state.value" class="stack">
        <p v-if="!rooms.state.value.items.length">暂无有权申请的有效房间。</p>
        <div class="cards"><button type="button" v-for="room in rooms.state.value.items" :key="room.id" class="panel stack" :aria-pressed="selected?.id===room.id" :disabled="frozen" @click="selected=room;problem=''">
          <strong>{{ room.code }} · {{ room.name }} {{ selected?.id===room.id?'（已选择）':'' }}</strong><span>{{ room.location }} · 容量 {{ room.capacity }} 人</span>
        </button></div><Pager :data="rooms.state.value" @change="loadRooms" />
      </section>
      <section v-if="createdId" class="panel stack" role="status"><h2>申请已受理</h2><p>申请编号 {{ createdId }}。请向管理员查询审批进度。</p><button type="button" class="button button-secondary" @click="createdId='';selected=null;form.purpose=form.name=form.contact=''">继续申请其他时段</button></section>
      <form v-else class="panel stack" @submit.prevent="submit">
        <h2>{{ selected?'申请 '+selected.name:'请先选择房间' }}</h2>
        <fieldset class="fields" :disabled="frozen||!selected||!rules.state.value">
          <label>使用日期（北京时间）<input v-model="form.date" type="date" required></label>
          <label>开始整点<select v-model="form.hour"><option v-for="hour in 24" :key="hour" :value="hour-1">{{ hour-1 }}:00</option></select></label>
          <label>使用时长<select v-model="form.hours"><option v-for="hours in 8" :key="hours" :value="hours">{{ hours }} 小时</option></select></label>
          <label>人数<input v-model.number="form.count" type="number" min="1" :max="selected?.capacity||10000" step="1" required></label>
          <label>申请用途<textarea v-model="form.purpose" minlength="1" maxlength="500" required /></label>
          <label>联系人<input v-model="form.name" maxlength="100" required></label>
          <label>联系方式<input v-model="form.contact" maxlength="254" required></label>
          <p class="hint">仅填写本次申请所需的联系方式，请勿填写无关敏感信息。</p>
        </fieldset>
        <p v-if="problem" role="alert">{{ problem }}</p>
        <Feedback :state="write.state" loading="正在提交申请…" @retry="submit" />
        <button class="button button-primary" :disabled="frozen||!selected||!rules.state.value">提交整室申请</button>
        <p v-if="write.state.unknown">请保留本页并用原键重试；也可先核对本人申请，避免重复提交。</p>
      </form>
    </template>
  </div>
</template>
