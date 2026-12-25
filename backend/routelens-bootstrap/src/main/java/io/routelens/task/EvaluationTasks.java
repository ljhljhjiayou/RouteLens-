package io.routelens.task;

import io.routelens.chat.ChatAccess;
import io.routelens.chat.ChatRequest;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.TimeUnit;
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
    final TaskCapacity capacity;
    final BudgetBook budgets;
    final Set<String> running = ConcurrentHashMap.newKeySet();
    private final ReentrantLock[] stripes = new ReentrantLock[64];
    private volatile Runnable wake = () -> {};

    EvaluationTasks(DataSource data, ChatAccess chat, LongSupplier clock) {
        this(data,chat,clock,null);
    }

    EvaluationTasks(DataSource data, ChatAccess chat, LongSupplier clock,LongSupplier databaseMicros) {
        this.chat = chat;
        this.clock = clock;
        Arrays.setAll(stripes,i -> new ReentrantLock());
        capacity = new TaskCapacity(clock,Math.max(1,chat.budgetNanos()));
        db = new JdbcTemplate(data);
        tx = new TransactionTemplate(new JdbcTransactionManager(data));
        tx.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
        tx.setTimeout(8);
        budgets=new BudgetBook(db,tx,clock,Math.max(1,chat.budgetNanos()),capacity,databaseMicros);
        progress = new TaskProgress(db,tx);
    }

    void onCommit(Runnable wake) { this.wake = wake; }

    public UUID submit(TaskPlan plan, char[] secret) {
        return submit(plan,secret,null);
    }

    UUID submit(TaskPlan plan,char[] secret,BudgetBook.Position position) {
        try {
            Objects.requireNonNull(plan, "plan");
            String digest = position==null ? plan.digest() : position.digest(plan);
            var lock = stripe(plan.owner(),plan.key());
            try {
                if (!lock.tryLock(2,TimeUnit.SECONDS)) throw new IllegalStateException("Admission busy");
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Admission interrupted");
            }
            try {
                if (!capacity.open()) throw new IllegalStateException("Closing");
                var prior = lookup(plan.owner(),plan.key());
                if (prior != null) return match(prior,digest);
                var window=position==null ? null : budgets.check(plan,position);
                UUID id = UUID.randomUUID();
                if (plan.limit()==1) ChatRequest.validateKey(secret);
                var slot = plan.limit()==1 ? capacity.reserve(id.toString(),plan,window) : null;
                try {
                    tx.executeWithoutResult(status -> {
                        if (slot != null) TransactionSynchronizationManager.registerSynchronization(
                                new TransactionSynchronization() {
                            @Override public void afterCompletion(int result) {
                                if (result == STATUS_ROLLED_BACK) release(slot);
                                else if (result == STATUS_COMMITTED) capacity.commit(slot);
                                else slot.uncertain = true;
                            }
                        });
                        insert(plan,id.toString(),digest,secret,slot,position);
                    });
                } catch (RuntimeException failure) {
                    if (slot != null && slot.context == null) release(slot);
                    var winner = lookup(plan.owner(),plan.key());
                    if (winner != null) return match(winner,digest);
                    throw failure;
                }
                if (slot != null) signal();
                return id;
            } finally { lock.unlock(); }
        } finally {
            if (secret != null) Arrays.fill(secret, '\0');
        }
    }

    private ReentrantLock stripe(String owner,UUID key) {
        return stripes[Math.floorMod(Objects.hash(owner,key),stripes.length)];
    }

    // 同一意图在分段锁内核查。提交未知时用唯一键锁定读，不能用普通查询未命中推定回滚。
    private Existing lookup(String owner,UUID key) {
        for (var slot : capacity.all()) {
            if (slot.uncertain && slot.owner.equals(owner) && slot.key.equals(key)) {
                var row = tx.execute(s -> find(owner,key,true));
                if (row != null && row.task.toString().equals(slot.id)) capacity.commit(slot);
                else release(slot);
                return row;
            }
        }
        return find(owner,key,false);
    }

    private Existing find(String owner,UUID key,boolean lock) {
        return db.query("""
                SELECT task_id,plan_digest FROM evaluation_task
                WHERE owner_kind=? AND owner_id=? AND idempotency_key=?
                """ + (lock ? " FOR UPDATE" : ""), rs -> rs.next()
                ? new Existing(UUID.fromString(rs.getString(1)),rs.getString(2)) : null,
                kind(owner), identity(owner), key.toString());
    }

    private static UUID match(Existing existing, String digest) {
        if (!existing.digest.equals(digest)) throw new IllegalArgumentException("IDEMPOTENCY_CONFLICT");
        return existing.task;
    }

    private void insert(TaskPlan p, String id, String digest, char[] secret, TaskCapacity.Slot slot,BudgetBook.Position position) {
        db.update("""
                INSERT INTO evaluation_task
                (task_id,owner_kind,owner_id,idempotency_key,plan_digest,plan_version,request_limit,state)
                VALUES (?,?,?,?,?,?,?,?)
                """, id, kind(p.owner()), identity(p.owner()), p.key().toString(), digest, p.version(),
                p.limit(), p.limit() == 0 ? "LIMIT_REACHED" : "QUEUED");
        if (position!=null) budgets.bind(id,position);
        if (p.stream()) progress.accepted(id,p.limit()==0,p.protocol());
        if (p.limit() == 0) return;
        var req = p.request(id);
        long expires = clock.getAsLong() + Duration.ofMinutes(5).toNanos();
        var grant = chat.register(req.scope(), secret);
        slot.context = new Context(req, grant, expires);
        if (!capacity.open()) {
            cancel(slot);
            throw new IllegalStateException("Closing");
        }
        db.update("INSERT INTO evaluation_outbox(task_id,event_version,state) VALUES (?,1,'PENDING')", id);
    }

    Context context(String id) {
        var slot = capacity.get(id);
        return capacity.authorized(slot) ? slot.context : null;
    }

    private void signal() {
        try { wake.run(); }
        catch (RuntimeException ignored) { /* 已提交任务由周期扫描补调。 */ }
    }

    void release(TaskCapacity.Slot slot) {
        if (!capacity.release(slot)) return;
        cancel(slot);
        signal();
    }

    private void cancel(TaskCapacity.Slot slot) {
        var c = slot.context;
        if (c != null) chat.cancel(c.grant,c.request.scope());
    }

    public Optional<View> cancel(String owner, UUID task) {
        if (owner == null || !owner.matches("(user|guest):[a-zA-Z0-9_-]{1,128}")) return Optional.empty();
        String id=task.toString();
        try {
            tx.executeWithoutResult(s -> {
                // 与领取、发送意图和超时共用同一行，不能从本机名额推断未发送。
                var states=db.queryForList("""
                        SELECT state FROM evaluation_task WHERE task_id=? AND owner_kind=? AND owner_id=? FOR UPDATE
                        """,String.class,id,kind(owner),identity(owner));
                if (states.isEmpty() || !Set.of("QUEUED","CLAIMED").contains(states.getFirst())) return;
                String state=states.getFirst();
                if (db.update("UPDATE evaluation_task SET state='CANCELLED' WHERE task_id=? AND state=?",id,state)!=1)
                    throw new IllegalStateException("Cancellation lost ownership");
                if ("CLAIMED".equals(state) && db.update("""
                        UPDATE evaluation_attempt SET phase='FINISHED',finished_at=NOW(6),quota='RELEASED',
                          outcome='UNSENT',reason='CANCELLED'
                        WHERE task_id=? AND phase='CLAIMED' AND quota='RESERVED'
                        """,id)!=1) throw new IllegalStateException("Invalid reservation");
                budgets.finish(id,"RELEASED",null,null);
                closeEvent(id);
                progress.save(id,io.routelens.chat.Measurement.missing("CANCELLED"),true);
            });
        } catch (RuntimeException uncertain) {
            // 回执丢失时只信任已提交的取消结果，不能撤销可能已在途的授权。
            if (query(owner,task).filter(v -> "CANCELLED".equals(v.state())).isEmpty()) throw uncertain;
        }
        var result=query(owner,task);
        if (result.isPresent() && "CANCELLED".equals(result.get().state())) release(capacity.get(id));
        return result;
    }

    void closeEvent(String id) {
        db.update("UPDATE evaluation_outbox SET state='CLOSED',lease_token=NULL WHERE task_id=? AND event_version=1",id);
    }

    void sweep() {
        // 清理取消提交后未归还的名额。范围仅限当前实例的有限名额。
        var ids=capacity.committedIds();
        if (!ids.isEmpty()) {
            var cancelled=db.queryForList("SELECT task_id FROM evaluation_task WHERE state='CANCELLED' AND task_id IN ("
                    +String.join(",",Collections.nCopies(ids.size(),"?"))+")",String.class,ids.toArray());
            for (String id:cancelled) release(capacity.get(id));
        }
        for (var slot : capacity.all()) {
            if (slot.uncertain) {
                var lock = stripe(slot.owner,slot.key);
                if (!lock.tryLock()) continue;
                try { lookup(slot.owner,slot.key); } finally { lock.unlock(); }
            }
            if (slot.context != null && clock.getAsLong()-slot.context.expires >= 0) cancel(slot);
        }
        budgets.refresh();
        capacity.promote();
    }

    void clear() {
        for (var slot : capacity.all()) {
            if (running.contains(slot.id)) cancel(slot);
            else release(slot);
        }
    }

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
                SELECT state,request_limit,quota,
                       COALESCE(blocked_reason,reason,CASE WHEN state='CANCELLED' THEN 'CANCELLED'
                            WHEN state='FAILED_UNSENT' AND quota IS NULL
                            THEN 'DISPATCH_TIMEOUT' END) AS reason,http_status,total_tokens,
                       UNIX_TIMESTAMP(created_at) AS created_epoch,UNIX_TIMESTAMP(updated_at) AS updated_epoch,summary
                FROM evaluation_task LEFT JOIN evaluation_attempt USING(task_id)
                LEFT JOIN evaluation_budget_task USING(task_id)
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
