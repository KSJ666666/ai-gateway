package cn.ksj.gateway.ratelimit;

import cn.ksj.gateway.config.GatewayProperties;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 令牌桶的并发正确性。需要一个可用的 Redis：
 * 默认连 127.0.0.1:16379，可用 -Dredis.test.port / -Dredis.test.password 覆盖；连不上时整类跳过。
 */
class TokenBucketRateLimiterTest {

    static final int PORT = Integer.getInteger("redis.test.port", 16379);
    static final String PASSWORD = System.getProperty("redis.test.password", "");

    private static TokenBucketRateLimiter limiter;

    @BeforeAll
    static void connect() {
        Assumptions.assumeTrue(reachable(), "Redis is not running on 127.0.0.1:" + PORT
                + "; start one or pass -Dredis.test.port=<port>");
        LettuceConnectionFactory factory = new LettuceConnectionFactory("127.0.0.1", PORT);
        if (!PASSWORD.isEmpty()) {
            factory.setPassword(PASSWORD);
        }
        factory.afterPropertiesSet();
        factory.start();
        StringRedisTemplate redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
        limiter = new TokenBucketRateLimiter(redis, new GatewayProperties());
    }

    @Test
    void burstNeverExceedsCapacityPlusRefill() throws Exception {
        String subject = "test-" + UUID.randomUUID();
        int threads = 50;
        AtomicInteger allowed = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    go.await();
                    if (limiter.tryAcquire(subject, 10)) {
                        allowed.incrementAndGet();
                    }
                    return null;
                }));
            }
            go.countDown();
            for (Future<?> future : futures) {
                future.get(10, java.util.concurrent.TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        // 桶容量 10：50 个并发请求里最多放行 10 个，再加上这几十毫秒里补充的零点几个令牌
        assertTrue(allowed.get() >= 10 && allowed.get() <= 11, "allowed=" + allowed.get());

        Thread.sleep(1100);
        int second = 0;
        for (int i = 0; i < 20; i++) {
            if (limiter.tryAcquire(subject, 10)) {
                second++;
            }
        }
        assertTrue(second >= 10 && second <= 12, "allowed after refill=" + second);
    }

    @Test
    void differentSubjectsHaveIndependentBuckets() {
        String a = "a-" + UUID.randomUUID();
        String b = "b-" + UUID.randomUUID();
        int allowedA = 0;
        for (int i = 0; i < 8; i++) {
            if (limiter.tryAcquire(a, 5)) {
                allowedA++;
            }
        }
        assertTrue(allowedA >= 5 && allowedA <= 6, "allowedA=" + allowedA);
        assertTrue(limiter.tryAcquire(b, 5), "another key must not be affected");
    }

    private static boolean reachable() {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", PORT), 500);
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
