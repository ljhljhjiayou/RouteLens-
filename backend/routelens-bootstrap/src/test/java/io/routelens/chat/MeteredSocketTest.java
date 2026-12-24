package io.routelens.chat;

import java.io.*;
import java.net.Socket;
import java.util.*;
import org.apache.hc.core5.http.impl.io.DefaultBHttpClientConnectionFactory;
import org.apache.hc.core5.http.config.Http1Config;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MeteredSocketTest {
    @Test void headerReadAheadAndChunks() throws Exception {
        long[] clock = {0};
        var meter = new ObservationSession(() -> clock[0], ignored -> {});
        var parts = new ArrayDeque<>(List.of("H","TTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nAB\r\n","1\r\nC\r\n0\r\n\r\n"));
        var socket = new Socket() {
            public OutputStream getOutputStream() { return OutputStream.nullOutputStream(); }
            public InputStream getInputStream() {
                return new InputStream() {
                    public int read() { throw new AssertionError(); }
                    public int read(byte[] bytes,int off,int len) {
                        clock[0] = clock[0]*2+100;
                        byte[] part = parts.remove().getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                        System.arraycopy(part,0,bytes,off,part.length);
                        return part.length;
                    }
                };
            }
        };
        var connection = new DefaultBHttpClientConnectionFactory(Http1Config.DEFAULT,null)
                .createConnection(new MeteredSocket(socket,meter));
        meter.start();
        var response = connection.receiveResponseHeader();
        assertEquals(300,clock[0]);
        connection.receiveResponseEntity(response);
        var in = response.getEntity().getContent();
        for (int i=0;i<3;i++) meter.text(StreamResponse.visibleCharacters(Character.toString(in.read())));
        var result = meter.finish(new ChatResult(ChatResult.State.RECEIVED,ChatResult.Reason.OK,200,null));
        assertEquals(100,result.firstByteNs());
        assertEquals(300,result.firstTextNs());
        assertEquals(2,result.firstCharacters());
        assertEquals(700,result.lastTextNs());
    }
}
