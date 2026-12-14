package cn.ksj.gateway.error;

import java.util.Map;

/**
 * 网关对外错误。响应体沿用 OpenAI 的 error 结构，调用方不用为网关单独写一套错误解析。
 *
 * <pre>
 * {"error":{"message":"...","type":"...","code":"...","param":null,"request_id":"..."}}
 * </pre>
 */
public final class GatewayException extends RuntimeException {

    private final int status;
    private final String type;
    private final String code;
    private final Map<String, String> headers;

    private GatewayException(int status, String type, String code, String message, Map<String, String> headers) {
        super(message);
        this.status = status;
        this.type = type;
        this.code = code;
        this.headers = headers;
    }

    /** 400：请求体不合法（缺 model、messages 为空、不是 JSON 等）。 */
    public static GatewayException badRequest(String message) {
        return new GatewayException(400, "invalid_request_error", "invalid_request", message, Map.of());
    }

    /** 401：没带 Key 或 Key 不是网关签发的。 */
    public static GatewayException unauthorized(String message) {
        return new GatewayException(401, "authentication_error", "invalid_api_key", message, Map.of());
    }

    /** 403：管理接口口令错误。 */
    public static GatewayException forbidden(String message) {
        return new GatewayException(403, "permission_error", "invalid_admin_token", message, Map.of());
    }

    /** 404：虚拟模型名没有配置路由。 */
    public static GatewayException modelNotFound(String model) {
        return new GatewayException(404, "invalid_request_error", "model_not_found",
                "The model '" + model + "' does not exist on this gateway.", Map.of());
    }

    /** 429：调用方超过自己的 QPS 限制。 */
    public static GatewayException rateLimited(double qps) {
        return new GatewayException(429, "rate_limit_error", "rate_limit_exceeded",
                "Rate limit reached for this API key (" + qps + " requests per second).",
                Map.of("Retry-After", "1"));
    }

    /** 429：所有候选供应商都返回了限流。 */
    public static GatewayException upstreamRateLimited(String retryAfterSeconds) {
        return new GatewayException(429, "rate_limit_error", "upstream_rate_limited",
                "All upstream providers are rate limiting requests.",
                Map.of("Retry-After", retryAfterSeconds == null ? "1" : retryAfterSeconds));
    }

    /** 502：所有候选供应商都不可用（连接失败、5xx、首字超时）。 */
    public static GatewayException upstreamUnavailable(String detail) {
        return new GatewayException(502, "api_error", "upstream_unavailable",
                "No upstream provider could serve the request: " + detail, Map.of());
    }

    /** 504：非流式请求等不到完整响应。 */
    public static GatewayException upstreamTimeout() {
        return new GatewayException(504, "api_error", "upstream_timeout",
                "Upstream provider did not respond in time.", Map.of());
    }

    /** 503：中继线程池已满，网关主动拒绝而不是把请求排队排到超时。 */
    public static GatewayException gatewayBusy() {
        return new GatewayException(503, "api_error", "gateway_busy",
                "Gateway is at capacity, please retry shortly.", Map.of("Retry-After", "1"));
    }

    /** 上游返回了 4xx（非 429）：这是请求本身的问题，换供应商也没用，原样透传。 */
    public static GatewayException passthrough(int status, String providerMessage) {
        return new GatewayException(status, "invalid_request_error", "upstream_rejected",
                providerMessage == null ? "Upstream provider rejected the request." : providerMessage, Map.of());
    }

    public int getStatus() { return status; }
    public String getType() { return type; }
    public String getCode() { return code; }
    public Map<String, String> getHeaders() { return headers; }
}
