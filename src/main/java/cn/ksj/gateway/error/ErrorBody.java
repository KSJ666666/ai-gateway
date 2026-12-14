package cn.ksj.gateway.error;

import java.util.Objects;

/**
 * OpenAI 风格的错误体。
 */
public final class ErrorBody {
    private final Error error;

    /**
     *
     */
    public ErrorBody(Error error) {
        this.error = error;
    }

    public Error error() {
        return error;
    }

    @Override
    public boolean equals(Object obj) {
        if (obj == this) return true;
        if (obj == null || obj.getClass() != this.getClass()) return false;
        var that = (ErrorBody) obj;
        return Objects.equals(this.error, that.error);
    }

    @Override
    public int hashCode() {
        return Objects.hash(error);
    }

    @Override
    public String toString() {
        return "ErrorBody[" +
                "error=" + error + ']';
    }

    public record Error(String message, String type, String code, String param, String request_id) {
    }
}
