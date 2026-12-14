package cn.ksj.gateway.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** 线程模型相关的三个基础设施组件。 */
@Configuration
public class GatewayInfrastructureConfig {

    /**
     * 访问供应商用的 HTTP 客户端（JDK 自带，无额外依赖）。
     * 固定 HTTP/1.1：SSE 在 1.1 上的行为最直接，也避免个别厂商的 HTTP/2 协商问题。
     */
    @Bean(destroyMethod = "close")
    public HttpClient upstreamHttpClient(GatewayProperties properties) {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(properties.getTimeouts().getConnectMs()))
                .build();
    }

    /**
     * 中继线程池：每个进行中的请求占用一个线程，直到上游响应结束。
     * 不设队列：满了就直接拒绝（由控制器转成 503），而不是让请求在队列里等到超时。
     * 这就是网关的背压机制——能同时处理多少个请求，一目了然。
     */
    @Bean(destroyMethod = "shutdownNow")
    public ThreadPoolExecutor relayPool(GatewayProperties properties) {
        int threads = properties.getPools().getRelayThreads();
        AtomicInteger counter = new AtomicInteger();
        return new ThreadPoolExecutor(threads, threads, 60, TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                r -> {
                    Thread t = new Thread(r, "relay-" + counter.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    /** 看门狗与心跳用的调度器：首字超时、空闲超时、SSE 保活都由它触发。 */
    @Bean(destroyMethod = "shutdownNow")
    public ScheduledExecutorService gatewayScheduler() {
        return Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "gateway-scheduler");
            t.setDaemon(true);
            return t;
        });
    }
}
