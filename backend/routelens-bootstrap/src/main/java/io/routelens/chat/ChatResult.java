package io.routelens.chat;

public record ChatResult(State state, Reason reason, Integer status, Answer answer) {
    public enum State { UNSENT, RECEIVED, UNKNOWN }
    public enum Reason {
        OK, INVALID, NEED_AUTH, CAPACITY, CANCELLED, EXPIRED, TARGET, TLS, CONNECTION,
        REDIRECT, AUTHENTICATION, FORBIDDEN, LIMITED, SERVER, HTTP, PROTOCOL, TOO_LARGE, TIMEOUT, UNSAFE
    }
    public record Answer(String protocol, String requestedModel, String returnedModel,
                         String text, String finishReason, Long promptTokens, Long completionTokens, Long totalTokens) {
        @Override public String toString() { return "Answer[private]"; }
    }
}
