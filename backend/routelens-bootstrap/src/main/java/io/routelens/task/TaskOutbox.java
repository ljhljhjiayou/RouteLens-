package io.routelens.task;

import org.springframework.jdbc.core.JdbcTemplate;
import java.util.UUID;
import static java.nio.charset.StandardCharsets.US_ASCII;

final class TaskOutbox {
    interface Sender { void send(byte[] payload) throws Exception; }
    private final EvaluationTasks tasks;
    private final JdbcTemplate db;
    private final Sender sender;

    TaskOutbox(EvaluationTasks tasks, Sender sender) {
        this.tasks = tasks;
        this.db = tasks.db;
        this.sender = sender;
    }

    void pump() {
        // 只对持有执行名额的任务按主键条件更新，等待记录不参与截断。
        for (var slot : tasks.capacity.all()) {
            if (!slot.prepared) continue;
            try { publish(slot); }
            finally {
                slot.prepared=false;
                slot.scheduled.set(false);
            }
        }
    }

    void publish(String id) { publish(tasks.capacity.get(id)); }

    private void publish(TaskCapacity.Slot slot) {
        if (!tasks.capacity.ready(slot)) return;
        String id=slot.id;
        String token = UUID.randomUUID().toString();
        int changed = db.update("""
                UPDATE evaluation_outbox SET state='PUBLISHING', lease_token=?, sends=sends+1,
                  due_at=TIMESTAMPADD(SECOND,15,NOW(6))
                WHERE task_id=? AND event_version=1 AND state IN ('PENDING','PUBLISHING','SENT') AND due_at<=NOW(6)
                """,token,id);
        if (changed != 1 || !tasks.capacity.ready(slot)) return;
        boolean sent;
        try {
            sender.send((id + ":1").getBytes(US_ASCII));
            sent = true;
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
            return;
        } catch (Exception unavailable) {
            sent = false;
        }
        db.update("""
                UPDATE evaluation_outbox SET state=?, lease_token=NULL, last_error=?,
                  due_at=TIMESTAMPADD(SECOND,IF(?,60,LEAST(30,1 << LEAST(5,sends-1))),NOW(6))
                WHERE task_id=? AND event_version=1 AND state='PUBLISHING' AND lease_token=?
                """,sent ? "SENT" : "PENDING",sent ? null : "SEND_UNCONFIRMED",sent,id,token);
    }
}
