package cn.ksj.gateway.api;

import cn.ksj.gateway.auth.ApiKeyAuthFilter;
import cn.ksj.gateway.auth.ApiKeyRecord;
import cn.ksj.gateway.config.GatewayProperties;
import cn.ksj.gateway.embeddings.EmbeddingsGatewayService;
import cn.ksj.gateway.embeddings.EmbeddingsRequest;
import cn.ksj.gateway.error.GatewayException;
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

import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * POST /v1/embeddings，OpenAI 兼容。与非流式对话一样返回 DeferredResult，上游调用在中继线程里完成。
 * 鉴权和限流由 {@link ApiKeyAuthFilter} 统一处理（它作用于 /v1/**）。
 */
@Controller
public class EmbeddingsController {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingsController.class);

    private final EmbeddingsGatewayService service;
    private final ModelRouter router;
    private final GatewayProperties properties;
    private final ThreadPoolExecutor relayPool;
    private final ObjectMapper objectMapper;

    public EmbeddingsController(EmbeddingsGatewayService service, ModelRouter router, GatewayProperties properties,
                                ThreadPoolExecutor relayPool, ObjectMapper objectMapper) {
        this.service = service;
        this.router = router;
        this.properties = properties;
        this.relayPool = relayPool;
        this.objectMapper = objectMapper;
    }

    @GatewayAsyncResult
    @PostMapping(value = "/v1/embeddings", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Object embeddings(@RequestBody byte[] body, HttpServletRequest request) {
        ApiKeyRecord apiKey = (ApiKeyRecord) request.getAttribute(ApiKeyAuthFilter.ATTRIBUTE_API_KEY);
        String requestId = String.valueOf(request.getAttribute(cn.ksj.gateway.error.RequestIds.ATTRIBUTE));
        EmbeddingsRequest parsed = EmbeddingsRequest.parse(body, objectMapper);
        List<Candidate> candidates = router.resolve(parsed.virtualModel())
                .orElseThrow(() -> GatewayException.modelNotFound(parsed.virtualModel()));

        try {
            long asyncTimeout = properties.getTimeouts().getTotalMs() + 5000;
            DeferredResult<ResponseEntity<byte[]>> result = new DeferredResult<>(asyncTimeout);
            result.onTimeout(() -> result.setErrorResult(GatewayException.upstreamTimeout()));
            relayPool.execute(() -> {
                try {
                    result.setResult(service.handle(parsed, apiKey, requestId, candidates));
                } catch (RuntimeException e) {
                    result.setErrorResult(e);
                }
            });
            return result;
        } catch (RejectedExecutionException e) {
            log.warn("reqId={} relay pool saturated, rejecting embeddings request", requestId);
            throw GatewayException.gatewayBusy();
        }
    }
}
