package io.routelens.task;

import io.routelens.chat.ChatRequest;
import io.routelens.chat.ChatResult;
import io.routelens.chat.Measurement;
import java.util.UUID;
import java.util.function.Consumer;

@FunctionalInterface
interface RequestStrategy {
    ChatResult execute(ChatRequest request, UUID grant, Consumer<Measurement> progress);
}
