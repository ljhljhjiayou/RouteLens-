package io.routelens.chat;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.function.Predicate;
import static io.routelens.chat.ChatResult.Reason.*;
import static io.routelens.chat.ChatResult.State.*;

final class StreamResponse {
    private final StreamMeter meter;
    private final Predicate<String> contaminated;
    private final String requested;
    private final StringBuilder text = new StringBuilder();
    private final StringBuilder data = new StringBuilder();
    private String model, finish;
    private Long prompt, total;
    private boolean error, usageSeen;

    StreamResponse(StreamMeter meter, Predicate<String> contaminated, String requested) {
        this.meter = meter;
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
            if (contaminated.test(answer) || contaminated.test(requested)) return failed(UNSAFE);
            if (meter.snapshot("PENDING").firstTextNs() == null) return failed(NO_VISIBLE_TEXT);
            if (finish == null || finish.isBlank())
                return failed(PROTOCOL);
            return new ChatResult(RECEIVED,OK,200,new ChatResult.Answer("chat.completions",requested,
                    model,answer,finish,prompt,meter.completion,total));
        }
        JsonNode root = ChatResponse.JSON.readTree(payload);
        if (root.hasNonNull("error")) return failed(SERVER);
        if (root.hasNonNull("model")) {
            model = root.get("model").textValue();
            if (contaminated.test(model)) return failed(UNSAFE);
        }
        var usage = root.path("usage");
        if (usage.isObject()) {
            if (contaminated.test(usage.toString())) return failed(UNSAFE);
            recordUsage(usage);
        }
        if (!root.path("choices").isArray()) return failed(PROTOCOL);
        for (var choice : root.path("choices")) {
            if (!choice.path("index").isIntegralNumber()) return failed(PROTOCOL);
            if (!choice.path("index").asText().equals("0")) { meter.nonText=true; continue; }
            var delta = choice.path("delta");
            if (delta.hasNonNull("role") && !"assistant".equals(delta.get("role").textValue()))
                return failed(PROTOCOL);
            if (delta.hasNonNull("thinking") || delta.hasNonNull("tool_calls") || delta.hasNonNull("reasoning_content")
                    || delta.hasNonNull("reasoning") || delta.hasNonNull("function_call")
                    || delta.hasNonNull("audio") || delta.hasNonNull("refusal")) meter.nonText=true;
            if (delta.hasNonNull("content")) {
                String value = delta.get("content").textValue();
                if (value == null || finish != null) return failed(PROTOCOL);
                text.append(value);
                meter.text(value);
            }
            if (choice.hasNonNull("finish_reason")) {
                if (finish != null) return failed(PROTOCOL);
                finish = choice.get("finish_reason").textValue();
                if ("tool_calls".equals(finish) || "function_call".equals(finish)) meter.nonText=true;
                if (contaminated.test(finish)) return failed(UNSAFE);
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
        if (usageSeen || c == null || t != null && (c > t || p != null && p != t-c)
                || usage.has("prompt_tokens") && p == null || usage.has("total_tokens") && t == null)
            meter.conflict = true;
        if (details.path("audio_tokens").asLong() > 0 || details.path("rejected_prediction_tokens").asLong() > 0)
            meter.nonText = true;
        usageSeen = true;
        prompt=p;
        total=t;
        meter.completion=c;
        meter.reasoning=r;
    }
}
