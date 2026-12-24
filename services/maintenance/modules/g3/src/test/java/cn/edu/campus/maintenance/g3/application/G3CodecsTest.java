package cn.edu.campus.maintenance.g3.application;

import cn.edu.campus.maintenance.g3.domain.WorkFailure;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class G3CodecsTest {
    private final G3Codecs codecs=new G3Codecs(JsonMapper.builder().build(), "isolated-g3-test-key-not-a-production-credential");
    @Test void requestWhitespaceAndObjectOrderDoNotCreateDifferentIntents() {
        var first=codecs.body("{\"a\":1,\"nested\":{\"z\":3,\"b\":2}}".getBytes(StandardCharsets.UTF_8));
        var second=codecs.body("{ \"nested\" : {\"b\":2,\"z\":3}, \"a\":1 }".getBytes(StandardCharsets.UTF_8));
        assertEquals(codecs.digest(first), codecs.digest(second));
    }
    @Test void changedPrivateBodyIsDetectedWithoutStoringItsPlaintextAsAnIntent() {
        var first=codecs.digest(Map.of("contact", Map.of("name","测试","value","private-example-a")));
        var second=codecs.digest(Map.of("contact", Map.of("name","测试","value","private-example-b")));
        assertEquals(64, first.length());
        assertFalse(codecs.sameDigest(first, second));
        assertTrue(codecs.sameDigest(first, first));
        assertFalse(first.contains("private-example"));
    }
    @Test void duplicateKeysAreRejectedAtAnyDepth() {
        for(String body: new String[]{"{\"roomId\":\"a\",\"roomId\":\"b\"}", "{\"contact\":{\"name\":\"a\",\"name\":\"b\"}}"})
            assertEquals("VALIDATION_ERROR", assertThrows(WorkFailure.class,
                    ()->codecs.body(body.getBytes(StandardCharsets.UTF_8))).code());
    }
}
