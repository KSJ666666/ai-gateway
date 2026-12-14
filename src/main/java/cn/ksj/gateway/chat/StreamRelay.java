package cn.ksj.gateway.chat;

import cn.ksj.gateway.auth.ApiKeyRecord;
import cn.ksj.gateway.config.GatewayProperties;
import cn.ksj.gateway.error.GatewayException;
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
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

/**
 * 流式请求的中继：在线程池线程里逐行读取上游 SSE，每读到一行就推给调用方。
 *
 * <p>几条硬规则：
 * <ol>
 *   <li>向调用方写出第一个数据块之前，响应还没有提交，这时可以切换供应商；
 *       写出第一个数据块之后状态码已定为 200，上游再断只能以错误事件结束，不能切换。</li>
 *   <li>三类超时：连接超时（HttpClient）、首字超时（看门狗）、空闲超时（心跳任务顺带检查）。</li>
 *   <li>调用方断开：以下一次写失败为准感知，感知后立刻取消上游请求，避免继续产生费用。</li>
 *   <li>熔断器只看首字之前的结果；流中途断开不改变熔断器状态。</li>
 * </ol>
 */
@Component
public class StreamRelay {

    private static final Logger log = LoggerFactory.getLogger(StreamRelay.class);

    /** 调用方已断开，用它把控制权直接交回入口方法。 */
    private static final class ClientGoneException extends RuntimeException {
        ClientGoneException() {
            super(null, null, false, false);
        }
    }

    /** 上游在首个数据块里返回了 error 对象（HTTP 状态却是 200），在提交之前把它当成供应商失败。 */
    private static final class UpstreamErrorFrameException extends RuntimeException {
        UpstreamErrorFrameException(String message) {
            super(message, null, false, false);
        }
    }

    /** OpenAI 风格的错误帧：{"error":{"message":...,"type":...,"code":...}}。 */
    static boolean isErrorFrame(JsonNode node) {
        return node != null && node.path("error").isObject();
    }

    private final ProviderRegistry providers;
    private final ProviderCircuitBreakers breakers;
    private final UsageRecorder usageRecorder;
    private final GatewayProperties properties;
    private final ScheduledExecutorService scheduler;
    private final ObjectMapper objectMapper;

    public StreamRelay(ProviderRegistry providers, ProviderCircuitBreakers breakers, UsageRecorder usageRecorder,
                       GatewayProperties properties, ScheduledExecutorService gatewayScheduler, ObjectMapper objectMapper) {
        this.providers = providers;
        this.breakers = breakers;
        this.usageRecorder = usageRecorder;
        this.properties = properties;
        this.scheduler = gatewayScheduler;
        this.objectMapper = objectMapper;
    }

    /** 在中继线程里调用；正常返回时 SseEmitter 已经完成。 */
    public void relay(ChatRequest request, ApiKeyRecord apiKey, String requestId, List<Candidate> candidates,
                      SseEmitter emitter) {
        StreamContext ctx = new StreamContext(emitter, request, apiKey, requestId);
        emitter.onCompletion(() -> ctx.clientLeft("onCompletion"));
        emitter.onError(t -> ctx.clientLeft("onError"));
        emitter.onTimeout(() -> ctx.clientLeft("onTimeout"));
        try {
            relayThrough(request, candidates, ctx);
        } catch (ClientGoneException e) {
            log.debug("reqId={} client gone, relay stopped", requestId);
        } catch (Throwable t) {
            log.error("reqId={} stream relay crashed", requestId, t);
            if (!ctx.committed) {
                ctx.failBeforeCommit(GatewayException.upstreamUnavailable("relay failed"));
            } else {
                ctx.finishInterrupted("internal_error", null, "");
            }
        } finally {
            ctx.stopWatchdogs();
        }
    }

    private void relayThrough(ChatRequest request, List<Candidate> candidates, StreamContext ctx) {
        UpstreamFailure last = null;
        long firstTokenMs = properties.getTimeouts().getFirstTokenMs();
        for (Candidate candidate : candidates) {
            if (ctx.clientGone) {
                return;
            }
            OpenAiCompatProvider provider = providers.get(candidate.providerId());
            if (!breakers.tryAcquire(candidate.providerId())) {
                log.info("reqId={} skip provider {} (circuit breaker {})", ctx.requestId, provider.id(),
                        breakers.state(provider.id()));
                ctx.noteSkipped(candidate);
                last = UpstreamFailure.skipped();
                continue;
            }
            ctx.beginAttempt(candidate, provider);
            long attemptStartNs = System.nanoTime();
            CompletableFuture<HttpResponse<Stream<String>>> pending;
            try {
                pending = provider.openStream(request.bodyFor(candidate.upstreamModel(), properties.getUsage().isForceStreamUsage()));
            } catch (RuntimeException e) {
                UpstreamFailure failure = UpstreamFailure.io(e.getMessage());
                breakers.onFailure(provider.id(), 0, e);
                last = failure;
                continue;
            }
            ctx.hold(pending);
            try {
                long waitMs = firstTokenMs - elapsedMs(attemptStartNs);
                if (waitMs <= 0) {
                    throw new TimeoutException();
                }
                HttpResponse<Stream<String>> response = pending.get(waitMs, TimeUnit.MILLISECONDS);
                int status = response.statusCode();
                if (status / 100 != 2) {
                    String body = OpenAiCompatProvider.readAll(response);
                    UpstreamFailure failure = UpstreamFailure.fromStatus(status,
                            response.headers().firstValue("retry-after").orElse(null),
                            UsageExtractor.errorMessage(body.getBytes(StandardCharsets.UTF_8), objectMapper));
                    if (!failure.kind().failoverable()) {
                        ctx.failBeforeCommit(failure.toPassthrough(), failure);
                        return;
                    }
                    breakers.onFailure(provider.id(), elapsedMs(attemptStartNs), new IOException(failure.describe()));
                    log.warn("reqId={} provider={} failed before first token: {}", ctx.requestId, provider.id(), failure.describe());
                    last = failure;
                    continue;
                }
                ctx.hold(response);
                ctx.armFirstTokenWatchdog(firstTokenMs - elapsedMs(attemptStartNs));
                relayLines(request, candidate, provider, response.body(), ctx, attemptStartNs);
                return;
            } catch (TimeoutException e) {
                UpstreamFailure failure = UpstreamFailure.timeout("no first token within " + firstTokenMs + " ms");
                ctx.cancelUpstream("first-token-timeout");
                breakers.onFailure(provider.id(), elapsedMs(attemptStartNs), e);
                log.warn("reqId={} provider={} {}", ctx.requestId, provider.id(), failure.describe());
                last = failure;
            } catch (UncheckedIOException e) {
                if (ctx.clientGone) {
                    return;
                }
                if (ctx.committed) {
                    // 已经向调用方写出过数据：不能切换供应商，只能报告流中断
                    ctx.finishInterrupted("stream_interrupted", null, ctx.completionText());
                    return;
                }
                UpstreamFailure failure = classifyIo(ctx, e, attemptStartNs);
                ctx.cancelUpstream("io-error");
                breakers.onFailure(provider.id(), elapsedMs(attemptStartNs), e);
                log.warn("reqId={} provider={} {}", ctx.requestId, provider.id(), failure.describe());
                last = failure;
            } catch (ExecutionException e) {
                if (ctx.clientGone) {
                    return;
                }
                UpstreamFailure failure = classifyIo(ctx, e.getCause() == null ? e : e.getCause(), attemptStartNs);
                breakers.onFailure(provider.id(), elapsedMs(attemptStartNs), e);
                log.warn("reqId={} provider={} {}", ctx.requestId, provider.id(), failure.describe());
                last = failure;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                ctx.cancelUpstream("interrupted");
                return;
            } catch (IllegalStateException e) {
                // emitter 已经完成（例如被容器超时关闭）
                ctx.cancelUpstream("emitter-closed");
                return;
            } catch (UpstreamErrorFrameException e) {
                ctx.cancelUpstream("error-frame");
                UpstreamFailure failure = UpstreamFailure.io("error frame: " + e.getMessage());
                breakers.onFailure(provider.id(), elapsedMs(attemptStartNs), new IOException(failure.describe()));
                log.warn("reqId={} provider={} {}", ctx.requestId, provider.id(), failure.describe());
                last = failure;
            }
        }
        last = last == null ? UpstreamFailure.io("no provider available") : last;
        GatewayException error = last.toGatewayException();
        ctx.failBeforeCommit(error, last);
        log.warn("reqId={} all providers failed before first token: {}", ctx.requestId, last.describe());
    }

    private void relayLines(ChatRequest request, Candidate candidate, OpenAiCompatProvider provider,
                            Stream<String> lines, StreamContext ctx, long attemptStartNs) {
        Iterator<String> iterator = lines.iterator();
        boolean done = false;
        Usage usage = null;
        while (true) {
            if (ctx.clientGone) {
                return;
            }
            if (!iterator.hasNext()) {
                break;
            }
            String line = iterator.next();
            if (!line.startsWith("data:")) {
                // 上游的注释行（心跳）、event:/id: 行和空行都不转发
                continue;
            }
            String payload = line.substring(5).trim();
            JsonNode node = parse(payload);
            if (!ctx.committed && isErrorFrame(node)) {
                // 上游用 200 + 首帧 error 代替 4xx/5xx（部分厂商的习惯）。此时还没向调用方写出任何内容，
                // 按供应商失败处理并切换候选，而不是把 error 帧当成第一个数据块提交出去。
                throw new UpstreamErrorFrameException(node.path("error").path("message").asText("upstream error frame"));
            }
            if (!ctx.committed) {
                ctx.markCommitted(provider, attemptStartNs);
            }
            Usage chunkUsage = UsageExtractor.fromStreamChunk(node);
            if (chunkUsage != null) {
                usage = chunkUsage;
            } else if (node != null) {
                ctx.appendCompletionText(node.path("choices").path(0).path("delta").path("content").asText(""));
            }
            ctx.send(payload);
            if ("[DONE]".equals(payload)) {
                done = true;
                break;
            }
        }
        if (!ctx.committed) {
            // 2xx 但一个数据块都没有就结束了：当作该供应商失败，交给上层切换
            throw new UncheckedIOException(new IOException("upstream stream ended before the first token"));
        }
        if (ctx.clientGone) {
            return;
        }
        if (done) {
            ctx.finishSuccess(usage);
        } else {
            ctx.finishInterrupted("stream_interrupted", usage, ctx.completionText());
        }
    }

    private UpstreamFailure classifyIo(StreamContext ctx, Throwable e, long attemptStartNs) {
        Throwable cause = e instanceof UncheckedIOException && e.getCause() != null ? e.getCause() : e;
        if (ctx.firstTokenTimedOut) {
            return UpstreamFailure.timeout("no first token within " + properties.getTimeouts().getFirstTokenMs() + " ms");
        }
        if (cause instanceof ConnectException) {
            return UpstreamFailure.connect(cause.getMessage());
        }
        if (cause instanceof HttpTimeoutException || cause instanceof HttpConnectTimeoutException) {
            return UpstreamFailure.timeout(cause.getMessage());
        }
        return UpstreamFailure.io(cause.getClass().getSimpleName() + (cause.getMessage() == null ? "" : ": " + cause.getMessage()));
    }

    private JsonNode parse(String payload) {
        if (!payload.startsWith("{")) {
            return null;
        }
        try {
            return objectMapper.readTree(payload);
        } catch (IOException e) {
            return null;
        }
    }

    private static long elapsedMs(long startNs) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
    }

    /** 一次流式请求的全部可变状态。 */
    private final class StreamContext {
        final SseEmitter emitter;
        final ChatRequest request;
        final ApiKeyRecord apiKey;
        final String requestId;
        final long startedNs = System.nanoTime();

        volatile boolean clientGone;
        volatile boolean committed;
        volatile boolean firstTokenTimedOut;
        private boolean finished;
        private boolean cancelled;
        private Candidate candidate;
        private OpenAiCompatProvider provider;
        private CompletableFuture<?> pending;
        private Stream<String> stream;
        private ScheduledFuture<?> firstTokenWatchdog;
        private ScheduledFuture<?> heartbeat;
        private long firstTokenMs = -1;
        // 中继线程写、心跳线程读，没有互斥关系，只需要保证可见性
        private volatile long lastChunkNs;
        private volatile long lastWriteNs;
        private final StringBuilder completionText = new StringBuilder();

        StreamContext(SseEmitter emitter, ChatRequest request, ApiKeyRecord apiKey, String requestId) {
            this.emitter = emitter;
            this.request = request;
            this.apiKey = apiKey;
            this.requestId = requestId;
        }

        synchronized void beginAttempt(Candidate candidate, OpenAiCompatProvider provider) {
            this.candidate = candidate;
            this.provider = provider;
        }

        /** 被熔断器跳过的候选没有真正发起请求，但用量记录里仍要体现这次请求落在了哪个供应商上。 */
        synchronized void noteSkipped(Candidate candidate) {
            this.candidate = candidate;
        }

        synchronized void hold(CompletableFuture<?> future) {
            this.pending = future;
        }

        synchronized void hold(HttpResponse<Stream<String>> response) {
            this.stream = response.body();
        }

        /** 取消对上游的请求。幂等；是"停止无效计费"的唯一出口。 */
        synchronized void cancelUpstream(String reason) {
            if (cancelled) {
                return;
            }
            cancelled = true;
            if (pending != null) {
                pending.cancel(true);
            }
            if (stream != null) {
                try {
                    stream.close();
                } catch (RuntimeException ignored) {
                    // 关闭时的异常没有处理价值
                }
            }
            log.info("reqId={} upstream cancelled: reason={} provider={} streamAgeMs={}", requestId, reason,
                    provider == null ? "-" : provider.id(), elapsedMs(startedNs));
        }

        synchronized void clientLeft(String where) {
            if (finished) {
                return;
            }
            // 调用方离开就是终态。写失败、onCompletion、onError 等回调可能对同一个请求先后触发，只记一次账
            finished = true;
            clientGone = true;
            cancelUpstream("client-disconnected(" + where + ")");
            record(UsageRecord.STATUS_CANCELLED, 200, null, "client_disconnected");
            // 由网关一侧结束这次异步请求，而不是留给容器在写失败后按错误分发
            completeQuietly();
        }

        void armFirstTokenWatchdog(long delayMs) {
            if (delayMs <= 0) {
                firstTokenTimedOut = true;
                cancelUpstream("first-token-timeout");
                return;
            }
            firstTokenWatchdog = scheduler.schedule(() -> {
                if (!committed && !finished) {
                    firstTokenTimedOut = true;
                    cancelUpstream("first-token-timeout");
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        }

        /** 收到第一个数据块：此刻起响应已提交，不能再切换供应商。 */
        void markCommitted(OpenAiCompatProvider provider, long attemptStartNs) {
            committed = true;
            firstTokenMs = elapsedMs(attemptStartNs);
            lastChunkNs = System.nanoTime();
            lastWriteNs = lastChunkNs;
            if (firstTokenWatchdog != null) {
                firstTokenWatchdog.cancel(false);
            }
            breakers.onSuccess(provider.id(), elapsedMs(attemptStartNs));
            // 流式响应的响应头在第一次 send 时才真正写出；此刻供应商已确定，还来得及告诉调用方是谁接的
            if (emitter instanceof ProviderHeaderSseEmitter providerEmitter) {
                providerEmitter.setProvider(provider.id());
            }
            long heartbeatMs = properties.getHeartbeatMs();
            heartbeat = scheduler.scheduleAtFixedRate(this::heartbeatTick, heartbeatMs, heartbeatMs, TimeUnit.MILLISECONDS);
            log.info("reqId={} key={} model={} stream=true provider={} firstTokenMs={}", requestId, apiKey.name(),
                    request.virtualModel(), provider.id(), firstTokenMs);
        }

        synchronized void appendCompletionText(String delta) {
            if (completionText.length() < 64_000) {
                completionText.append(delta);
            }
        }

        synchronized String completionText() {
            return completionText.toString();
        }

        void send(String payload) {
            try {
                emitter.send(SseEmitter.event().data(payload));
                lastWriteNs = System.nanoTime();
                lastChunkNs = lastWriteNs;
            } catch (IOException | IllegalStateException e) {
                clientLeft("write-failed");
                throw new ClientGoneException();
            }
        }

        /** 心跳：距上次写出超过 heartbeatMs 就发一个 SSE 注释行；同时顺带检查空闲超时。 */
        private void heartbeatTick() {
            if (finished || clientGone || !committed) {
                return;
            }
            long idleMs = properties.getTimeouts().getIdleMs();
            long sinceChunkMs = elapsedMsSince(lastChunkNs);
            if (sinceChunkMs > idleMs) {
                cancelUpstream("idle-timeout");
                finishInterrupted("idle_timeout", null, completionText());
                return;
            }
            if (elapsedMsSince(lastWriteNs) >= properties.getHeartbeatMs()) {
                try {
                    emitter.send(SseEmitter.event().comment("keep-alive"));
                    lastWriteNs = System.nanoTime();
                } catch (IOException | IllegalStateException e) {
                    clientLeft("heartbeat-write-failed");
                }
            }
        }

        synchronized void finishSuccess(Usage fromProvider) {
            if (finished) {
                return;
            }
            finished = true;
            Usage usage = ChatGatewayService.usageOrEstimate(fromProvider, request, completionText());
            record(UsageRecord.STATUS_SUCCESS, 200, usage, null);
            stopWatchdogs();
            completeQuietly();
        }

        /** 首字之后上游中断：状态码已经是 200，只能用一条错误事件告诉调用方。 */
        synchronized void finishInterrupted(String errorCode, Usage usageSoFar, String completion) {
            if (finished) {
                return;
            }
            finished = true;
            Usage usage = usageSoFar == null
                    ? Usage.of(cn.ksj.gateway.usage.TokenEstimator.estimate(request.promptText()),
                            cn.ksj.gateway.usage.TokenEstimator.estimate(completion), Usage.Source.ESTIMATED)
                    : usageSoFar;
            record(UsageRecord.STATUS_FAILED, 200, usage, errorCode);
            stopWatchdogs();
            try {
                emitter.send(SseEmitter.event().data(
                        "{\"error\":{\"message\":\"Upstream stream was interrupted (" + errorCode + ").\",\"type\":\"api_error\",\"code\":\"stream_interrupted\"}}"));
            } catch (Exception ignored) {
                // 调用方可能已经离开
            }
            completeQuietly();
            log.warn("reqId={} stream interrupted: {}", requestId, errorCode);
        }

        /** 首字之前全部失败：响应尚未提交，用异常把真正的状态码交给统一错误处理。 */
        void failBeforeCommit(GatewayException error) {
            failBeforeCommit(error, null);
        }

        void failBeforeCommit(GatewayException error, UpstreamFailure failure) {
            synchronized (this) {
                if (finished) {
                    return;
                }
                finished = true;
                record(UsageRecord.STATUS_FAILED, error.getStatus(), Usage.NONE,
                        failure == null ? error.getCode() : failure.errorCode());
                stopWatchdogs();
            }
            try {
                emitter.completeWithError(error);
            } catch (Exception ignored) {
                // 容器可能已经关闭了连接
            }
        }

        private void record(String status, int httpStatus, Usage usage, String errorCode) {
            Usage u = usage == null ? Usage.NONE : usage;
            usageRecorder.record(new UsageRecord(
                    requestId,
                    apiKey.name(),
                    request.virtualModel(),
                    candidate == null ? "" : candidate.providerId(),
                    candidate == null ? "" : candidate.upstreamModel(),
                    UsageRecord.ENDPOINT_CHAT,
                    true,
                    status,
                    httpStatus,
                    u.promptTokens(),
                    u.completionTokens(),
                    u.totalTokens(),
                    u.source().name().toLowerCase(),
                    firstTokenMs < 0 ? null : (int) firstTokenMs,
                    elapsedMs(startedNs),
                    errorCode,
                    Instant.now()));
        }

        private void completeQuietly() {
            try {
                emitter.complete();
            } catch (Exception ignored) {
                // 容器可能已经关闭了连接
            }
        }

        synchronized void stopWatchdogs() {
            if (firstTokenWatchdog != null) {
                firstTokenWatchdog.cancel(false);
            }
            if (heartbeat != null) {
                heartbeat.cancel(false);
            }
        }

        private long elapsedMsSince(long nanos) {
            return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - nanos);
        }
    }
}
