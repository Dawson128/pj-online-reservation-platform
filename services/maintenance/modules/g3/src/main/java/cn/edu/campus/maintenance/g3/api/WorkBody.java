package cn.edu.campus.maintenance.g3.api;

import cn.edu.campus.maintenance.g3.domain.WorkFailure;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;

final class WorkBody {
    private WorkBody() {}
    static byte[] read(HttpServletRequest request) {
        try {
            var type=MediaType.parseMediaType(request.getContentType());
            if(!"application".equalsIgnoreCase(type.getType())||!"json".equalsIgnoreCase(type.getSubtype()))
                throw WorkFailure.invalid("Content-Type","须使用application/json");
            if(request.getContentLengthLong()>65536) throw WorkFailure.invalid("body","请求正文不得超过65536字节");
            byte[] bytes=request.getInputStream().readNBytes(65537);
            if(bytes.length==0||bytes.length>65536) throw WorkFailure.invalid("body","请求正文须为1—65536字节");
            return bytes;
        } catch(WorkFailure failure) { throw failure; }
        catch(java.io.IOException|IllegalArgumentException invalid) { throw WorkFailure.invalid("body","JSON请求正文或Content-Type无效"); }
    }
}
