package io.routelens.task;

import java.net.URI;
import java.time.Duration;
import java.util.*;
import java.util.function.LongSupplier;

/** 按受理顺序共用一份名额表。锁内只做内存判断，不访问数据库、队列或授权服务。 */
final class TaskCapacity {
    static final long DISPATCH = Duration.ofSeconds(90).toNanos();
    static final class Full extends RuntimeException {}
    static final class Slot {
        final String id, owner, target;
        final UUID key;
        volatile BudgetBook.Window window;
        private boolean executing, committed, claimed;
        private long accepted, promoted;
        volatile EvaluationTasks.Context context;
        volatile boolean uncertain, prepared;
        final java.util.concurrent.atomic.AtomicBoolean scheduled = new java.util.concurrent.atomic.AtomicBoolean();

        Slot(String id, TaskPlan plan) {
            this.id = id;
            owner = plan.owner();
            key = plan.key();
            // Scope 已统一主机大小写并去除默认 HTTPS 端口。
            target = URI.create(plan.root()).getAuthority();
        }
    }

    record Stats(int executing, int waiting, int executionPeak, int waitingPeak,
                 long rejected, long released, long expired, long timedOut, long samples, long totalNanos, long maxNanos) {}

    private final LinkedHashMap<String,Slot> slots = new LinkedHashMap<>();
    private final LinkedHashMap<String,Long> recent = new LinkedHashMap<>();
    private final LongSupplier clock;
    private final long budget;
    private int executionPeak, waitingPeak;
    private long rejected, released, expired, timedOut, samples, total, max;
    private boolean closed;

    TaskCapacity(LongSupplier clock, long budget) {
        this.clock = clock;
        this.budget = budget;
    }

    private boolean fits(Slot candidate, boolean executing) {
        int count=0, owner=0, target=0,plan=0;
        for (var slot : slots.values()) {
            if (slot.executing != executing) continue;
            count++;
            if (candidate.window!=null && slot.window!=null && candidate.window.id().equals(slot.window.id())) plan++;
            if (slot.owner.equals(candidate.owner)) owner++;
            if (slot.target.equals(candidate.target)) target++;
        }
        return executing ? count<4 && owner<2 && target<2 && (candidate.window==null || plan<candidate.window.parallel()) : count<16 && owner<4 && target<8;
    }

    synchronized Slot reserve(String id, TaskPlan plan) {
        return reserve(id,plan,null);
    }

    synchronized void refresh(BudgetBook.Window next) {
        for (var slot:slots.values()) {
            var old=slot.window;
            if (old!=null && old.id().equals(next.id()))
                slot.window=new BudgetBook.Window(old.id(),Math.max(old.parallel(),next.parallel()),
                        next.deadline()-old.deadline()>0 ? next.deadline() : old.deadline());
        }
    }

    synchronized Slot reserve(String id,TaskPlan plan,BudgetBook.Window window) {
        if (closed || slots.containsKey(id)) throw new IllegalStateException();
        promote();
        var slot = new Slot(id,plan);
        slot.window=window;
        slot.executing = fits(slot,true);
        if (!slot.executing && !fits(slot,false)) {
            rejected++;
            throw new Full();
        }
        slots.put(id,slot);
        peaks();
        return slot;
    }

    synchronized void commit(Slot slot) {
        if (!owns(slot) || slot.committed) return;
        slot.accepted = slot.promoted = clock.getAsLong();
        slot.committed = true;
        slot.uncertain = false;
        promote();
    }

    synchronized boolean release(Slot slot) {
        if (!owns(slot)) return false;
        String cause=failure(slot);
        if ("NEED_AUTH".equals(cause)) expired++;
        if ("DISPATCH_TIMEOUT".equals(cause)) timedOut++;
        slots.remove(slot.id);
        released++;
        promote();
        return true;
    }

    synchronized List<String> committedIds() {
        return slots.values().stream().filter(s -> s.committed).map(s -> s.id).toList();
    }

    synchronized Slot get(String id) { return slots.get(id); }
    synchronized List<Slot> all() { return List.copyOf(slots.values()); }
    synchronized void stop() { closed = true; }
    synchronized boolean open() { return !closed; }
    private boolean owns(Slot slot) { return slot != null && slots.get(slot.id) == slot; }

    synchronized boolean authorized(Slot slot) {
        return owns(slot) && slot.context != null && slot.context.expires() - clock.getAsLong() >= budget;
    }

    synchronized String failure(Slot slot) {
        String original=originalFailure(slot);
        if (original!=null || !owns(slot) || !slot.committed || slot.claimed) return original;
        return slot.window!=null && slot.window.deadline()-clock.getAsLong()<budget ? "durationSeconds" : null;
    }

    synchronized String originalFailure(Slot slot) {
        if (!owns(slot) || !slot.committed || slot.claimed) return null;
        if (!authorized(slot)) return "NEED_AUTH";
        return slot.executing && clock.getAsLong()-slot.promoted >= DISPATCH ? "DISPATCH_TIMEOUT" : null;
    }

    synchronized boolean ready(Slot slot) {
        return !closed && owns(slot) && slot.committed && slot.executing && !slot.claimed && failure(slot)==null;
    }

    synchronized void promote() {
        if (closed) return;
        // 受阻项不占部分名额，后续符合全部条件的任务可以先行。
        for (var slot : slots.values()) {
            if (!slot.executing && slot.committed && failure(slot)==null && fits(slot,true)) {
                slot.promoted = clock.getAsLong();
                slot.executing = true;
            }
        }
        peaks();
    }

    synchronized void claimed(Slot slot) {
        if (!owns(slot) || slot.claimed) return;
        slot.claimed = true;
        long elapsed = clock.getAsLong()-slot.accepted;
        samples++;
        total += elapsed;
        max = Math.max(max,elapsed);
        recent.put(slot.id,elapsed);
        if (recent.size()>64) recent.pollFirstEntry();
    }

    synchronized Optional<Long> waitNanos(String id) { return Optional.ofNullable(recent.get(id)); }

    private int active() {
        int n=0;
        for (var slot : slots.values()) if (slot.executing) n++;
        return n;
    }

    private void peaks() {
        int count = active();
        executionPeak = Math.max(executionPeak,count);
        waitingPeak = Math.max(waitingPeak,slots.size()-count);
    }

    synchronized Stats stats() {
        int count = active();
        return new Stats(count,slots.size()-count,executionPeak,waitingPeak,rejected,released,expired,timedOut,samples,total,max);
    }
}
