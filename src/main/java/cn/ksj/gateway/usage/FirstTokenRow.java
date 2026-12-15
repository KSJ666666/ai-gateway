package cn.ksj.gateway.usage;

import java.time.LocalDate;

/**
 * P95 计算用的一行原始首字延迟样本：WHERE 命中且 first_token_ms 非空的记录。
 * 五个维度列总是全部查出，由 {@link MyBatisUsageStore} 按查询实际分组的维度拼分组键。
 */
public record FirstTokenRow(LocalDate day, String apiKeyName, String virtualModel, String provider,
                            String endpoint, Integer firstTokenMs) {
}
