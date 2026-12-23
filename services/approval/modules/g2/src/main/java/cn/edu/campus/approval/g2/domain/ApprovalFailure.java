package cn.edu.campus.approval.g2.domain;

/** A business refusal. Wire rendering is owned by the HTTP adapter. */
public final class ApprovalFailure extends RuntimeException {
    private final int status;
    private final String code;
    private final String field;
    private final String currentVersion;
    private final java.util.UUID operationId;
    public ApprovalFailure(int status, String code, String message) { this(status, code, message, null); }
    public ApprovalFailure(int status, String code, String message, String field) {
        this(status,code,message,field,null,null);
    }
    private ApprovalFailure(int status,String code,String message,String field,String currentVersion,java.util.UUID operationId){super(message);this.status=status;this.code=code;this.field=field;this.currentVersion=currentVersion;this.operationId=operationId;}
    public ApprovalFailure withState(long current,java.util.UUID operation){return new ApprovalFailure(status,code,getMessage(),field,Long.toString(current),operation);}
    public int status() { return status; }
    public String code() { return code; }
    public String field() { return field; }
    public String currentVersion(){return currentVersion;}
    public java.util.UUID operationId(){return operationId;}
    public static ApprovalFailure invalid(String field, String message) {
        return new ApprovalFailure(400,"VALIDATION_ERROR",message,field);
    }
    public static ApprovalFailure conflict(String message) { return new ApprovalFailure(409,"STATE_CONFLICT",message); }
}
