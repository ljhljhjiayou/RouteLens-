package io.routelens.chat;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import static io.routelens.chat.ProtocolEvent.*;

/** Single reader, one session per attempt. No event history is retained. */
final class ObservationSession {
    private static final String ERROR = "OBSERVER_ERROR";
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ObservationSession.class);

    private static final class Slot<T> {
        private final String kind;
        private final ProtocolObserver<T> observer;
        private boolean failed;

        Slot(String kind, ProtocolObserver<T> observer) {
            this.kind = kind;
            this.observer = observer;
        }

        void deliver(ProtocolEvent event) {
            if (failed) return;
            try { observer.observe(event); }
            catch (RuntimeException ignored) { disable("event"); }
        }

        T snapshot() {
            if (failed) return null;
            try { return Objects.requireNonNull(observer.snapshot()); }
            catch (RuntimeException ignored) { disable("snapshot"); return null; }
        }

        private void disable(String phase) {
            failed = true;
            LOG.warn("observation unavailable kind={} phase={}",kind,phase);
        }
    }

    private final LongSupplier clock;
    private final Consumer<Measurement> progress;
    private final Slot<TimingObserver.Timing> timing;
    private final Slot<UsageObserver.Flags> flags;
    private final List<Slot<?>> slots = new ArrayList<>();
    private Usage usage = Usage.MISSING;
    private Measurement.Evidence evidence;
    void evidence(Measurement.Evidence value) { if (result == null) evidence = value; }
    private long start, arrival;
    private int batch;
    private boolean started, textSeen;
    private Measurement confirmed, result;

    ObservationSession(LongSupplier clock, Consumer<Measurement> progress) {
        this(clock,progress,new TimingObserver(),new UsageObserver(),false);
    }

    ObservationSession(LongSupplier clock, Consumer<Measurement> progress,
                       ProtocolObserver<TimingObserver.Timing> times, ProtocolObserver<UsageObserver.Flags> usage,
                       boolean usageFirst, ProtocolObserver<?>... extra) {
        this.clock = clock;
        this.progress = progress;
        timing = new Slot<>("timing",times);
        flags = new Slot<>("usage",usage);
        slots.add(usageFirst ? flags : timing);
        slots.add(usageFirst ? timing : flags);
        for (var observer : extra) slots.add(new Slot<>("extra",observer));
    }

    void start() {
        if (started || result != null) return;
        started = true;
        start = clock.getAsLong();
        emit(new Started());
    }

    void readBatch() {
        if (!started || result != null) return;
        arrival = clock.getAsLong() - start;
        if (++batch == 1) emit(new FirstByte(batch,arrival));
    }

    void text(int characters) {
        if (characters > 0) emit(new VisibleText(batch,arrival,characters));
    }

    void nonText(Kind kind) { emit(new NonText(kind)); }
    void finishObserved() { emit(new FinishObserved()); }
    private ChatResult.Declared declared=ChatResult.Declared.NONE;
    void declare(Long input,Long output) { declared=new ChatResult.Declared(input,output); }
    ChatResult.Declared declared() { return declared; }

    void usage(Usage value) { emit(value); }
    Usage declaration() { return usage; }

    private void emit(ProtocolEvent event) {
        if (!started || result != null) return;
        if (event instanceof Usage value) usage = value;
        for (var slot : slots) slot.deliver(event);
        if (event instanceof FirstByte || event instanceof VisibleText && !textSeen) {
            if (event instanceof VisibleText) textSeen = true;
            var pending = summarize("PENDING",null);
            if (!timing.failed) {
                confirmed = pending;
                progress.accept(pending);
            }
        }
    }

    Measurement finish(ChatResult outcome) {
        if (result != null) return result;
        if (!started) return result = Measurement.missing(outcome.reason().name()).withEvidence(evidence);
        long end = outcome.reason() == ChatResult.Reason.OK ? arrival : clock.getAsLong() - start;
        emit(new Terminal(outcome.state(),outcome.reason(),end));
        return result = summarize(outcome.reason().name(),end);
    }

    private Measurement summarize(String state, Long end) {
        var t = timing.snapshot();
        var f = flags.snapshot();
        // Only previously confirmed milestones survive a timing failure.
        if (t == null) t = new TimingObserver.Timing(confirmed == null ? null : confirmed.firstByteNs(),
                confirmed == null ? null : confirmed.firstTextNs(),null,0,0,0);
        boolean conflict = f != null && f.conflict();
        boolean nonText = f != null && f.nonText();
        Long completion = usage.completion(), reasoning = usage.reasoning();
        String reason = timing.failed ? ERROR : !state.equals("OK") ? state
                : t.first() == null ? "NO_TEXT" : t.batches() < 2 ? "SINGLE_BATCH"
                : t.last().equals(t.first()) ? "ZERO_INTERVAL" : null;
        String tokenReason = flags.failed ? ERROR : reason != null ? reason : conflict ? "CONFLICT"
                : completion == null || completion <= 0 ? "NO_USAGE"
                : nonText || reasoning == null || reasoning != 0 ? "NON_TEXT_OR_UNKNOWN" : null;
        return new Measurement(1,t.firstByte(),t.first(),t.last(),end,t.count(),t.initial(),t.batches(),
                reason == null ? (t.count()-t.initial())*1e9/(t.last()-t.first()) : null,reason,
                completion,reasoning,nonText,conflict,
                tokenReason == null ? completion*1e9/t.last() : null,tokenReason,
                completion == null ? null : "UPSTREAM_COMPLETION_END_TO_LAST_TEXT").withEvidence(evidence);
    }
}
