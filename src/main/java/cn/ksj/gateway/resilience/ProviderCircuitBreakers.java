package cn.ksj.gateway.resilience;

import cn.ksj.gateway.config.GatewayProperties;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * 每个供应商一个熔断器（Resilience4j，基于调用次数的滑动窗口）。
 *
 * <p>状态流转：CLOSED →（窗口内调用数 ≥ minCalls 且失败率 ≥ 阈值）OPEN →（等待 waitInOpenMs）HALF_OPEN
 * →（permittedInHalfOpen 次试探中失败则 OPEN，成功则 CLOSED）。
 *
 * <p>这里只把"首字之前"的失败算作供应商失败（连接失败、首字超时、5xx、429）。
 * 流式响应中途断开不改变熔断器状态：连接本身是通的，多半是单次请求的问题。
 *
 * <p>超时和重试没有用 Resilience4j 的 TimeLimiter / Retry：
 * 超时放在 HTTP 客户端和流式看门狗里，重试改为"切换到下一候选供应商"——对同一家供应商重试只会放大它的压力。
 */
@Component
public class ProviderCircuitBreakers {

    private final CircuitBreakerRegistry registry;

    public ProviderCircuitBreakers(GatewayProperties properties) {
        GatewayProperties.CircuitBreakerSettings s = properties.getCircuitBreaker();
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(s.getSlidingWindowSize())
                .minimumNumberOfCalls(s.getMinCalls())
                .failureRateThreshold(s.getFailureRateThreshold())
                .waitDurationInOpenState(Duration.ofMillis(s.getWaitInOpenMs()))
                .permittedNumberOfCallsInHalfOpenState(s.getPermittedInHalfOpen())
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                .build();
        this.registry = CircuitBreakerRegistry.of(config);
    }

    private CircuitBreaker of(String providerId) {
        return registry.circuitBreaker(providerId);
    }

    /** 尝试获得一次调用许可：熔断打开时返回 false，路由直接跳过该供应商。 */
    public boolean tryAcquire(String providerId) {
        return of(providerId).tryAcquirePermission();
    }

    public void onSuccess(String providerId, long durationMs) {
        of(providerId).onSuccess(durationMs, TimeUnit.MILLISECONDS);
    }

    public void onFailure(String providerId, long durationMs, Throwable cause) {
        of(providerId).onError(durationMs, TimeUnit.MILLISECONDS, cause);
    }

    public String state(String providerId) {
        return of(providerId).getState().name();
    }

    /** 管理接口用的快照：状态、失败率、窗口内调用数。 */
    public Snapshot snapshot(String providerId) {
        CircuitBreaker cb = of(providerId);
        CircuitBreaker.Metrics m = cb.getMetrics();
        return new Snapshot(providerId, cb.getState().name(), m.getFailureRate(), m.getNumberOfBufferedCalls(),
                m.getNumberOfFailedCalls(), m.getNumberOfNotPermittedCalls());
    }

    /** 手动关闭：清空窗口并回到 CLOSED，下一次请求直接放行。 */
    public void reset(String providerId) {
        of(providerId).reset();
    }

    /** 强制打开：演示故障转移、或确认某供应商已挂时使用；状态会一直保持 OPEN，直到手动 reset。 */
    public void forceOpen(String providerId) {
        of(providerId).transitionToForcedOpenState();
    }

    public record Snapshot(String provider, String state, float failureRate, int bufferedCalls, int failedCalls,
                           long notPermittedCalls) {
    }
}
