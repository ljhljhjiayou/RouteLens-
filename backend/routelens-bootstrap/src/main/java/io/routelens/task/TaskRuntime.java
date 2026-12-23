package io.routelens.task;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class TaskRuntime implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(TaskRuntime.class);
    private final ScheduledExecutorService publisher = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService consumer = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
    private final AtomicBoolean signalled = new AtomicBoolean();
    private final EvaluationTasks tasks;
    private final TaskWorker worker;
    private final TaskQueue queue;
    private final TaskOutbox outbox;
    private volatile boolean closing;

    TaskRuntime(EvaluationTasks tasks, int port) throws Exception {
        this.tasks = tasks;
        worker = new TaskWorker(tasks);
        worker.reconcile();
        queue = new TaskQueue(port);
        outbox = new TaskOutbox(tasks,queue);
        tasks.onCommit(this::wake);
        publisher.scheduleWithFixedDelay(this::poll,0,1,TimeUnit.SECONDS);
        consumer.submit(this::listen);
    }

    private void wake() {
        if (closing || !signalled.compareAndSet(false,true)) return;
        try {
            publisher.execute(() -> {
                signalled.set(false);
                poll();
            });
        } catch (RejectedExecutionException stopped) {
            signalled.set(false);
        }
    }

    private void poll() {
        if (closing) return;
        try {
            worker.reconcile();
            outbox.pump();
        } catch (RuntimeException failure) {
            LOG.warn("Task reconciliation or publish unavailable");
        }
    }

    private void listen() {
        while (!closing && !Thread.currentThread().isInterrupted()) {
            try {
                queue.receive(id -> !closing && worker.consume(id));
            } catch (Exception unavailable) {
                if (closing) return;
                LOG.warn("Task receive, processing or acknowledgement failed");
                try { Thread.sleep(1000); }
                catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
            }
        }
    }

    @Override public void close() throws Exception {
        closing = true;
        tasks.onCommit(() -> {});
        publisher.shutdownNow();
        consumer.shutdown();
        try {
            if (!consumer.awaitTermination(40,TimeUnit.SECONDS)) consumer.shutdownNow();
        } finally {
            tasks.clear();
            queue.close();
        }
    }
}
