package cn.edu.campus.reservation.g4.api;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * 变更正文的规范摘要（SHA-256，64 位十六进制）。
 *
 * <p>作用：预览令牌绑定"操作者 + room.version + 正文摘要 + 受影响来源版本集合"，
 * 提交时在锁内重算，任何一项不一致就返回 {@code IMPACT_CHANGED}。
 * 因此摘要必须满足两条：
 * <ul>
 *   <li><b>同一份变更 → 同一个摘要</b>：所以 {@link ResourceChangeView#canonical()}
 *       按固定字段顺序输出、集合先排序、字符串做转义。</li>
 *   <li><b>不同变更 → 不同摘要</b>：所以分隔符要转义，不能让
 *       {@code name="a=1;b"} 与 {@code name="a", capacity=1} 拼出同一串。</li>
 * </ul>
 *
 * <p>用 SHA-256 而不是随手一个 {@code String.hashCode()}：后者只有 32 位且可被构造碰撞，
 * 两个不同变更撞同一摘要意味着预览令牌能被另一种变更复用。
 */
public final class ChangeDigest {

    private ChangeDigest() {
    }

    public static String of(ResourceChangeView change) {
        Objects.requireNonNull(change, "change 不能为空");
        return ofCanonical(change.canonical());
    }

    public static String ofCanonical(String canonical) {
        Objects.requireNonNull(canonical, "canonical 不能为空");
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException failure) {
            // SHA-256 是 JDK 必须提供的算法，走到这里说明运行环境被裁剪过
            throw new IllegalStateException("运行环境缺少 SHA-256", failure);
        }
    }
}
