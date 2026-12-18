package cn.edu.campus.reservation.g4.api;

import cn.edu.campus.reservation.g4.domain.model.ImpactSubject;
import cn.edu.campus.reservation.g4.domain.model.ImpactWindow;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 变更载体：反序列化、白名单校验、摘要稳定性。
 *
 * <p>摘要这几条测试不是形式：摘要不稳会让"同一份变更"在预览与提交之间算出不同值，
 * 表现为用户点确认后莫名收到 {@code IMPACT_CHANGED}，而管理员什么都没改。
 */
class ResourceChangeViewTest {

    private static final Instant NINE = Instant.parse("2026-12-20T01:00:00Z");
    private static final UUID SEAT = UUID.fromString("00000000-0000-4000-8000-000000000011");

    private final ObjectMapper mapper = JsonMapper.builder().build();

    // ------------------------------------------------------------------
    // 反序列化
    // ------------------------------------------------------------------

    @Test void openingUsesContractClockForWeeklyAndExceptionDays() {
        String body="""
                {"weekly":[{"weekday":1,"start":"08:05","end":"24:00"}],
                 "exceptions":[{"date":"2026-12-20","intervals":[{"start":"00:00","end":"10:30"}]}]}
                """;
        var parsed=mapper.readValue(body, ResourceChangeView.OpeningInput.class);
        assertEquals(485, parsed.weekly().getFirst().start());
        assertEquals(1440, parsed.weekly().getFirst().end());
        assertEquals(630, parsed.exceptions().getFirst().intervals().getFirst().end());
        for (String invalid:List.of("8:05","24:00","24:01","12:60","08:05:00","480")) {
            assertThrows(RuntimeException.class, () -> mapper.readValue(body.replace("08:05",invalid),
                    ResourceChangeView.OpeningInput.class));
            assertThrows(RuntimeException.class, () -> mapper.readValue(body.replace("00:00",invalid),
                    ResourceChangeView.OpeningInput.class));
        }
        assertThrows(RuntimeException.class, () -> mapper.readValue(body.replace("\"08:05\"","485"),
                ResourceChangeView.OpeningInput.class));
    }

    @Test
    @DisplayName("四种 kind 都能反序列化到对应子类型")
    void deserializesAllKinds() {
        assertInstanceOf(ResourceChangeView.RoomUpdate.class,
                mapper.readValue("""
                        {"kind":"ROOM_UPDATE","values":{"name":"302 自习室"}}
                        """, ResourceChangeView.class));
        assertInstanceOf(ResourceChangeView.SeatUpdate.class,
                mapper.readValue("""
                        {"kind":"SEAT_UPDATE","seatId":"%s","values":{"enabled":false}}
                        """.formatted(SEAT), ResourceChangeView.class));
        assertInstanceOf(ResourceChangeView.OpeningReplace.class,
                mapper.readValue("""
                        {"kind":"OPENING_REPLACE","opening":{"weekly":[{"weekday":1,"start":"08:00","end":"22:00"}],"exceptions":[]}}
                        """, ResourceChangeView.class));
        assertInstanceOf(ResourceChangeView.Restrict.class,
                mapper.readValue("""
                        {"kind":"RESTRICT","seatId":null,"start":"2026-12-20T01:00:00Z","end":null,"reason":"维修"}
                        """, ResourceChangeView.class));
    }

    @Test
    @DisplayName("RESTRICT 的 seatId=null 表示整间，非 null 表示单座")
    void restrictNullSeatMeansWholeRoom() {
        ResourceChangeView.Restrict whole = new ResourceChangeView.Restrict(null, NINE, null, "维修");
        ResourceChangeView.Restrict single = new ResourceChangeView.Restrict(SEAT, NINE, null, "损坏");

        assertInstanceOf(ImpactSubject.WholeRoomBlocked.class, whole.toSubject(NINE));
        assertInstanceOf(ImpactSubject.SeatBlocked.class, single.toSubject(NINE));
    }

    // ------------------------------------------------------------------
    // 校验
    // ------------------------------------------------------------------

    @Test
    @DisplayName("patch 出现契约外字段直接拒绝，而不是静默忽略")
    void rejectsUnknownPatchField() {
        assertThrows(IllegalArgumentException.class,
                () -> new ResourceChangeView.RoomUpdate(Map.of("code", "R999")));
    }

    @Test
    @DisplayName("空 patch 拒绝：至少改一个属性")
    void rejectsEmptyPatch() {
        assertThrows(IllegalArgumentException.class, () -> new ResourceChangeView.RoomUpdate(Map.of()));
    }

    @Test
    @DisplayName("capacity 必须是整数，字符串会被拒绝")
    void rejectsNonNumericCapacity() {
        assertThrows(IllegalArgumentException.class,
                () -> new ResourceChangeView.RoomUpdate(Map.of("capacity", "2")));
    }

    @Test
    @DisplayName("座位 patch 的 socketType 只接受契约枚举值")
    void rejectsUnknownSocket() {
        assertThrows(IllegalArgumentException.class,
                () -> new ResourceChangeView.SeatUpdate(SEAT, Map.of("socketType", "MULTI")));
        // RAIL 是合法值（导轨插座），不是 MULTI
        new ResourceChangeView.SeatUpdate(SEAT, Map.of("socketType", "RAIL"));
    }

    @Test
    @DisplayName("RESTRICT 的 end 必须晚于 start")
    void rejectsNonPositiveRestrictWindow() {
        assertThrows(IllegalArgumentException.class,
                () -> new ResourceChangeView.Restrict(SEAT, NINE, NINE, "非法"));
    }

    @Test
    @DisplayName("RESTRICT 的理由不能为空白")
    void rejectsBlankReason() {
        assertThrows(IllegalArgumentException.class,
                () -> new ResourceChangeView.Restrict(SEAT, NINE, null, "   "));
    }

    // ------------------------------------------------------------------
    // 摘要
    // ------------------------------------------------------------------

    @Test
    @DisplayName("同一份变更的字段书写顺序不影响摘要")
    void digestIgnoresFieldOrder() {
        Map<String, Object> one = new LinkedHashMap<>();
        one.put("name", "302");
        one.put("capacity", 40);
        Map<String, Object> two = new LinkedHashMap<>();
        two.put("capacity", 40);
        two.put("name", "302");

        assertEquals(ChangeDigest.of(new ResourceChangeView.RoomUpdate(one)),
                ChangeDigest.of(new ResourceChangeView.RoomUpdate(two)));
    }

    @Test
    @DisplayName("不同变更得到不同摘要")
    void digestDiffersForDifferentChanges() {
        String a = ChangeDigest.of(new ResourceChangeView.RoomUpdate(Map.of("name", "302")));
        String b = ChangeDigest.of(new ResourceChangeView.RoomUpdate(Map.of("name", "303")));
        String c = ChangeDigest.of(new ResourceChangeView.RoomUpdate(Map.of("capacity", 40)));

        assertNotEquals(a, b);
        assertNotEquals(a, c);
    }

    @Test
    @DisplayName("值里含分隔符不会与其他变更撞摘要")
    void digestEscapesSeparators() {
        // 若不转义，"a=1;b" 与 name=a + 另一个字段 可能拼出同一串
        String withSeparators = new ResourceChangeView.RoomUpdate(Map.of("name", "a=1;b|c")).canonical();
        String plain = new ResourceChangeView.RoomUpdate(Map.of("name", "a")).canonical();

        assertTrue(withSeparators.contains("\\="), "等号必须转义");
        assertTrue(withSeparators.contains("\\;"), "分号必须转义");
        assertTrue(withSeparators.contains("\\|"), "竖线必须转义");
        assertNotEquals(withSeparators, plain);
    }

    @Test
    @DisplayName("摘要为 64 位小写十六进制")
    void digestShape() {
        String digest = ChangeDigest.of(new ResourceChangeView.RoomUpdate(Map.of("name", "302")));
        assertEquals(64, digest.length());
        assertTrue(digest.matches("[0-9a-f]{64}"));
    }

    @Test
    @DisplayName("开放规则的摘要与书写顺序无关")
    void openingDigestIgnoresOrder() {
        ResourceChangeView.OpeningReplace one = new ResourceChangeView.OpeningReplace(
                new ResourceChangeView.OpeningInput(
                        List.of(new ResourceChangeView.HttpViewsWeekly(1, 480, 1320),
                                new ResourceChangeView.HttpViewsWeekly(2, 480, 1320)),
                        List.of()));
        ResourceChangeView.OpeningReplace two = new ResourceChangeView.OpeningReplace(
                new ResourceChangeView.OpeningInput(
                        List.of(new ResourceChangeView.HttpViewsWeekly(2, 480, 1320),
                                new ResourceChangeView.HttpViewsWeekly(1, 480, 1320)),
                        List.of()));

        assertEquals(ChangeDigest.of(one), ChangeDigest.of(two));
    }

    @Test
    @DisplayName("开放规则重复日期会被拒绝")
    void openingRejectsDuplicateDate() {
        ResourceChangeView.OpeningInput input = new ResourceChangeView.OpeningInput(
                List.of(),
                List.of(new ResourceChangeView.HttpViewsException(
                                java.time.LocalDate.of(2026, 10, 1), List.of()),
                        new ResourceChangeView.HttpViewsException(
                                java.time.LocalDate.of(2026, 10, 1), List.of())));

        assertThrows(IllegalArgumentException.class, input::toCalendar);
    }

    @Test
    @DisplayName("仅改名称不影响任何台账记录")
    void renameHasNoImpact() {
        assertInstanceOf(ImpactSubject.None.class,
                new ResourceChangeView.RoomUpdate(Map.of("name", "302")).toSubject(NINE));
    }

    @Test
    @DisplayName("enabled=false 映射成整间封锁；schoolWide 变化映射成归属变更")
    void roomPatchToSubject() {
        assertInstanceOf(ImpactSubject.WholeRoomBlocked.class,
                new ResourceChangeView.RoomUpdate(Map.of("enabled", false)).toSubject(NINE));
        assertInstanceOf(ImpactSubject.OwnershipChanged.class,
                new ResourceChangeView.RoomUpdate(Map.of("schoolWide", false)).toSubject(NINE));
    }

    @Test
    @DisplayName("整间停用的窗口无上界，不会退化成某个假日期")
    void wholeRoomBlockIsOpenEnded() {
        ImpactSubject.WholeRoomBlocked subject = (ImpactSubject.WholeRoomBlocked)
                new ResourceChangeView.RoomUpdate(Map.of("enabled", false)).toSubject(NINE);

        ImpactWindow window = subject.window();
        assertEquals(NINE, window.start());
        assertTrue(window.end() == null, "无期限停用不能有上界");
    }
}
