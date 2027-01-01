package com.solarized.firedown.manager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;

/** PrerollWait on a fake clock, re-reading real Twitch playlists in order. */
public class PrerollWaitTest {

    private long now;
    private int fetches;
    private final PrerollWait.Clock clock = new PrerollWait.Clock() {
        @Override public long now() { return now; }
        @Override public void sleep(long ms) { now += ms; }
    };

    private PrerollWait.Fetch sequence(String... texts) {
        Deque<String> q = new ArrayDeque<>(Arrays.asList(texts));
        return () -> {
            fetches++;
            return q.size() > 1 ? q.poll() : q.peek();
        };
    }

    @Test
    public void theStreamAtTheEdge_startsAtOnce_withoutARead() throws IOException {
        PrerollWait.Result r = PrerollWait.await(StitchedAdsTest.fixture("twitch-ad-then-6-live.m3u8"),
                sequence("unused"), clock, () -> false);
        assertEquals(PrerollWait.Outcome.NO_AD, r.outcome);
        assertEquals(0, fetches);
        assertEquals(0, now);
    }

    @Test
    public void aPreroll_isWaitedOut_rereadingEveryTargetDuration() throws IOException {
        PrerollWait.Result r = PrerollWait.await(StitchedAdsTest.fixture("twitch-ad-only.m3u8"),
                sequence(StitchedAdsTest.fixture("twitch-ad-then-2-live.m3u8"),
                        StitchedAdsTest.fixture("twitch-ad-then-6-live.m3u8")),
                clock, () -> false);
        assertEquals(PrerollWait.Outcome.CLEARED, r.outcome);
        assertEquals(2, r.reads);
        assertEquals(10_000, r.waitedMs);   // two polls at the playlist's 5 s target
    }

    @Test
    public void anAdThatNeverEnds_stopsWaitingAtItsBound() throws IOException {
        String ad = StitchedAdsTest.fixture("twitch-ad-only.m3u8");
        PrerollWait.Result r = PrerollWait.await(ad, sequence(ad), clock, () -> false);
        assertEquals(PrerollWait.Outcome.TIMED_OUT, r.outcome);
        // 24.235 s left + 3 edge segments x 5 s + 10 s margin = 49.235 s, polled at 5 s
        assertTrue("waited " + r.waitedMs, r.waitedMs >= 49_235 && r.waitedMs <= 55_000);
    }

    @Test
    public void anAdStatingNoLength_waitsAtMostTheCap() {
        String cue = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXT-X-CUE-OUT\n#EXTINF:6,\na.ts\n#EXTINF:6,\nb.ts\n#EXTINF:6,\nc.ts\n";
        PrerollWait.Result r = PrerollWait.await(cue, sequence(cue), clock, () -> false);
        assertEquals(PrerollWait.Outcome.TIMED_OUT, r.outcome);
        assertTrue("waited " + r.waitedMs, r.waitedMs >= PrerollWait.MAX_WAIT_MS
                && r.waitedMs < PrerollWait.MAX_WAIT_MS + 6_000);
    }

    @Test
    public void aStop_endsTheWaitWithinASlice() throws IOException {
        String ad = StitchedAdsTest.fixture("twitch-ad-only.m3u8");
        PrerollWait.Result r = PrerollWait.await(ad, sequence(ad), clock, () -> now >= 7_250);
        assertEquals(PrerollWait.Outcome.STOPPED, r.outcome);
        assertTrue("waited " + r.waitedMs, r.waitedMs >= 7_250 && r.waitedMs <= 7_250 + PrerollWait.SLICE_MS);
    }

    @Test
    public void aFailedReread_startsAsServed() throws IOException {
        PrerollWait.Result r = PrerollWait.await(StitchedAdsTest.fixture("twitch-ad-only.m3u8"),
                () -> { throw new IOException("reset"); }, clock, () -> false);
        assertEquals(PrerollWait.Outcome.FAILED, r.outcome);
        assertEquals(5_000, r.waitedMs);
    }

    private static final String LIVE = "twitch-ad-then-6-live.m3u8";
    private static final String AD = "twitch-ad-only.m3u8";

    @Test
    public void aPair_withNoAd_startsAtOnce_withoutARead() throws IOException {
        String live = StitchedAdsTest.fixture(LIVE);
        PrerollWait.Result r = PrerollWait.awaitPair(live, sequence("unused"), live, sequence("unused"),
                clock, () -> false);
        assertEquals(PrerollWait.Outcome.NO_AD, r.outcome);
        assertEquals(0, fetches);
        assertEquals(0, now);
    }

    @Test
    public void aPair_waitsTheAdOut_andReadsTheAudioAgain() throws IOException {
        String ad = StitchedAdsTest.fixture(AD);
        String live = StitchedAdsTest.fixture(LIVE);
        // The audio's first copy still shows the ad: it is as old as the video's.
        PrerollWait.Result r = PrerollWait.awaitPair(ad, sequence(ad, live), ad, sequence(live),
                clock, () -> false);
        assertEquals(PrerollWait.Outcome.CLEARED, r.outcome);
        assertEquals(10_000, r.waitedMs);   // the video's two polls; the fresh audio needs none
        assertEquals(3, r.reads);
    }

    @Test
    public void aPair_whoseAudioLags_waitsForItToo() throws IOException {
        String ad = StitchedAdsTest.fixture(AD);
        String live = StitchedAdsTest.fixture(LIVE);
        PrerollWait.Result r = PrerollWait.awaitPair(live, sequence("unused"), ad, sequence(ad, live),
                clock, () -> false);
        assertEquals(PrerollWait.Outcome.CLEARED, r.outcome);
        assertEquals(10_000, r.waitedMs);
    }

    @Test
    public void aPair_whoseVideoTimesOut_doesNotWaitTwice() throws IOException {
        String ad = StitchedAdsTest.fixture(AD);
        PrerollWait.Result r = PrerollWait.awaitPair(ad, sequence(ad), ad, sequence(ad), clock, () -> false);
        assertEquals(PrerollWait.Outcome.TIMED_OUT, r.outcome);
        assertTrue("waited " + r.waitedMs, r.waitedMs <= 55_000);
    }

    @Test
    public void aPair_waitsNoLongerThanOnePlaylistWould() {
        String cue = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXT-X-CUE-OUT\n#EXTINF:6,\na.ts\n#EXTINF:6,\nb.ts\n#EXTINF:6,\nc.ts\n";
        String live = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\na.ts\n#EXTINF:6,\nb.ts\n#EXTINF:6,\nc.ts\n";
        // The video clears after 60 s; the audio's ad never ends.
        PrerollWait.Result r = PrerollWait.awaitPair(cue, sequence(cue, cue, cue, cue, cue, cue, cue, cue, cue, live),
                cue, () -> cue, clock, () -> false);
        assertEquals(PrerollWait.Outcome.TIMED_OUT, r.outcome);
        assertTrue("waited " + r.waitedMs, r.waitedMs >= PrerollWait.MAX_WAIT_MS
                && r.waitedMs < PrerollWait.MAX_WAIT_MS + 6_000);
    }

    @Test
    public void aPair_whoseAudioCannotBeReadAgain_startsAfterTheVideosAd() throws IOException {
        String ad = StitchedAdsTest.fixture(AD);
        PrerollWait.Result r = PrerollWait.awaitPair(ad, sequence(StitchedAdsTest.fixture(LIVE)), ad, () -> {
            throw new IOException("gone");
        }, clock, () -> false);
        assertEquals(PrerollWait.Outcome.CLEARED, r.outcome);
    }
}
