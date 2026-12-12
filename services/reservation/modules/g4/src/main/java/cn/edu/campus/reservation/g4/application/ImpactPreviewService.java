package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.api.ChangeDigest;
import cn.edu.campus.reservation.g4.api.PageRequest;
import cn.edu.campus.reservation.g4.api.PageResult;
import cn.edu.campus.reservation.g4.api.ResourceChangeView;
import cn.edu.campus.reservation.g4.domain.model.ImpactSubject;
import cn.edu.campus.reservation.g4.domain.model.ImpactedClaim;
import cn.edu.campus.reservation.g4.domain.model.LedgerEntry;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.domain.service.ImpactCalculator;
import cn.edu.campus.reservation.g4.persistence.ImpactPreviewRepository;
import cn.edu.campus.reservation.g4.persistence.ImpactRows.ItemRow;
import cn.edu.campus.reservation.g4.persistence.ImpactRows.PreviewRow;
import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository;
import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository.ResourceScope;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimRecord;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.PageSlice;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomRow;
import cn.edu.campus.security.CampusPrincipal;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 影响预览服务（G4-P06 / G4-P07）。
 *
 * <p>三个必须说清的设计点：
 *
 * <h2>1. 预览"按只读语义处理"不等于"不写库"</h2>
 * 契约要求预览不产生业务写效果、不占用资源、不要幂等键、不产生 operationId。
 * 但令牌必须能被 P07 读到，所以预览头与明细要落库——它们是<b>凭证</b>，
 * 不是业务事实：不改变任何 {@code room/seat/claim}，过期即作废。
 *
 * <h2>2. 摘要与版本一起绑定</h2>
 * 令牌绑定 {@code room.version} 与正文摘要。只绑摘要不绑版本会漏掉一种情况：
 * 房间被改了一版又改回来，摘要相同，但两次之间的预约已经变了。
 * 所以 {@link PreviewRow} 同时存 {@code roomVersion} 与 {@code digest}，
 * 提交时两者都要比对。
 *
 * <h2>3. 越权读单间房必须显式判范围</h2>
 * 按 ID 取房间的 SQL 只有主键条件，范围过滤不在 SQL 里（见
 * {@link RoomReadScope#covers}）。少了这一步，任何拿到 ID 的主体都能预览别人的房间。
 */
@Service
@Profile("!shell")
public class ImpactPreviewService {

    /** 令牌有效期：五分钟（契约 {@code ImpactPreview} 与 P06 说明）。 */
    public static final Duration TOKEN_TTL = Duration.ofMinutes(5);

    private static final String ROOM_MANAGE = "room:manage";

    /** G4-P06 响应里 {@code impacts} 的最大条数；超出部分走 P07 分页。 */
    public static final int PREVIEW_PAGE_SIZE = 100;

    private final ResourceQueryRepository queries;
    private final ImpactPreviewRepository previews;
    private final ImpactCalculator calculator = new ImpactCalculator();
    private final Supplier<Instant> clock;
    private final ObjectMapper mapper;

    public ImpactPreviewService(ResourceQueryRepository queries,
                                ImpactPreviewRepository previews,
                                ObjectMapper mapper) {
        this(queries, previews, mapper, Instant::now);
    }

    /**
     * 测试用构造入口：可注入固定时钟。
     *
     * <p>刻意做成静态工厂而不是第二个构造器——Spring 一旦看到多个构造器又找不到
     * 唯一可推断的那个，就会去找无参构造器，然后报 "No default constructor found"。
     * 这个错误单测抓不到（测试直接 new），只会在容器启动时炸。
     */
    static ImpactPreviewService withClock(ResourceQueryRepository queries,
                                         ImpactPreviewRepository previews,
                                         ObjectMapper mapper,
                                         Supplier<Instant> clock) {
        return new ImpactPreviewService(queries, previews, mapper, clock);
    }

    private ImpactPreviewService(ResourceQueryRepository queries,
                                 ImpactPreviewRepository previews,
                                 ObjectMapper mapper,
                                 Supplier<Instant> clock) {
        this.queries = Objects.requireNonNull(queries, "queries 不能为空");
        this.previews = Objects.requireNonNull(previews, "previews 不能为空");
        this.mapper = Objects.requireNonNull(mapper, "mapper 不能为空");
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
    }

    /**
     * 生成预览（G4-P06）。
     *
     * @throws org.springframework.security.access.AccessDeniedException 缺少 {@code room:manage} 或房间不在范围内
     * @throws RoomNotFoundException 房间不存在（越权与不存在<b>都返回 404</b>，不泄露存在性）
     * @throws StaleResourceVersionException 请求里的 {@code expectedVersion} 不是当前版本
     */
    @Transactional
    public PreviewResult preview(CampusPrincipal principal, UUID roomId,
                                 long expectedVersion, ResourceChangeView change) {
        Objects.requireNonNull(principal, "principal 不能为空");
        Objects.requireNonNull(roomId, "roomId 不能为空");
        Objects.requireNonNull(change, "change 不能为空");

        Instant now = clock.get();
        ResourceScope scope = RoomReadScope.resolve(principal, ROOM_MANAGE);

        RoomRow room = queries.findRoom(roomId)
                .filter(row -> RoomReadScope.covers(scope, row.id(), row.schoolWide(), row.departmentId()))
                .orElseThrow(() -> new RoomNotFoundException(roomId));

        if (room.version() != expectedVersion) {
            throw new StaleResourceVersionException(roomId, expectedVersion);
        }

        // 语义翻译要在写任何东西之前：非法变更（如 RESTRICT 的 end<=start）直接 400
        ImpactSubject subject = change.toSubject(now);

        List<LedgerEntry> entries = toLedgerEntries(queries.findAllActiveClaims(roomId));
        List<ImpactedClaim> impacts = calculator.evaluate(entries, subject, now);
        String digest = ChangeDigest.of(change);

        UUID token = UUID.randomUUID();
        Instant expiresAt = now.plus(TOKEN_TTL);
        PreviewRow header = new PreviewRow(
                token, roomId, room.version(), principal.userId(), change.kind(),
                changeBody(change), digest, impacts.size(), expiresAt, now);
        previews.insertPreview(header, toItemRows(impacts));

        // 契约：响应最多带 100 条，其余靠 P07 翻页；这里不做二次查询，直接截取已算好的集合
        List<ImpactedClaim> firstPage = impacts.size() <= PREVIEW_PAGE_SIZE
                ? impacts
                : impacts.subList(0, PREVIEW_PAGE_SIZE);

        return new PreviewResult(token, room.version(), impacts.size(), digest, expiresAt,
                firstPage, impacts.size());
    }

    /**
     * 分页读取预览明细（G4-P07）。
     *
     * <p>过期与越权<b>都返回 404</b>：区分这两种情况等于向攻击者确认"这个令牌曾经存在"。
     *
     * <p>返回 {@code roomId}：契约 {@code Impact.roomId} 是必填字段，而明细行本身
     * 不重复存房间（同一预览只属于一个房间），由预览头带出来即可。
     */
    @Transactional(readOnly = true)
    public ItemsResult readItems(CampusPrincipal principal, UUID previewId, PageRequest page) {
        Objects.requireNonNull(principal, "principal 不能为空");
        Objects.requireNonNull(previewId, "previewId 不能为空");
        Objects.requireNonNull(page, "page 不能为空");

        Instant now = clock.get();
        PreviewRow header = previews.findPreview(previewId)
                .filter(row -> row.actorId().equals(principal.userId()))
                .filter(row -> !row.expiredAt(now))
                .orElseThrow(() -> new PreviewNotFoundException(previewId));

        // 预览本身也要在范围内：令牌持有者可能已被收回房间权限
        ResourceScope scope = RoomReadScope.resolve(principal, ROOM_MANAGE);
        boolean inScope = queries.findRoom(header.roomId())
                .map(row -> RoomReadScope.covers(scope, row.id(), row.schoolWide(), row.departmentId()))
                .orElse(false);
        if (!inScope) {
            throw new PreviewNotFoundException(previewId);
        }

        PageSlice<ItemRow> slice = previews.readItems(previewId, page);
        return new ItemsResult(header.roomId(), PageResult.of(slice.rows(), page, slice.total()));
    }

    // ------------------------------------------------------------------
    // 转换
    // ------------------------------------------------------------------

    private static List<LedgerEntry> toLedgerEntries(List<ClaimRecord> records) {
        List<LedgerEntry> entries = new ArrayList<>(records.size());
        for (ClaimRecord record : records) {
            // 维修/管理员限制本身不是"被取消的对象"，直接跳过，避免下游处理空结束时刻
            if (record.sourceType() != SourceType.PERSONAL && record.sourceType() != SourceType.WHOLE) {
                continue;
            }
            entries.add(new LedgerEntry(
                    record.id(), record.version(), record.sourceType(), record.sourceId(),
                    record.seatId(), record.startAt(), record.endAt(), record.effectiveAt(),
                    record.reason() == null ? "" : record.reason()));
        }
        return entries;
    }

    private static List<ItemRow> toItemRows(List<ImpactedClaim> impacts) {
        List<ItemRow> rows = new ArrayList<>(impacts.size());
        int seq = 1;
        for (ImpactedClaim claim : impacts) {
            rows.add(new ItemRow(seq++, claim.sourceType(), claim.sourceId(), claim.seatId(),
                    claim.effect(), claim.reason(), claim.effectiveAt(), claim.sourceVersion()));
        }
        return rows;
    }


    /**
     * 变更正文落库。
     *
     * <p>序列化失败时退化成 {@code {"canonical": ...}}：宁可少存一点结构，
     * 也不能因为一个"记录用"的字段让整个预览失败。
     */
    private String changeBody(ResourceChangeView change) {
        try {
            return mapper.writeValueAsString(change);
        } catch (JacksonException failure) {
            return "{\"canonical\":\"" + change.canonical().replace("\"", "\\\"") + "\"}";
        }
    }

    // ------------------------------------------------------------------
    // 结果
    // ------------------------------------------------------------------

    /**
     * 预览结果。
     *
     * @param roomVersion 生成预览时的房间版本，提交时要比对
     * @param digest      正文摘要，提交时要比对
     * @param firstPage   响应里直接带的第一页（最多 {@value #PREVIEW_PAGE_SIZE} 条）
     * @param total       受影响总数
     */
    public record PreviewResult(
            UUID token,
            long roomVersion,
            int affectedCount,
            String digest,
            Instant expiresAt,
            List<ImpactedClaim> firstPage,
            long total) {

        public PreviewResult {
            firstPage = List.copyOf(firstPage);
        }

        public boolean hasMore() {
            return total > firstPage.size();
        }

        public Optional<ImpactedClaim> first() {
            return firstPage.stream().findFirst();
        }
    }

    /**
     * P07 的返回：明细页 + 所属房间。
     *
     * @param roomId 契约 {@code Impact.roomId} 必填，由预览头带出
     */
    public record ItemsResult(UUID roomId, PageResult<ItemRow> items) {

        public ItemsResult {
            Objects.requireNonNull(roomId, "roomId 不能为空");
            Objects.requireNonNull(items, "items 不能为空");
        }
    }
}
