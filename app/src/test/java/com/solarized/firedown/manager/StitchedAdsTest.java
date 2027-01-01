package com.solarized.firedown.manager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** StitchedAds on real Twitch playlists (identifiers removed) and on the
 *  standard SCTE-35 tags. */
public class StitchedAdsTest {

    static String fixture(String name) throws IOException {
        try (InputStream in = StitchedAdsTest.class.getResourceAsStream("/stitched-ads/" + name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
            return out.toString(StandardCharsets.UTF_8.name());
        }
    }

    @Test
    public void twitch_aSessionStartingOnItsPreroll_isAnAdAtTheEdge() throws IOException {
        StitchedAds.Edge e = StitchedAds.atLiveEdge(fixture("twitch-ad-only.m3u8"));
        assertTrue(e.ad);
        assertEquals(3, e.segments);
        assertEquals(3, e.adSegments);
        assertEquals(5000, e.targetDurationMs);
        // 30.235 s of ad, the newest segment ends 6 s into it
        assertEquals(24_235, e.remainingMs);
    }

    @Test
    public void twitch_twoStreamSegments_theEdgeStillStartsOnTheAd() throws IOException {
        // A recording starts 3 from the end: one of those is still the ad's.
        StitchedAds.Edge e = StitchedAds.atLiveEdge(fixture("twitch-ad-then-2-live.m3u8"));
        assertTrue(e.ad);
        assertEquals(18, e.segments);
        assertEquals(16, e.adSegments);
        assertEquals(0, e.remainingMs);
    }

    @Test
    public void twitch_sixStreamSegments_theEdgeIsTheStream() throws IOException {
        StitchedAds.Edge e = StitchedAds.atLiveEdge(fixture("twitch-ad-then-6-live.m3u8"));
        assertFalse(e.ad);
        assertEquals(16, e.adSegments);   // the ad stays listed behind the edge
    }

    @Test
    public void aPlaylistWithNoMarker_isNeverAnAd() {
        String p = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\na.ts\n#EXTINF:6,\nb.ts\n#EXTINF:6,\nc.ts\n";
        assertFalse(StitchedAds.atLiveEdge(p).ad);
        assertFalse(StitchedAds.atLiveEdge(null).ad);
        assertFalse(StitchedAds.atLiveEdge("<html>not a playlist</html>").ad);
        assertFalse(StitchedAds.atLiveEdge("").ad);
    }

    @Test
    public void scte35Cues_markTheSegmentsBetweenOutAndIn() {
        String inAd = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\na.ts\n#EXT-X-CUE-OUT:30\n#EXTINF:6,\nad1.ts\n"
                + "#EXT-X-CUE-OUT-CONT:ElapsedTime=6,Duration=30\n#EXTINF:6,\nad2.ts\n#EXTINF:6,\nad3.ts\n";
        StitchedAds.Edge e = StitchedAds.atLiveEdge(inAd);
        assertTrue(e.ad);
        assertEquals(3, e.adSegments);
        assertEquals(-1, e.remainingMs);   // a cue states no window
        String after = inAd + "#EXT-X-CUE-IN\n#EXTINF:6,\nb.ts\n#EXTINF:6,\nc.ts\n#EXTINF:6,\nd.ts\n";
        assertFalse(StitchedAds.atLiveEdge(after).ad);
    }

    @Test
    public void aDaterangeWithScte35Out_andAPlannedDuration_isAnAdWindow() {
        String p = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n"
                + "#EXT-X-DATERANGE:ID=\"b1\",START-DATE=\"2026-01-01T00:00:04Z\",PLANNED-DURATION=8,SCTE35-OUT=0xFC30\n"
                + "#EXT-X-PROGRAM-DATE-TIME:2026-01-01T00:00:00Z\n#EXTINF:4,\na.ts\n#EXTINF:4,\nb.ts\n#EXTINF:4,\nc.ts\n#EXTINF:4,\nd.ts\n";
        StitchedAds.Edge e = StitchedAds.atLiveEdge(p);
        // dates carried forward: b at 4 s and c at 8 s are in [4, 12); d at 12 s is not
        assertTrue(e.ad);
        assertEquals(2, e.adSegments);
    }

    @Test
    public void anOffsetDate_isReadLikeZ() {
        String p = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n"
                + "#EXT-X-DATERANGE:ID=\"a\",CLASS=\"twitch-stitched-ad\",START-DATE=\"2026-01-01T00:00:00.000+00:00\",DURATION=10\n"
                + "#EXT-X-PROGRAM-DATE-TIME:2026-01-01T00:00:08.000+00:00\n#EXTINF:2,\na.ts\n";
        StitchedAds.Edge e = StitchedAds.atLiveEdge(p);
        assertTrue(e.ad);
        assertEquals(0, e.remainingMs);
    }

    @Test
    public void twitchTitles_decideWhenSegmentsCarryNoDate() {
        String head = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n"
                + "#EXT-X-DATERANGE:ID=\"a\",CLASS=\"twitch-stitched-ad\",START-DATE=\"2026-01-01T00:00:00Z\",DURATION=10\n";
        assertTrue(StitchedAds.atLiveEdge(head + "#EXTINF:2,Amazon|1\na.ts\n#EXTINF:2,live\nb.ts\n").ad);
        assertFalse(StitchedAds.atLiveEdge(head
                + "#EXTINF:2,live\na.ts\n#EXTINF:2,live\nb.ts\n#EXTINF:2,live\nc.ts\n").ad);
    }

    @Test
    public void attribute_matchesTheWholeName_notTheEndOfALongerOne() {
        String line = "#EXT-X-DATERANGE:X-OTHER-CLASS=\"nope\",CLASS=\"twitch-stitched-ad\",DURATION=30.235";
        assertEquals("twitch-stitched-ad", StitchedAds.attribute(line, "CLASS"));
        assertEquals("30.235", StitchedAds.attribute(line, "DURATION"));
        assertEquals(null, StitchedAds.attribute(line, "START-DATE"));
    }
}
