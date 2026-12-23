package io.routelens.task;

import java.security.*;
import java.time.Duration;
import java.util.*;
import java.util.function.LongSupplier;
import static java.nio.charset.StandardCharsets.US_ASCII;

final class ProgressTickets {
    record Grant(String owner, UUID task, long expires) {
        @Override public String toString() { return "Grant[private]"; }
    }

    private final Map<String,Grant> grants = new HashMap<>();
    private final Map<UUID,Integer> open = new HashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final LongSupplier clock;
    private int active;

    ProgressTickets(LongSupplier clock) { this.clock=clock; }

    static String digest(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(US_ASCII)));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(); }
    }

    synchronized String issue(String owner, UUID task) {
        long now=clock.getAsLong();
        grants.values().removeIf(g -> now-g.expires >= 0);
        if (grants.size() >= 1024) throw new IllegalStateException("Subscription capacity");
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token=Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        grants.put(digest(token),new Grant(owner,task,now+Duration.ofMinutes(5).toNanos()));
        return token;
    }

    synchronized Grant check(String digest,String task) {
        Grant g = grants.get(digest);
        if (g == null || !g.task.toString().equals(task)) return null;
        if (clock.getAsLong()-g.expires >= 0) {
            grants.remove(digest);
            return null;
        }
        return g;
    }

    synchronized void revoke(String token) { grants.remove(digest(token)); }

    synchronized boolean acquire(UUID task) {
        if (active>=16 || open.getOrDefault(task,0)>=2) return false;
        active++;
        open.merge(task,1,Integer::sum);
        return true;
    }

    synchronized void release(UUID task) {
        active--;
        open.compute(task,(k,n) -> n==1 ? null : n-1);
    }
}
