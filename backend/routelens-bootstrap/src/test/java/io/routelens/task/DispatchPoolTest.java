package io.routelens.task;

import org.junit.jupiter.api.Test;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class DispatchPoolTest {
    @Test void resizeAndReject() throws Exception {
        try (var pool=new DispatchPool()) {
            assertEquals(new DispatchPool.Stats(2,4,0,0,0),pool.stats());
            var release=new CountDownLatch(1);
            var started=new CountDownLatch(2);
            Callable<Boolean> job=()->{
                started.countDown();
                release.await(5,TimeUnit.SECONDS);
                return Thread.currentThread().isVirtual();
            };
            var first=pool.schedule(job).orElseThrow();
            pool.schedule(job);
            assertTrue(started.await(3,TimeUnit.SECONDS));
            for(int i=0;i<4;i++) assertTrue(pool.schedule(job).isPresent());
            assertTrue(pool.schedule(()->fail("caller ran")).isEmpty());
            assertThrows(IllegalArgumentException.class,()->pool.configure(1,3));
            assertThrows(IllegalArgumentException.class,()->pool.configure(5,4));
            assertThrows(IllegalArgumentException.class,()->pool.configure(1,0));
            assertEquals(new DispatchPool.Stats(2,4,2,4,1),pool.stats());
            pool.configure(4,4);
            release.countDown();
            assertFalse(first.get());
            ConcurrencyLoadTest.until(()->pool.stats().queued()==0,3);
            pool.configure(1,1);
            assertEquals(1,pool.stats().limit());
            pool.configure(2,4);
            assertEquals(2,pool.stats().threads());
        }
    }
}
