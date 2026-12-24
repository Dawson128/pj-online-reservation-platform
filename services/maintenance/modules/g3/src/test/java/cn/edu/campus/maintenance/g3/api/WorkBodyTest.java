package cn.edu.campus.maintenance.g3.api;

import cn.edu.campus.maintenance.g3.domain.WorkFailure;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import static org.junit.jupiter.api.Assertions.*;

class WorkBodyTest {
    @Test void limitsBothDeclaredAndStreamedBodiesAndRequiresJson() {
        var request=new MockHttpServletRequest();
        request.setContentType("application/json;charset=UTF-8");
        request.setContent("{}".getBytes());
        assertArrayEquals("{}".getBytes(), WorkBody.read(request));
        request.setContent(new byte[65537]);
        assertEquals("VALIDATION_ERROR", assertThrows(WorkFailure.class, ()->WorkBody.read(request)).code());
        request.setContent("{}".getBytes());
        request.setContentType("text/plain");
        assertThrows(WorkFailure.class, ()->WorkBody.read(request));
        request.setContentType(null);
        assertThrows(WorkFailure.class, ()->WorkBody.read(request));
    }
}
