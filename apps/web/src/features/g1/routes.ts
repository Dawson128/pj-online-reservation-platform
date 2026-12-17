import type { RouteRecordRaw } from 'vue-router'

const records = () => import('./Records.vue')
const detail = () => import('./Detail.vue')
const display = () => import('./Display.vue')
const reviews = () => import('./Reviews.vue')

export const routes: RouteRecordRaw[] = [{
  path: '/study', component: () => import('../../shared/ui/FeaturePage.vue'),
  children: [
    { path: '/study/search', name: 'g1-search', component: () => import('./Search.vue'), meta: { title: '自习空间与座位' } },
    { path: '/study/reservations', name: 'g1-records', component: records, meta: { title: '我的预约' } },
    { path: '/study/reservations/:id', name: 'g1-detail', component: detail, meta: { title: '预约详情' } },
    { path: '/study/reservations/:id/checkin', name: 'g1-checkin', component: detail, meta: { title: '预约签到' } },
    { path: '/study/violations', name: 'g1-violations', component: reviews, meta: { title: '我的违约记录' } },
    { path: '/appeals/:id', alias: '/study/appeals/:id', name: 'g1-appeal', component: () => import('./Appeal.vue'), meta: { title: '申诉详情' } },
    { path: '/admin/appeals', name: 'g1-reviews', component: reviews, meta: { title: '申诉管理' } },
    { path: '/admin/violations', name: 'g1-corrections', component: reviews, meta: { title: '违约纠错' } },
    { path: '/admin/reservations', name: 'g1-managed', component: records, meta: { title: '预约明细' } },
    { path: '/statistics', alias: '/admin/statistics', name: 'g1-stats', component: () => import('./Statistics.vue'), meta: { title: '预约运营统计' } },
    { path: '/rooms/display', name: 'g1-rooms', component: display, meta: { title: '选择签到教室' } },
    { path: '/rooms/:id/display', name: 'g1-display', component: display, meta: { title: '教室签到码' } },
  ],
}]
