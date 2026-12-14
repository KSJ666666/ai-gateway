package cn.ksj.gateway.api;

import org.springframework.core.MethodParameter;
import org.springframework.http.HttpEntity;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.context.request.async.DeferredResult;
import org.springframework.web.method.support.HandlerMethodReturnValueHandler;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.servlet.mvc.method.annotation.HttpEntityMethodProcessor;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitterReturnValueHandler;
import org.springframework.web.servlet.mvc.method.annotation.DeferredResultMethodReturnValueHandler;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;

import java.util.ArrayList;
import java.util.List;

/**
 * 按返回值的实际类型分派给 Spring 对应的处理器：
 * {@link ResponseBodyEmitter}（流式）、{@link DeferredResult}（非流式异步）、{@link HttpEntity}（同步响应体）。
 * 处理逻辑全部委托给 Spring 自己的实现，这里只负责"选对处理器"。
 */
public class PolymorphicAsyncResultHandler implements HandlerMethodReturnValueHandler {

    private final ResponseBodyEmitterReturnValueHandler emitterHandler;
    private final DeferredResultMethodReturnValueHandler deferredResultHandler;
    private final HttpEntityMethodProcessor entityHandler;

    public PolymorphicAsyncResultHandler(List<HttpMessageConverter<?>> converters) {
        this.emitterHandler = new ResponseBodyEmitterReturnValueHandler(converters);
        this.deferredResultHandler = new DeferredResultMethodReturnValueHandler();
        this.entityHandler = new HttpEntityMethodProcessor(converters);
    }

    /** 只接管标注了 {@link GatewayAsyncResult} 的方法。必须排在 Spring 内置处理器之前，否则会被模型属性处理器先认领。 */
    public static void registerFirst(RequestMappingHandlerAdapter adapter) {
        List<HandlerMethodReturnValueHandler> handlers = new ArrayList<>(adapter.getReturnValueHandlers());
        handlers.add(0, new PolymorphicAsyncResultHandler(adapter.getMessageConverters()));
        adapter.setReturnValueHandlers(handlers);
    }

    @Override
    public boolean supportsReturnType(MethodParameter returnType) {
        return returnType.hasMethodAnnotation(GatewayAsyncResult.class);
    }

    @Override
    public void handleReturnValue(Object returnValue, MethodParameter returnType, ModelAndViewContainer mavContainer,
                                  NativeWebRequest webRequest) throws Exception {
        if (returnValue instanceof ResponseBodyEmitter emitter) {
            emitterHandler.handleReturnValue(emitter, returnType, mavContainer, webRequest);
        } else if (returnValue instanceof DeferredResult<?> deferredResult) {
            deferredResultHandler.handleReturnValue(deferredResult, returnType, mavContainer, webRequest);
        } else if (returnValue instanceof HttpEntity<?> entity) {
            entityHandler.handleReturnValue(entity, returnType, mavContainer, webRequest);
        } else if (returnValue == null) {
            // 已通过 completeWithError 之外的路径结束，什么都不用再写
            mavContainer.setRequestHandled(true);
        } else {
            throw new IllegalStateException("Unsupported gateway result type: " + returnValue.getClass().getName());
        }
    }
}
