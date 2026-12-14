package cn.ksj.gateway.chat;

import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 流式响应的 X-Gateway-Provider 响应头。
 *
 * <p>控制器返回 emitter 时供应商还没定（可能先试一家失败再换另一家），只有在第一个数据块到达时才知道是谁接的。
 * 容器在第一次写出数据前才真正提交响应头，所以这里在 {@link #extendResponse} 记下响应对象，
 * 等 {@link #setProvider} 被调用时再把头写进去 —— 这一刻一定早于第一次 send。
 */
public class ProviderHeaderSseEmitter extends SseEmitter {

    private volatile ServerHttpResponse response;

    public ProviderHeaderSseEmitter(long timeout) {
        super(timeout);
    }

    @Override
    protected void extendResponse(ServerHttpResponse outputMessage) {
        super.extendResponse(outputMessage);
        this.response = outputMessage;
    }

    void setProvider(String providerId) {
        ServerHttpResponse current = response;
        if (current != null) {
            current.getHeaders().set(ChatGatewayService.HEADER_PROVIDER, providerId);
        }
    }
}
