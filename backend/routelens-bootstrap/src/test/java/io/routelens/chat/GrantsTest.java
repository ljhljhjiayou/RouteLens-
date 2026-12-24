package io.routelens.chat;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import io.routelens.chat.ChatRequest.Scope;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GrantsTest {
    final AtomicLong time = new AtomicLong();
    final Grants grants = new Grants(time::get, 1, 100);
    final Scope scope = new Scope("user:1","x","https://relay.example/v1");

    @Test void isolation() throws Exception {
        char[] key = "fixture".toCharArray();
        var id = grants.register(scope,key);
        assertArrayEquals(new char[key.length],key);
        assertThrows(IllegalStateException.class, () -> grants.register(scope,"x".toCharArray()));
        for (var other : new Scope[]{
                new Scope("user:1","x",scope.root(),Protocol.RESPONSES),
                new Scope("user:1","x",scope.root(),Protocol.MESSAGES),
                new Scope("guest:1","x",scope.root()),new Scope("user:1","y",scope.root()),
                new Scope("user:1","x","https://other.example/v1"),
                new Scope("user:1","x","https://relay.example:444/v1"),
                new Scope("user:1","x","https://relay.example/v2")}) {
            assertNull(grants.claim(id,other));
            grants.cancel(id,other);
        }
        var barrier = new CyclicBarrier(2);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            Callable<Boolean> claim = () -> { barrier.await(); return grants.claim(id,scope) != null; };
            var a = workers.submit(claim);
            var b = workers.submit(claim);
            assertNotEquals(a.get(),b.get());
        }
        var lease = grants.claim(id,scope);
        assertNull(lease);
        grants.clear();
    }

    @Test void revokeAndExpire() throws Exception {
        var id = grants.register(scope,"temp".toCharArray());
        assertNull(new Grants(time::get,1,100).claim(id,scope));
        var lease = grants.claim(id,scope);
        var field = lease.getClass().getDeclaredField("key");
        field.setAccessible(true);
        char[] owned = (char[]) field.get(lease);
        grants.cancel(id,scope);
        grants.cancel(id,scope);
        assertArrayEquals(new char[4],owned);
        assertThrows(IllegalStateException.class,lease::authorize);
        assertFalse(lease.sent());
        var waiting = grants.register(scope,"temp".toCharArray());
        time.set(100);
        grants.sweep();
        assertNull(grants.claim(waiting,scope));
        var last = grants.claim(grants.register(scope,"temp".toCharArray()),scope);
        time.set(200);
        assertThrows(IllegalStateException.class,last::authorize);
        assertFalse(last.sent());
    }
}
