package cn.edu.campus.approval.g2.api;

import cn.edu.campus.approval.g2.domain.ApprovalFailure;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;

/** Called only after the G5 session/service and CSRF filters have accepted the request. */
final class ApprovalBody {
    private ApprovalBody() { }
    static byte[] read(HttpServletRequest request) {
        try {
            var type=MediaType.parseMediaType(request.getContentType());
            if(!"application".equalsIgnoreCase(type.getType())||!"json".equalsIgnoreCase(type.getSubtype()))
                throw ApprovalFailure.invalid("Content-Type","须使用application/json");
            if(request.getContentLengthLong()>65536)throw ApprovalFailure.invalid("body","请求正文不得超过65536字节");
            byte[] bytes=request.getInputStream().readNBytes(65537);
            if(bytes.length==0||bytes.length>65536)throw ApprovalFailure.invalid("body","请求正文须为1—65536字节");
            return bytes;
        }catch(ApprovalFailure failure){throw failure;}
        catch(java.io.IOException|IllegalArgumentException invalid){throw ApprovalFailure.invalid("body","JSON请求正文或Content-Type无效");}
    }
}
