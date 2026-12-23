package io.routelens.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;
import io.routelens.chat.ChatRequest.Scope;

class ChatRequestTest {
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
