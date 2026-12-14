package cn.ksj.gateway.embeddings;

import cn.ksj.gateway.error.GatewayException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;

/**
 * 解析后的向量化请求。网关只读懂 model 和 input 两个字段，其余（dimensions、encoding_format 等）原样转发。
 * input 可以是一个字符串，也可以是字符串数组（OpenAI 允许批量）。
 */
public final class EmbeddingsRequest {

    private final String virtualModel;
    private final ObjectNode template;
    private final String inputText;

    private EmbeddingsRequest(String virtualModel, ObjectNode template, String inputText) {
        this.virtualModel = virtualModel;
        this.template = template;
        this.inputText = inputText;
    }

    public static EmbeddingsRequest parse(byte[] body, ObjectMapper objectMapper) {
        if (body == null || body.length == 0) {
            throw GatewayException.badRequest("Request body is empty.");
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(body);
        } catch (java.io.IOException e) {
            throw GatewayException.badRequest("Request body is not valid JSON.");
        }
        if (root == null || !root.isObject()) {
            throw GatewayException.badRequest("Request body must be a JSON object.");
        }
        JsonNode model = root.get("model");
        if (model == null || !model.isTextual() || model.asText().isBlank()) {
            throw GatewayException.badRequest("'model' is required and must be a non-empty string.");
        }
        JsonNode input = root.get("input");
        if (input == null || input.isNull()) {
            throw GatewayException.badRequest("'input' is required.");
        }
        String text;
        if (input.isTextual()) {
            text = input.asText();
        } else if (input.isArray()) {
            StringBuilder sb = new StringBuilder();
            input.forEach(item -> sb.append(item.asText("")));
            text = sb.toString();
        } else {
            throw GatewayException.badRequest("'input' must be a string or an array of strings.");
        }
        if (text.isBlank()) {
            throw GatewayException.badRequest("'input' must not be empty.");
        }
        return new EmbeddingsRequest(model.asText(), (ObjectNode) root, text);
    }

    public String virtualModel() {
        return virtualModel;
    }

    /** 全部输入文本，用于上游没返回 usage 时估算 prompt tokens。 */
    public String inputText() {
        return inputText;
    }

    /** 转发给某个候选供应商的请求体：只改写 model 字段。 */
    public byte[] bodyFor(String upstreamModel) {
        ObjectNode node = template.deepCopy();
        node.put("model", upstreamModel);
        return node.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** 供日志使用：input 是数组时给出条数。 */
    public int inputCount() {
        JsonNode input = template.get("input");
        return input != null && input.isArray() ? input.size() : 1;
    }
}
