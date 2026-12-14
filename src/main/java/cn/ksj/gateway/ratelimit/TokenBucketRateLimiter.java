package cn.ksj.gateway.ratelimit;

import cn.ksj.gateway.config.GatewayProperties;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 按调用方的 QPS 令牌桶，状态放在 Redis，由 Lua 脚本原子维护（见 lua/token_bucket.lua）。
 *
 * <p>桶容量等于 QPS：允许 1 秒内的突发，但任意 1 秒内放行的请求数不会超过 QPS 加上这一秒内补充的令牌。
 * 多个网关实例共用同一个桶，所以限流在集群层面是准确的。
 */
@Component
public class TokenBucketRateLimiter {

    private final StringRedisTemplate redis;
    private final String prefix;
    private final DefaultRedisScript<Long> script;

    public TokenBucketRateLimiter(StringRedisTemplate redis, GatewayProperties properties) {
        this.redis = redis;
        this.prefix = properties.getKeyPrefix() + ":ratelimit:";
        this.script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("lua/token_bucket.lua"));
        script.setResultType(Long.class);
    }

    /**
     * @param subject 限流对象，这里是调用方的 Key 名称
     * @param qps     每秒允许的请求数，同时也是桶容量
     * @return true 表示放行
     */
    public boolean tryAcquire(String subject, double qps) {
        String key = prefix + subject;
        // 键的过期时间 = 把空桶补满所需时间的 2 倍，至少 5 秒；长期没有请求的调用方，其桶会被自动清理
        long refillMs = (long) Math.ceil(1000.0 / Math.max(qps, 0.000001) * Math.max(1.0, qps));
        long ttlMs = Math.max(5000L, refillMs * 2);
        Long allowed = redis.execute(script, List.of(key),
                String.valueOf(qps), String.valueOf(qps), String.valueOf(ttlMs));
        return allowed != null && allowed == 1L;
    }
}
