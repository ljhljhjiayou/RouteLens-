package io.routelens.chat;

import com.sun.net.httpserver.*;
import io.routelens.chat.ChatRequest.Scope;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.KeyStore;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.net.ssl.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import static io.routelens.chat.ChatResult.Reason.*;
import static io.routelens.chat.ChatResult.State.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(OutputCaptureExtension.class)
class ChatAccessTest {
    static SSLContext context;
    static final InetAddress LOCAL = InetAddress.getLoopbackAddress();
    static final String SUCCESS = """
            {"model":"other","choices":[{"message":{"role":"assistant","content":"reply"},"finish_reason":"stop"}],
            "usage":{"total_tokens":8,"completion_tokens":-1}}
            """;
    final String secret = "RL-TEST-ONLY-" + UUID.randomUUID();
    final AtomicInteger hits = new AtomicInteger(), second = new AtomicInteger(), resolutions = new AtomicInteger();
    final AtomicBoolean valid = new AtomicBoolean();
    final ExecutorService handlers = Executors.newVirtualThreadPerTaskExecutor();
    final CountDownLatch received = new CountDownLatch(1);
    volatile int status = 200;
    volatile String body = SUCCESS, location, echo;
    volatile Protocol protocol = Protocol.CHAT;
    volatile String firstChunk = ChatAccessTest.FIRST_TEXT;
    volatile boolean hang, disconnect, stream, delayed;
    static final String FIRST_TEXT = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"abc\"}}]}\n\n";
    static final String LAST_TEXT = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"12345\"},\"finish_reason\":\"stop\"}]}\n\n";
    static final String USAGE = "data: {\"choices\":[],\"usage\":{\"completion_tokens\":13,"
            + "\"completion_tokens_details\":{\"reasoning_tokens\":0}}}\n\n";
    static final String END = "data: [DONE]\n\n";
    HttpsServer first, other;
    Scope scope;
    ChatAccess client;

    @BeforeAll static void certificates(@TempDir Path directory) throws Exception {
        Path store = directory.resolve("fixture.p12");
        var tool = Path.of(System.getProperty("java.home"),"bin","keytool");
        var process = new ProcessBuilder(tool.toString(), "-genkeypair","-alias","fixture","-keyalg","EC",
                "-keystore",store.toString(),"-storetype","PKCS12","-storepass","fixture",
                "-dname","CN=relay.example","-ext","SAN=dns:relay.example,dns:a.relay.example,dns:b.relay.example,dns:c.relay.example","-validity","1")
                .redirectErrorStream(true).start();
        assertTrue(process.waitFor(20,TimeUnit.SECONDS));
        assertEquals(0,process.exitValue());
        loadFixture(store);
    }

    static void loadFixture(Path store) throws Exception {
        var ks = KeyStore.getInstance(store.toFile(),"fixture".toCharArray());
        var km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        km.init(ks,"fixture".toCharArray());
        var tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tm.init(ks);
        context = SSLContext.getInstance("TLS");
        context.init(km.getKeyManagers(),tm.getTrustManagers(),null);
    }

    HttpsServer start(HttpHandler handler) throws IOException {
        var server = HttpsServer.create(new InetSocketAddress(LOCAL,0),0);
        server.setHttpsConfigurator(new HttpsConfigurator(context));
        server.createContext("/",handler);
        server.setExecutor(handlers);
        server.start();
        return server;
    }

    java.util.function.Function<java.util.function.Consumer<Measurement>,ObservationSession> sessions =
            progress -> new ObservationSession(System::nanoTime,progress);
    volatile boolean stallAfterBody;

    ChatAccess access(Duration limit) {
        return new ChatAccess(new PublicDns(h -> {
            if (resolutions.incrementAndGet() > 1) throw new UnknownHostException();
            return List.of(LOCAL);
        }, LOCAL::equals), context.getSocketFactory(),limit,progress -> sessions.apply(progress));
    }

    @BeforeEach void setup() throws Exception {
        other = start(x -> {second.incrementAndGet(); x.close();});
        first = start(x -> {
            try (x) {
                hits.incrementAndGet();
                var payload = new String(x.getRequestBody().readAllBytes(),UTF_8);
                var h = x.getRequestHeaders();
                boolean auth = protocol == Protocol.MESSAGES
                        ? List.of(secret).equals(h.get("x-api-key")) && !h.containsKey("Authorization")
                            && List.of("2023-06-01").equals(h.get("anthropic-version"))
                        : List.of("Bearer "+secret).equals(h.get("Authorization"))
                            && !h.containsKey("x-api-key") && !h.containsKey("anthropic-version");
                valid.set(x.getRequestMethod().equals("POST")
                        && x.getRequestURI().toString().equals("/tenant/v1"+protocol.path) && auth
                        && (protocol == Protocol.CHAT || ChatResponse.JSON.readTree(payload).equals(
                            ChatResponse.JSON.readTree(new ChatRequest(scope,"original","private-prompt",true).body())))
                        && !payload.contains(secret) && payload.contains("private-prompt"));
                received.countDown();
                if (hang) {
                    try { Thread.sleep(5000); } catch (InterruptedException stop) { return; }
                }
                if (disconnect) return;
                var headers = x.getResponseHeaders();
                headers.set("Content-Type",stream ? "text/event-stream; charset=UTF-8" : "application/json");
                if (location != null) headers.set("Location",location);
                if (echo != null) headers.set("X-Echo",echo);
                if (delayed) {
                    try {
                        Thread.sleep(100);
                        x.sendResponseHeaders(status,0);
                        x.getResponseBody().write(": keepalive\n\n".getBytes(UTF_8));
                        x.getResponseBody().flush();
                        Thread.sleep(700);
                        x.getResponseBody().write(firstChunk.getBytes(UTF_8));
                        x.getResponseBody().flush();
                        Thread.sleep(500);
                    } catch (InterruptedException interrupted) { return; }
                } else x.sendResponseHeaders(status,0);
                x.getResponseBody().write(body.getBytes(UTF_8));
                if (stallAfterBody) {
                    x.getResponseBody().flush();
                    try { Thread.sleep(6000); } catch (InterruptedException ignored) { }
                }
            }
        });
        scope = new Scope("user:1","t","https://relay.example:"+first.getAddress().getPort()+"/tenant/v1");
        client = access(Duration.ofSeconds(4));
    }

    @AfterEach void cleanup() {
        client.close();
        first.stop(0);
        other.stop(0);
        handlers.shutdownNow();
        assertEquals(0,second.get());
        assertTrue(hits.get() <= 1);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"30,-1","30,0","30,1","4,-1","4,0","4,1"})
    void remainingBudget(int seconds,int delta) {
        var clock=new AtomicLong();
        var budget=Duration.ofSeconds(seconds);
        long lifetime=Duration.ofMinutes(5).toNanos();
        var grants=new Grants(clock::get,1,lifetime);
        try (var access=new ChatAccess(new PublicDns(h -> {
            resolutions.incrementAndGet();
            return List.of(LOCAL);
        },LOCAL::equals),context.getSocketFactory(),budget,sessions,grants)) {
            var grant=access.register(scope,secret.toCharArray());
            clock.set(lifetime-budget.toNanos()-delta);
            var result=access.execute(grant,new ChatRequest(scope,"original","private-prompt"));
            assertEquals(delta<0?NEED_AUTH:OK,result.reason());
            assertEquals(delta<0?0:1,resolutions.get());
            assertEquals(resolutions.get(),hits.get());
        }
    }

    ChatResult runCall() {
        var id = client.register(scope,secret.toCharArray());
        var req = new ChatRequest(scope,"original","private-prompt");
        var result = client.execute(id,req);
        assertEquals(NEED_AUTH,client.execute(id,req).reason());
        assertFalse(result.toString().contains(secret));
        return result;
    }

    @Test void success() {
        var result = runCall();
        assertEquals(OK,result.reason());
        assertEquals(RECEIVED,result.state());
        assertTrue(valid.get());
        assertEquals(1,resolutions.get());
        var a = result.answer();
        assertEquals("original",a.requestedModel());
        assertEquals("other",a.returnedModel());
        assertEquals("reply",a.text());
        assertEquals("stop",a.finishReason());
        assertNull(a.completionTokens());
        assertNull(a.promptTokens());
        assertEquals(8L,a.totalTokens());
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="RL_TASK_IT",matches="true")
    void queuedCall() throws Exception {
        io.routelens.task.TaskFlowTest.verifyFlow(client, scope.root(), secret);
        assertTrue(valid.get());
        assertEquals(1,hits.get());
        assertEquals(1,resolutions.get());
    }

    ChatResult streamed() {
        return client.execute(client.register(scope,secret.toCharArray()),
                new ChatRequest(scope,"original","private-prompt",true));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"complete","broken","timeout","cancel"})
    void splitEcho(String mode, CapturedOutput output) {
        stream = true;
        String[] parts = { secret.substring(0,9),secret.substring(9,21),secret.substring(21) };
        body = FIRST_TEXT.replace("abc",parts[0]) + FIRST_TEXT.replace("abc",parts[1])
                + LAST_TEXT.replace("12345",parts[2]) + (mode.equals("complete") ? END : "");
        stallAfterBody = mode.equals("timeout") || mode.equals("cancel");
        var id = client.register(scope,secret.toCharArray());
        var audit = new ObservationSessionTest.Recorder() {
            int texts;
            @Override public void observe(ProtocolEvent event) {
                super.observe(event);
                if (event instanceof ProtocolEvent.VisibleText && ++texts == 3 && mode.equals("cancel"))
                    client.cancel(id,scope);
            }
        };
        var milestones = new ArrayList<Measurement>();
        sessions = progress -> new ObservationSession(System::nanoTime,progress,
                new TimingObserver(),new UsageObserver(),false,audit);
        var r = client.execute(id,new ChatRequest(scope,"original","private-prompt",true),milestones::add);
        assertEquals(UNSAFE,r.reason());
        assertEquals(mode.equals("complete") ? RECEIVED : UNKNOWN,r.state());
        assertEquals(3,audit.texts);
        assertEquals(1,audit.events.stream().filter(ProtocolEvent.Terminal.class::isInstance).count());
        assertNull(r.answer());
        assertNull(r.measurement().charactersPerSecond());
        assertEquals(1,hits.get());
        String evidence = output.getAll()+audit.events+milestones+r;
        for (var part : parts) assertFalse(evidence.contains(part));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"timing","usage","both-error","both-eof","extra","reversed","RESPONSES","MESSAGES"})
    void observerFaults(String mode, CapturedOutput output) {
        stream = true;
        boolean both = mode.startsWith("both");
        body = FIRST_TEXT+LAST_TEXT+USAGE + switch (mode) {
            case "both-error" -> "event: error\n\n";
            case "both-eof" -> "";
            default -> END;
        };
        var audit = new ObservationSessionTest.Recorder();
        if (mode.equals("RESPONSES") || mode.equals("MESSAGES")) {
            var p = Protocol.valueOf(mode);
            select(p);
            body = ProtocolSamples.start(p)+ProtocolSamples.text(p,"abc12345")+ProtocolSamples.close(p)+ProtocolSamples.end(p);
            mode = "usage";
        }
        var time = new ProtocolObserver<TimingObserver.Timing>() {
            final TimingObserver delegate = new TimingObserver();
            boolean failed;
            public void observe(ProtocolEvent event) {
                assertFalse(failed);
                if (event instanceof ProtocolEvent.VisibleText) {
                    failed = true;
                    throw new IllegalStateException(secret);
                }
                delegate.observe(event);
            }
            public TimingObserver.Timing snapshot() {
                assertFalse(failed);
                return delegate.snapshot();
            }
        };
        var usage = new ProtocolObserver<UsageObserver.Flags>() {
            boolean terminal;
            public void observe(ProtocolEvent event) {
                if (both && event instanceof ProtocolEvent.Usage) throw new IllegalArgumentException(secret);
                terminal = event instanceof ProtocolEvent.Terminal;
            }
            public UsageObserver.Flags snapshot() {
                if (terminal) throw new IllegalArgumentException(secret);
                return new UsageObserver.Flags(false,false);
            }
        };
        String fault = mode;
        sessions = progress -> new ObservationSession(System::nanoTime,progress,
                both || fault.equals("timing") ? time : new TimingObserver(),
                both || fault.equals("usage") ? usage : new UsageObserver(),fault.equals("reversed"),audit);
        var r = streamed();
        assertEquals(1,hits.get());
        assertEquals(mode.equals("both-eof") ? UNKNOWN : RECEIVED,r.state());
        assertEquals(both ? mode.equals("both-error") ? SERVER : INCOMPLETE_STREAM : OK,r.reason());
        var m = r.measurement();
        assertNotNull(m.firstByteNs());
        assertEquals(13,m.completionTokens());
        if (time.failed) {
            assertNull(m.firstTextNs());
            assertEquals("OBSERVER_ERROR",m.characterReason());
            assertNull(m.charactersPerSecond());
        } else assertEquals(8,m.characters());
        if (both || mode.equals("timing") || mode.equals("usage")) {
            assertEquals("OBSERVER_ERROR",m.tokenReason());
            assertNull(m.estimatedTokensPerSecond());
        }
        assertEquals(1,audit.events.stream().filter(ProtocolEvent.Terminal.class::isInstance).count());
        assertFalse(output.getAll().contains(secret));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"empty","zero","echo","echo-eof","limit","expired","usage"})
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="RL_TASK_IT",matches="true")
    void reportFlow(String mode, CapturedOutput output) throws Exception {
        stream = true;
        String echoBody = FIRST_TEXT.replace("abc",secret.substring(0,10))
                + FIRST_TEXT.replace("abc",secret.substring(10,20))
                + LAST_TEXT.replace("12345",secret.substring(20));
        body = switch (mode) {
            case "empty" -> END;
            case "zero" -> "";
            case "echo" -> echoBody+END;
            case "echo-eof" -> echoBody;
            default -> FIRST_TEXT+LAST_TEXT+USAGE+END;
        };
        if (mode.equals("usage")) {
            delayed = true;
            var broken = new ProtocolObserver<UsageObserver.Flags>() {
                boolean done;
                public void observe(ProtocolEvent event) { done = event instanceof ProtocolEvent.Terminal; }
                public UsageObserver.Flags snapshot() {
                    if (done) throw new IllegalStateException(secret);
                    return new UsageObserver.Flags(false,false);
                }
            };
            sessions = progress -> new ObservationSession(System::nanoTime,progress,
                    new TimingObserver(),broken,false);
        }
        io.routelens.task.StreamingFlow.verifyReport(client,scope.root(),secret,mode);
        int expected = mode.equals("limit") || mode.equals("expired") ? 0 : 1;
        assertEquals(expected,hits.get());
        assertEquals(expected,resolutions.get());
        assertFalse(output.getAll().contains(secret.substring(10,20)));
    }

    void select(Protocol p) {
        protocol = p;
        stream = true;
        scope = new Scope(scope.owner(),scope.task(),scope.root()+"/",p);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value=Protocol.class,names={"RESPONSES","MESSAGES"})
    void nativeSuccess(Protocol p) {
        select(p);
        body = ProtocolSamples.start(p)+ProtocolSamples.text(p,"abc12345")+ProtocolSamples.close(p)+ProtocolSamples.end(p);
        var result = streamed();
        assertTrue(valid.get());
        assertEquals(OK,result.reason());
        assertEquals("abc12345",result.answer().text());
        assertEquals("returned",result.answer().returnedModel());
        assertEquals("original",result.answer().requestedModel());
        assertEquals(13L,result.answer().completionTokens());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "RESPONSES,EMPTY_BODY,true","MESSAGES,EMPTY_BODY,true",
            "RESPONSES,TIMEOUT,true","MESSAGES,TIMEOUT,true",
            "RESPONSES,CANCELLED,true","MESSAGES,CANCELLED,true",
            "RESPONSES,TOO_LARGE,true","MESSAGES,TOO_LARGE,true",
            "RESPONSES,UNSAFE,false","MESSAGES,UNSAFE,false",
            "RESPONSES,UNSAFE,true","MESSAGES,UNSAFE,true",
            "RESPONSES,RESPONSE_FAILED,false","MESSAGES,TRUNCATED,false"})
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="RL_TASK_IT",matches="true")
    void nativeFailure(Protocol p,ChatResult.Reason reason,boolean held,CapturedOutput output) throws Exception {
        select(p);
        var cancel = new AtomicReference<Runnable>();
        var audit = new ObservationSessionTest.Recorder() {
            @Override public void observe(ProtocolEvent event) {
                super.observe(event);
                if (reason == CANCELLED && event instanceof ProtocolEvent.VisibleText) cancel.get().run();
            }
        };
        sessions = progress -> new ObservationSession(System::nanoTime,progress,
                new TimingObserver(),new UsageObserver(),false,audit);
        stallAfterBody = reason == TIMEOUT || reason == CANCELLED;
        String start = ProtocolSamples.start(p);
        String end = ProtocolSamples.close(p)+ProtocolSamples.end(p);
        body = switch (reason) {
            case EMPTY_BODY -> "";
            case TOO_LARGE -> "x".repeat(1048577);
            case UNSAFE -> start+ProtocolSamples.text(p,secret.substring(0,10))
                    +ProtocolSamples.text(p,secret.substring(10,20))+ProtocolSamples.text(p,secret.substring(20))
                    +(held ? "" : end);
            case RESPONSE_FAILED -> start+ProtocolSamples.text(p,"abc")+ProtocolSamples.response("failed","");
            case TRUNCATED -> start+ProtocolSamples.text(p,"abc")+end.replace("end_turn","max_tokens");
            default -> start+ProtocolSamples.text(p,"abc");
        };
        io.routelens.task.StreamingFlow.verifyNative(client,scope.root(),secret,p,reason.name(),held,cancel::set);
        assertEquals(1,hits.get());
        assertTrue(valid.get());
        assertEquals(1,audit.events.stream().filter(ProtocolEvent.Terminal.class::isInstance).count());
        String evidence = output.getAll()+audit.events;
        for (String marker : List.of(secret.substring(0,10),secret.substring(10,20),secret.substring(20),scope.root(),"private-prompt"))
            assertFalse(evidence.contains(marker));
    }

    @Test void streamSuccess() {
        stream=true;
        body=FIRST_TEXT+LAST_TEXT+USAGE+END;
        var r=streamed();
        assertEquals(OK,r.reason());
        assertEquals("abc12345",r.answer().text());
        assertTrue(valid.get());
        assertEquals(1,hits.get());
        assertEquals(8,r.measurement().characters());
        assertEquals(13,r.answer().completionTokens());
        assertEquals(13,r.measurement().completionTokens());
        assertEquals(0,r.measurement().reasoningTokens());
        assertNotNull(r.measurement().firstByteNs());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"refused","wrong","empty","zero","heartbeat","broken","incomplete","limit","error","leak","timeout","cancel"})
    void streamFailure(String mode, CapturedOutput output) throws Exception {
        stream=true;
        var reason=PROTOCOL;
        var state=RECEIVED;
        switch(mode) {
            case "refused" -> { status=400; reason=HTTP; }
            case "wrong" -> stream=false;
            case "empty" -> { body=END; reason=NO_VISIBLE_TEXT; }
            case "zero" -> { body=""; state=UNKNOWN; reason=EMPTY_BODY; }
            case "heartbeat" -> { body=": heartbeat\n\n"; state=UNKNOWN; reason=INCOMPLETE_STREAM; }
            case "broken" -> body="data: bad\n\n";
            case "error" -> { body="data: {\"error\":\"bad\"}\n\n"; reason=SERVER; }
            case "incomplete" -> { body=FIRST_TEXT+LAST_TEXT; state=UNKNOWN; reason=INCOMPLETE_STREAM; }
            case "limit" -> { body="x".repeat(1048577); state=UNKNOWN; reason=TOO_LARGE; }
            case "leak" -> {
                body=FIRST_TEXT.replace("abc",secret.substring(0,7))+LAST_TEXT.replace("12345",secret.substring(7))+END;
                reason=UNSAFE;
            }
            case "timeout","cancel" -> {
                hang=true;
                state=UNKNOWN;
                reason=TIMEOUT;
                if (mode.equals("cancel")) {
                    var id=client.register(scope,secret.toCharArray());
                    var future=handlers.submit(() -> client.execute(id,new ChatRequest(scope,"original","private-prompt",true)));
                    assertTrue(received.await(3,TimeUnit.SECONDS));
                    client.cancel(id,scope);
                    var r=future.get(2,TimeUnit.SECONDS);
                    assertEquals(UNKNOWN,r.state());
                    assertEquals(CANCELLED,r.reason());
                    return;
                }
            }
        }
        var r=streamed();
        assertEquals(reason,r.reason());
        assertEquals(state,r.state());
        assertNull(r.answer());
        assertNull(r.measurement().charactersPerSecond());
        assertNull(r.measurement().estimatedTokensPerSecond());
        assertEquals(reason.name(),r.measurement().characterReason());
        if (mode.equals("empty") || mode.equals("zero")) assertNull(r.measurement().firstTextNs());
        if (mode.equals("incomplete")) assertEquals(8,r.measurement().characters());
        assertFalse(output.getAll().contains(secret));
        assertEquals(1,hits.get());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"CHAT,false","CHAT,true","RESPONSES,false","RESPONSES,true","MESSAGES,false","MESSAGES,true"})
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="RL_TASK_IT",matches="true")
    @Timeout(90)
    void streamFlow(Protocol p,boolean interrupted, CapturedOutput output) throws Exception {
        stream=true;
        delayed=true;
        if (p != Protocol.CHAT) {
            select(p);
            firstChunk = ProtocolSamples.start(p)+ProtocolSamples.text(p,"abc");
            body = ProtocolSamples.text(p,"12345-SENTINEL")+ProtocolSamples.close(p)+(interrupted ? "" : ProtocolSamples.end(p));
        } else body=LAST_TEXT.replace("12345","12345-SENTINEL")+USAGE+(interrupted ? "" : END);
        var audit = new ObservationSessionTest.Recorder();
        sessions = progress -> new ObservationSession(System::nanoTime,progress,
                new TimingObserver(),new UsageObserver(),false,audit);
        var markers=io.routelens.task.StreamingFlow.verify(client,scope.root(),secret,interrupted,p);
        assertTrue(valid.get());
        assertEquals(1,audit.events.stream().filter(ProtocolEvent.Terminal.class::isInstance).count());
        assertEquals(1,audit.events.stream().filter(ProtocolEvent.Started.class::isInstance).count());
        assertEquals(1,hits.get());
        for (String marker:markers) assertFalse(output.getAll().contains(marker));
        assertFalse(output.getAll().contains("Exception in thread"));
        assertFalse(output.getAll().contains("Servlet.service()"));
    }

    @Test void mismatch() throws Exception {
        scope = new Scope("user:1","t",scope.root().replace("relay","wrong"));
        assertEquals(TLS,runCall().reason());
        assertEquals(0,hits.get());
        try (Socket socket = new Socket(LOCAL, first.getAddress().getPort())) {
            assertFalse(ChatAccess.matches(socket,other.getAddress()));
        }
    }

    @Test void blocked() {
        client.close();
        client = new ChatAccess(new PublicDns(h -> List.of(LOCAL), PublicDns::global),
                context.getSocketFactory(), Duration.ofSeconds(2));
        assertEquals(TARGET,runCall().reason());
        assertEquals(0,hits.get());
    }

    @Test void sensitiveException(CapturedOutput output) {
        var ex = assertThrows(IllegalArgumentException.class,
                () -> new Scope("a","t","https://relay.example/ " + secret));
        assertNull(ex.getCause());
        assertFalse(ex.toString().contains(secret));
        client.close();
        client = new ChatAccess(new PublicDns(h -> { throw new IOException(secret); }, PublicDns::global),
                context.getSocketFactory(), Duration.ofSeconds(2));
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ChatAccess.class);
        var previous = logger.getLevel();
        try {
            logger.setLevel(ch.qos.logback.classic.Level.DEBUG);
            assertEquals(TARGET,runCall().reason());
            assertTrue(output.getAll().contains("reason=TARGET"));
            assertFalse(output.getAll().contains(secret));
            assertFalse(output.getAll().contains("private-prompt"));
            assertFalse(output.getAll().contains(scope.root()));
        } finally {
            logger.setLevel(previous);
        }
    }

    @Test void secretInPrompt() {
        var id = client.register(scope, secret.toCharArray());
        var result = client.execute(id, new ChatRequest(scope, "m", secret));
        assertEquals(UNSAFE,result.reason());
        assertEquals(0,resolutions.get());
    }

    @Test void timeoutBeforeSend() {
        client.close();
        client = new ChatAccess(new PublicDns(h -> {
            Thread.sleep(5000);
            return List.of(LOCAL);
        }, LOCAL::equals), context.getSocketFactory(), Duration.ofMillis(100));
        var result = runCall();
        assertEquals(UNSENT,result.state());
        assertEquals(TIMEOUT,result.reason());
        assertEquals(0,hits.get());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"same","cross","private"})
    void redirects(String kind) {
        location = switch (kind) {
            case "same" -> "/different";
            case "cross" -> "https://other.example:"+other.getAddress().getPort()+"/";
            default -> "https://127.0.0.1:"+other.getAddress().getPort()+"/";
        };
        status = 307;
        var result = runCall();
        assertEquals(REDIRECT,result.reason());
        assertTrue(valid.get());
        assertFalse(result.toString().contains(location));
        assertEquals(1,resolutions.get());
    }

    @Test void timeout() {
        client.close();
        client = access(Duration.ofMillis(900));
        hang = true;
        var result = assertTimeout(Duration.ofSeconds(3),this::runCall);
        assertEquals(TIMEOUT,result.reason());
        assertEquals(UNKNOWN,result.state());
        assertEquals(1,hits.get());
    }

    @Test void cancel() throws Exception {
        hang = true;
        var key = client.register(scope,secret.toCharArray());
        var pending = handlers.submit(() -> client.execute(key,new ChatRequest(scope,"m","q")));
        assertTrue(received.await(3,TimeUnit.SECONDS));
        client.cancel(key,scope);
        var result = pending.get(2,TimeUnit.SECONDS);
        assertEquals(CANCELLED,result.reason());
        assertEquals(UNKNOWN,result.state());
    }

    @Test void interrupted() {
        disconnect = true;
        assertEquals(UNKNOWN,runCall().state());
        assertEquals(1,hits.get());
    }

    @Test void tooLarge() {
        body = "x".repeat(1048577);
        assertEquals(TOO_LARGE,runCall().reason());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"401,AUTHENTICATION","403,FORBIDDEN","429,LIMITED","503,SERVER"})
    void errors(int code, ChatResult.Reason reason, CapturedOutput output) {
        status = code;
        body = secret;
        var r = runCall();
        assertEquals(reason,r.reason());
        assertEquals(code,r.status());
        assertNull(r.answer());
        assertFalse(output.getAll().contains(secret));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"","html","{}","{\"choices\":[]}"})
    void invalid(String response) {
        body = response;
        assertEquals(PROTOCOL,runCall().reason());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"header","reply","other","stop"})
    void noLeak(String where, CapturedOutput output) throws Exception {
        if (where.equals("header")) echo = secret;
        else body = SUCCESS.replace(where,secret);
        var result = runCall();
        assertEquals(UNSAFE,result.reason());
        assertNull(result.answer());
        String serialized = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(result);
        for (String marker : List.of(secret,"private-prompt",scope.root())) {
            assertFalse(serialized.contains(marker));
            assertFalse(output.getAll().contains(marker));
        }
    }
}
