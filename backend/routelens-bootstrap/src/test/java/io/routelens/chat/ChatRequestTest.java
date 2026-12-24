package io.routelens.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;
import io.routelens.chat.ChatRequest.Scope;

class ChatRequestTest {
    @ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value=Protocol.class,names={"RESPONSES","MESSAGES"})
    void nativeBody(Protocol p) throws Exception {
        String root = "https://relay.example/tenant/v1/";
        var s = new Scope("a","t",root,p);
        var request = new ChatRequest(s,"m-v1/group","hello",true);
        boolean responses = p == Protocol.RESPONSES;
        assertEquals(root+(responses ? "responses" : "messages"),s.endpoint().toString());
        String expected = responses ? """
                {"model":"m-v1/group","stream":true,"input":"hello","store":false,"max_output_tokens":256}
                """ : """
                {"model":"m-v1/group","stream":true,"messages":[{"role":"user","content":"hello"}],"max_tokens":256}
                """;
        var mapper = new ObjectMapper();
        assertEquals(mapper.readTree(expected),mapper.readTree(request.body()));
        assertThrows(IllegalArgumentException.class, () -> new ChatRequest(s,"m","q"));
        assertThrows(IllegalArgumentException.class, () -> new ChatRequest(s,"m","测".repeat(30000),true).validateSize());
        assertThrows(IllegalArgumentException.class, () -> new Scope("a","b",root,null));
        for (var endpoint : Protocol.values())
            assertThrows(IllegalArgumentException.class, () -> new Scope("a","b",s.root()+endpoint.path,p));
    }

    @org.junit.jupiter.api.Test void streamOptions() throws Exception {
        var scope = new ChatRequest.Scope("a","b","https://relay.example");
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        for (boolean mode : new boolean[]{true,false}) {
            var body = json.readTree(new ChatRequest(scope,"m","x",mode).body());
            assertEquals(mode,body.get("stream").booleanValue());
            assertEquals(mode,body.path("stream_options").path("include_usage").asBoolean());
        }
    }
    @Test void input() throws Exception {
        Scope s = new Scope("guest:a", "task", "https://relay.example");
        assertThrows(IllegalArgumentException.class, () -> new ChatRequest(null, "m", "q"));
        assertThrows(IllegalArgumentException.class, () -> new ChatRequest(s, "m", " "));
        assertThrows(IllegalArgumentException.class, () -> new ChatRequest(s, null, "q"));
        assertThrows(IllegalArgumentException.class, () -> new ChatRequest(s, "m", "测".repeat(30000)).body());
        assertEquals(String.class, ChatRequest.class.getMethod("model").getReturnType());
        for (String k : new String[]{"", "private\n", "a b", "\0"}) {
            var ex = assertThrows(IllegalArgumentException.class, () -> ChatRequest.validateKey(k.toCharArray()));
            assertEquals("Invalid input", ex.getMessage());
            assertNull(ex.getCause());
        }
    }

    @ParameterizedTest @ValueSource(strings={"https://relay.example/tenant/v1/", "https://RELAY.example:443/tenant/v1"})
    void minimal(String root) throws Exception {
        var req = new ChatRequest(new Scope("user:a","t",root), "m-v1/group", "hello");
        assertEquals("https://relay.example/tenant/v1/chat/completions", req.scope().endpoint().toString());
        var mapper = new ObjectMapper();
        assertEquals(mapper.readTree("""
                {"model":"m-v1/group","messages":[{"role":"user","content":"hello"}],"stream":false}
                """), mapper.readTree(req.body()));
    }

    @ParameterizedTest @ValueSource(strings={"http://relay.example","https://a:b@relay.example","https://127.0.0.1",
            "https://relay.example:0","https://relay.example/a//b","https://relay.example/%2e","https://relay.example/..",
            "https://relay.example/?a","https://relay.example/#a","https://relay.example/chat/completions/"})
    void invalid(String root) {
        assertThrows(IllegalArgumentException.class, () -> new Scope("a","t",root));
    }
}
