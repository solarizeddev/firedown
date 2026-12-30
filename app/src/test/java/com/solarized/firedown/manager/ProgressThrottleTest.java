package com.solarized.firedown.manager;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicLong;

/** The one progress-report throttle (monotonic clock, injected here). */
public class ProgressThrottleTest {

    @Test
    public void theFirstReportPasses_thenOnePerInterval() {
        AtomicLong clock = new AtomicLong(1_000_000);
        ProgressThrottle t = new ProgressThrottle(1500, clock::get);
        assertTrue(t.pass());
        clock.addAndGet(1000);
        assertFalse(t.pass());
        clock.addAndGet(501);
        assertTrue(t.pass());
        assertFalse(t.pass());
    }

    @Test
    public void force_passesInsideTheInterval() {
        AtomicLong clock = new AtomicLong(0);
        ProgressThrottle t = new ProgressThrottle(1500, clock::get);
        assertTrue(t.pass());
        assertTrue(t.pass(true));   // e.g. SABR's 100 %, Mega/Deezer's first 0-byte report
        assertFalse(t.pass());
    }

    @Test
    public void aClockStartingAtZero_stillPassesTheFirstReport() {
        // elapsedRealtime can be small just after boot; the old copies relied
        // on a large wall-clock value against lastUpdated = 0.
        ProgressThrottle t = new ProgressThrottle(1500, () -> 5);
        assertTrue(t.pass());
        assertFalse(t.pass());
    }

    @Test
    public void reset_makesTheNextReportTheFirst() {
        AtomicLong clock = new AtomicLong(10_000);
        ProgressThrottle t = new ProgressThrottle(1500, clock::get);
        assertTrue(t.pass());
        assertFalse(t.pass());
        t.reset();                 // a task reused for a new run
        assertTrue(t.pass());
    }
}
