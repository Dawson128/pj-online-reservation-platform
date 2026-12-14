package cn.edu.campus.reservation.g4.api;

import cn.edu.campus.security.CampusPrincipal;

/**
 * G4-L01：可用性查询端口。
 *
 * <p><b>这是系统内唯一的可用性判定入口。</b>G1 的搜索页与选座页都必须通过它拿结果，
 * 不得自行拼装"这个座位能不能约"的逻辑——一旦各处各写一套，两侧结论迟早不一致，
 * 而这类不一致在联调阶段极难定位。
 *
 * <p>实现约定：
 * <ul>
 *   <li>只统计<b>当前主体可见</b>的数据；未授权的房间不出现在结果中，不泄露其存在性。</li>
 *   <li>原因列表按 {@code UnavailableReason} 声明顺序返回，且<b>不做短路</b>：
 *       同时命中多项时全部返回。</li>
 *   <li>{@code availableSeatCount} 按实际限制逐座计算，不等于登记座位总数。</li>
 *   <li>无 {@code room:read} 授权时抛 {@code AccessDeniedException}，由入口映射为 403；
 *       不对调用方返回"空结果"，否则会被误读为"没有教室"。</li>
 * </ul>
 *
 * <p>本地端口，同进程调用，<b>不经过网络</b>，因此不定义超时与重试语义。
 */
public interface AvailabilityPort {

    /** 查询维度。把 {@code kind} 放进方法参数而不是拆成两个方法，是为了与基线签名一致。 */
    enum Kind {
        /** 按房间聚合，返回每间教室的可预约座位数。 */
        ROOM,
        /** 按座位展开，返回每个座位的可用性与原因。 */
        SEAT
    }

    /**
     * 查询可用性。
     *
     * @param principal 当前主体，用于范围过滤与授权判断；不可为 null
     * @param query     搜索条件
     * @param kind      查询维度；为 null 时按 {@link Kind#ROOM} 处理
     * @return 与 {@code kind} 对应的结果分支，永不为 null
     */
    AvailabilityPage search(CampusPrincipal principal, AvailabilityQuery query, Kind kind);
}
