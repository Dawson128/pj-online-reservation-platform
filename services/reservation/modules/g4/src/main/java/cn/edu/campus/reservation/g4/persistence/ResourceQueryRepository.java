package cn.edu.campus.reservation.g4.persistence;

import cn.edu.campus.reservation.g4.api.AvailabilityQuery;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.OpeningData;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.PageSlice;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.SeatRow;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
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
     * 房间范围：由调用方按主体授权算出，仓储只负责套用，不解释权限。
     *
     * @param allRooms     是否不限范围（系统级授权）
     * @param departmentId 限定院系；{@code allRooms=false} 时仍会包含全校开放房间
     * @param roomId       限定单个房间（房间级授权）
     */
    record ResourceScope(boolean allRooms, UUID departmentId, UUID roomId) {

        public ResourceScope {
            if (allRooms && (departmentId != null || roomId != null)) {
                throw new IllegalArgumentException("allRooms=true 时不应再指定院系或房间");
            }
            if (departmentId != null && roomId != null) {
                throw new IllegalArgumentException("院系范围与房间范围不能同时指定");
            }
        }

        public static ResourceScope all() {
            return new ResourceScope(true, null, null);
        }

        public static ResourceScope department(UUID departmentId) {
            return new ResourceScope(false, departmentId, null);
        }

        public static ResourceScope room(UUID roomId) {
            return new ResourceScope(false, null, roomId);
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
}
