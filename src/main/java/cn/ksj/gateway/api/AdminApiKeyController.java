package cn.ksj.gateway.api;

import cn.ksj.gateway.auth.AdminGuard;
import cn.ksj.gateway.auth.ApiKeyRecord;
import cn.ksj.gateway.auth.ApiKeyStore;
import cn.ksj.gateway.error.GatewayException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

/**
 * 调用方 Key 的管理接口（需要 X-Admin-Token）。
 *
 * <ul>
 *   <li>POST   /admin/api-keys：签发新 Key，明文只在这次响应里返回一次；名称不能重复</li>
 *   <li>GET    /admin/api-keys：列出全部 Key 的名称、限额、状态，不含摘要和明文</li>
 *   <li>PATCH  /admin/api-keys/{name}：改限额或启停，body：{"qps":20,"enabled":false}，两个字段都可选</li>
 *   <li>DELETE /admin/api-keys/{name}：吊销，之后这个 Key 等于从未存在（想临时停用请用 PATCH enabled=false）</li>
 * </ul>
 */
@RestController
public class AdminApiKeyController {

    public record IssueRequest(String name, Double qps) {
    }

    public record IssuedResponse(String name, String key, double qps, boolean enabled, Instant createdAt) {
    }

    public record Summary(String name, double qps, boolean enabled, Instant createdAt) {
    }

    public record UpdateRequest(Double qps, Boolean enabled) {
    }

    private final ApiKeyStore apiKeys;
    private final AdminGuard adminGuard;

    public AdminApiKeyController(ApiKeyStore apiKeys, AdminGuard adminGuard) {
        this.apiKeys = apiKeys;
        this.adminGuard = adminGuard;
    }

    @PostMapping("/admin/api-keys")
    public IssuedResponse issue(@RequestHeader(value = "X-Admin-Token", required = false) String adminToken,
                                @RequestBody(required = false) IssueRequest body) {
        adminGuard.check(adminToken);
        String name = body == null || body.name() == null ? "" : body.name().trim();
        if (name.isEmpty()) {
            throw GatewayException.badRequest("'name' is required.");
        }
        double qps = body.qps() == null ? 10 : body.qps();
        if (qps <= 0 || qps > 100_000) {
            throw GatewayException.badRequest("'qps' must be between 0 and 100000.");
        }
        ApiKeyStore.IssuedApiKey issued = apiKeys.issue(name, qps);
        return new IssuedResponse(issued.record().name(), issued.rawKey(), qps, true, issued.record().createdAt());
    }

    @GetMapping("/admin/api-keys")
    public List<Summary> list(@RequestHeader(value = "X-Admin-Token", required = false) String adminToken) {
        adminGuard.check(adminToken);
        return apiKeys.list().stream().map(r -> new Summary(r.name(), r.qps(), r.enabled(), r.createdAt())).toList();
    }

    @PatchMapping("/admin/api-keys/{name}")
    public Summary update(@RequestHeader(value = "X-Admin-Token", required = false) String adminToken,
                          @PathVariable String name,
                          @RequestBody(required = false) UpdateRequest body) {
        adminGuard.check(adminToken);
        Double qps = body == null ? null : body.qps();
        if (qps != null && (qps <= 0 || qps > 100_000)) {
            throw GatewayException.badRequest("'qps' must be between 0 and 100000.");
        }
        Boolean enabled = body == null ? null : body.enabled();
        if (qps == null && enabled == null) {
            throw GatewayException.badRequest("Nothing to update: provide 'qps' and/or 'enabled'.");
        }
        ApiKeyRecord updated = apiKeys.update(name, qps, enabled)
                .orElseThrow(() -> GatewayException.badRequest("No API key named '" + name + "'."));
        return new Summary(updated.name(), updated.qps(), updated.enabled(), updated.createdAt());
    }

    @DeleteMapping("/admin/api-keys/{name}")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    public void revoke(@RequestHeader(value = "X-Admin-Token", required = false) String adminToken,
                       @PathVariable String name) {
        adminGuard.check(adminToken);
        if (!apiKeys.revoke(name)) {
            throw GatewayException.badRequest("No API key named '" + name + "'.");
        }
    }
}
