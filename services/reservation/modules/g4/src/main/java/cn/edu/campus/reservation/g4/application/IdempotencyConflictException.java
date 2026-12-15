package cn.edu.campus.reservation.g4.application;

public class IdempotencyConflictException extends RuntimeException {
    public IdempotencyConflictException() { super("同一幂等键不能用于不同请求正文"); }
}
