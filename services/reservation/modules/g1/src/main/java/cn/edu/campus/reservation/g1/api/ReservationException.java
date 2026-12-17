package cn.edu.campus.reservation.g1.api;

public final class ReservationException extends RuntimeException {
    private java.util.List<?> fields=java.util.List.of(), conflicts=java.util.List.of();
    private String currentVersion;
    public static ReservationException stale(long version){
        var ex=new ReservationException(409,"VERSION_CONFLICT");
        ex.currentVersion=Long.toString(version);
        return ex;
    }
    public ReservationException field(String name){
        fields=java.util.List.of(java.util.Map.of("field",name,"reason",getMessage()));
        return this;
    }
    public ReservationException conflicts(java.util.List<?> values){conflicts=values;return this;}
    public java.util.List<?> fields(){return fields;}
    public java.util.List<?> conflicts(){return conflicts;}
    public String currentVersion(){return currentVersion;}
    private final int status;
    private final String code;
    private final Integer retryAfterSeconds;

    public ReservationException(int status, String code) { this(status, code, code); }
    public ReservationException(int status, String code, String message) { this(status, code, message, null); }

    public ReservationException(int status, String code, String message, Integer retryAfterSeconds) {
        super(message);
        this.status = status;
        this.code = code;
        this.retryAfterSeconds = retryAfterSeconds;
    }
    public int status() { return status; }
    public String code() { return code; }
    public Integer retryAfterSeconds() { return retryAfterSeconds; }
}
