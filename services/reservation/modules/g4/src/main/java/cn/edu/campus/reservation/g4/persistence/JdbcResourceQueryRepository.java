package cn.edu.campus.reservation.g4.persistence;

import cn.edu.campus.reservation.g4.api.AvailabilityQuery;
import cn.edu.campus.reservation.g4.domain.model.ClaimState;
import cn.edu.campus.reservation.g4.domain.model.OpeningCalendar;
import cn.edu.campus.reservation.g4.domain.model.SocketType;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimRecord;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ExceptionRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.OpeningData;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.OpeningRuleRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.PageSlice;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.SeatDetailRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.SeatRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.WeeklyRow;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * {@link ResourceQueryRepository} 的 JDBC 实现。
 *
 * <p>设计要点：
 * <ul>
 *   <li>全部 SQL 以静态常量保存，便于"真机 SQL 校验脚本"逐条按真实 schema 解析
 *       （见 {@code g4-query-verify.mjs}）；不要在方法里拼接字符串。</li>
 *   <li>可空参数统一写成 {@code CAST(:x AS 类型)}。JDBC 无法为 {@code null} 推断类型，
 *       不写 CAST 会在"按条件筛选但该条件为空"时直接报
 *       {@code could not determine data type of parameter}。</li>
 *   <li>分页使用 {@code LIMIT/OFFSET}，越界页返回空列表；{@code total} 由独立计数语句得出。</li>
 *   <li>插座筛选通过逗号分隔串 + {@code string_to_array} 表达，避免动态拼接 IN 列表。
 *       空串视为"未筛选"，由调用方保证只传合法枚举名。</li>
 * </ul>
 *
 * <p>标注 {@code @Profile("!shell")}：shell 装配档位刻意排除 DataSource，
 * 此时本仓储不应被创建，否则服务在无数据库的装配冒烟中会启动失败。
 */
@Repository
@Profile("!shell")
public class JdbcResourceQueryRepository implements ResourceQueryRepository {

    /** 房间通用字段，搜索与按 ID 查询共用，避免两处 SELECT 列表漂移。 */
    private static final String ROOM_COLUMNS = """
            r.id, r.version, r.code, r.name, r.location, r.area, r.room_type,
            r.capacity, r.school_wide, r.dept_id, r.enabled, r.created_at, r.updated_at
            """;

    /** 房间范围谓词，三处复用（搜索、计数、座位搜索）。 */
    private static final String ROOM_SCOPE_PREDICATE = """
            r.enabled = TRUE
              AND (CAST(:allRooms AS boolean) OR r.school_wide OR r.dept_id = CAST(:deptId AS uuid))
              AND (CAST(:scopeRoomId AS uuid) IS NULL OR r.id = CAST(:scopeRoomId AS uuid))
            """;

    static final String SQL_SEARCH_ROOMS = """
            SELECT %s
            FROM room r
            WHERE %s
              AND (CAST(:roomId AS uuid) IS NULL OR r.id = CAST(:roomId AS uuid))
              AND (CAST(:area AS varchar) IS NULL OR r.area = CAST(:area AS varchar))
            ORDER BY r.code
            LIMIT :limit OFFSET :offset
            """.formatted(ROOM_COLUMNS, ROOM_SCOPE_PREDICATE);

    static final String SQL_COUNT_ROOMS = """
            SELECT count(*)
            FROM room r
            WHERE %s
              AND (CAST(:roomId AS uuid) IS NULL OR r.id = CAST(:roomId AS uuid))
              AND (CAST(:area AS varchar) IS NULL OR r.area = CAST(:area AS varchar))
            """.formatted(ROOM_SCOPE_PREDICATE);

    static final String SQL_FIND_ROOM = """
            SELECT %s
            FROM room r
            WHERE r.id = CAST(:roomId AS uuid)
            """.formatted(ROOM_COLUMNS);

    static final String SQL_FIND_SEATS = """
            SELECT s.id, s.room_id, s.code, s.socket_type, s.enabled
            FROM seat s
            WHERE s.room_id = CAST(:roomId AS uuid)
            ORDER BY s.code
            """;

    static final String SQL_SEARCH_SEATS = """
            SELECT s.id, s.room_id, s.code, s.socket_type, s.enabled, r.name
            FROM seat s
            JOIN room r ON r.id = s.room_id
            WHERE %s
              AND (CAST(:roomId AS uuid) IS NULL OR s.room_id = CAST(:roomId AS uuid))
              AND (CAST(:seatCode AS varchar) IS NULL OR s.code = CAST(:seatCode AS varchar))
              AND (CAST(:area AS varchar) IS NULL OR r.area = CAST(:area AS varchar))
              AND (CAST(:socketCsv AS varchar) IS NULL
                   OR s.socket_type = ANY (string_to_array(CAST(:socketCsv AS varchar), ',')))
            ORDER BY r.code, s.code
            LIMIT :limit OFFSET :offset
            """.formatted(ROOM_SCOPE_PREDICATE);

    static final String SQL_COUNT_SEATS = """
            SELECT count(*)
            FROM seat s
            JOIN room r ON r.id = s.room_id
            WHERE %s
              AND (CAST(:roomId AS uuid) IS NULL OR s.room_id = CAST(:roomId AS uuid))
              AND (CAST(:seatCode AS varchar) IS NULL OR s.code = CAST(:seatCode AS varchar))
              AND (CAST(:area AS varchar) IS NULL OR r.area = CAST(:area AS varchar))
              AND (CAST(:socketCsv AS varchar) IS NULL
                   OR s.socket_type = ANY (string_to_array(CAST(:socketCsv AS varchar), ',')))
            """.formatted(ROOM_SCOPE_PREDICATE);

    static final String SQL_ADMIN_ROOMS = """
            SELECT %s
            FROM room r
            WHERE (CAST(:allRooms AS boolean) OR r.school_wide OR r.dept_id = CAST(:deptId AS uuid))
              AND (CAST(:scopeRoomId AS uuid) IS NULL OR r.id = CAST(:scopeRoomId AS uuid))
              AND (CAST(:enabled AS boolean) IS NULL OR r.enabled = CAST(:enabled AS boolean))
              AND (CAST(:departmentId AS uuid) IS NULL OR r.dept_id = CAST(:departmentId AS uuid))
              AND (CAST(:roomType AS varchar) IS NULL OR r.room_type = CAST(:roomType AS varchar))
              AND (CAST(:keyword AS varchar) IS NULL
                   OR r.code ILIKE '%%' || CAST(:keyword AS varchar) || '%%'
                   OR r.name ILIKE '%%' || CAST(:keyword AS varchar) || '%%'
                   OR r.location ILIKE '%%' || CAST(:keyword AS varchar) || '%%')
            ORDER BY r.code
            LIMIT :limit OFFSET :offset
            """.formatted(ROOM_COLUMNS);

    static final String SQL_COUNT_ADMIN_ROOMS = """
            SELECT count(*)
            FROM room r
            WHERE (CAST(:allRooms AS boolean) OR r.school_wide OR r.dept_id = CAST(:deptId AS uuid))
              AND (CAST(:scopeRoomId AS uuid) IS NULL OR r.id = CAST(:scopeRoomId AS uuid))
              AND (CAST(:enabled AS boolean) IS NULL OR r.enabled = CAST(:enabled AS boolean))
              AND (CAST(:departmentId AS uuid) IS NULL OR r.dept_id = CAST(:departmentId AS uuid))
              AND (CAST(:roomType AS varchar) IS NULL OR r.room_type = CAST(:roomType AS varchar))
              AND (CAST(:keyword AS varchar) IS NULL
                   OR r.code ILIKE '%%' || CAST(:keyword AS varchar) || '%%'
                   OR r.name ILIKE '%%' || CAST(:keyword AS varchar) || '%%'
                   OR r.location ILIKE '%%' || CAST(:keyword AS varchar) || '%%')
            """.formatted();

    static final String SQL_FIND_OPENING_RULE = """
            SELECT o.id, o.version
            FROM opening_rule o
            WHERE o.room_id = CAST(:roomId AS uuid)
            ORDER BY o.version DESC
            LIMIT 1
            """;

    static final String SQL_FIND_WEEKLY = """
            SELECT w.weekday, w.seq, w.start_minute, w.end_minute
            FROM opening_weekly w
            WHERE w.rule_id = CAST(:ruleId AS uuid)
            ORDER BY w.weekday, w.seq
            """;

    static final String SQL_FIND_EXCEPTIONS = """
            SELECT e.business_date, e.seq, e.is_closed, e.start_minute, e.end_minute
            FROM opening_exception e
            WHERE e.rule_id = CAST(:ruleId AS uuid)
              AND e.business_date BETWEEN CAST(:fromDate AS date) AND CAST(:toDate AS date)
            ORDER BY e.business_date, e.seq
            """;

    static final String SQL_FIND_CLAIMS = """
            SELECT c.source_type, c.seat_id, c.start_at, c.end_at, c.state
            FROM resource_claim c
            WHERE c.room_id = CAST(:roomId AS uuid)
              AND c.state = 'ACTIVE'
              AND c.start_at < CAST(:windowEnd AS timestamptz)
              AND (c.end_at IS NULL OR c.end_at > CAST(:windowStart AS timestamptz))
            ORDER BY c.start_at, c.id
            """;

    static final String SQL_FIND_ALL_ACTIVE_CLAIMS = """
            SELECT c.id, c.version, c.room_id, c.seat_id, c.source_type, c.source_id,
                   c.start_at, c.end_at, c.state, c.effective_at, c.released_at,
                   c.reason, c.release_reason, c.source_version, c.operation_id
            FROM resource_claim c
            WHERE c.room_id = CAST(:roomId AS uuid)
              AND c.state = 'ACTIVE'
            ORDER BY c.start_at, c.id
            """;

    static final String SQL_FIND_SEAT = """
            SELECT s.id, s.room_id, s.code, s.socket_type, s.enabled
            FROM seat s
            WHERE s.id = CAST(:seatId AS uuid)
            """;

    static final String SQL_ADMIN_SEATS = """
            SELECT s.id, s.version, s.room_id, r.version AS room_version, s.code,
                   s.socket_type, s.enabled, s.created_at, s.updated_at
            FROM seat s
            JOIN room r ON r.id = s.room_id
            WHERE s.room_id = CAST(:roomId AS uuid)
              AND (CAST(:enabled AS boolean) IS NULL OR s.enabled = CAST(:enabled AS boolean))
              AND (CAST(:seatCode AS varchar) IS NULL OR s.code = CAST(:seatCode AS varchar))
              AND (CAST(:socketType AS varchar) IS NULL OR s.socket_type = CAST(:socketType AS varchar))
            ORDER BY s.code, s.id
            LIMIT :limit OFFSET :offset
            """;

    static final String SQL_COUNT_ADMIN_SEATS = """
            SELECT count(*)
            FROM seat s
            WHERE s.room_id = CAST(:roomId AS uuid)
              AND (CAST(:enabled AS boolean) IS NULL OR s.enabled = CAST(:enabled AS boolean))
              AND (CAST(:seatCode AS varchar) IS NULL OR s.code = CAST(:seatCode AS varchar))
              AND (CAST(:socketType AS varchar) IS NULL OR s.socket_type = CAST(:socketType AS varchar))
            """;

    static final String SQL_FIND_SEAT_DETAIL = """
            SELECT s.id, s.version, s.room_id, r.version AS room_version, s.code,
                   s.socket_type, s.enabled, s.created_at, s.updated_at
            FROM seat s
            JOIN room r ON r.id = s.room_id
            WHERE s.id = CAST(:seatId AS uuid)
            """;

    private static final RowMapper<RoomRow> ROOM_MAPPER = (rs, rowNum) -> new RoomRow(
            rs.getObject("id", UUID.class),
            rs.getLong("version"),
            rs.getString("code"),
            rs.getString("name"),
            rs.getString("location"),
            rs.getString("area"),
            rs.getString("room_type"),
            rs.getInt("capacity"),
            rs.getBoolean("school_wide"),
            rs.getObject("dept_id", UUID.class),
            rs.getBoolean("enabled"),
            toInstant(rs.getObject("created_at", OffsetDateTime.class)),
            toInstant(rs.getObject("updated_at", OffsetDateTime.class)));

    /** 按房间加载时不查 {@code room.name}，此映射器只读 5 列。 */
    private static final RowMapper<SeatRow> SEAT_MAPPER = (rs, rowNum) -> new SeatRow(
            rs.getObject("id", UUID.class),
            rs.getObject("room_id", UUID.class),
            rs.getString("code"),
            SocketType.fromDatabase(rs.getString("socket_type")),
            rs.getBoolean("enabled"),
            null);

    /** 管理端座位行：带版本与 {@code room_version}，供前端生成影响预览。 */
    private static final RowMapper<SeatDetailRow> SEAT_DETAIL_MAPPER = (rs, rowNum) -> new SeatDetailRow(
            rs.getObject("id", UUID.class),
            rs.getLong("version"),
            rs.getObject("room_id", UUID.class),
            rs.getLong("room_version"),
            rs.getString("code"),
            SocketType.fromDatabase(rs.getString("socket_type")),
            rs.getBoolean("enabled"),
            toInstant(rs.getObject("created_at", OffsetDateTime.class)),
            toInstant(rs.getObject("updated_at", OffsetDateTime.class)));

    /** 跨房间搜索时 JOIN 出房间名，用于列表直接展示。 */
    private static final RowMapper<SeatRow> SEAT_WITH_ROOM_MAPPER = (rs, rowNum) -> new SeatRow(
            rs.getObject("id", UUID.class),
            rs.getObject("room_id", UUID.class),
            rs.getString("code"),
            SocketType.fromDatabase(rs.getString("socket_type")),
            rs.getBoolean("enabled"),
            rs.getString("name"));

    private static final RowMapper<ClaimRow> CLAIM_MAPPER = (rs, rowNum) -> new ClaimRow(
            SourceType.valueOf(rs.getString("source_type")),
            rs.getObject("seat_id", UUID.class),
            toInstant(rs.getObject("start_at", OffsetDateTime.class)),
            toInstant(rs.getObject("end_at", OffsetDateTime.class)),
            ClaimState.valueOf(rs.getString("state")));

    /** 完整台账行，只读路径用：影响预览要 {@code claimId/version/sourceId}。 */
    private static final RowMapper<ClaimRecord> CLAIM_RECORD_MAPPER = (rs, rowNum) -> new ClaimRecord(
            rs.getObject("id", UUID.class),
            rs.getLong("version"),
            rs.getObject("room_id", UUID.class),
            rs.getObject("seat_id", UUID.class),
            SourceType.valueOf(rs.getString("source_type")),
            rs.getObject("source_id", UUID.class),
            toInstant(rs.getObject("start_at", OffsetDateTime.class)),
            toInstant(rs.getObject("end_at", OffsetDateTime.class)),
            ClaimState.valueOf(rs.getString("state")),
            toInstant(rs.getObject("effective_at", OffsetDateTime.class)),
            toInstant(rs.getObject("released_at", OffsetDateTime.class)),
            rs.getString("reason"),
            rs.getString("release_reason"),
            rs.getLong("source_version"),
            rs.getObject("operation_id", UUID.class));

    private static final RowMapper<WeeklyRow> WEEKLY_MAPPER = (rs, rowNum) -> new WeeklyRow(
            rs.getInt("weekday"), rs.getInt("seq"), rs.getInt("start_minute"), rs.getInt("end_minute"));

    private static final RowMapper<ExceptionRow> EXCEPTION_MAPPER = (rs, rowNum) -> new ExceptionRow(
            rs.getObject("business_date", LocalDate.class),
            rs.getInt("seq"),
            rs.getBoolean("is_closed"),
            rs.getInt("start_minute"), rs.getInt("end_minute"));

    private final JdbcClient jdbc;

    public JdbcResourceQueryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public PageSlice<RoomRow> searchRooms(ResourceScope scope, AvailabilityQuery query) {
        Map<String, Object> params = scopeParams(scope, query);
        params.put("limit", query.page().pageSize());
        params.put("offset", query.page().offset());
        List<RoomRow> rows = jdbc.sql(SQL_SEARCH_ROOMS).params(params).query(ROOM_MAPPER).list();
        long total = count(SQL_COUNT_ROOMS, params);
        return new PageSlice<>(rows, total);
    }

    @Override
    public Optional<RoomRow> findRoom(UUID roomId) {
        Map<String, Object> params = new HashMap<>();
        params.put("roomId", roomId);
        return jdbc.sql(SQL_FIND_ROOM).params(params).query(ROOM_MAPPER).optional();
    }

    @Override
    public List<SeatRow> findSeats(UUID roomId) {
        Map<String, Object> params = new HashMap<>();
        params.put("roomId", roomId);
        return jdbc.sql(SQL_FIND_SEATS).params(params).query(SEAT_MAPPER).list();
    }

    @Override
    public PageSlice<SeatRow> searchSeats(ResourceScope scope, AvailabilityQuery query) {        Map<String, Object> params = scopeParams(scope, query);
        params.put("limit", query.page().pageSize());
        params.put("offset", query.page().offset());
        List<SeatRow> rows = jdbc.sql(SQL_SEARCH_SEATS).params(params).query(SEAT_WITH_ROOM_MAPPER).list();
        long total = count(SQL_COUNT_SEATS, params);
        return new PageSlice<>(rows, total);
    }

    @Override
    public PageSlice<RoomRow> searchAdminRooms(ResourceScope scope, String keyword, Boolean enabled,
                                               UUID departmentId, String roomType,
                                               cn.edu.campus.reservation.g4.api.PageRequest page) {
        Map<String, Object> params = new HashMap<>();
        params.put("allRooms", scope.allRooms());
        params.put("deptId", scope.departmentId());
        params.put("scopeRoomId", scope.roomId());
        params.put("enabled", enabled);
        params.put("departmentId", departmentId);
        params.put("roomType", roomType);
        params.put("keyword", keyword);
        params.put("limit", page.pageSize());
        params.put("offset", page.offset());
        List<RoomRow> rows = jdbc.sql(SQL_ADMIN_ROOMS).params(params).query(ROOM_MAPPER).list();
        return new PageSlice<>(rows, count(SQL_COUNT_ADMIN_ROOMS, params));
    }

    @Override
    public Optional<OpeningData> loadOpening(UUID roomId, LocalDate fromDate, LocalDate toDate) {
        Map<String, Object> ruleParams = new HashMap<>();
        ruleParams.put("roomId", roomId);
        Optional<OpeningRuleRow> rule = jdbc.sql(SQL_FIND_OPENING_RULE).params(ruleParams)
                .query((rs, rowNum) -> new OpeningRuleRow(rs.getObject("id", UUID.class), rs.getLong("version")))
                .optional();
        if (rule.isEmpty()) {
            return Optional.empty();
        }
        UUID ruleId = rule.get().ruleId();
        Map<String, Object> ruleIdParams = new HashMap<>();
        ruleIdParams.put("ruleId", ruleId);

        List<OpeningCalendar.WeeklyRule> weekly = jdbc.sql(SQL_FIND_WEEKLY).params(ruleIdParams)
                .query(WEEKLY_MAPPER).list()
                .stream()
                .map(row -> new OpeningCalendar.WeeklyRule(row.weekday(), row.startMinute(), row.endMinute()))
                .toList();

        Map<String, Object> exceptionParams = new HashMap<>(ruleIdParams);
        exceptionParams.put("fromDate", fromDate);
        exceptionParams.put("toDate", toDate);
        List<ExceptionRow> exceptionRows = jdbc.sql(SQL_FIND_EXCEPTIONS).params(exceptionParams)
                .query(EXCEPTION_MAPPER).list();

        Map<LocalDate, List<OpeningCalendar.MinuteRange>> exceptions = new LinkedHashMap<>();
        Set<LocalDate> closedDates = new HashSet<>();
        for (ExceptionRow row : exceptionRows) {
            if (row.closed()) {
                // 关闭日必须没有任何区间，否则"整体覆盖"的语义会被部分开放污染
                if (exceptions.containsKey(row.businessDate())
                        && !exceptions.get(row.businessDate()).isEmpty()) {
                    throw new IllegalStateException(
                            "同一日期既标记整日关闭又有开放区间：" + row.businessDate());
                }
                closedDates.add(row.businessDate());
                exceptions.put(row.businessDate(), List.of());
                continue;
            }
            if (closedDates.contains(row.businessDate())) {
                throw new IllegalStateException("同一日期既标记整日关闭又有开放区间：" + row.businessDate());
            }
            exceptions.computeIfAbsent(row.businessDate(), date -> new ArrayList<>())
                    .add(new OpeningCalendar.MinuteRange(row.startMinute(), row.endMinute()));
        }
        // 例外"有记录但没有任何开放段"= 整日关闭，由上面的 is_closed 行显式表达。
        Map<LocalDate, List<OpeningCalendar.MinuteRange>> immutable = new LinkedHashMap<>();
        exceptions.forEach((date, ranges) -> immutable.put(date, List.copyOf(ranges)));
        return Optional.of(new OpeningData(rule.get().version(), weekly, Map.copyOf(immutable)));
    }

    @Override
    public List<ClaimRow> findActiveClaims(UUID roomId, Instant from, Instant to) {
        Map<String, Object> params = new HashMap<>();
        params.put("roomId", roomId);
        params.put("windowStart", OffsetDateTime.ofInstant(from, OpeningCalendar.ZONE));
        params.put("windowEnd", OffsetDateTime.ofInstant(to, OpeningCalendar.ZONE));
        return jdbc.sql(SQL_FIND_CLAIMS).params(params).query(CLAIM_MAPPER).list();
    }

    @Override
    public List<ClaimRecord> findAllActiveClaims(UUID roomId) {
        Map<String, Object> params = new HashMap<>();
        params.put("roomId", roomId);
        return jdbc.sql(SQL_FIND_ALL_ACTIVE_CLAIMS).params(params).query(CLAIM_RECORD_MAPPER).list();
    }

    @Override
    public Optional<SeatRow> findSeat(UUID seatId) {
        Map<String, Object> params = new HashMap<>();
        params.put("seatId", seatId);
        return jdbc.sql(SQL_FIND_SEAT).params(params).query(SEAT_MAPPER).optional();
    }

    @Override
    public PageSlice<SeatDetailRow> searchAdminSeats(UUID roomId, Boolean enabled, String seatCode,
                                                     String socketType, cn.edu.campus.reservation.g4.api.PageRequest page) {
        Map<String, Object> params = new HashMap<>();
        params.put("roomId", roomId);
        params.put("enabled", enabled);
        params.put("seatCode", seatCode);
        params.put("socketType", socketType);
        params.put("limit", page.pageSize());
        params.put("offset", page.offset());
        List<SeatDetailRow> rows = jdbc.sql(SQL_ADMIN_SEATS).params(params).query(SEAT_DETAIL_MAPPER).list();
        return new PageSlice<>(rows, count(SQL_COUNT_ADMIN_SEATS, params));
    }

    @Override
    public Optional<SeatDetailRow> findSeatDetail(UUID seatId) {
        Map<String, Object> params = new HashMap<>();
        params.put("seatId", seatId);
        return jdbc.sql(SQL_FIND_SEAT_DETAIL).params(params).query(SEAT_DETAIL_MAPPER).optional();
    }

    private Map<String, Object> scopeParams(ResourceScope scope, AvailabilityQuery query) {
        Map<String, Object> params = new HashMap<>();
        params.put("allRooms", scope.allRooms());
        params.put("deptId", scope.departmentId());
        params.put("scopeRoomId", scope.roomId());
        params.put("roomId", query.roomId());
        params.put("area", query.area());
        params.put("seatCode", query.seatCode());
        params.put("socketCsv", query.filtersBySocket()
                ? query.socketTypes().stream().map(Enum::name).reduce((a, b) -> a + "," + b).orElse(null)
                : null);
        return params;
    }

    private long count(String sql, Map<String, Object> params) {
        // 计数语句不使用 limit/offset，先剔除再执行，避免多绑参数
        Map<String, Object> countParams = new HashMap<>(params);
        countParams.remove("limit");
        countParams.remove("offset");
        Long total = jdbc.sql(sql).params(countParams).query(Long.class).single();
        return total == null ? 0L : total;
    }

    private static Instant toInstant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

}
