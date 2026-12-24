package io.routelens.task;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;

/** 仅做短时内存复核，阻塞投递交给独立虚拟线程。 */
final class DispatchPool implements AutoCloseable {
    record Stats(int threads,int limit,int active,int queued,long rejected) {}
    private static final class Queue extends ArrayBlockingQueue<Runnable> {
        volatile int limit=4;
        Queue() { super(4); }
        @Override public boolean offer(Runnable job) { return size()<limit && super.offer(job); }
    }
    private final Queue queue = new Queue();
    private final LongAdder rejected = new LongAdder();
    private final ThreadPoolExecutor pool = new ThreadPoolExecutor(2,2,0,TimeUnit.SECONDS,queue,
            Thread.ofPlatform().name("evaluation-prepare-",0).factory());

    synchronized void configure(int threads,int limit) {
        if (threads<1 || threads>4 || limit<1 || limit>4 || queue.size()>limit || pool.isShutdown())
            throw new IllegalArgumentException("Invalid dispatch capacity");
        int old=pool.getCorePoolSize();
        try { resize(threads); }
        catch (RuntimeException failure) { resize(old); throw failure; }
        queue.limit=limit;
    }

    private void resize(int threads) {
        if (threads>pool.getMaximumPoolSize()) pool.setMaximumPoolSize(threads);
        pool.setCorePoolSize(threads);
        pool.setMaximumPoolSize(threads);
    }

    synchronized Stats stats() {
        return new Stats(pool.getCorePoolSize(),queue.limit,pool.getActiveCount(),queue.size(),rejected.sum());
    }

    synchronized <T> Optional<Future<T>> schedule(Callable<T> job) {
        try { return Optional.of(pool.submit(job)); }
        catch (RejectedExecutionException full) {
            rejected.increment();
            return Optional.empty();
        }
    }

    void prepare(TaskCapacity capacity,Runnable publish) {
        for (var slot : capacity.all()) {
            if (!capacity.ready(slot) || !slot.scheduled.compareAndSet(false,true)) continue;
            // 标记保留至实际投递结束。入队失败则由周期扫描补调。
            if (schedule(() -> {
                if (!capacity.ready(slot)) { slot.scheduled.set(false); return false; }
                try {
                    SingleModelStrategy.check(slot.context.request());
                    slot.prepared=true;
                    publish.run();
                } catch (RuntimeException failure) {
                    slot.scheduled.set(false);
                    org.slf4j.LoggerFactory.getLogger(DispatchPool.class).warn("Task preparation failed");
                    throw failure;
                }
                return true;
            }).isEmpty()) slot.scheduled.set(false);
        }
    }

    @Override public synchronized void close() {
        pool.shutdownNow().forEach(job -> ((Future<?>)job).cancel(false));
    }
}
