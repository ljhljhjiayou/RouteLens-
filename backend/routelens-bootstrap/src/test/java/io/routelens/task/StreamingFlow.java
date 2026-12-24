package io.routelens.task;

import io.routelens.chat.ChatAccess;
import io.routelens.chat.Protocol;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.StandardEnvironment;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.*;
import static org.junit.jupiter.api.Assertions.*;

public final class StreamingFlow {
    @TestConfiguration(proxyBeanMethods=false)
    @EnableAutoConfiguration(exclude=org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration.class)
    @Import(ProgressEndpoint.class)
    static class Server {}

    private static HttpRequest request(String url,String token,String after) {
        var builder=HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15))
                .header("Authorization","Bearer "+token);
        if (after!=null) builder.header("Last-Event-ID",after);
        return builder.build();
    }

    public static void verifyReport(ChatAccess chat, String root, String secret, String mode) throws Exception {
        try (var pool = new TaskConfiguration().taskDatabase(new StandardEnvironment())) {
            var clock = new java.util.concurrent.atomic.AtomicLong();
            var tasks = new EvaluationTasks(pool,chat,clock::get);
            var worker = new TaskWorker(tasks);
            boolean zero = mode.equals("limit"), expired = mode.equals("expired");
            var plan = new TaskPlan("guest:"+UUID.randomUUID(),UUID.randomUUID(),root,"original",
                    "private-prompt",1,zero ? 0 : 1,true);
            UUID task = tasks.submit(plan,secret.toCharArray());
            String id = task.toString();
            if (expired) clock.set(Duration.ofMinutes(6).toNanos());
            if (!zero) {
                assertTrue(worker.consume(id));
                assertTrue(worker.consume(id));
            }
            var snap = tasks.snapshot(plan.owner(),task).orElseThrow();
            var view = snap.report();
            boolean held = mode.equals("zero") || mode.equals("echo-eof");
            assertEquals(zero ? "LIMIT_REACHED" : expired ? "NEED_AUTH" : held ? "UNKNOWN"
                    : mode.equals("usage") ? "SUCCEEDED" : "FAILED_RECEIVED",view.state());
            assertEquals(held ? 1 : 0,view.occupied());
            assertEquals(held || zero || expired ? 0 : 1,view.used());
            assertEquals(1,snap.events().stream().filter(e -> e.kind().equals("terminal")).count());
            var m = view.measurement();
            if (zero || expired) {
                assertNull(m.firstByteNs());
                assertNull(m.firstTextNs());
                assertNull(tasks.context(id));
            } else if (mode.equals("usage")) {
                assertEquals(13L,m.completionTokens());
                assertEquals("OBSERVER_ERROR",m.tokenReason());
                assertNotNull(m.charactersPerSecond());
            } else {
                assertEquals(mode.startsWith("echo") ? "UNSAFE" : held ? "EMPTY_BODY" : "NO_VISIBLE_TEXT",view.reason());
                assertNull(m.charactersPerSecond());
            }
            assertNull(m.estimatedTokensPerSecond());
            String evidence = snap.toString();
            for (String table : List.of("task","attempt","progress","measurement","outbox"))
                evidence += tasks.db.queryForList("SELECT * FROM evaluation_"+table+" WHERE task_id=?",id);
            for (String marker : List.of(secret.substring(0,10),secret.substring(10,20),secret.substring(20),root,"private-prompt"))
                assertFalse(evidence.contains(marker));
        }
    }

    public static void verifyNative(ChatAccess chat,String root,String secret,Protocol p,String reason,
                                    boolean held,java.util.function.Consumer<Runnable> bindCancel) throws Exception {
        try (var pool = new TaskConfiguration().taskDatabase(new StandardEnvironment());
             var queue = new TaskQueue(Integer.parseInt(System.getenv("RL_TASK_MQ_PORT")))) {
            var tasks = new EvaluationTasks(pool,chat,System::nanoTime);
            var worker = new TaskWorker(tasks);
            var plan = new TaskPlan("guest:"+UUID.randomUUID(),UUID.randomUUID(),root,"original",
                    "private-prompt",1,1,true,p);
            UUID task = tasks.submit(plan,secret.toCharArray());
            String id = task.toString();
            var context = tasks.context(id);
            bindCancel.accept(() -> chat.cancel(context.grant(),context.request().scope()));
            new TaskOutbox(tasks,queue).publish(id);
            var delivered = new java.util.concurrent.atomic.AtomicBoolean();
            long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
            while (!delivered.get() && System.nanoTime()<deadline) queue.receive(msg -> {
                if (id.equals(msg)) delivered.set(true);
                return worker.consume(msg);
            },item -> {
                assertEquals(id+":1",US_ASCII.decode(item.getBody().duplicate()).toString());
                assertTrue(item.getProperties().isEmpty());
            });
            assertTrue(delivered.get());
            assertTrue(worker.consume(id));
            var snap = tasks.snapshot(plan.owner(),task).orElseThrow();
            var report = snap.report();
            assertEquals(held ? "UNKNOWN" : "FAILED_RECEIVED",report.state());
            assertEquals(reason,report.reason());
            assertEquals(held ? 1 : 0,report.occupied());
            assertEquals(held ? 0 : 1,report.used());
            assertEquals(1,snap.events().stream().filter(e -> e.kind().equals("terminal")).count());
            assertEquals(p,report.measurement().evidence().protocol());
            assertNull(report.measurement().charactersPerSecond());
            assertNull(report.measurement().estimatedTokensPerSecond());
            assertEquals(held ? "HELD" : "USED",tasks.db.queryForObject(
                    "SELECT quota FROM evaluation_attempt WHERE task_id=? AND completion_tokens IS NULL",String.class,id));
            var evidence = new StringBuilder(snap.toString());
            for (String table : List.of("task","attempt","progress","measurement","outbox"))
                for (var row : tasks.db.queryForList("SELECT * FROM evaluation_"+table+" WHERE task_id=?",id))
                    for (var v : row.values()) evidence.append(v instanceof byte[] bytes ? new String(bytes,UTF_8) : v);
            for (String marker : List.of(secret.substring(0,10),secret.substring(10,20),secret.substring(20),root,"private-prompt"))
                assertFalse(evidence.toString().contains(marker));
        }
    }

    public static List<String> verify(ChatAccess chat,String root,String secret,boolean interrupted,Protocol protocol) throws Exception {
        try (var pool=new TaskConfiguration().taskDatabase(new StandardEnvironment());
             var queue=new TaskQueue(Integer.parseInt(System.getenv("RL_TASK_MQ_PORT")));
             var http=HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
             var threads=Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks=new EvaluationTasks(pool,chat,System::nanoTime);
            var rollback = new java.util.concurrent.atomic.AtomicBoolean();
            var attempts = new java.util.concurrent.atomic.AtomicInteger();
            var manager = (org.springframework.jdbc.support.JdbcTransactionManager) tasks.tx.getTransactionManager();
            manager.addListener(new org.springframework.transaction.TransactionExecutionListener() {
                @Override public void beforeCommit(org.springframework.transaction.TransactionExecution tx) {
                    if (rollback.get() && attempts.incrementAndGet()==1)
                        throw new IllegalStateException("simulated settlement rollback");
                }
            });
            var worker = new TaskWorker(tasks,(request,grant,progress) -> {
                var result = new SingleModelStrategy(chat).execute(request,grant,progress);
                rollback.set(protocol != Protocol.CHAT);
                return result;
            });
            worker.reconcile();
            try (var app=new SpringApplicationBuilder(Server.class)
                    .initializers(ctx -> ctx.getBeanFactory().registerSingleton("evaluationTasks",tasks))
                    .run("--server.port=0","--server.address=127.0.0.1","--rl.tasks.enabled=true","--rl.progress.enabled=true")) {
                var endpoint=app.getBean(ProgressEndpoint.class);
                var plan=new TaskPlan("guest:"+UUID.randomUUID(),UUID.randomUUID(),root,"original","private-prompt",1,1,true,protocol);
                UUID task=tasks.submit(plan,secret.toCharArray());
                assertEquals(task,tasks.submit(plan,secret.toCharArray()));
                String id=task.toString();
                String url="http://127.0.0.1:"+app.getEnvironment().getProperty("local.server.port")+"/api/tasks/"+id+"/events";
                assertTrue(endpoint.issue("guest:wrong",task).isEmpty());
                String token=endpoint.issue(plan.owner(),task).orElseThrow();
                var body=HttpResponse.BodyHandlers.ofString();
                assertEquals(404,http.send(request(url.replace(id,UUID.randomUUID().toString()),token,null),body).statusCode());
                assertEquals(400,http.send(request(url,token,"x"),body).statusCode());
                assertEquals(400,http.send(request(url,token,"2"),body).statusCode());
                String temporary=endpoint.issue(plan.owner(),task).orElseThrow();
                var expired=http.send(request(url,temporary,null),HttpResponse.BodyHandlers.ofInputStream());
                assertEquals(200,expired.statusCode());
                if (!interrupted) {
                    var reader=new BufferedReader(new InputStreamReader(expired.body(),UTF_8));
                    String line;
                    int ids=0;
                    do {
                        line=reader.readLine();
                        assertNotNull(line);
                        if (line.startsWith("id:")) ids++;
                    } while (!line.equals(":heartbeat"));
                    assertEquals(1,ids);
                }
                endpoint.revoke(temporary);
                try (var stream=expired.body()) {
                    String untilRevoked=new String(stream.readAllBytes(),UTF_8);
                    assertFalse(untilRevoked.contains("event:sending"));
                }
                var live=http.send(request(url,token,null),HttpResponse.BodyHandlers.ofInputStream());
                assertEquals(200,live.statusCode());
                assertTrue(live.headers().firstValue("content-type").orElseThrow().startsWith("text/event-stream"));
                var slow=http.send(request(url,token,null),HttpResponse.BodyHandlers.ofInputStream());
                assertEquals(429,http.send(request(url,token,null),body).statusCode());
                var forbidden=List.of(root,secret,token,"private-prompt","12345-SENTINEL");
                new TaskOutbox(tasks,queue).publish(id);
                queue.send((id+":1").getBytes(US_ASCII));
                var consumed=threads.submit(() -> {
                    var hits=new java.util.concurrent.atomic.AtomicInteger();
                    long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
                    while (hits.get()<2 && System.nanoTime()<deadline) queue.receive(msg -> {
                        if (id.equals(msg)) hits.incrementAndGet();
                        return worker.consume(msg);
                    },item -> {
                        assertTrue(US_ASCII.decode(item.getBody().duplicate()).toString().matches("[a-f0-9-]{36}:1"));
                        assertTrue(item.getProperties().isEmpty());
                    });
                    return hits.get();
                });
                var first=new BufferedReader(new InputStreamReader(live.body(),UTF_8));
                StringBuilder seen=new StringBuilder();
                for (String line; (line=first.readLine())!=null;) {
                    seen.append(line).append('\n');
                    if (line.isEmpty() && seen.toString().contains("event:first_byte")) break;
                }
                assertTrue(seen.toString().contains("event:first_byte"));
                assertEquals("SENDING",tasks.query(plan.owner(),task).orElseThrow().state());
                first.close();
                assertTrue(consumed.get(40,TimeUnit.SECONDS)>=2);
                if (protocol != Protocol.CHAT) assertEquals(2,attempts.get());
                slow.body().close();
                var tail=http.send(request(url,token,"3"),body);
                assertEquals(200,tail.statusCode());
                assertFalse(tail.body().contains("event:first_byte"));
                assertTrue(tail.body().contains("event:first_text"));
                assertTrue(tail.body().contains("event:terminal"));
                assertEquals(204,http.send(request(url,token,"5"),body).statusCode());
                endpoint.revoke(token);
                assertEquals(404,http.send(request(url,token,null),body).statusCode());
                var view=tasks.query(plan.owner(),task).orElseThrow();
                assertEquals(interrupted ? "UNKNOWN" : "SUCCEEDED",view.state());
                assertEquals(interrupted ? 1 : 0,view.occupied());
                assertEquals(interrupted ? 0 : 1,view.used());
                var m=view.measurement();
                assertEquals(interrupted,m.charactersPerSecond()==null);
                boolean messages = protocol == Protocol.MESSAGES;
                boolean partial = interrupted && protocol != Protocol.CHAT;
                assertEquals(interrupted || messages,m.estimatedTokensPerSecond()==null);
                assertEquals(partial ? null : 13L,m.completionTokens());
                assertEquals(messages || partial ? null : 0L,m.reasoningTokens());
                if (protocol != Protocol.CHAT) assertEquals(protocol,m.evidence().protocol());
                assertEquals(17,m.characters());
                assertEquals(interrupted ? null : m.completionTokens(),tasks.db.queryForObject(
                        "SELECT completion_tokens FROM evaluation_attempt WHERE task_id=?",Long.class,id));
                if (protocol != Protocol.CHAT && !interrupted) {
                    assertEquals(messages ? 15L : 10L,tasks.db.queryForObject(
                            "SELECT prompt_tokens FROM evaluation_attempt WHERE task_id=?",Long.class,id));
                    assertEquals(messages ? null : 23L,tasks.db.queryForObject(
                            "SELECT total_tokens FROM evaluation_attempt WHERE task_id=?",Long.class,id));
                }
                var snapshot=tasks.snapshot(plan.owner(),task).orElseThrow();
                assertEquals(view,snapshot.report());
                assertEquals(1,snapshot.events().stream().filter(e -> e.kind().equals("terminal")).count());
                assertEquals(100,m.firstByteNs()/1e6,200);
                assertEquals(800,m.firstTextNs()/1e6,250);
                assertTrue(tail.body().contains(m.firstTextNs().toString()));
                System.out.printf("Stream interrupted=%s TTFB=%.1f ms TTFT=%.1f ms%n",
                        interrupted,m.firstByteNs()/1e6,m.firstTextNs()/1e6);
                var evidence=seen.append(tail.body()).append(snapshot);
                for (String table:List.of("task","outbox","attempt","measurement","progress")) {
                    var rows=tasks.db.queryForList("SELECT * FROM evaluation_"+table+" WHERE task_id=?",id);
                    assertEquals(table.equals("progress")?5:1,rows.size());
                    for (var row:rows) for (var value:row.values())
                        evidence.append(value instanceof byte[] bytes ? new String(bytes,UTF_8) : value);
                }
                for (String marker:forbidden) assertFalse(evidence.toString().contains(marker));
                return forbidden;
            }
        }
    }
}
