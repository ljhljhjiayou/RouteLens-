package io.routelens.task;

import io.routelens.chat.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.StandardEnvironment;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
import static org.junit.jupiter.api.Assertions.*;
import static java.util.concurrent.TimeUnit.*;

@EnabledIfEnvironmentVariable(named="RL_TASK_IT",matches="true")
class ConcurrencyLoadTest {
    private EvaluationTasks tasks;
    private PlanningRelay relay;
    private TaskRuntime runtime;
    private String a,b,c;
    private final Map<UUID,String> accepted=new LinkedHashMap<>();
    private final AtomicBoolean timedOut=new AtomicBoolean();
    private final AtomicInteger connections=new AtomicInteger(),waiters=new AtomicInteger(),
            processing=new AtomicInteger(),acks=new AtomicInteger(),active=new AtomicInteger(),queued=new AtomicInteger();

    static void until(BooleanSupplier test,int seconds) throws Exception {
        long end=System.nanoTime()+SECONDS.toNanos(seconds);
        while (!test.getAsBoolean()) {
            if (System.nanoTime()>end) fail("condition timed out after "+seconds+"s");
            Thread.sleep(15);
        }
    }

    void hold(CountDownLatch latch) {
        try { if (!latch.await(8,SECONDS)) timedOut.set(true); }
        catch (InterruptedException stop) { Thread.currentThread().interrupt(); timedOut.set(true); }
    }

    int posts() { return relay.a.posts.get()+relay.b.posts.get()+relay.c.posts.get(); }
    UUID send(int owner,String root) {
        var who="guest:synthetic"+owner;
        var plan=new TaskPlan(who,UUID.randomUUID(),root,"original","q",1,1,true);
        var id=tasks.submit(plan,PlanningRelay.KEY.toCharArray());
        accepted.put(id,who);
        return id;
    }

    void drain(String label) throws Exception {
        until(()->tasks.capacity.all().isEmpty() && tasks.running.isEmpty() && runtime.stats().outstanding()==0
                && runtime.dispatch.stats().queued()==0,40);
        var waits=new ArrayList<Long>();
        for (var entry:accepted.entrySet()) {
            var id=entry.getKey();
            var view=tasks.query(entry.getValue(),id).orElseThrow();
            assertEquals("SUCCEEDED",view.state(),()->"unexpected outcome "+view.reason());
            assertEquals(1,view.used());
            assertEquals(1,tasks.progress.events(id.toString()).stream().filter(e->e.kind().equals("terminal")).count());
            waits.add(tasks.capacity.waitNanos(id.toString()).orElseThrow()/1_000_000);
        }
        Collections.sort(waits);
        System.out.printf("LOAD %s accepted=%d posts=%d peak=%d waitMs(min/median/max)=%d/%d/%d %s %s %s%n",
                label,accepted.size(),posts(),relay.peak.get(),waits.getFirst(),waits.get(waits.size()/2),waits.getLast(),
                tasks.capacity.stats(),runtime.dispatch.stats(),runtime.stats());
        assertFalse(timedOut.get());
        assertEquals(accepted.size(),posts());
        assertTrue(relay.peak.get()<=4);
        assertEquals(0,relay.active.get());
        accepted.clear();
        relay.a.reset(); relay.b.reset(); relay.c.reset(); relay.peak.set(0);
    }

    @Test @Timeout(240)
    void saturation(@TempDir Path dir) throws Exception {
        try (var pool=new TaskConfiguration().taskDatabase(new StandardEnvironment());
             var fixture=new PlanningRelay(dir,0,0,true)) {
            relay=fixture;
            a=relay.a.root; b=relay.b.root; c=relay.c.root;
            relay.textDelay=40;
            tasks=new EvaluationTasks(pool,relay.chat,System::nanoTime);
            var bean=pool.getHikariPoolMXBean();
            try (var engine=new TaskRuntime(tasks,Integer.parseInt(System.getenv("RL_TASK_MQ_PORT")));
                 var sampler=Executors.newSingleThreadScheduledExecutor()) {
                runtime=engine;
                sampler.scheduleWithFixedDelay(()->{
                    connections.accumulateAndGet(bean.getActiveConnections(),Math::max);
                    waiters.accumulateAndGet(bean.getThreadsAwaitingConnection(),Math::max);
                    processing.accumulateAndGet(runtime.stats().processing(),Math::max);
                    acks.accumulateAndGet(runtime.stats().pendingAck(),Math::max);
                    active.accumulateAndGet(runtime.dispatch.stats().active(),Math::max);
                    queued.accumulateAndGet(runtime.dispatch.stats().queued(),Math::max);
                },0,5,MILLISECONDS);
                long start=System.nanoTime();
                int round=0;
                do {
                    full(++round);
                } while (round<3 || System.nanoTime()-start<SECONDS.toNanos(60));
                System.out.printf("LOAD duration=%d rounds=%d connections=%d waiting=%d processing=%d ack=%d active=%d queued=%d%n",
                        NANOSECONDS.toMillis(System.nanoTime()-start),round,connections.get(),waiters.get(),
                        processing.get(),acks.get(),active.get(),queued.get());
                hotspot(true);
                hotspot(false);
                blockedPool();
                until(()->bean.getActiveConnections()==0 && bean.getThreadsAwaitingConnection()==0,3);
                System.out.printf("LOAD idle connections=%d waiters=%d%n",bean.getActiveConnections(),bean.getThreadsAwaitingConnection());
                assertTrue(processing.get()<=4);
                assertEquals(4,tasks.capacity.stats().executionPeak());
                assertEquals(16,tasks.capacity.stats().waitingPeak());
            }
        }
    }

    void full(int round) throws Exception {
        var release=new CountDownLatch(1);
        var catalog=new CountDownLatch(1);
        var gate=new DirectoryGate(System::nanoTime,relay.directory);
        var clients=Executors.newVirtualThreadPerTaskExecutor();
        var lookups=new ArrayList<Future<ModelDirectory.Result>>();
        var one=new CountDownLatch(1);
        var initial=new AtomicBoolean(true);
        relay.postGate=()->hold(round==1 && initial.getAndSet(false)?one:release);
        relay.getGate=()->hold(catalog);
        try {
            if (round==2) {
                for (int i=0;i<8;i++) lookups.add(clients.submit(()->lookup(gate)));
                until(()->relay.c.gets.get()==8,5);
            } else catalog.countDown();
            var first=send(1,a);
            if (round==1) until(()->!initial.get(),6);
            send(1,b); send(2,a); send(2,b);
            until(()->relay.active.get()==4,7);
            catalog.countDown();
            for (var lookup:lookups) assertEquals("AVAILABLE",lookup.get().status());
            for(int n=3;n<=6;n++) for(int j=0;j<2;j++) { send(n,a); send(n,b); }
            assertEquals(16,tasks.capacity.stats().waiting());
            for(int i=0;i<20;i++) assertThrows(TaskCapacity.Full.class,()->send(7,c));
            assertEquals(4,posts());
            assertEquals(2,relay.a.posts.get());
            assertEquals(2,relay.b.posts.get());
            if (round==1) {
                assertEquals("AVAILABLE",lookup(gate).status());
                assertTrue(tasks.snapshot(accepted.get(first),first).isPresent());
                contention(first,one,clients);
            }
        } finally {
            one.countDown(); release.countDown(); catalog.countDown(); clients.close();
        }
        assertEquals(0,relay.c.posts.get());
        drain("platform-"+round);
    }

    ModelDirectory.Result lookup(DirectoryGate gate) {
        var who=new BrowserSessions.Identity(System.nanoTime());
        var id=UUID.randomUUID();
        return gate.fetch(who,id,new ChatRequest.Scope(who.owner,id.toString(),c),PlanningRelay.KEY.toCharArray());
    }

    void contention(UUID first,CountDownLatch release,ExecutorService clients) throws Exception {
        var running=new AtomicBoolean(true);
        var count=new AtomicInteger();
        var jobs=new ArrayList<Future<?>>();
        // 只释放最早所有者的一项，让末位所有者的四条等待记录保持饱和。
        var owner=accepted.get(first);
        for(int i=0;i<4;i++) jobs.add(clients.submit(()->{
            while (running.get()) {
                var p=new TaskPlan("guest:synthetic6",UUID.randomUUID(),c,"original","q",1,1,true);
                try {
                    tasks.submit(p,PlanningRelay.KEY.toCharArray());
                    fail("last owner must remain full");
                } catch (TaskCapacity.Full expected) { count.incrementAndGet(); }
            }
        }));
        try {
            until(()->count.get()>=8,2);
            long scans=runtime.stats().scans(), start=System.nanoTime();
            release.countDown();
            until(()->tasks.snapshot(owner,first).orElseThrow().report()!=null && runtime.stats().scans()>scans,5);
            System.out.printf("LOAD contention rejects=%d elapsedMs=%d%n",count.get(),NANOSECONDS.toMillis(System.nanoTime()-start));
        } finally {
            running.set(false);
            for (var job:jobs) job.get();
        }
    }

    void hotspot(boolean owner) throws Exception {
        var release=new CountDownLatch(1);
        relay.postGate=()->hold(release);
        try {
            send(1,a); send(owner?1:2,owner?b:a);
            until(()->relay.active.get()==2,5);
            for(int i=0;i<(owner?4:8);i++) send(owner?1:3+i/2,a);
            assertThrows(TaskCapacity.Full.class,()->send(owner?1:8,a));
            send(9,owner?c:b);
            until(()->relay.active.get()==3,5);
        } finally { release.countDown(); }
        drain(owner?"owner":"target");
    }

    void blockedPool() throws Exception {
        var release=new CountDownLatch(1);
        var prepare=new CountDownLatch(1);
        relay.postGate=()->hold(release);
        runtime.dispatch.configure(1,1);
        try {
            var first=send(1,a);
            until(()->relay.active.get()==1,5);
            var started=new CountDownLatch(1);
            runtime.dispatch.schedule(()->{
                started.countDown();
                hold(prepare);
                return true;
            }).orElseThrow();
            assertTrue(started.await(2,SECONDS));
            send(2,a); send(1,b); send(2,b);
            until(()->runtime.dispatch.stats().rejected()>0,5);
            release.countDown();
            until(()->tasks.query(accepted.get(first),first).orElseThrow().used()==1
                    && runtime.stats().outstanding()==0,3);
            assertEquals(1,posts());
        } finally { release.countDown(); prepare.countDown(); }
        drain("dispatch");
        runtime.dispatch.configure(2,4);
    }
}
