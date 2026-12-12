package cn.edu.campus.reservation.g4.api;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 新建房间的请求（G4-P02 / G4-L09）。
 *
 * <p>字段与契约 {@code CreateRoomRequest} 一致。校验分两层：
 * 这里是<b>形状与互斥</b>（编号非空、容量范围、全校开放与归属院系互斥），
 * 唯一性与院系是否存在由调用方/数据库负责——形状校验不做 IO。
 *
 * @param roomType CLASSROOM / LIBRARY / OTHER，与数据库 CHECK 一致
 * @param deptId   归属院系；{@code schoolWide=true} 时必须为 null
 */
public record CreateRoomRequest(
        String code,
        String name,
        String location,
        String area,
        String roomType,
        int capacity,
        boolean schoolWide,
        UUID deptId) {

    private static final Set<String> ROOM_TYPES = Set.of("CLASSROOM", "LIBRARY", "OTHER");

    public CreateRoomRequest {
        code = required(code, "code", 40);
        name = required(name, "name", 100);
        location = required(location, "location", 200);
        area = required(area, "area", 100);
        Objects.requireNonNull(roomType, "roomType 不能为空");
        if (!ROOM_TYPES.contains(roomType)) {
            throw new IllegalArgumentException("roomType 必须是 CLASSROOM / LIBRARY / OTHER");
        }
        if (capacity < 1 || capacity > 10_000) {
            throw new IllegalArgumentException("capacity 必须在 1..10000，实际 " + capacity);
        }
        // 与数据库 CHECK room_scope_ck 保持一致：全校开放不得再挂院系，院系房间必须挂院系
        if (schoolWide && deptId != null) {
            throw new IllegalArgumentException("全校开放的房间不得指定归属院系");
        }
        if (!schoolWide && deptId == null) {
            throw new IllegalArgumentException("院系专属房间必须指定归属院系");
        }
    }

    private static String required(String value, String field, int maxLength) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " 不能为空");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw new IllegalArgumentException(field + " 长度不得超过 " + maxLength);
        }
        return trimmed;
    }
}
