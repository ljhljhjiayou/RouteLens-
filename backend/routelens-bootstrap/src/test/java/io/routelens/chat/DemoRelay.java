package io.routelens.chat;

import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Available only on the test classpath. DNS cannot resolve a public address. */
public final class DemoRelay implements AutoCloseable {
    private final HttpsServer server;
    private final ExecutorService handlers=Executors.newVirtualThreadPerTaskExecutor();
    private final ConcurrentMap<String,Integer> calls=new ConcurrentHashMap<>();

    public DemoRelay(Path tmp) throws Exception {
        ChatAccessTest.certificates(tmp);
        var address=InetAddress.getByName("127.0.0.1");
        server=HttpsServer.create(new InetSocketAddress(address,0),0);
        server.setHttpsConfigurator(new HttpsConfigurator(ChatAccessTest.context));
        server.createContext("/",this::serve);
        server.setExecutor(handlers);
        server.start();
    }

    public ChatAccess client() {
        var loop=server.getAddress().getAddress();
        return new ChatAccess(new PublicDns(name -> {
            if (!name.equals("relay.example")) throw new UnknownHostException();
            return List.of(loop);
        },loop::equals),ChatAccessTest.context.getSocketFactory(),Duration.ofSeconds(30));
    }

    public String target(String scenario) {
        if (!List.of("success","empty","zero","interrupted").contains(scenario)) throw new IllegalArgumentException();
        return "https://relay.example:"+server.getAddress().getPort()+"/"+scenario;
    }

    private void serve(HttpExchange x) throws IOException {
        try (x) {
            String scenario=x.getRequestURI().getPath().split("/")[1];
            target(scenario);
            x.getRequestBody().readAllBytes();
            System.out.println("DEMO "+scenario+" calls="+calls.merge(scenario,1,Integer::sum));
            x.getResponseHeaders().set("Content-Type","text/event-stream; charset=UTF-8");
            Thread.sleep(100);
            if (scenario.equals("zero")) {
                x.sendResponseHeaders(200,-1);
                return;
            }
            x.sendResponseHeaders(200,0);
            var out=x.getResponseBody();
            out.write(": keepalive\n\n".getBytes(UTF_8));
            out.flush();
            Thread.sleep(700);
            if (scenario.equals("empty")) {
                out.write(("data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\" \"}}]}\n\n"
                        +ChatAccessTest.END).getBytes(UTF_8));
                return;
            }
            out.write(ChatAccessTest.FIRST_TEXT.replace("abc","春风起").getBytes(UTF_8));
            out.flush();
            Thread.sleep(500);
            if (scenario.equals("interrupted")) return;
            out.write(ChatAccessTest.LAST_TEXT.replace("12345","枝头开新花").getBytes(UTF_8));
            out.write(("data: {\"choices\":[],\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":8,"
                    +"\"total_tokens\":15,\"completion_tokens_details\":{\"reasoning_tokens\":0}}}\n\n"
                    +ChatAccessTest.END).getBytes(UTF_8));
        } catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
    }

    @Override public void close() {
        server.stop(0);
        handlers.shutdownNow();
    }
}
