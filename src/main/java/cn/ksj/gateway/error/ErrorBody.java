package cn.ksj.gateway.error;

/** OpenAI 风格的错误体。 */
public record ErrorBody(Error error) {
    public record Error(String message, String type, String code, String param, String request_id) {
    }
}
