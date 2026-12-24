package io.routelens.chat;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import static io.routelens.chat.ChatResult.Reason.*;
import static io.routelens.chat.ChatResult.State.*;

/** The sole reader. A null frame result means continue with the same stream. */
final class SseReader {
    interface Handler {
        ChatResult frame(String event, String payload) throws IOException;
    }

    static ChatResult read(InputStream in, int limit, Handler handler) throws IOException {
        String event = "";
        var data = new StringBuilder();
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
                    if (!data.isEmpty() || event.equals("error")) {
                        var result = handler.frame(event,data.toString().strip());
                        if (result != null) return result;
                        data.setLength(0);
                    }
                    event = "";
                } else {
                    int colon = value.indexOf(':');
                    String field = colon < 0 ? value : value.substring(0,colon);
                    String content = colon < 0 ? "" : value.substring(colon+1);
                    if (content.startsWith(" ")) content = content.substring(1);
                    if (field.equals("data")) data.append(content).append('\n');
                    if (field.equals("event")) event = content;
                }
            } catch (IOException invalid) {
                return new ChatResult(RECEIVED,PROTOCOL,200,null);
            }
        }
    }
}
