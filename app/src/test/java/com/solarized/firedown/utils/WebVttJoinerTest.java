package com.solarized.firedown.utils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class WebVttJoinerTest {

    private static final long LENGTH = 10_000;

    private static String piece(String map, String... cues) {
        StringBuilder out = new StringBuilder("WEBVTT\n");
        if (map != null) out.append("X-TIMESTAMP-MAP=").append(map).append('\n');
        for (String cue : cues) out.append('\n').append(cue).append('\n');
        return out.toString();
    }

    private static String cue(String from, String to, String text) {
        return from + " --> " + to + "\n" + text;
    }

    /** "start>end text" per cue, seconds. */
    private static String joined(WebVttJoiner joiner) {
        StringBuilder out = new StringBuilder();
        for (String block : joiner.build().split("\n\n")) {
            int nl = block.indexOf('\n');
            if (!block.contains("-->")) continue;
            String[] t = block.substring(0, nl).split(" ");
            out.append(WebVttJoiner.parseTime(t[0]) / 1000d).append('>').append(WebVttJoiner.parseTime(t[2]) / 1000d)
                    .append(' ').append(block.substring(nl + 1)).append('|');
        }
        return out.toString();
    }

    @Test
    public void foxCuesCountFromTheVideosStart() {
        String map = "LOCAL:00:00:00.000,MPEGTS:0";
        WebVttJoiner j = new WebVttJoiner();
        j.add(piece(map, cue("00:00.115", "00:03.728", "LET’ S BRING IN\nTHE HOST")), 0, LENGTH, false);
        j.add(piece(map, cue("00:30.000", "00:34.297", "SECOND")), 30_000, 30_000, false);
        j.add(piece(map, cue("04:25.165", "04:25.434", "LAST")), 240_000, 25_535, false);
        assertEquals("0.115>3.728 LET’ S BRING IN\nTHE HOST|30.0>34.297 SECOND|265.165>265.434 LAST|", joined(j));
        assertTrue(j.build().startsWith("WEBVTT\n\n00:00:00.115 --> 00:00:03.728\n"));
    }

    @Test
    public void aStreamClockThatStartsElsewhereIsNotADelay() {
        // Kick: the video's clock starts at 62.033 s, and so does the map.
        WebVttJoiner j = new WebVttJoiner();
        j.add(piece("LOCAL:00:00:00.000,MPEGTS:5582970", cue("00:01.000", "00:02.000", "a")), 0, LENGTH, false);
        j.add(piece("LOCAL:00:00:00.000,MPEGTS:5582970", cue("00:11.000", "00:12.000", "b")), 10_000, LENGTH, false);
        assertEquals("1.0>2.0 a|11.0>12.0 b|", joined(j));
    }

    @Test
    public void aMapPerPieceMovesItsCues() {
        // Cues count from each piece's own start.
        WebVttJoiner j = new WebVttJoiner();
        j.add(piece("LOCAL:00:00:00.000,MPEGTS:900000", cue("00:01.000", "00:02.000", "a")), 0, LENGTH, false);
        j.add(piece("MPEGTS:1800000,LOCAL:00:00:00.000", cue("00:01.000", "00:02.000", "b")), 10_000, LENGTH, false);
        // Cues on a wall clock.
        j.add(piece("LOCAL:10:00:20.000,MPEGTS:2700000", cue("10:00:21.500", "10:00:22.000", "c")), 20_000, LENGTH, false);
        assertEquals("1.0>2.0 a|11.0>12.0 b|21.5>22.0 c|", joined(j));
    }

    @Test
    public void theStreamClockStartsOver() {
        WebVttJoiner j = new WebVttJoiner();
        j.add(piece("LOCAL:00:00:00.000,MPEGTS:" + ((1L << 33) - 450_000), cue("00:01.000", "00:02.000", "a")), 0, LENGTH, false);
        // Half a second before its place: read off the clock, not guessed from the place.
        j.add(piece("LOCAL:00:00:00.000,MPEGTS:405000", cue("00:01.000", "00:02.000", "b")), 10_000, LENGTH, false);
        assertEquals("1.0>2.0 a|10.5>11.5 b|", joined(j));
    }

    @Test
    public void aNewClockAfterAnAdCountsFromItsPlace() {
        WebVttJoiner j = new WebVttJoiner();
        j.add(piece("LOCAL:00:00:00.000,MPEGTS:900000", cue("00:01.000", "00:02.000", "film")), 0, LENGTH, false);
        j.add(piece("LOCAL:00:00:00.000,MPEGTS:0", cue("00:03.000", "00:04.000", "ad")), 20_000, LENGTH, true);
        j.add(piece("LOCAL:00:00:00.000,MPEGTS:900000", cue("00:02.000", "00:03.000", "ad 2")), 30_000, LENGTH, false);
        // A declared break: the old clock would put it half a second early, and plausibly.
        WebVttJoiner near = new WebVttJoiner();
        near.add(piece("LOCAL:00:00:00.000,MPEGTS:900000", cue("00:01.000", "00:02.000", "film")), 0, LENGTH, false);
        near.add(piece("LOCAL:00:00:00.000,MPEGTS:2655000", cue("00:01.000", "00:02.000", "ad")), 20_000, LENGTH, true);
        assertEquals("1.0>2.0 film|21.0>22.0 ad|", joined(near));
        // Declared, but the clock goes on: the cues say where they are.
        WebVttJoiner same = new WebVttJoiner();
        same.add(piece("LOCAL:00:00:00.000,MPEGTS:900000", cue("00:01.000", "00:02.000", "a")), 0, LENGTH, false);
        same.add(piece("LOCAL:00:00:00.000,MPEGTS:900000", cue("00:21.000", "00:22.000", "b")), 20_000, LENGTH, true);
        assertEquals("1.0>2.0 film|23.0>24.0 ad|32.0>33.0 ad 2|", joined(j));
        assertEquals("1.0>2.0 a|21.0>22.0 b|", joined(same));
    }

    @Test
    public void aCueAcrossTwoPiecesIsOne() {
        WebVttJoiner j = new WebVttJoiner();
        j.add(piece(null, cue("00:08.000", "00:12.000", "whole in both"), cue("00:09.000", "00:10.000", "cut"),
                cue("00:09.000", "00:10.000 line:10%", "cut")), 0, LENGTH, false);
        j.add(piece(null, cue("00:08.000", "00:12.000", "whole in both"), cue("00:10.000", "00:11.000", "cut"),
                cue("00:14.000", "00:15.000", "cut")), 10_000, LENGTH, false);
        assertEquals("8.0>12.0 whole in both|9.0>11.0 cut|9.0>10.0 cut|14.0>15.0 cut|", joined(j));
    }

    @Test
    public void stylesIdentifiersNotesAndLineEnds() {
        WebVttJoiner j = new WebVttJoiner();
        String style = "STYLE\n::cue { color: lime }";
        j.add("\uFEFF" + piece(null, style, "NOTE a remark", "id-7\n00:01.000 --> 00:02.000 align:start\n- one\n- two").replace("\n", "\r\n"), 0, LENGTH, false);
        j.add(piece(null, style, "00:03,500 --> 00:04,000\ncomma", "00:05.000 --> 00:05.000\nno length", "00:06.000 --> 00:07.000\n "), 3_000, LENGTH, false);
        String out = j.build();
        assertEquals("WEBVTT\n\nSTYLE\n::cue { color: lime }\n\n00:00:01.000 --> 00:00:02.000 align:start\n- one\n- two\n\n"
                + "00:00:03.500 --> 00:00:04.000\ncomma\n\n", out);
    }

    @Test
    public void whatIsNoWebVttAddsNothing() {
        WebVttJoiner j = new WebVttJoiner();
        for (String text : new String[]{null, "", "<html>404</html>", piece("LOCAL:00:00:00.000,MPEGTS:5582970")}) {
            j.add(text, 0, LENGTH, false);
        }
        assertEquals(0, j.cueCount());
        // An empty first piece still says where the clock starts.
        j.add(piece("LOCAL:00:00:00.000,MPEGTS:5582970", cue("100:00:01.000", "100:00:02.000", "late")), 360_000_000, LENGTH, false);
        assertEquals("360001.0>360002.0 late|", joined(j));
        assertFalse(j.build().contains("X-TIMESTAMP-MAP"));
    }

    @Test
    public void aClockThatStartsAnewWithoutAWord() {
        // A stitched ad packaged on its own: same map, its cues count from zero again.
        String map = "LOCAL:00:00:00.000,MPEGTS:900000";
        WebVttJoiner j = new WebVttJoiner();
        j.add(piece(map, cue("00:01.000", "00:02.000", "film")), 0, LENGTH, false);
        j.add(piece(map, cue("00:03.000", "00:04.000", "ad")), 60_000, LENGTH, true);
        j.add(piece(map, cue("00:13.000", "00:14.000", "ad, second piece")), 70_000, LENGTH, false);
        // The film again, on its own clock: one minute of film is behind it.
        j.add(piece(map, cue("01:01.000", "01:02.000", "nowhere")), 200_000, LENGTH, true);
        assertEquals("1.0>2.0 film|63.0>64.0 ad|73.0>74.0 ad, second piece|121.0>122.0 nowhere|", joined(j));
    }

    @Test
    public void theFirstPieceIsMissing() {
        WebVttJoiner perPiece = new WebVttJoiner();
        perPiece.add(null, 0, LENGTH, false);
        perPiece.add(piece("LOCAL:00:00:00.000,MPEGTS:1800000", cue("00:01.000", "00:02.000", "b")), 10_000, LENGTH, false);
        perPiece.add(piece("LOCAL:00:00:00.000,MPEGTS:2700000", cue("00:01.000", "00:02.000", "c")), 20_000, LENGTH, false);
        assertEquals("11.0>12.0 b|21.0>22.0 c|", joined(perPiece));
        WebVttJoiner constant = new WebVttJoiner();
        constant.add(piece("LOCAL:00:00:00.000,MPEGTS:900000", cue("00:11.000", "00:12.000", "b")), 10_000, LENGTH, false);
        assertEquals("11.0>12.0 b|", joined(constant));
    }

    @Test
    public void blankLinesBeforeTheHeader() {
        WebVttJoiner j = new WebVttJoiner();
        j.add("\r\n\r\n" + piece(null, cue("00:01.000", "00:02.000", "a")), 0, LENGTH, false);
        assertEquals("1.0>2.0 a|", joined(j));
    }
}
