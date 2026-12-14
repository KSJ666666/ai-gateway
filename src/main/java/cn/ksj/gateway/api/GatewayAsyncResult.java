package cn.ksj.gateway.api;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 标记"同一个方法按请求内容返回不同异步结果"的控制器方法。
 *
 * <p>Spring MVC 按方法的声明类型选择返回值处理器：声明为 SseEmitter 才会按流式处理，声明为 DeferredResult 才会按异步结果处理。
 * 而 /v1/chat/completions 要根据请求体里的 stream 字段在两种结果之间切换，方法只能声明为 Object；
 * Object 会被 Spring 当成模型属性并尝试渲染视图，所以需要 {@link PolymorphicAsyncResultHandler} 按运行时的实际类型分派。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface GatewayAsyncResult {
}
