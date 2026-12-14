package cn.ksj.gateway.auth;

import cn.ksj.gateway.config.GatewayProperties;
import cn.ksj.gateway.error.GatewayException;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** 管理接口的口令校验。比较用常量时间算法，避免通过响应时间差猜测口令。 */
@Component
public class AdminGuard {

    private final byte[] expected;

    public AdminGuard(GatewayProperties properties) {
        this.expected = properties.getAdminToken().getBytes(StandardCharsets.UTF_8);
    }

    public void check(String token) {
        byte[] given = token == null ? new byte[0] : token.getBytes(StandardCharsets.UTF_8);
        if (given.length == 0 || !MessageDigest.isEqual(expected, given)) {
            throw GatewayException.forbidden("Invalid admin token.");
        }
    }
}
