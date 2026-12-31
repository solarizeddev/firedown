package com.solarized.firedown.utils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class HlsSubtitlePlaylistTest {

    private static final String BASE = "https://m.example/clip/subs/en/list.m3u8?t=1";

    private static String list(HlsSubtitlePlaylist p) {
        StringBuilder out = new StringBuilder();
        for (HlsSubtitlePlaylist.Piece piece : p.pieces) {
            out.append(piece.startMs).append('+').append(piece.lengthMs).append(piece.discontinuity ? "! " : " ").append(piece.url).append('\n');
        }
        return out.toString();
    }

    @Test
    public void piecesAndTheirPlaces() {
        HlsSubtitlePlaylist p = HlsSubtitlePlaylist.parse("#EXTM3U\r\n#EXT-X-TARGETDURATION:30\r\n#EXT-X-KEY:METHOD=NONE\r\n"
                + "#EXTINF:30.000,\r\n0.vtt\r\n#EXTINF:9.967,a title\r\n/abs/1.vtt?x=1\r\n#EXT-X-DISCONTINUITY\r\n#EXTINF:5\r\n"
                + "https://other.example/2.vtt\r\n#EXT-X-ENDLIST\r\n", BASE);
        assertFalse(p.unsupported);
        assertEquals("0+30000 https://m.example/clip/subs/en/0.vtt\n30000+9967 https://m.example/abs/1.vtt?x=1\n"
                + "39967+5000! https://other.example/2.vtt\n", list(p));
    }

    @Test
    public void whatItDoesNotRead() {
        assertTrue(HlsSubtitlePlaylist.parse("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"k\"\n#EXTINF:5,\na.vtt\n", BASE).unsupported);
        assertTrue(HlsSubtitlePlaylist.parse("#EXTM3U\n#EXTINF:5,\n#EXT-X-BYTERANGE:10@0\na.vtt\n", BASE).unsupported);
        assertTrue(HlsSubtitlePlaylist.parse("#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:5,\na.vtt\n", BASE).unsupported);
        for (String piece : new String[]{"a.m4s", "a.mp4?x=.vtt", "a.ttml"}) {
            assertTrue(piece, HlsSubtitlePlaylist.parse("#EXTM3U\n#EXTINF:5,\n" + piece + "\n", BASE).unsupported);
        }
        assertFalse(HlsSubtitlePlaylist.parse("#EXTM3U\n#EXTINF:5,\na.WEBVTT#1\n", BASE).unsupported);
        for (String text : new String[]{null, "", "<html>", "#EXTM3U\n#EXT-X-ENDLIST"}) {
            assertTrue(HlsSubtitlePlaylist.parse(text, BASE).pieces.isEmpty());
        }
    }
}
