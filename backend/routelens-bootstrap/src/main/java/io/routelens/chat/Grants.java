package io.routelens.chat;

import java.net.Socket;
import java.util.*;
import java.util.function.LongSupplier;
import static io.routelens.chat.ChatResult.Reason.*;
import io.routelens.chat.ChatRequest.Scope;
import io.routelens.chat.ChatResult.Reason;

final class Grants {
    private final Map<UUID, Lease> active = new HashMap<>();
    private final LongSupplier clock;
    private final int capacity;
    private final long lifetime;

    Grants(java.util.concurrent.ScheduledExecutorService timer) {
        this(System::nanoTime, 256, java.time.Duration.ofMinutes(5).toNanos());
        timer.scheduleWithFixedDelay(this::sweep, 1, 1, java.util.concurrent.TimeUnit.SECONDS);
    }

    Grants(LongSupplier clock, int capacity, long lifetime) {
        this.clock = clock;
        this.capacity = capacity;
        this.lifetime = lifetime;
    }

    synchronized UUID register(Scope scope, char[] key) {
        try {
            ChatRequest.require(scope != null);
            ChatRequest.validateKey(key);
            sweep();
            if (active.size() >= capacity) throw new IllegalStateException(CAPACITY.name());
            UUID id = UUID.randomUUID();
            active.put(id, new Lease(scope, key.clone(), clock.getAsLong() + lifetime));
            return id;
        } finally {
            if (key != null) Arrays.fill(key, '\0');
        }
    }

    synchronized Lease claim(UUID id, Scope scope) {
        sweep();
        Lease entry = active.get(id);
        if (entry == null || !entry.scope.equals(scope) || entry.claimed) return null;
        entry.claimed = true;
        return entry;
    }

    synchronized void cancel(UUID id, Scope scope) {
        Lease entry = active.get(id);
        if (entry != null && entry.scope.equals(scope)) finish(id, CANCELLED);
    }

    synchronized void finish(UUID id, Reason reason) {
        Lease entry = active.remove(id);
        if (entry != null) entry.stop(reason);
    }

    synchronized void sweep() {
        active.values().removeIf(entry -> {
            if (entry.remaining() > 0) return false;
            entry.stop(EXPIRED);
            return true;
        });
    }

    synchronized void clear() {
        active.values().forEach(entry -> entry.stop(CANCELLED));
        active.clear();
    }

    final class Lease {
        private final Scope scope;
        private final long deadline;
        private char[] key;
        private boolean claimed;
        private Socket socket;
        private Reason stopped;
        private boolean sent, echoed;
        private int[] prefix;
        private int matched;

        Lease(Scope scope, char[] key, long deadline) {
            this.scope = scope;
            this.key = key;
            this.deadline = deadline;
        }

        long remaining() { return deadline - clock.getAsLong(); }
        synchronized Reason stopped() { return stopped; }
        synchronized boolean sent() { return sent; }

        synchronized void attach(Socket socket) {
            check();
            this.socket = socket;
        }

        synchronized String authorize() {
            check();
            if (sent) throw new IllegalStateException();
            sent = true;
            return scope.protocol() == Protocol.MESSAGES ? new String(key) : "Bearer " + new String(key);
        }

        synchronized boolean echoed() { return echoed; }

        synchronized boolean responseEcho(String value) {
            boolean found = contaminated(value);
            echoed |= found;
            return found;
        }

        synchronized void resetBoundary() { matched=0; }

        // Carry only the matched prefix length across decoded content deltas.
        synchronized boolean checkDelta(String value) {
            check();
            if (echoed) return true;
            if (prefix == null) {
                prefix = new int[key.length];
                for (int i = 1, j = 0; i < key.length; i++) {
                    while (j > 0 && key[i] != key[j]) j = prefix[j-1];
                    if (key[i] == key[j]) j++;
                    prefix[i] = j;
                }
            }
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                while (matched > 0 && c != key[matched]) matched = prefix[matched-1];
                if (c == key[matched]) matched++;
                if (matched == key.length) return echoed = true;
            }
            return false;
        }

        synchronized boolean contaminated(String value) {
            check();
            if (value == null) return false;
            for (int i = value.indexOf(key[0]); i >= 0 && i <= value.length() - key.length;
                 i = value.indexOf(key[0], i + 1)) {
                int j = 1;
                while (j < key.length && value.charAt(i + j) == key[j]) j++;
                if (j == key.length) return true;
            }
            return false;
        }

        private void check() {
            if (remaining() <= 0) stop(EXPIRED);
            if (stopped != null) throw new IllegalStateException(stopped.name());
        }

        synchronized void stop(Reason reason) {
            if (stopped != null) return;
            stopped = reason;
            Arrays.fill(key, '\0');
            key = null;
            prefix = null;
            matched = 0;
            if (socket != null) {
                try { socket.close(); } catch (java.io.IOException ignored) { }
                socket = null;
            }
        }
    }
}
