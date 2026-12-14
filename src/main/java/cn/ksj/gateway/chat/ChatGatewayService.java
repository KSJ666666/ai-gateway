package cn.ksj.gateway.chat;

import cn.ksj.gateway.auth.ApiKeyRecord;
import cn.ksj.gateway.config.GatewayProperties;
import cn.ksj.gateway.error.GatewayException;
import cn.ksj.gateway.error.RequestIds;
import cn.ksj.gateway.resilience.ProviderCircuitBreakers;
import cn.ksj.gateway.routing.ModelRouter.Candidate;
import cn.ksj.gateway.upstream.OpenAiCompatProvider;
import cn.ksj.gateway.upstream.ProviderRegistry;
import cn.ksj.gateway.upstream.UpstreamFailure;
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
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 非流式请求：在中继线程里按候选顺序逐个尝试供应商，拿到完整响应后原样返回。
 *
 * <p>故障转移规则：
 * <ul>
 *   <li>连接失败、超时、5xx、429 → 记一次供应商失败（计入熔断器），换下一候选；</li>
 *   <li>上游 4xx（非 429）→ 请求本身有问题，不换供应商，状态码和错误体原样透传；</li>
 *   <li>全部候选失败 → 502 / 504 / 429，带 OpenAI 风格的错误体。</li>
 * </ul>
 */
@Service
public class ChatGatewayService {

    private static final Logger log = LoggerFactory.getLogger(ChatGatewayService.class);

    public static final String HEADER_PROVIDER = "X-Gateway-Provider";

    private final ProviderRegistry providers;
    private final ProviderCircuitBreakers breakers;
    private final UsageRecorder usageRecorder;
    private final GatewayProperties properties;
    private final ObjectMapper objectMapper;

    public ChatGatewayService(ProviderRegistry providers, ProviderCircuitBreakers breakers,
                              UsageRecorder usageRecorder, GatewayProperties properties, ObjectMapper objectMapper) {
        this.providers = providers;
        this.breakers = breakers;
        this.usageRecorder = usageRecorder;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    public ResponseEntity<byte[]> handleSync(ChatRequest request, ApiKeyRecord apiKey, String requestId,
                                             List<Candidate> candidates) {
        long startNs = System.nanoTime();
        UpstreamFailure last = null;
        Candidate lastCandidate = null;
        for (Candidate candidate : candidates) {
            lastCandidate = candidate;
            OpenAiCompatProvider provider = providers.get(candidate.providerId());
            if (!breakers.tryAcquire(candidate.providerId())) {
                log.info("reqId={} skip provider {} (circuit breaker {})", requestId, provider.id(),
                        breakers.state(provider.id()));
                last = UpstreamFailure.skipped();
                continue;
            }
            long callStartNs = System.nanoTime();
            UpstreamFailure failure;
            try {
                HttpResponse<byte[]> response = provider.call(
                        request.bodyFor(candidate.upstreamModel(), properties.getUsage().isForceStreamUsage()));
                int status = response.statusCode();
                if (status / 100 == 2) {
                    long durationMs = elapsedMs(callStartNs);
                    breakers.onSuccess(provider.id(), durationMs);
                    Usage usage = usageOrEstimate(UsageExtractor.fromResponse(readTree(response.body())), request, "");
                    record(request, apiKey, requestId, candidate, UsageRecord.STATUS_SUCCESS, status, usage, null,
                            elapsedMs(startNs), null);
                    log.info("reqId={} key={} model={} stream=false provider={} status={} durationMs={}",
                            requestId, apiKey.name(), request.virtualModel(), provider.id(), status, elapsedMs(startNs));
                    return ResponseEntity.ok()
                            .contentType(MediaType.APPLICATION_JSON)
                            .header(RequestIds.HEADER, requestId)
                            .header(HEADER_PROVIDER, provider.id())
                            .body(response.body());
                }
                String body = new String(response.body(), StandardCharsets.UTF_8);
                failure = UpstreamFailure.fromStatus(status,
                        response.headers().firstValue("retry-after").orElse(null),
                        UsageExtractor.errorMessage(response.body(), objectMapper));
                if (!failure.kind().failoverable()) {
                    // 上游拒绝了这个请求（参数错误等）：换供应商也一样，原样透传，不计入熔断器
                    record(request, apiKey, requestId, candidate, UsageRecord.STATUS_FAILED, status, Usage.NONE, null,
                            elapsedMs(startNs), failure.errorCode());
                    log.info("reqId={} provider={} rejected request with http {} (passthrough)", requestId,
                            provider.id(), status);
                    return ResponseEntity.status(status)
                            .contentType(MediaType.APPLICATION_JSON)
                            .header(RequestIds.HEADER, requestId)
                            .header(HEADER_PROVIDER, provider.id())
                            .body(response.body());
                }
                breakers.onFailure(provider.id(), elapsedMs(callStartNs), new IOException(failure.describe()));
            } catch (HttpTimeoutException e) {
                failure = UpstreamFailure.timeout("no complete response within " + properties.getTimeouts().getTotalMs() + " ms");
                breakers.onFailure(provider.id(), elapsedMs(callStartNs), e);
            } catch (IOException e) {
                failure = e instanceof ConnectException ? UpstreamFailure.connect(e.getMessage()) : UpstreamFailure.io(e.getMessage());
                breakers.onFailure(provider.id(), elapsedMs(callStartNs), e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw GatewayException.upstreamUnavailable("interrupted");
            }
            log.warn("reqId={} provider={} failed: {}", requestId, provider.id(), failure.describe());
            last = failure;
        }
        last = last == null ? UpstreamFailure.io("no provider available") : last;
        GatewayException error = last.toGatewayException();
        // 一条请求只记一行；全部失败时归到最后考虑的那个候选上，按供应商聚合时失败请求才有归属
        record(request, apiKey, requestId, lastCandidate, UsageRecord.STATUS_FAILED, error.getStatus(), Usage.NONE, null,
                elapsedMs(startNs), error.getCode());
        log.warn("reqId={} all providers failed: {}", requestId, last.describe());
        throw error;
    }

    private JsonNode readTree(byte[] body) {
        try {
            return objectMapper.readTree(body);
        } catch (IOException e) {
            return null;
        }
    }

    public static Usage usageOrEstimate(Usage fromProvider, ChatRequest request, String completionText) {
        if (fromProvider != null) {
            return fromProvider;
        }
        int prompt = cn.ksj.gateway.usage.TokenEstimator.estimate(request.promptText());
        int completion = cn.ksj.gateway.usage.TokenEstimator.estimate(completionText);
        return Usage.of(prompt, completion, Usage.Source.ESTIMATED);
    }

    void record(ChatRequest request, ApiKeyRecord apiKey, String requestId, Candidate candidate, String status,
                int httpStatus, Usage usage, Integer firstTokenMs, long durationMs, String errorCode) {
        usageRecorder.record(new UsageRecord(
                requestId,
                apiKey.name(),
                request.virtualModel(),
                candidate == null ? "" : candidate.providerId(),
                candidate == null ? "" : candidate.upstreamModel(),
                UsageRecord.ENDPOINT_CHAT,
                request.stream(),
                status,
                httpStatus,
                usage.promptTokens(),
                usage.completionTokens(),
                usage.totalTokens(),
                usage.source().name().toLowerCase(),
                firstTokenMs,
                durationMs,
                errorCode,
                Instant.now()));
    }

    public static long elapsedMs(long startNs) {
        return Duration.ofNanos(System.nanoTime() - startNs).toMillis();
    }
}
