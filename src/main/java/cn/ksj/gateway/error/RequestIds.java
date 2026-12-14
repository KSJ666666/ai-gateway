package cn.ksj.gateway.error;

import java.util.UUID;

/** 请求 ID：由网关生成，放在响应头 X-Request-Id 和错误体里，便于对日志。不转发给供应商。 */
public final class RequestIds {

    public static final String HEADER = "X-Request-Id";
    public static final String ATTRIBUTE = "gateway.requestId";

    private RequestIds() {
    }

    public static String newId() {
        return UUID.randomUUID().toString().replace("-", "");
    }
}
