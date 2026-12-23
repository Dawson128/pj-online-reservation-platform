package cn.edu.campus.maintenance.g3.domain;

import java.util.UUID;

/** A business refusal. Wire rendering is owned by the HTTP adapter. */
public final class WorkFailure extends RuntimeException {
    private final int status;
    private final String code;
    private final String field;
    private final String currentVersion;
    private final UUID operationId;
    public WorkFailure(int status, String code, String message) { this(status, code, message, null); }
    public WorkFailure(int status, String code, String message, String field) {
        this(status, code, message, field, null, null);
    }
    private WorkFailure(int status, String code, String message, String field, String currentVersion, UUID operationId) {
        super(message); this.status=status; this.code=code; this.field=field;
        this.currentVersion=currentVersion; this.operationId=operationId;
    }
    public WorkFailure withState(long current, UUID operation) {
        return new WorkFailure(status, code, getMessage(), field, Long.toString(current), operation);
    }
    public int status() { return status; }
    public String code() { return code; }
    public String field() { return field; }
    public String currentVersion() { return currentVersion; }
    public UUID operationId() { return operationId; }
    public static WorkFailure invalid(String field, String message) {
        return new WorkFailure(400, "VALIDATION_ERROR", message, field);
    }
    public static WorkFailure conflict(String message) { return new WorkFailure(409, "STATE_CONFLICT", message); }
    public static WorkFailure missing() { return new WorkFailure(404, "NOT_FOUND", "工单不存在或不可见"); }
    public static WorkFailure forbidden() { return new WorkFailure(403, "FORBIDDEN", "没有此操作权限"); }
    public static WorkFailure unavailable() { return new WorkFailure(503, "DEPENDENCY_UNAVAILABLE", "依赖暂不可用，请稍后重试"); }
}
