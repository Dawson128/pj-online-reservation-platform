<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { hasAction } from '../../app/session'
import { useRead } from '../../shared/ui/requests'
import Feedback from '../../shared/ui/Feedback.vue'
import Pager from '../../shared/ui/Pager.vue'
import { categories, endpoint, type Page, type Room, type Seat, type WorkOrder } from './model'
import { useRepairWrite } from './requests'
const router=useRouter(), rooms=useRead<Page<Room>>(), seats=useRead<Page<Seat>>()
const write=useRepairWrite<WorkOrder>(), selected=ref<Room|null>(null), seat=ref<Seat|null>(null), keyword=ref(''), current=ref(1), seatPage=ref(1)
const form=reactive({ category:'FACILITY', description:'', name:'', contact:'' })
const frozen=computed(()=>write.state.busy||write.state.unknown)
function loadRooms(page=1){ current.value=page; void rooms.load('/api/m1/rooms/catalog?'+new URLSearchParams({ purpose:'REPORT', page:String(page), keyword:keyword.value.trim() }).toString().replace(/&keyword=$/,'')) }
function loadSeats(page=1){ if(!selected.value) return; seatPage.value=page; void seats.load('/api/m1/rooms/'+selected.value.id+'/reportable-seats?page='+page) }
function choose(room:Room){ selected.value=room; seat.value=null; loadSeats() }
if(hasAction('workorder:report')) loadRooms()
const createdId=ref('')
async function accepted(result:WorkOrder){ if(hasAction('workorder:read-own')) await router.push('/repairs/'+result.id); else createdId.value=result.id }
async function submit(){
  if(write.state.unknown){ const result=await write.send(); if(result) await accepted(result); return }
  if(!selected.value || frozen.value) return
  const body:Record<string,unknown>={ roomId:selected.value.id, category:form.category, description:form.description.trim(), contact:{ name:form.name.trim(), value:form.contact.trim() } }
  if(seat.value) body.seatId=seat.value.id
  const result=await write.send(endpoint('work-orders'), body)
  if(result) await accepted(result)
}
</script>
<template>
  <div class="stack">
    <p v-if="!hasAction('workorder:report')" role="alert">当前账号没有报修权限。</p>
    <template v-else>
      <p class="hint">请只填写故障相关信息，不要写入无关敏感内容。提交报修不会封锁教室，已被占用或维修中的有效座位仍可报修。</p>
      <form class="panel fields" @submit.prevent="loadRooms()">
        <label>搜索房间<input v-model.trim="keyword" maxlength="100" placeholder="编号、名称或地点"></label>
        <button class="button button-secondary" :disabled="rooms.state.busy">查询可报修房间</button>
      </form>
      <Feedback :state="rooms.state" @retry="loadRooms(current)" />
      <article v-for="room in rooms.state.value?.items||[]" :key="room.id" class="panel row apart">
        <div><h2>{{ room.name }} · {{ room.code }}</h2><p>{{ room.location }} · {{ room.area }}</p></div>
        <button type="button" class="button" :class="selected?.id===room.id?'button-primary':'button-secondary'" :disabled="frozen" @click="choose(room)">{{ selected?.id===room.id?'已选择':'选择房间' }}</button>
      </article>
      <Pager v-if="rooms.state.value" :data="rooms.state.value" @change="loadRooms" />
      <template v-if="selected">
        <p class="hint">可不选座位，表示房间公共区域故障。座位列表包含被占用或维修中的有效座位。</p>
        <Feedback :state="seats.state" @retry="loadSeats(seatPage)" />
        <p v-if="seats.state.error" role="alert">可报修座位暂不可用。仍可提交不指定座位的房间报修；指定座位须等座位核验恢复。</p>
        <div class="row">
          <button type="button" class="button" :class="!seat?'button-primary':'button-secondary'" :disabled="frozen" @click="seat=null">不指定座位</button>
          <button v-for="item in seats.state.value?.items||[]" :key="item.id" type="button" class="button" :class="seat?.id===item.id?'button-primary':'button-secondary'" :disabled="frozen" @click="seat=item">{{ item.code }}</button>
        </div>
        <Pager v-if="seats.state.value" :data="seats.state.value" @change="loadSeats" />
        <form class="panel stack" @submit.prevent="submit">
          <label>故障类别<select v-model="form.category" :disabled="frozen"><option v-for="(name,key) in categories" :key="key" :value="key">{{ name }}</option></select></label>
          <label>故障描述<textarea v-model="form.description" required maxlength="1000" :disabled="frozen" /></label>
          <label>联系人<input v-model.trim="form.name" required maxlength="100" :disabled="frozen"></label>
          <label>联系方式<input v-model.trim="form.contact" required maxlength="254" :disabled="frozen"></label>
          <button class="button button-primary" :disabled="frozen || !form.description.trim() || !form.name.trim() || !form.contact.trim()">提交报修</button>
        </form>
      </template>
      <Feedback :state="write.state" loading="正在提交报修…" @retry="submit" />
      <p v-if="createdId" role="status">报修已受理，工单编号 {{ createdId }}。</p>
    </template>
  </div>
</template>
