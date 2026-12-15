package cn.ksj.gateway.routing;

import cn.ksj.gateway.config.GatewayProperties;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * 虚拟模型名 → 候选供应商列表。调用方只认识虚拟模型名，由网关决定转发给谁。
 */
@Component
public class ModelRouter {

    /**
     * 一个候选：转发到哪个供应商、把 model 字段改写成哪个真实模型名。
     */
        public static final class Candidate {
        private final String providerId;
        private final String upstreamModel;

        /**
         *
         */
        public Candidate(String providerId, String upstreamModel) {
            this.providerId = providerId;
            this.upstreamModel = upstreamModel;
        }

        public String providerId() {
            return providerId;
        }

        public String upstreamModel() {
            return upstreamModel;
        }

        @Override
        public boolean equals(Object obj) {
            if (obj == this) return true;
            if (obj == null || obj.getClass() != this.getClass()) return false;
            var that = (Candidate) obj;
            return Objects.equals(this.providerId, that.providerId) &&
                    Objects.equals(this.upstreamModel, that.upstreamModel);
        }

        @Override
        public int hashCode() {
            return Objects.hash(providerId, upstreamModel);
        }

        @Override
        public String toString() {
            return "Candidate[" +
                    "providerId=" + providerId + ", " +
                    "upstreamModel=" + upstreamModel + ']';
        }

        }

    private final Map<String, List<Candidate>> routes = new LinkedHashMap<>();

    public ModelRouter(GatewayProperties properties) {
        for (GatewayProperties.RouteConfig route : properties.getRoutes()) {
            if (route.getCandidates() == null || route.getCandidates().isEmpty()) {
                throw new IllegalStateException("route '" + route.getVirtualModel() + "' has no candidates");
            }
            routes.put(route.getVirtualModel(), route.getCandidates().stream()
                    .map(c -> new Candidate(c.getProvider(), c.getModel()))
                    .toList());
        }
    }

    public Optional<List<Candidate>> resolve(String virtualModel) {
        return Optional.ofNullable(routes.get(virtualModel));
    }

    /** 全部虚拟模型名，供 GET /v1/models 使用。 */
    public List<String> virtualModels() {
        return List.copyOf(routes.keySet());
    }
}
