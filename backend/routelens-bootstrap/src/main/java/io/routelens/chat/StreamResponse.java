package io.routelens.chat;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.function.Predicate;
import static io.routelens.chat.ChatResult.Reason.*;
import static io.routelens.chat.ChatResult.State.*;

final class StreamResponse {
    private final ObservationSession meter;
    private final Predicate<String> contaminated;
    private final String requested;
    private final StringBuilder text = new StringBuilder();
    private final StringBuilder data = new StringBuilder();
    private String model, finish;
    private final Predicate<String> checkDelta;
    private boolean error, visible, unsafe;

    StreamResponse(ObservationSession meter, Predicate<String> contaminated, Predicate<String> checkDelta, String requested) {
        this.meter = meter;
        this.checkDelta = checkDelta;
        this.contaminated = contaminated;
        this.requested = requested;
    }

    private ChatResult failed(ChatResult.Reason reason) {
        return new ChatResult(RECEIVED,reason,200,null);
    }

    ChatResult read(InputStream in, int limit) throws IOException {
        var line = new ByteArrayOutputStream();
        boolean cr = false, first = true;
        // Only HttpCore buffers input. Never prefetch the next batch before dispatching a delimiter.
        for (int size=0;;size++) {
            int c;
            try { c = in.read(); }
            catch (java.net.SocketTimeoutException timeout) { throw timeout; }
            catch (IOException broken) { return new ChatResult(UNKNOWN,INCOMPLETE_STREAM,200,null); }
            if (c == -1) return new ChatResult(UNKNOWN,size == 0 ? EMPTY_BODY : INCOMPLETE_STREAM,200,null);
            if (size >= limit) return new ChatResult(UNKNOWN,TOO_LARGE,200,null);
            if (cr && c == '\n') { cr = false; continue; }
            cr = c == '\r';
            if (!cr && c != '\n') { line.write(c); continue; }
            try {
                String value = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(line.toByteArray())).toString();
                if (first && value.startsWith("\uFEFF")) value = value.substring(1);
                first = false;
                line.reset();
                if (value.isEmpty()) {
                    if (error) return failed(SERVER);
                    if (!data.isEmpty()) {
                        var result = dispatch(data.toString().strip());
                        if (result != null) return result;
                        data.setLength(0);
                    }
                } else {
                    int colon = value.indexOf(':');
                    String field = colon < 0 ? value : value.substring(0,colon);
                    String content = colon < 0 ? "" : value.substring(colon+1);
                    if (content.startsWith(" ")) content = content.substring(1);
                    if (field.equals("data")) data.append(content).append('\n');
                    if (field.equals("event")) error = content.equals("error");
                }
            } catch (IOException invalid) {
                return failed(PROTOCOL);
            }
        }
    }

    private ChatResult dispatch(String payload) throws IOException {
        if (payload.isEmpty()) return null;
        if (payload.equals("[DONE]")) {
            String answer = text.toString();
            if (unsafe || contaminated.test(answer) || contaminated.test(requested)) return failed(UNSAFE);
            if (!visible) return failed(NO_VISIBLE_TEXT);
            if (finish == null || finish.isBlank())
                return failed(PROTOCOL);
            var usage = meter.declaration();
            return new ChatResult(RECEIVED,OK,200,new ChatResult.Answer("chat.completions",requested,
                    model,answer,finish,usage.prompt(),usage.completion(),usage.total()));
        }
        JsonNode root = ChatResponse.JSON.readTree(payload);
        if (root.hasNonNull("error")) return failed(SERVER);
        if (root.hasNonNull("model")) {
            model = root.get("model").textValue();
            if (contaminated.test(model)) return failed(UNSAFE);
        }
        var usage = root.path("usage");
        if (!usage.isMissingNode() && !usage.isNull()) {
            if (contaminated.test(usage.toString())) return failed(UNSAFE);
            recordUsage(usage);
        }
        if (!root.path("choices").isArray()) return failed(PROTOCOL);
        for (var choice : root.path("choices")) {
            if (!choice.path("index").isIntegralNumber()) return failed(PROTOCOL);
            if (!choice.path("index").asText().equals("0")) { meter.nonText(ProtocolEvent.Kind.OTHER); continue; }
            var delta = choice.path("delta");
            if (delta.hasNonNull("role") && !"assistant".equals(delta.get("role").textValue()))
                return failed(PROTOCOL);
            if (delta.hasNonNull("thinking") || delta.hasNonNull("reasoning_content") || delta.hasNonNull("reasoning"))
                meter.nonText(ProtocolEvent.Kind.THINKING);
            if (delta.hasNonNull("tool_calls") || delta.hasNonNull("function_call"))
                meter.nonText(ProtocolEvent.Kind.TOOL);
            if (delta.hasNonNull("audio") || delta.hasNonNull("refusal"))
                meter.nonText(ProtocolEvent.Kind.OTHER);
            if (delta.hasNonNull("content")) {
                String value = delta.get("content").textValue();
                if (value == null || finish != null) return failed(PROTOCOL);
                if (!unsafe && checkDelta.test(value)) {
                    unsafe = true;
                    text.setLength(0);
                }
                if (!unsafe) text.append(value);
                int size = visibleCharacters(value);
                visible |= size > 0;
                meter.text(size);
            }
            if (choice.hasNonNull("finish_reason")) {
                if (finish != null) return failed(PROTOCOL);
                finish = choice.get("finish_reason").textValue();
                if ("tool_calls".equals(finish) || "function_call".equals(finish)) meter.nonText(ProtocolEvent.Kind.TOOL);
                if (contaminated.test(finish)) return failed(UNSAFE);
                meter.finishObserved();
            }
        }
        return null;
    }

    private void recordUsage(JsonNode usage) {
        Long p = ChatResponse.count(usage.path("prompt_tokens"));
        Long c = ChatResponse.count(usage.path("completion_tokens"));
        Long t = ChatResponse.count(usage.path("total_tokens"));
        var details = usage.path("completion_tokens_details");
        Long r = ChatResponse.count(details.path("reasoning_tokens"));
        Long audio = ChatResponse.count(details.path("audio_tokens"));
        Long rejected = ChatResponse.count(details.path("rejected_prediction_tokens"));
        boolean invalid = c == null || t != null && (c > t || p != null && p != t-c)
                || usage.has("prompt_tokens") && p == null || usage.has("total_tokens") && t == null
                || details.has("reasoning_tokens") && r == null || r != null && r > c
                || details.has("audio_tokens") && audio == null || details.has("rejected_prediction_tokens") && rejected == null;
        meter.usage(new ProtocolEvent.Usage(p,c,t,r,invalid,
                audio != null && audio > 0 || rejected != null && rejected > 0));
    }

    static int visibleCharacters(String value) {
        return (int)value.codePoints().filter(c -> !Character.isSpaceChar(c)
                && !Character.isWhitespace(c) && !Character.isISOControl(c)
                && Character.getType(c) != Character.FORMAT).count();
    }
}
