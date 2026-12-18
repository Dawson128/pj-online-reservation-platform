package cn.edu.campus.reservation.g4.api;

import cn.edu.campus.reservation.g4.domain.model.UnavailableReason;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 房间维度可用性结果，供 G1 搜索页展示"这间教室能不能约、还剩多少座"。
 *
 * <p>两个字段容易混淆，刻意分开：
 * <ul>
 *   <li>{@code reasons} 是<b>房间级</b>原因（停用、院系、开放时间、整室占用等）；</li>
 *   <li>{@code availableSeatCount} 是<b>按实际限制逐座算出的</b>可预约数，
 *       不能用登记座位总数代替（需求 §6.5 给出了"分母是 30、分子也是 30"的反例）。</li>
 * </ul>
 *
 * @param id                 房间 ID
 * @param version            房间主数据版本，前端与后续写操作用它做乐观并发
 * @param code               房间编号
 * @param name               房间名称
 * @param location           位置
 * @param area               区域
 * @param roomType           房间类型（CLASSROOM / LIBRARY / OTHER）
 * @param capacity           容量，仅用于整室申请人数上限
 * @param schoolWide         是否全校开放
 * @param departmentId       归属院系；全校开放时为 null
 * @param start              查询区间起点（半开）
 * @param end                查询区间终点（半开）
 * @param availableSeatCount 按实际限制算出的可预约座位数
 * @param reasons            房间级不可用原因，按固定顺序排列
 */
public record RoomAvailabilityView(
        UUID id,
        long version,
        String code,
        String name,
        String location,
        String area,
        String roomType,
        int capacity,
        boolean schoolWide,
        UUID departmentId,
        Instant start,
        Instant end,
        int availableSeatCount,
        List<UnavailableReason> reasons,
        cn.edu.campus.reservation.g4.api.http.HttpViews.RoomView room) {

    public RoomAvailabilityView {
        Objects.requireNonNull(id, "id 不能为空");
        Objects.requireNonNull(code, "code 不能为空");
        Objects.requireNonNull(start, "start 不能为空");
        Objects.requireNonNull(end, "end 不能为空");
        Objects.requireNonNull(reasons, "reasons 不能为空");
        if (availableSeatCount < 0) {
            throw new IllegalArgumentException("availableSeatCount 不能为负");
        }
        reasons = List.copyOf(reasons);
    }

    /** 房间整体是否可用（无任何房间级原因）。 */
    public boolean roomAvailable() {
        return reasons.isEmpty();
    }
}
