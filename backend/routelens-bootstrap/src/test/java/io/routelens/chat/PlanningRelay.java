package io.routelens.chat;

import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.mockito.Mockito.*;

public final class PlanningRelay implements AutoCloseable {
    public static final String KEY="fixture-only";
    public static final String NORMAL="{\"data\":[{\"id\":\"Vendor/Foo-v2:Group\"},{\"id\":\"vendor/Foo-v2:Group\"},"
            +"{\"id\":\"[VIP] ref\"},{\"id\":\"model-4\"},{\"id\":\"model-5\"}]}";
    private final ExecutorService handlers=Executors.newVirtualThreadPerTaskExecutor();
    private final InetAddress loop=InetAddress.getLoopbackAddress();
    public final AtomicInteger dnsCalls=new AtomicInteger();
    public final Station a,b,c;
    public volatile Runnable postGate=()->{}, getGate=()->{};
    public volatile long textDelay=1600;
    public final AtomicInteger active=new AtomicInteger(), peak=new AtomicInteger();
    public final ChatAccess chat;
    public final ModelDirectory directory;

    private volatile String chatScenario="success";

    public static ChatAccess childClient(Path tmp) throws Exception {
        ChatAccessTest.loadFixture(tmp.resolve("fixture.p12"));
        var local=InetAddress.getLoopbackAddress();
        return new ChatAccess(new PublicDns(name -> {
            if (!name.equals("a.relay.example")) throw new UnknownHostException();
            return List.of(local);
        },local::equals),ChatAccessTest.context.getSocketFactory(),Duration.ofSeconds(15));
    }

    public void chatScenario(String value) {
        if (!List.of("success","empty","zero","interrupted","limited").contains(value))
            throw new IllegalArgumentException("Invalid RL_TEST_CHAT");
        chatScenario=value;
    }

    public final class Station {
        private final HttpsServer server;
        final String side;
        public final String root;
        public final AtomicInteger gets=new AtomicInteger(),posts=new AtomicInteger();
        volatile int status;
        volatile boolean versioned,valid,chunked;
        volatile String body,echo;
        volatile long delay;

        Station(String side,int port) throws Exception {
            this.side=side;
            server=HttpsServer.create(new InetSocketAddress(loop,port),0);
            root="https://"+side+".relay.example:"+server.getAddress().getPort()+"/tenant/v1";
            reset();
            server.setHttpsConfigurator(new HttpsConfigurator(ChatAccessTest.context));
            server.createContext("/",this::serve);
            server.setExecutor(handlers);
            server.start();
        }

        public void reset() {
            status=200; body=NORMAL; delay=0; echo=null; chunked=false;
            gets.set(0); posts.set(0); valid=false;
        }

        public void scenario(String scenario) {
            reset();
            switch (scenario) {
                case "ok" -> {}
                case "missing" -> status=404;
                case "auth" -> status=401;
                case "slow" -> delay=11000;
                case "echo" -> echo=KEY;
                case "partial" -> body=NORMAL.replace("{\"data\"","{\"has_more\":true,\"data\"");
                default -> throw new IllegalArgumentException();
            }
        }

        private void serve(HttpExchange exchange) throws IOException {
            try (exchange) {
                var h=exchange.getRequestHeaders();
                boolean get=exchange.getRequestMethod().equals("GET");
                int count=(get?gets:posts).incrementAndGet();
                var path=exchange.getRequestURI().toString();
                byte[] request=exchange.getRequestBody().readAllBytes();
                boolean messages=List.of(KEY).equals(h.get("x-api-key")) && !h.containsKey("Authorization")
                        && List.of("2023-06-01").equals(h.get("anthropic-version"));
                boolean bearer=List.of("Bearer "+KEY).equals(h.get("Authorization")) && !h.containsKey("x-api-key")
                        && !h.containsKey("anthropic-version");
                versioned=messages;
                valid=(messages || bearer) && (!get || (path.equals("/tenant/v1/models") && request.length==0));
                System.out.printf("FIXTURE %s %s count=%d auth=%s valid=%s%n",side,get?"GET":"POST",count,
                        messages?"versioned":"bearer",valid);
                if (get) getGate.run();
                else {
                    peak.accumulateAndGet(active.incrementAndGet(),Math::max);
                    try { postGate.run(); } finally { active.decrementAndGet(); }
                }
                var headers=exchange.getResponseHeaders();
                headers.set("Content-Type",get?"application/json":"text/event-stream");
                if (echo!=null) headers.set("X-Echo",echo);
                if (status==307) headers.set("Location",b.root+"/models");
                String payload=body;
                if (!get) {
                    if (path.endsWith("/chat/completions")) {
                        if (chatScenario.equals("limited")) {
                            exchange.sendResponseHeaders(429,-1);
                            return;
                        }
                        if (chatScenario.equals("zero")) {
                            exchange.sendResponseHeaders(200,-1);
                            return;
                        }
                        exchange.sendResponseHeaders(200,0);
                        var stream=exchange.getResponseBody();
                        if (chatScenario.equals("empty")) {
                            stream.write(("data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\" \"}}]}\n\n"
                                    +ChatAccessTest.END).getBytes(UTF_8));
                            return;
                        }
                        stream.write(ChatAccessTest.FIRST_TEXT.getBytes(UTF_8)); stream.flush();
                        Thread.sleep(textDelay);
                        if (chatScenario.equals("interrupted")) return;
                        stream.write((ChatAccessTest.LAST_TEXT+ChatAccessTest.USAGE+ChatAccessTest.END).getBytes(UTF_8));
                        return;
                    }
                    Protocol p=path.endsWith("/messages")?Protocol.MESSAGES:Protocol.RESPONSES;
                    payload=ProtocolSamples.start(p)+ProtocolSamples.text(p,"abc12345")+ProtocolSamples.close(p)+ProtocolSamples.end(p);
                }
                byte[] bytes=payload.getBytes(UTF_8);
                exchange.sendResponseHeaders(status,chunked?0:bytes.length);
                var out=exchange.getResponseBody();
                int i=0;
                while (delay>0 && i<10 && i<bytes.length) {
                    out.write(bytes[i++]); out.flush(); Thread.sleep(delay/10);
                }
                out.write(bytes,i,bytes.length-i);
            } catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
        }
    }

    public PlanningRelay(Path tmp,int portA,int portB) throws Exception {
        this(tmp,portA,portB,false);
    }

    public PlanningRelay(Path tmp,int portA,int portB,boolean third) throws Exception {
        ChatAccessTest.certificates(tmp);
        a=new Station("a",portA);
        b=new Station("b",portB);
        c=third ? new Station("c",0) : null;
        var tls=ChatAccessTest.context.getSocketFactory();
        // 只在测试类路径拦截入口。限定完整目标和凭据，解析器也只认识已开启的测试域名。
        chat=spy(new ChatAccess(dns(),tls,Duration.ofSeconds(10)));
        doAnswer(call -> {
            guard(call.getArgument(0),call.getArgument(1));
            return call.callRealMethod();
        }).when(chat).register(any(),any());
        directory=spy(new ModelDirectory(dns(),tls,Duration.ofSeconds(10)));
        doAnswer(call -> {
            guard(call.getArgument(0),call.getArgument(1));
            return call.callRealMethod();
        }).when(directory).query(any(),any());
    }

    private void guard(ChatRequest.Scope scope,char[] key) {
        if (!(scope.root().equals(a.root)||scope.root().equals(b.root)||c!=null && scope.root().equals(c.root)) || !Arrays.equals(KEY.toCharArray(),key)) {
            Arrays.fill(key,'\0');
            throw new IllegalArgumentException();
        }
    }

    PublicDns dns() {
        return new PublicDns(name -> {
            dnsCalls.incrementAndGet();
            if (!name.equals("a.relay.example") && !name.equals("b.relay.example") && (c==null || !name.equals("c.relay.example"))) throw new UnknownHostException();
            return List.of(loop);
        },loop::equals);
    }

    @Override public void close() {
        chat.close(); directory.close();
        a.server.stop(0); b.server.stop(0); if(c!=null) c.server.stop(0); handlers.shutdownNow();
    }
}
