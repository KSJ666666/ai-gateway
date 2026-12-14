package cn.ksj.gateway.upstream;

import cn.ksj.gateway.config.GatewayProperties;
import org.springframework.stereotype.Component;

import java.net.http.HttpClient;
import java.util.LinkedHashMap;
import java.util.Map;

/** 按 id 管理全部供应商适配器。 */
@Component
public class ProviderRegistry {

    private final Map<String, OpenAiCompatProvider> providers = new LinkedHashMap<>();

    public ProviderRegistry(GatewayProperties properties, HttpClient upstreamHttpClient) {
        long totalTimeout = properties.getTimeouts().getTotalMs();
        for (GatewayProperties.ProviderConfig config : properties.getProviders()) {
            if (config.getId() == null || config.getBaseUrl() == null) {
                throw new IllegalStateException("provider config needs both id and baseUrl, got id="
                        + config.getId() + " baseUrl=" + config.getBaseUrl());
            }
            providers.put(config.getId(), new OpenAiCompatProvider(config, upstreamHttpClient, totalTimeout));
        }
    }

    public OpenAiCompatProvider get(String id) {
        OpenAiCompatProvider provider = providers.get(id);
        if (provider == null) {
            throw new IllegalStateException("unknown provider id '" + id + "' referenced by a route");
        }
        return provider;
    }

    public boolean has(String id) {
        return providers.containsKey(id);
    }

    /** 全部供应商 id，按配置顺序。 */
    public java.util.Set<String> ids() {
        return java.util.Collections.unmodifiableSet(providers.keySet());
    }
}
