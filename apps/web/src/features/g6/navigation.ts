import type { NavigationItem } from '../../app/route-registry'
export const navigation: NavigationItem[] = [
  { label: '服务概览', to: '/' },
  { label: '我的通知', to: '/notifications' },
  { label: '通知管理', to: '/admin/notifications', action: 'notification:read' },
  { label: '运行概览', to: '/admin/overview', action: 'runtime:read' },
  { label: '预约运维', to: '/admin/operations', action: 'operation:read' },
]
