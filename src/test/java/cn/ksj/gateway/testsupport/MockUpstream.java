package cn.ksj.gateway.testsupport;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 测试用的模拟上游（OpenAI 兼容），只用 JDK 自带的 HttpServer。
 * 请求体里的 model 字段决定行为，所以一条路由就能模拟各种供应商状态。
 *
 * <ul>
 *   <li>ok           正常：非流式返回带 usage 的 JSON；流式返回 5 个数据块 + [DONE]</li>
 *   <li>slowfirst    5 秒后才发第一个数据块（用来触发首字超时）</li>
 *   <li>slowchunks   每 200ms 一个数据块，共 100 个；记录客户端断开的时刻</li>
 *   <li>midfail      发 2 个数据块后直接关闭连接</li>
 *   <li>err500 / err429 / badreq   对应状态码 + OpenAI 错误体</li>
 * </ul>
 */
public final class MockUpstream implements AutoCloseable {

    private static final Pattern MODEL = Pattern.compile("\"model\"\\s*:\\s*\"([^\"]+)\"");

    private final HttpServer server;
    private final String baseUrl;
    public final AtomicInteger requests = new AtomicInteger();
    public final List<String> receivedModels = new CopyOnWriteArrayList<>();
    /** 客户端（也就是网关）在 slowchunks 过程中断开的时刻；0 表示没有断开。 */
    public volatile long clientClosedAtNanos;
    public volatile int chunksSent;

    public MockUpstream() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", this::handle);
        server.createContext("/v1/embeddings", this::handleEmbeddings);
        // 默认是单线程执行器，一个 sleep 中的请求会挡住后面所有请求；这里改成多线程，模拟独立响应的供应商
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    public String baseUrl() {
        return baseUrl;
    }

    private void handle(HttpExchange exchange) throws IOException {
        String body = readAll(exchange.getRequestBody());
        Matcher matcher = MODEL.matcher(body);
        String model = matcher.find() ? matcher.group(1) : "unknown";
        boolean stream = body.contains("\"stream\":true");
        requests.incrementAndGet();
        receivedModels.add(model);
        switch (model) {
            case "ok", "slowfirst" -> {
                if (model.equals("slowfirst")) {
                    sleep(5000);
                }
                if (stream) {
                    sse(exchange, 5, 50, body.contains("\"include_usage\":true"));
                } else {
                    json(exchange, 200, "{\"id\":\"chatcmpl-mock\",\"object\":\"chat.completion\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"pong\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":3,\"total_tokens\":8}}");
                }
            }
            case "slowchunks" -> sse(exchange, 100, 200, false);
            case "midfail" -> {
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(chunk(0).getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    out.write(chunk(1).getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
                exchange.close();
            }
            case "err500" -> json(exchange, 500, "{\"error\":{\"message\":\"mock internal error\",\"type\":\"server_error\",\"code\":\"server_error\"}}");
            case "err429" -> {
                exchange.getResponseHeaders().add("Retry-After", "2");
                json(exchange, 429, "{\"error\":{\"message\":\"mock rate limit\",\"type\":\"rate_limit_error\",\"code\":\"rate_limit\"}}");
            }
            case "badreq" -> json(exchange, 400, "{\"error\":{\"message\":\"mock says the request is invalid\",\"type\":\"invalid_request_error\",\"code\":\"invalid_request\"}}");
            case "errframe" -> {
                // 上游用 200 + 首帧 error 表示失败：网关应在提交前识别并切换供应商
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write("data: {\"error\":{\"message\":\"mock stream error\",\"type\":\"server_error\",\"code\":\"server_error\"}}\n\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                }
            }
            default -> json(exchange, 404, "{\"error\":{\"message\":\"unknown mock model\"}}");
        }
    }

    /** 向量化：只认 model=ok，返回一个 3 维向量和 prompt-only 的 usage。 */
    private void handleEmbeddings(HttpExchange exchange) throws IOException {
        String body = readAll(exchange.getRequestBody());
        Matcher matcher = MODEL.matcher(body);
        String model = matcher.find() ? matcher.group(1) : "unknown";
        requests.incrementAndGet();
        receivedModels.add(model);
        if (model.equals("ok") || model.equals("embed-ok")) {
            json(exchange, 200, "{\"object\":\"list\",\"data\":[{\"object\":\"embedding\",\"index\":0,\"embedding\":[0.1,0.2,0.3]}],\"model\":\""
                    + model + "\",\"usage\":{\"prompt_tokens\":5,\"total_tokens\":5}}");
        } else {
            json(exchange, 500, "{\"error\":{\"message\":\"mock embedding failure\",\"type\":\"server_error\"}}");
        }
    }

    private void sse(HttpExchange exchange, int chunks, int intervalMs, boolean withUsage) throws IOException {
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        chunksSent = 0;
        try (OutputStream out = exchange.getResponseBody()) {
            for (int i = 0; i < chunks; i++) {
                out.write(chunk(i).getBytes(StandardCharsets.UTF_8));
                out.flush();
                chunksSent++;
                sleep(intervalMs);
            }
            if (withUsage) {
                out.write(("data: {\"id\":\"chatcmpl-mock\",\"object\":\"chat.completion.chunk\",\"choices\":[],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":3,\"total_tokens\":8}}\n\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException e) {
            clientClosedAtNanos = System.nanoTime();
            throw e;
        }
    }

    private static String chunk(int i) {
        return "data: {\"id\":\"chatcmpl-mock\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"tok" + i + " \"},\"finish_reason\":null}]}\n\n";
    }

    private static void json(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String readAll(InputStream in) throws IOException {
        return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
