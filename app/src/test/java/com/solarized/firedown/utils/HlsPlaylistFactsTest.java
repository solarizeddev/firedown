package com.solarized.firedown.utils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class HlsPlaylistFactsTest {

    private static final String SEGMENTS = "#EXTINF:10.000,\na.ts\n#EXTINF:9.5,title, with comma\nb.ts\n#EXTINF:4\nc.ts\n";

    private static HlsPlaylistFacts of(String tags, String tail) {
        return HlsPlaylistFacts.of("#EXTM3U\n" + tags + SEGMENTS + tail);
    }

    @Test
    public void finishedPlaylistHasALength() {
        for (HlsPlaylistFacts f : new HlsPlaylistFacts[]{
                of("", "#EXT-X-ENDLIST\n"),
                of("#EXT-X-PLAYLIST-TYPE:VOD\n", ""),
                HlsPlaylistFacts.of(("\uFEFF#EXTM3U\n" + SEGMENTS + "#EXT-X-ENDLIST").replace("\n", "\r\n"))}) {
            assertTrue(f.media);
            assertFalse(f.live);
            assertEquals(23_500_000L, f.durationUs);
            assertFalse(f.drm);
        }
    }

    @Test
    public void liveHasNone() {
        for (HlsPlaylistFacts f : new HlsPlaylistFacts[]{of("", ""), of("#EXT-X-PLAYLIST-TYPE:EVENT\n", "")}) {
            assertTrue(f.media);
            assertTrue(f.live);
            assertEquals(0, f.durationUs);
        }
    }

    @Test
    public void whatIsNoMediaPlaylist() {
        for (String text : new String[]{null, "", "<html>#EXTM3U\n" + SEGMENTS, "Access denied", "#EXTM3U\n",
                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nv.m3u8\n"}) {
            HlsPlaylistFacts f = HlsPlaylistFacts.of(text);
            assertFalse(String.valueOf(text), f.media);
            assertFalse(String.valueOf(text), f.live);
            assertEquals(0, f.durationUs);
        }
    }

    @Test
    public void drmKeys() {
        for (String key : new String[]{
                "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://asset\",KEYFORMAT=\"com.apple.streamingkeydelivery\",KEYFORMATVERSIONS=\"1\"",
                "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://asset\"",
                "#EXT-X-KEY:METHOD=SAMPLE-AES-CTR,URI=\"data:text/plain;base64,AAAA\",KEYFORMAT=\"urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed\"",
                "#EXT-X-SESSION-KEY:METHOD=SAMPLE-AES,KEYFORMAT=\"com.microsoft.playready\",URI=\"data:x\""}) {
            assertTrue(key, of(key + "\n", "#EXT-X-ENDLIST\n").drm);
        }
    }

    @Test
    public void plainKeysAreNotDrm() {
        for (String key : new String[]{
                "#EXT-X-KEY:METHOD=NONE",
                "#EXT-X-KEY:METHOD=AES-128,URI=\"https://k.example/1.key\"",
                "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"key.bin\",KEYFORMAT=\"identity\"",
                // ClearKey's key is open.
                "#EXT-X-KEY:METHOD=SAMPLE-AES-CTR,URI=\"https://k.example/clear\",KEYFORMAT=\"org.w3.clearkey\"",
                "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"k\",KEYFORMAT=\"urn:uuid:E2719D58-A985-B3C9-781A-B030AF78D30E\"",
                // The same segments under a DRM system and a plain key: the plain one opens them.
                "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://a\",KEYFORMAT=\"com.apple.streamingkeydelivery\"\n"
                        + "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"key.bin\",KEYFORMAT=\"identity\""}) {
            assertFalse(key, of(key + "\n", "#EXT-X-ENDLIST\n").drm);
        }
        // DRM on a part is DRM: clear or AES-128 ads around a protected film.
        String film = "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://film\"\n" + SEGMENTS;
        String ad = "#EXT-X-KEY:METHOD=AES-128,URI=\"https://k.example/ad.key\"\n" + SEGMENTS;
        String clear = "#EXT-X-KEY:METHOD=NONE\n" + SEGMENTS;
        for (String body : new String[]{ad + film, film + ad, clear + film, film + clear, SEGMENTS + film}) {
            assertTrue(body, HlsPlaylistFacts.of("#EXTM3U\n" + body + "#EXT-X-ENDLIST\n").drm);
        }
        assertFalse(HlsPlaylistFacts.of("#EXTM3U\n" + ad + clear + ad + "#EXT-X-ENDLIST\n").drm);
        assertTrue(HlsPlaylistFacts.of("#EXTM3U\n#EXT-X-SESSION-KEY:METHOD=SAMPLE-AES,URI=\"skd://a\"\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=1\nv.m3u8\n").drm);
    }
}
