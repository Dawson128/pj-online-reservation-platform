package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.api.PageRequest;
import cn.edu.campus.reservation.g4.api.PageResult;
import cn.edu.campus.reservation.g4.domain.model.ClaimState;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository;
import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository.ResourceScope;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimDetail;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.HistoryRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.PageSlice;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomRow;
import cn.edu.campus.security.CampusPrincipal;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * 台账追溯（G4-P14 / P15）。
 *
 * <p>这是"申诉处理"和"追责"的唯一入口，因此有两条与判定路径相反的规则：
 * <ol>
 *   <li><b>包含终态</b>：判定只需要 {@code ACTIVE}，追溯必须能看到已释放、已失效、
 *       被拒、过期的记录，否则"这个座位历史上被谁占过"永远答不全；</li>
 *   <li><b>不删不改</b>：历史只追加。这里没有任何写方法，也不做"最近 N 条就够"的
 *       截断——分页本身就是"不截断"的实现方式。</li>
 * </ol>
 *
 * <p>权限用"任一即可"：{@code resource:trace} 或 {@code audit:read}
 * （契约 G4-P14）。两者范围语义相同，但<b>不合并范围</b>——合并会把
 * "审计只看本部门"和"资源管理员看全校"叠成更大范围，那是权限放大。
 */
@Service
@Profile("!shell")
public class ClaimTraceService {

    /** 契约 G4-P14 允许的动作，按优先级排列。 */
    static final String TRACE = "resource:trace";
    static final String AUDIT_READ = "audit:read";

    private final ResourceQueryRepository queries;

    public ClaimTraceService(ResourceQueryRepository queries) {
        this.queries = Objects.requireNonNull(queries, "queries 不能为空");
    }

    /**
     * 按房间追溯占用来源（G4-P14）。
     *
     * @param start      必填；按区间<b>交集</b>查询，不是"完全落在其中"
     * @param end        必填
     * @param sourceType 只接受 PERSONAL / WHOLE / REPAIR / ADMIN；其他值 400
     * @param state      契约的 {@code ClaimState}；未知值 400
     */
    public PageResult<TracedClaim> searchClaims(CampusPrincipal principal, UUID roomId,
                                                Instant start, Instant end, UUID seatId,
                                                String sourceType, String state, PageRequest page) {
        Objects.requireNonNull(principal, "principal 不能为空");
        Objects.requireNonNull(roomId, "roomId 不能为空");
        Objects.requireNonNull(page, "page 不能为空");

        if (start == null || end == null) {
            throw new IllegalArgumentException("start 与 end 都是必填");
        }
        if (!start.isBefore(end)) {
            throw new IllegalArgumentException("start 必须早于 end");
        }
        SourceType parsedSourceType = parseSourceType(sourceType);
        ClaimState parsedState = parseState(state);

        ResourceScope scope = RoomReadScope.resolveAny(principal, TRACE, AUDIT_READ);
        requireRoomInScope(scope, roomId);

        PageSlice<ClaimDetail> slice = queries.searchClaims(
                roomId, start, end, seatId, parsedSourceType, parsedState, page);
        List<TracedClaim> items = ClaimAssembler.withHistory(queries, slice.rows());
        return PageResult.of(items, page, slice.total());
    }

    /** 读取单条台账的完整历史（G4-P15），分页且不截断。 */
    public PageResult<HistoryRow> readHistory(CampusPrincipal principal, UUID claimId, PageRequest page) {
        Objects.requireNonNull(principal, "principal 不能为空");
        Objects.requireNonNull(claimId, "claimId 不能为空");
        Objects.requireNonNull(page, "page 不能为空");

        ResourceScope scope = RoomReadScope.resolveAny(principal, TRACE, AUDIT_READ);
        ClaimDetail claim = queries.findClaimDetail(claimId)
                .orElseThrow(() -> new ClaimNotFoundException(claimId));
        requireRoomInScope(scope, claim.roomId());

        PageSlice<HistoryRow> slice = queries.readHistory(claimId, page);
        return PageResult.of(slice.rows(), page, slice.total());
    }

    private void requireRoomInScope(ResourceScope scope, UUID roomId) {
        queries.findRoom(roomId)
                .filter(row -> RoomReadScope.covers(scope, row.id(), row.schoolWide(), row.departmentId()))
                .orElseThrow(() -> new RoomNotFoundException(roomId));
    }

    /**
     * 只接受四种<b>资源来源</b>。
     *
     * <p>契约把 {@code sourceType} 限定为 {@code ResourceSourceType}：
     * {@code ACCOUNT/CONFIG/SYSTEM} 是审计与配置来源，它们<b>不写资源台账</b>，
     * 传进来一定是用错了接口。返回空页会让调用方以为"这段时间没有记录"，
     * 所以直接 400。
     */
    static SourceType parseSourceType(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        SourceType parsed;
        try {
            parsed = SourceType.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("sourceType 取值非法：" + raw, failure);
        }
        if (!parsed.resourceSource()) {
            throw new IllegalArgumentException("sourceType 只接受资源来源（PERSONAL/WHOLE/REPAIR/ADMIN）：" + raw);
        }
        return parsed;
    }

    static ClaimState parseState(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return ClaimState.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("state 取值非法：" + raw, failure);
        }
    }
}
