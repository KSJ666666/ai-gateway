package cn.ksj.gateway;

import cn.ksj.gateway.resilience.ProviderCircuitBreakers;
import cn.ksj.gateway.testsupport.MockUpstream;
import cn.ksj.gateway.usage.InMemoryUsageStore;
import cn.ksj.gateway.usage.UsageRecorder;
import cn.ksj.gateway.usage.UsageRecord;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 端到端：真实的 HTTP 请求 → 网关 → 模拟上游。覆盖文档第 8 节的验收项：
 * 透传、模型名改写、故障转移、首字超时、全部失败的结构化错误、流式中断、断开取消、限流、鉴权、熔断、4xx 透传、用量统计。
 *
 * <p>需要一个可用的 Redis（默认 127.0.0.1:16379，可用 -Dredis.test.port 覆盖）；连不上时整类跳过。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.data.redis.host=127.0.0.1",
        "spring.data.redis.port=${redis.test.port:16379}",
        "spring.data.redis.password=${redis.test.password:}",
        "spring.sql.init.mode=never",
        "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration,"
                + "org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration",
        "gateway.usage.persist=false",
        "gateway.usage.flush-interval-ms=200",
        "gateway.admin-token=test-admin-token",
        "gateway.timeouts.connect-ms=1000",
        "gateway.timeouts.first-token-ms=1500",
        "gateway.timeouts.idle-ms=2000",
        "gateway.timeouts.total-ms=3000",
        "gateway.timeouts.emitter-ms=10000",
        "gateway.heartbeat-ms=300",
        "gateway.circuit-breaker.sliding-window-size=10",
        "gateway.circuit-breaker.min-calls=3",
        "gateway.circuit-breaker.failure-rate-threshold=50",
        "gateway.circuit-breaker.wait-in-open-ms=60000",

        "gateway.api-keys[0].name=tester",
        "gateway.api-keys[0].key=sk-test-0001",
        "gateway.api-keys[0].qps=5",
        "gateway.api-keys[1].name=wide",
        "gateway.api-keys[1].key=sk-test-0002",
        "gateway.api-keys[1].qps=1000",

        "gateway.providers[0].id=mock",
        "gateway.providers[0].base-url=${mock.baseUrl}",
        "gateway.providers[0].api-key=mock-key",
        "gateway.providers[1].id=refused",
        "gateway.providers[1].base-url=http://127.0.0.1:1/v1",
        "gateway.providers[1].api-key=x",
        "gateway.providers[2].id=refused-cb",
        "gateway.providers[2].base-url=http://127.0.0.1:1/v1",
        "gateway.providers[2].api-key=x",

        "gateway.routes[0].virtual-model=ok",
        "gateway.routes[0].candidates[0].provider=mock",
        "gateway.routes[0].candidates[0].model=ok",
        "gateway.routes[1].virtual-model=failover",
        "gateway.routes[1].candidates[0].provider=refused",
        "gateway.routes[1].candidates[0].model=ok",
        "gateway.routes[1].candidates[1].provider=mock",
        "gateway.routes[1].candidates[1].model=ok",
        "gateway.routes[2].virtual-model=ft-timeout",
        "gateway.routes[2].candidates[0].provider=mock",
        "gateway.routes[2].candidates[0].model=slowfirst",
        "gateway.routes[2].candidates[1].provider=mock",
        "gateway.routes[2].candidates[1].model=ok",
        "gateway.routes[3].virtual-model=all-down",
        "gateway.routes[3].candidates[0].provider=refused",
        "gateway.routes[3].candidates[0].model=ok",
        "gateway.routes[4].virtual-model=slowchunks",
        "gateway.routes[4].candidates[0].provider=mock",
        "gateway.routes[4].candidates[0].model=slowchunks",
        "gateway.routes[5].virtual-model=midfail",
        "gateway.routes[5].candidates[0].provider=mock",
        "gateway.routes[5].candidates[0].model=midfail",
        "gateway.routes[6].virtual-model=badreq-first",
        "gateway.routes[6].candidates[0].provider=mock",
        "gateway.routes[6].candidates[0].model=badreq",
        "gateway.routes[6].candidates[1].provider=mock",
        "gateway.routes[6].candidates[1].model=ok",
        "gateway.routes[7].virtual-model=cb-only",
        "gateway.routes[7].candidates[0].provider=refused-cb",
        "gateway.routes[7].candidates[0].model=ok",
        "gateway.routes[8].virtual-model=embed-ok",
        "gateway.routes[8].candidates[0].provider=mock",
        "gateway.routes[8].candidates[0].model=embed-ok",
        "gateway.routes[9].virtual-model=errframe-first",
        "gateway.routes[9].candidates[0].provider=mock",
        "gateway.routes[9].candidates[0].model=errframe",
        "gateway.routes[9].candidates[1].provider=mock",
        "gateway.routes[9].candidates[1].model=ok",
})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class GatewayIntegrationTest {

    static final MockUpstream MOCK = startMock();

    static {
        // 模拟上游的端口在类加载时才确定；网关的供应商列表必须写在同一个属性来源里，所以用占位符注入
        System.setProperty("mock.baseUrl", MOCK.baseUrl());
    }

    @LocalServerPort
    int port;

    @Autowired ProviderCircuitBreakers breakers;
    @Autowired UsageRecorder usageRecorder;
    @Autowired InMemoryUsageStore usageStore;

    final java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    final ObjectMapper mapper = new ObjectMapper();

    static MockUpstream startMock() {
        try {
            return new MockUpstream();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @BeforeAll
    static void requireRedis() {
        int port = Integer.getInteger("redis.test.port", 16379);
        Assumptions.assumeTrue(reachable(port), "Redis is not running on 127.0.0.1:" + port
                + "; start one or pass -Dredis.test.port=<port>");
    }

    @Test
    @Order(1)
    void nonStreamingIsPassedThroughAndModelNameIsRewritten() throws Exception {
        int before = MOCK.requests.get();
        HttpResponse<String> response = post("sk-test-0002", "failover", false);
        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.body().contains("\"content\":\"pong\""));
        assertTrue(response.body().contains("\"total_tokens\":8"), "usage from the provider is passed through untouched");
        assertEquals("mock", response.headers().firstValue("X-Gateway-Provider").orElse(""));
        assertTrue(response.headers().firstValue("X-Request-Id").isPresent());
        // 虚拟模型名 failover 被改写成上游真实模型名 ok；首选供应商 refused 不可用，于是第二个候选 mock 接手
        assertTrue(MOCK.receivedModels.contains("ok"));
        assertFalse(MOCK.receivedModels.contains("failover"));
        assertEquals(before + 1, MOCK.requests.get());
    }

    @Test
    @Order(2)
    void firstTokenTimeoutFailsOverForStreaming() throws Exception {
        long start = System.nanoTime();
        List<String> lines = stream("sk-test-0002", "ft-timeout");
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertTrue(lines.get(lines.size() - 1).equals("[DONE]"), String.join(" | ", lines));
        assertTrue(ms >= 1400 && ms < 4000, "slowfirst should be abandoned after ~1500ms, took " + ms + "ms");
    }

    @Test
    @Order(3)
    void allProvidersDownGivesStructuredErrorForBothModes() throws Exception {
        HttpResponse<String> sync = post("sk-test-0002", "all-down", false);
        assertEquals(502, sync.statusCode());
        JsonNode error = mapper.readTree(sync.body()).path("error");
        assertEquals("upstream_unavailable", error.path("code").asText());
        assertFalse(error.path("request_id").asText().isEmpty());

        HttpResponse<String> streaming = post("sk-test-0002", "all-down", true);
        assertEquals(502, streaming.statusCode(), streaming.body());
        assertEquals("upstream_unavailable", mapper.readTree(streaming.body()).path("error").path("code").asText());
    }

    @Test
    @Order(4)
    void streamingIsRelayedChunkByChunk() throws Exception {
        List<String> lines = stream("sk-test-0002", "ok");
        assertTrue(lines.size() >= 6, String.join(" | ", lines));
        assertTrue(lines.get(0).startsWith("{"), lines.get(0));
        assertEquals("[DONE]", lines.get(lines.size() - 1));
        boolean hasUsage = lines.stream().anyMatch(l -> l.contains("\"usage\""));
        assertTrue(hasUsage, "gateway adds stream_options.include_usage when the client did not ask for usage");
    }

    @Test
    @Order(5)
    void upstreamRejectionIsPassedThroughWithoutFailover() throws Exception {
        int before = MOCK.requests.get();
        HttpResponse<String> response = post("sk-test-0002", "badreq-first", false);
        assertEquals(400, response.statusCode());
        assertTrue(response.body().contains("mock says the request is invalid"), response.body());
        assertEquals(before + 1, MOCK.requests.get(), "a 4xx from upstream must not trigger a second attempt");
    }

    @Test
    @Order(6)
    void clientDisconnectCancelsUpstreamPromptly() throws Exception {
        MOCK.clientClosedAtNanos = 0;
        HttpRequest request = streamingRequest("sk-test-0002", "slowchunks");
        HttpResponse<Stream<String>> response = client.send(request, HttpResponse.BodyHandlers.ofLines());
        assertEquals(200, response.statusCode());
        String requestId = response.headers().firstValue("X-Request-Id").orElseThrow();
        java.util.Iterator<String> iterator = response.body().iterator();
        iterator.next();
        iterator.next();
        iterator.next();
        long closedAt = System.nanoTime();
        response.body().close();

        long deadline = System.currentTimeMillis() + 3000;
        while (MOCK.clientClosedAtNanos == 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(MOCK.clientClosedAtNanos != 0, "upstream was never cancelled after the client disconnected");
        long detectMs = (MOCK.clientClosedAtNanos - closedAt) / 1_000_000;
        assertTrue(detectMs < 1000, "upstream cancelled " + detectMs + "ms after the client left");

        usageRecorder.flush();
        // 写失败、onCompletion、onError 会对同一个请求先后触发；一条请求只能记一次账
        List<UsageRecord> own = usageStore.records().stream().filter(r -> requestId.equals(r.requestId())).toList();
        assertEquals(1, own.size(), "a cancelled request must be recorded exactly once, got " + own.size());
        assertEquals(UsageRecord.STATUS_CANCELLED, own.get(0).status());
        assertEquals("mock", own.get(0).provider());
    }

    @Test
    @Order(7)
    void midStreamInterruptionEndsWithAnErrorEvent() throws Exception {
        List<String> lines = stream("sk-test-0002", "midfail");
        assertEquals(3, lines.size(), String.join(" | ", lines));
        assertTrue(lines.get(2).contains("stream_interrupted"), lines.get(2));
    }

    @Test
    @Order(8)
    void perKeyRateLimitIsEnforced() throws Exception {
        int threads = 30;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> post("sk-test-0001", "ok", false)));
            }
            int ok = 0;
            int limited = 0;
            String retryAfter = null;
            for (Future<HttpResponse<String>> future : futures) {
                HttpResponse<String> response = future.get(15, java.util.concurrent.TimeUnit.SECONDS);
                if (response.statusCode() == 200) {
                    ok++;
                } else if (response.statusCode() == 429) {
                    limited++;
                    retryAfter = response.headers().firstValue("Retry-After").orElse(null);
                }
            }
            assertEquals(threads, ok + limited);
            assertTrue(ok >= 5 && ok <= 6, "5 QPS key allowed " + ok + " of " + threads);
            assertEquals("1", retryAfter);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @Order(9)
    void aValidGatewayKeyIsRequired() throws Exception {
        HttpResponse<String> missing = post(null, "ok", false);
        assertEquals(401, missing.statusCode());
        assertEquals("invalid_api_key", mapper.readTree(missing.body()).path("error").path("code").asText());
        HttpResponse<String> wrong = post("sk-not-issued", "ok", false);
        assertEquals(401, wrong.statusCode());
    }

    @Test
    @Order(10)
    void unknownVirtualModelIs404() throws Exception {
        HttpResponse<String> response = post("sk-test-0002", "no-such-model", false);
        assertEquals(404, response.statusCode());
        assertEquals("model_not_found", mapper.readTree(response.body()).path("error").path("code").asText());
    }

    @Test
    @Order(11)
    void circuitBreakerOpensAfterRepeatedFailures() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertEquals(502, post("sk-test-0002", "cb-only", false).statusCode());
        }
        assertEquals("OPEN", breakers.state("refused-cb"));
        long start = System.nanoTime();
        assertEquals(502, post("sk-test-0002", "cb-only", false).statusCode());
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertTrue(ms < 500, "an open circuit breaker should fail fast, took " + ms + "ms");
    }

    @Test
    @Order(12)
    void usageIsRecordedAndAggregated() throws Exception {
        HttpResponse<String> first = post("sk-test-0002", "ok", false);
        HttpResponse<String> second = post("sk-test-0002", "ok", false);
        assertEquals(200, first.statusCode());
        assertEquals(200, second.statusCode());
        usageRecorder.flush();
        String firstId = first.headers().firstValue("X-Request-Id").orElseThrow();
        UsageRecord record = usageStore.records().stream()
                .filter(r -> r.requestId().equals(firstId)).findFirst().orElseThrow();
        assertEquals("wide", record.apiKeyName());
        assertEquals("mock", record.provider());
        assertEquals(8, record.totalTokens());
        assertEquals("provider", record.usageSource());
        assertTrue(usageStore.records().stream()
                .anyMatch(r -> r.requestId().equals(second.headers().firstValue("X-Request-Id").orElseThrow())));

        HttpResponse<String> denied = get("/usage?apiKey=wide&model=ok", null);
        assertEquals(403, denied.statusCode());
        HttpResponse<String> report = get("/usage?apiKey=wide&model=ok&provider=mock", "test-admin-token");
        assertEquals(200, report.statusCode(), report.body());
        JsonNode items = mapper.readTree(report.body()).path("items");
        assertTrue(items.size() >= 1, report.body());
        assertTrue(items.get(0).path("requests").asLong() >= 2, report.body());
        assertTrue(items.get(0).path("total_tokens").asLong() >= 16, report.body());
    }

    @Test
    @Order(13)
    void embeddingsAreRelayedAndRecordedSeparatelyFromChat() throws Exception {
        HttpResponse<String> ok = request("POST", "/v1/embeddings", "{\"model\":\"embed-ok\",\"input\":\"hello\"}", "Authorization: Bearer sk-test-0002");
        assertEquals(200, ok.statusCode(), ok.body());
        assertTrue(ok.body().contains("\"embedding\""), ok.body());
        assertEquals("mock", ok.headers().firstValue("X-Gateway-Provider").orElse(""));
        usageRecorder.flush();
        UsageRecord record = usageStore.records().stream()
                .filter(r -> r.requestId().equals(ok.headers().firstValue("X-Request-Id").orElseThrow())).findFirst().orElseThrow();
        assertEquals(UsageRecord.ENDPOINT_EMBEDDINGS, record.endpoint());
        assertEquals(5, record.promptTokens(), "prompt-only usage from the provider");
        assertEquals(0, record.completionTokens());

        HttpResponse<String> missingInput = request("POST", "/v1/embeddings", "{\"model\":\"embed-ok\"}", "Authorization: Bearer sk-test-0002");
        assertEquals(400, missingInput.statusCode(), missingInput.body());
        HttpResponse<String> noKey = request("POST", "/v1/embeddings", "{\"model\":\"embed-ok\",\"input\":\"x\"}");
        assertEquals(401, noKey.statusCode());
    }

    @Test
    @Order(14)
    void errorFrameBeforeFirstTokenSwitchesProviderInsteadOfLeaking() throws Exception {
        List<String> lines = stream("sk-test-0002", "errframe-first");
        assertEquals("[DONE]", lines.get(lines.size() - 1), String.join(" | ", lines));
        assertTrue(lines.stream().anyMatch(l -> l.contains("content")), String.join(" | ", lines));
        assertFalse(lines.stream().anyMatch(l -> l.contains("\"error\"")), "upstream error frame must not reach the client");
    }

    @Test
    @Order(15)
    void apiKeyCanBeLimitedDisabledReenabledAndRevoked() throws Exception {
        String name = "lifecycle-" + System.currentTimeMillis();
        String admin = "X-Admin-Token: test-admin-token";
        HttpResponse<String> issued = request("POST", "/admin/api-keys", "{\"name\":\"" + name + "\",\"qps\":10}", admin);
        assertEquals(200, issued.statusCode(), issued.body());
        String key = mapper.readTree(issued.body()).path("key").asText();
        assertTrue(key.startsWith("sk-") && key.length() >= 32, key);
        assertEquals(400, request("POST", "/admin/api-keys", "{\"name\":\"" + name + "\",\"qps\":10}", admin).statusCode(),
                "a second key with the same name must be rejected");

        assertEquals(200, post(key, "ok", false).statusCode());
        HttpResponse<String> disabled = request("PATCH", "/admin/api-keys/" + name, "{\"enabled\":false}", admin);
        assertEquals(200, disabled.statusCode(), disabled.body());
        assertFalse(mapper.readTree(disabled.body()).path("enabled").asBoolean());
        assertEquals(401, post(key, "ok", false).statusCode(), "a disabled key is as good as revoked");

        assertEquals(200, request("PATCH", "/admin/api-keys/" + name, "{\"enabled\":true,\"qps\":50}", admin).statusCode());
        assertEquals(200, post(key, "ok", false).statusCode());

        assertEquals(204, request("DELETE", "/admin/api-keys/" + name, null, admin).statusCode());
        assertEquals(401, post(key, "ok", false).statusCode());
        JsonNode listing = mapper.readTree(request("GET", "/admin/api-keys", null, admin).body());
        for (JsonNode item : listing) {
            assertFalse(item.path("name").asText().equals(name), "revoked key is still listed");
            assertTrue(item.path("enabled").isBoolean(), "listing must expose enabled: " + item);
        }
        assertEquals(400, request("PATCH", "/admin/api-keys/no-such-key", "{\"enabled\":true}", admin).statusCode());
    }

    @Test
    @Order(16)
    void circuitBreakerStateIsReadableResettableAndForceOpenable() throws Exception {
        String admin = "X-Admin-Token: test-admin-token";
        assertEquals(403, request("GET", "/admin/circuit-breakers", null).statusCode());

        HttpResponse<String> list = request("GET", "/admin/circuit-breakers", null, admin);
        assertEquals(200, list.statusCode(), list.body());
        JsonNode refused = null;
        for (JsonNode item : mapper.readTree(list.body())) {
            if ("refused-cb".equals(item.path("provider").asText())) {
                refused = item;
            }
        }
        assertTrue(refused != null && "OPEN".equals(refused.path("state").asText()), "refused-cb should still be OPEN from test 11: " + list.body());

        assertEquals(200, request("POST", "/admin/circuit-breakers/refused-cb/reset", null, admin).statusCode());
        assertEquals("CLOSED", breakers.state("refused-cb"));
        assertEquals(200, request("POST", "/admin/circuit-breakers/refused-cb/force-open", null, admin).statusCode());
        assertEquals("FORCED_OPEN", breakers.state("refused-cb"), "a forced-open breaker stays open until reset");
        assertEquals(200, request("POST", "/admin/circuit-breakers/refused-cb/reset", null, admin).statusCode());
        assertEquals("CLOSED", breakers.state("refused-cb"));
        assertEquals(400, request("POST", "/admin/circuit-breakers/nope/reset", null, admin).statusCode());
    }

    // ---- helpers ----

    private HttpResponse<String> request(String method, String path, String body, String... headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        for (String header : headers) {
            int colon = header.indexOf(':');
            builder.header(header.substring(0, colon).trim(), header.substring(colon + 1).trim());
        }
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body));
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String apiKey, String model, boolean stream) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/chat/completions"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"model\":\"" + model + "\",\"stream\":" + stream
                        + ",\"messages\":[{\"role\":\"user\",\"content\":\"hello " + UUID.randomUUID() + "\"}]}"));
        if (stream) {
            builder.header("Accept", "text/event-stream");
        }
        if (apiKey != null) {
            builder.header("Authorization", "Bearer " + apiKey);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest streamingRequest(String apiKey, String model) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/chat/completions"))
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString("{\"model\":\"" + model + "\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"))
                .build();
    }

    /** 返回 SSE 事件的数据部分（去掉 "data:" 前缀和空行）。SseEmitter 写出的是 "data:{...}"，前缀后没有空格。 */
    private List<String> stream(String apiKey, String model) throws Exception {
        HttpResponse<Stream<String>> response = client.send(streamingRequest(apiKey, model), HttpResponse.BodyHandlers.ofLines());
        assertEquals(200, response.statusCode(), "streaming request should be accepted");
        try (Stream<String> lines = response.body()) {
            return lines.filter(l -> !l.isBlank())
                    .map(l -> l.replaceFirst("^data:\\s*", ""))
                    .toList();
        }
    }

    private HttpResponse<String> get(String path, String adminToken) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET();
        if (adminToken != null) {
            builder.header("X-Admin-Token", adminToken);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static boolean reachable(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 500);
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
