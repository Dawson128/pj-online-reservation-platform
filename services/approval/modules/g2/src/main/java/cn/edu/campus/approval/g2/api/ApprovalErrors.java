package cn.edu.campus.approval.g2.api;

import cn.edu.campus.approval.g2.domain.ApprovalFailure;
import cn.edu.campus.approval.g5.api.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestControllerAdvice(basePackages="cn.edu.campus.approval.g2.api") @G2Enabled
public class ApprovalErrors {
    private final cn.edu.campus.approval.g2.application.ApprovalRejectionAudit audits;
    public ApprovalErrors(cn.edu.campus.approval.g2.application.ApprovalRejectionAudit audits){this.audits=audits;}
    @ExceptionHandler(ApprovalFailure.class) ResponseEntity<?> business(ApprovalFailure failure,HttpServletRequest request){
        try{audits.record(request,failure);}catch(RuntimeException unavailable){return render(new ApprovalFailure(503,"DEPENDENCY_UNAVAILABLE","无法完整记录本次处理结果，请使用原请求核验后重试"),request);}
        return render(failure,request);
    }
    private ResponseEntity<?> render(ApprovalFailure failure,HttpServletRequest request){
        var fields=failure.field()==null?List.<AuthResponses.Field>of():List.of(new AuthResponses.Field(failure.field(),failure.getMessage()));
        return ResponseEntity.status(failure.status()).body(new AuthResponses.Error(failure.code(),failure.getMessage(),AuthFilter.trace(request),new AuthResponses.Details(fields,List.of(),failure.currentVersion(),failure.operationId(),null)));
    }
    @ExceptionHandler(IdentityException.class) ResponseEntity<?> identity(IdentityException failure,HttpServletRequest request){
        try{audits.record(request,new ApprovalFailure(failure.status(),failure.code(),failure.getMessage(),failure.field()));}catch(RuntimeException unavailable){return render(new ApprovalFailure(503,"DEPENDENCY_UNAVAILABLE","无法完整记录本次处理结果，请使用原请求核验后重试"),request);}
        return ResponseEntity.status(failure.status()).body(AuthResponses.error(failure,AuthFilter.trace(request)));
    }
    @ExceptionHandler({org.springframework.dao.DataAccessException.class,org.springframework.transaction.TransactionException.class}) ResponseEntity<?> database(HttpServletRequest request){return render(new ApprovalFailure(503,"DEPENDENCY_UNAVAILABLE","审批数据暂不可用，请使用原幂等键查询或重试"),request);}
    @ExceptionHandler({org.springframework.http.converter.HttpMessageNotReadableException.class,org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class}) ResponseEntity<?> malformed(HttpServletRequest request){return business(ApprovalFailure.invalid("body","请求格式无效"),request);}
}
