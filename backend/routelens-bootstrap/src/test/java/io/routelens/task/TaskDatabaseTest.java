package io.routelens.task;

import io.routelens.chat.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import com.zaxxer.hikari.HikariDataSource;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named="RL_TASK_IT",matches="true")
class TaskDatabaseTest {
    static HikariDataSource pool;
    final AtomicLong clock = new AtomicLong();
    final ChatAccess chat = mock(ChatAccess.class);
    final String owner = "user:" + UUID.randomUUID();
    final TaskPlan plan = new TaskPlan(owner, UUID.randomUUID(),"https://relay.example/v1","m","fixture");
    EvaluationTasks tasks;
    JdbcTemplate db;

    @BeforeAll static void open() { pool = new TaskConfiguration().taskDatabase(new StandardEnvironment()); }
    @AfterAll static void close() { pool.close(); }
    @BeforeEach void setup() {
        when(chat.register(any(),any())).thenReturn(UUID.randomUUID());
        tasks = new EvaluationTasks(pool, chat, clock::get);
        db = tasks.db;
    }

    String submit() { return tasks.submit(plan, "fixture-key".toCharArray()).toString(); }
    int count(String table, String id) {
        return db.queryForObject("SELECT COUNT(*) FROM evaluation_" + table + " WHERE task_id=?",Integer.class,id);
    }

    UUID stream(int limit) {
        return tasks.submit(new TaskPlan(owner,UUID.randomUUID(),plan.root(),"m","fixture",1,limit,true),
                "fixture-key".toCharArray());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "OK,RECEIVED,SUCCEEDED,1,0", "NO_VISIBLE_TEXT,RECEIVED,FAILED_RECEIVED,1,0",
        "EMPTY_BODY,UNKNOWN,UNKNOWN,0,1", "INCOMPLETE_STREAM,UNKNOWN,UNKNOWN,0,1"
    })
    void browserReport(ChatResult.Reason reason, ChatResult.State outcome, String state, int used, int held) throws Exception {
        var key=UUID.randomUUID();
        var p=new TaskPlan(owner,key,plan.root(),"m:v1","fixture",1,1,true);
        UUID id=tasks.submit(p,"fixture-key".toCharArray());
        assertEquals(id,tasks.submission(owner,key).orElseThrow());
        assertTrue(tasks.submission("guest:other",key).isEmpty());
        assertTrue(tasks.snapshot("guest:other",id).isEmpty());
        boolean ok=reason==ChatResult.Reason.OK;
        Long first=ok || reason==ChatResult.Reason.INCOMPLETE_STREAM ? 800L : null;
        var measure=new Measurement(1,100L,first,first,1600L,0,0,0,ok ? 10.0 : null,
                ok ? null : reason.name(),null,null,false,false,null,"NO_USAGE",null);
        when(chat.execute(any(),any(),any())).thenReturn(new ChatResult(outcome,reason,200,null,measure));
        var worker=new TaskWorker(tasks);
        var before=tasks.snapshot(owner,id).orElseThrow();
        assertNull(before.report());
        assertEquals(1,before.cursor());
        var run=CompletableFuture.runAsync(() -> assertTrue(worker.consume(id.toString())));
        do {
            var current=tasks.snapshot(owner,id).orElseThrow();
            assertEquals(current.events().size(),current.cursor());
            assertEquals(current.events().getLast().kind().equals("terminal"),current.report()!=null);
            assertEquals(state.equals(current.state()),current.report()!=null);
        } while(!run.isDone());
        run.get();
        assertTrue(worker.consume(id.toString()));
        verify(chat).execute(any(),any(),any());
        var snap=tasks.snapshot(owner,id).orElseThrow();
        var report=snap.report();
        assertEquals(state,report.state());
        assertEquals(reason.name(),report.reason());
        assertEquals(used,report.used());
        assertEquals(held,report.occupied());
        assertEquals(measure,report.measurement());
        assertTrue(java.time.Duration.between(report.created(),java.time.Instant.now()).abs().toMinutes()<2);
        var json=new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules().writeValueAsString(snap);
        for (var marker : List.of(owner,plan.root(),"fixture","m:v1","fixture-key")) assertFalse(json.contains(marker));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value=Protocol.class,names={"RESPONSES","MESSAGES"})
    void protocolRecovery(Protocol protocol) throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var old = Measurement.missing("PENDING");
        assertFalse(mapper.writeValueAsString(old).contains("evidence"));
        assertEquals(old,TaskProgress.decode(mapper.writeValueAsString(old)));
        var p = new TaskPlan(owner,plan.key(),plan.root(),"m","fixture",1,1,true,protocol);
        var id = tasks.submit(p,"fixture-key".toCharArray());
        assertEquals(id,tasks.submit(p,null));
        for (var other : Protocol.values()) if (other != protocol)
            assertThrows(IllegalArgumentException.class,() -> tasks.submit(
                    new TaskPlan(owner,plan.key(),plan.root(),"m","fixture",1,1,true,other),null));
        var zero = tasks.submit(new TaskPlan(owner,UUID.randomUUID(),plan.root(),"m","fixture",1,0,true,protocol),null);
        assertEquals(protocol,tasks.query(owner,zero).orElseThrow().measurement().evidence().protocol());
        var restarted = new EvaluationTasks(pool,chat,clock::get);
        assertTrue(new TaskWorker(restarted).consume(id.toString()));
        var report = restarted.snapshot(owner,id).orElseThrow().report();
        assertEquals("NEED_AUTH",report.state());
        assertEquals(protocol,report.measurement().evidence().protocol());
        verify(chat,never()).execute(any(),any(),any());
        tasks.clear();
    }

    @Test void milestones() throws Exception {
        var zero = stream(0);
        assertEquals(2,count("progress",zero.toString()));
        assertEquals("LIMIT_REACHED",tasks.query(owner,zero).orElseThrow().measurement().characterReason());
        UUID task = stream(1);
        String id = task.toString();
        var worker = new TaskWorker(tasks);
        String token = UUID.randomUUID().toString();
        tasks.tx.executeWithoutResult(s -> {
            assertTrue(worker.claim(id,token));
            worker.intent(id,token);
        });
        var partial = new Measurement(1,100L,800L,800L,null,3,3,1,null,"PENDING",
                null,null,false,false,null,"PENDING",null);
        var listener = tasks.progress.listener(id);
        tasks.tx.executeWithoutResult(s -> {
            db.queryForList("SELECT task_id FROM evaluation_task WHERE task_id=? FOR UPDATE",id);
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(1), () -> {
                listener.accept(partial);
                listener.accept(partial);
            });
            assertEquals(2,count("progress",id));
        });
        for (int i=0;i<100 && count("progress",id)<4;i++) Thread.sleep(20);
        assertEquals(4,count("progress",id));
        tasks.tx.executeWithoutResult(s -> {
            tasks.progress.save(id,partial,true);
            s.setRollbackOnly();
        });
        assertEquals(4,count("progress",id));
        tasks.clear();
        assertTrue(worker.consume(id));
        assertTrue(worker.consume(id));
        tasks.tx.executeWithoutResult(s -> tasks.progress.save(id,partial,false));
        var view=tasks.query(owner,task).orElseThrow();
        assertEquals("UNKNOWN",view.state());
        assertEquals(1,view.occupied());
        assertEquals(800L,view.measurement().firstTextNs());
        assertEquals("UNRESOLVED",view.measurement().characterReason());
        assertEquals(List.of("accepted","sending","first_byte","first_text","terminal"),
                tasks.progress.events(id).stream().map(TaskProgress.Event::kind).toList());
        var lost=stream(1);
        tasks.clear();
        assertTrue(worker.consume(lost.toString()));
        assertEquals(2,count("progress",lost.toString()));
        assertEquals("NEED_AUTH",tasks.query(owner,lost).orElseThrow().measurement().characterReason());
    }

    @Test void scopeAndConflict() {
        UUID id = UUID.fromString(submit());
        var same = new TaskPlan(owner,plan.key(),"https://RELAY.example:443/v1/","m","fixture");
        char[] input = "new".toCharArray();
        assertEquals(id,tasks.submit(same,input));
        assertArrayEquals(new char[3],input);
        verify(chat,times(1)).register(any(),any());
        assertThrows(IllegalArgumentException.class, () -> tasks.submit(
                new TaskPlan(owner, plan.key(),plan.root(),"other","fixture"),null));
        String guest = owner.replace("user","guest");
        assertTrue(tasks.query(guest,id).isEmpty());
        assertNotEquals(id,tasks.submit(new TaskPlan(guest,plan.key(),plan.root(),"m","fixture"),new char[]{'x'}));
        assertNotEquals(id,tasks.submit(new TaskPlan(owner,UUID.randomUUID(),plan.root(),"m","fixture"),new char[]{'x'}));
        for (int max : new int[]{-1,2})
            assertThrows(IllegalArgumentException.class, () -> new TaskPlan(owner,plan.key(),plan.root(),"m","q",1,max));
    }

    @Test void zeroAndExpiry() {
        var zero = new TaskPlan(owner,UUID.randomUUID(),plan.root(),"m","fixture",1,0);
        var id = tasks.submit(zero,null);
        assertEquals(id,tasks.submit(zero,null));
        assertEquals("LIMIT_REACHED",tasks.query(owner,id).orElseThrow().state());
        assertEquals(0,count("outbox",id.toString()));
        verify(chat,never()).register(any(),any());
        String queued = submit();
        clock.set(TimeUnit.MINUTES.toNanos(5));
        tasks.sweep();
        assertNull(tasks.context(queued));
        verify(chat).cancel(any(),any());
    }

    @Test void rollback() {
        when(chat.register(any(),any())).thenThrow(new IllegalStateException("CAPACITY"));
        char[] buffer = "fixture".toCharArray();
        assertThrows(IllegalStateException.class, () -> tasks.submit(plan,buffer));
        assertArrayEquals(new char[buffer.length],buffer);
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM evaluation_task WHERE idempotency_key=?",
                Integer.class,plan.key().toString()));
        assertTrue(tasks.capacity.all().isEmpty());
        reset(chat);
        when(chat.register(any(),any())).thenReturn(UUID.randomUUID());
        assertEquals(1,count("outbox",submit()));
    }

    @Test void cancelDuringPublication() {
        var id=submit();
        var uuid=UUID.fromString(id);
        var publisher=new TaskOutbox(tasks,bytes->{
            assertEquals("CANCELLED",tasks.cancel(owner,uuid).orElseThrow().state());
            throw new java.io.IOException("lost send reply");
        });
        publisher.publish(id);
        assertEquals("CLOSED",db.queryForObject("SELECT state FROM evaluation_outbox WHERE task_id=?",String.class,id));
        assertEquals(id,submit());
        assertThrows(IllegalArgumentException.class,()->tasks.submit(
                new TaskPlan(owner,plan.key(),plan.root(),"other","q"),null));
        assertEquals("CANCELLED",tasks.cancel(owner,uuid).orElseThrow().reason());
        assertEquals(0,count("attempt",id));
        clock.addAndGet(TimeUnit.SECONDS.toNanos(91));
        var worker=new TaskWorker(tasks);
        worker.reconcile();
        assertTrue(worker.consume(id));
        assertEquals(1,tasks.capacity.stats().released());
        verify(chat,times(1)).cancel(any(),any());
    }

    @Test void cancelAfterPublishOrTimeout() {
        for (boolean timeoutFirst:List.of(false,true)) {
            var id=stream(1);
            var key=id.toString();
            new TaskOutbox(tasks,bytes->{}).publish(key);
            assertNotEquals("CLOSED",event(key));
            var worker=new TaskWorker(tasks);
            clock.addAndGet(TimeUnit.SECONDS.toNanos(91));
            if (timeoutFirst) worker.reconcile();
            assertEquals(timeoutFirst?"FAILED_UNSENT":"CANCELLED",tasks.cancel(owner,id).orElseThrow().state());
            worker.reconcile();
            assertTrue(worker.consume(key));
            assertEquals(0,count("attempt",key));
            assertEquals("CLOSED",event(key));
        }
    }

    @Test void sweepAfterInterruptedCleanup() {
        var id=stream(1);
        var slot=tasks.capacity.get(id.toString());
        // 模拟事务已提交、尚未清理原实例的名额。
        var writer=new EvaluationTasks(pool,chat,clock::get);
        writer.cancel(owner,id);
        assertTrue(tasks.capacity.ready(slot));
        tasks.sweep();
        tasks.sweep();
        assertFalse(tasks.capacity.ready(slot));
        assertEquals(1,tasks.capacity.stats().released());
        verify(chat).cancel(any(),any());
    }

    @Test void cancelledBeforePromotion() {
        var a=stream(1);var b=stream(1);var c=stream(1);
        assertEquals(1,tasks.capacity.stats().waiting());
        tasks.cancel(owner,c);
        assertEquals(0,tasks.capacity.stats().waiting());
        assertEquals(0,count("attempt",c.toString()));
        assertEquals(List.of("accepted","terminal"),tasks.snapshot(owner,c).orElseThrow().events().stream()
                .map(TaskProgress.Event::kind).toList());
        tasks.cancel(owner,a);
        tasks.cancel(owner,b);
        assertEquals(3,tasks.capacity.stats().released());
    }

    @Test void lastPlace() throws Exception {
        for (int i=0;i<5;i++) stream(1);
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Callable<String> job=()->{ gate.await(); return submit(); };
            var a=pool.submit(job);
            var b=pool.submit(job);
            assertEquals(a.get(),b.get());
            assertEquals(a.get(),submit());
            assertEquals(1,count("outbox",a.get()));
            assertEquals(0,count("attempt",a.get()));
        }
        assertThrows(IllegalArgumentException.class,()->tasks.submit(
                new TaskPlan(owner,plan.key(),plan.root(),"other","q"),null));
        assertEquals("LIMIT_REACHED",tasks.query(owner,stream(0)).orElseThrow().state());
        var rejected=new TaskPlan(owner,UUID.randomUUID(),plan.root(),"m","fixture",1,1,true);
        var key="fixture".toCharArray();
        assertThrows(TaskCapacity.Full.class,()->tasks.submit(rejected,key));
        assertArrayEquals(new char[key.length],key);
        assertTrue(tasks.submission(owner,rejected.key()).isEmpty());
        verify(chat,times(6)).register(any(),any());
        assertEquals(4,tasks.capacity.stats().waiting());
        tasks.clear();
        assertTrue(tasks.capacity.all().isEmpty());
        assertNotNull(tasks.submit(rejected,"fixture".toCharArray()));
    }

    @Test void admissionTimeout() throws Exception {
        var entered=new CountDownLatch(1);
        var done=new CountDownLatch(1);
        when(chat.register(any(),any())).thenAnswer(call -> {
            entered.countDown();
            done.await(6,TimeUnit.SECONDS);
            return UUID.randomUUID();
        });
        try (var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var first=executor.submit(() -> submit());
            assertTrue(entered.await(3,TimeUnit.SECONDS));
            try { assertThrows(IllegalStateException.class,this::submit); }
            finally { done.countDown(); }
            assertEquals(first.get(),submit());
        }
    }

    @Test void concurrent() throws Exception {
        var barrier = new CyclicBarrier(20);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<String>> ids = new ArrayList<>();
            for (int i=0;i<20;i++) ids.add(threads.submit(() -> {barrier.await();return submit();}));
            String id = ids.getFirst().get(20,TimeUnit.SECONDS);
            for (var result : ids) assertEquals(id,result.get(20,TimeUnit.SECONDS));
            assertEquals(1,count("task",id));
            assertEquals(1,count("outbox",id));
            verify(chat).register(any(),any());
        }
    }
    @Test void lostCommitReply() {
        when(chat.register(any(),any())).thenAnswer(call -> {
            var scope = (ChatRequest.Scope) call.getArgument(0);
            assertEquals(0, count("outbox",scope.task()));
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override public void afterCommit() { throw new IllegalStateException("lost reply"); }
                });
            return UUID.randomUUID();
        });
        String id = submit();
        assertEquals(id,submit());
        assertNotNull(tasks.context(id));
        assertEquals(1,count("outbox",id));
        verify(chat,never()).cancel(any(),any());
    }
    void due(String id) {
        db.update("UPDATE evaluation_outbox SET due_at=NOW(6) WHERE task_id=?",id);
    }

    String event(String id) {
        return db.queryForObject("SELECT state FROM evaluation_outbox WHERE task_id=?",String.class,id);
    }

    @Test void lateReceiptAndExpiry() {
        var id=stream(1);
        var worker=new TaskWorker(tasks);
        var outbox=new TaskOutbox(tasks,bytes -> {
            clock.set(TaskCapacity.DISPATCH);
            worker.reconcile();
        });
        outbox.publish(id.toString());
        assertEquals("CLOSED",event(id.toString()));
        assertTrue(worker.consume(id.toString()));
        var snap=tasks.snapshot(owner,id).orElseThrow();
        assertEquals("FAILED_UNSENT",snap.state());
        assertEquals("DISPATCH_TIMEOUT",snap.report().reason());
        assertEquals("DISPATCH_TIMEOUT",snap.report().measurement().characterReason());
        assertEquals(0,count("attempt",id.toString()));
        assertTrue(tasks.capacity.all().isEmpty());
        assertTrue(tasks.capacity.waitNanos(id.toString()).isEmpty());
        verify(chat,never()).execute(any(),any(),any());
    }

    @Test void promotionCannotRenew() {
        var worker=new TaskWorker(tasks);
        var first=stream(1);
        var second=stream(1);
        var waiting=stream(1);
        clock.set(TimeUnit.MINUTES.toNanos(5));
        tasks.release(tasks.capacity.get(first.toString()));
        assertFalse(tasks.capacity.ready(tasks.capacity.get(waiting.toString())));
        worker.reconcile();
        for (var id:List.of(first,second,waiting)) {
            assertEquals("NEED_AUTH",tasks.query(owner,id).orElseThrow().state());
            assertEquals(0,count("attempt",id.toString()));
        }
        assertTrue(tasks.capacity.all().isEmpty());
    }

    @Test void waitingPromotionAndAuth() {
        var first=stream(1);
        stream(1);
        var third=stream(1);
        var worker=new TaskWorker(tasks);
        var attempts=new ArrayList<String>();
        var box=new TaskOutbox(tasks,b -> attempts.add(new String(b)));
        box.publish(third.toString());
        assertTrue(attempts.isEmpty());
        assertFalse(worker.consume(third.toString()));
        clock.set(TaskCapacity.DISPATCH+1);
        worker.reconcile();
        assertEquals("FAILED_UNSENT",tasks.query(owner,first).orElseThrow().state());
        box.publish(third.toString());
        assertEquals(List.of(third+":1"),attempts);
        clock.set(TimeUnit.MINUTES.toNanos(5));
        worker.reconcile();
        assertEquals("NEED_AUTH",tasks.query(owner,third).orElseThrow().state());
        assertTrue(tasks.capacity.all().isEmpty());
    }

    @Test void dispatchRecovery() {
        var id=submit();
        tasks.onCommit(()->{ throw new IllegalStateException(); });
        var other=stream(1);
        var worker=new TaskWorker(tasks);
        when(chat.execute(any(),any())).thenReturn(new ChatResult(ChatResult.State.RECEIVED,ChatResult.Reason.OK,200,null));
        new TaskOutbox(tasks,b -> {throw new java.io.IOException();}).publish(id);
        assertEquals("PENDING",event(id));
        due(id);
        clock.set(TaskCapacity.DISPATCH-1);
        new TaskOutbox(tasks,b -> {
            assertTrue(worker.consume(id));
            throw new java.io.IOException();
        }).publish(id);
        assertTrue(worker.consume(id));
        assertEquals("CLOSED",event(id));
        verify(chat).execute(any(),any());
        assertEquals(TaskCapacity.DISPATCH-1,tasks.capacity.waitNanos(id).orElseThrow());
        clock.incrementAndGet();
        worker.reconcile();
        assertEquals("DISPATCH_TIMEOUT",tasks.query(owner,other).orElseThrow().reason());
    }

    @Test void leases() {
        var id = submit();
        var sends = new java.util.concurrent.atomic.AtomicInteger();
        TaskOutbox.Sender sender = bytes -> {
            assertEquals(id+":1",new String(bytes,java.nio.charset.StandardCharsets.US_ASCII));
            sends.incrementAndGet();
        };
        new TaskOutbox(tasks,bytes -> {throw new java.io.IOException();}).publish(id);
        assertEquals("PENDING",event(id));
        due(id);
        var worker = new TaskOutbox(tasks,sender);
        new TaskOutbox(tasks, bytes -> {
            worker.publish(id);
            assertEquals(0,sends.get());
            due(id);
            worker.publish(id);
            throw new java.io.IOException();
        }).publish(id);
        assertEquals("SENT",event(id));
        due(id);
        worker.publish(id);
        assertEquals(2,sends.get());
        due(id);
        clock.set(TimeUnit.MINUTES.toNanos(6));
        worker.publish(id);
        assertEquals(2,sends.get());
    }

    @Test void hostRoute() throws Exception {
        var id = submit();
        try (var queue = new TaskQueue(Integer.parseInt(System.getenv("RL_TASK_MQ_PORT")))) {
            new TaskOutbox(tasks,queue).publish(id);
            assertEquals("SENT",event(id));
            var found = new java.util.concurrent.atomic.AtomicBoolean();
            long end = System.nanoTime()+TimeUnit.SECONDS.toNanos(20);
            while(!found.get() && System.nanoTime()<end)
                queue.receive(task -> { if(id.equals(task)) found.set(true); return true; });
            assertTrue(found.get());
        }
    }
    @Test void redeliveryAndCompetition() throws Exception {
        String id = submit();
        var worker = new TaskWorker(tasks);
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        when(chat.execute(any(),any())).thenAnswer(call -> {
            entered.countDown();
            assertTrue(resume.await(8,TimeUnit.SECONDS));
            return new ChatResult(ChatResult.State.RECEIVED,ChatResult.Reason.OK,200,null);
        });
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> worker.consume(id));
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            try {
                clock.set(TaskCapacity.DISPATCH);
                assertFalse(worker.consume(id));
                assertFalse(new TaskWorker(tasks).consume(id));
                worker.reconcile();
                assertEquals(1,tasks.query(owner,UUID.fromString(id)).orElseThrow().occupied());
            } finally { resume.countDown(); }
            assertTrue(first.get());
        }
        assertTrue(worker.consume(id));
        verify(chat).execute(any(),any());
        assertEquals(1,count("attempt",id));
        assertEquals(1,tasks.query(owner,UUID.fromString(id)).orElseThrow().used());
        assertEquals("CLOSED",event(id));
        assertNull(tasks.context(id));
    }

    @Test void crashes() {
        var worker = new TaskWorker(tasks);
        String id = submit();
        String token = UUID.randomUUID().toString();
        tasks.tx.executeWithoutResult(s -> {
            assertTrue(worker.claim(id,token));
            worker.intent(id,token);
        });
        var restart = new TaskWorker(new EvaluationTasks(pool,chat,clock::get));
        assertTrue(restart.consume(id));
        var view = tasks.query(owner,UUID.fromString(id)).orElseThrow();
        assertEquals("UNKNOWN",view.state());
        assertEquals(1,view.occupied());
        assertTrue(worker.consume(id));
        verify(chat,never()).execute(any(),any());
    }

    @Test void lostAuthorization() {
        var worker = new TaskWorker(tasks);
        for (boolean taken : List.of(false,true)) {
            var p = new TaskPlan(owner,UUID.randomUUID(),plan.root(),"m","t");
            var id = tasks.submit(p,"fixture".toCharArray());
            if (taken) tasks.tx.executeWithoutResult(s -> assertTrue(worker.claim(id.toString(),"token")));
            tasks.clear();
            worker.reconcile();
            var view = tasks.query(owner,id).orElseThrow();
            assertEquals("NEED_AUTH",view.state());
            assertEquals(0,view.occupied());
        }
        verify(chat,never()).execute(any(),any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"RECEIVED,FORBIDDEN,FAILED_RECEIVED,1,0",
            "UNSENT,TARGET,FAILED_UNSENT,0,0","UNKNOWN,TIMEOUT,UNKNOWN,0,1",
            "UNSENT,TLS,FAILED_UNSENT,0,0","RECEIVED,LIMITED,FAILED_RECEIVED,1,0",
            "UNKNOWN,INCOMPLETE_STREAM,UNKNOWN,0,1","UNSENT,NEED_AUTH,NEED_AUTH,0,0"})
    void result(ChatResult.State state,ChatResult.Reason reason,String expected,int used,int held) {
        var worker = new TaskWorker(tasks);
        var id = submit();
        when(chat.execute(any(),any())).thenReturn(new ChatResult(state,reason,null,null));
        new TaskOutbox(tasks,bytes -> assertTrue(worker.consume(id))).publish(id);
        assertEquals("CLOSED",event(id));
        var view = tasks.query(owner,UUID.fromString(id)).orElseThrow();
        assertTrue(tasks.capacity.all().isEmpty());
        assertEquals(expected,view.state());
        assertEquals(used,view.used());
        assertEquals(held,view.occupied());
    }

    @Test void invalidEvent() {
        for (String body : List.of("bad",UUID.randomUUID()+":2","x".repeat(36)+":1"))
            assertTrue(TaskQueue.handle(body,id -> fail("invalid event dispatched")));
        assertThrows(IllegalStateException.class, () -> TaskQueue.handle(UUID.randomUUID()+":1",
                id -> { throw new IllegalStateException("database unavailable"); }));
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void transactionFaults(boolean streaming) throws Exception {
        for (int failAt : List.of(2,3,1,-1,-2,-3)) {
            var connectionCount = new java.util.concurrent.atomic.AtomicInteger();
            var dispatches = new java.util.concurrent.atomic.AtomicInteger();
            var target = new java.util.concurrent.atomic.AtomicReference<String>();
            var data = new org.springframework.jdbc.datasource.DelegatingDataSource(pool) {
                @Override public java.sql.Connection getConnection() throws java.sql.SQLException {
                    if (failAt==-3 && connectionCount.compareAndSet(1,10))
                        throw new java.sql.SQLException("verification unavailable");
                    var delegate = super.getConnection();
                    return (java.sql.Connection) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[]{java.sql.Connection.class}, (proxy, method, args) -> {
                            if (target.get()!=null && "commit".equals(method.getName()) && connectionCount.incrementAndGet() == (failAt<0 ? 1 : failAt)) {
                                if (failAt==1 || failAt==2) delegate.commit();
                                else if (failAt==-1) delegate.rollback();
                                else if (failAt==-2) {
                                    delegate.commit();
                                    db.update("UPDATE evaluation_attempt SET execution_token=? WHERE task_id=?",
                                            UUID.randomUUID().toString(),target.get());
                                } else if (failAt==-3) delegate.commit();
                                else {
                                    delegate.rollback();
                                    assertEquals("SENDING",db.queryForObject(
                                            "SELECT state FROM evaluation_task WHERE task_id=?",String.class,target.get()));
                                    assertFalse(tasks.progress.events(target.get()).stream()
                                            .anyMatch(e -> e.kind().equals("terminal")));
                                }
                                throw new java.sql.SQLException("simulated uncertain commit");
                            }
                            try { return method.invoke(delegate,args); }
                            catch (java.lang.reflect.InvocationTargetException error) { throw error.getCause(); }
                        });
                }
            };
            var injected = new EvaluationTasks(data,chat,clock::get);
            var worker = new TaskWorker(injected,(request,grant,progress) -> {
                dispatches.incrementAndGet();
                return new SingleModelStrategy(chat).execute(request,grant,progress);
            });
            // Register against the fault-injecting datasource. Do not count submission as a worker commit.
            var actual = injected.submit(new TaskPlan(owner,UUID.randomUUID(),plan.root(),"m","q",1,1,streaming),
                    "key".toCharArray());
            target.set(actual.toString());
            connectionCount.set(0);
            String task = actual.toString();
            var result = new ChatResult(ChatResult.State.RECEIVED,ChatResult.Reason.OK,200,null);
            when(chat.execute(any(),any())).thenReturn(result);
            when(chat.execute(any(),any(),any())).thenReturn(result);
            if (failAt<0 || failAt==1) {
                if (failAt==-3) assertThrows(RuntimeException.class,()->worker.consume(task));
                if (failAt==-2 || failAt==-1) {
                    assertFalse(worker.consume(task));
                    assertEquals(1,injected.capacity.stats().executing());
                }
                if (failAt<=-2) {
                    worker.reconcile();
                    assertEquals("NEED_AUTH",tasks.query(owner,actual).orElseThrow().state());
                    assertEquals(0,dispatches.get());
                } else {
                    assertTrue(worker.consume(task));
                    assertEquals(1,dispatches.get());
                }
                assertEquals(1,count("attempt",task));
                assertTrue(injected.running.isEmpty());
                assertTrue(injected.capacity.all().isEmpty());
                clearInvocations(chat);
                continue;
            }
            if (failAt == 2) {
                assertThrows(RuntimeException.class, () -> worker.consume(task));
                verify(chat,never()).execute(any(),any());
                assertTrue(worker.consume(task));
                assertEquals("UNKNOWN",tasks.query(owner,actual).orElseThrow().state());
            } else {
                assertTrue(worker.consume(task));
                assertTrue(worker.consume(task));
                if (streaming) {
                    verify(chat).execute(any(),any(),any());
                    assertEquals(1,tasks.progress.events(task).stream().filter(e -> e.kind().equals("terminal")).count());
                } else verify(chat).execute(any(),any());
                assertEquals("SUCCEEDED",tasks.query(owner,actual).orElseThrow().state());
            }
            assertEquals(failAt == 2 ? 0 : 1,dispatches.get());
            if (failAt == 3) assertEquals(4,connectionCount.get());
        }
    }
    @Test @Timeout(50)
    void brokerRedelivery() throws Exception {
        var id=submit();
        when(chat.execute(any(),any())).thenReturn(new ChatResult(ChatResult.State.RECEIVED,ChatResult.Reason.OK,200,null));
        try (var queue=new TaskQueue(Integer.parseInt(System.getenv("RL_TASK_MQ_PORT")))) {
            new TaskOutbox(tasks,queue).publish(id);
            int hits=0;
            var worker=new TaskWorker(tasks);
            while (hits<2) {
                var item=queue.pull(java.time.Duration.ofSeconds(10));
                if (item==null) continue;
                if (!item.process(id::equals)) { item.ack(); continue; }
                assertTrue(worker.consume(id));
                assertEquals(1,tasks.query(owner,UUID.fromString(id)).orElseThrow().used());
                if (++hits==2) item.ack();
            }
            assertEquals(1,count("attempt",id));
            verify(chat).execute(any(),any());
        }
    }

    @Test void expiredDuringClaim() {
        var ticks=new AtomicLong();
        var access=mock(ChatAccess.class);
        when(access.budgetNanos()).thenReturn(TimeUnit.SECONDS.toNanos(30));
        when(access.register(any(),any())).thenReturn(UUID.randomUUID());
        var local=new EvaluationTasks(pool,access,ticks::get);
        var id=local.submit(plan,"fixture".toCharArray());
        // 领取提交后推进时钟，使下一次发送意图复核失权。
        var slot=local.capacity.get(id.toString());
        assertTrue(local.capacity.ready(slot));
        var commit=new org.springframework.transaction.TransactionExecutionListener() {
            @Override public void afterCommit(org.springframework.transaction.TransactionExecution tx,Throwable failure) {
                ticks.set(TimeUnit.SECONDS.toNanos(270)+1);
            }
        };
        ((org.springframework.transaction.ConfigurableTransactionManager)local.tx.getTransactionManager()).addListener(commit);
        assertTrue(new TaskWorker(local).consume(id.toString()));
        assertEquals("NEED_AUTH",local.query(owner,id).orElseThrow().state());
        assertEquals("RELEASED",db.queryForObject("SELECT quota FROM evaluation_attempt WHERE task_id=?",String.class,id.toString()));
        assertTrue(local.capacity.all().isEmpty());
        verify(access,never()).execute(any(),any());
    }

    @Test void ackBackpressure() throws Exception {
        var channel=mock(TaskQueue.class);
        var incoming=new LinkedBlockingQueue<TaskQueue.Delivery>();
        var resume=new CountDownLatch(1);
        var confirms=new java.util.concurrent.atomic.AtomicInteger();
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        var badThread=new java.util.concurrent.atomic.AtomicBoolean();
        when(channel.pull()).thenAnswer(call -> incoming.poll(100,TimeUnit.MILLISECONDS));
        doAnswer(call -> {
            String body=new String((byte[])call.getArgument(0),java.nio.charset.StandardCharsets.US_ASCII);
            incoming.add(new TaskQueue.Delivery() {
                public boolean process(java.util.function.Predicate<String> run) {
                    return TaskQueue.handle(body,run);
                }
                public void ack() throws Exception {
                    if (!Thread.currentThread().isVirtual()) badThread.set(true);
                    int n=confirms.incrementAndGet();
                    if (!resume.await(12,TimeUnit.SECONDS)) throw new java.io.IOException();
                    if (n==1) throw new java.io.IOException();
                }
            });
            return null;
        }).when(channel).send(any());
        when(chat.execute(any(),any())).thenAnswer(call->{
            if (!Thread.currentThread().isVirtual()) badThread.set(true);
            calls.incrementAndGet();
            return new ChatResult(ChatResult.State.RECEIVED,ChatResult.Reason.OK,200,null);
        });
        try (var runtime=new TaskRuntime(tasks,channel)) {
            try {
                for (int i=0;i<9;i++) {
                    tasks.submit(new TaskPlan("guest:"+i,UUID.randomUUID(),"https://a"+i+".example","m","q"),
                            "fixture".toCharArray());
                    if (i==3 || i==7) {
                        int n=i+1;
                        ConcurrencyLoadTest.until(()->runtime.stats().pendingAck()==n,6);
                        assertEquals(n,calls.get());
                        assertEquals(0,tasks.capacity.stats().executing());
                    }
                }
                ConcurrencyLoadTest.until(()->!incoming.isEmpty(),3);
                assertEquals(8,runtime.stats().outstanding());
                assertEquals(8,calls.get());
                assertEquals(0,runtime.stats().processing());
            } finally { resume.countDown(); }
            ConcurrencyLoadTest.until(()->calls.get()==9 && runtime.stats().outstanding()==0,5);
            assertFalse(badThread.get());
            assertEquals(9,confirms.get());
        }
    }

    @Test void shutdownAndRecovery() throws Exception {
        var channel=mock(TaskQueue.class);
        var pull=new CountDownLatch(1);
        when(channel.pull()).thenAnswer(c->{pull.countDown();Thread.sleep(5000);return null;});
        var runtime=new TaskRuntime(tasks,channel);
        assertTrue(pull.await(3,TimeUnit.SECONDS));
        var first=stream(1);
        var second=stream(1);
        var waiting=stream(1);
        var worker=new TaskWorker(tasks);
        tasks.tx.executeWithoutResult(s->{
            assertTrue(worker.claim(first.toString(),"first"));
            assertTrue(worker.claim(second.toString(),"second"));
            worker.intent(second.toString(),"second");
        });
        runtime.close(1,TimeUnit.MILLISECONDS);
        assertThrows(IllegalStateException.class,()->stream(1));
        var restarted=new EvaluationTasks(pool,chat,clock::get);
        new TaskWorker(restarted).reconcile();
        for (var id:List.of(first,second,waiting)) {
            assertEquals(id==second?"UNKNOWN":"NEED_AUTH",tasks.query(owner,id).orElseThrow().state());
            assertTrue(new TaskWorker(restarted).consume(id.toString()));
        }
        assertEquals(1,tasks.query(owner,second).orElseThrow().occupied());
        assertTrue(tasks.capacity.all().isEmpty());
        verify(chat,never()).execute(any(),any(),any());
    }

    @Test void separateTiming() {
        var measure=new Measurement(1,100L,800L,900L,1600L,0,0,0,10.0,
                null,null,null,false,false,null,"NO_USAGE",null);
        when(chat.execute(any(),any(),any())).thenReturn(new ChatResult(ChatResult.State.RECEIVED,
                ChatResult.Reason.OK,200,null,measure));
        var worker=new TaskWorker(tasks);
        for (long delay:List.of(0L,1_000_000_000L)) {
            var id=stream(1);
            clock.addAndGet(delay);
            assertTrue(worker.consume(id.toString()));
            assertTrue(worker.consume(id.toString()));
            assertEquals(delay,tasks.capacity.waitNanos(id.toString()).orElseThrow());
            assertEquals(measure,tasks.query(owner,id).orElseThrow().measurement());
        }
        assertEquals(2,tasks.capacity.stats().samples());
    }

    @Test void recoveryOfflineAndShutdown(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var failed=new CountDownLatch(1);
        var offline=new java.util.concurrent.atomic.AtomicBoolean();
        var source=new org.springframework.jdbc.datasource.DelegatingDataSource(pool) {
            @Override public java.sql.Connection getConnection() throws java.sql.SQLException {
                if (offline.get()) {
                    failed.countDown();
                    throw new java.sql.SQLException("offline");
                }
                return super.getConnection();
            }
        };
        var local=new EvaluationTasks(source,chat,clock::get);
        var queue=mock(TaskQueue.class);
        when(queue.pull()).thenAnswer(call->{Thread.sleep(40);return null;});
        var marker=dir.resolve("pending");
        try (var runtime=new TaskRuntime(local,queue,dir,3)) {
            local.onCommit(()->{});
            var id=local.submit(plan,"fixture-key".toCharArray());
            clock.set(TimeUnit.MINUTES.toNanos(6));
            offline.set(true);
            java.nio.file.Files.writeString(marker,"12");
            assertTrue(failed.await(2,TimeUnit.SECONDS));
            assertEquals(0,runtime.stats().scans());
            assertEquals("PENDING",event(id.toString()));
            offline.set(false);
            for (int i=0;i<70 && !event(id.toString()).equals("CLOSED");i++) Thread.sleep(100);
            assertEquals("NEED_AUTH",local.query(owner,id).orElseThrow().state());
        }
        java.nio.file.Files.writeString(marker,"13");
        Thread.sleep(1200);
        assertTrue(java.nio.file.Files.exists(marker));
        verify(queue,never()).send(any());
    }

    @Test void recoverySignal(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
        var configured=System.getenv("RL_TEST_SIGNAL_DIR");
        var dir=configured==null?temp:java.nio.file.Path.of(configured);
        var marker=dir.resolve("pending");
        var queue=mock(TaskQueue.class);
        when(queue.pull()).thenAnswer(call->{Thread.sleep(50);return null;});
        try (var runtime=new TaskRuntime(tasks,queue,dir,300)) {
            tasks.onCommit(()->{});
            var id=submit();
            var second=stream(1);
            var waiting=stream(1);
            db.update("UPDATE evaluation_outbox SET state='PUBLISHING',lease_token=?,due_at=NOW(6) WHERE task_id=?",
                    UUID.randomUUID().toString(),id);
            if (configured==null) java.nio.file.Files.writeString(marker,"bad",java.nio.file.StandardOpenOption.CREATE_NEW);
            Thread.sleep(1700);
            assertEquals(0,runtime.stats().scans());
            assertEquals("PUBLISHING",event(id));
            for (int round=1;round<=2;round++) {
                if (round==2) due(id);
                System.out.println("AWAIT SIGNAL "+round+" "+id);
                if (configured==null) java.nio.file.Files.writeString(marker,""+round,java.nio.file.StandardOpenOption.CREATE_NEW);
                long limit=System.nanoTime()+TimeUnit.SECONDS.toNanos(configured==null?8:100);
                while (!"SENT".equals(event(id)) || db.queryForObject(
                        "SELECT sends FROM evaluation_outbox WHERE task_id=?",Integer.class,id)<round) {
                    assertTrue(System.nanoTime()<limit);
                    Thread.sleep(100);
                }
                assertEquals("PENDING",event(waiting.toString()));
                verify(queue,times(round)).send((id+":1").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                System.out.println("SIGNAL SENT "+round+" "+id);
            }
            if (configured==null) {
                clock.addAndGet(TimeUnit.SECONDS.toNanos(91));
                java.nio.file.Files.writeString(marker,"3");
                for (int i=0;i<80 && !event(id).equals("CLOSED");i++) Thread.sleep(100);
                assertEquals("FAILED_UNSENT",tasks.query(owner,UUID.fromString(id)).orElseThrow().state());
                assertEquals("FAILED_UNSENT",tasks.query(owner,second).orElseThrow().state());
            }
            tasks.cancel(owner,UUID.fromString(id));
            tasks.cancel(owner,second);
            tasks.cancel(owner,waiting);
        }
        verify(chat,never()).execute(any(),any());
    }

    @Test void automaticDispatch() throws Exception {
        when(chat.execute(any(),any())).thenReturn(new ChatResult(ChatResult.State.RECEIVED, ChatResult.Reason.OK,200,null));
        try (var runtime = new TaskRuntime(tasks, Integer.parseInt(System.getenv("RL_TASK_MQ_PORT")))) {
            var id = UUID.fromString(submit());
            long end = System.nanoTime()+TimeUnit.SECONDS.toNanos(25);
            while (System.nanoTime()<end && tasks.query(owner,id).orElseThrow().used()==0) Thread.sleep(100);
            assertEquals("SUCCEEDED",tasks.query(owner,id).orElseThrow().state());
            assertEquals("CLOSED",event(id.toString()));
            verify(chat).execute(any(),any());
        }
    }
}
