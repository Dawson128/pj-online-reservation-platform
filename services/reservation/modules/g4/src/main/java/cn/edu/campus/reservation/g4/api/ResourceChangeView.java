package cn.edu.campus.reservation.g4.api;

import cn.edu.campus.reservation.g4.domain.model.ImpactSubject;
import cn.edu.campus.reservation.g4.domain.model.ImpactWindow;
import cn.edu.campus.reservation.g4.domain.model.OpeningCalendar;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * HTTP 侧的"资源变更"输入，对应契约 {@code ResourceChange} 的四个 {@code kind}。
 *
 * <p>三件事必须一起做，而且必须做在同一处：
 * <ol>
 *   <li><b>字段白名单校验</b>——契约里每个 {@code patch} 都写了 {@code additionalProperties: false}，
 *       多传一个字段就该 400，而不是被静默忽略。</li>
 *   <li><b>语义翻译</b>（{@link #toSubject}）——把请求形状翻成"会影响哪些台账记录"。</li>
 *   <li><b>规范正文摘要</b>（{@link #canonical}）——预览令牌绑定它，提交时锁内重算，
 *       不一致返回 {@code IMPACT_CHANGED}。摘要必须与<b>字段书写顺序无关</b>，
 *       否则前端换个字段顺序就会莫名 409。</li>
 * </ol>
 *
 * <p>{@code values} 用 {@code Map} 而不是 record，是因为契约允许
 * {@code deptId?: Id|null}：<b>"没传 deptId" 与 "传了 deptId=null" 是两回事</b>
 * （切换 {@code schoolWide} 时必须显式给 {@code deptId}）。record 加 {@code Optional}
 * 会把两种情况压成一种，恰好丢掉的正是判断"要不要校验"的依据。
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
@JsonSubTypes({
        @JsonSubTypes.Type(value = ResourceChangeView.RoomUpdate.class, name = "ROOM_UPDATE"),
        @JsonSubTypes.Type(value = ResourceChangeView.SeatUpdate.class, name = "SEAT_UPDATE"),
        @JsonSubTypes.Type(value = ResourceChangeView.OpeningReplace.class, name = "OPENING_REPLACE"),
        @JsonSubTypes.Type(value = ResourceChangeView.Restrict.class, name = "RESTRICT")
})
public sealed interface ResourceChangeView {

    /** 契约里的 {@code kind} 字面量。 */
    String kind();

    /** 把请求翻成影响语义；非法组合在这里抛 {@link IllegalArgumentException}（→ 400）。 */
    ImpactSubject toSubject(Instant now);

    /** 规范正文，用于计算摘要。 */
    String canonical();

    // ------------------------------------------------------------------
    // ROOM_UPDATE
    // ------------------------------------------------------------------

    /** 房间属性变更。 */
    record RoomUpdate(Map<String, Object> values) implements ResourceChangeView {

        static final List<String> FIELDS =
                List.of("name", "location", "area", "type", "capacity", "schoolWide", "deptId", "enabled");
        static final Set<String> TYPES = Set.of("CLASSROOM", "LIBRARY", "OTHER");

        public RoomUpdate {
            values = validatePatch(values, FIELDS, "RoomPatch");
        }

        @Override
        public String kind() {
            return "ROOM_UPDATE";
        }

        @Override
        public ImpactSubject toSubject(Instant now) {
            // 停用即注销：整间全部记录受影响，生效时刻是现在（技术文档 §5.4 P08）
            if (Boolean.FALSE.equals(values.get("enabled"))) {
                return new ImpactSubject.WholeRoomBlocked(ImpactWindow.from(now), "房间被停用");
            }
            // 归属变更：候选为全部个人预约，谁失去资格由 G1 判定
            if (values.containsKey("schoolWide") || values.containsKey("deptId")) {
                return new ImpactSubject.OwnershipChanged("归属调整");
            }
            // 其余属性（名称/地点/区域/类型/容量）不改变任何台账记录的有效性
            return new ImpactSubject.None();
        }

        @Override
        public String canonical() {
            return "ROOM_UPDATE|" + patchCanonical(values, FIELDS);
        }

        public UUID requireDeptIdIfProvided() {
            Object raw = values.get("deptId");
            if (raw == null) {
                return null;
            }
            return parseUuid(raw, "deptId");
        }

        boolean deptIdProvided() {
            return values.containsKey("deptId");
        }
    }

    // ------------------------------------------------------------------
    // SEAT_UPDATE
    // ------------------------------------------------------------------

    /** 座位属性变更。只有 {@code socketType} 与 {@code enabled} 可改。 */
    record SeatUpdate(UUID seatId, Map<String, Object> values) implements ResourceChangeView {

        static final List<String> FIELDS = List.of("socketType", "enabled");
        /** 与数据库 CHECK、契约 Socket 逐字一致：导轨插座是 RAIL，不是 MULTI。 */
        static final Set<String> SOCKETS = Set.of("NONE", "FIXED", "RAIL");

        public SeatUpdate {
            Objects.requireNonNull(seatId, "SEAT_UPDATE 必须带 seatId");
            values = validatePatch(values, FIELDS, "SeatPatch");
        }

        @Override
        public String kind() {
            return "SEAT_UPDATE";
        }

        @Override
        public ImpactSubject toSubject(Instant now) {
            if (Boolean.FALSE.equals(values.get("enabled"))) {
                return new ImpactSubject.SeatBlocked(seatId, ImpactWindow.from(now), "座位被停用");
            }
            // 插座类型不改变既有预约的有效性：G4 不掌握预约人的插座偏好
            return new ImpactSubject.None();
        }

        @Override
        public String canonical() {
            return "SEAT_UPDATE|seatId=" + seatId + "|" + patchCanonical(values, FIELDS);
        }
    }

    // ------------------------------------------------------------------
    // OPENING_REPLACE
    // ------------------------------------------------------------------

    /** 开放时间整体替换。 */
    record OpeningReplace(OpeningInput opening) implements ResourceChangeView {

        public OpeningReplace {
            Objects.requireNonNull(opening, "OPENING_REPLACE 必须带 opening");
        }

        @Override
        public String kind() {
            return "OPENING_REPLACE";
        }

        @Override
        public ImpactSubject toSubject(Instant now) {
            return new ImpactSubject.OpeningReplaced(opening.toCalendar(), "开放时间调整");
        }

        @Override
        public String canonical() {
            return "OPENING_REPLACE|" + opening.canonical();
        }
    }

    // ------------------------------------------------------------------
    // RESTRICT
    // ------------------------------------------------------------------

    /**
     * 管理员停用（{@code seatId=null} 表示整间）。
     *
     * @param end 为 {@code null} 表示无期限，直到显式解除
     */
    record Restrict(UUID seatId, Instant start, Instant end, String reason) implements ResourceChangeView {

        public Restrict {
            Objects.requireNonNull(start, "start 不能为空");
            Objects.requireNonNull(reason, "reason 不能为空");
            if (reason.isBlank()) {
                throw new IllegalArgumentException("reason 不能为空白");
            }
            if (reason.codePointCount(0, reason.length()) > 1000) {
                throw new IllegalArgumentException("reason 长度不能超过 1000");
            }
            if (end != null && !start.isBefore(end)) {
                throw new IllegalArgumentException("end 必须晚于 start");
            }
        }

        @Override
        public String kind() {
            return "RESTRICT";
        }

        @Override
        public ImpactSubject toSubject(Instant now) {
            ImpactWindow window = end == null
                    ? ImpactWindow.from(start)
                    : ImpactWindow.between(start, end);
            return seatId == null
                    ? new ImpactSubject.WholeRoomBlocked(window, reason)
                    : new ImpactSubject.SeatBlocked(seatId, window, reason);
        }

        @Override
        public String canonical() {
            return "RESTRICT|seatId=" + nullOr(seatId) + "|start=" + start + "|end=" + nullOr(end)
                    + "|reason=" + escape(reason);
        }
    }

    // ------------------------------------------------------------------
    // 校验与规范化
    // ------------------------------------------------------------------

    /**
     * patch 白名单校验。
     *
     * <p>返回 {@code LinkedHashMap} 拷贝，避免调用方后续改动共享引用。
     */
    static Map<String, Object> validatePatch(Map<String, Object> raw, List<String> fields, String name) {
        Objects.requireNonNull(raw, name + " 不能为空");
        if (raw.isEmpty()) {
            throw new IllegalArgumentException(name + " 至少要改一个属性");
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            if (!fields.contains(entry.getKey())) {
                throw new IllegalArgumentException(name + " 不允许字段：" + entry.getKey());
            }
            copy.put(entry.getKey(), entry.getValue());
        }
        validateTypes(copy, name);
        return copy;
    }

    private static void validateTypes(Map<String, Object> values, String name) {
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            String field = entry.getKey();
            Object value = entry.getValue();
            switch (field) {
                case "name" -> requireString(value, field, 1, 100);
                case "location" -> requireString(value, field, 1, 200);
                case "area" -> requireString(value, field, 1, 100);
                case "type" -> {
                    requireString(value, field, 1, 20);
                    if (!RoomUpdate.TYPES.contains(value)) {
                        throw new IllegalArgumentException(name + ".type 取值非法：" + value);
                    }
                }
                case "capacity" -> {
                    if (!(value instanceof Number number) || number.intValue() < 1 || number.intValue() > 10000) {
                        throw new IllegalArgumentException(name + ".capacity 必须是 1..10000 的整数");
                    }
                }
                case "socketType" -> {
                    requireString(value, field, 1, 20);
                    if (!SeatUpdate.SOCKETS.contains(value)) {
                        throw new IllegalArgumentException(name + ".socketType 取值非法：" + value);
                    }
                }
                case "schoolWide", "enabled" -> {
                    if (!(value instanceof Boolean)) {
                        throw new IllegalArgumentException(name + "." + field + " 必须是布尔值");
                    }
                }
                case "deptId" -> {
                    // 允许 null：表示"调整为全校开放"或"清空归属"
                    if (value != null) {
                        parseUuid(value, name + ".deptId");
                    }
                }
                default -> throw new IllegalArgumentException(name + " 不允许字段：" + field);
            }
        }
    }

    private static void requireString(Object value, String field, int min, int max) {
        if (!(value instanceof String text)) {
            throw new IllegalArgumentException(field + " 必须是字符串");
        }
        if (text.length() < min || text.length() > max) {
            throw new IllegalArgumentException(field + " 长度必须在 " + min + ".." + max);
        }
    }

    static UUID parseUuid(Object raw, String field) {
        try {
            return UUID.fromString(String.valueOf(raw));
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException(field + " 不是合法 UUID：" + raw);
        }
    }

    /** 按固定字段顺序生成规范片段，与输入书写顺序无关。 */
    static String patchCanonical(Map<String, Object> values, List<String> fields) {
        StringBuilder builder = new StringBuilder();
        for (String field : fields) {
            if (!values.containsKey(field)) {
                continue;
            }
            builder.append(field).append('=')
                    .append(values.get(field) == null ? "~" : escape(String.valueOf(values.get(field))))
                    .append(';');
        }
        return builder.toString();
    }

    /**
     * 转义：{@code \ | = ;} 四个字符加反斜杠。
     *
     * <p>不转义会让"值里含分隔符"的两次不同变更产生同一份规范正文，
     * 从而共享同一个摘要——预览令牌就会被另一种变更复用。
     */
    static String escape(String text) {
        StringBuilder builder = new StringBuilder(text.length());
        for (char c : text.toCharArray()) {
            if (c == '\\' || c == '|' || c == '=' || c == ';') {
                builder.append('\\');
            }
            builder.append(c);
        }
        return builder.toString();
    }

    private static String nullOr(Object value) {
        return value == null ? "~" : value.toString();
    }

    // ------------------------------------------------------------------
    // 开放规则输入
    // ------------------------------------------------------------------

    /** 契约 {@code OpeningInput}：周规则 + 日期例外，不含版本。 */
    public record OpeningInput(List<HttpViewsWeekly> weekly, List<HttpViewsException> exceptions) {

        public OpeningInput {
            Objects.requireNonNull(weekly, "weekly 不能为空");
            Objects.requireNonNull(exceptions, "exceptions 不能为空");
            if (weekly.size() > 56) {
                throw new IllegalArgumentException("weekly 最多 56 段");
            }
            if (exceptions.size() > 366) {
                throw new IllegalArgumentException("exceptions 最多 366 天");
            }
        }

        /** 转成领域日历；段数、重叠、区间合法性的校验都在 {@link OpeningCalendar} 里。 */
        public OpeningCalendar toCalendar() {
            List<OpeningCalendar.WeeklyRule> rules = new ArrayList<>();
            for (HttpViewsWeekly item : weekly) {
                rules.add(new OpeningCalendar.WeeklyRule(item.weekday(), item.start(), item.end()));
            }
            Map<LocalDate, List<OpeningCalendar.MinuteRange>> byDate = new TreeMap<>();
            for (HttpViewsException item : exceptions) {
                if (byDate.containsKey(item.date())) {
                    throw new IllegalArgumentException("例外日期重复：" + item.date());
                }
                List<OpeningCalendar.MinuteRange> ranges = new ArrayList<>();
                for (HttpViewsSegment segment : item.intervals()) {
                    ranges.add(new OpeningCalendar.MinuteRange(segment.start(), segment.end()));
                }
                byDate.put(item.date(), List.copyOf(ranges));
            }
            return new OpeningCalendar(rules, byDate);
        }

        /** 规范正文：按 weekday/区间 与 日期 排序，消除书写顺序差异。 */
        public String canonical() {
            List<HttpViewsWeekly> sortedWeekly = new ArrayList<>(weekly);
            sortedWeekly.sort(Comparator.comparingInt(HttpViewsWeekly::weekday)
                    .thenComparingInt(HttpViewsWeekly::start)
                    .thenComparingInt(HttpViewsWeekly::end));
            StringBuilder builder = new StringBuilder("weekly=[");
            for (HttpViewsWeekly item : sortedWeekly) {
                builder.append(item.weekday()).append(':').append(item.start()).append('-').append(item.end()).append(',');
            }
            builder.append("]|exceptions=[");
            Map<LocalDate, HttpViewsException> sortedExceptions = new TreeMap<>();
            for (HttpViewsException item : exceptions) {
                sortedExceptions.put(item.date(), item);
            }
            for (HttpViewsException item : sortedExceptions.values()) {
                builder.append(item.date()).append(':');
                List<HttpViewsSegment> segments = new ArrayList<>(item.intervals());
                segments.sort(Comparator.comparingInt(HttpViewsSegment::start).thenComparingInt(HttpViewsSegment::end));
                for (HttpViewsSegment segment : segments) {
                    builder.append(segment.start()).append('-').append(segment.end()).append(',');
                }
                builder.append(';');
            }
            return builder.append(']').toString();
        }
    }

    private static int minute(String text) {
        if ("24:00".equals(text)) return OpeningCalendar.FULL_DAY_END_MINUTE;
        if (text == null || !text.matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]"))
            throw new IllegalArgumentException("开放时刻必须为 HH:mm");
        return 60 * Integer.parseInt(text.substring(0,2)) + Integer.parseInt(text.substring(3));
    }

    /** HTTP 使用 HH:mm，内部规则与摘要统一用分钟数。 */
    public record HttpViewsWeekly(int weekday, int start, int end) {
        @JsonCreator(mode=JsonCreator.Mode.PROPERTIES)
        public static HttpViewsWeekly fromJson(@JsonProperty("weekday") int weekday,
                @JsonProperty("start") String start, @JsonProperty("end") String end) {
            return new HttpViewsWeekly(weekday, minute(start), minute(end));
        }
        public HttpViewsWeekly {
            if (weekday < 1 || weekday > 7) {
                throw new IllegalArgumentException("weekday 必须在 1..7");
            }
            if (start < 0 || end > OpeningCalendar.FULL_DAY_END_MINUTE || start >= end) {
                throw new IllegalArgumentException("周规则区间非法：" + start + "-" + end);
            }
        }
    }

    /** 例外日输入。{@code intervals} 为空数组表示整日关闭。 */
    public record HttpViewsException(LocalDate date, List<HttpViewsSegment> intervals) {
        public HttpViewsException {
            Objects.requireNonNull(date, "date 不能为空");
            Objects.requireNonNull(intervals, "intervals 不能为空");
            if (intervals.size() > OpeningCalendar.MAX_RANGES_PER_DAY) {
                throw new IllegalArgumentException("单日最多 " + OpeningCalendar.MAX_RANGES_PER_DAY + " 段");
            }
        }
    }

    /** 单日区间输入。 */
    public record HttpViewsSegment(int start, int end) {
        @JsonCreator(mode=JsonCreator.Mode.PROPERTIES)
        public static HttpViewsSegment fromJson(@JsonProperty("start") String start, @JsonProperty("end") String end) {
            return new HttpViewsSegment(minute(start), minute(end));
        }
        public HttpViewsSegment {
            if (start < 0 || end > OpeningCalendar.FULL_DAY_END_MINUTE || start >= end) {
                throw new IllegalArgumentException("区间非法：" + start + "-" + end);
            }
        }
    }
}
