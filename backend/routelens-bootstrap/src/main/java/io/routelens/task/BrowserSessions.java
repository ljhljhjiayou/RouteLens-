package io.routelens.task;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

final class BrowserSessions {
    static final long LIFETIME=TimeUnit.MINUTES.toNanos(30);
    static final class Identity {
        final String owner = "guest:" + UUID.randomUUID();
        final String csrf = UUID.randomUUID().toString();
        final long started;
        Identity(long started) { this.started=started; }
    }

    private final LongSupplier clock;
    private final Map<String,Identity> sessions=new HashMap<>();

    BrowserSessions(LongSupplier clock) { this.clock=clock; }

    synchronized Identity get(String id) {
        long now=clock.getAsLong();
        sessions.values().removeIf(value -> now-value.started >= LIFETIME);
        return sessions.get(id);
    }

    synchronized String open() {
        get(null);
        if (sessions.size()>=256) throw new IllegalStateException("Session capacity");
        String key=UUID.randomUUID().toString();
        sessions.put(key,new Identity(clock.getAsLong()));
        return key;
    }
}
