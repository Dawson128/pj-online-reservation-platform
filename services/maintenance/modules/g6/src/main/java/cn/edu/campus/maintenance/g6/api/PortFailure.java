package cn.edu.campus.maintenance.g6.api;

/** Public failure type so the m3 aggregator can map G6 refusals without reading G6 internals. */
public final class PortFailure extends RuntimeException {
    private final int status;
    private final String code;
    public PortFailure(int status, String code, String message) {
        super(message); this.status=status; this.code=code;
    }
    public int status() { return status; }
    public String code() { return code; }
}
