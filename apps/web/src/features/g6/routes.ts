import type { RouteRecordRaw } from 'vue-router'
const inbox = () => import('./Inbox.vue')
const detail = () => import('./DeliveryDetail.vue')
export const routes: RouteRecordRaw[] = [
  { path: '/', name: 'g6-home', component: () => import('./HomePage.vue') },
  { path: '/notifications', component: () => import('../../shared/ui/FeaturePage.vue'), children: [
    { path: '', name: 'g6-mine', component: inbox, meta: { title: '我的通知' } },
    { path: '/admin/notifications', name: 'g6-mail', component: inbox, meta: { title: '通知管理' } },
    { path: '/admin/notifications/:id/attempts', name: 'g6-attempts', component: detail, meta: { title: '投递尝试' } },
    { path: '/admin/operations', name: 'g6-operations', component: inbox, meta: { title: '预约运维' } },
    { path: '/operations/:module(m1|m2|m3)/:id', name: 'g6-operation', component: detail, meta: { title: '操作详情' } },
    { path: '/admin/overview', alias: '/admin/runtime', name: 'g6-overview', component: () => import('./Overview.vue'), meta: { title: '运行概览' } },
  ] },
]
