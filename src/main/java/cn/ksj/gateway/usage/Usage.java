package cn.ksj.gateway.usage;

/** 一次请求消耗的 Token 数，以及这个数字的来源。 */
public record Usage(int promptTokens, int completionTokens, int totalTokens, Source source) {

    public enum Source {
        /** 供应商在响应里返回了 usage。 */
        PROVIDER,
        /** 供应商没有返回 usage，按字符数估算。 */
        ESTIMATED,
        /** 请求失败或已取消，且无法估算。 */
        NONE
    }

    public static final Usage NONE = new Usage(0, 0, 0, Source.NONE);

    public static Usage of(int prompt, int completion, Source source) {
        return new Usage(prompt, completion, prompt + completion, source);
    }
}
