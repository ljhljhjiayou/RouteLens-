package io.routelens.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.routelens.chat.Measurement;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

final class TaskProgress {
    record Event(int seq, String kind, Long elapsedNs) {}
    private static final ObjectMapper JSON = new ObjectMapper();
    private final JdbcTemplate db;
    private final TransactionTemplate tx;

    TaskProgress(JdbcTemplate db, TransactionTemplate tx) {
        this.db = db;
        this.tx = tx;
    }

    static Measurement decode(String json) {
        if (json == null) return Measurement.missing("NOT_APPLICABLE");
        try { return JSON.readValue(json,Measurement.class); }
        catch (Exception invalid) { throw new IllegalStateException("Invalid measurement"); }
    }

    private static String encode(Measurement m) {
        try { return JSON.writeValueAsString(m); }
        catch (Exception invalid) { throw new IllegalStateException("Invalid measurement"); }
    }

    void accepted(String id, boolean zero, io.routelens.chat.Protocol protocol) {
        db.update("INSERT INTO evaluation_measurement(task_id,summary) VALUES (?,?)",
                id,encode(Measurement.missing(zero ? "LIMIT_REACHED" : "PENDING")
                        .withEvidence(Measurement.Evidence.initial(protocol))));
        append(id,1,"accepted",null);
        if (zero) append(id,2,"terminal",null);
    }

    private void append(String id,int seq,String kind,Long time) {
        db.update("INSERT INTO evaluation_progress(task_id,seq,kind,elapsed_ns) VALUES (?,?,?,?)",id,seq,kind,time);
    }

    void sending(String id) {
        db.update("""
                INSERT INTO evaluation_progress(task_id,seq,kind)
                SELECT task_id,2,'sending' FROM evaluation_measurement WHERE task_id=?
                """,id);
    }

    List<Event> events(String id) {
        return db.query("SELECT seq,kind,elapsed_ns FROM evaluation_progress WHERE task_id=? ORDER BY seq",
                (rs,i) -> new Event(rs.getInt(1),rs.getString(2),rs.getObject(3,Long.class)),id);
    }

    // All writers serialize on the summary. Terminal writes share the quota transaction.
    void save(String id, Measurement next, boolean terminal) {
        if (!terminal) db.queryForList("SELECT task_id FROM evaluation_task WHERE task_id=? FOR UPDATE",id);
        var rows = db.queryForList("SELECT summary FROM evaluation_measurement WHERE task_id=? FOR UPDATE",String.class,id);
        if (rows.isEmpty()) return;
        var kinds = db.queryForList("SELECT kind FROM evaluation_progress WHERE task_id=? ORDER BY seq FOR UPDATE",
                String.class,id);
        if (kinds.contains("terminal")) return;
        var prior = decode(rows.getFirst());
        if (!terminal && prior.firstTextNs()!=null) return;
        if (next == null) {
            next = new Measurement(1,prior.firstByteNs(),prior.firstTextNs(),prior.lastTextNs(),null,
                    prior.characters(),prior.firstCharacters(),prior.batches(),null,"UNRESOLVED",
                    prior.completionTokens(),prior.reasoningTokens(),prior.nonText(),prior.conflict(),
                    null,"UNRESOLVED",prior.tokenSource());
        }
        if (next.evidence() == null) next = next.withEvidence(prior.evidence());
        int seq = kinds.size();
        if (next.firstByteNs()!=null && !kinds.contains("first_byte"))
            append(id,++seq,"first_byte",next.firstByteNs());
        if (next.firstTextNs()!=null && !kinds.contains("first_text"))
            append(id,++seq,"first_text",next.firstTextNs());
        db.update("UPDATE evaluation_measurement SET summary=? WHERE task_id=?",encode(next),id);
        if (terminal) append(id,++seq,"terminal",next.endNs());
    }

    // Both milestones are cumulative. At most one writer and one pending value per call.
    Consumer<Measurement> listener(String id) {
        return new Consumer<>() {
            final AtomicReference<Measurement> pending = new AtomicReference<>();
            final AtomicBoolean active = new AtomicBoolean();
            public void accept(Measurement value) {
                pending.set(value);
                schedule();
            }
            private void schedule() {
                if (active.compareAndSet(false,true)) Thread.startVirtualThread(() -> {
                    try {
                        var snapshot = pending.getAndSet(null);
                        tx.executeWithoutResult(s -> save(id,snapshot,false));
                    } catch (RuntimeException unavailable) {
                        // Settlement reconstructs any missing milestones from its final snapshot.
                    } finally {
                        active.set(false);
                        if (pending.get()!=null) schedule();
                    }
                });
            }
        };
    }
}
