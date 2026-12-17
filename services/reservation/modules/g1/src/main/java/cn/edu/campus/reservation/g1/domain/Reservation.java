package cn.edu.campus.reservation.g1.domain;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collection;
import java.util.Objects;
import java.util.UUID;

/**
 * G1 在持锁后使用的不可变业务快照。身份、可用性与来源写入由调用方协调。
 * 所有时刻由调用方提供，领域层不读取系统时钟，也不保存签到码。
 */
public record Reservation(UUID ownerId, UUID roomId, Instant start, Instant end, Instant createdAt,
                          Rules rules, Status status, Instant checkedInAt, Instant endedAt) {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final Duration WINDOW = Duration.ofMinutes(15);
    private static final Duration LATE_OFFSET = Duration.ofMinutes(10);

    public enum Status { RESERVED, CHECKED_IN, COMPLETED, CANCELLED_USER, CANCELLED_NO_SHOW, CANCELLED_SYSTEM }
    public enum Reminder { EARLY, LATE }
    public enum Reason { TIME_RULE_VIOLATION, USER_TIME_CONFLICT, STATE_CONFLICT, CODE_INVALID, CHECKIN_WINDOW_CLOSED }

    public static final class Rejected extends RuntimeException {
        private final Reason reason;
        private final String field;

        private Rejected(Reason reason) {
            this(reason, null, reason.name());
        }

        private Rejected(Reason reason, String field, String detail) {
            super(detail);
            this.reason = reason;
            this.field = field;
        }

        public Reason reason() { return reason; }
        public String field() { return field; }
    }

    public record Rules(long version, int maxHours, int advanceDays) {
        public Rules {
            if (version < 1 || maxHours < 1 || maxHours > 8 || advanceDays < 1 || advanceDays > 7) {
                throw new IllegalArgumentException("预约配置超出允许范围");
            }
        }
    }

    /** 由可信的当日编码校验端口提供，不接收浏览器自报的匹配结果。 */
    public record CodeMatch(UUID roomId, LocalDate date, boolean matches) {
        public CodeMatch {
            Objects.requireNonNull(roomId);
            Objects.requireNonNull(date);
        }
    }

    /** releaseAt 非空才需释放 PERSONAL；recordViolation 只在第一次未签到取消时为真。 */
    public record Transition(Reservation next, Instant releaseAt, boolean recordViolation) {}

    /** 截止时同时给出拒签原因与到期判定。失败事务不落库，系统 DUE 须重新持锁判定。 */
    public record CheckInResult(Transition transition, Reason failure) {}

    public Reservation {
        Objects.requireNonNull(ownerId);
        Objects.requireNonNull(roomId);
        Objects.requireNonNull(status);
        Objects.requireNonNull(rules);
        validateTime(start, end, createdAt, rules);
        boolean terminal = status != Status.RESERVED && status != Status.CHECKED_IN;
        boolean needsCheckIn = status == Status.CHECKED_IN || status == Status.COMPLETED;
        if (terminal != (endedAt != null)
                || (status != Status.CANCELLED_SYSTEM && needsCheckIn != (checkedInAt != null))
                || (checkedInAt != null && (checkedInAt.isBefore(createdAt)
                    || checkedInAt.isBefore(start.minus(WINDOW)) || !checkedInAt.isBefore(start.plus(WINDOW))))
                || (endedAt != null && endedAt.isBefore(checkedInAt == null ? createdAt : checkedInAt))) {
            throw new IllegalArgumentException("预约状态与时间不一致");
        }
    }

    /** existing 由 G1 在用户锁内提供，须包括该用户跨房间的可能重叠记录。 */
    public static Reservation create(UUID owner, UUID room, Instant start, Instant end, Instant now,
                                     Rules rules, Collection<Reservation> existing) {
        var request = new Reservation(owner, room, start, end, now, rules, Status.RESERVED, null, null);
        for (Reservation other : existing) {
            if (other.ownerId.equals(owner) && other.endedAt == null
                    && start.isBefore(other.end) && other.start.isBefore(end)) {
                throw new Rejected(Reason.USER_TIME_CONFLICT);
            }
        }
        return request;
    }

    private static void validateTime(Instant start, Instant end, Instant now, Rules rules) {
        if (!wholeHour(start)) throw invalid("start", "开始时间必须为整点");
        if (!wholeHour(end)) throw invalid("end", "结束时间必须为整点");
        if (!start.isAfter(now)) throw invalid("start", "开始时间必须晚于当前时刻");
        if (start.isAfter(now.atZone(ZONE).plusDays(rules.advanceDays).toInstant())) {
            throw invalid("start", "最多提前 " + rules.advanceDays + " 天预约");
        }
        Duration length = Duration.between(start, end);
        if (length.compareTo(Duration.ofHours(1)) < 0) throw invalid("end", "预约时长至少为 1 小时");
        if (length.compareTo(Duration.ofHours(rules.maxHours)) > 0) {
            throw invalid("end", "预约时长最多为 " + rules.maxHours + " 小时");
        }
    }

    private static Rejected invalid(String field, String detail) {
        return new Rejected(Reason.TIME_RULE_VIOLATION, field, detail);
    }

    private static boolean wholeHour(Instant time) {
        var local = time.atZone(ZONE);
        return local.getMinute() == 0 && local.getSecond() == 0 && local.getNano() == 0;
    }

    public Instant deadline() { return start.plus(WINDOW); }

    /** 原幂等键重放在入口处理；这里仅接受新的本人取消。 */
    public Transition cancel(Instant now) {
        if (status != Status.RESERVED || !now.isBefore(start)) throw new Rejected(Reason.STATE_CONFLICT);
        return finish(Status.CANCELLED_USER, now);
    }

    public CheckInResult checkIn(Instant now, CodeMatch code) {
        if (status == Status.CHECKED_IN) return new CheckInResult(settle(now), null);
        // A completed reservation still has a successful original check-in.
        // Returning it must not repeat completion, release, or violation effects.
        if (status == Status.COMPLETED && checkedInAt != null) return new CheckInResult(unchanged(), null);
        if (status != Status.RESERVED) return new CheckInResult(unchanged(), Reason.STATE_CONFLICT);
        if (now.isBefore(start.minus(WINDOW)) || !now.isBefore(deadline())) {
            return new CheckInResult(settle(now), Reason.CHECKIN_WINDOW_CLOSED);
        }
        if (!code.matches || !roomId.equals(code.roomId) || !now.atZone(ZONE).toLocalDate().equals(code.date)) {
            return new CheckInResult(unchanged(), Reason.CODE_INVALID);
        }
        var next = new Reservation(ownerId, roomId, start, end, createdAt, rules, Status.CHECKED_IN, now, null);
        return new CheckInResult(new Transition(next, null, false), null);
    }

    /** 只判断业务资格。任务去重及发送前的事件身份核验由应用层负责。 */
    public boolean eligible(Reminder reminder, Instant now) {
        if (status != Status.RESERVED || now.isBefore(createdAt)) return false;
        Instant early = start.minus(WINDOW);
        return switch (reminder) {
            case EARLY -> !createdAt.isAfter(early) && !now.isBefore(early) && now.isBefore(start);
            case LATE -> !now.isBefore(start.plus(LATE_OFFSET)) && now.isBefore(deadline());
        };
    }

    public Transition settle(Instant now) { return settle(now, null); }

    public Transition maintenance(Instant effectiveAt) {
        return settle(Objects.requireNonNull(effectiveAt), effectiveAt);
    }

    /**
     * 已判定本预约受影响时传入实际确认时刻，不能传未来停用计划的开始时间。
     * 已到期与维护按业务时间排序；同刻先结算到期，延迟扫描不会延长占用。
     */
    public Transition settle(Instant now, Instant maintenanceAt) {
        if (endedAt != null) return unchanged();
        boolean affected = maintenanceAt != null && !maintenanceAt.isAfter(now);
        Instant cutoff = affected ? maintenanceAt : now;
        if (status == Status.RESERVED && !cutoff.isBefore(deadline())) {
            return finish(Status.CANCELLED_NO_SHOW, deadline());
        }
        if (status == Status.CHECKED_IN && !cutoff.isBefore(end)) {
            return finish(Status.COMPLETED, end);
        }
        return affected ? finish(Status.CANCELLED_SYSTEM, maintenanceAt) : unchanged();
    }

    private Transition unchanged() { return new Transition(this, null, false); }

    private Transition finish(Status outcome, Instant at) {
        var next = new Reservation(ownerId, roomId, start, end, createdAt, rules, outcome, checkedInAt, at);
        return new Transition(next, at, outcome == Status.CANCELLED_NO_SHOW);
    }
}
