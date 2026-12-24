import type { NavigationItem } from '../../app/route-registry';

/**
 * G4 管理端菜单。
 *
 * <p>用 `action` 而不是 `systemManager` 过滤：这两个页面要求的是
 * `room:manage` / `resource:trace`——「教室管理员」（`ROOM_ADMIN`）持有它们却没有
 * `system:manage`（见 G5 `IdentitySeed`），用 systemManager 会让菜单对真正该用的角色消失。
 *
 * <p>「资源台账」菜单只按 `resource:trace` 显示；契约同时允许 `audit:read` 访问，
 * 但 `NavigationItem.action` 目前是单值，只持 `audit:read` 的系统管理员从页面内按
 * "任一动作"放行（URL 直达同样可用）。多动作菜单过滤需要再扩展 `NavigationItem`。
 */
export const navigation: NavigationItem[] = [
  { label: '房间与座位', to: '/admin/rooms', action: 'room:manage' },
  { label: '资源台账', to: '/admin/resource-trace', action: 'resource:trace' },
];
