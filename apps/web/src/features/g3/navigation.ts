import type { NavigationItem } from '../../app/route-registry'
export const navigation: NavigationItem[] = [
  { label:'上报故障', to:'/repairs/new', action:'workorder:report' },
  { label:'我的报修', to:'/repairs', action:'workorder:read-own' },
  { label:'授权工单', to:'/repairs/managed', action:'workorder:read' },
  { label:'派单工作台', to:'/repairs/dispatch', action:'workorder:assign' },
  { label:'我的维修', to:'/repairs/assigned', action:'workorder:read-assigned' },
  { label:'待验收', to:'/repairs/acceptance', action:'workorder:accept' },
]
