package cn.edu.campus.approval;

import cn.edu.campus.approval.g5.api.IdentityException;
import cn.edu.campus.approval.g5.domain.ConfigurationRules;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class ReservationConfigurationTest {
    private final ConfigurationRules rules = new ConfigurationRules(new JsonMapper());

    private Map<String, Object> values(int hours, int days) {
        return new TreeMap<>(Map.of("reservationMaxHours", hours, "reservationAdvanceDays", days,
                "applicationAdvanceDays", 14, "scanIntervalSeconds", 10, "notificationRetryLimit", 5));
    }

    @Test
    void g1Config01AllAllowedPairsSurviveComposition() {
        for (int hours = 1; hours <= 8; hours++) {
            for (int days = 1; days <= 7; days++) {
                var input = values(hours, days);
                assertEquals(input, rules.validate(input));
            }
        }
    }

    @ParameterizedTest(name = "G1-CONFIG-02-{0}")
    @ValueSource(strings = {"reservationMaxHours", "reservationAdvanceDays"})
    void g1Config02RejectOutOfBoundsAndMissingFields(String field) {
        for (Object invalid : new Object[]{0, field.equals("reservationMaxHours") ? 9 : 8, 1.5, "1", true, null}) {
            var input = values(4, 7);
            input.put(field, invalid);
            var error = assertThrows(IdentityException.class, () -> rules.validate(input));
            assertEquals(400, error.status());
            assertEquals("VALIDATION_ERROR", error.code());
            assertEquals("values." + field, error.field());
        }
        var missing = values(4, 7);
        missing.remove(field);
        assertEquals(400, assertThrows(IdentityException.class, () -> rules.validate(missing)).status());
    }

    @ParameterizedTest(name = "G1-CONFIG-03-{0}")
    @ValueSource(strings = {"earlyMinutes", "lateMinutes", "reminderMinutes"})
    void g1Config03FixedCheckInAndReminderRulesCannotBeConfigured(String field) {
        var input = values(4, 7);
        input.put(field, 10);
        assertEquals(400, assertThrows(IdentityException.class, () -> rules.validate(input)).status());
    }

    @Test
    void g1Config04OwnerFragmentOverridesLegacyBaselineAndDriftFailsBuild(@TempDir Path temp) throws Exception {
        var source = Path.of("../../contracts/config");
        var g5 = Files.createDirectories(temp.resolve("g5"));
        var owner = Files.createDirectories(temp.resolve("g1")).resolve("config-values.schema.json");
        Files.copy(source.resolve("g2/config-values.schema.json"),Files.createDirectories(temp.resolve("g2")).resolve("config-values.schema.json"));
        Files.createDirectories(g5.resolve("baseline"));
        for (String name : new String[]{"config-values.schema.json", "baseline/g1.schema.json",
                "baseline/g2.schema.json", "baseline/g6.schema.json"}) {
            Files.copy(source.resolve("g5").resolve(name), g5.resolve(name));
        }
        var legacy = g5.resolve("baseline/g1.schema.json");
        var schema = Files.readString(source.resolve("g1/config-values.schema.json"));
        var output = temp.resolve("result.json");
        var args = new String[]{g5.toString(), "../../需求与技术文档/技术文档v2.md", output.toString()};

        Files.writeString(owner, schema.replace("\"maximum\": 8", "\"maximum\": 9"));
        assertThrows(IllegalStateException.class, () -> ConfigurationRules.main(args));
        assertFalse(Files.exists(output));

        Files.writeString(owner, schema);
        Files.delete(legacy);
        ConfigurationRules.main(args);
        assertTrue(Files.isRegularFile(output));
    }

    @Test
    void g2OwnerFragmentIsRequiredAndMayNotExceedReviewedAdvanceWindow(@TempDir Path temp)throws Exception {
        var source=Path.of("../../contracts/config");var g5=Files.createDirectories(temp.resolve("g5"));
        Files.createDirectories(g5.resolve("baseline"));
        for(String name:new String[]{"config-values.schema.json","baseline/g1.schema.json","baseline/g2.schema.json","baseline/g6.schema.json"})Files.copy(source.resolve("g5").resolve(name),g5.resolve(name));
        Files.copy(source.resolve("g1/config-values.schema.json"),Files.createDirectories(temp.resolve("g1")).resolve("config-values.schema.json"));
        var output=temp.resolve("result.json");String[] args={g5.toString(),"../../需求与技术文档/技术文档v2.md",output.toString()};
        assertThrows(java.io.IOException.class,()->ConfigurationRules.main(args));
        var owner=Files.createDirectories(temp.resolve("g2")).resolve("config-values.schema.json");String schema=Files.readString(source.resolve("g2/config-values.schema.json"));
        Files.writeString(owner,schema.replace("\"maximum\": 14","\"maximum\": 15"));
        assertThrows(IllegalStateException.class,()->ConfigurationRules.main(args));assertFalse(Files.exists(output));
        Files.writeString(owner,schema);Files.delete(g5.resolve("baseline/g2.schema.json"));ConfigurationRules.main(args);assertTrue(Files.isRegularFile(output));
    }
}
