package cn.edu.campus.reservation.g4.application;

import java.util.UUID;

/**
 * 预览不存在、已过期，或不属于当前操作者。
 *
 * <p>三种情况共用同一个异常，入口统一映射 <b>404</b>。这是刻意的：
 * 若"过期"返回 410、"不属于你"返回 403，就等于向调用方确认
 * "这个令牌确实存在过"——令牌本身是凭证，不该泄露存在性。
 */
public class PreviewNotFoundException extends RuntimeException {

    private final UUID previewId;

    public PreviewNotFoundException(UUID previewId) {
        super("预览不可用：previewId=" + previewId);
        this.previewId = previewId;
    }

    public UUID previewId() {
        return previewId;
    }
}
