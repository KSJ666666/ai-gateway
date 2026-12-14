package cn.ksj.gateway.embeddings;

import cn.ksj.gateway.auth.ApiKeyRecord;
import cn.ksj.gateway.chat.ChatGatewayService;
import cn.ksj.gateway.error.GatewayException;
import cn.ksj.gateway.resilience.ProviderCircuitBreakers;
import cn.ksj.gateway.routing.ModelRouter.Candidate;
import cn.ksj.gateway.upstream.OpenAiCompatProvider;
import cn.ksj.gateway.upstream.ProviderRegistry;
import cn.ksj.gateway.upstream.UpstreamFailure;
import cn.ksj.gateway.usage.TokenEstimator;
import cn.ksj.gateway.usage.Usage;
import cn.ksj.gateway.usage.UsageExtractor;
import cn.ksj.gateway.usage.UsageRecord;
import cn.ksj.gateway.usage.UsageRecorder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

/**
 * POST /v1/embeddings 的中继：和非流式对话走同一套"鉴权 → 限流 → 路由 → 候选逐个尝试 → 记量"流程，
 * 区别只有两点：上游路径是 /embeddings；永远没有流式。
 *
 * <p>故障转移规则与 {@link ChatGatewayService#handleSync} 一致：连接失败、超时、5xx、429 换下一候选；
 * 其他 4xx 原样透传；全部失败返回 502 / 504 / 429。
 */
@Service
public class EmbeddingsGatewayService {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingsGatewayService.class);

    private final ProviderRegistry providers;
    private final ProviderCircuitBreakers breakers;
    private final UsageRecorder usageRecorder;
    private final ObjectMapper objectMapper;

    public EmbeddingsGatewayService(ProviderRegistry providers, ProviderCircuitBreakers breakers,
                                    UsageRecorder usageRecorder, ObjectMapper objectMapper) {
        this.providers = providers;
        this.breakers = breakers;
        this.usageRecorder = usageRecorder;
        this.objectMapper = objectMapper;
    }

    public ResponseEntity<byte[]> handle(EmbeddingsRequest request, ApiKeyRecord apiKey, String requestId,
                                         List<Candidate> candidates) {
        long startNs = System.nanoTime();
        UpstreamFailure last = null;
        Candidate lastCandidate = null;
        for (Candidate candidate : candidates) {
            lastCandidate = candidate;
            OpenAiCompatProvider provider = providers.get(candidate.providerId());
            if (!breakers.tryAcquire(candidate.providerId())) {
                last = UpstreamFailure.skipped();
                continue;
            }
            long callStartNs = System.nanoTime();
            UpstreamFailure failure;
            try {
                HttpResponse<byte[]> response = provider.callEmbeddings(request.bodyFor(candidate.upstreamModel()));
                int status = response.statusCode();
                if (status / 100 == 2) {
                    long callMs = ChatGatewayService.elapsedMs(callStartNs);
                    breakers.onSuccess(provider.id(), callMs);
                    Usage usage = UsageExtractor.fromResponse(readTree(response.body()));
                    if (usage == null) {
                        // 向量化响应通常只有 prompt_tokens；没有 usage 时按输入文本估算
                        usage = Usage.of(TokenEstimator.estimate(request.inputText()), 0, Usage.Source.ESTIMATED);
                    }
                    record(request, apiKey, requestId, candidate, UsageRecord.STATUS_SUCCESS, status, usage,
                            elapsedMs(startNs), null);
                    return ResponseEntity.ok()
                            .contentType(MediaType.APPLICATION_JSON)
                            .header(ChatGatewayService.HEADER_PROVIDER, provider.id())
                            .body(response.body());
                }
                failure = UpstreamFailure.fromStatus(status,
                        response.headers().firstValue("retry-after").orElse(null),
                        UsageExtractor.errorMessage(response.body(), objectMapper));
                if (!failure.kind().failoverable()) {
                    record(request, apiKey, requestId, candidate, UsageRecord.STATUS_FAILED, status, Usage.NONE,
                            elapsedMs(startNs), failure.errorCode());
                    return ResponseEntity.status(status)
                            .contentType(MediaType.APPLICATION_JSON)
                            .header(ChatGatewayService.HEADER_PROVIDER, provider.id())
                            .body(response.body());
                }
                breakers.onFailure(provider.id(), callMsOrNow(callStartNs), new IOException(failure.describe()));
            } catch (HttpTimeoutException e) {
                failure = UpstreamFailure.timeout("no complete response in time");
                breakers.onFailure(provider.id(), callMsOrNow(callStartNs), e);
            } catch (IOException e) {
                failure = e instanceof ConnectException ? UpstreamFailure.connect(e.getMessage()) : UpstreamFailure.io(e.getMessage());
                breakers.onFailure(provider.id(), callMsOrNow(callStartNs), e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw GatewayException.upstreamUnavailable("interrupted");
            }
            log.warn("reqId={} provider={} embeddings failed: {}", requestId, provider.id(), failure.describe());
            last = failure;
        }
        last = last == null ? UpstreamFailure.io("no provider available") : last;
        GatewayException error = last.toGatewayException();
        record(request, apiKey, requestId, lastCandidate, UsageRecord.STATUS_FAILED, error.getStatus(), Usage.NONE,
                elapsedMs(startNs), error.getCode());
        throw error;
    }

    private JsonNode readTree(byte[] body) {
        try {
            return objectMapper.readTree(body);
        } catch (IOException e) {
            return null;
        }
    }

    void record(EmbeddingsRequest request, ApiKeyRecord apiKey, String requestId, Candidate candidate, String status,
                int httpStatus, Usage usage, long durationMs, String errorCode) {
        usageRecorder.record(new UsageRecord(
                requestId,
                apiKey.name(),
                request.virtualModel(),
                candidate == null ? "" : candidate.providerId(),
                candidate == null ? "" : candidate.upstreamModel(),
                UsageRecord.ENDPOINT_EMBEDDINGS,
                false,
                status,
                httpStatus,
                usage.promptTokens(),
                usage.completionTokens(),
                usage.totalTokens(),
                usage.source().name().toLowerCase(),
                null,
                durationMs,
                errorCode,
                Instant.now()));
    }

    private static long callMsOrNow(long callStartNs) {
        return ChatGatewayService.elapsedMs(callStartNs);
    }

    private static long elapsedMs(long startNs) {
        return ChatGatewayService.elapsedMs(startNs);
    }
}
