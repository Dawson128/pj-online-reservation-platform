package cn.edu.campus.reservation.g4.api;

import cn.edu.campus.reservation.g4.domain.model.UnavailableReason;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 管理端座位视图（G4-P04 / P05）。
 *
 * <p>与 {@link SeatAvailabilityView} 的差别不只是多了几个字段：
 * <ul>
 *   <li>管理端<b>包含停用座位</b>并显式标 {@code SEAT_DISABLED}，不静默过滤——
 *       管理员看不到停用座位就没法恢复它；</li>
 *   <li>带 {@code roomVersion}：改动座位要先拿它生成影响预览，缺了前端没法提交；</li>
 *   <li>带 {@code version} 与时间戳，供乐观并发与审计展示。</li>
 * </ul>
 *
 * @param version    {@code Version} 是十进制字符串，不是数字——JS 的 number 会丢精度
 * @param reasons    未传区间时为空列表，语义是"<b>未评估</b>"而不是"可用"
 * @param allowedActions 恒为空数组：契约没有定义动作枚举，G4 不替前端猜按钮
 */
public record SeatAdminView(
        UUID id,
        String version,
        Instant createdAt,
        Instant updatedAt,
        String code,
        UUID roomId,
        String roomVersion,
        String socketType,
        boolean enabled,
        List<UnavailableReason> reasons,
        List<String> allowedActions) {

    public SeatAdminView {
        Objects.requireNonNull(id, "id 不能为空");
        Objects.requireNonNull(version, "version 不能为空");
        Objects.requireNonNull(code, "code 不能为空");
        Objects.requireNonNull(roomId, "roomId 不能为空");
        Objects.requireNonNull(roomVersion, "roomVersion 不能为空");
        Objects.requireNonNull(socketType, "socketType 不能为空");
        reasons = List.copyOf(reasons);
        allowedActions = List.copyOf(allowedActions);
    }
}
