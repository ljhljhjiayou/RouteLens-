package io.routelens.chat;

public record ChatResult(State state, Reason reason, Integer status, Answer answer, Measurement measurement,Declared declared) {
    public record Declared(Long input,Long output) {
        static final Declared NONE=new Declared(null,null);
    }
    public ChatResult(State state,Reason reason,Integer status,Answer answer,Measurement measurement) {
        this(state,reason,status,answer,measurement,Declared.NONE);
    }
    public ChatResult(State state, Reason reason, Integer status, Answer answer) {
        this(state,reason,status,answer,Measurement.missing("NOT_APPLICABLE"));
    }
    public enum State { UNSENT, RECEIVED, UNKNOWN }
    public enum Reason {
        OK, PLAN_EXPIRED, INVALID, NEED_AUTH, CAPACITY, CANCELLED, EXPIRED, TARGET, TLS, CONNECTION,
        RESPONSE_FAILED, RESPONSE_INCOMPLETE, TRUNCATED, TOOL_REQUIRED, CONTINUATION_REQUIRED, REFUSED, UNSUPPORTED_STOP,
        REDIRECT, AUTHENTICATION, FORBIDDEN, LIMITED, SERVER, HTTP, PROTOCOL, NO_VISIBLE_TEXT, EMPTY_BODY, INCOMPLETE_STREAM, TOO_LARGE, TIMEOUT, UNSAFE
    }
    public record Answer(String protocol, String requestedModel, String returnedModel,
                         String text, String finishReason, Long promptTokens, Long completionTokens, Long totalTokens) {
        @Override public String toString() { return "Answer[private]"; }
    }
}
