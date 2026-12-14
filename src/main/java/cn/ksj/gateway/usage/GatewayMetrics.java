package cn.ksj.gateway.usage;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

/**
 * 网关自己的三类指标，全部在 /actuator/prometheus 暴露。
 *
 * <ul>
 *   <li>{@code gateway_requests_total{endpoint, provider, model, status}} —— 请求数，按接口、实际命中的供应商、虚拟模型、结果计数；
 *       压测时用它把 429 / 502 / 成功拆开看</li>
 *   <li>{@code gateway_first_token_seconds{provider}} —— 流式首字延迟直方图，JMeter 看不到网关侧的这个数</li>
 *   <li>{@code gateway_usage_dropped_total} —— 用量队列满而丢弃的记录数，大于 0 说明落库跟不上</li>
 * </ul>
 * 指标在 {@link UsageRecorder#record} 里打点：一条请求只经过那里一次，不会重复计数。
 */
@Component
public class GatewayMetrics {

    private final MeterRegistry registry;

    public GatewayMetrics(MeterRegistry registry) {
        this.registry = registry;
        // 启动时就注册，值为 0：Prometheus 里"从没出现过"和"一直是 0"是两回事，告警规则按名字匹配时前者会漏掉
        Counter.builder("gateway.usage.dropped")
                .description("Usage records dropped because the in-memory queue was full")
                .register(registry);
    }

    void requestCompleted(UsageRecord record) {
        Counter.builder("gateway.requests")
                .description("Requests processed by the gateway")
                .tag("endpoint", record.endpoint())
                .tag("provider", record.provider())
                .tag("model", record.virtualModel())
                .tag("status", record.status())
                .register(registry)
                .increment();
        if (record.firstTokenMs() != null) {
            Timer.builder("gateway.first_token")
                    .description("Time to the first streamed data chunk")
                    .tag("provider", record.provider())
                    .register(registry)
                    .record(record.firstTokenMs(), java.util.concurrent.TimeUnit.MILLISECONDS);
        }
    }

    void usageDropped() {
        Counter.builder("gateway.usage.dropped")
                .description("Usage records dropped because the in-memory queue was full")
                .register(registry)
                .increment();
    }
}
