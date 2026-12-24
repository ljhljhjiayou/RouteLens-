package io.routelens.chat;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.*;
import static io.routelens.chat.ChatResult.Reason.*;
import static io.routelens.chat.ChatResult.State.RECEIVED;

/** Shared single-turn policy. Adapters see decoded frames, never a socket or credential. */
final class NativeStream {
    interface Adapter {
        ChatResult.Reason accept(String type, JsonNode frame) throws IOException;
    }

    private final ChatRequest request;
    private final ObservationSession session;
    private final Grants.Lease lease;
    private final NativeUsage usage;
    private final Adapter adapter;
    private final StringBuilder text = new StringBuilder();
    private boolean visible, complete, unsafe;
    private String model, finish;

    NativeStream(ChatRequest request, ObservationSession session, Grants.Lease lease) {
        this.request = request;
        this.session = session;
        this.lease = lease;
        usage = new NativeUsage(request.scope().protocol());
        adapter = switch (request.scope().protocol()) {
            case RESPONSES -> new ResponsesStream(this);
            case MESSAGES -> new MessagesStream(this);
            default -> throw new IllegalArgumentException();
        };
    }

    ChatResult read(InputStream input, int limit) throws IOException {
        ChatResult result;
        try { result = SseReader.read(input,limit,this::frame); }
        finally { usage.publish(session,complete); }
        if (unsafe) return new ChatResult(result.state(),UNSAFE,200,null);
        if (result.reason() != OK) return result;
        String answer = text.toString();
        if (lease.contaminated(answer)) return received(UNSAFE);
        if (!visible) return received(NO_VISIBLE_TEXT);
        var u = session.declaration();
        return new ChatResult(RECEIVED,OK,200,new ChatResult.Answer(request.scope().protocol().id,
                request.model(),model,answer,finish,u.prompt(),u.completion(),u.total()));
    }

    private static ChatResult received(ChatResult.Reason reason) {
        return new ChatResult(RECEIVED,reason,200,null);
    }

    private ChatResult frame(String event,String data) throws IOException {
        if (data.isEmpty() || data.equals("[DONE]")) return event.equals("error") ? received(SERVER) : null;
        JsonNode node = ChatResponse.JSON.readTree(data);
        String type = required(node,"type");
        require(event.isEmpty() || event.equals("message") || event.equals(type));
        if (type.equals("error")) return received(SERVER);
        var reason = adapter.accept(type,node);
        return reason == null ? null : received(reason);
    }

    static void require(boolean condition) throws IOException {
        if (!condition) throw new IOException("Invalid frame");
    }

    static String required(JsonNode node,String field) throws IOException {
        String value = node.path(field).textValue();
        require(value != null && !value.isBlank());
        return value;
    }

    static int index(JsonNode node,String field) throws IOException {
        var value = node.path(field);
        require(value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 0);
        return value.intValue();
    }

    void model(JsonNode node) throws IOException {
        if (!node.hasNonNull("model")) return;
        String value = required(node,"model");
        if (lease.responseEcho(value)) unsafe = true;
        else {
            require(model == null || model.equals(value));
            model = value;
        }
    }

    void delta(JsonNode value) throws IOException {
        require(value.isTextual());
        String part = value.textValue();
        if (!unsafe && lease.checkDelta(part)) {
            unsafe = true;
            text.setLength(0);
        }
        if (!unsafe) text.append(part);
        int count = StreamResponse.visibleCharacters(part);
        visible |= count > 0;
        session.text(count);
    }

    void nonText(ProtocolEvent.Kind kind) { session.nonText(kind); }

    void counts(JsonNode node,boolean initial) {
        if (node.hasNonNull("usage")) {
            var value = node.get("usage");
            if (lease.responseEcho(value.toString())) unsafe = true;
            else usage.update(value,initial);
        }
    }

    ChatResult.Reason terminal(String stop, ChatResult.Reason reason) {
        complete = true;
        finish = stop;
        session.finishObserved();
        return reason;
    }
}
