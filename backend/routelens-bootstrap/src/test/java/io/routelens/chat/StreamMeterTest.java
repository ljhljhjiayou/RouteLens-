package io.routelens.chat;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StreamMeterTest {
    long ms;
    StreamMeter meter = new StreamMeter(() -> ms*1_000_000, ignored -> {});
    void read(int t) { ms=t; meter.readBatch(); }

    @Test void timing() {
        meter.start();
        read(100);
        meter.text(" \t\u200b\u00a0");
        read(800);
        meter.text("A😀");
        meter.text("文");
        assertNull(meter.snapshot("OK").charactersPerSecond());
        read(1300);
        meter.text("12345");
        read(1600);
        assertNull(meter.snapshot("OK").estimatedTokensPerSecond());
        meter.completion=13L;
        assertNull(meter.snapshot("OK").estimatedTokensPerSecond());
        meter.reasoning=0L;
        var m=meter.snapshot("OK");
        assertEquals(100000000L,m.firstByteNs());
        assertEquals(800000000L,m.firstTextNs());
        assertEquals(1300000000L,m.lastTextNs());
        assertEquals(1600000000L,m.endNs());
        assertEquals(3,m.firstCharacters());
        assertEquals(10,m.charactersPerSecond());
        assertEquals(10,m.estimatedTokensPerSecond());
        meter.nonText=true;
        assertNull(meter.snapshot("OK").estimatedTokensPerSecond());
        meter.nonText=false;
        meter.conflict=true;
        assertNull(meter.snapshot("OK").estimatedTokensPerSecond());
        assertNull(meter.snapshot("TIMEOUT").charactersPerSecond());
    }

    @Test void sameTime() {
        read(1); meter.text("X");
        read(1); meter.text("Y");
        assertEquals("ZERO_INTERVAL",meter.snapshot("OK").characterReason());
    }
}
