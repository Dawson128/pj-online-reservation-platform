package cn.edu.campus.approval.g2.domain;
import cn.edu.campus.approval.g2.api.ApprovalWire;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import static org.junit.jupiter.api.Assertions.*;
class ApprovalWireTest {
    @Test void wholeHoursRemainRfc3339WithSecondsMillisecondsAndShanghaiOffset(){assertEquals("2026-12-24T10:00:00.000+08:00",ApprovalWire.time(Instant.parse("2026-12-24T02:00:00Z")));}
    @Test void equivalentOffsetsNormalizeButMissingSecondsAreRejected(){assertEquals(ApprovalWire.instant("2026-12-24T02:00:00Z","start"),ApprovalWire.instant("2026-12-24T10:00:00+08:00","start"));assertThrows(ApprovalFailure.class,()->ApprovalWire.instant("2026-12-24T10:00+08:00","start"));}
    @Test void versionsMustNotBeNumericJsonOrOverflowLong(){assertEquals(9007199254740993L,ApprovalWire.version("9007199254740993"));for(Object value:new Object[]{1,"01","0","-1","9223372036854775808"})assertThrows(ApprovalFailure.class,()->ApprovalWire.version(value));}
}
