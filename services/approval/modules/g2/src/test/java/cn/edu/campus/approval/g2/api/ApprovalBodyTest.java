package cn.edu.campus.approval.g2.api;

import cn.edu.campus.approval.g2.domain.ApprovalFailure;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import static org.junit.jupiter.api.Assertions.*;

class ApprovalBodyTest {
    @Test void limitsBothDeclaredAndStreamedBodiesAndRequiresJson() {
        var r=new MockHttpServletRequest();r.setContentType("application/json;charset=UTF-8");r.setContent("{}".getBytes());
        assertArrayEquals("{}".getBytes(),ApprovalBody.read(r));
        r.setContent(new byte[65537]);assertThrows(ApprovalFailure.class,()->ApprovalBody.read(r));
        r.setContent("{}".getBytes());r.setContentType("text/plain");assertThrows(ApprovalFailure.class,()->ApprovalBody.read(r));
        r.setContentType(null);assertThrows(ApprovalFailure.class,()->ApprovalBody.read(r));
    }
}
