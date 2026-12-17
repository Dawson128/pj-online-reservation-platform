import type { NavigationItem } from '../../app/route-registry'

export const navigation: NavigationItem[] = [
  { label: '自习空间', to: '/study/search', action: 'room:read' },
  { label: '我的预约', to: '/study/reservations', action: 'reservation:read-own' },
  { label: '我的违约', to: '/study/violations', action: 'violation:read-own' },
  { label: '教室签到码', to: '/rooms/display', action: 'room:display' },
  { label: '申诉管理', to: '/admin/appeals', action: 'violation:review' },
  { label: '违约纠错', to: '/admin/violations', action: 'violation:read' },
  { label: '预约统计', to: '/statistics', action: 'statistics:read' },
]
