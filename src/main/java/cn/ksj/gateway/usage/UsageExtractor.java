package cn.ksj.gateway.usage;

import com.fasterxml.jackson.databind.JsonNode;

/** 从 OpenAI 格式的响应里读取 usage 字段。 */
public final class UsageExtractor {

    private UsageExtractor() {
    }

    /** 非流式响应：顶层 usage。 */
    public static Usage fromResponse(JsonNode root) {
        if (root == null) {
            return null;
        }
        return fromUsageNode(root.get("usage"));
    }

    /** 流式响应的单个数据块：带 usage 的那一个数据块（通常是最后一个，choices 为空数组）。 */
    public static Usage fromStreamChunk(JsonNode chunk) {
        if (chunk == null) {
            return null;
        }
        return fromUsageNode(chunk.get("usage"));
    }

    private static Usage fromUsageNode(JsonNode usage) {
        if (usage == null || usage.isNull() || !usage.isObject()) {
            return null;
        }
        int prompt = usage.path("prompt_tokens").asInt(0);
        int completion = usage.path("completion_tokens").asInt(0);
        int total = usage.path("total_tokens").asInt(prompt + completion);
        return new Usage(prompt, completion, total, Usage.Source.PROVIDER);
    }

    /** OpenAI 错误体里的 message。 */
    public static String errorMessage(byte[] body, com.fasterxml.jackson.databind.ObjectMapper objectMapper) {
        try {
            JsonNode root = objectMapper.readTree(body);
            return root.path("error").path("message").asText(null);
        } catch (Exception e) {
            return null;
        }
    }
}
