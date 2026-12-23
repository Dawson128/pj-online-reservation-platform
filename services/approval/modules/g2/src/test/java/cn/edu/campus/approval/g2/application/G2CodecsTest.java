package cn.edu.campus.approval.g2.application;

import cn.edu.campus.approval.g2.domain.ApprovalFailure;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class G2CodecsTest {
    private final G2Codecs codecs=new G2Codecs(JsonMapper.builder().build(),"isolated-g2-test-key-not-a-production-credential");
    @Test void requestWhitespaceAndObjectOrderDoNotCreateDifferentIntents() {
        var first=codecs.body("{\"a\":1,\"nested\":{\"z\":3,\"b\":2}}".getBytes(StandardCharsets.UTF_8));
        var second=codecs.body("{ \"nested\" : {\"b\":2,\"z\":3}, \"a\":1 }".getBytes(StandardCharsets.UTF_8));
        assertEquals(codecs.digest(first),codecs.digest(second));
    }
    @Test void changedPrivateBodyIsDetectedWithoutStoringItsPlaintextAsAnIntent() {
        var first=codecs.digest(Map.of("contact",Map.of("name","测试","value","private-example-a")));
        var second=codecs.digest(Map.of("contact",Map.of("name","测试","value","private-example-b")));
        assertEquals(64,first.length()); assertFalse(codecs.sameDigest(first,second));
        assertTrue(codecs.sameDigest(first,first)); assertFalse(first.contains("private-example"));
    }
    @Test void duplicateKeysAreRejectedAtAnyDepth() {
        for(String body:new String[]{"{\"roomId\":\"a\",\"roomId\":\"b\"}","{\"contact\":{\"name\":\"a\",\"name\":\"b\"}}"})
            assertEquals("VALIDATION_ERROR",assertThrows(ApprovalFailure.class,
                    ()->codecs.body(body.getBytes(StandardCharsets.UTF_8))).code());
    }
    @Test void missingOversizedAndNonObjectBodiesAreRejected() {
        for(byte[] body:new byte[][]{new byte[0],new byte[65537],"[]".getBytes(StandardCharsets.UTF_8),"null".getBytes(StandardCharsets.UTF_8),"{} {}".getBytes(StandardCharsets.UTF_8)})
            assertThrows(ApprovalFailure.class,()->codecs.body(body));
    }
    @Test void startupRefusesAnAbsentOrWeakIdempotencyKey() {
        assertThrows(IllegalStateException.class,()->new G2Codecs(JsonMapper.builder().build(),(String)null));
        assertThrows(IllegalStateException.class,()->new G2Codecs(JsonMapper.builder().build(),"short"));
    }
}
