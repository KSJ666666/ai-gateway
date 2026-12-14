package cn.ksj.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * 网关全部可调参数。默认值即文档中约定的初始值，面试时每一项都要能说明"为什么是这个数"。
 */
@ConfigurationProperties(prefix = "gateway")
public class GatewayProperties {

    /** 管理接口（签发 Key、查用量）的口令，放在请求头 X-Admin-Token。 */
    private String adminToken = "admin-change-me";

    /** Redis 键前缀，便于和同库里的其他业务隔离。 */
    private String keyPrefix = "aigw";

    /** 预置的调用方 Key，启动时写入 Redis（只存 SHA-256 摘要）。 */
    private List<ApiKeyConfig> apiKeys = new ArrayList<>();

    /** 供应商连接信息。 */
    private List<ProviderConfig> providers = new ArrayList<>();

    /** 虚拟模型名 → 供应商候选列表（按顺序尝试）。 */
    private List<RouteConfig> routes = new ArrayList<>();

    private Timeouts timeouts = new Timeouts();
    private long heartbeatMs = 15000;
    private CircuitBreakerSettings circuitBreaker = new CircuitBreakerSettings();
    private UsageSettings usage = new UsageSettings();
    private Pools pools = new Pools();

    public String getAdminToken() { return adminToken; }
    public void setAdminToken(String adminToken) { this.adminToken = adminToken; }

    public String getKeyPrefix() { return keyPrefix; }
    public void setKeyPrefix(String keyPrefix) { this.keyPrefix = keyPrefix; }

    public List<ApiKeyConfig> getApiKeys() { return apiKeys; }
    public void setApiKeys(List<ApiKeyConfig> apiKeys) { this.apiKeys = apiKeys; }

    public List<ProviderConfig> getProviders() { return providers; }
    public void setProviders(List<ProviderConfig> providers) { this.providers = providers; }

    public List<RouteConfig> getRoutes() { return routes; }
    public void setRoutes(List<RouteConfig> routes) { this.routes = routes; }

    public Timeouts getTimeouts() { return timeouts; }
    public void setTimeouts(Timeouts timeouts) { this.timeouts = timeouts; }

    public long getHeartbeatMs() { return heartbeatMs; }
    public void setHeartbeatMs(long heartbeatMs) { this.heartbeatMs = heartbeatMs; }

    public CircuitBreakerSettings getCircuitBreaker() { return circuitBreaker; }
    public void setCircuitBreaker(CircuitBreakerSettings circuitBreaker) { this.circuitBreaker = circuitBreaker; }

    public UsageSettings getUsage() { return usage; }
    public void setUsage(UsageSettings usage) { this.usage = usage; }

    public Pools getPools() { return pools; }
    public void setPools(Pools pools) { this.pools = pools; }

    public static class ApiKeyConfig {
        private String name;
        private String key;
        /** 每秒补充的令牌数，同时也是桶容量（允许的突发量）。 */
        private double qps = 10;

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getKey() { return key; }
        public void setKey(String key) { this.key = key; }
        public double getQps() { return qps; }
        public void setQps(double qps) { this.qps = qps; }
    }

    public static class ProviderConfig {
        /** 供应商标识，熔断器按它分别计数。 */
        private String id;
        /** OpenAI 兼容根地址，网关在其后拼接 /chat/completions，例如 https://api.deepseek.com/v1 */
        private String baseUrl;
        /** 厂商真实 Key，只保存在网关侧。 */
        private String apiKey;

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
    }

    public static class RouteConfig {
        /** 调用方在请求体 model 字段里填的名字。 */
        private String virtualModel;
        private List<Candidate> candidates = new ArrayList<>();

        public String getVirtualModel() { return virtualModel; }
        public void setVirtualModel(String virtualModel) { this.virtualModel = virtualModel; }
        public List<Candidate> getCandidates() { return candidates; }
        public void setCandidates(List<Candidate> candidates) { this.candidates = candidates; }
    }

    public static class Candidate {
        /** 对应 providers[].id */
        private String provider;
        /** 转发给该供应商时写入 model 字段的真实模型名。 */
        private String model;

        public String getProvider() { return provider; }
        public void setProvider(String provider) { this.provider = provider; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
    }

    public static class Timeouts {
        /** 与供应商建立 TCP 连接的上限。 */
        private long connectMs = 3000;
        /** 发出请求到收到第一个数据块的上限；超过则切换下一供应商（此时还没向调用方写出任何内容）。 */
        private long firstTokenMs = 30000;
        /** 流式响应中两个数据块之间的最大间隔；超过则终止流。 */
        private long idleMs = 60000;
        /** 非流式请求等待完整响应的上限。 */
        private long totalMs = 60000;
        /** SseEmitter 的整体存活上限，防止连接永久挂住。 */
        private long emitterMs = 600000;

        public long getConnectMs() { return connectMs; }
        public void setConnectMs(long connectMs) { this.connectMs = connectMs; }
        public long getFirstTokenMs() { return firstTokenMs; }
        public void setFirstTokenMs(long firstTokenMs) { this.firstTokenMs = firstTokenMs; }
        public long getIdleMs() { return idleMs; }
        public void setIdleMs(long idleMs) { this.idleMs = idleMs; }
        public long getTotalMs() { return totalMs; }
        public void setTotalMs(long totalMs) { this.totalMs = totalMs; }
        public long getEmitterMs() { return emitterMs; }
        public void setEmitterMs(long emitterMs) { this.emitterMs = emitterMs; }
    }

    public static class CircuitBreakerSettings {
        /** 统计窗口内保留的最近调用数。 */
        private int slidingWindowSize = 10;
        /** 窗口内至少有这么多次调用才开始计算失败率，避免冷启动时 1 次失败就熔断。 */
        private int minCalls = 5;
        /** 失败率达到该百分比则熔断。 */
        private float failureRateThreshold = 50;
        /** 熔断打开后等待多久进入半开。 */
        private long waitInOpenMs = 10000;
        /** 半开状态下允许的试探调用数。 */
        private int permittedInHalfOpen = 3;

        public int getSlidingWindowSize() { return slidingWindowSize; }
        public void setSlidingWindowSize(int slidingWindowSize) { this.slidingWindowSize = slidingWindowSize; }
        public int getMinCalls() { return minCalls; }
        public void setMinCalls(int minCalls) { this.minCalls = minCalls; }
        public float getFailureRateThreshold() { return failureRateThreshold; }
        public void setFailureRateThreshold(float failureRateThreshold) { this.failureRateThreshold = failureRateThreshold; }
        public long getWaitInOpenMs() { return waitInOpenMs; }
        public void setWaitInOpenMs(long waitInOpenMs) { this.waitInOpenMs = waitInOpenMs; }
        public int getPermittedInHalfOpen() { return permittedInHalfOpen; }
        public void setPermittedInHalfOpen(int permittedInHalfOpen) { this.permittedInHalfOpen = permittedInHalfOpen; }
    }

    public static class UsageSettings {
        /** true：批量写入 MySQL；false：仅保存在内存中（本地演示、压测时使用，不依赖 MySQL）。 */
        private boolean persist = true;
        /** 流式请求未带 stream_options 时，是否由网关补上 include_usage=true 以获取真实用量。 */
        private boolean forceStreamUsage = true;
        private long flushIntervalMs = 500;
        private int batchSize = 200;
        /** 内存队列上限，满了之后丢弃新记录并计数，绝不阻塞请求线程。 */
        private int queueSize = 10000;

        public boolean isPersist() { return persist; }
        public void setPersist(boolean persist) { this.persist = persist; }
        public boolean isForceStreamUsage() { return forceStreamUsage; }
        public void setForceStreamUsage(boolean forceStreamUsage) { this.forceStreamUsage = forceStreamUsage; }
        public long getFlushIntervalMs() { return flushIntervalMs; }
        public void setFlushIntervalMs(long flushIntervalMs) { this.flushIntervalMs = flushIntervalMs; }
        public int getBatchSize() { return batchSize; }
        public void setBatchSize(int batchSize) { this.batchSize = batchSize; }
        public int getQueueSize() { return queueSize; }
        public void setQueueSize(int queueSize) { this.queueSize = queueSize; }
    }

    public static class Pools {
        /** 中继线程数：每个进行中的请求（流式或非流式）占用一个线程直到结束。 */
        private int relayThreads = 200;

        public int getRelayThreads() { return relayThreads; }
        public void setRelayThreads(int relayThreads) { this.relayThreads = relayThreads; }
    }
}
