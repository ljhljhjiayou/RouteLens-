package io.routelens.task;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import io.routelens.chat.ChatResult;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.function.LongSupplier;
import static io.routelens.task.BudgetLedger.*;
import static io.routelens.task.TaskPlan.fingerprint;

/** 可信内部入口。涉及任务时由调用方先锁任务行，再锁预算行。 */
final class BudgetBook {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final LongSupplier clock;
    private final long callNanos;
    private final LongSupplier databaseMicros;
    private final TaskCapacity capacity;
    private static final ObjectMapper JSON=com.fasterxml.jackson.databind.json.JsonMapper.builder()
            .enable(JsonWriteFeature.WRITE_NUMBERS_AS_STRINGS)
            .enable(com.fasterxml.jackson.core.StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();

    BudgetBook(JdbcTemplate db,TransactionTemplate tx,LongSupplier clock,long callNanos,TaskCapacity capacity,LongSupplier databaseMicros) {
        this.capacity=capacity;
        this.databaseMicros=databaseMicros;
        this.db=db;
        this.tx=tx;
        this.clock=clock;
        this.callNanos=callNanos;
    }

    private static String json(Object value) {
        try { return JSON.writeValueAsString(value); }
        catch (java.io.IOException e) { throw new IllegalStateException("Invalid budget data"); }
    }
    private static <T> T read(String value,Class<T> type) {
        if (value==null) return null;
        try { return JSON.readValue(value,type); }
        catch (java.io.IOException e) { throw new IllegalStateException("Invalid budget data"); }
    }

    record Position(UUID budget,int group,String side,int slot,UUID previous) {
        Position {
            Objects.requireNonNull(budget);
            if (!Set.of("a","b").contains(side)) throw new IllegalArgumentException("side");
        }
        String digest(TaskPlan plan) { return fingerprint(plan.digest(),json(this)); }
    }
    record Window(UUID id,int parallel,long deadline) {}
    private record Account(UUID id,Cell[] cells,long created,long cutoff,BudgetLedger ledger) {
        Cell cell(int group,String side) {
            return Arrays.stream(cells).filter(c->c.group()==group && c.side().equals(side)).findFirst()
                    .orElseThrow(()->new IllegalArgumentException("position"));
        }
        int slots() { return Arrays.stream(cells).mapToInt(Cell::count).sum(); }
    }
    private long now() {
        if (databaseMicros!=null) return databaseMicros.getAsLong();
        return db.queryForObject("SELECT CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(6))*1000000 AS SIGNED)",Long.class);
    }
    private long deadline(long cutoff) {
        long start=clock.getAsLong();
        return start+java.util.concurrent.TimeUnit.MICROSECONDS.toNanos(cutoff-now());
    }
    private Account get(UUID id,String owner,boolean lock) {
        String sql="SELECT * FROM evaluation_budget WHERE budget_id=?"+(owner==null?"":" AND owner=?")+(lock?" FOR UPDATE":"");
        return db.query(sql,(r,i)->new Account(id,read(r.getString("cells"),Cell[].class),
                r.getLong("created_us"),r.getLong("deadline_us"),read(r.getString("ledger"),BudgetLedger.class)),
                owner==null ? new Object[]{id.toString()} : new Object[]{id.toString(),owner})
                .stream().findFirst().orElseThrow(()->new IllegalArgumentException("budget unavailable"));
    }
    UUID create(String owner,UUID key,JsonNode body) {
        var preview=PlanPreview.preview(body,Instant.EPOCH);
        if (preview.check()==null) throw new IllegalArgumentException("planVersion");
        var cells=new ArrayList<Cell>();
        for (var group:preview.groups()) for (var item:group.items()) {
            var plan=new TaskPlan(owner,key,body.path(item.side()).path("root").textValue(),item.model(),
                    preview.prompt(),preview.promptVersion(),1,true,item.protocol());
            cells.add(new Cell(group.group(),item.side(),item.requests(),item.protocol(),plan.digest(),item.input(),item.output(),
                    item.quote(),item.range().missing()));
        }
        var limits=preview.check().limits();
        String digest=fingerprint(json(cells),body.at("/depth/mode").asText(),json(limits));
        return tx.execute(s->{
            long created=now();
            db.update("""
                    INSERT INTO evaluation_budget(budget_id,owner,creation_key,fingerprint,cells,created_us,deadline_us,parallelism,ledger)
                    VALUES(?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE budget_id=budget_id
                    """,UUID.randomUUID().toString(),owner,key.toString(),digest,json(cells),created,
                    created+limits.durationSeconds()*1_000_000L,limits.concurrency(),json(new BudgetLedger(limits)));
            return db.queryForObject("SELECT budget_id,fingerprint FROM evaluation_budget WHERE owner=? AND creation_key=? FOR UPDATE",
                    (r,i)->{
                        if (!digest.equals(r.getString(2))) throw new IllegalArgumentException("IDEMPOTENCY_CONFLICT");
                        return UUID.fromString(r.getString(1));
                    },owner,key.toString());
        });
    }

    Window check(TaskPlan plan,Position p) {
        Account a=get(p.budget,plan.owner(),false);
        Cell cell=a.cell(p.group,p.side);
        if (p.slot<1 || p.slot>cell.count() || !cell.digest().equals(plan.digest())) throw new IllegalArgumentException("position");
        if (!cell.missing().isEmpty()) throw new IllegalArgumentException(p.group+"."+p.side+" "+cell.missing());
        return new Window(a.id,a.ledger.limits().concurrency(),deadline(a.cutoff));
    }

    void bind(String id,Position p) {
        if (p.previous!=null) {
            var state=db.queryForList("SELECT state FROM evaluation_task WHERE task_id=? FOR UPDATE",String.class,p.previous.toString());
            if (!state.equals(List.of("BUDGET_BLOCKED"))) throw new IllegalArgumentException("not resumable");
        }
        db.queryForList("SELECT budget_id FROM evaluation_budget WHERE budget_id=? FOR UPDATE",p.budget.toString());
        if (p.previous!=null && db.update("""
                UPDATE evaluation_budget_task SET current_flag=NULL WHERE task_id=? AND budget_id=? AND group_no=?
                AND side=? AND slot_no=? AND current_flag=1 AND stage='BLOCKED'
                """,p.previous.toString(),p.budget.toString(),p.group,p.side,p.slot)!=1)
            throw new IllegalArgumentException("not resumable");
        try {
            db.update("INSERT INTO evaluation_budget_task(task_id,budget_id,group_no,side,slot_no,current_flag) VALUES(?,?,?,?,?,1)",
                    id,p.budget.toString(),p.group,p.side,p.slot);
        } catch (org.springframework.dao.DuplicateKeyException conflict) { throw new IllegalArgumentException("position occupied"); }
    }

    record Entry(String task,int group,String side,int slot,boolean current,String stage,String reason,
                 Map<String,BigDecimal> reservation,Map<String,BigDecimal> settled,String inputSource,String outputSource) {}
    record Snapshot(long createdUs,long deadlineUs,BudgetLedger ledger,Map<String,Balance> balances,
                    List<Entry> entries,long unsettled,List<Cell> cells) {}

    Snapshot snapshot(String owner,UUID id) {
        Objects.requireNonNull(owner);
        var readTx=new TransactionTemplate(tx.getTransactionManager());
        readTx.setIsolationLevel(TransactionTemplate.ISOLATION_REPEATABLE_READ);
        readTx.setReadOnly(true);
        return readTx.execute(s->{
            var a=get(id,owner,false);
            var entries=db.query("SELECT * FROM evaluation_budget_task WHERE budget_id=? ORDER BY group_no,side,slot_no,task_id",
                    (r,i)->new Entry(r.getString("task_id"),r.getInt("group_no"),r.getString("side"),r.getInt("slot_no"),
                            r.getBoolean("current_flag"),r.getString("stage"),r.getString("blocked_reason"),
                            amounts(r.getString("reservation")),amounts(r.getString("settled")),
                            r.getString("input_source"),r.getString("output_source")),id.toString());
            return new Snapshot(a.created,a.cutoff,a.ledger,a.ledger.balances(),entries,
                    entries.stream().filter(e->e.stage.equals("RESERVED")).count(),List.of(a.cells));
        });
    }
    private static Map<String,BigDecimal> amounts(String value) {
        if (value==null) return Map.of();
        try { return JSON.readValue(value,new com.fasterxml.jackson.core.type.TypeReference<Map<String,BigDecimal>>(){}); }
        catch (java.io.IOException e) { throw new IllegalStateException("Invalid amounts"); }
    }

    record Receipt(Limits limits,long originalUs,long deadlineUs,boolean enoughTime) {}
    record Addition(Receipt receipt,Snapshot current) {}
    Receipt trial(String owner,UUID id,Map<String,BigDecimal> changes) {
        return increase(get(id,Objects.requireNonNull(owner),false),changes);
    }

    private Receipt increase(Account a,Map<String,BigDecimal> changes) {
        if (changes.isEmpty()) throw new IllegalArgumentException("empty addition");
        var old=a.ledger.limits();
        var amounts=new TreeMap<>(old.amounts());
        for (var e:changes.entrySet()) {
            String key=e.getKey();
            var value=e.getValue();
            if (value.signum()<=0 || value.scale()>14 || value.scale() < -24 || value.precision()>38)
                throw new IllegalArgumentException("increment");
            if (amounts.containsKey(key)) {
                var next=new BigDecimal(amounts.get(key)).add(value);
                if (next.compareTo(BigDecimal.TEN.pow(24))>=0) throw new IllegalArgumentException("overflow");
                amounts.put(key,next.toPlainString());
            } else if (!Set.of("requests","input","output","durationSeconds","concurrency").contains(key))
                throw new IllegalArgumentException("unknown limit");
        }
        var next=new Limits(Math.addExact(old.requests(),changes.getOrDefault("requests",BigDecimal.ZERO).intValueExact()),
                Math.addExact(old.input(),changes.getOrDefault("input",BigDecimal.ZERO).longValueExact()),
                Math.addExact(old.output(),changes.getOrDefault("output",BigDecimal.ZERO).longValueExact()),
                Math.addExact(old.durationSeconds(),changes.getOrDefault("durationSeconds",BigDecimal.ZERO).longValueExact()),
                Math.addExact(old.concurrency(),changes.getOrDefault("concurrency",BigDecimal.ZERO).intValueExact()),amounts);
        if (next.requests()>a.slots() || next.input()>Limits.MAX_TOKENS || next.output()>Limits.MAX_TOKENS ||
                next.durationSeconds()>Limits.MAX_SECONDS || next.concurrency()>2) throw new IllegalArgumentException("overflow");
        long cutoff=a.created+next.durationSeconds()*1_000_000L;
        return new Receipt(next,a.cutoff,cutoff,deadline(cutoff)-clock.getAsLong()>=callNanos);
    }

    Addition add(String owner,UUID id,UUID key,Map<String,BigDecimal> changes) {
        var delta=Map.copyOf(changes);
        String digest=fingerprint(json(delta));
        Receipt receipt=tx.execute(s->{
            var a=get(id,Objects.requireNonNull(owner),true);
            var prior=db.query("SELECT fingerprint,receipt FROM evaluation_budget_addition WHERE budget_id=? AND addition_key=? FOR UPDATE",
                    (r,i)->{
                        if (!digest.equals(r.getString(1))) throw new IllegalArgumentException("IDEMPOTENCY_CONFLICT");
                        return read(r.getString(2),Receipt.class);
                    },id.toString(),key.toString());
            if (!prior.isEmpty()) return prior.getFirst();
            var result=increase(a,delta);
            var old=a.ledger;
            db.update("UPDATE evaluation_budget SET deadline_us=?,parallelism=?,ledger=? WHERE budget_id=?",
                    result.deadlineUs,result.limits.concurrency(),json(new BudgetLedger(result.limits,old.reserved(),old.used(),old.frozen())),id.toString());
            db.update("INSERT INTO evaluation_budget_addition(budget_id,addition_key,fingerprint,receipt) VALUES(?,?,?,?)",
                    id.toString(),key.toString(),digest,json(result));
            return result;
        });
        capacity.refresh(new Window(id,receipt.limits.concurrency(),deadline(receipt.deadlineUs)));
        return new Addition(receipt,snapshot(owner,id));
    }

    void refresh() {
        var ids=capacity.all().stream().map(slot->slot.window).filter(Objects::nonNull)
                .map(w->w.id.toString()).distinct().toList();
        if (ids.isEmpty()) return;
        long start=clock.getAsLong();
        var windows=db.query("""
                SELECT budget_id,parallelism,deadline_us-CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(6))*1000000 AS SIGNED)
                FROM evaluation_budget WHERE budget_id IN (
                """+String.join(",",Collections.nCopies(ids.size(),"?"))+")",
                (r,i)->new Window(UUID.fromString(r.getString(1)),r.getInt(2),
                        start+java.util.concurrent.TimeUnit.MICROSECONDS.toNanos(r.getLong(3))),ids.toArray());
        windows.forEach(capacity::refresh);
    }

    private record Binding(Account account,Cell cell,String stage,Map<String,BigDecimal> reservation) {}
    private Binding lock(String task) {
        return db.query("SELECT * FROM evaluation_budget_task WHERE task_id=? FOR UPDATE",r->{
            if (!r.next()) return null;
            var a=get(UUID.fromString(r.getString("budget_id")),null,true);
            return new Binding(a,a.cell(r.getInt("group_no"),r.getString("side")),r.getString("stage"),amounts(r.getString("reservation")));
        },task);
    }
    private void save(Account a) {
        db.update("UPDATE evaluation_budget SET ledger=? WHERE budget_id=?",json(a.ledger),a.id.toString());
    }

    // 调用方仍持有任务行锁。只有已绑定任务需要预算判定。
    String reserve(String task,TaskCapacity.Slot slot) {
        if (slot.window==null) return null;
        Binding b=Objects.requireNonNull(lock(task));
        if (!"QUEUED".equals(b.stage)) throw new IllegalStateException("reservation state");
        var a=b.account;
        long end=deadline(a.cutoff);
        String reason=capacity.originalFailure(slot);
        if (reason!=null) return reason;
        if (end-clock.getAsLong()<callNanos) return "durationSeconds";
        var cost=b.cell.cost(b.cell.input(),b.cell.output());
        String shortage=a.ledger.shortage(cost);
        if (shortage!=null) return shortage;
        merge(a.ledger.reserved(),cost);
        save(a);
        db.update("UPDATE evaluation_budget_task SET stage='RESERVED',reservation=? WHERE task_id=?",json(cost),task);
        return null;
    }

    record Gate(String denial,LongSupplier remaining) {}
    Gate gate(String task) {
        Binding b=Objects.requireNonNull(lock(task));
        if (!"RESERVED".equals(b.stage)) throw new IllegalStateException("not reserved");
        long end=deadline(b.account.cutoff);
        LongSupplier remaining=()->end-clock.getAsLong();
        return new Gate(remaining.getAsLong()<callNanos ? "durationSeconds" : b.account.ledger.shortage(Map.of()),remaining);
    }

    boolean expired(String task) {
        var a=Objects.requireNonNull(lock(task)).account;
        var w=new Window(a.id,a.ledger.limits().concurrency(),deadline(a.cutoff));
        capacity.refresh(w);
        return w.deadline-clock.getAsLong()<callNanos;
    }

    void finish(String task,String quota,ChatResult result,String blocked) {
        Binding b=lock(task);
        if (b==null) return;
        if (!Set.of("QUEUED","RESERVED").contains(b.stage)) throw new IllegalStateException("already settled");
        var ledger=b.account.ledger;
        var settled=b.reservation;
        String input=null,output=null;
        if ("RESERVED".equals(b.stage)) ledger.release(b.reservation);
        switch (quota) {
            case "USED" -> {
                var usage=result.declared();
                input=usage.input()==null ? "ESTIMATE" : "DECLARED";
                output=usage.output()==null ? "ESTIMATE" : "DECLARED";
                settled=b.cell.cost(usage.input()==null ? b.cell.input() : usage.input(),
                        usage.output()==null ? b.cell.output() : usage.output());
                merge(ledger.used(),settled);
            }
            case "HELD" -> merge(ledger.frozen(),settled);
            case "RELEASED" -> settled=Map.of();
            default -> throw new IllegalStateException("quota");
        }
        save(b.account);
        db.update("""
                UPDATE evaluation_budget_task SET stage=?,blocked_reason=?,settled=?,input_source=?,output_source=? WHERE task_id=?
                """,blocked==null ? quota : "BLOCKED",blocked,json(settled),input,output,task);
    }
}
