package io.routelens.task;

import io.routelens.chat.PlanningRelay;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="RL_TASK_IT", matches="true")
class TaskCrashTest {
    enum Point {
        ACCEPT, PUBLISH, CLAIM, ROLLBACK, CANCEL, INTENT, RECEIVED, PARTIAL, SETTLE, SUCCESS, LIMITED, SINGLE, DRAIN, AGAIN;
        boolean posted() { return ordinal()>=RECEIVED.ordinal() && ordinal()<=SINGLE.ordinal(); }
        String expected() {
            return switch(this) {
                case ACCEPT,PUBLISH,CLAIM,ROLLBACK -> "NEED_AUTH";
                case CANCEL -> "CANCELLED";
                case SUCCESS -> "SUCCEEDED";
                case LIMITED -> "FAILED_RECEIVED";
                default -> "UNKNOWN";
            };
        }
    }

    @Test void restart(@TempDir Path dir) throws Exception {
        String cp=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
        var args=dir.resolve("classpath");
        Files.writeString(args,"-cp \""+cp.replace('\\','/')+"\"");
        try (var relay=new PlanningRelay(dir,0,0)) {
            for (Point point:Point.values()) {
                int before=relay.a.posts.get();
                relay.chatScenario(point==Point.LIMITED?"limited":"success");
                relay.textDelay=point==Point.PARTIAL || point==Point.SINGLE?4000:0;
                var release=new CountDownLatch(1);
                relay.postGate=()->{
                    if (point==Point.RECEIVED) {
                        try {
                            Files.createFile(dir.resolve("post-arrived.flag"));
                            release.await(18,TimeUnit.SECONDS);
                        } catch (Exception e) { throw new AssertionError(e); }
                    }
                };
                var child=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                        "@"+args,TaskCrashTest.class.getName(),dir.toString(),relay.a.root,point.name())
                        .redirectErrorStream(true).start();
                var output=Thread.startVirtualThread(()->{
                    try (var lines=child.inputReader()) {
                        lines.lines().filter(line->!line.contains(" INFO ")).forEach(System.out::println);
                    } catch (java.io.IOException e) { throw new AssertionError(e); }
                });
                try {
                    assertTrue(child.waitFor(100,TimeUnit.SECONDS),point.name());
                    output.join();
                    assertEquals(point.ordinal()<Point.DRAIN.ordinal()?72:0,child.exitValue(),point.name());
                } finally {
                    release.countDown();
                    if (child.isAlive()) child.destroyForcibly().waitFor();
                }
                assertEquals(before+(point.posted()?1:0),relay.a.posts.get(),point.name());
                System.out.printf("CRASH %s posts=%d->%d%n",point,before,relay.a.posts.get());
            }
        }
    }

    static void halt(Point point) {
        System.out.println("BARRIER "+point);
        System.out.flush();
        Runtime.getRuntime().halt(72);
    }

    // 每个新进程先处理上次遗留的消息，再注入下一次故障。最后两轮只恢复。
    public static void main(String[] args) throws Exception {
        Path dir=Path.of(args[0]);
        Point point=Point.valueOf(args[2]);
        BudgetIntegrationTest.open();
        var f=new BudgetIntegrationTest();
        try (var chat=PlanningRelay.childClient(dir);
             var queue=new TaskQueue(Integer.parseInt(System.getenv("RL_TASK_MQ_PORT")))) {
            f.setup();
            f.tasks=new EvaluationTasks(BudgetIntegrationTest.pool,chat,System::nanoTime);
            var tasks=f.tasks;
            var worker=new TaskWorker(tasks);
            worker.reconcile();
            for (Point prior:Point.values()) {
                if (prior==point || prior==Point.DRAIN) break;
                var id=Files.readString(dir.resolve(prior.name()));
                if (prior.ordinal()+1==point.ordinal()) {
                    queue.send((id+":1").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                    for (int i=0;i<(prior==Point.ACCEPT?1:2);i++) {
                        var delivery=next(queue,id);
                        assertTrue(delivery.process(worker::consume));
                        delivery.ack();
                    }
                }
                assertTrue(worker.consume(id));
                verify(tasks,id,prior);
            }
            if (point==Point.DRAIN || point==Point.AGAIN) return;
            f.fixture.at(f.body,"/a").put("root",args[1]).put("protocol","CHAT");
            f.create();
            String id=(point==Point.SINGLE?tasks.submit(f.plan(UUID.randomUUID()),PlanningRelay.KEY.toCharArray()):f.submit(1)).toString();
            Files.writeString(dir.resolve(point.name()),id);
            if (point==Point.ACCEPT) halt(point);
            new TaskOutbox(tasks,queue).publish(id);
            if (point==Point.PUBLISH) halt(point);
            var delivery=next(queue,id);
            var thread=Thread.currentThread();
            ((ConfigurableTransactionManager)tasks.tx.getTransactionManager()).addListener(new TransactionExecutionListener(){
                int commits;
                public void beforeCommit(TransactionExecution tx) {
                    if (Thread.currentThread()!=thread) return;
                    if (point==Point.ROLLBACK && commits==1 || point==Point.SETTLE && commits==2) halt(point);
                }
                public void afterCommit(TransactionExecution tx,Throwable failure) {
                    if (Thread.currentThread()!=thread || failure!=null) return;
                    commits++;
                    if (point==Point.CLAIM && commits==1 || point==Point.INTENT && commits==2
                            || point==Point.CANCEL && commits==1) halt(point);
                }
            });
            if (point==Point.CANCEL) tasks.cancel(f.owner,UUID.fromString(id));
            if (point==Point.RECEIVED || point==Point.PARTIAL || point==Point.SINGLE)
                Thread.startVirtualThread(()->{
                    while (true) {
                        if (point==Point.RECEIVED?Files.exists(dir.resolve("post-arrived.flag")):
                                tasks.progress.events(id).stream().anyMatch(e->e.kind().equals("first_text"))) halt(point);
                        try { Thread.sleep(20); } catch (InterruptedException e) { return; }
                    }
                });
            assertTrue(delivery.process(worker::consume));
            if (point==Point.SUCCESS || point==Point.LIMITED) halt(point);
            fail("Missed barrier "+point);
        } finally { BudgetIntegrationTest.close(); }
    }

    static TaskQueue.Delivery next(TaskQueue queue,String id) throws Exception {
        while (true) {
            var item=queue.pull(Duration.ofSeconds(10));
            if (item==null) continue;
            if (item.process(id::equals)) return item;
            item.ack();
        }
    }

    static void verify(EvaluationTasks tasks,String id,Point prior) {
        var row=tasks.db.queryForMap("""
                SELECT t.state,o.state event,o.lease_token,a.quota,a.intent_at,a.execution_token,a.http_status,b.stage
                FROM evaluation_task t JOIN evaluation_outbox o USING(task_id)
                LEFT JOIN evaluation_attempt a USING(task_id) LEFT JOIN evaluation_budget_task b USING(task_id)
                WHERE task_id=?
                """,id);
        assertEquals(prior.expected(),row.get("state"),prior.name());
        assertEquals("CLOSED",row.get("event"));
        assertNull(row.get("lease_token"));
        boolean attempted=prior!=Point.ACCEPT && prior!=Point.PUBLISH && prior!=Point.CANCEL;
        assertEquals(attempted,row.get("execution_token")!=null);
        assertEquals(prior.posted() || prior==Point.INTENT,row.get("intent_at")!=null);
        String quota=switch(prior.expected()){
            case "UNKNOWN" -> "HELD";
            case "SUCCEEDED","FAILED_RECEIVED" -> "USED";
            default -> "RELEASED";
        };
        assertEquals(attempted?quota:null,row.get("quota"));
        assertEquals(prior==Point.SINGLE?null:quota,row.get("stage"));
        if (prior==Point.LIMITED) assertEquals(429,((Number)row.get("http_status")).intValue());
        var events=tasks.progress.events(id);
        assertEquals(1,events.stream().filter(e->e.kind().equals("terminal")).count());
        if (prior==Point.PARTIAL || prior==Point.SINGLE) assertTrue(events.stream().anyMatch(e->e.kind().equals("first_text")));
        System.out.printf("RECOVER %s %s %s %s%n",prior,id,row.get("state"),row.get("quota"));
    }
}
