package cn.ksj.gateway.chat;

import cn.ksj.gateway.error.GatewayException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;

/** 解析并校验调用方请求体。网关只读懂 model / messages / stream 三个字段，其余字段不解释、不丢弃。 */
public final class ChatRequestParser {

    private ChatRequestParser() {
    }

    public static ChatRequest parse(byte[] body, ObjectMapper objectMapper) {
        if (body == null || body.length == 0) {
            throw GatewayException.badRequest("Request body is empty.");
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(body);
        } catch (IOException e) {
            throw GatewayException.badRequest("Request body is not valid JSON.");
        }
        if (root == null || !root.isObject()) {
            throw GatewayException.badRequest("Request body must be a JSON object.");
        }
        JsonNode model = root.get("model");
        if (model == null || !model.isTextual() || model.asText().isBlank()) {
            throw GatewayException.badRequest("'model' is required and must be a non-empty string.");
        }
        JsonNode messages = root.get("messages");
        if (messages == null || !messages.isArray() || messages.isEmpty()) {
            throw GatewayException.badRequest("'messages' is required and must be a non-empty array.");
        }
        JsonNode streamNode = root.get("stream");
        if (streamNode != null && !streamNode.isNull() && !streamNode.isBoolean()) {
            throw GatewayException.badRequest("'stream' must be a boolean.");
        }
        boolean stream = streamNode != null && streamNode.asBoolean(false);
        ObjectNode template = (ObjectNode) root;
        return new ChatRequest(model.asText(), stream, template, ChatRequest.extractPromptText((ArrayNode) messages));
    }
}
