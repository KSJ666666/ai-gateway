package cn.ksj.gateway.upstream;

/**
 * 上游调用失败的分类。决定"要不要换下一家"以及"返回给调用方什么状态码"。
 */
public enum FailureKind {
    /** TCP 连接建立失败或超时（供应商宕机、网络不通）。可转移。 */
    CONNECT,
    /** 首字超时或流被看门狗中断。可转移。 */
    TIMEOUT,
    /** 供应商返回 429：它在限流，重试只会加重它的负担。可转移，但对同一供应商不重试。 */
    RATE_LIMITED,
    /** 供应商返回 5xx。可转移。 */
    SERVER_ERROR,
    /** 供应商返回 4xx（非 429）：请求本身有问题，换供应商也没用。不转移，原样透传。 */
    CLIENT_ERROR,
    /** 读响应时连接被中断等无法归类的 IO 错误。可转移（仅限首字之前）。 */
    IO;

    /** 是否应该尝试下一候选供应商。 */
    public boolean failoverable() {
        return this != CLIENT_ERROR;
    }

    public static FailureKind fromStatus(int status) {
        if (status == 429) {
            return RATE_LIMITED;
        }
        if (status >= 500) {
            return SERVER_ERROR;
        }
        if (status >= 400) {
            return CLIENT_ERROR;
        }
        return IO;
    }
}
