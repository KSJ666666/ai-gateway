package cn.ksj.gateway.chat;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;

/**
 * 解析后的调用方请求。保存原始 JSON（只读），每次转发时再按候选供应商生成实际请求体。
 */
public final class ChatRequest {

    private final String virtualModel;
    private final boolean stream;
    private final ObjectNode template;
    private final String promptText;

    public ChatRequest(String virtualModel, boolean stream, ObjectNode template, String promptText) {
        this.virtualModel = virtualModel;
        this.stream = stream;
        this.template = template;
        this.promptText = promptText;
    }

    public String virtualModel() {
        return virtualModel;
    }

    public boolean stream() {
        return stream;
    }

    /** 全部 message 的文本内容，用于在没有 usage 时估算 prompt tokens。 */
    public String promptText() {
        return promptText;
    }

    /**
     * 生成转发给某个候选供应商的请求体：
     * 只改写 model 字段；流式且配置允许时补上 stream_options.include_usage=true 以便拿到真实用量；其余字段原样保留。
     */
    public byte[] bodyFor(String upstreamModel, boolean forceStreamUsage) {
        ObjectNode node = template.deepCopy();
        node.put("model", upstreamModel);
        if (stream && forceStreamUsage && !node.has("stream_options")) {
            node.putObject("stream_options").put("include_usage", true);
        }
        return node.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** 拼接 messages 里全部文本内容（content 为字符串或分段数组两种格式都支持）。 */
    public static String extractPromptText(ArrayNode messages) {
        StringBuilder sb = new StringBuilder();
        messages.forEach(message -> {
            var content = message.path("content");
            if (content.isTextual()) {
                sb.append(content.asText());
            } else if (content.isArray()) {
                content.forEach(part -> {
                    if (part.path("type").asText("").equals("text")) {
                        sb.append(part.path("text").asText(""));
                    }
                });
            }
        });
        return sb.toString();
    }
}
