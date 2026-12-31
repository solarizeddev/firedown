package com.solarized.firedown.hls;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The cues of one WebVTT piece of an HLS subtitle rendition, as plain text,
 * with the piece's {@code X-TIMESTAMP-MAP} (RFC 8216 3.5): the cue time
 * {@code LOCAL} is the media's 90 kHz timestamp {@code MPEGTS}. A piece with no
 * map has cue time 0 at timestamp 0, as the RFC says. Styling, positions and
 * voice tags are dropped: the cues go into a 3GPP timed text track
 * ({@code tx3g}), which every MP4 player reads and which carries none of them.
 *
 * <p>Pure Java: the JDK harness runs the real class.
 */
final class WebVttCues {

    /** One cue on the piece's own clock. */
    static final class Cue {
        final long startUs;
        final long endUs;
        final String text;

        Cue(long startUs, long endUs, String text) {
            this.startUs = startUs;
            this.endUs = endUs;
            this.text = text;
        }
    }

    private static final Pattern TIMING = Pattern.compile(
            "^\\s*((?:\\d+:)?\\d{1,2}:\\d{2}[.,]\\d{1,3})\\s+-->\\s+((?:\\d+:)?\\d{1,2}:\\d{2}[.,]\\d{1,3})");
    private static final Pattern MPEGTS = Pattern.compile("MPEGTS\\s*:\\s*(\\d+)");
    private static final Pattern LOCAL = Pattern.compile("LOCAL\\s*:\\s*((?:\\d+:)?\\d{1,2}:\\d{2}[.,]\\d{1,3})");
    private static final Pattern TAG = Pattern.compile("<[^>]*>");

    final List<Cue> cues = new ArrayList<>();
    /** The map's 90 kHz timestamp, 0 without one. */
    final long mpegts;
    /** The map's cue time, 0 without one. */
    final long localUs;

    private WebVttCues(long mpegts, long localUs) {
        this.mpegts = mpegts;
        this.localUs = localUs;
    }

    /** The piece read, or null when it is not WebVTT. */
    @Nullable
    static WebVttCues parse(String text) {
        String t = text.startsWith("\uFEFF") ? text.substring(1) : text;
        String[] lines = t.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        if (lines.length == 0 || !lines[0].startsWith("WEBVTT")) {
            return null;
        }
        long mpegts = 0;
        long local = 0;
        int i = 1;
        // The header: up to the first blank line.
        for (; i < lines.length && !lines[i].trim().isEmpty(); i++) {
            String line = lines[i];
            if (line.startsWith("X-TIMESTAMP-MAP")) {
                Matcher m = MPEGTS.matcher(line);
                Matcher l = LOCAL.matcher(line);
                if (m.find()) {
                    mpegts = Long.parseLong(m.group(1));
                }
                if (l.find()) {
                    local = timeUs(l.group(1));
                }
            }
        }
        WebVttCues out = new WebVttCues(mpegts, local);
        while (i < lines.length) {
            String line = lines[i];
            Matcher m = TIMING.matcher(line);
            if (!m.find()) {
                if (line.startsWith("NOTE") || line.startsWith("STYLE") || line.startsWith("REGION")) {
                    // A block that is not a cue: to its blank line.
                    while (i < lines.length && !lines[i].trim().isEmpty()) {
                        i++;
                    }
                }
                i++;
                continue;
            }
            long start = timeUs(m.group(1));
            long end = timeUs(m.group(2));
            i++;
            StringBuilder sb = new StringBuilder();
            for (; i < lines.length && !lines[i].trim().isEmpty(); i++) {
                String plain = plain(lines[i]);
                if (plain.isEmpty()) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(plain);
            }
            if (end > start && sb.length() > 0) {
                out.cues.add(new Cue(start, end, sb.toString()));
            }
        }
        return out;
    }

    /** The cue time (µs) a cue's 90 kHz timestamp is, modulo 2^33, on the piece's clock. */
    long pts90k(long cueUs) {
        long v = mpegts + Math.round((cueUs - localUs) * 0.09);
        long period = 1L << 33;
        return ((v % period) + period) % period;
    }

    private static String plain(String line) {
        String s = TAG.matcher(line).replaceAll("");
        s = s.replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ")
                .replace("&lrm;", "").replace("&rlm;", "").replace("&amp;", "&");
        return s.trim();
    }

    /** hh:mm:ss.ttt or mm:ss.ttt, in µs. */
    static long timeUs(String s) {
        String[] parts = s.trim().replace(',', '.').split(":");
        long h = 0;
        long m;
        String sec;
        if (parts.length == 3) {
            h = Long.parseLong(parts[0]);
            m = Long.parseLong(parts[1]);
            sec = parts[2];
        } else {
            m = Long.parseLong(parts[0]);
            sec = parts[1];
        }
        String[] sp = sec.split("\\.");
        long whole = Long.parseLong(sp[0]);
        String frac = sp.length > 1 ? sp[1] : "0";
        long ms = Long.parseLong(String.format(Locale.ROOT, "%-3s", frac).replace(' ', '0'));
        return ((h * 3600 + m * 60 + whole) * 1000 + ms) * 1000;
    }
}
