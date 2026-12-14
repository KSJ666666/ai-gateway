package cn.ksj.gateway.auth;

import java.time.Instant;
import java.util.Objects;

/**
 * 一个调用方 Key 的元数据。明文 Key 不保存在任何地方，Redis 和 MySQL 里只有它的 SHA-256 摘要。
 *
 */
public final class ApiKeyRecord {
    private final String name;
    private final double qps;
    private final String digest;
    private final boolean enabled;
    private final Instant createdAt;

    /**
     * @param digest  明文 Key 的 SHA-256 十六进制摘要，用作 Redis 键的一部分
     * @param enabled false 表示已停用：鉴权时视为无效 Key（401），但记录保留，可以重新启用
     */
    public ApiKeyRecord(String name, double qps, String digest, boolean enabled, Instant createdAt) {
        this.name = name;
        this.qps = qps;
        this.digest = digest;
        this.enabled = enabled;
        this.createdAt = createdAt;
    }

    public ApiKeyRecord(String name, double qps, String digest, Instant createdAt) {
        this(name, qps, digest, true, createdAt);
    }

    public String name() {
        return name;
    }

    public double qps() {
        return qps;
    }

    public String digest() {
        return digest;
    }

    public boolean enabled() {
        return enabled;
    }

    public Instant createdAt() {
        return createdAt;
    }

    @Override
    public boolean equals(Object obj) {
        if (obj == this) return true;
        if (obj == null || obj.getClass() != this.getClass()) return false;
        var that = (ApiKeyRecord) obj;
        return Objects.equals(this.name, that.name) &&
                Double.doubleToLongBits(this.qps) == Double.doubleToLongBits(that.qps) &&
                Objects.equals(this.digest, that.digest) &&
                this.enabled == that.enabled &&
                Objects.equals(this.createdAt, that.createdAt);
    }

    @Override
    public int hashCode() {
        return Objects.hash(name, qps, digest, enabled, createdAt);
    }

    @Override
    public String toString() {
        return "ApiKeyRecord[" +
                "name=" + name + ", " +
                "qps=" + qps + ", " +
                "digest=" + digest + ", " +
                "enabled=" + enabled + ", " +
                "createdAt=" + createdAt + ']';
    }

}
