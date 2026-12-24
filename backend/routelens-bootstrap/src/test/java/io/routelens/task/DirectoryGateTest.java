package io.routelens.task;

import io.routelens.chat.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DirectoryGateTest {
    final AtomicLong clock=new AtomicLong();
    final ModelDirectory client=mock(ModelDirectory.class);
    final DirectoryGate gate=new DirectoryGate(clock::get,client);
    final BrowserSessions.Identity who=new BrowserSessions.Identity(0);
    final UUID id=UUID.randomUUID();

    ModelDirectory.Result call(BrowserSessions.Identity user,UUID key,Protocol p) {
        char[] secret=UUID.randomUUID().toString().toCharArray();
        try { return gate.fetch(user,key,new ChatRequest.Scope(user.owner,key.toString(),"https://relay.example",p),secret); }
        finally { assertArrayEquals(new char[secret.length],secret); }
    }

    @Test void admission(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp) throws Exception {
        var started=new CountDownLatch(8);
        var release=new CountDownLatch(1);
        when(client.query(any(),any())).thenAnswer(i -> {
            started.countDown();
            assertTrue(release.await(30,TimeUnit.SECONDS));
            return ModelDirectory.Result.error("TIMEOUT");
        });
        try (var relay=new PlanningRelay(tmp,0,0); var threads=Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i=0;i<4;i++) {
                var owner=i==0?who:new BrowserSessions.Identity(0);
                threads.submit(()->call(owner,id,Protocol.CHAT));
                threads.submit(()->call(owner,UUID.randomUUID(),Protocol.CHAT));
            }
            try {
                assertTrue(started.await(5,TimeUnit.SECONDS));
                assertEquals("IN_PROGRESS",call(who,id,Protocol.CHAT).status());
                assertEquals(409,assertThrows(PlanPreview.Invalid.class,()->call(who,id,Protocol.RESPONSES)).status);
                for (var user:List.of(who,new BrowserSessions.Identity(0)))
                    assertEquals(429,assertThrows(PlanPreview.Invalid.class,()->call(user,UUID.randomUUID(),Protocol.CHAT)).status);
                var scope=PlanningInput.scope("user:a","chat",relay.a.root,Protocol.CHAT);
                var result=relay.chat.execute(relay.chat.register(scope,PlanningRelay.KEY.toCharArray()),
                        new ChatRequest(scope,"m","q",true));
                assertEquals(ChatResult.Reason.OK,result.reason());
                assertEquals(1,relay.a.posts.get());
                assertEquals(1,release.getCount());
            } finally { release.countDown(); }
        }
        assertEquals("ALREADY_HANDLED",call(who,id,Protocol.CHAT).status());
        verify(client,times(8)).query(any(),any());
        call(who,UUID.randomUUID(),Protocol.CHAT);
        clock.set(BrowserSessions.LIFETIME);
        assertEquals(401,assertThrows(PlanPreview.Invalid.class,()->call(who,id,Protocol.CHAT)).status);
        call(new BrowserSessions.Identity(clock.get()),id,Protocol.CHAT);
    }

    @Test void processLimit() {
        when(client.query(any(),any())).thenReturn(ModelDirectory.Result.error("EMPTY"));
        for(int i=0;i<16;i++) {
            var owner=new BrowserSessions.Identity(0);
            for(int j=0;j<256;j++) call(owner,UUID.randomUUID(),Protocol.CHAT);
        }
        assertEquals(429,assertThrows(PlanPreview.Invalid.class,()->call(who,id,Protocol.CHAT)).status);
        clock.set(BrowserSessions.LIFETIME);
        call(new BrowserSessions.Identity(clock.get()),id,Protocol.CHAT);
    }

    @Test void neverEvict() {
        when(client.query(any(),any())).thenThrow(new CancellationException());
        for (int i=0;i<256;i++)
            assertThrows(CancellationException.class,()->call(who,UUID.randomUUID(),Protocol.CHAT));
        assertEquals(429,assertThrows(PlanPreview.Invalid.class,()->call(who,id,Protocol.CHAT)).status);
    }
}
