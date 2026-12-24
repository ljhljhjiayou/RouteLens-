package io.routelens.task;

import io.routelens.chat.ChatRequest;
import io.routelens.chat.ChatResult;
import io.routelens.chat.Measurement;
import java.util.UUID;
import java.util.function.Consumer;

@FunctionalInterface
interface RequestStrategy {
    default ChatResult execute(ChatRequest request,UUID grant,Consumer<Measurement> progress,
                               java.util.function.LongSupplier remaining) {
        return execute(request,grant,progress);
    }
    ChatResult execute(ChatRequest request, UUID grant, Consumer<Measurement> progress);
}
