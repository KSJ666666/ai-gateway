package cn.ksj.gateway.error;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;

import java.io.IOException;
import java.util.Map;

/**
 * 统一错误出口。响应体沿用 OpenAI 的 error 结构，调用方不用为网关单独写一套错误解析。
 *
 * <p>两个刻意的选择：
 * <ul>
 *   <li>直接向响应写 JSON，不走内容协商：流式请求的 Accept 是 text/event-stream，走协商时 JSON 错误体会被拒绝写出；</li>
 *   <li>写完后返回一个没有响应体的 ResponseEntity，而不是 void：Spring 对 void 返回值会按请求路径推导一个视图名并尝试渲染，
 *       这里不需要视图，返回 ResponseEntity 才会被标记为"请求已处理"。</li>
 * </ul>
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final ObjectMapper objectMapper;

    public GlobalExceptionHandler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @ExceptionHandler(GatewayException.class)
    public ResponseEntity<Void> handleGateway(GatewayException ex, HttpServletRequest request, HttpServletResponse response) throws IOException {
        return write(response, requestId(request), ex.getStatus(), ex.getType(), ex.getCode(), ex.getMessage(), ex.getHeaders());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Void> handleUnreadable(HttpMessageNotReadableException ex, HttpServletRequest request, HttpServletResponse response) throws IOException {
        return write(response, requestId(request), 400, "invalid_request_error", "invalid_request",
                "Request body is not valid JSON.", null);
    }

    @ExceptionHandler(AsyncRequestTimeoutException.class)
    public ResponseEntity<Void> handleAsyncTimeout(AsyncRequestTimeoutException ex, HttpServletRequest request, HttpServletResponse response) throws IOException {
        return write(response, requestId(request), 504, "api_error", "request_timeout",
                "The request timed out at the gateway.", null);
    }

    /**
     * 调用方在响应结束前断开。往响应写数据失败时 Spring 抛 IOException（或包装后的 AsyncRequestNotUsableException），
     * 并会在异步分发时把它重新抛给异常处理器。这不是网关故障，对方也收不到任何内容了，
     * 所以不按 500 记录，也不写错误体。网关自己的上游 IO 失败在中继层就已转换成 GatewayException，不会走到这里。
     */
    @ExceptionHandler({AsyncRequestNotUsableException.class, IOException.class})
    public ResponseEntity<Void> handleClientDisconnected(Exception ex, HttpServletRequest request) {
        log.debug("reqId={} client disconnected before the response completed: {}", requestId(request), ex.toString());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Void> handleOther(Exception ex, HttpServletRequest request, HttpServletResponse response) throws IOException {
        log.error("unhandled error reqId={}", requestId(request), ex);
        return write(response, requestId(request), 500, "api_error", "internal_error",
                "The gateway hit an internal error.", null);
    }

    private ResponseEntity<Void> write(HttpServletResponse response, String requestId, int status, String type, String code,
                                       String message, Map<String, String> headers) throws IOException {
        if (!response.isCommitted()) {
            if (headers != null) {
                headers.forEach(response::setHeader);
            }
            response.setStatus(status);
            response.setContentType("application/json");
            response.setCharacterEncoding("UTF-8");
            objectMapper.writeValue(response.getWriter(),
                    new ErrorBody(new ErrorBody.Error(message, type, code, null, requestId)));
        }
        return ResponseEntity.status(status).build();
    }

    private static String requestId(HttpServletRequest request) {
        Object id = request.getAttribute(RequestIds.ATTRIBUTE);
        return id == null ? "" : id.toString();
    }
}
