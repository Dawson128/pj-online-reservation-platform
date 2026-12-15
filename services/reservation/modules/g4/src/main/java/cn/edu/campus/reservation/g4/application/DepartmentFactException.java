package cn.edu.campus.reservation.g4.application;

public class DepartmentFactException extends RuntimeException {
    private final int status;
    public DepartmentFactException(int status) {
        super(status == 400 ? "院系不存在或已停用，不能新绑定" : "当前院系事实暂不可用");
        this.status = status;
    }
    public int status() { return status; }
}
