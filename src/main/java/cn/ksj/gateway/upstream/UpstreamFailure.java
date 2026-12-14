package cn.ksj.gateway.upstream;

import cn.ksj.gateway.error.GatewayException;

/**
 * 一次上游失败的记录，用于日志、用量统计和最终错误响应。
 *
 * @param retryAfterSeconds 供应商 429 时返回的 Retry-After（可能为空）
 * @param upstreamMessage   供应商错误体里的 message（可能为空）
 */
public record UpstreamFailure(FailureKind kind, int httpStatus, String retryAfterSeconds, String upstreamMessage) {

    public UpstreamFailure {
        if (upstreamMessage != null && upstreamMessage.length() > 300) {
            upstreamMessage = upstreamMessage.substring(0, 300);
        }
    }

    public static UpstreamFailure fromStatus(int status, String retryAfterSeconds, String upstreamMessage) {
        return new UpstreamFailure(FailureKind.fromStatus(status), status, retryAfterSeconds, upstreamMessage);
    }

    public static UpstreamFailure io(String message) {
        return new UpstreamFailure(FailureKind.IO, 0, null, message);
    }

    public static UpstreamFailure connect(String message) {
        return new UpstreamFailure(FailureKind.CONNECT, 0, null, message);
    }

    public static UpstreamFailure timeout(String message) {
        return new UpstreamFailure(FailureKind.TIMEOUT, 0, null, message);
    }

    public static UpstreamFailure skipped() {
        return new UpstreamFailure(FailureKind.IO, 0, null, "circuit breaker open");
    }

    /** 所有候选都失败后，转换成对调用方的错误响应。 */
    public GatewayException toGatewayException() {
        return switch (kind) {
            case RATE_LIMITED -> GatewayException.upstreamRateLimited(retryAfterSeconds);
            case TIMEOUT -> GatewayException.upstreamTimeout();
            default -> GatewayException.upstreamUnavailable(describe());
        };
    }

    /** 上游 4xx（非 429）：用上游的状态码和 message 原样返回。 */
    public GatewayException toPassthrough() {
        return GatewayException.passthrough(httpStatus, upstreamMessage);
    }

    public String describe() {
        return kind.name().toLowerCase() + (httpStatus > 0 ? " (http " + httpStatus + ")" : "")
                + (upstreamMessage == null ? "" : ": " + upstreamMessage);
    }

    public String errorCode() {
        return kind.name();
    }
}
