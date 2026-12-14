package cn.ksj.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * 轻量 AI 网关入口。
 *
 * <p>网关不生成内容，只做 HTTP 收发：鉴权 → 限流 → 路由 → 熔断 → 供应商适配 → 原样转发，并异步记录用量。
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class AiGatewayApplication {

    public static void main(String[] args) {
        SpringApplication.run(AiGatewayApplication.class, args);
    }
}
