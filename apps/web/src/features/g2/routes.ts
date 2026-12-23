import type { RouteRecordRaw } from 'vue-router'
export const routes:RouteRecordRaw[]=[{path:'/applications',component:()=>import('../../shared/ui/FeaturePage.vue'),children:[
  {path:'',name:'g2-records',component:()=>import('./Records.vue'),meta:{title:'我的整室申请'}},
  {path:'new',name:'g2-create',component:()=>import('./Create.vue'),meta:{title:'申请整室使用'}},
  {path:':id',name:'g2-detail',component:()=>import('./Detail.vue'),meta:{title:'整室申请详情'}},
  {path:'/approval/tasks',name:'g2-tasks',component:()=>import('./Records.vue'),meta:{title:'审批工作台'}},
  {path:'/admin/applications',name:'g2-managed',component:()=>import('./Records.vue'),meta:{title:'整室申请管理'}},
]}]
