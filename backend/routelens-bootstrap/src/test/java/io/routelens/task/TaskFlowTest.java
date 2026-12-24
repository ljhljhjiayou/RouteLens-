package io.routelens.task;

import io.routelens.chat.ChatAccess;
import org.springframework.core.env.StandardEnvironment;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

public final class TaskFlowTest {
    @org.junit.jupiter.api.Test void legacyDigest() {
        var plan = new TaskPlan("guest:a",UUID.randomUUID(),"https://relay.example","m","x");
        assertEquals("d731bc27460fc0bcd32707ce28c2605e4df3cf524c716b23e444f31b7777595b",plan.digest());
        var stream = new TaskPlan(plan.owner(),plan.key(),plan.root(),"m","x",1,1,true);
        assertEquals("fcaaf83ab5cf54387f7a7066af7aa600d79126805987fc480b35e0fbf28ef4f6",stream.digest());
        assertEquals(stream.digest(),new TaskPlan(plan.owner(),plan.key(),plan.root(),"m","x",1,1,true,
                io.routelens.chat.Protocol.CHAT).digest());
    }

    public static void verifyFlow(ChatAccess client, String root, String marker) throws Exception {
        try (var pool = new TaskConfiguration().taskDatabase(new StandardEnvironment());
             var queue = new TaskQueue(Integer.parseInt(System.getenv("RL_TASK_MQ_PORT")));
             var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = new EvaluationTasks(pool,client,System::nanoTime);
            var worker = new TaskWorker(tasks);
            worker.reconcile();
            var outbox = new TaskOutbox(tasks,queue);
            var plan = new TaskPlan("guest:" + UUID.randomUUID(),UUID.randomUUID(),root,"original","private-prompt");
            var barrier = new CyclicBarrier(20);
            List<Future<UUID>> ids = new ArrayList<>();
            for (int i=0;i<20;i++) ids.add(threads.submit(() -> {
                barrier.await(10,TimeUnit.SECONDS);
                return tasks.submit(plan,marker.toCharArray());
            }));
            var task = ids.getFirst().get(20,TimeUnit.SECONDS);
            for (var future : ids) assertEquals(task,future.get(20,TimeUnit.SECONDS));
            assertThrows(IllegalArgumentException.class, () -> tasks.submit(
                    new TaskPlan(plan.owner(),plan.key(),root,"original","private-prompt",1,1,true),marker.toCharArray()));
            var id = task.toString();
            outbox.publish(id);
            String message = id + ":1";
            queue.send(message.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            var deliveries = new AtomicInteger();
            long end = System.nanoTime()+TimeUnit.SECONDS.toNanos(35);
            while (deliveries.get()<2 && System.nanoTime()<end) {
                queue.receive(received -> {
                    if (id.equals(received)) deliveries.incrementAndGet();
                    return worker.consume(received);
                },item -> {
                    String payload = java.nio.charset.StandardCharsets.US_ASCII.decode(item.getBody().duplicate()).toString();
                    assertTrue(payload.matches("[a-f0-9-]{36}:1"));
                    assertTrue(item.getProperties().isEmpty());
                });
            }
            assertTrue(deliveries.get()>=2);
            var view = tasks.query(plan.owner(),task).orElseThrow();
            assertEquals("SUCCEEDED",view.state());
            assertEquals(1,view.used());
            assertEquals(0,view.occupied());
            assertEquals(8L,view.totalTokens());
            assertNull(tasks.context(id));
            assertEquals(task,tasks.submit(plan,marker.toCharArray()));
            for (String table : List.of("task","outbox","attempt")) {
                var rows = tasks.db.queryForList("SELECT * FROM evaluation_"+table+" WHERE task_id=?",id);
                assertEquals(1,rows.size());
                for (Object field : rows.getFirst().values()) {
                    String value = field instanceof byte[] bytes ?
                            new String(bytes,java.nio.charset.StandardCharsets.UTF_8) : String.valueOf(field);
                    for (String forbidden : List.of(marker,root,"private-prompt","reply"))
                        assertFalse(value.contains(forbidden));
                }
            }
        }
    }
}
