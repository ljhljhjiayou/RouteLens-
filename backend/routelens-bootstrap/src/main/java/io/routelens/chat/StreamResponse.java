package io.routelens.chat;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.*;
import java.util.function.Predicate;
import static io.routelens.chat.ChatResult.Reason.*;
import static io.routelens.chat.ChatResult.State.*;

final class StreamResponse {
    private final ObservationSession meter;
    private final Predicate<String> contaminated;
    private final String requested;
    private final StringBuilder text = new StringBuilder();
    private String model, finish;
    private final Predicate<String> checkDelta;
    private boolean visible, unsafe, inputConflict, outputConflict, globalConflict;
    private Long input,output;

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
        return SseReader.read(in,limit,(event,payload) -> event.equals("error") ? failed(SERVER) : dispatch(payload));
    }

    private ChatResult dispatch(String payload) throws IOException {
        if (payload.isEmpty()) return null;
        if (payload.equals("[DONE]")) {
            if (!globalConflict) meter.declare(inputConflict?null:input,outputConflict?null:output);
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
        // 观察器保留原整体口径，结算独立判断两维。只在 DONE 时确认声明。
        inputConflict |= usage.has("prompt_tokens") && (p==null || input!=null && !input.equals(p));
        outputConflict |= usage.has("completion_tokens") && (c==null || output!=null && !output.equals(c))
                || r!=null && c!=null && r>c;
        if (p!=null) input=p;
        if (c!=null) output=c;
        globalConflict |= !usage.isObject() || t!=null && (input!=null && input>t ||
                output!=null && (output>t || input!=null && input!=t-output));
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
