import type { RouteRecordRaw } from 'vue-router';

/**
 * G4 管理端路由。
 *
 * <p>刻意<b>不设</b> {@code meta.systemManager}：G4 的两个页面按
 * {@code room:manage} / {@code resource:trace}（追溯另接受 {@code audit:read}）放行，
 * 而这两个动作由「教室管理员」角色持有、{@code system:manage} 由「系统管理员」持有，
 * 两者并不重合（见 G5 的 {@code IdentitySeed}）。用 systemManager 当门禁会把真正该用的
 * 角色挡在外面。菜单侧用 `navigation.ts` 的 `action` 过滤；页面自身先按动作渲染
 * "无权限"说明，服务端门禁仍是最终判定。
 */
export const routes: RouteRecordRaw[] = [
  {
    path: '/admin/rooms',
    name: 'g4-rooms',
    component: () => import('./pages/RoomsPage.vue'),
    meta: { title: '房间与座位' },
  },
  {
    path: '/admin/resource-trace',
    name: 'g4-resource-trace',
    component: () => import('./pages/ResourceTracePage.vue'),
    meta: { title: '资源台账追溯' },
  },
];
