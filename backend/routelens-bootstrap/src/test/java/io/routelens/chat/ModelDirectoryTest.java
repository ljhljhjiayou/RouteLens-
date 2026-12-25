package io.routelens.chat;

import java.nio.file.Path;
import java.util.*;
import java.util.stream.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static io.routelens.chat.Protocol.*;

class ModelDirectoryTest {
    static PlanningRelay relay;
    @BeforeAll static void start(@TempDir Path path) throws Exception { relay=new PlanningRelay(path,0,0); }
    @AfterAll static void stop() { relay.close(); }
    @BeforeEach void reset() { relay.a.reset(); relay.b.reset(); }

    ModelDirectory.Result query(PlanningRelay.Station station,Protocol p) {
        var secret=PlanningRelay.KEY.toCharArray();
        var result=relay.directory.query(PlanningInput.scope("user:a","t",station.root,p),secret);
        assertTrue(station.valid);
        assertArrayEquals(new char[secret.length],secret);
        assertEquals(0,station.posts.get());
        return result;
    }
    ModelDirectory.Result query() { return query(relay.a,CHAT); }

    @Test void protocols() {
        for (var p:values()) {
            assertEquals("AVAILABLE",query(relay.a,p).status());
            assertEquals(p==MESSAGES,relay.a.versioned);
        }
        relay.b.scenario("missing");
        assertEquals("NOT_FOUND",query(relay.b,MESSAGES).reason());
        assertEquals(3,relay.a.gets.get());
        assertEquals(1,relay.b.gets.get());
        relay.b.reset();
        for (var p:values()) {
            var scope=PlanningInput.scope("user:a","t",relay.b.root,p);
            var result=relay.chat.execute(relay.chat.register(scope,PlanningRelay.KEY.toCharArray()),
                    new ChatRequest(scope,"m","q",true));
            assertEquals(ChatResult.Reason.OK,result.reason());
        }
        assertEquals(3,relay.b.posts.get());
    }

    @Test void chatScenarios() {
        assertThrows(IllegalArgumentException.class,()->relay.chatScenario("unknown"));
        var scope=PlanningInput.scope("user:a","t",relay.a.root,CHAT);
        try {
            for (var scenario:List.of("success","empty","zero","interrupted")) {
                relay.chatScenario(scenario);
                int before=relay.a.posts.get();
                var result=relay.chat.execute(relay.chat.register(scope,PlanningRelay.KEY.toCharArray()),
                        new ChatRequest(scope,"m","q",true));
                assertEquals(switch (scenario) {
                    case "empty" -> "NO_VISIBLE_TEXT";
                    case "zero" -> "EMPTY_BODY";
                    case "interrupted" -> "INCOMPLETE_STREAM";
                    default -> "OK";
                },result.reason().name());
                assertEquals(before+1,relay.a.posts.get());
                assertEquals(scenario.equals("success") || scenario.equals("interrupted"),
                        result.measurement().firstTextNs()!=null);
            }
        } finally {
            relay.chatScenario("success");
        }
    }

    @Test void guard() {
        int calls=relay.dnsCalls.get();
        for (String target:List.of("https://other.example","https://a.relay.example:1/tenant/v1",relay.a.root)) {
            var scope=PlanningInput.scope("user:a","t",target,CHAT);
            String key=target.equals(relay.a.root)?"not-allowed":PlanningRelay.KEY;
            assertThrows(IllegalArgumentException.class,()->relay.directory.query(scope,key.toCharArray()));
            assertThrows(IllegalArgumentException.class,()->relay.chat.register(scope,key.toCharArray()));
        }
        assertEquals(calls,relay.dnsCalls.get());
        assertEquals(0,relay.a.gets.get());
    }

    @Test void statuses() {
        for (int code:List.of(307,401,403,404,429,500)) {
            relay.a.status=code;
            assertEquals(code==404?"NOT_FOUND":ChatResponse.error(code).reason().name(),query().reason());
        }
        assertEquals(0,relay.b.gets.get());
        assertEquals(6,relay.a.gets.get());
        relay.a.reset();
        relay.a.body="{\"data\":[]}";
        assertEquals("EMPTY",query().status());
        for (String bad:List.of("{","{}","{\"data\":[{}]}","{\"data\":[],\"data\":[]}")) {
            relay.a.body=bad;
            assertEquals("INVALID",query().status());
        }
    }

    static String many(int n) {
        return IntStream.range(0,n).mapToObj(i->"{\"id\":\"m"+i+"\"}").collect(Collectors.joining(",","{\"data\":[","]}"));
    }
    @Test void selection() {
        relay.a.body=many(200);
        assertEquals("AVAILABLE",query().status());
        relay.a.body=many(201);
        var r=query();
        assertTrue(r.partial());
        assertEquals(200,r.ids().size());
        relay.a.body="{\"data\":[{\"id\":\"X\"},{\"id\":\"X\"},{\"id\":\"x\"},{\"id\":\"<b>\"},{}]}";
        assertEquals(List.of("X","x","<b>"),query().ids());
        for (String body:List.of(many(201).replace("m200",PlanningRelay.KEY),
                "{\"data\":[{\"id\":\"fixture-\"},{\"id\":\"only\"}]}")) {
            relay.a.body=body;
            assertEquals("UNSAFE",query().status());
        }
        relay.a.scenario("echo");
        assertEquals("UNSAFE",query().status());
    }

    @Test void sizes() {
        String exact=PlanningRelay.NORMAL+" ".repeat(ModelDirectory.MAX-PlanningRelay.NORMAL.length());
        for (boolean chunked:List.of(false,true)) {
            relay.a.chunked=chunked;
            relay.a.body=exact;
            assertEquals("AVAILABLE",query().status());
            relay.a.body+=" ";
            assertEquals("TOO_LARGE",query().reason());
        }
    }
    @Test void deadline() {
        relay.a.scenario("slow");
        long start=System.nanoTime();
        assertEquals("TIMEOUT",query().reason());
        assertTrue(System.nanoTime()-start<11_000_000_000L);
        assertEquals(1,relay.a.gets.get());
    }
}
