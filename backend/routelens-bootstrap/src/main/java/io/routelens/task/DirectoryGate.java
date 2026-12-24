package io.routelens.task;

import io.routelens.chat.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.function.LongSupplier;
import static io.routelens.chat.ModelDirectory.Result;

/** Only opaque identity and digest survive a directory operation. */
final class DirectoryGate {
    private record Key(String owner,UUID id) {}
    private static final class Entry {
        final long started;
        final String digest;
        boolean active=true;
        Entry(long started,String digest) { this.started=started; this.digest=digest; }
    }

    private final Map<Key,Entry> entries=new HashMap<>();
    private final LongSupplier clock;
    private final ModelDirectory directory;

    DirectoryGate(LongSupplier clock,ModelDirectory directory) {
        this.clock=clock;
        this.directory=directory;
    }

    private static String digest(ChatRequest.Scope scope) {
        try {
            byte[] bytes=(scope.protocol()+" "+scope.root()).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(); }
    }

    synchronized void sweep() {
        long now=clock.getAsLong();
        entries.values().removeIf(e -> !e.active && now-e.started>=BrowserSessions.LIFETIME);
    }

    Result fetch(BrowserSessions.Identity who,UUID id,ChatRequest.Scope scope,char[] secret) {
        try {
            var key=new Key(who.owner,id);
            var hash=digest(scope);
            Entry entry;
            // 去重和双层准入必须原子完成。网络调用期间不持有锁。
            synchronized (this) {
                sweep();
                if (clock.getAsLong()-who.started>=BrowserSessions.LIFETIME) throw new PlanPreview.Invalid("session",401);
                var prior=entries.get(key);
                if (prior!=null) {
                    if (!hash.equals(prior.digest)) throw new PlanPreview.Invalid("intent",409);
                    return Result.error(prior.active?"IN_PROGRESS":"ALREADY_HANDLED");
                }
                int active=0,own=0,running=0;
                for (var e:entries.entrySet()) {
                    if (e.getValue().active) active++;
                    if (key.owner.equals(e.getKey().owner)) {
                        own++;
                        if (e.getValue().active) running++;
                    }
                }
                if (running>=2 || active>=8 || own>=256 || entries.size()>=4096)
                    throw new PlanPreview.Invalid("capacity",429);
                entry=new Entry(who.started,hash);
                entries.put(key,entry);
            }
            try { return directory.query(scope,secret); }
            finally { synchronized (this) { entry.active=false; } }
        } finally { Arrays.fill(secret,'\0'); }
    }
}
