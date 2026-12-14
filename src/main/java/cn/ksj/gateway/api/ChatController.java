package cn.ksj.gateway.api;

import cn.ksj.gateway.auth.ApiKeyAuthFilter;
import cn.ksj.gateway.auth.ApiKeyRecord;
import cn.ksj.gateway.chat.ChatGatewayService;
import cn.ksj.gateway.chat.ChatRequest;
import cn.ksj.gateway.chat.ChatRequestParser;
import cn.ksj.gateway.chat.ProviderHeaderSseEmitter;
import cn.ksj.gateway.chat.StreamRelay;
import cn.ksj.gateway.config.GatewayProperties;
import cn.ksj.gateway.error.GatewayException;
import cn.ksj.gateway.error.RequestIds;
import cn.ksj.gateway.routing.ModelRouter;
import cn.ksj.gateway.routing.ModelRouter.Candidate;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.context.request.async.DeferredResult;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * POST /v1/chat/completions，OpenAI 兼容。
 *
 * <p>两种模式都不占用 Tomcat 请求线程等待上游：
 * <ul>
 *   <li>非流式：返回 DeferredResult，中继线程拿到完整响应后再设置结果；</li>
 *   <li>流式：返回 SseEmitter，中继线程逐行推送。</li>
 * </ul>
 * 中继线程池满时直接返回 503，不让请求在队列里排队到超时。
 */
@Controller
public class ChatController {

    private static final Logger log = LoggerFactory.getLogger(ChatController.class);

    private final ChatGatewayService chatService;
    private final StreamRelay streamRelay;
    private final ModelRouter router;
    private final GatewayProperties properties;
    private final ThreadPoolExecutor relayPool;
    private final ObjectMapper objectMapper;

    public ChatController(ChatGatewayService chatService, StreamRelay streamRelay, ModelRouter router,
                          GatewayProperties properties, ThreadPoolExecutor relayPool, ObjectMapper objectMapper) {
        this.chatService = chatService;
        this.streamRelay = streamRelay;
        this.router = router;
        this.properties = properties;
        this.relayPool = relayPool;
        this.objectMapper = objectMapper;
    }

    @GatewayAsyncResult
    @PostMapping(value = "/v1/chat/completions", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Object chat(@RequestBody byte[] body, HttpServletRequest request) {
        ApiKeyRecord apiKey = (ApiKeyRecord) request.getAttribute(ApiKeyAuthFilter.ATTRIBUTE_API_KEY);
        String requestId = String.valueOf(request.getAttribute(RequestIds.ATTRIBUTE));
        ChatRequest parsed = ChatRequestParser.parse(body, objectMapper);
        List<Candidate> candidates = router.resolve(parsed.virtualModel())
                .orElseThrow(() -> GatewayException.modelNotFound(parsed.virtualModel()));

        try {
            if (!parsed.stream()) {
                long asyncTimeout = properties.getTimeouts().getTotalMs() + 5000;
                DeferredResult<ResponseEntity<byte[]>> result = new DeferredResult<>(asyncTimeout);
                result.onTimeout(() -> result.setErrorResult(GatewayException.upstreamTimeout()));
                relayPool.execute(() -> {
                    try {
                        result.setResult(chatService.handleSync(parsed, apiKey, requestId, candidates));
                    } catch (RuntimeException e) {
                        result.setErrorResult(e);
                    }
                });
                return result;
            }
            SseEmitter emitter = new ProviderHeaderSseEmitter(properties.getTimeouts().getEmitterMs());
            relayPool.execute(() -> streamRelay.relay(parsed, apiKey, requestId, candidates, emitter));
            return emitter;
        } catch (RejectedExecutionException e) {
            log.warn("reqId={} relay pool saturated, rejecting request", requestId);
            throw GatewayException.gatewayBusy();
        }
    }
}
