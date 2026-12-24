package io.routelens.chat;

import java.util.*;
import org.junit.jupiter.api.Test;
import static io.routelens.chat.ProtocolEvent.*;
import static org.junit.jupiter.api.Assertions.*;

class ObservationSessionTest {
    static final ChatResult OK = new ChatResult(ChatResult.State.RECEIVED,ChatResult.Reason.OK,200,null);
    static final Usage VALID = new Usage(2L,13L,15L,0L,false,false);
    long ms;
    final List<Measurement> progress = new ArrayList<>();

    static class Recorder implements ProtocolObserver<Integer> {
        final List<ProtocolEvent> events = new ArrayList<>();
        public void observe(ProtocolEvent event) { events.add(event); }
        public Integer snapshot() { return events.size(); }
    }

    ObservationSession session(boolean reversed, ProtocolObserver<?>... extras) {
        var s = new ObservationSession(() -> ms*1_000_000,progress::add,
                new TimingObserver(),new UsageObserver(),reversed,extras);
        ms = 0;
        s.start();
        return s;
    }

    void batch(ObservationSession s,int time) {
        ms = time;
        s.readBatch();
        ms += 50; // processing time must not shift the recorded arrival
    }

    Measurement sample(ObservationSession s, Kind kind, Usage usage) {
        batch(s,100);
        s.text(StreamResponse.visibleCharacters(" \t\u200b\u00a0"));
        if (kind != null) s.nonText(kind);
        batch(s,800);
        s.text(StreamResponse.visibleCharacters("A😀"));
        s.text(1);
        batch(s,1300);
        s.text(5);
        s.finishObserved();
        batch(s,1600);
        if (usage != null) s.usage(usage);
        return s.finish(OK);
    }

    @Test void orderingAndFreeze() {
        var a = new Recorder();
        var b = new Recorder();
        var s = session(false,a,b);
        var m = sample(s,null,VALID);
        assertEquals(100000000L,m.firstByteNs());
        assertEquals(800000000L,m.firstTextNs());
        assertEquals(1300000000L,m.lastTextNs());
        assertEquals(1600000000L,m.endNs());
        assertEquals(3,m.firstCharacters());
        assertEquals(10,m.charactersPerSecond());
        assertEquals(10,m.estimatedTokensPerSecond());
        s.start();
        s.readBatch();
        s.text(100);
        s.usage(Usage.MISSING);
        assertSame(m,s.finish(OK));
        assertEquals(2,progress.size());
        assertEquals(List.of(new Started(),new FirstByte(1,100000000L),
                new VisibleText(2,800000000L,2),new VisibleText(2,800000000L,1),
                new VisibleText(3,1300000000L,5),new FinishObserved(),VALID,
                new Terminal(OK.state(),OK.reason(),1600000000L)),a.events);
        assertEquals(a.events,b.events);
        assertEquals(m,sample(session(false),null,VALID));
        var reversed = new Recorder();
        assertEquals(m,sample(session(true,reversed),null,VALID));
        assertEquals(a.events,reversed.events);
    }

    @Test void estimationRequiresEvidence() {
        for (var kind : Kind.values()) {
            var m = sample(session(false),kind,VALID);
            assertEquals(10,m.charactersPerSecond());
            assertNull(m.estimatedTokensPerSecond());
            assertTrue(m.nonText());
        }
        assertEquals("NO_USAGE",sample(session(false),null,null).tokenReason());
        assertEquals("NON_TEXT_OR_UNKNOWN",sample(session(false),null,
                new Usage(null,13L,null,null,false,false)).tokenReason());
        var s = session(false);
        batch(s,1); s.text(1);
        batch(s,1); s.text(1);
        assertEquals("ZERO_INTERVAL",s.finish(OK).characterReason());
    }

    @Test void interleavedAttempts() {
        var a = session(false);
        var b = session(false);
        batch(a,100); a.text(1);
        batch(b,200); b.text(2);
        batch(a,300); a.text(3); a.usage(VALID);
        batch(b,400); b.text(4); b.usage(VALID);
        a.usage(VALID);
        var x = a.finish(OK);
        var y = b.finish(OK);
        assertEquals("CONFLICT",x.tokenReason());
        assertNull(x.estimatedTokensPerSecond());
        assertEquals(32.5,y.estimatedTokensPerSecond());
        assertEquals(4,x.characters());
        assertEquals(6,y.characters());
        assertEquals(100000000L,x.firstTextNs());
        assertEquals(200000000L,y.firstTextNs());
    }

    @Test void failedFinalTimingKeepsOnlyConfirmedMilestones() {
        var time = new ProtocolObserver<TimingObserver.Timing>() {
            final TimingObserver delegate = new TimingObserver();
            boolean done;
            public void observe(ProtocolEvent event) {
                delegate.observe(event);
                done = event instanceof Terminal;
            }
            public TimingObserver.Timing snapshot() {
                if (done) throw new IllegalStateException();
                return delegate.snapshot();
            }
        };
        var s = new ObservationSession(() -> ms*1_000_000,progress::add,time,new UsageObserver(),false);
        s.start();
        var m = sample(s,null,VALID);
        assertEquals(2,progress.size());
        assertEquals(100000000L,m.firstByteNs());
        assertEquals(800000000L,m.firstTextNs());
        assertNull(m.lastTextNs());
        assertNull(m.charactersPerSecond());
        assertNull(m.estimatedTokensPerSecond());
        assertEquals("OBSERVER_ERROR",m.characterReason());
        assertEquals(13L,m.completionTokens());
    }

    @Test void eventsHaveNoRawFields() {
        for (var type : ProtocolEvent.class.getPermittedSubclasses()) {
            assertTrue(type.isRecord());
            for (var field : type.getRecordComponents()) {
                var t = field.getType();
                assertTrue(t.isPrimitive() || t.isEnum() || t == Long.class);
            }
        }
    }
}
