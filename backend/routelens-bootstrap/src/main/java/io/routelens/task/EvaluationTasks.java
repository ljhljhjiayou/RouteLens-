package io.routelens.task;

import io.routelens.chat.ChatAccess;
import io.routelens.chat.ChatRequest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import static java.nio.charset.StandardCharsets.UTF_8;

public final class EvaluationTasks {
    public record View(UUID task, String state, int limit, int occupied, int used, String reason,
                       Integer httpStatus, Long totalTokens, Instant created, Instant updated,
                       io.routelens.chat.Measurement measurement) {}
    private record Existing(UUID task, String digest) {}
    record Context(ChatRequest request, UUID grant, long expires) {
        @Override public String toString() { return "Context[private]"; }
    }

    final JdbcTemplate db;
    final TransactionTemplate tx;
    final ChatAccess chat;
    final TaskProgress progress;
    private final LongSupplier clock;
    private final Map<String,Context> contexts = new ConcurrentHashMap<>();
    private volatile Runnable wake = () -> {};

    EvaluationTasks(DataSource data, ChatAccess chat, LongSupplier clock) {
        this.chat = chat;
        this.clock = clock;
        db = new JdbcTemplate(data);
        tx = new TransactionTemplate(new JdbcTransactionManager(data));
        tx.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
        tx.setTimeout(8);
        progress = new TaskProgress(db,tx);
    }

    void onCommit(Runnable wake) { this.wake = wake; }

    public UUID submit(TaskPlan plan, char[] secret) {
        try {
            Objects.requireNonNull(plan, "plan");
            String digest = plan.digest();
            var prior = find(plan);
            if (prior != null) return match(prior, digest);
            UUID id = UUID.randomUUID();
            try {
                tx.executeWithoutResult(status -> insert(plan, id.toString(), digest, secret));
            } catch (RuntimeException failure) {
                // Resolve duplicate inserts and lost commit replies from a fresh transaction.
                var winner = tx.execute(status -> find(plan));
                if (winner != null && (failure instanceof DuplicateKeyException || winner.task.equals(id)))
                    return match(winner, digest);
                throw failure;
            }
            if (plan.limit() == 1) wake.run();
            return id;
        } finally {
            if (secret != null) Arrays.fill(secret, '\0');
        }
    }

    private Existing find(TaskPlan p) {
        return db.query("""
                SELECT task_id,plan_digest FROM evaluation_task
                WHERE owner_kind=? AND owner_id=? AND idempotency_key=?
                """, rs -> rs.next() ? new Existing(UUID.fromString(rs.getString(1)),rs.getString(2)) : null,
                kind(p.owner()), identity(p.owner()), p.key().toString());
    }

    private static UUID match(Existing existing, String digest) {
        if (!existing.digest.equals(digest)) throw new IllegalArgumentException("IDEMPOTENCY_CONFLICT");
        return existing.task;
    }

    private void insert(TaskPlan p, String id, String digest, char[] secret) {
        db.update("""
                INSERT INTO evaluation_task
                (task_id,owner_kind,owner_id,idempotency_key,plan_digest,plan_version,request_limit,state)
                VALUES (?,?,?,?,?,?,?,?)
                """, id, kind(p.owner()), identity(p.owner()), p.key().toString(), digest, p.version(),
                p.limit(), p.limit() == 0 ? "LIMIT_REACHED" : "QUEUED");
        if (p.stream()) progress.accepted(id,p.limit()==0,p.protocol());
        if (p.limit() == 0) return;
        var req = p.request(id);
        long expires = clock.getAsLong() + Duration.ofMinutes(5).toNanos();
        var grant = chat.register(req.scope(), secret);
        contexts.put(id, new Context(req, grant, expires));
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCompletion(int status) {
                if (status == STATUS_ROLLED_BACK) release(id);
            }
        });
        db.update("INSERT INTO evaluation_outbox(task_id,event_version,state) VALUES (?,1,'PENDING')", id);
    }

    Context context(String id) {
        Context c = contexts.get(id);
        return c != null && clock.getAsLong() - c.expires < 0 ? c : null;
    }

    void release(String id) {
        var c = contexts.remove(id);
        if (c != null) chat.cancel(c.grant, c.request.scope());
    }

    void sweep() { contexts.keySet().forEach(id -> {
        if (context(id) == null) release(id);
    }); }

    void clear() { contexts.keySet().forEach(this::release); }

    private static String kind(String owner) { return owner.substring(0,owner.indexOf(':')); }
    private static byte[] identity(String owner) { return owner.substring(owner.indexOf(':') + 1).getBytes(UTF_8); }

    public Optional<UUID> submission(String owner, UUID key) {
        return db.query("""
                SELECT task_id FROM evaluation_task WHERE owner_kind=? AND owner_id=? AND idempotency_key=?
                """, (rs,i) -> UUID.fromString(rs.getString(1)),kind(owner),identity(owner),key.toString())
                .stream().findFirst();
    }

    record Snapshot(UUID taskId, String state, List<TaskProgress.Event> events, int cursor, View report) {}

    Optional<Snapshot> snapshot(String owner, UUID id) {
        var read = new TransactionTemplate(tx.getTransactionManager());
        read.setIsolationLevel(TransactionTemplate.ISOLATION_REPEATABLE_READ);
        read.setReadOnly(true);
        return read.execute(s -> query(owner,id).flatMap(view -> {
            var events = progress.events(id.toString());
            if (events.isEmpty()) return Optional.empty();
            var last = events.getLast();
            return Optional.of(new Snapshot(id,view.state(),events,last.seq(),
                    last.kind().equals("terminal") ? view : null));
        }));
    }

    // Read server epoch seconds so a local JVM and a UTC database agree on the same instant.
    private static Instant instant(java.math.BigDecimal epoch) {
        return Instant.ofEpochSecond(epoch.longValue(),epoch.remainder(java.math.BigDecimal.ONE)
                .movePointRight(9).longValueExact());
    }

    public Optional<View> query(String owner, UUID id) {
        if (owner == null || !owner.matches("(user|guest):[a-zA-Z0-9_-]{1,128}")) return Optional.empty();
        return db.query("""
                SELECT state,request_limit,quota,reason,http_status,total_tokens,
                       UNIX_TIMESTAMP(created_at) AS created_epoch,UNIX_TIMESTAMP(updated_at) AS updated_epoch,summary
                FROM evaluation_task LEFT JOIN evaluation_attempt USING(task_id)
                LEFT JOIN evaluation_measurement USING(task_id)
                WHERE task_id=? AND owner_kind=? AND owner_id=?
                """, (rs,row) -> {
            String quota = rs.getString("quota");
            return new View(id,rs.getString("state"),rs.getInt("request_limit"),
                    "HELD".equals(quota) || "RESERVED".equals(quota) ? 1 : 0, "USED".equals(quota) ? 1 : 0,
                    rs.getString("reason"),rs.getObject("http_status",Integer.class),rs.getObject("total_tokens",Long.class),
                    instant(rs.getBigDecimal("created_epoch")),instant(rs.getBigDecimal("updated_epoch")),
                    TaskProgress.decode(rs.getString("summary")));
        }, id.toString(), kind(owner), identity(owner)).stream().findFirst();
    }
}
