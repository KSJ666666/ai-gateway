package cn.ksj.gateway.usage;

import java.time.Instant;

/**
 * 一条用量明细。一条请求无论成功、失败还是被调用方取消，都只对应一行。
 *
 * @param endpoint 调用的网关接口类型：chat（/v1/chat/completions）或 embeddings（/v1/embeddings）
 */
public record UsageRecord(
        String requestId,
        String apiKeyName,
        String virtualModel,
        String provider,
        String upstreamModel,
        String endpoint,
        boolean stream,
        String status,
        int httpStatus,
        int promptTokens,
        int completionTokens,
        int totalTokens,
        String usageSource,
        Integer firstTokenMs,
        long durationMs,
        String errorCode,
        Instant createdAt) {

    public static final String STATUS_SUCCESS = "success";
    public static final String STATUS_FAILED = "failed";
    public static final String STATUS_CANCELLED = "cancelled";

    public static final String ENDPOINT_CHAT = "chat";
    public static final String ENDPOINT_EMBEDDINGS = "embeddings";
}
