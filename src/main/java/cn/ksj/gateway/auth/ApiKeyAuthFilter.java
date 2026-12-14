package cn.ksj.gateway.auth;

import cn.ksj.gateway.error.ErrorBody;
import cn.ksj.gateway.error.GatewayException;
import cn.ksj.gateway.error.RequestIds;
import cn.ksj.gateway.ratelimit.TokenBucketRateLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Optional;

/**
 * 调用方接入校验：只作用于 /v1/**。
 *
 * <ol>
 *   <li>生成请求 ID，写入响应头 X-Request-Id；</li>
 *   <li>校验 Authorization: Bearer &lt;网关签发的 Key&gt;；</li>
 *   <li>按该 Key 的 QPS 做令牌桶限流。</li>
 * </ol>
 */
@Component
@Order(1)
public class ApiKeyAuthFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyAuthFilter.class);

    public static final String ATTRIBUTE_API_KEY = "gateway.apiKey";
    private static final String PROTECTED_PREFIX = "/v1/";

    private final ApiKeyStore apiKeys;
    private final TokenBucketRateLimiter rateLimiter;
    private final ObjectMapper objectMapper;

    public ApiKeyAuthFilter(ApiKeyStore apiKeys, TokenBucketRateLimiter rateLimiter, ObjectMapper objectMapper) {
        this.apiKeys = apiKeys;
        this.rateLimiter = rateLimiter;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith(PROTECTED_PREFIX);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String requestId = RequestIds.newId();
        request.setAttribute(RequestIds.ATTRIBUTE, requestId);
        response.setHeader(RequestIds.HEADER, requestId);

        String rawKey = bearerToken(request);
        if (rawKey == null) {
            writeError(response, requestId, GatewayException.unauthorized("Missing API key. Use 'Authorization: Bearer <key>'."));
            return;
        }
        Optional<ApiKeyRecord> lookup;
        try {
            lookup = apiKeys.find(rawKey);
        } catch (RuntimeException e) {
            log.error("redis unavailable while verifying api key reqId={}", requestId, e);
            writeError(response, requestId, GatewayException.gatewayBusy());
            return;
        }
        if (lookup.isEmpty()) {
            writeError(response, requestId, GatewayException.unauthorized("Incorrect API key provided."));
            return;
        }

        ApiKeyRecord apiKey = lookup.get();
        boolean allowed;
        try {
            allowed = rateLimiter.tryAcquire(apiKey.name(), apiKey.qps());
        } catch (RuntimeException e) {
            // 限流依赖的 Redis 不可用时：宁可放行也不能把所有请求都拒掉，因为故障在网关自己的依赖上
            log.error("redis unavailable while rate limiting reqId={} key={}", requestId, apiKey.name(), e);
            allowed = true;
        }
        if (!allowed) {
            log.info("rate limited reqId={} key={}", requestId, apiKey.name());
            writeError(response, requestId, GatewayException.rateLimited(apiKey.qps()));
            return;
        }

        request.setAttribute(ATTRIBUTE_API_KEY, apiKey);
        chain.doFilter(request, response);
    }

    static String bearerToken(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null) {
            return null;
        }
        String trimmed = header.trim();
        if (trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String token = trimmed.substring(7).trim();
            return token.isEmpty() ? null : token;
        }
        return trimmed.isEmpty() ? null : trimmed;
    }

    private void writeError(HttpServletResponse response, String requestId, GatewayException ex) throws IOException {
        ex.getHeaders().forEach(response::setHeader);
        response.setStatus(ex.getStatus());
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        objectMapper.writeValue(response.getWriter(),
                new ErrorBody(new ErrorBody.Error(ex.getMessage(), ex.getType(), ex.getCode(), null, requestId)));
    }
}
