package io.routelens.chat;

import java.io.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StreamResponseTest {
    @Test void frameCompletionDeterminesBatch() throws Exception {
        long[] clock = {0};
        var meter = new ObservationSession(() -> clock[0], ignored -> {});
        meter.start();
        String body = ChatAccessTest.FIRST_TEXT + ChatAccessTest.LAST_TEXT
                + ChatAccessTest.USAGE + ChatAccessTest.USAGE + ChatAccessTest.END;
        var input = new ByteArrayInputStream(body.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
            @Override public int read() {
                if (pos == 0 || pos == ChatAccessTest.FIRST_TEXT.length()-1) {
                    clock[0] = pos == 0 ? 100 : 800;
                    meter.readBatch();
                }
                return super.read();
            }
        };
        var result = new StreamResponse(meter, value -> false, value -> false, "m").read(input,1048576);
        assertEquals(ChatResult.Reason.OK,result.reason());
        var m = meter.finish(result);
        assertEquals(100,m.firstByteNs());
        assertEquals(800,m.firstTextNs());
        assertEquals(8,m.firstCharacters());
        assertEquals(1,m.batches());
        assertEquals("SINGLE_BATCH",m.characterReason());
        assertTrue(m.conflict());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"absent","repeated","changed","negative","inconsistent"})
    void finalDeclaration(String mode) throws Exception {
        String declaration = switch (mode) {
            case "absent" -> "";
            case "repeated" -> ChatAccessTest.USAGE.repeat(2);
            case "changed" -> ChatAccessTest.USAGE + "data: {\"choices\":[],\"usage\":{\"completion_tokens\":8}}\n\n";
            case "negative" -> ChatAccessTest.USAGE.replace("13","-1");
            default -> ChatAccessTest.USAGE.replace("\"completion_tokens\":13","\"completion_tokens\":13,\"total_tokens\":2");
        };
        String body = ChatAccessTest.FIRST_TEXT + ChatAccessTest.LAST_TEXT + declaration + ChatAccessTest.END;
        long[] clock = {0};
        var session = new ObservationSession(() -> clock[0], ignored -> {});
        session.start();
        var input = new ByteArrayInputStream(body.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
            @Override public int read() {
                if (pos == 0 || pos == ChatAccessTest.FIRST_TEXT.length()) {
                    clock[0]++;
                    session.readBatch();
                }
                return super.read();
            }
        };
        var r = new StreamResponse(session,v -> false,v -> false,"m").read(input,1048576);
        var m = session.finish(r);
        assertEquals(ChatResult.Reason.OK,r.reason());
        assertEquals(mode.equals("absent") ? "NO_USAGE" : "CONFLICT",m.tokenReason());
        assertNotNull(m.charactersPerSecond());
        assertNull(m.estimatedTokensPerSecond());
        assertEquals(r.answer().completionTokens(),m.completionTokens());
        if (mode.equals("changed")) {
            assertEquals(8L,m.completionTokens());
            assertNull(m.reasoningTokens());
        }
        if (mode.equals("negative")) assertNull(m.completionTokens());
    }

    @Test void splitBytes() throws Exception {
        String body = "\ufeff: comment\r\n\r\n"+
                "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\" \"}}]}\r\r"+
                "data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[],\"reasoning_content\":\"hidden\"}}]}\n\n"+
                "data: {\"choices\":[{\"index\":1,\"delta\":{\"content\":\"ignore\"}},\r\n"+
                "data: {\"index\":0,\"delta\":{\"content\":\"中文\"},\"finish_reason\":\"stop\"}]}\r\n\r\n"+
                "data: {\"choices\":[],\"usage\":{\"completion_tokens\":3,\"completion_tokens_details\":{\"reasoning_tokens\":0}}}\n\n"+
                "data: [DONE]\n\n";
        long[] n={0};
        var audit = new ObservationSessionTest.Recorder();
        var meter = new ObservationSession(() -> n[0],ignored -> {},
                new TimingObserver(),new UsageObserver(),false,audit);
        meter.start();
        var bytes=body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var input=new ByteArrayInputStream(bytes) {
            public int read() { n[0]++; meter.readBatch(); return super.read(); }
        };
        var result=new StreamResponse(meter,value -> false, value -> false,"m").read(input,1048576);
        assertEquals(" 中文",result.answer().text());
        assertEquals(3,result.answer().completionTokens());
        assertEquals(2,meter.finish(result).characters());
        assertEquals(1,meter.finish(result).batches());
        assertTrue(meter.finish(result).nonText());
        assertEquals(java.util.List.of(ProtocolEvent.Kind.THINKING,ProtocolEvent.Kind.TOOL,ProtocolEvent.Kind.OTHER),
                audit.events.stream().filter(ProtocolEvent.NonText.class::isInstance)
                        .map(e -> ((ProtocolEvent.NonText)e).kind()).toList());
        assertEquals(1,audit.events.stream().filter(ProtocolEvent.VisibleText.class::isInstance).count());
        assertFalse(audit.events.toString().contains("hidden"));
    }
}
