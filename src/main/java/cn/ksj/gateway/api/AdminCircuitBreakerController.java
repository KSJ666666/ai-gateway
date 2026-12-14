package cn.ksj.gateway.api;

import cn.ksj.gateway.auth.AdminGuard;
import cn.ksj.gateway.error.GatewayException;
import cn.ksj.gateway.resilience.ProviderCircuitBreakers;
import cn.ksj.gateway.resilience.ProviderCircuitBreakers.Snapshot;
import cn.ksj.gateway.upstream.ProviderRegistry;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 熔断器管理接口（需要 X-Admin-Token）。
 *
 * <ul>
 *   <li>GET  /admin/circuit-breakers —— 每个供应商的熔断器状态、失败率、窗口内调用数；</li>
 *   <li>POST /admin/circuit-breakers/{provider}/reset —— 手动关闭（清空窗口）；</li>
 *   <li>POST /admin/circuit-breakers/{provider}/force-open —— 强制打开，直到手动 reset。</li>
 * </ul>
 * 没有这三个接口，演示"熔断打开后请求不再触达上游"只能等 wait-in-open-ms 过去；排障时也看不到失败率。
 */
@RestController
public class AdminCircuitBreakerController {

    private final ProviderCircuitBreakers breakers;
    private final ProviderRegistry providers;
    private final AdminGuard adminGuard;

    public AdminCircuitBreakerController(ProviderCircuitBreakers breakers, ProviderRegistry providers, AdminGuard adminGuard) {
        this.breakers = breakers;
        this.providers = providers;
        this.adminGuard = adminGuard;
    }

    @GetMapping("/admin/circuit-breakers")
    public List<Snapshot> list(@RequestHeader(value = "X-Admin-Token", required = false) String adminToken) {
        adminGuard.check(adminToken);
        return providers.ids().stream().map(breakers::snapshot).toList();
    }

    @PostMapping("/admin/circuit-breakers/{provider}/reset")
    public Snapshot reset(@RequestHeader(value = "X-Admin-Token", required = false) String adminToken,
                          @PathVariable String provider) {
        adminGuard.check(adminToken);
        requireProvider(provider);
        breakers.reset(provider);
        return breakers.snapshot(provider);
    }

    @PostMapping("/admin/circuit-breakers/{provider}/force-open")
    public Snapshot forceOpen(@RequestHeader(value = "X-Admin-Token", required = false) String adminToken,
                              @PathVariable String provider) {
        adminGuard.check(adminToken);
        requireProvider(provider);
        breakers.forceOpen(provider);
        return breakers.snapshot(provider);
    }

    private void requireProvider(String provider) {
        if (!providers.has(provider)) {
            throw GatewayException.badRequest("Unknown provider '" + provider + "'. Known: " + providers.ids());
        }
    }
}
