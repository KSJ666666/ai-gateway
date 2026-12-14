package cn.ksj.gateway.usage;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.time.LocalDate;

/**
 * 聚合后的一行用量。
 * 字段序列化为 snake_case：与 usage_record 表、OpenAI usage 对象同名，报表可以直接和账单、日志对照。
 *
 * <p>没有参与分组的维度为 null（例如 groupBy=model 时，api_key_name / provider 都为 null）。
 *
 * @param cancelledRequests 调用方在响应结束前断开的请求数
 * @param p95FirstTokenMs   首字延迟的 P95（最近秩法）；这组里没有任何流式成功记录时为 null
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record UsageAggregate(
        LocalDate day,
        String apiKeyName,
        String virtualModel,
        String provider,
        String endpoint,
        long requests,
        long successRequests,
        long cancelledRequests,
        long promptTokens,
        long completionTokens,
        long totalTokens,
        Double avgFirstTokenMs,
        Double p95FirstTokenMs) {

    /** 最近秩法 P95：排序后取第 ceil(0.95 × n) 个（从 1 数起）。 */
    static Double p95(int[] sortedValues) {
        if (sortedValues == null || sortedValues.length == 0) {
            return null;
        }
        int rank = (int) Math.ceil(0.95 * sortedValues.length);
        return (double) sortedValues[Math.min(sortedValues.length, Math.max(1, rank)) - 1];
    }
}
