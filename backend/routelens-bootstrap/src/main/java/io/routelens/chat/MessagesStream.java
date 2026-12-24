package io.routelens.chat;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import static io.routelens.chat.ChatResult.Reason.*;
import static io.routelens.chat.NativeStream.*;
import static io.routelens.chat.ProtocolEvent.Kind.*;

final class MessagesStream implements NativeStream.Adapter {
    private final NativeStream stream;
    private int index;
    private boolean started, ending;
    private String block, stop;

    MessagesStream(NativeStream stream) { this.stream = stream; }

    @Override public ChatResult.Reason accept(String type, JsonNode frame) throws IOException {
        switch (type) {
            case "message_start" -> {
                var message = frame.path("message");
                require(!started && "assistant".equals(message.path("role").textValue()));
                started = true;
                stream.model(message);
                stream.counts(message,true);
            }
            case "content_block_start" -> {
                require(started && !ending && block == null && index(frame,"index") == index);
                block = required(frame.path("content_block"),"type");
                switch (block) {
                    case "text" -> { }
                    case "thinking","redacted_thinking" -> stream.nonText(THINKING);
                    case "tool_use","server_tool_use" -> stream.nonText(TOOL);
                    default -> stream.nonText(OTHER);
                }
            }
            case "content_block_delta" -> {
                require(block != null && index(frame,"index") == index);
                var delta = frame.path("delta");
                switch (required(delta,"type")) {
                    case "text_delta" -> {
                        require(block.equals("text"));
                        stream.delta(delta.path("text"));
                    }
                    case "thinking_delta","signature_delta" -> require(block.equals("thinking"));
                    case "input_json_delta" -> require(block.equals("tool_use") || block.equals("server_tool_use"));
                    default -> stream.nonText(OTHER);
                }
            }
            case "content_block_stop" -> {
                require(block != null && index(frame,"index") == index);
                block = null;
                index++;
            }
            case "message_delta" -> {
                require(started && block == null);
                ending = true;
                var delta = frame.path("delta");
                require(delta.isObject());
                if (delta.hasNonNull("stop_reason")) {
                    String next = required(delta,"stop_reason");
                    require(stop == null || stop.equals(next));
                    stop = next;
                }
                stream.counts(frame,false);
            }
            case "message_stop" -> {
                require(started && block == null && stop != null);
                return stream.terminal(stop,switch (stop) {
                    case "end_turn","stop_sequence" -> OK;
                    case "max_tokens","model_context_window_exceeded" -> TRUNCATED;
                    case "tool_use" -> TOOL_REQUIRED;
                    case "pause_turn" -> CONTINUATION_REQUIRED;
                    case "refusal" -> REFUSED;
                    default -> UNSUPPORTED_STOP;
                });
            }
            default -> { /* ping and unrelated extensions carry no evidence */ }
        }
        return null;
    }
}
