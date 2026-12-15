package cn.edu.campus.reservation.g4.persistence;

import cn.edu.campus.reservation.g4.api.AvailabilityQuery;
import cn.edu.campus.reservation.g4.api.PageRequest;
import cn.edu.campus.reservation.g4.domain.model.ClaimState;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimDetail;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimRecord;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.HistoryRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.OpeningData;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.PageSlice;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.SeatDetailRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.SeatRow;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * G4 资源查询仓储：只读。
 *
 * <p>刻意与写入分离。G4 的写操作全部经由 {@code ResourceTransactionCoordinator}（G4-L02）
 * 在锁内完成，查询不需要锁，也不应该被写事务的锁序牵连。
 *
 * <p>所有方法都是<b>只读、无事务要求</b>的；实现不得在这里开事务或加锁。
 */
public interface ResourceQueryRepository {

    /**
     * room:read 授权并集及独立的普通访问条件（技术 §4.2）。
     * allRooms 只表示 SCHOOL grant；普通搜索另检查本人院系/全校开放。
     * 空集合是空授权，不是全校；SYSTEM 不进入房间授权集合。
     */
    record ResourceScope(boolean allRooms, java.util.Set<UUID> departmentIds,
                         java.util.Set<UUID> roomIds, UUID accessDepartmentId, boolean ordinaryAccess) {
        /** Keep main's ordinary-search constructor compatible. Management explicitly passes false. */
        public ResourceScope(boolean allRooms, java.util.Set<UUID> departmentIds,
                             java.util.Set<UUID> roomIds, UUID accessDepartmentId) {
            this(allRooms, departmentIds, roomIds, accessDepartmentId, true);
        }
        public ResourceScope {
            departmentIds = java.util.Set.copyOf(departmentIds);
            roomIds = java.util.Set.copyOf(roomIds);
        }

        /** Same object predicate as the JDBC list/count filters; SYSTEM is never a room grant. */
        public boolean covers(UUID roomId, boolean schoolWide, UUID roomDepartmentId) {
            boolean granted = allRooms || roomIds.contains(roomId)
                    || (!schoolWide && roomDepartmentId != null && departmentIds.contains(roomDepartmentId));
            boolean accessible = !ordinaryAccess || schoolWide
                    || (accessDepartmentId != null && accessDepartmentId.equals(roomDepartmentId));
            return granted && accessible;
        }
    }

    /** 按范围与条件分页搜索房间；只返回启用中的房间。 */
    PageSlice<RoomRow> searchRooms(ResourceScope scope, AvailabilityQuery query);

    /** 按 ID 取房间，不过滤启用状态——判定"房间已停用"需要读到停用记录。 */
    Optional<RoomRow> findRoom(UUID roomId);

    /** 取房间内全部座位，包含已停用座位（判定器负责标记 {@code SEAT_DISABLED}）。 */
    List<SeatRow> findSeats(UUID roomId);

    /** 按范围与条件跨房间分页搜索座位；只返回启用房间内的座位。 */
    PageSlice<SeatRow> searchSeats(ResourceScope scope, AvailabilityQuery query);

    /**
     * 管理端房间列表（G4-P01）。
     *
     * <p>与 {@link #searchRooms} 的区别：管理端<b>不套用可用性筛选</b>，
     * 要能看到停用房间，并支持编号/名称/地点关键字、启停状态、院系与类型筛选。
     *
     * @param enabled      为 null 表示不筛启停
     * @param departmentId 为 null 表示不筛院系
     * @param roomType     为 null 表示不筛类型
     */
    PageSlice<RoomRow> searchAdminRooms(ResourceScope scope, String keyword, Boolean enabled,
                                        UUID departmentId, String roomType, cn.edu.campus.reservation.g4.api.PageRequest page);

    /**
     * 取房间当前生效的开放规则。
     *
     * <p>例外只加载 {@code fromDate..toDate} 区间——判定窗口之外的例外不需要，
     * 全部加载会随历史累积越来越慢。
     *
     * @return 该房间从未配置过规则时返回 {@link Optional#empty()}，调用方应按"从不开放"处理
     */
    Optional<OpeningData> loadOpening(UUID roomId, LocalDate fromDate, LocalDate toDate);

    /**
     * 取与窗口相交的<b>生效</b>占用记录。
     *
     * <p>只取 {@code state = ACTIVE}：终态记录不参与判定，读出来只是浪费带宽。
     * 未释放的维护限制 {@code end_at IS NULL} 会包含在结果中，由 {@link ClaimRow#toSnapshot}
     * 按窗口上界收口。
     */
    List<ClaimRow> findActiveClaims(UUID roomId, Instant from, Instant to);

    /**
     * 取房间内<b>全部</b>生效占用，不限时间窗口。
     *
     * <p>影响预览（G4-P06）需要它，而不是 {@link #findActiveClaims} 的窗口版本：
     * 停用可以"无期限"，用一个假的上界去凑窗口，会把"到解除为止"变成"到某个具体日期"，
     * 这个错误不会报错，只会在那天之后悄悄漏掉本该受影响的记录。
     *
     * <p>返回完整记录而非判定投影：影响明细要带 {@code claimId/version/sourceId}，
     * 提交时还要用 {@code sourceVersion} 绑定摘要。
     */
    List<ClaimRecord> findAllActiveClaims(UUID roomId);

    /** 按 ID 取座位；不存在返回空。不过滤启用状态。 */
    Optional<SeatRow> findSeat(UUID seatId);

    /**
     * 管理端座位列表（G4-P04）。
     *
     * <p>{@code roomId} 必填：契约规定管理端按房间查座位，不提供"跨房间扫全部座位"，
     * 那既没性能保证也没实际页面需求。
     *
     * @param enabled    为 null 表示不筛启停
     * @param seatCode   为 null 表示不筛编号
     * @param socketType 为 null 表示不筛插座
     */
    PageSlice<SeatDetailRow> searchAdminSeats(UUID roomId, Boolean enabled, String seatCode,
                                              String socketType, PageRequest page);

    /** 管理端座位详情（G4-P05）；不过滤启用状态，停用座位也要能看到。 */
    Optional<SeatDetailRow> findSeatDetail(UUID seatId);

    /**
     * 按房间追溯占用来源（G4-P14）。
     *
     * <p>与 {@link #findActiveClaims} 的差别是<b>面向追溯而不是判定</b>：
     * 必须包含终态记录（已释放、已失效、被拒、过期），否则"这个座位历史上被谁占过"
     * 这道问题永远答不全。因此这里不过滤 {@code state}。
     *
     * @param start      必填；按<b>区间交集</b>过滤，不是"完全落在其中"
     * @param end        必填
     * @param seatId     为 null 表示不限座位
     * @param sourceType 为 null 表示不限来源；非 null 时只允许四种资源来源
     * @param state      为 null 表示不限状态
     */
    PageSlice<ClaimDetail> searchClaims(UUID roomId, Instant start, Instant end, UUID seatId,
                                        SourceType sourceType, ClaimState state, PageRequest page);

    /** 按 ID 取台账详情；不存在返回空。 */
    Optional<ClaimDetail> findClaimDetail(UUID claimId);

    /** 分页读取单条台账的历史（G4-P15），按处理时刻升序。 */
    PageSlice<HistoryRow> readHistory(UUID claimId, PageRequest page);

    /**
     * 批量读取多条台账的<b>最近 N 条</b>历史。
     *
     * <p>为什么批量：G4-P14 的一页可能含 20 条台账，逐条查历史就是 20 次往返。
     * 用窗口函数一次取回，按 {@code claimId} 分组即可。
     *
     * @param limitPerClaim 每条最多返回的条数；契约 {@code Claim.history} 上限 100
     */
    Map<UUID, List<HistoryRow>> readRecentHistory(List<UUID> claimIds, int limitPerClaim);
}
