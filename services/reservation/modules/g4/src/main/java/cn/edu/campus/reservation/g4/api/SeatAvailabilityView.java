package cn.edu.campus.reservation.g4.api;

import cn.edu.campus.reservation.g4.domain.model.SocketType;
import cn.edu.campus.reservation.g4.domain.model.UnavailableReason;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 座位维度可用性结果，供 G1 选座页使用。
 *
 * <p>{@code reasons} 同时包含房间级与座位级原因，所以调用方不需要再去别处拼装
 * "为什么这个座位不能约"。{@code available} 只是 {@code reasons.isEmpty()} 的便捷判断，
 * <b>不得</b>反过来用它覆盖原因列表（需求 §7.3）。
 *
 * @param seatId     座位 ID
 * @param seatCode   座位编号
 * @param roomId     所属房间 ID
 * @param roomName   所属房间名称，用于列表直接展示
 * @param socketType 插座类型
 * @param enabled    座位是否有效
 * @param start      查询区间起点（半开）
 * @param end        查询区间终点（半开）
 * @param available  是否可预约
 * @param reasons    生效的全部原因，按固定顺序排列
 */
public record SeatAvailabilityView(
        UUID seatId,
        String seatCode,
        UUID roomId,
        String roomName,
        SocketType socketType,
        boolean enabled,
        Instant start,
        Instant end,
        boolean available,
        List<UnavailableReason> reasons,
        ResourceFactsPort.Seat seat) {

    public SeatAvailabilityView {
        Objects.requireNonNull(seatId, "seatId 不能为空");
        Objects.requireNonNull(seatCode, "seatCode 不能为空");
        Objects.requireNonNull(roomId, "roomId 不能为空");
        Objects.requireNonNull(roomName, "roomName 不能为空");
        Objects.requireNonNull(socketType, "socketType 不能为空");
        Objects.requireNonNull(start, "start 不能为空");
        Objects.requireNonNull(end, "end 不能为空");
        Objects.requireNonNull(reasons, "reasons 不能为空");
        reasons = List.copyOf(reasons);
        // available 必须与原因列表一致，避免调用方传错导致"显示不可用但原因说可用"
        if (available != reasons.isEmpty()) {
            throw new IllegalArgumentException("available 与 reasons 不一致：reasons=" + reasons);
        }
    }
}
