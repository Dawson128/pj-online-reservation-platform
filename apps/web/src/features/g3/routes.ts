import type { RouteRecordRaw } from 'vue-router'
export const routes: RouteRecordRaw[] = [{ path:'/repairs', component:()=>import('../../shared/ui/FeaturePage.vue'), children:[
  { path:'', name:'g3-records', component:()=>import('./Records.vue'), meta:{ title:'我的报修' } },
  { path:'new', name:'g3-create', component:()=>import('./Create.vue'), meta:{ title:'上报故障' } },
  { path:':id', name:'g3-detail', component:()=>import('./Detail.vue'), meta:{ title:'工单详情' } },
  { path:'/repairs/managed', name:'g3-managed', component:()=>import('./Records.vue'), meta:{ title:'授权工单' } },
  { path:'/repairs/dispatch', name:'g3-dispatch', component:()=>import('./Records.vue'), meta:{ title:'派单工作台' } },
  { path:'/repairs/assigned', name:'g3-assigned', component:()=>import('./Records.vue'), meta:{ title:'我的维修工单' } },
  { path:'/repairs/acceptance', name:'g3-acceptance', component:()=>import('./Records.vue'), meta:{ title:'待验收工单' } },
]}]
