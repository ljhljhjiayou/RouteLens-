package io.routelens.chat;

import java.io.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static io.routelens.chat.ChatResult.Reason.*;
import static io.routelens.chat.Protocol.*;
import static io.routelens.chat.ProtocolSamples.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class NativeStreamTest {
    record Sample(ChatResult result,Measurement m) {}

    private Sample run(Protocol p,String prefix,String first,String second,String tail,ChatResult.Reason expected)
            throws IOException {
        var grants = new Grants(() -> 0L,1,100);
        var scope = new ChatRequest.Scope("user:1","t","https://relay.example/v1",p);
        var lease = grants.claim(grants.register(scope,"fixture-secret".toCharArray()),scope);
        var audit = new ObservationSessionTest.Recorder();
        long[] now = {0};
        var session = new ObservationSession(() -> now[0],v -> {},new TimingObserver(),new UsageObserver(),false,audit);
        session.start();
        int a = prefix.getBytes(UTF_8).length, b = a+first.getBytes(UTF_8).length, c = b+second.getBytes(UTF_8).length;
        var input = new ByteArrayInputStream((prefix+first+second+tail).getBytes(UTF_8)) {
            @Override public int read() {
                if (pos > 0 && buf[pos-1] == (byte)0xe6) {
                    now[0] = 900_000_000L; // first byte of 测 was in the previous batch
                    session.readBatch();
                }
                if (pos < count && (pos == 0 || pos == a || pos == b || pos == c)) {
                    now[0] = (pos == 0 ? 100 : pos == a ? 800 : pos == b ? 1300 : 1600)*1_000_000L;
                    session.readBatch();
                }
                return super.read();
            }
        };
        var result = new NativeStream(new ChatRequest(scope,"m","q",true),session,lease).read(input,1048576);
        var m = session.finish(result);
        assertSame(m,session.finish(result));
        assertEquals(expected,result.reason());
        assertEquals(expected == INCOMPLETE_STREAM ? ChatResult.State.UNKNOWN : ChatResult.State.RECEIVED,result.state());
        assertEquals(expected == OK,result.answer()!=null);
        assertEquals(p,m.evidence().protocol());
        assertTrue(audit.events.getLast() instanceof ProtocolEvent.Terminal);
        assertEquals(1,audit.events.stream().filter(ProtocolEvent.Terminal.class::isInstance).count());
        assertTrue(audit.events.stream().filter(ProtocolEvent.Usage.class::isInstance).count()<=1);
        assertFalse(audit.events.toString().contains("abc"));
        if (expected != OK) {
            assertNull(m.charactersPerSecond());
            assertNull(m.estimatedTokensPerSecond());
        }
        return new Sample(result,m);
    }

    private Sample standard(Protocol p,String end,ChatResult.Reason reason) throws IOException {
        return run(p,start(p),text(p,"abc"),text(p,"12345"),close(p)+end,reason);
    }

    @ParameterizedTest @EnumSource(value=Protocol.class,names={"RESPONSES","MESSAGES"})
    void timing(Protocol p) throws Exception {
        var sample = standard(p,end(p),OK);
        var m = sample.m();
        assertEquals(100_000_000L,m.firstByteNs());
        assertEquals(800_000_000L,m.firstTextNs());
        assertEquals(1_300_000_000L,m.lastTextNs());
        assertEquals(10.0,m.charactersPerSecond());
        assertEquals(13L,m.completionTokens());
        assertTrue(m.evidence().finalOutput());
        assertEquals(10L,m.evidence().input());
        assertFalse(m.conflict());
        var answer = sample.result().answer();
        assertEquals("abc12345",answer.text());
        assertEquals(m.completionTokens(),answer.completionTokens());
        if (p == RESPONSES) {
            assertEquals(4L,m.evidence().cached());
            assertEquals(10L,answer.promptTokens());
            assertEquals(23L,answer.totalTokens());
            assertEquals(0L,m.reasoningTokens());
            assertEquals(10.0,m.estimatedTokensPerSecond());
        } else {
            assertEquals(2L,m.evidence().cacheCreation());
            assertEquals(3L,m.evidence().cached());
            assertEquals(15L,answer.promptTokens());
            assertNull(answer.totalTokens());
            assertNull(m.reasoningTokens());
            assertNull(m.estimatedTokensPerSecond());
            assertEquals("NON_TEXT_OR_UNKNOWN",m.tokenReason());
        }
    }

    @ParameterizedTest @EnumSource(value=Protocol.class,names={"RESPONSES","MESSAGES"})
    void framing(Protocol p) throws Exception {
        String first = text(p,"测").replace("{","{\ndata: ").replace("\n","\r\n");
        String extra = ": heartbeat\r\r"+frame("ping","")+frame("extension",",'text':'ignored','usage':{}");
        var sample = run(p,"\uFEFF"+extra+start(p),first+text(p,"字"),"",close(p)+end(p),OK);
        assertEquals("测字",sample.result().answer().text());
        assertEquals(900_000_000L,sample.m().firstTextNs());
        assertEquals(1,sample.m().batches());
        assertEquals("SINGLE_BATCH",sample.m().characterReason());
        String split = text(p,"abc");
        assertEquals(1_300_000_000L,run(p,start(p),split.substring(0,split.length()-1),"\n",
                close(p)+end(p),OK).m().firstTextNs());
        run(p,start(p),text(p,"abc").replaceFirst("event: .*","event: ping"),"","",PROTOCOL);
        run(p,start(p),"","",close(p)+end(p),NO_VISIBLE_TEXT);
        standard(p,"data: [DONE]\n\n",INCOMPLETE_STREAM);
        standard(p,frame("error",",'error':{'message':'private'}"),SERVER);
        assertNull(run(p,start(p).replace(",\"model\":\"returned\"",""),text(p,"abc"),"",
                close(p)+end(p),OK).result().answer().returnedModel());
    }

    @ParameterizedTest @EnumSource(value=Protocol.class,names={"RESPONSES","MESSAGES"})
    void unsafeMetadataAndSplitBlocks(Protocol p) throws Exception {
        run(p,start(p).replace("returned","fixture-secret"),text(p,"abc"),"",close(p)+end(p),UNSAFE);
        String field = p == RESPONSES ? "content_index" : "index";
        String first = p == RESPONSES ? DONE : close(p);
        String second = (p == RESPONSES ? CONTENT : BLOCK)+text(p,"secret")+close(p);
        run(p,start(p),text(p,"fixture-"),first+second.replace(field+"\":0",field+"\":1"),end(p),UNSAFE);
    }

    @Test void responses() throws Exception {
        var p = RESPONSES;
        for (String kind : List.of("reasoning","function_call")) {
            String item = ",'output_index':0,'item':{'type':'"+kind+"','id':'hidden'}";
            String prefix = CREATED+frame("response.output_item.added",item)+frame("response.output_item.done",item);
            String message = (OPEN+CONTENT+text(p,"abc")+DONE+(CONTENT+text(p,"12345")+close(p))
                    .replace("content_index\":0","content_index\":1")).replace("output_index\":0","output_index\":1");
            var sample = run(p,prefix,message,"",response("completed",COUNTS+",'output':[{'text':'abc12345'}]"),OK);
            assertEquals("abc12345",sample.result().answer().text());
            assertTrue(sample.m().nonText());
        }
        assertEquals(13L,standard(p,response("failed",COUNTS),RESPONSE_FAILED).m().completionTokens());
        standard(p,response("incomplete",""),RESPONSE_INCOMPLETE);
        standard(p,end(p).replace("\"r\"","\"other\""),PROTOCOL);
        standard(p,end(p).replace("\"completed\"","\"failed\""),PROTOCOL);
        run(p,start(p),text(p,"abc"),DONE,"",INCOMPLETE_STREAM);
        run(p,start(p),text(p,"abc"),"",end(p),PROTOCOL);
        for (String field : List.of("item_id","output_index","content_index"))
            run(p,start(p),text(p,"abc").replace(field,"other"),"","",PROTOCOL);
    }

    @Test void responseCounts() throws Exception {
        var p = RESPONSES;
        for (String bad : List.of("-1","1.2","9223372036854775808","null","true","\"13\"")) {
            var m = standard(p,end(p).replace(":13",":"+bad),OK).m();
            assertEquals("CONFLICT",m.tokenReason());
            assertNull(m.completionTokens());
            assertNotNull(m.charactersPerSecond());
        }
        for (String bad : List.of(COUNTS.replace(":23",":24"),COUNTS.replace(":4",":11"),COUNTS.replace(":0",":14")))
            assertEquals("CONFLICT",standard(p,response("completed",bad),OK).m().tokenReason());
        assertEquals("NO_USAGE",standard(p,response("completed",""),OK).m().tokenReason());
        for (String u : List.of(COUNTS.replace(":0",":1"),COUNTS.replace("reasoning_tokens","other")))
            assertEquals("NON_TEXT_OR_UNKNOWN",standard(p,response("completed",u),OK).m().tokenReason());
    }

    @Test void messages() throws Exception {
        var p = MESSAGES;
        String prefix = MESSAGE;
        for (int i=0;i<2;i++) {
            String type = i==0 ? "thinking" : "tool_use";
            String delta = i==0 ? "signature_delta" : "input_json_delta";
            prefix += (BLOCK.replace("\"type\":\"text\"","\"type\":\""+type+"\"")
                    +text(p,"private").replace("text_delta",delta)+close(p)).replace("index\":0","index\":"+i);
        }
        String block = BLOCK+text(p,"abc")+close(p);
        var sample = run(p,prefix,block.replace("index\":0","index\":2"),frame("ping","")
                +block.replace("index\":0","index\":3"),end(p),OK);
        assertEquals("abcabc",sample.result().answer().text());
        assertTrue(sample.m().nonText());
        for (String bad : List.of(text(p,"a").replace("index\":0","index\":1"),close(p)+text(p,"a"),
                text(p,"a").replace("text_delta","thinking_delta"),BLOCK,STOP))
            run(p,start(p),bad,"","",PROTOCOL);
        standard(p,STOP,PROTOCOL);
        standard(p,REASON.replace("end_turn","stop_sequence")+STOP,OK);
        for (var entry : Map.of("max_tokens",TRUNCATED,"refusal",REFUSED,"tool_use",TOOL_REQUIRED,
                "pause_turn",CONTINUATION_REQUIRED,"unknown",UNSUPPORTED_STOP).entrySet())
            standard(p,REASON.replace("end_turn",entry.getKey())+STOP,entry.getValue());
    }

    @Test void messageCounts() throws Exception {
        var p = MESSAGES;
        var partial = standard(p,REASON,INCOMPLETE_STREAM).m();
        assertEquals(13L,partial.evidence().observedOutput());
        assertFalse(partial.evidence().finalOutput());
        assertNull(partial.completionTokens());
        var initial = standard(p,REASON.replace("usage","extension")+STOP,OK).m();
        assertEquals(1L,initial.evidence().observedOutput());
        assertEquals("NO_USAGE",initial.tokenReason());
        var missing = run(p,start(p).replace("cache_read_input_tokens","other"),text(p,"a"),text(p,"b"),close(p)+end(p),OK);
        assertNull(missing.result().answer().promptTokens());
        assertFalse(missing.m().conflict());
        var rollback = standard(p,UPDATE+UPDATE.replace(":5",":3")+REASON+STOP,OK).m();
        assertEquals("CONFLICT",rollback.tokenReason());
        assertNull(rollback.completionTokens());
        assertEquals(5L,rollback.evidence().observedOutput());
        var conflict = standard(p,UPDATE.replace("output_tokens","input_tokens")+REASON+STOP,OK);
        assertNull(conflict.result().answer().promptTokens());
        assertTrue(conflict.m().conflict());
        assertEquals(13L,conflict.m().completionTokens());
    }
}
