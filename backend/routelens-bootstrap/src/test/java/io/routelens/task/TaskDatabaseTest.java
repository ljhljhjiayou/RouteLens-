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
        reset(chat);
        when(chat.register(any(),any())).thenReturn(UUID.randomUUID());
        assertEquals(1,count("outbox",submit()));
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
            "UNSENT,TARGET,FAILED_UNSENT,0,0","UNKNOWN,TIMEOUT,UNKNOWN,0,1"})
    void result(ChatResult.State state,ChatResult.Reason reason,String expected,int used,int held) {
        var worker = new TaskWorker(tasks);
        var id = submit();
        when(chat.execute(any(),any())).thenReturn(new ChatResult(state,reason,null,null));
        new TaskOutbox(tasks,bytes -> assertTrue(worker.consume(id))).publish(id);
        assertEquals("CLOSED",event(id));
        var view = tasks.query(owner,UUID.fromString(id)).orElseThrow();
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
        for (int failAt : List.of(2,3)) {
            var connectionCount = new java.util.concurrent.atomic.AtomicInteger();
            var dispatches = new java.util.concurrent.atomic.AtomicInteger();
            var target = new java.util.concurrent.atomic.AtomicReference<String>();
            var data = new org.springframework.jdbc.datasource.DelegatingDataSource(pool) {
                @Override public java.sql.Connection getConnection() throws java.sql.SQLException {
                    var delegate = super.getConnection();
                    return (java.sql.Connection) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[]{java.sql.Connection.class}, (proxy, method, args) -> {
                            if ("commit".equals(method.getName()) && connectionCount.incrementAndGet() == failAt) {
                                if (failAt == 2) delegate.commit();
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
