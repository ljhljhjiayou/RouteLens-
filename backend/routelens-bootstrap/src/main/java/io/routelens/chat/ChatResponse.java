package io.routelens.chat;

import com.fasterxml.jackson.databind.*;
import io.routelens.chat.ChatResult.Reason;
import static io.routelens.chat.ChatResult.Reason.*;
import static io.routelens.chat.ChatResult.State.RECEIVED;

final class ChatResponse {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);

    static ChatResult error(int status) {
        Reason reason = switch (status) {
            case 401 -> AUTHENTICATION;
            case 403 -> FORBIDDEN;
            case 429 -> LIMITED;
            default -> status >= 300 && status < 400 ? REDIRECT : status >= 500 ? SERVER : HTTP;
        };
        return new ChatResult(RECEIVED, reason, status, null);
    }

    static ChatResult decode(ChatRequest request, byte[] data, Grants.Lease lease) {
        try {
            var root = JSON.readTree(data);
            var choice = root.path("choices").path(0);
            var message = choice.path("message");
            String text = message.path("content").textValue();
            String model = root.path("model").textValue();
            String finish = choice.path("finish_reason").textValue();
            if (lease.contaminated(text) || lease.contaminated(model) || lease.contaminated(finish)
                    || lease.contaminated(request.model()) || lease.contaminated(root.path("usage").toString()))
                return new ChatResult(RECEIVED, UNSAFE, 200, null);
            if ("assistant".equals(message.path("role").textValue()) && text != null && !text.isBlank()) {
                var usage = root.path("usage");
                var answer = new ChatResult.Answer("chat.completions", request.model(), model, text, finish,
                        count(usage.path("prompt_tokens")), count(usage.path("completion_tokens")),
                        count(usage.path("total_tokens")));
                return new ChatResult(RECEIVED, OK, 200, answer);
            }
        } catch (java.io.IOException ignored) {
            // Jackson exceptions can contain fragments of untrusted text.
        }
        return new ChatResult(RECEIVED, PROTOCOL, 200, null);
    }

    private static Long count(JsonNode node) {
        return node.isIntegralNumber() && node.canConvertToLong() && node.longValue() >= 0 ? node.longValue() : null;
    }
}
