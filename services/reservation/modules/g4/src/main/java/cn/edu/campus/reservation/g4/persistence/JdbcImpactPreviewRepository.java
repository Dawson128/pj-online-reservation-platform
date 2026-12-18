package cn.edu.campus.reservation.g4.persistence;

import cn.edu.campus.reservation.g4.api.PageRequest;
import cn.edu.campus.reservation.g4.domain.model.ImpactEffect;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.persistence.ImpactRows.ItemRow;
import cn.edu.campus.reservation.g4.persistence.ImpactRows.PreviewRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.PageSlice;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link ImpactPreviewRepository} 的 JDBC 实现。
 *
 * <p>明细用一条 {@code jsonb_to_recordset} 写入，而不是逐条 INSERT：
 * 一次预览最多几百条明细，逐条往返会把一次"点开预览"拖到秒级，
 * 而管理员会反复点——慢的那条路径最终会被人绕过（直接提交不带预览），
 * 那样整套影响预览就失效了。
 *
 * <p>{@code source_id} / {@code seat_id} / {@code effective_at} 在 JSON 里先声明为
 * {@code text} 再显式 {@code ::uuid} / {@code ::timestamptz} 转：{@code jsonb_to_recordset}
 * 对 {@code uuid}/{@code timestamptz} 列的隐式转换在不同 PG 版本上行为不完全一致，
 * 显式转换不依赖那个细节。
 */
@Repository
@Profile("!shell")
public class JdbcImpactPreviewRepository implements ImpactPreviewRepository {

    static final String SQL_INSERT_PREVIEW = """
            INSERT INTO resource_impact_preview
                (id, room_id, room_version, actor_id, change_kind, change_body,
                 digest, affected_count, expires_at)
            VALUES (CAST(:id AS uuid), CAST(:roomId AS uuid), :roomVersion, CAST(:actorId AS uuid),
                    CAST(:changeKind AS varchar), CAST(:changeBody AS jsonb),
                    CAST(:digest AS varchar), :affectedCount, CAST(:expiresAt AS timestamptz))
            """;

    static final String SQL_INSERT_ITEMS = """
            INSERT INTO resource_impact_item
                (id, preview_id, seq, source_type, source_id, seat_id, effect, reason,
                 effective_at, source_version)
            SELECT gen_random_uuid(), CAST(:previewId AS uuid), x.seq,
                   CAST(x.source_type AS varchar), x.source_id::uuid, x.seat_id::uuid,
                   CAST(x.effect AS varchar), CAST(x.reason AS varchar),
                   x.effective_at::timestamptz, x.source_version
            FROM jsonb_to_recordset(CAST(:items AS jsonb))
                 AS x(seq integer, source_type text, source_id text, seat_id text,
                      effect text, reason text, effective_at text, source_version bigint)
            """;

    static final String SQL_FIND_PREVIEW = """
            SELECT p.id, p.room_id, p.room_version, p.actor_id, p.change_kind,
                   p.change_body::text AS change_body, p.digest, p.affected_count,
                   p.expires_at, p.created_at
            FROM resource_impact_preview p
            WHERE p.id = CAST(:previewId AS uuid)
            """;

    static final String SQL_PAGE_ITEMS = """
            SELECT i.seq, i.source_type, i.source_id, i.seat_id, i.effect, i.reason,
                   i.effective_at, i.source_version
            FROM resource_impact_item i
            WHERE i.preview_id = CAST(:previewId AS uuid)
            ORDER BY i.seq
            LIMIT :limit OFFSET :offset
            """;

    static final String SQL_COUNT_ITEMS = """
            SELECT count(*) FROM resource_impact_item WHERE preview_id = CAST(:previewId AS uuid)
            """;

    static final String SQL_DELETE_EXPIRED = """
            DELETE FROM resource_impact_preview WHERE expires_at <= CAST(:now AS timestamptz)
            """;

    private static final RowMapper<PreviewRow> PREVIEW_MAPPER = (rs, rowNum) -> new PreviewRow(
            rs.getObject("id", UUID.class),
            rs.getObject("room_id", UUID.class),
            rs.getLong("room_version"),
            rs.getObject("actor_id", UUID.class),
            rs.getString("change_kind"),
            rs.getString("change_body"),
            rs.getString("digest"),
            rs.getInt("affected_count"),
            toInstant(rs.getObject("expires_at", OffsetDateTime.class)),
            toInstant(rs.getObject("created_at", OffsetDateTime.class)));

    private static final RowMapper<ItemRow> ITEM_MAPPER = (rs, rowNum) -> new ItemRow(
            rs.getInt("seq"),
            SourceType.valueOf(rs.getString("source_type")),
            rs.getObject("source_id", UUID.class),
            rs.getObject("seat_id", UUID.class),
            ImpactEffect.valueOf(rs.getString("effect")),
            rs.getString("reason"),
            toInstantOrNull(rs.getObject("effective_at", OffsetDateTime.class)),
            rs.getObject("source_version", Long.class));

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;

    public JdbcImpactPreviewRepository(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    @Override
    @org.springframework.transaction.annotation.Transactional
    public void insertPreview(PreviewRow preview, List<ItemRow> items) {
        Map<String, Object> header = new HashMap<>();
        header.put("id", preview.id());
        header.put("roomId", preview.roomId());
        header.put("roomVersion", preview.roomVersion());
        header.put("actorId", preview.actorId());
        header.put("changeKind", preview.changeKind());
        header.put("changeBody", preview.changeBody());
        header.put("digest", preview.digest());
        header.put("affectedCount", preview.affectedCount());
        header.put("expiresAt", toOffset(preview.expiresAt()));
        jdbc.sql(SQL_INSERT_PREVIEW).params(header).update();

        if (items.isEmpty()) {
            // 无影响时也要落头：token 必须能拿到，管理员仍要看到一个"0 条"的确认
            return;
        }
        Map<String, Object> body = new HashMap<>();
        body.put("previewId", preview.id());
        body.put("items", itemsJson(items));
        jdbc.sql(SQL_INSERT_ITEMS).params(body).update();
    }

    @Override
    public Optional<PreviewRow> findPreview(UUID previewId) {
        Map<String, Object> params = new HashMap<>();
        params.put("previewId", previewId);
        return jdbc.sql(SQL_FIND_PREVIEW).params(params).query(PREVIEW_MAPPER).optional();
    }

    @Override
    public PageSlice<ItemRow> readItems(UUID previewId, PageRequest page) {
        Map<String, Object> params = new HashMap<>();
        params.put("previewId", previewId);
        params.put("limit", page.pageSize());
        params.put("offset", page.offset());
        List<ItemRow> rows = jdbc.sql(SQL_PAGE_ITEMS).params(params).query(ITEM_MAPPER).list();

        Map<String, Object> countParams = new HashMap<>();
        countParams.put("previewId", previewId);
        Long total = jdbc.sql(SQL_COUNT_ITEMS).params(countParams).query(Long.class).single();
        return new PageSlice<>(rows, total == null ? 0L : total);
    }

    @Override
    public int deleteExpired(Instant now) {
        Map<String, Object> params = new HashMap<>();
        params.put("now", toOffset(now));
        return jdbc.sql(SQL_DELETE_EXPIRED).params(params).update();
    }

    private String itemsJson(List<ItemRow> items) {
        List<Map<String, Object>> payload = new ArrayList<>(items.size());
        for (ItemRow item : items) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("seq", item.seq());
            row.put("source_type", item.sourceType().name());
            row.put("source_id", item.sourceId().toString());
            row.put("seat_id", item.seatId() == null ? null : item.seatId().toString());
            row.put("effect", item.effect().name());
            row.put("reason", item.reason());
            row.put("effective_at", item.effectiveAt() == null ? null : item.effectiveAt().toString());
            row.put("source_version", item.sourceVersion());
            payload.add(row);
        }
        try {
            return mapper.writeValueAsString(payload);
        } catch (JacksonException failure) {
            throw new IllegalStateException("预览明细序列化失败", failure);
        }
    }

    private static OffsetDateTime toOffset(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime value) {
        return value.toInstant();
    }

    private static Instant toInstantOrNull(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }
}
