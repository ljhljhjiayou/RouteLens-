package io.routelens.chat;

import java.io.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StreamResponseTest {
    @Test void splitBytes() throws Exception {
        String body = "\ufeff: comment\r\n\r\n"+
                "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\" \"}}]}\r\r"+
                "data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[],\"reasoning_content\":\"hidden\"}}]}\n\n"+
                "data: {\"choices\":[{\"index\":1,\"delta\":{\"content\":\"ignore\"}},\r\n"+
                "data: {\"index\":0,\"delta\":{\"content\":\"中文\"},\"finish_reason\":\"stop\"}]}\r\n\r\n"+
                "data: {\"choices\":[],\"usage\":{\"completion_tokens\":3,\"completion_tokens_details\":{\"reasoning_tokens\":0}}}\n\n"+
                "data: [DONE]\n\n";
        long[] n={0};
        var meter = new StreamMeter(() -> n[0],ignored -> {});
        var bytes=body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var input=new ByteArrayInputStream(bytes) {
            public int read() { n[0]++; meter.readBatch(); return super.read(); }
        };
        var result=new StreamResponse(meter,value -> false,"m").read(input,1048576);
        assertEquals(" 中文",result.answer().text());
        assertEquals(3,result.answer().completionTokens());
        assertEquals(2,meter.snapshot("OK").characters());
        assertEquals(1,meter.snapshot("OK").batches());
        assertTrue(meter.nonText);
    }
}
