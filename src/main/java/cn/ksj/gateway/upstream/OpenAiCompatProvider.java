package cn.ksj.gateway.upstream;

import cn.ksj.gateway.config.GatewayProperties;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

/**
 * 一个 OpenAI 兼容供应商的调用封装。
 *
 * <p>DeepSeek 和通义千问（DashScope 兼容模式）都遵循 OpenAI 协议，所以两者的差别只在连接信息，
 * 不需要各自一个适配器类。如果以后接入协议不同的供应商，在 {@link ProviderRegistry} 里为它单独实现即可。
 *
 * <p>关键点：请求体只改写 model（和可选的 stream_options）字段，其余原样转发；
 * 响应体一个字节都不改，流式时逐行转发。
 */
public class OpenAiCompatProvider {

    private final GatewayProperties.ProviderConfig config;
    private final HttpClient client;
    private final Duration totalTimeout;

    public OpenAiCompatProvider(GatewayProperties.ProviderConfig config, HttpClient client, long totalTimeoutMs) {
        this.config = config;
        this.client = client;
        this.totalTimeout = Duration.ofMillis(totalTimeoutMs);
    }

    public String id() {
        return config.getId();
    }

    public HttpRequest buildRequest(byte[] body, boolean stream) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(config.getBaseUrl() + "/chat/completions"))
                .header("Authorization", "Bearer " + config.getApiKey())
                .header("Content-Type", "application/json")
                .header("Accept", stream ? "text/event-stream" : "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (!stream) {
            // 非流式：JDK 自带的整体超时，等到完整响应为止
            builder.timeout(totalTimeout);
        }
        return builder.build();
    }

    /** 非流式：同步等待完整响应。超时抛 HttpTimeoutException。 */
    public HttpResponse<byte[]> call(byte[] body) throws IOException, InterruptedException {
        return client.send(buildRequest(body, false), HttpResponse.BodyHandlers.ofByteArray());
    }

    /** 向量化：POST {baseUrl}/embeddings，永远是非流式，请求体只改写 model 字段。 */
    public HttpResponse<byte[]> callEmbeddings(byte[] body) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(config.getBaseUrl() + "/embeddings"))
                .header("Authorization", "Bearer " + config.getApiKey())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .timeout(totalTimeout)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofByteArray());
    }

    /** 流式：异步发起，返回"按行"的响应体流。连接超时由 HttpClient 统一设置，首字超时由调用方看门狗负责。 */
    public CompletableFuture<HttpResponse<Stream<String>>> openStream(byte[] body) {
        return client.sendAsync(buildRequest(body, true), HttpResponse.BodyHandlers.ofLines());
    }

    /** 把上游 4xx/5xx 的错误体读成文本，用于透传和日志。 */
    public static String readAll(HttpResponse<Stream<String>> response) {
        try (Stream<String> lines = response.body()) {
            StringBuilder sb = new StringBuilder();
            lines.forEach(line -> sb.append(line).append('\n'));
            String text = sb.toString().trim();
            return text.length() > 2000 ? text.substring(0, 2000) : text;
        }
    }
}
