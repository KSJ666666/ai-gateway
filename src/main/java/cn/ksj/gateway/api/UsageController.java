package cn.ksj.gateway.api;

import cn.ksj.gateway.auth.AdminGuard;
import cn.ksj.gateway.error.GatewayException;
import cn.ksj.gateway.usage.UsageAggregate;
import cn.ksj.gateway.usage.UsageStore;
import cn.ksj.gateway.usage.UsageStore.UsageQuery;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * GET /usage（别名 /admin/usage）—— 用量聚合查询（管理接口，需要 X-Admin-Token）。
 *
 * <pre>
 * GET /usage?from=2026-12-01&amp;to=2026-12-14&amp;apiKey=customer-service&amp;model=general&amp;provider=deepseek
 *      &amp;status=success&amp;groupBy=day,model
 * </pre>
 * from、to 都按天计且包含两端，默认最近 7 天。
 * groupBy 是 day / key / model / provider / endpoint 的任意组合（逗号分隔），默认四维全开：
 * day、调用方、虚拟模型、供应商。只传 model 时，返回每个模型一行，其余维度为 null。
 */
@RestController
public class UsageController {

    private final UsageStore store;
    private final AdminGuard adminGuard;

    public UsageController(UsageStore store, AdminGuard adminGuard) {
        this.store = store;
        this.adminGuard = adminGuard;
    }

    public record UsageReport(LocalDate from, LocalDate to, List<String> groupBy, List<UsageAggregate> items) {
    }

    @GetMapping({"/usage", "/admin/usage"})
    public UsageReport usage(
            @RequestHeader(value = "X-Admin-Token", required = false) String adminToken,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String apiKey,
            @RequestParam(required = false) String model,
            @RequestParam(required = false) String provider,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String groupBy) {
        adminGuard.check(adminToken);
        LocalDate today = LocalDate.now();
        LocalDate start = from != null ? from : today.minusDays(6);
        LocalDate endInclusive = to != null ? to : today;
        if (endInclusive.isBefore(start)) {
            throw GatewayException.badRequest("'to' must not be before 'from'.");
        }
        if (status != null && !status.isBlank()
                && !Arrays.asList("success", "failed", "cancelled").contains(status.trim())) {
            throw GatewayException.badRequest("'status' must be one of: success, failed, cancelled.");
        }
        Set<String> dimensions = parseGroupBy(groupBy);
        ZoneId zone = ZoneId.systemDefault();
        List<UsageAggregate> items = store.aggregate(new UsageQuery(
                start.atStartOfDay(zone).toInstant(),
                endInclusive.plusDays(1).atStartOfDay(zone).toInstant(),
                apiKey, model, provider, status, dimensions));
        return new UsageReport(start, endInclusive, List.copyOf(dimensions), items);
    }

    /** 不传 groupBy 用默认四维；传了就只按传的维度分组，顺序保持调用方给的顺序。未知维度名直接 400。 */
    static Set<String> parseGroupBy(String groupBy) {
        if (groupBy == null || groupBy.isBlank()) {
            return UsageQuery.DEFAULT_GROUP_BY;
        }
        Set<String> dimensions = new LinkedHashSet<>();
        for (String raw : groupBy.split(",")) {
            String dim = raw.trim().toLowerCase();
            if (dim.isEmpty()) {
                continue;
            }
            if (!Arrays.asList(UsageStore.GROUP_DAY, UsageStore.GROUP_KEY, UsageStore.GROUP_MODEL,
                    UsageStore.GROUP_PROVIDER, UsageStore.GROUP_ENDPOINT).contains(dim)) {
                throw GatewayException.badRequest("'groupBy' has an unknown dimension '" + dim
                        + "'; use day, key, model, provider, endpoint.");
            }
            dimensions.add(dim);
        }
        if (dimensions.isEmpty()) {
            throw GatewayException.badRequest("'groupBy' must name at least one dimension.");
        }
        return dimensions;
    }
}
