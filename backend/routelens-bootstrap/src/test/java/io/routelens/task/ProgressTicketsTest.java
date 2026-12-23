package io.routelens.task;

import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.context.annotation.ConditionContext;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class ProgressTicketsTest {
    @Test void limitsAndExpiry() {
        long[] now={0};
        var tickets=new ProgressTickets(() -> now[0]);
        var task=UUID.randomUUID();
        String key=ProgressTickets.digest(tickets.issue("guest:a",task));
        assertNull(tickets.check(key,UUID.randomUUID().toString()));
        assertNotNull(tickets.check(key,task.toString()));
        now[0]=TimeUnit.MINUTES.toNanos(5);
        assertNull(tickets.check(key,task.toString()));
        String token=tickets.issue("guest:b",task);
        tickets.revoke(token);
        assertNull(tickets.check(ProgressTickets.digest(token),task.toString()));
        assertTrue(tickets.acquire(task));
        assertTrue(tickets.acquire(task));
        assertFalse(tickets.acquire(task));
        tickets.release(task);
        for(int i=0;i<15;i++) assertTrue(tickets.acquire(UUID.randomUUID()));
        assertFalse(tickets.acquire(task));
    }

    @Test void slowReader() throws Exception {
        var blocked = new java.util.concurrent.FutureTask<Void>(() -> null);
        assertThrows(java.util.concurrent.TimeoutException.class, () -> ProgressEndpoint.awaitWrite(blocked,25));
        assertTrue(blocked.isCancelled());
    }

    @Test void localOnly() {
        var ctx = mock(ConditionContext.class);
        var env = new MockEnvironment().withProperty("rl.tasks.enabled","true");
        when(ctx.getEnvironment()).thenReturn(env);
        var condition=new ProgressEndpoint.Enabled();
        assertFalse(condition.matches(ctx,null));
        env.setProperty("rl.progress.enabled","true");
        env.setProperty("server.address","0.0.0.0");
        assertFalse(condition.matches(ctx,null));
        env.setProperty("server.address","127.0.0.1");
        assertTrue(condition.matches(ctx,null));
        var req=new MockHttpServletRequest("GET","/");
        req.setLocalAddr("127.0.0.1");
        req.setRemoteAddr("127.0.0.1");
        req.setLocalPort(8080);
        req.addHeader("Host","127.0.0.1:8080");
        assertTrue(ProgressEndpoint.local(req));
        req.addHeader("Origin","https://elsewhere.example");
        assertFalse(ProgressEndpoint.local(req));
        req.removeHeader("Origin");
        req.setRemoteAddr("192.0.2.1");
        assertFalse(ProgressEndpoint.local(req));
    }
}
