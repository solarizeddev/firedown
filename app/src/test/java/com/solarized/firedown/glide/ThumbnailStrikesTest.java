package com.solarized.firedown.glide;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ThumbnailStrikesTest {

    @Test
    public void aRowIsStruckOnceAndScheduledOnce() {
        ThumbnailStrikes strikes = new ThumbnailStrikes();
        assertFalse(strikes.isStruck(7));
        assertTrue(strikes.strike(7));
        assertTrue(strikes.isStruck(7));
        assertFalse("a second failure in the same window schedules no second check",
                strikes.strike(7));
    }

    @Test
    public void clearingLetsTheRowBeStruckAgain() {
        ThumbnailStrikes strikes = new ThumbnailStrikes();
        strikes.strike(3);
        strikes.clear(3);
        assertFalse(strikes.isStruck(3));
        assertTrue(strikes.strike(3));
    }

    @Test
    public void theCountMovesOnlyOnANewStrike() {
        ThumbnailStrikes strikes = new ThumbnailStrikes();
        strikes.strike(1);
        long before = strikes.strikeCount();
        strikes.strike(1);
        strikes.clear(5);
        assertEquals("a repeat or a clear is not another failure", before, strikes.strikeCount());
        strikes.strike(2);
        assertEquals(before + 1, strikes.strikeCount());
    }

    @Test
    public void theOldestStrikeGoesPastTheCap() {
        ThumbnailStrikes strikes = new ThumbnailStrikes();
        for (int i = 0; i <= ThumbnailStrikes.MAX_ENTRIES; i++) {
            strikes.strike(i);
        }
        assertEquals(ThumbnailStrikes.MAX_ENTRIES, strikes.size());
        assertFalse(strikes.isStruck(0));
        assertTrue(strikes.isStruck(1));
        assertTrue(strikes.isStruck(ThumbnailStrikes.MAX_ENTRIES));
    }
}
