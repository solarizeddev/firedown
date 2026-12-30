package com.solarized.firedown.manager;

import static com.solarized.firedown.manager.ProgressGate.Decision.DROP;
import static com.solarized.firedown.manager.ProgressGate.Decision.PUBLISH;
import static com.solarized.firedown.manager.ProgressGate.Decision.PUBLISH_AND_CHECKPOINT;
import static com.solarized.firedown.manager.ProgressGate.Decision.PUBLISH_AND_MARK_LIVE;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicLong;

/** Every rule of a download's progress cadence (ProgressGate), on a fake clock. */
public class ProgressGateTest {

    private static final long INTERVAL = 1500, CHECKPOINT = 30_000;
    private final AtomicLong clock = new AtomicLong(1_000_000);
    private final ProgressGate gate = new ProgressGate(clock::get, INTERVAL, CHECKPOINT);

    private ProgressGate.Decision report(int percent) {
        return gate.onReport(percent, 100, false);
    }

    private void advance(long ms) {
        clock.addAndGet(ms);
    }

    @Test
    public void theFirstReportPublishes_thenOnePerInterval() {
        assertEquals(PUBLISH, report(1));
        advance(100);
        assertEquals(DROP, report(2));
        advance(1000);
        assertEquals(DROP, report(3));
        advance(401);
        assertEquals(PUBLISH, report(4));
    }

    @Test
    public void aThousandRawReportsInOneInterval_publishOnce() {
        int published = 0;
        for (int i = 0; i < 1000; i++) {
            if (report(i / 20) != DROP) published++;
            advance(1);   // a thousand reports in one second
        }
        assertEquals(1, published);
    }

    @Test
    public void theFirst100_passesAtOnce_once() {
        assertEquals(PUBLISH, report(50));
        advance(10);
        assertEquals(PUBLISH, report(100));   // inside the interval, forced
        advance(10);
        assertEquals(DROP, report(100));      // only once
    }

    @Test
    public void noTotal_marksLive_atOnce_once() {
        assertEquals(PUBLISH, report(0));
        advance(10);
        assertEquals(PUBLISH_AND_MARK_LIVE, gate.onReport(0, -1, false));
        advance(10);
        assertEquals(DROP, gate.onReport(0, -1, true));   // the row is live now: paced as usual
        advance(INTERVAL + 1);
        assertEquals(PUBLISH, gate.onReport(0, -1, true));
    }

    @Test
    public void aPublish_30sAfterTheLastWrite_checkpoints() {
        assertEquals(PUBLISH, report(1));             // the run's own state write was "now"
        advance(CHECKPOINT - 1);
        assertEquals(PUBLISH, report(2));
        advance(1);
        assertEquals(DROP, report(3));                // a dropped report never checkpoints
        advance(INTERVAL + 1);
        assertEquals(PUBLISH_AND_CHECKPOINT, report(4));
        advance(INTERVAL + 1);
        assertEquals(PUBLISH, report(5));             // the checkpoint restarted the wait
    }

    @Test
    public void aStateWrite_restartsTheCheckpointWait() {
        advance(CHECKPOINT - 5_000);
        gate.noteWrite();                             // e.g. the path resolved
        advance(10_000);
        assertEquals(PUBLISH, report(1));             // 10 s after the write, not 35 s after start
        advance(CHECKPOINT);
        assertEquals(PUBLISH_AND_CHECKPOINT, report(2));
    }

    @Test
    public void theLiveFlip_isAWrite_forTheCheckpoint() {
        advance(CHECKPOINT - 100);
        assertEquals(PUBLISH_AND_MARK_LIVE, gate.onReport(0, -1, false));
        advance(INTERVAL + 1);
        assertEquals(PUBLISH, gate.onReport(0, -1, true));   // not a checkpoint: the flip just wrote
    }

    @Test
    public void aPercentageOutsideTheRange_isClamped_neverTheFinishingSentinel() {
        // FFmpeg: media time over a declared duration shorter than the stream.
        assertEquals(99, ProgressGate.sanePercent(101));    // 101 = PROCESSING_PROGRESS; still running
        assertEquals(99, ProgressGate.sanePercent(250));
        assertEquals(100, ProgressGate.sanePercent(100));   // a real end stays 100
        assertEquals(0, ProgressGate.sanePercent(-3));
        assertEquals(42, ProgressGate.sanePercent(42));
        for (int p = -50; p <= 500; p++) {
            assertNotEquals(101, ProgressGate.sanePercent(p));
        }
    }

    @Test
    public void reset_startsANewRun() {
        assertEquals(PUBLISH, report(100));
        advance(10);
        gate.reset();                                 // resume / initialize
        assertEquals(PUBLISH, report(0));             // first of the run, inside the interval
        advance(10);
        assertEquals(PUBLISH, report(100));           // 100 % passes again, once
        advance(10);
        assertEquals(DROP, report(100));
    }
}
