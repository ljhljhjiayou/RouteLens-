package io.routelens.task;

import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class TaskRuntime implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(TaskRuntime.class);
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService io = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicBoolean publishing = new AtomicBoolean(), scanning = new AtomicBoolean();
    // 只有一个接收循环会增加计数，空拉取不算在途消息。
    private int processing, outstanding;
    private final AtomicInteger pendingAck = new AtomicInteger();
    private final LongAdder scans = new LongAdder();
    final DispatchPool dispatch = new DispatchPool();
    private final EvaluationTasks tasks;
    private final TaskWorker worker;
    private final TaskQueue queue;
    private final TaskOutbox outbox;
    private volatile boolean closing;

    TaskRuntime(EvaluationTasks tasks, int port) throws Exception {
        this(tasks,new TaskQueue(port));
    }

    TaskRuntime(EvaluationTasks tasks, TaskQueue queue) throws Exception {
        this.tasks = tasks;
        worker = new TaskWorker(tasks);
        try { worker.reconcile(); }
        catch (RuntimeException failure) { queue.close(); throw failure; }
        this.queue = queue;
        outbox = new TaskOutbox(tasks,queue);
        tasks.onCommit(this::wake);
        timer.scheduleWithFixedDelay(() -> {
            launch(scanning,() -> { worker.reconcile(); scans.increment(); });
            wake();
        },0,1,TimeUnit.SECONDS);
        io.execute(this::listen);
    }

    record Stats(int processing,int outstanding,int pendingAck,long scans) {}
    synchronized Stats stats() {
        return new Stats(processing,outstanding,pendingAck.get(),scans.sum());
    }

    private void wake() {
        if (closing) return;
        dispatch.prepare(tasks.capacity,this::publish);
        if (tasks.capacity.all().stream().anyMatch(slot -> slot.prepared)) publish();
    }

    private void publish() {
        launch(publishing,outbox::pump);
    }

    private void launch(AtomicBoolean active,Runnable work) {
        if (closing || !active.compareAndSet(false,true)) return;
        try {
            io.execute(() -> {
                try { if (!closing) work.run(); }
                catch (RuntimeException unavailable) { LOG.warn("Task reconciliation or publish unavailable"); }
                finally { active.set(false); }
            });
        } catch (RejectedExecutionException stopped) {
            active.set(false);
        }
    }

    private void listen() {
        while (!closing && !Thread.currentThread().isInterrupted()) {
            try {
                synchronized (this) {
                    while (!closing && (processing==4 || outstanding==8)) wait();
                }
                if (closing) return;
                var item=queue.pull();
                if (item==null || closing) continue;
                synchronized (this) { outstanding++; processing++; }
                try { io.execute(() -> process(item)); }
                catch (RejectedExecutionException stopped) {
                    synchronized (this) { processing--; outstanding--; }
                    return;
                }
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
            } catch (Exception unavailable) {
                if (closing) return;
                LOG.warn("Task receive unavailable");
                try { Thread.sleep(1000); }
                catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
            }
        }
    }

    private void process(TaskQueue.Delivery item) {
        try {
            boolean confirm;
            try { confirm=item.process(id -> !closing && worker.consume(id)); }
            finally {
                // 确认再慢也不占处理位置，消息总量仍受八条上限约束。
                synchronized (this) { processing--; notifyAll(); }
            }
            if (confirm) {
                pendingAck.incrementAndGet();
                try { item.ack(); } finally { pendingAck.decrementAndGet(); }
            }
        } catch (Exception failure) {
            LOG.warn("Task processing or acknowledgement failed");
        } finally { synchronized (this) { outstanding--; notifyAll(); } }
    }

    @Override public void close() throws Exception { close(40,TimeUnit.SECONDS); }

    void close(long timeout, TimeUnit unit) throws Exception {
        synchronized (this) { closing = true; notifyAll(); }
        tasks.capacity.stop();
        tasks.onCommit(() -> {});
        timer.shutdownNow();
        dispatch.close();
        io.shutdown();
        try {
            if (!io.awaitTermination(timeout,unit)) io.shutdownNow();
        } finally {
            tasks.clear();
            queue.close();
        }
    }
}
