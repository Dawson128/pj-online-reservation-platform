package cn.edu.campus.maintenance.g3.application;

import cn.edu.campus.maintenance.g3.domain.WorkFailure;
import cn.edu.campus.maintenance.g3.domain.WorkOrder;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class WorkRecoveryTest {
    @Test void recoveryOnlyRequeuesBlockedOrRetryWaitAndNeverSucceededOrRunning() {
        for(String status: Set.of("SUCCEEDED","RUNNING","PENDING"))
            assertEquals("STATE_CONFLICT", assertThrows(WorkFailure.class, ()->WorkOperations.requireRecoverable(status)).code());
        assertDoesNotThrow(()->WorkOperations.requireRecoverable("BLOCKED"));
        assertDoesNotThrow(()->WorkOperations.requireRecoverable("RETRY_WAIT"));
    }
    @Test void g5ShanghaiOffsetTimestampsAreAcceptedAndUnknownClaimsStayUnverified() {
        assertEquals("2026-12-23T00:00:00Z", WorkAccess.parse("2026-12-23T08:00:00.000+08:00").toString());
        assertThrows(WorkFailure.class, ()->WorkAccess.parse("not-a-time"));
        var resources=new WorkResources(new G3Codecs(JsonMapper.builder().build(), "isolated-g3-test-key-not-a-production-credential"),
                new org.springframework.mock.env.MockEnvironment());
        var unknown=resources.fact(JsonMapper.builder().build().createObjectNode().put("state","ABSENT"), false);
        assertFalse(unknown.verified());
        assertEquals(WorkOrder.ClaimState.ABSENT, unknown.state());
        var active=resources.fact(JsonMapper.builder().build().readTree("""
                {"state":"ACTIVE","claimId":"00000000-0000-4000-8000-000000000001",
                 "effectiveAt":"2026-12-23T08:00:00.000+08:00","resultVersion":"2"}
                """), true);
        assertTrue(active.verified());
        assertEquals(WorkOrder.ClaimState.ACTIVE, active.state());
        assertEquals("2026-12-23T00:00:00Z", active.effectiveAt().toString());
    }
}
