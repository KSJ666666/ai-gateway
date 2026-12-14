package cn.ksj.gateway.config;

import cn.ksj.gateway.api.PolymorphicAsyncResultHandler;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;

/** 把按运行时类型分派的返回值处理器插到最前面（原因见 PolymorphicAsyncResultHandler）。 */
@Configuration
public class MvcReturnValueConfig {

    @Autowired
    private RequestMappingHandlerAdapter requestMappingHandlerAdapter;

    @PostConstruct
    void registerPolymorphicResultHandler() {
        PolymorphicAsyncResultHandler.registerFirst(requestMappingHandlerAdapter);
    }
}
