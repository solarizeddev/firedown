package com.solarized.firedown.p2pshare;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** The minutes an offer stays open (more cases in scripts/p2p-harness). */
public class P2pCountdownTest {

    private static final long NOW = 5_000_000L;

    @Test
    public void roundsUpAndNeverReachesZero() {
        assertEquals(15, P2pCountdown.minutesLeft(NOW + 15 * 60_000L, NOW));
        assertEquals(14, P2pCountdown.minutesLeft(NOW + 13 * 60_000L + 1, NOW));
        assertEquals(1, P2pCountdown.minutesLeft(NOW + 1, NOW));
        assertEquals(1, P2pCountdown.minutesLeft(NOW - 60_000L, NOW));
    }

    @Test
    public void ticksWhenTheNumberChanges() {
        assertEquals(1_000, P2pCountdown.nextTickMs(NOW + 13 * 60_000L + 1_000, NOW));
        assertTrue(P2pCountdown.nextTickMs(NOW + 14 * 60_000L, NOW) > 0);
    }
}
