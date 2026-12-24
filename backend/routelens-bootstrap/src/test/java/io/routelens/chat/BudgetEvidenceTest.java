package io.routelens.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BudgetEvidenceTest {
    private ChatResult.Declared chat(String... values) throws Exception {
        var meter=new ObservationSession(System::nanoTime,x->{});
        meter.start();
        var data=new StringBuilder();
        for (var value:values) data.append("data: {\"usage\":{"+value.replace('\'','"')+"},\"choices\":[]}\n\n");
        data.append(ChatAccessTest.END);
        var result=new StreamResponse(meter,x->false,x->false,"m")
                .read(new ByteArrayInputStream(data.toString().getBytes()),65536);
        assertNull(result.answer());
        return meter.declared();
    }
    @Test void chatPartialAndConflict() throws Exception {
        assertEquals(new ChatResult.Declared(800L,null),chat("'prompt_tokens':800"));
        assertEquals(new ChatResult.Declared(null,0L),chat("'completion_tokens':0"));
        assertEquals(new ChatResult.Declared(0L,0L),chat("'completion_tokens':0,'prompt_tokens':0"));
        assertEquals(new ChatResult.Declared(1L,null),chat("'prompt_tokens':1,'completion_tokens':3","'completion_tokens':2"));
        assertEquals(ChatResult.Declared.NONE,chat("'prompt_tokens':2,'completion_tokens':3,'total_tokens':9"));
    }
    @Test void nativePartialAndConflict() throws Exception {
        for (var protocol:new Protocol[]{Protocol.RESPONSES,Protocol.MESSAGES}) {
            var usage=new NativeUsage(protocol);
            var session=new ObservationSession(System::nanoTime,x->{});
            var json=new ObjectMapper();
            session.start();
            usage.update(json.readTree("{\"input_tokens\":3,\"output_tokens\":0}"),false);
            usage.publish(session,true);
            assertEquals(new ChatResult.Declared(protocol==Protocol.MESSAGES?null:3L,0L),session.declared());
            usage.update(json.readTree("{\"input_tokens\":9,\"output_tokens\":8}"),false);
            usage.publish(session,true);
            assertEquals(new ChatResult.Declared(null,8L),session.declared());
        }
    }
}
