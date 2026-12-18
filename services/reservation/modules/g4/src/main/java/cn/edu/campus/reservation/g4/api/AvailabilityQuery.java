package cn.edu.campus.reservation.g4.api;

import cn.edu.campus.reservation.g4.domain.model.SocketType;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 可用性搜索条件（G4-L01 的入参）。
 *
 * <p>语义与契约 {@code contracts/local/g4.md} §2 一致：
 * <ul>
 *   <li>{@code start} / {@code end} 为半开区间，必须 {@code start < end}；</li>
 *   <li>{@code roomId}、{@code seatCode}、{@code area} 为可空筛选，seatCode 为包含匹配；</li>
 *   <li>{@code socketTypes} 为空列表表示<b>未筛选</b>，不是"无插座"。
 *       这条区分只能在这一层表达，HTTP 层不允许用空值表示未筛选。</li>
 * </ul>
 *
 * <p>构造期完成校验，非法的搜索条件直接抛 {@link IllegalArgumentException}，
 * 由入口映射为 400，避免非法条件进入 SQL。
 */
public record AvailabilityQuery(
        PageRequest page,
        Instant start,
        Instant end,
        UUID roomId,
        String seatCode,
        String area,
        List<SocketType> socketTypes,
        boolean availableOnly) {

    /** 保留管理/诊断调用的全量原因视图。学生入口用 fromStrings 在分页前筛选。 */
    public AvailabilityQuery(PageRequest page, Instant start, Instant end, UUID roomId, String seatCode,
                             String area, List<SocketType> socketTypes) {
        this(page, start, end, roomId, seatCode, area, socketTypes, false);
    }


    public AvailabilityQuery {
        Objects.requireNonNull(page, "page 不能为空");
        Objects.requireNonNull(start, "start 不能为空");
        Objects.requireNonNull(end, "end 不能为空");
        if (!start.isBefore(end)) {
            throw new IllegalArgumentException("start 必须严格早于 end，实际 " + start + " / " + end);
        }
        Objects.requireNonNull(socketTypes, "socketTypes 不能为空，未筛选请传空列表");
        if (socketTypes.size() > SocketType.values().length) {
            throw new IllegalArgumentException("socketTypes 去重后最多 " + SocketType.values().length + " 个");
        }
        socketTypes = List.copyOf(socketTypes.stream().distinct().toList());
        seatCode = blankToNull(seatCode);
        area = blankToNull(area);
    }

    public static AvailabilityQuery fromStrings(PageRequest page, Instant start, Instant end, UUID roomId,
                                                String seatCode, String area, List<String> socketTypes) {
        return new AvailabilityQuery(page, start, end, roomId, seatCode, area,
                socketTypes.stream().map(SocketType::valueOf).toList(), true);
    }

    public static AvailabilityQuery of(PageRequest page, Instant start, Instant end) {
        return new AvailabilityQuery(page, start, end, null, null, null, List.of());
    }

    public boolean filtersBySocket() {
        return !socketTypes.isEmpty();
    }

    /** 空白字符串按"未填写"处理，避免 {@code " "} 变成一个永远匹配不到的条件。 */
    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
