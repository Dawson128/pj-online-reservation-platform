import type { NavigationItem } from '../../app/route-registry'
export const navigation:NavigationItem[]=[
  {label:'整室申请',to:'/applications/new',action:'room:apply'},
  {label:'我的申请',to:'/applications',action:'application:read-own'},
  {label:'一级审批',to:'/approval/tasks?level=1',action:'approval:level1'},
  {label:'二级审批',to:'/approval/tasks?level=2',action:'approval:level2'},
  {label:'整室申请管理',to:'/admin/applications',action:'application:read'},
]
