package io.routelens.task;

import io.routelens.chat.Protocol;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;

class TaskCapacityTest {
    final AtomicLong now = new AtomicLong();
    final TaskCapacity capacity = new TaskCapacity(now::get,30);
    int sequence;

    TaskCapacity.Slot add(String owner,String target) {
        String id = "" + ++sequence;
        var plan = new TaskPlan(owner,UUID.randomUUID(),"https://"+target+"/v"+sequence,
                "alias"+sequence,"q",1,1,true,Protocol.values()[sequence%3]);
        var slot = capacity.reserve(id,plan);
        slot.context = new EvaluationTasks.Context(plan.request(id),UUID.randomUUID(),300);
        capacity.commit(slot);
        return slot;
    }

    @Test void targetAndIdentity() {
        var a=add("user:x","A.Example");
        add("user:x","a.example:443");
        assertFalse(capacity.ready(add("guest:x","a.example")));
        assertFalse(capacity.ready(add("user:x","b.example")));
        assertTrue(capacity.ready(add("guest:x","a.example:444")));
        assertTrue(capacity.ready(add("guest:y","b.example")));
        assertEquals(4,capacity.stats().executing());
        capacity.release(a);
        assertFalse(capacity.release(a));
        assertEquals(4,capacity.stats().executing());
    }

    @Test void concurrentAdmission() throws Exception {
        var gate = new CyclicBarrier(40);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var jobs = new ArrayList<Future<Boolean>>();
            for (int i=0;i<40;i++) {
                int n=i;
                jobs.add(pool.submit(() -> {
                    var p=new TaskPlan("user:"+n,UUID.randomUUID(),"https://t"+n+".example","m","q");
                    gate.await(5,TimeUnit.SECONDS);
                    try { capacity.reserve(""+n,p); return true; }
                    catch (TaskCapacity.Full full) { return false; }
                }));
            }
            int accepted=0;
            for (var job:jobs) if (job.get()) accepted++;
            assertEquals(20,accepted);
            assertEquals(16,capacity.stats().waiting());
            assertEquals(4,capacity.stats().executing());
            for (var s:capacity.all()) {
                assertThrows(IllegalStateException.class,() -> capacity.reserve(s.id,
                        new TaskPlan(s.owner,s.key,"https://t.example","m","q")));
                pool.submit(() -> capacity.release(s));
                pool.submit(() -> capacity.release(s));
            }
        }
        assertEquals(20,capacity.stats().released());
        assertTrue(capacity.all().isEmpty());
    }

    @Test void boundariesAndFairness() {
        var a=add("user:a","a.example");
        var b=add("user:b","a.example");
        var first=add("user:x","b.example");
        add("user:x","b.example");
        var old=add("user:x","a.example");
        for (int i=0;i<3;i++) add("user:x","a.example");
        assertThrows(TaskCapacity.Full.class,()->add("user:x","c.example"));
        for (int i=0;i<4;i++) add("user:y","a.example");
        assertThrows(TaskCapacity.Full.class,()->add("user:z","a.example"));
        capacity.release(first);
        assertFalse(capacity.ready(old));
        var other=add("user:z","c.example");
        assertTrue(capacity.ready(other));
        for (int i=0;i<8;i++) add("guest:"+i,"b.example");
        assertThrows(TaskCapacity.Full.class,()->add("user:z","c.example"));
        capacity.release(a);
        for (int i=0;i<15;i++) {
            assertTrue(capacity.ready(old));
            var newer=add("guest:n","a.example");
            assertFalse(capacity.ready(newer));
            capacity.release(newer);
        }
        capacity.release(b);
        assertEquals(4,capacity.stats().executing());
        capacity.all().forEach(capacity::release);
        assertTrue(capacity.all().isEmpty());
    }

    @Test void timing() {
        for (int i=1;i<=65;i++) {
            now.set(0);
            var slot=add("user:x","a.example");
            assertTrue(capacity.waitNanos(slot.id).isEmpty());
            now.set(i);
            capacity.claimed(slot);
            capacity.claimed(slot);
            capacity.release(slot);
            assertEquals((long)i,capacity.waitNanos(slot.id).orElseThrow());
        }
        assertTrue(capacity.waitNanos("1").isEmpty());
        assertEquals(65,capacity.stats().samples());
        assertEquals(2145,capacity.stats().totalNanos());
        assertFalse(capacity.stats().toString().contains("example"));
        assertTrue(new TaskCapacity(now::get,30).waitNanos("65").isEmpty());
    }
}
