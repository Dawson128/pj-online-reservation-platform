package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository.ResourceScope;
import cn.edu.campus.security.CampusPrincipal;
import org.springframework.security.access.AccessDeniedException;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 把主体的 {@code room:read} 授权翻译成查询范围。
 *
 * <p>这是 G4 读路径上唯一的授权判断点。放在这里而不是散在 SQL 里，是因为授权规则
 * 会随 G5 的范围语义演进，集中一处才改得动。
 *
 * <p>范围语义（依据需求 §2.2 与 §3.1）：
 * <ul>
 *   <li>{@code SYSTEM}：平台级，全部房间；</li>
 *   <li>{@code SCHOOL}：全校范围，但仍受"院系专属房间只对本院系开放"限制，
 *       因此等价于"本校开放房间 + 本人院系房间"；</li>
 *   <li>{@code DEPARTMENT}：该院系房间 + 全校开放房间；</li>
 *   <li>{@code ROOM}：仅该房间。</li>
 * </ul>
 *
 * <p><b>已知限制</b>：若同一主体持有多条院系级授权，本实现只取第一个（按院系 ID 排序），
 * 不支持"多院系并集"。真实场景中一人只属于一个院系，暂不引入多值范围的复杂度；
 * 待 G5 明确多范围的正式语义后修正，不能默默当成已支持。
 */
public final class RoomReadScope {

    private static final String ROOM_READ = "room:read";

    private RoomReadScope() {
    }

    /**
     * 解析查询范围。
     *
     * @throws AccessDeniedException 完全没有 {@code room:read} 时抛出。
     *                               刻意不返回"空结果"——那会被误读成"没有教室"，
     *                               把授权问题伪装成数据问题。
     */
    public static ResourceScope resolve(CampusPrincipal principal) {
        return resolve(principal, ROOM_READ);
    }

    /**
     * 按指定动作解析范围。
     *
     * <p>管理端用 {@code room:manage}，学生端用 {@code room:read}；两者范围语义相同，
     * 只是要求的动作不同。合并成一个实现，避免两套范围规则漂移。
     */
    public static ResourceScope resolve(CampusPrincipal principal, String requiredAction) {
        Objects.requireNonNull(principal, "principal 不能为空");
        Objects.requireNonNull(requiredAction, "requiredAction 不能为空");

        boolean hasAny = false;
        List<UUID> departments = new ArrayList<>();
        List<UUID> rooms = new ArrayList<>();

        for (CampusPrincipal.Grant grant : principal.grants()) {
            if (!requiredAction.equals(grant.action())) {
                continue;
            }
            hasAny = true;
            String kind = String.valueOf(grant.scope().get("kind"));
            switch (kind) {
                case "SYSTEM" -> {
                    return ResourceScope.all();
                }
                case "SCHOOL" -> {
                    // 全校授权不是"看到所有房间"：院系专属房间仍只对本院系开放
                    if (principal.deptId() != null) {
                        departments.add(principal.deptId());
                    }
                }
                case "DEPARTMENT" -> {
                    Object departmentId = grant.scope().get("departmentId");
                    if (departmentId != null) {
                        departments.add(UUID.fromString(departmentId.toString()));
                    }
                }
                case "ROOM" -> {
                    Object roomId = grant.scope().get("roomId");
                    if (roomId != null) {
                        rooms.add(UUID.fromString(roomId.toString()));
                    }
                }
                default -> {
                    // 未知范围类型不放大权限：忽略，而不是当作全校
                }
            }
        }

        if (!hasAny) {
            throw new AccessDeniedException("缺少 room:read 授权");
        }
        if (!departments.isEmpty()) {
            UUID departmentId = departments.stream().sorted(Comparator.comparing(UUID::toString)).findFirst().orElseThrow();
            return ResourceScope.department(departmentId);
        }
        if (!rooms.isEmpty()) {
            UUID roomId = rooms.stream().sorted(Comparator.comparing(UUID::toString)).findFirst().orElseThrow();
            return ResourceScope.room(roomId);
        }
        // 只有 SCHOOL 授权但主体没有院系：只能看到全校开放房间。
        // 用"限定到一个不存在院系"的方式表达，SQL 中 school_wide 分支仍然成立。
        return ResourceScope.department(null);
    }
}
