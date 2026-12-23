package io.routelens.chat;

import java.util.function.Consumer;
import java.util.function.LongSupplier;

final class StreamMeter {
    private final LongSupplier clock;
    private final Consumer<Measurement> listener;
    private long start, arrival;
    private int batch, firstBatch, lastBatch, count, initial, batches;
    private Long firstByte, first, last;
    Long completion, reasoning;
    boolean nonText, conflict;

    StreamMeter(LongSupplier clock, Consumer<Measurement> listener) {
        this.clock = clock;
        this.listener = listener;
    }

    void start() { start = clock.getAsLong(); }

    void readBatch() {
        arrival = clock.getAsLong() - start;
        if (++batch == 1) {
            firstByte = arrival;
            listener.accept(snapshot("PENDING"));
        }
    }

    void text(String value) {
        int size = (int)value.codePoints().filter(c -> !Character.isSpaceChar(c)
                && !Character.isWhitespace(c) && !Character.isISOControl(c)
                && Character.getType(c) != Character.FORMAT).count();
        if (size == 0) return;
        boolean notify = first == null;
        if (notify) {
            first = arrival;
            firstBatch = batch;
        }
        if (batch != lastBatch) batches++;
        lastBatch = batch;
        last = arrival;
        count += size;
        if (batch == firstBatch) initial += size;
        if (notify) listener.accept(snapshot("PENDING"));
    }

    Measurement snapshot(String state) {
        boolean ok = state.equals("OK");
        String reason = !ok ? state : first == null ? "NO_TEXT" : batches < 2 ? "SINGLE_BATCH"
                : last.equals(first) ? "ZERO_INTERVAL" : null;
        String tokenReason = reason != null ? reason : conflict ? "CONFLICT"
                : completion == null || completion <= 0 ? "NO_USAGE"
                : nonText || reasoning == null || reasoning != 0 ? "NON_TEXT_OR_UNKNOWN" : null;
        Long end = null;
        if (!state.equals("PENDING")) end = ok ? arrival : clock.getAsLong() - start;
        return new Measurement(1,firstByte,first,last,end,count,initial,batches,
                reason == null ? (count-initial)*1e9/(last-first) : null,reason,
                completion,reasoning,nonText,conflict,
                tokenReason == null ? completion*1e9/last : null,tokenReason,
                completion == null ? null : "UPSTREAM_COMPLETION_END_TO_LAST_TEXT");
    }
}
