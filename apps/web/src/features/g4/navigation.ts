import type { NavigationItem } from '../../app/route-registry';

/**
 * G4 管理端菜单。
 *
 * <p>{@code NavigationItem} 目前只有 {@code systemManager} 一个过滤条件，
 * 而这两个页面要求的是 {@code room:manage} / {@code resource:trace}——
 * 「教室管理员」有这两个动作却没有 {@code system:manage}，用 systemManager 会让菜单直接消失。
 * 因此这里不设该标记，由页面按动作自检并给出无权限说明；
 * 动作级菜单过滤需要 G6 扩展 {@code NavigationItem}（另行评审）。
 */
export const navigation: NavigationItem[] = [
  { label: '房间与座位', to: '/admin/rooms' },
  { label: '资源台账', to: '/admin/resource-trace' },
];
