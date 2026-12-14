package cn.ksj.gateway.chat;

import cn.ksj.gateway.error.GatewayException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatRequestParserTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private static ChatRequest parse(ObjectMapper mapper, String json) {
        return ChatRequestParser.parse(json.getBytes(StandardCharsets.UTF_8), mapper);
    }

    @Test
    void parsesModelStreamAndKeepsUnknownFields() {
        ChatRequest request = parse(mapper, """
                {"model":"general","messages":[{"role":"user","content":"hi"}],"temperature":0.7,"max_tokens":50}
                """);
        assertEquals("general", request.virtualModel());
        assertFalse(request.stream());
        byte[] body = request.bodyFor("deepseek-chat", true);
        JsonNode node = assertJson(mapper, body);
        assertEquals("deepseek-chat", node.get("model").asText());
        assertEquals(0.7, node.get("temperature").asDouble());
        assertEquals(50, node.get("max_tokens").asInt());
        assertFalse(node.has("stream_options"), "non-streaming requests must not get stream_options");
    }

    @Test
    void streamingRequestGetsIncludeUsageOnlyWhenMissing() {
        ChatRequest request = parse(mapper, """
                {"model":"general","stream":true,"messages":[{"role":"user","content":"hi"}]}
                """);
        assertTrue(request.stream());
        JsonNode node = assertJson(mapper, request.bodyFor("qwen-plus", true));
        assertTrue(node.path("stream_options").path("include_usage").asBoolean());

        JsonNode untouched = assertJson(mapper, request.bodyFor("qwen-plus", false));
        assertFalse(untouched.has("stream_options"), "forceStreamUsage=false must leave the body alone");

        ChatRequest explicit = parse(mapper, """
                {"model":"general","stream":true,"stream_options":{"include_usage":false},"messages":[{"role":"user","content":"hi"}]}
                """);
        assertFalse(assertJson(mapper, explicit.bodyFor("qwen-plus", true)).path("stream_options").path("include_usage").asBoolean(),
                "an explicit client choice is never overridden");
    }

    @Test
    void promptTextHandlesStringAndArrayContent() {
        ChatRequest request = parse(mapper, """
                {"model":"general","messages":[
                  {"role":"system","content":"you are helpful"},
                  {"role":"user","content":[{"type":"text","text":"hello"},{"type":"image_url","image_url":{"url":"x"}}]}]}
                """);
        assertEquals("you are helpfulhello", request.promptText());
    }

    @Test
    void rejectsInvalidBodies() {
        assertThrows(GatewayException.class, () -> parse(mapper, "not json"));
        assertThrows(GatewayException.class, () -> parse(mapper, "[]"));
        assertThrows(GatewayException.class, () -> parse(mapper, "{\"messages\":[]}"));
        assertThrows(GatewayException.class, () -> parse(mapper, "{\"model\":\"general\"}"));
        assertThrows(GatewayException.class, () -> parse(mapper, "{\"model\":\"general\",\"messages\":[]}"));
        assertThrows(GatewayException.class, () -> parse(mapper, "{\"model\":\"general\",\"messages\":[{}],\"stream\":\"yes\"}"));
        GatewayException ex = assertThrows(GatewayException.class, () -> parse(mapper, "{}"));
        assertEquals(400, ex.getStatus());
        assertEquals("invalid_request", ex.getCode());
    }

    private static JsonNode assertJson(ObjectMapper mapper, byte[] body) {
        try {
            JsonNode node = mapper.readTree(body);
            assertTrue(node instanceof ObjectNode);
            return node;
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
