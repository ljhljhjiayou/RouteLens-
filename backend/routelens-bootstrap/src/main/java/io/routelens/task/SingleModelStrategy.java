package io.routelens.task;

import io.routelens.chat.ChatAccess;
import io.routelens.chat.ChatRequest;
import java.util.UUID;
import io.routelens.chat.ChatResult;
import io.routelens.chat.Measurement;
import java.util.function.Consumer;

/** Called once after intent commits. Only settlement can be retried. */
record SingleModelStrategy(ChatAccess chat) implements RequestStrategy {
    static void check(ChatRequest request) {
        switch (request.scope().protocol()) {
            case CHAT -> request.validateSize();
            case RESPONSES, MESSAGES -> {
                if (!request.stream()) throw new IllegalArgumentException("Stream required");
                request.validateSize();
            }
        }
    }

    @Override public ChatResult execute(ChatRequest request,UUID grant,Consumer<Measurement> progress,
                                        java.util.function.LongSupplier remaining) {
        return chat.execute(grant,request,progress,remaining);
    }

    @Override public ChatResult execute(ChatRequest request, UUID grant, Consumer<Measurement> progress) {
        return request.stream() ? chat.execute(grant,request,progress) : chat.execute(grant,request);
    }
}
