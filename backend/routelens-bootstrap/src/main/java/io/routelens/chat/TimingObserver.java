package io.routelens.chat;

final class TimingObserver implements ProtocolObserver<TimingObserver.Timing> {
    record Timing(Long firstByte, Long first, Long last, int count, int initial, int batches) {}
    private Long firstByte, first, last;
    private int firstBatch, lastBatch, count, initial, batches;

    @Override public void observe(ProtocolEvent event) {
        if (event instanceof ProtocolEvent.FirstByte b) firstByte = b.elapsedNs();
        if (event instanceof ProtocolEvent.VisibleText text) {
            if (first == null) {
                first = text.elapsedNs();
                firstBatch = text.batch();
            }
            if (lastBatch != text.batch()) batches++;
            lastBatch = text.batch();
            last = text.elapsedNs();
            count += text.characters();
            if (firstBatch == lastBatch) initial += text.characters();
        }
    }

    @Override public Timing snapshot() {
        return new Timing(firstByte,first,last,count,initial,batches);
    }
}
