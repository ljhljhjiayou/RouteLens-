package io.routelens.task;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariDataSource;
import io.routelens.chat.*;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.transaction.*;
import static java.math.BigDecimal.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named="RL_TASK_IT",matches="true")
class BudgetIntegrationTest {
    static HikariDataSource pool;
    @BeforeAll static void open() { pool=new TaskConfiguration().taskDatabase(new StandardEnvironment()); }
    @AfterAll static void close() { pool.close(); }

    final String owner="user:"+UUID.randomUUID();
    final PlanPreviewTest fixture=new PlanPreviewTest();
    final ObjectNode body=fixture.plan(1,false).put("planVersion",2);
    final ObjectNode limits=body.putObject("budget").put("requests",5).put("input",5000).put("output",1000)
            .put("durationSeconds",600).put("concurrency",2);
    final ChatAccess access=mock(ChatAccess.class);
    final AtomicLong ticks=new AtomicLong();
    EvaluationTasks tasks;
    UUID budget;

    @BeforeEach void setup() {
        body.putObject("depth").put("mode","QUICK");
        body.putObject("defaults").put("input",1000).put("output",200);
        fixture.at(body,"/rows/0/a").putObject("quote").put("mode","PER_MILLION").put("currency","USD")
                .put("inputPrice","2").put("outputPrice","8");
        when(access.budgetNanos()).thenReturn(30_000_000_000L);
        when(access.register(any(),any())).thenReturn(UUID.randomUUID());
        tasks=new EvaluationTasks(pool,access,ticks::get);
    }
    @AfterEach void release() {
        tasks.clear();
        new TaskWorker(tasks).reconcile();
    }
    void create() { budget=tasks.budgets.create(owner,UUID.randomUUID(),body); }
    BudgetBook.Snapshot view() { return tasks.budgets.snapshot(owner,budget); }
    TaskPlan plan(UUID key) {
        return new TaskPlan(owner,key,body.at("/a/root").asText(),body.at("/rows/0/a/model").asText(),
                EvaluationEndpoint.PROMPT,1,1,true,Protocol.valueOf(body.at("/a/protocol").asText()));
    }
    UUID submit(int slot,UUID previous,UUID key) {
        return tasks.submit(plan(key),PlanningRelay.KEY.toCharArray(),new BudgetBook.Position(budget,1,"a",slot,previous));
    }
    UUID submit(int slot) { return submit(slot,null,UUID.randomUUID()); }
    String state(UUID id) { return tasks.query(owner,id).orElseThrow().state(); }
    ChatResult received(Long in,Long out) {
        return new ChatResult(ChatResult.State.RECEIVED,ChatResult.Reason.OK,200,null,Measurement.missing("OK"),
                new ChatResult.Declared(in,out));
    }
    void consume(UUID id,ChatResult result) {
        assertTrue(new TaskWorker(tasks,(q,g,l)->result).consume(id.toString()));
    }
    void amount(String expected,BigDecimal actual) {
        assertEquals(0,new BigDecimal(expected).compareTo(actual),()->expected+" vs "+actual);
    }
    void after(int index,Runnable action) {
        ((ConfigurableTransactionManager)tasks.tx.getTransactionManager()).addListener(new TransactionExecutionListener(){
            int count;
            public void afterCommit(TransactionExecution tx,Throwable failure) {
                if (++count==index) action.run();
            }
        });
    }
    static void waitFor(CountDownLatch latch) {
        try { assertTrue(latch.await(12,TimeUnit.SECONDS)); }
        catch (InterruptedException e) { throw new AssertionError(e); }
    }

    @ParameterizedTest @ValueSource(booleans={true,false})
    void cancellationAtGate(boolean intentFirst) throws Exception {
        limits.putObject("amounts").put("USD","1");
        create();
        var first=submit(1);
        var second=submit(2);
        var waiting=submit(3);
        var entered=new CountDownLatch(1);
        var resume=new CountDownLatch(1);
        var calls=new AtomicInteger();
        var worker=new TaskWorker(tasks,(r,g,l)->{
            calls.incrementAndGet();
            return received(100L,50L);
        });
        after(intentFirst?2:1,()->{entered.countDown();waitFor(resume);});
        var run=CompletableFuture.supplyAsync(()->worker.consume(first.toString()));
        try {
            waitFor(entered);
            assertEquals(1,view().unsettled());
            assertTrue(tasks.cancel("guest:other",first).isEmpty());
            assertEquals(intentFirst?"SENDING":"CANCELLED",tasks.cancel(owner,first).orElseThrow().state());
            assertEquals(intentFirst?1:0,view().unsettled());
            assertEquals(intentFirst?1:0,tasks.capacity.stats().waiting());
            if (intentFirst) verify(access,never()).cancel(any(),any());
            tasks.budgets.add(owner,budget,UUID.randomUUID(),Map.of("input",ONE));
            tasks.cancel(owner,waiting);
            consume(second,received(100L,50L));
        } finally { resume.countDown(); }
        assertTrue(run.get());
        assertEquals(intentFirst?1:0,calls.get());
        assertEquals(intentFirst?"SUCCEEDED":"CANCELLED",state(first));
        assertEquals("CANCELLED",state(waiting));
        assertEquals(3,tasks.capacity.stats().released());
        assertThrows(IllegalArgumentException.class,()->submit(3,waiting,UUID.randomUUID()));
        assertThrows(IllegalArgumentException.class,()->submit(3));
        assertTrue(worker.consume(first.toString()));
        assertEquals(intentFirst?1:0,calls.get());
        assertEquals(5,tasks.capacity.stats().released()); // 两次非法重新绑定也归还各自的准入位
        var snap=view();
        assertEquals(600_000_000L,snap.deadlineUs()-snap.createdUs());
        assertEquals(0,snap.unsettled());
        amount(intentFirst?"3":"4",snap.balances().get("requests").available());
        amount(intentFirst?"4801":"4901",snap.balances().get("input").available());
        amount(intentFirst?"900":"950",snap.balances().get("output").available());
        amount(intentFirst?"0.9988":"0.9994",snap.balances().get("USD").available());
        assertTrue(snap.ledger().frozen().isEmpty());
        assertEquals(1,tasks.progress.events(first.toString()).stream().filter(e->e.kind().equals("terminal")).count());
    }

    @Test void cancellationRollbackAndLostReply() {
        create();
        var id=submit(1);
        ((ConfigurableTransactionManager)tasks.tx.getTransactionManager()).addListener(new TransactionExecutionListener(){
            int count;
            public void beforeCommit(TransactionExecution tx) {
                if (++count==1) throw new IllegalStateException("rollback");
            }
            public void afterCommit(TransactionExecution tx,Throwable failure) {
                if (count==2) throw new IllegalStateException("lost reply");
            }
        });
        assertThrows(IllegalStateException.class,()->tasks.cancel(owner,id));
        assertEquals("QUEUED",state(id));
        assertEquals(1,tasks.capacity.stats().executing());
        assertEquals("CANCELLED",tasks.cancel(owner,id).orElseThrow().state());
        assertEquals(1,tasks.capacity.stats().released());
        verify(access).cancel(any(),any());
    }

    @Test void maximumAndIdentity() {
        var p=fixture.plan(5,true).put("planVersion",2);
        p.putObject("depth").put("mode","DEEP");
        p.set("budget",limits);
        UUID key=UUID.randomUUID();
        budget=tasks.budgets.create(owner,key,p);
        var initial=view();
        assertEquals(budget,tasks.budgets.create(owner,key,p));
        assertEquals(initial.deadlineUs(),view().deadlineUs());
        assertEquals(10,initial.cells().size());
        assertTrue(initial.entries().isEmpty());
        assertThrows(IllegalArgumentException.class,()->tasks.budgets.snapshot(owner.replace("user","guest"),budget));
        assertThrows(IllegalArgumentException.class,()->tasks.budgets.add("guest:other",budget,key,Map.of("requests",ONE)));
        limits.put("requests",6);
        assertThrows(IllegalArgumentException.class,()->tasks.budgets.create(owner,key,p));
        assertThrows(IllegalArgumentException.class,()->submit(1));
        verify(access,never()).register(any(),any());
        var stored=tasks.db.queryForObject("SELECT cells FROM evaluation_budget WHERE budget_id=?",String.class,budget.toString());
        for (var text:List.of("relay.example","Vendor",EvaluationEndpoint.PROMPT,PlanningRelay.KEY)) assertFalse(stored.contains(text));
    }

    @Test void missingAndBinding() {
        limits.putObject("amounts").put("USD","1");
        var rows=body.withArray("rows");
        rows.add(rows.get(0).deepCopy()); rows.add(rows.get(0).deepCopy());
        fixture.at(body,"/rows/1/a").remove("quote");
        fixture.at(body,"/rows/2/a/quote").put("currency","CNY");
        create();
        UUID key=UUID.randomUUID();
        for (int n:List.of(2,3))
            assertThrows(IllegalArgumentException.class,()->tasks.submit(plan(key),null,new BudgetBook.Position(budget,n,"a",1,null)));
        verify(access,never()).register(any(),any());
        assertTrue(view().entries().isEmpty());
        UUID id=submit(1,null,key);
        assertEquals(id,submit(1,null,key));
        assertThrows(IllegalArgumentException.class,()->submit(2,null,key));
        assertThrows(IllegalArgumentException.class,()->submit(1));
        consume(id,received(0L,0L));
        limits.remove("amounts");
        create();
        var free=tasks.submit(plan(UUID.randomUUID()),"fixture".toCharArray(),new BudgetBook.Position(budget,2,"a",1,null));
        consume(free,received(null,null));
        assertFalse(view().ledger().used().containsKey("USD"));
    }

    @ParameterizedTest @ValueSource(strings={"requests","input","output","USD"})
    void lastAllowance(String dimension,@TempDir Path temp) throws Exception {
        try (var relay=new PlanningRelay(temp,0,0)) {
            relay.textDelay=0;
            tasks=new EvaluationTasks(pool,relay.chat,System::nanoTime);
            fixture.at(body,"/a").put("root",relay.a.root);
            if (dimension.equals("USD")) limits.putObject("amounts").put("USD","0.0036");
            else limits.put(dimension,dimension.equals("requests")?1:dimension.equals("input")?1000:200);
            create();
            var ids=List.of(submit(1),submit(2));
            var start=new CyclicBarrier(2);
            var entered=new CountDownLatch(1);
            var done=new CountDownLatch(1);
            var release=new CountDownLatch(1);
            relay.postGate=()->{entered.countDown();waitFor(release);};
            var worker=new TaskWorker(tasks);
            try (var executor=Executors.newVirtualThreadPerTaskExecutor()) {
                var futures=ids.stream().map(id->executor.submit(()->{
                    start.await(10,TimeUnit.SECONDS);
                    try { return worker.consume(id.toString()); } finally { done.countDown(); }
                })).toList();
                try {
                    waitFor(entered); waitFor(done);
                    var snap=view();
                    assertEquals(1,snap.unsettled());
                    var loser=snap.entries().stream().filter(e->"BLOCKED".equals(e.stage())).findFirst().orElseThrow();
                    assertEquals(dimension,loser.reason());
                    assertEquals(0,tasks.db.queryForObject("SELECT COUNT(*) FROM evaluation_attempt WHERE task_id=?",Integer.class,loser.task()));
                    assertEquals("CLOSED",tasks.db.queryForObject("SELECT state FROM evaluation_outbox WHERE task_id=?",String.class,loser.task()));
                    assertEquals(1,relay.a.posts.get()); assertEquals(1,relay.dnsCalls.get());
                    assertEquals(1,tasks.capacity.stats().executing());
                } finally { release.countDown(); }
                for (var future:futures) assertTrue(future.get());
            }
            amount("1",view().ledger().used().get("requests"));
            assertEquals(0,view().unsettled());
            assertTrue(tasks.capacity.all().isEmpty());
        }
    }

    @Test void waiting() {
        limits.put("concurrency",1);
        fixture.at(body,"/depth").put("mode","STANDARD");
        create();
        var first=submit(1);
        var second=submit(2);
        for (int i=3;i<=5;i++) submit(i);
        assertThrows(TaskCapacity.Full.class,()->submit(6));
        assertEquals(5,view().entries().size());
        assertTrue(view().ledger().reserved().isEmpty());
        var other=tasks.submit(plan(UUID.randomUUID()),"fixture".toCharArray());
        assertTrue(tasks.capacity.ready(tasks.capacity.get(other.toString())));
        consume(other,received(null,null));
        ticks.set(TimeUnit.SECONDS.toNanos(91));
        assertFalse(tasks.capacity.ready(tasks.capacity.get(second.toString())));
        new TaskWorker(tasks).reconcile();
        assertEquals("FAILED_UNSENT",state(first));
        assertTrue(tasks.capacity.ready(tasks.capacity.get(second.toString())));
        consume(second,received(null,null));
        assertEquals(1,tasks.capacity.stats().executing());
        tasks.budgets.add(owner,budget,UUID.randomUUID(),Map.of("concurrency",ONE));
        new TaskWorker(tasks).reconcile();
        assertEquals(2,tasks.capacity.stats().executing());
        ticks.set(TimeUnit.SECONDS.toNanos(301));
        new TaskWorker(tasks).reconcile();
        assertTrue(tasks.capacity.all().isEmpty());
    }

    @Test void automaticPromotion() {
        limits.put("concurrency",1);
        create();
        var first=submit(1);var second=submit(2);
        assertFalse(new TaskWorker(tasks).consume(second.toString()));
        consume(first,received(800L,100L));
        assertTrue(tasks.capacity.ready(tasks.capacity.get(second.toString())));
        consume(second,received(800L,null));
        amount("0.0056",view().ledger().used().get("USD"));
        amount("300",view().ledger().used().get("output"));
        amount("2",view().ledger().used().get("requests"));
    }

    @Test void blockedReceiptAndResume() {
        limits.put("requests",0);
        create();
        var key=UUID.randomUUID();
        var first=submit(1,null,key);
        after(1,()->{throw new IllegalStateException("lost response");});
        consume(first,null);
        assertEquals("BUDGET_BLOCKED",state(first));
        assertTrue(tasks.capacity.all().isEmpty());
        assertTrue(tasks.running.isEmpty());
        var next=submit(1,first,UUID.randomUUID());
        consume(next,null);
        assertEquals(first,submit(1,null,key));
        assertThrows(IllegalArgumentException.class,()->submit(1,first,UUID.randomUUID()));
        var addKey=UUID.randomUUID();
        var change=Map.of("requests",ONE);
        var receipt=tasks.budgets.add(owner,budget,addKey,change);
        tasks.budgets.add(owner,budget,UUID.randomUUID(),change);
        var retry=tasks.budgets.add(owner,budget,addKey,change);
        assertEquals(receipt.receipt(),retry.receipt());
        assertEquals(2,retry.current().ledger().limits().requests());
        assertThrows(IllegalArgumentException.class,()->tasks.budgets.add(owner,budget,addKey,Map.of("input",ONE)));
        assertThrows(IllegalArgumentException.class,()->submit(1));
        var last=submit(1,next,UUID.randomUUID());
        consume(last,received(0L,0L));
        assertEquals("SUCCEEDED",state(last));
        assertEquals("BUDGET_BLOCKED",state(next));
        assertThrows(IllegalArgumentException.class,()->submit(1,last,UUID.randomUUID()));
        assertEquals(1,view().entries().stream().filter(BudgetBook.Entry::current).count());
        consume(first,null);
        amount("1",view().ledger().used().get("requests"));
    }

    @ParameterizedTest @ValueSource(booleans={true,false})
    void overageOrder(boolean intentFirst) throws Exception {
        limits.put("output",500);
        create();
        var a=submit(1);var b=submit(2);
        var held=new CountDownLatch(1);var resume=new CountDownLatch(1);
        var runner=new TaskWorker(tasks,(req,g,l)->{
            if (req.scope().task().equals(b.toString()) && intentFirst) { held.countDown();waitFor(resume); }
            return received(100L,req.scope().task().equals(a.toString())?400L:200L);
        });
        if (!intentFirst) after(1,()->{held.countDown();waitFor(resume);});
        var pending=CompletableFuture.supplyAsync(()->runner.consume(b.toString()));
        try {
            waitFor(held);
            assertTrue(runner.consume(a.toString()));
            amount("100",view().balances().get("output").excess());
        } finally { resume.countDown(); }
        assertTrue(pending.get());
        assertEquals(intentFirst?"SUCCEEDED":"BUDGET_BLOCKED",state(b));
        var balance=view().balances().get("output");
        amount("100",intentFirst?balance.excess():balance.available());
    }

    @Test void frozenAndFailures() {
        create();
        consume(submit(1),new ChatResult(ChatResult.State.UNSENT,ChatResult.Reason.TLS,null,null));
        consume(submit(2),new ChatResult(ChatResult.State.RECEIVED,ChatResult.Reason.LIMITED,429,null));
        var pending=submit(3);
        consume(pending,new ChatResult(ChatResult.State.UNKNOWN,ChatResult.Reason.TIMEOUT,null,null));
        consume(pending,null);
        tasks.budgets.add(owner,budget,UUID.randomUUID(),Map.of("input",ONE));
        var snap=view();
        amount("0.0036",snap.ledger().used().get("USD"));
        amount("0.0036",snap.ledger().frozen().get("USD"));
        amount("3",snap.balances().get("requests").available());
        assertThrows(IllegalArgumentException.class,()->submit(3,pending,UUID.randomUUID()));
        assertTrue(tasks.capacity.all().isEmpty());
    }

    @Test @Timeout(75)
    void duplicateAfterLostPublication(@TempDir Path temp) throws Exception {
        try (var relay=new PlanningRelay(temp,0,0);
             var queue=new TaskQueue(Integer.parseInt(System.getenv("RL_TASK_MQ_PORT")))) {
            tasks=new EvaluationTasks(pool,relay.chat,System::nanoTime);
            fixture.at(body,"/a").put("root",relay.a.root);
            create();
            var id=submit(1);
            var key=id.toString();
            new TaskOutbox(tasks,payload->{
                queue.send(payload);
                throw new java.io.IOException("reply lost");
            }).publish(key);
            assertEquals(1,tasks.db.update("""
                    UPDATE evaluation_outbox SET state='PUBLISHING',due_at=NOW(6),lease_token=?
                    WHERE task_id=? AND state='PENDING' AND last_error='SEND_UNCONFIRMED'
                    """,UUID.randomUUID().toString(),key));
            new TaskOutbox(tasks,queue).publish(key);
            var worker=new TaskWorker(tasks);
            var ids=new HashSet<String>();
            String unconfirmed=null;
            boolean redelivered=false;
            while (ids.size()<2 || !redelivered) {
                var mqId=new AtomicReference<String>();
                var item=queue.pull(java.time.Duration.ofSeconds(10),msg->mqId.set(msg.getMessageId().toString()));
                if (item==null) continue;
                if (!item.process(key::equals)) {
                    if (item.process(worker::consume)) item.ack();
                    continue;
                }
                ids.add(mqId.get());
                assertTrue(item.process(worker::consume));
                if (unconfirmed==null) {
                    unconfirmed=mqId.get(); // 模拟确认前连接中断
                    continue;
                }
                if (unconfirmed.equals(mqId.get())) redelivered=true;
                item.ack();
            }
            assertEquals(1,relay.a.posts.get());
            amount("1",view().ledger().used().get("requests"));
            assertEquals(0,view().unsettled());
            assertEquals(1,tasks.db.queryForObject("SELECT COUNT(*) FROM evaluation_attempt WHERE task_id=?",Integer.class,key));
            assertEquals(1,tasks.progress.events(key).stream().filter(e->e.kind().equals("terminal")).count());
        }
    }

    @Test void threeProtocolsThroughQueue(@TempDir Path temp) throws Exception {
        try (var relay=new PlanningRelay(temp,0,0)) {
            relay.textDelay=0;
            tasks=new EvaluationTasks(pool,relay.chat,System::nanoTime);
            fixture.at(body,"/a").put("root",relay.a.root);
            try (var runtime=new TaskRuntime(tasks,Integer.parseInt(System.getenv("RL_TASK_MQ_PORT")))) {
                for (var protocol:Protocol.values()) {
                    fixture.at(body,"/a").put("protocol",protocol.name());
                    create();
                    var before=relay.a.posts.get();
                    var id=submit(1);
                    var limit=System.nanoTime()+TimeUnit.SECONDS.toNanos(40);
                    while ((!tasks.capacity.all().isEmpty() || tasks.running.contains(id.toString())) && System.nanoTime()<limit)
                        Thread.sleep(50);
                    assertEquals("SUCCEEDED",state(id));
                    assertEquals(before+1,relay.a.posts.get());
                    assertTrue(tasks.capacity.all().isEmpty());
                    var snap=view();
                    assertEquals(protocol,snap.cells().getFirst().protocol());
                    assertEquals(0,snap.unsettled());
                    amount("1",snap.ledger().used().get("requests"));
                    amount("4",snap.balances().get("requests").available());
                    amount("13",snap.ledger().used().get("output"));
                    amount(switch(protocol){case CHAT->"1000";case RESPONSES->"10";case MESSAGES->"15";},snap.ledger().used().get("input"));
                    assertEquals(protocol==Protocol.CHAT?"ESTIMATE":"DECLARED",snap.entries().getFirst().inputSource());
                    assertEquals("DECLARED",snap.entries().getFirst().outputSource());
                    assertEquals("terminal",tasks.snapshot(owner,id).orElseThrow().events().getLast().kind());
                    System.out.println("BUDGET "+protocol+" posts=1 used="+snap.ledger().used()+" frozen="+snap.ledger().frozen());
                }
            }
        }
    }

    @ParameterizedTest @ValueSource(ints={-1,0,1})
    void durationBoundary(int delta) {
        long micros=System.currentTimeMillis()*1000;
        var dbTime=new AtomicLong(micros);
        tasks=new EvaluationTasks(pool,access,ticks::get,dbTime::get);
        create();
        dbTime.addAndGet(570_000_000L-delta);
        var id=submit(1);
        var calls=new AtomicInteger();
        assertTrue(new TaskWorker(tasks,(q,g,p)->{calls.incrementAndGet();return received(null,null);}).consume(id.toString()));
        assertEquals(delta<0?0:1,calls.get());
        assertEquals(delta<0?"BUDGET_BLOCKED":"SUCCEEDED",state(id));
    }

    @Test void deadlineAfterClaimAndAddition() {
        var time=new AtomicLong(System.currentTimeMillis()*1000);
        tasks=new EvaluationTasks(pool,access,ticks::get,time::get);
        create();
        var id=submit(1);
        after(1,()->time.addAndGet(1800_000_000L));
        consume(id,null);
        assertEquals("BUDGET_BLOCKED",state(id));
        assertEquals("RELEASED",tasks.db.queryForObject("SELECT quota FROM evaluation_attempt WHERE task_id=?",String.class,id.toString()));
        assertEquals(0,view().unsettled());
        var shortDelta=Map.of("durationSeconds",valueOf(300));
        assertFalse(tasks.budgets.trial(owner,budget,shortDelta).enoughTime());
        var first=tasks.budgets.add(owner,budget,UUID.randomUUID(),shortDelta);
        assertEquals(time.get()-900_000_000L,first.current().deadlineUs());
        var next=tasks.budgets.add(owner,budget,UUID.randomUUID(),Map.of("durationSeconds",valueOf(960)));
        assertTrue(next.receipt().enoughTime());
        assertEquals(time.get()+60_000_000L,next.current().deadlineUs());
        assertEquals("BUDGET_BLOCKED",state(id));
        assertThrows(IllegalArgumentException.class,()->tasks.budgets.add(owner,budget,UUID.randomUUID(),
                Map.of("durationSeconds",valueOf(Limits.MAX_SECONDS),"input",ONE)));
        assertEquals(5000,view().ledger().limits().input());
    }

    @Test void restartBeforeAndAfterIntent() {
        create();
        var worker=new TaskWorker(tasks);
        String a=submit(1).toString(),b=submit(2).toString();
        tasks.tx.executeWithoutResult(s->{
            assertTrue(worker.claim(a,"a"));
            assertTrue(worker.claim(b,"b"));
            worker.intent(b,"b");
        });
        assertEquals(2,view().unsettled());
        tasks.clear();
        tasks=new EvaluationTasks(pool,access,ticks::get);
        var restart=new TaskWorker(tasks);
        restart.reconcile();
        assertTrue(restart.consume(a)); assertTrue(restart.consume(b));
        assertEquals(0,view().unsettled());
        amount("1",view().ledger().frozen().get("requests"));
        amount("4",view().balances().get("requests").available());
    }

    @Test void bindingRacesAndAdmissionRollback() throws Exception {
        limits.put("requests",0);
        create();
        when(access.register(any(),any())).thenThrow(new IllegalStateException("rollback")).thenReturn(UUID.randomUUID());
        assertThrows(IllegalStateException.class,()->submit(1));
        assertTrue(view().entries().isEmpty());
        assertTrue(tasks.capacity.all().isEmpty());
        var first=race(null,null);
        consume(first,null);
        var second=race(first,null);
        consume(second,null);
        var next=race(second,second);
        assertEquals(3,view().entries().size());
        assertEquals("QUEUED",state(next));
        assertThrows(IllegalArgumentException.class,()->submit(1,first,UUID.randomUUID()));
    }

    UUID race(UUID a,UUID b) throws Exception {
        var barrier=new CyclicBarrier(2);
        try (var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var futures=Arrays.asList(a,b).stream().map(previous->executor.submit(()->{
                barrier.await(5,TimeUnit.SECONDS);
                try { return submit(1,previous,UUID.randomUUID()); }
                catch (IllegalArgumentException conflict) { return null; }
            })).toList();
            var winners=new ArrayList<UUID>();
            for (var future:futures) {
                var id=future.get();
                if (id!=null) winners.add(id);
            }
            assertEquals(1,winners.size());
            return winners.getFirst();
        }
    }

    @ParameterizedTest @ValueSource(booleans={true,false})
    void concurrentAddSettleAndRead(boolean freeze) throws Exception {
        create();
        var id=submit(1);
        var key=UUID.randomUUID();
        var delta=Map.of("input",ONE);
        var barrier=new CyclicBarrier(4);
        try (var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var futures=List.of(key,key,UUID.randomUUID()).stream().map(k->executor.submit(()->{
                barrier.await(5,TimeUnit.SECONDS);
                return tasks.budgets.add(owner,budget,k,delta);
            })).toList();
            var finish=executor.submit(()->{
                barrier.await(5,TimeUnit.SECONDS);
                consume(id,freeze ? new ChatResult(ChatResult.State.UNKNOWN,ChatResult.Reason.TIMEOUT,null,null) : received(800L,100L));
                return true;
            });
            do {
                var snap=view();
                var e=snap.entries().getFirst();
                assertEquals("RESERVED".equals(e.stage())?1:0,snap.unsettled());
                for (var stage:List.of("RESERVED","HELD","USED")) {
                    var data=switch(stage){case "RESERVED"->snap.ledger().reserved();case "HELD"->snap.ledger().frozen();default->snap.ledger().used();};
                    amount(stage.equals(e.stage())?"1":"0",data.getOrDefault("requests",ZERO));
                }
            } while (!finish.isDone());
            finish.get();
            for (var f:futures) f.get();
        }
        assertEquals(5002,view().ledger().limits().input());
        amount(freeze?"4002":"4202",view().balances().get("input").available());
    }

    @Test void lostAdditionAndSubmissionReply() {
        limits.put("requests",1);
        create();
        var key=UUID.randomUUID();
        after(1,()->{throw new IllegalStateException("lost");});
        var id=submit(1,null,key);
        assertEquals(id,submit(1,null,key));
        after(1,()->{throw new IllegalStateException("lost");});
        var delta=Map.of("requests",ONE);
        assertThrows(IllegalStateException.class,()->tasks.budgets.add(owner,budget,key,delta));
        assertEquals(2,tasks.budgets.add(owner,budget,key,delta).current().ledger().limits().requests());
    }

    @Test void extremes() {
        var price="999999999999.99999999";
        fixture.at(body,"/rows/0/a/quote").put("inputPrice",price).put("outputPrice",price);
        create();
        var cell=view().cells().getFirst();
        var cost=cell.cost(Long.MAX_VALUE,Long.MAX_VALUE);
        var total=new TreeMap<String,BigDecimal>();
        for (int i=0;i<600;i++) BudgetLedger.merge(total,cost);
        amount("5534023222112865484200",total.get("input"));
        amount(valueOf(Long.MAX_VALUE).multiply(valueOf(1200)).multiply(new BigDecimal(price)).movePointLeft(6).toPlainString(),total.get("USD"));
        consume(submit(1),received(Long.MAX_VALUE,Long.MAX_VALUE));
        assertEquals(cost,view().ledger().used());
        amount("0",view().balances().get("input").available());
        limits.put("input",600_000_000_001L);
        assertThrows(IllegalArgumentException.class,this::create);
    }

    @Test void unavailableDatabase() {
        var data=mock(javax.sql.DataSource.class);
        var unavailable=new EvaluationTasks(data,access,ticks::get);
        assertThrows(RuntimeException.class,()->unavailable.budgets.create(owner,UUID.randomUUID(),body));
        verify(access,never()).register(any(),any());
    }

    @Test void sweepExpiredPlanAndRefreshAfterLostNotification() {
        limits.put("concurrency",1);
        create();
        var active=submit(1);
        var waiting=submit(2);
        after(1,()->{throw new IllegalStateException("lost");});
        assertThrows(IllegalStateException.class,()->tasks.budgets.add(owner,budget,UUID.randomUUID(),Map.of("concurrency",ONE)));
        assertEquals(1,tasks.capacity.stats().waiting());
        new TaskWorker(tasks).reconcile();
        assertEquals(2,tasks.capacity.stats().executing());
        consume(active,received(0L,0L));
        consume(waiting,received(0L,0L));
        limits.put("durationSeconds",1);
        create();
        var a=submit(1);var b=submit(2);
        new TaskWorker(tasks).reconcile();
        assertEquals("BUDGET_BLOCKED",state(a));
        assertEquals("BUDGET_BLOCKED",state(b));
        assertTrue(tasks.capacity.all().isEmpty());
        var c=submit(3);
        ticks.set(TimeUnit.SECONDS.toNanos(300));
        new TaskWorker(tasks).reconcile();
        assertEquals("NEED_AUTH",state(c));
    }

    @Test void expiredAtAccessAndTimeout(@TempDir Path dir) throws Exception {
        try (var relay=new PlanningRelay(dir,0,0)) {
            var now=new AtomicLong(System.currentTimeMillis()*1000);
            tasks=new EvaluationTasks(pool,relay.chat,ticks::get,now::get);
            fixture.at(body,"/a").put("root",relay.a.root);
            limits.put("durationSeconds",10);
            create();
            var id=submit(1);
            after(2,()->ticks.incrementAndGet());
            var worker=new TaskWorker(tasks);
            assertTrue(worker.consume(id.toString()));
            assertEquals(0,relay.dnsCalls.get());
            assertEquals("BUDGET_BLOCKED",state(id));
            assertEquals(0,view().unsettled());
            limits.put("durationSeconds",600);
            create();
            relay.textDelay=12000;
            var timed=submit(1);
            assertTrue(worker.consume(timed.toString()));
            assertEquals("UNKNOWN",state(timed));
            assertTrue(worker.consume(timed.toString()));
            amount("1",view().ledger().frozen().get("requests"));
            assertEquals(1,relay.a.posts.get());
        }
    }

    @ParameterizedTest @ValueSource(ints={1,2,3})
    void lostWorkerCommit(int step) {
        create();
        var id=submit(1);
        after(step,()->{throw new IllegalStateException("lost");});
        var sent=new AtomicInteger();
        var worker=new TaskWorker(tasks,(q,g,p)->{sent.incrementAndGet();return received(0L,0L);});
        if (step==2) {
            assertThrows(IllegalStateException.class,()->worker.consume(id.toString()));
            worker.reconcile();
            amount("1",view().ledger().frozen().get("requests"));
        } else {
            assertTrue(worker.consume(id.toString()));
            amount("1",view().ledger().used().get("requests"));
        }
        assertTrue(worker.consume(id.toString()));
        assertEquals(step==2?0:1,sent.get());
        assertEquals(0,view().unsettled());
        assertTrue(tasks.capacity.all().isEmpty());
    }

    @Test void explicitErrorAndActualOverage() {
        limits.put("output",250);
        create();
        var id=submit(1);
        consume(id,new ChatResult(ChatResult.State.RECEIVED,ChatResult.Reason.RESPONSE_FAILED,200,null,
                Measurement.missing("RESPONSE_FAILED"),new ChatResult.Declared(800L,260L)));
        assertEquals("FAILED_RECEIVED",state(id));
        amount("10",view().balances().get("output").excess());
        var next=submit(2);
        consume(next,null);
        assertEquals("BUDGET_BLOCKED",state(next));
        amount("1",view().ledger().used().get("requests"));
    }

    @Test void incompleteEstimatesDoNotConsumeKey() {
        UUID key=UUID.randomUUID();
        for (var dimension:List.of("input","output")) {
            var defaults=fixture.at(body,"/defaults");
            defaults.remove(dimension);
            create();
            assertThrows(IllegalArgumentException.class,()->submit(1,null,key));
            assertTrue(tasks.submission(owner,key).isEmpty());
            assertTrue(tasks.capacity.all().isEmpty());
            defaults.put(dimension,0);
        }
        limits.put("input",0).put("output",0);
        create();
        var id=submit(1,null,key);
        consume(id,received(0L,0L));
        assertEquals("SUCCEEDED",state(id));
        amount("0",view().ledger().used().get("USD"));
    }
}
