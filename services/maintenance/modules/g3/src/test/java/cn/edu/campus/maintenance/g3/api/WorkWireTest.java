package cn.edu.campus.maintenance.g3.api;

import cn.edu.campus.maintenance.g3.domain.WorkFailure;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class WorkWireTest {
    @Test void timestampsKeepShanghaiOffsetAndVersionsStayDecimalStrings() {
        assertEquals("2026-12-23T08:00:00.000+08:00", WorkWire.time(Instant.parse("2026-12-23T00:00:00Z")));
        assertEquals(9007199254740993L, WorkWire.version("9007199254740993"));
        for(Object value: new Object[]{1, "01", "0", "-1", "9223372036854775808"})
            assertEquals("VALIDATION_ERROR", assertThrows(WorkFailure.class, ()->WorkWire.version(value)).code());
    }
    @Test void closedBodiesRejectUnknownFieldsAndNonCanonicalIds() {
        WorkWire.fields(Map.of("expectedVersion","1","reason","合成"), "expectedVersion", "reason");
        assertThrows(WorkFailure.class, ()->WorkWire.fields(Map.of("expectedVersion","1","reason","合成","extra",true), "expectedVersion", "reason"));
        assertThrows(WorkFailure.class, ()->WorkWire.uuid("NOT-A-UUID", "roomId"));
        assertEquals(5, WorkWire.integer(5, "score", 1, 5));
        assertThrows(WorkFailure.class, ()->WorkWire.integer(0, "score", 1, 5));
        assertTrue(WorkWire.bool(true, "passed"));
        assertThrows(WorkFailure.class, ()->WorkWire.bool("true", "passed"));
    }
}
