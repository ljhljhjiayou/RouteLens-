package io.routelens.task;

import io.routelens.chat.ChatResult;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.*;
import static io.routelens.chat.ChatResult.Reason.*;

final class TaskWorker {
    private final EvaluationTasks tasks;
    private final JdbcTemplate db;

    private final RequestStrategy strategy;

    TaskWorker(EvaluationTasks tasks) {
        this(tasks, new SingleModelStrategy(tasks.chat));
    }

    TaskWorker(EvaluationTasks tasks, RequestStrategy strategy) {
        this.strategy = strategy;
        this.tasks = tasks;
        db = tasks.db;
    }

    // Local exclusion protects recovery from a live call. The database transition
    // below, not this set or the broker message id, grants the execution right.
    boolean consume(String id) {
        if (!tasks.running.add(id)) return false;
        var slot=tasks.capacity.get(id);
        String token = UUID.randomUUID().toString();
        boolean owned = false;
        try {
            if (!tasks.capacity.ready(slot)) return recover(id);
            try {
                owned = Boolean.TRUE.equals(tasks.tx.execute(s -> claim(id,token)));
            } catch (RuntimeException uncertain) {
                // 领取回执不明时，只有已落库且令牌匹配的原尝试可以继续。
                try {
                    owned = Boolean.TRUE.equals(tasks.tx.execute(s -> db.query("""
                            SELECT state,execution_token,phase FROM evaluation_task
                            LEFT JOIN evaluation_attempt USING(task_id) WHERE task_id=? FOR UPDATE
                            """,rs -> rs.next() && "CLAIMED".equals(rs.getString(1))
                            && token.equals(rs.getString(2)) && "CLAIMED".equals(rs.getString(3)),id)));
                } catch (RuntimeException unavailable) {
                    tasks.release(slot);
                    throw unavailable;
                }
                if (!owned) return terminal(id);
            }
            if (!owned) return recover(id);
            tasks.capacity.claimed(slot);
            var context = slot.context;
            boolean sending = Boolean.TRUE.equals(tasks.tx.execute(s -> {
                if (!tasks.capacity.authorized(slot)) return false;
                intent(id,token);
                return true;
            }));
            if (!sending) {
                abandon(id,"CLAIMED","NEED_AUTH");
                return terminal(id);
            }
            ChatResult result = strategy.execute(context.request(),context.grant(),tasks.progress.listener(id));
            for (int retry = 0; retry < 3; retry++) {
                try {
                    tasks.tx.executeWithoutResult(s -> settle(id,token,result));
                    return true;
                } catch (RuntimeException failure) {
                    if (terminal(id)) return true;
                    if (retry == 2) throw failure;
                }
            }
            return false;
        } finally {
            if (owned) tasks.release(slot);
            tasks.running.remove(id);
        }
    }

    private boolean terminal(String id) {
        var states = db.queryForList("""
                SELECT t.state FROM evaluation_task t JOIN evaluation_outbox o USING(task_id)
                WHERE task_id=? AND event_version=1
                """,String.class,id);
        if (states.isEmpty()) {
            org.slf4j.LoggerFactory.getLogger(TaskWorker.class).warn("task event rejected: missing task or version");
            return true;
        }
        return !Set.of("QUEUED","CLAIMED","SENDING").contains(states.getFirst());
    }

    boolean claim(String id,String token) {
        // 等待行锁期间可能刚好越过派发期限，必须在锁内重查。
        db.queryForList("SELECT task_id FROM evaluation_task WHERE task_id=? FOR UPDATE",id);
        if (!tasks.capacity.ready(tasks.capacity.get(id))) return false;
        int won = db.update("""
                UPDATE evaluation_task SET state='CLAIMED' WHERE task_id=? AND state='QUEUED' AND request_limit=1
                  AND EXISTS (SELECT 1 FROM evaluation_outbox WHERE task_id=? AND event_version=1 AND state<>'CLOSED')
                """,id,id);
        if (won == 0) return false;
        db.update("""
                INSERT INTO evaluation_attempt(task_id,execution_token,phase,quota)
                VALUES (?,?,'CLAIMED','RESERVED')
                """,id,token);
        closeEvent(id);
        return true;
    }

    private void closeEvent(String id) {
        db.update("UPDATE evaluation_outbox SET state='CLOSED',lease_token=NULL WHERE task_id=? AND event_version=1",id);
    }

    private static void one(int changed) {
        if (changed != 1) throw new IllegalStateException("Lost task ownership");
    }

    void intent(String id,String token) {
        one(db.update("UPDATE evaluation_task SET state='SENDING' WHERE task_id=? AND state='CLAIMED'",id));
        one(db.update("""
                UPDATE evaluation_attempt SET phase='SENDING',intent_at=NOW(6)
                WHERE task_id=? AND execution_token=? AND phase='CLAIMED' AND quota='RESERVED'
                """,id,token));
        tasks.progress.sending(id);
    }

    private void settle(String id,String token,ChatResult result) {
        var answer = result.answer();
        String state = switch (result.state()) {
            case RECEIVED -> result.reason() == OK ? "SUCCEEDED" : "FAILED_RECEIVED";
            case UNKNOWN -> "UNKNOWN";
            case UNSENT -> result.reason() == NEED_AUTH || result.reason() == EXPIRED ? "NEED_AUTH" : "FAILED_UNSENT";
        };
        String quota = switch (result.state()) {
            case RECEIVED -> "USED";
            case UNSENT -> "RELEASED";
            case UNKNOWN -> "HELD";
        };
        one(db.update("UPDATE evaluation_task SET state=? WHERE task_id=? AND state='SENDING'",state,id));
        one(db.update("""
                UPDATE evaluation_attempt SET phase='FINISHED',finished_at=NOW(6),quota=?,outcome=?,reason=?,
                    http_status=?,prompt_tokens=?,completion_tokens=?,total_tokens=?
                WHERE task_id=? AND execution_token=? AND phase='SENDING'
                """,quota,result.state().name(),result.reason().name(),result.status(),
                answer == null ? null : answer.promptTokens(),answer == null ? null : answer.completionTokens(),
                answer == null ? null : answer.totalTokens(),id,token));
        tasks.progress.save(id,result.measurement(),true);
    }

    private boolean abandon(String id,String state,String reason) {
        return Boolean.TRUE.equals(tasks.tx.execute(s -> {
            boolean unknown = state.equals("SENDING");
            int changed = db.update("UPDATE evaluation_task SET state=? WHERE task_id=? AND state=?",
                    unknown ? "UNKNOWN" : reason.equals("DISPATCH_TIMEOUT") ? "FAILED_UNSENT" : "NEED_AUTH",id,state);
            if (changed == 0) return false;
            if (!state.equals("QUEUED")) {
                one(db.update("""
                        UPDATE evaluation_attempt SET phase='FINISHED',finished_at=NOW(6),quota=?,outcome=?,reason=?
                        WHERE task_id=? AND phase=?
                        """,unknown ? "HELD" : "RELEASED",unknown ? "UNKNOWN" : "UNSENT",
                        unknown ? "UNRESOLVED" : "NEED_AUTH",id,state));
            }
            closeEvent(id);
            tasks.progress.save(id,unknown ? null : io.routelens.chat.Measurement.missing(reason),true);
            return true;
        }));
    }

    private boolean recover(String id) {
        var states = db.queryForList("""
                SELECT t.state FROM evaluation_task t JOIN evaluation_outbox o USING(task_id)
                WHERE task_id=? AND event_version=1
                """,String.class,id);
        if (states.isEmpty()) return terminal(id);
        String state = states.getFirst();
        var slot = tasks.capacity.get(id);
        String reason = slot == null ? "NEED_AUTH" : tasks.capacity.failure(slot);
        if (state.equals("QUEUED") && reason == null) return false;
        if (Set.of("CLAIMED","SENDING","QUEUED").contains(state)) {
            try {
                if (abandon(id,state,state.equals("QUEUED") ? reason : "NEED_AUTH")) {
                    tasks.release(slot);
                    return true;
                }
            } catch (RuntimeException uncertain) {
                // 先撤销本机执行资格，后续扫描按持久状态收尾。
                tasks.release(slot);
                throw uncertain;
            }
        }
        if (!terminal(id)) return false;
        tasks.release(slot);
        return true;
    }

    void reconcile() {
        tasks.sweep();
        var pending = db.query("""
                SELECT task_id,state FROM evaluation_task WHERE state IN ('QUEUED','CLAIMED','SENDING')
                """, (row, index) -> Map.entry(row.getString(1),row.getString(2)));
        for (var task : pending) {
            String id = task.getKey();
            var slot = tasks.capacity.get(id);
            if (task.getValue().equals("QUEUED") && slot != null && tasks.capacity.failure(slot)==null) continue;
            if (!tasks.running.add(id)) continue;
            try { recover(id); } finally { tasks.running.remove(id); }
        }
    }
}
