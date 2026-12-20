package com.solarized.firedown.manager;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

/**
 * Says from a LIVE HLS media playlist's text whether the segments FFmpeg
 * would start on are a stitched ad, so a live recording can wait a preroll
 * out instead of starting with it ({@link PrerollWait}).
 *
 * <p>Why: Twitch serves every anonymous viewer a stitched preroll (30 s on
 * every channel checked, 2026-12) at the start of the session's playlist:
 * {@code #EXT-X-DATERANGE:...CLASS="twitch-stitched-ad",START-DATE=...,
 * DURATION=30.235}, segments titled {@code Amazon|<id>}, then an
 * {@code #EXT-X-DISCONTINUITY} into the stream, whose segments are titled
 * {@code live}. A recording that started on it began with the ad, in the ad's
 * own resolution and codec parameters (the output track's are taken from it),
 * and the stream after it decoded with errors at the switch.
 *
 * <p>A segment is an ad when:
 * <ul>
 *   <li>its {@code PROGRAM-DATE-TIME} (stated, or carried forward from the
 *       last one by the durations in between) falls in an ad window: a
 *       DATERANGE whose CLASS is {@code twitch-stitched-ad}, or that carries
 *       {@code SCTE35-OUT} (the HLS spec's ad-break marker), from START-DATE
 *       for DURATION (or PLANNED-DURATION);</li>
 *   <li>it lies between {@code #EXT-X-CUE-OUT} and {@code #EXT-X-CUE-IN}
 *       (the common SCTE-35 tags; {@code #EXT-X-CUE-OUT-CONT} continues one);</li>
 *   <li>with a Twitch ad window present but no date on the segment, its
 *       title is not {@code live}.</li>
 * </ul>
 * The edge is the last {@link #LIVE_EDGE_SEGMENTS} segments: FFmpeg's hls
 * demuxer starts a live playlist there ({@code live_start_index} -3, which
 * the app does not change). A playlist with no marker is never an ad, so
 * anything unrecognised records as served.
 *
 * <p>Pure Java, no Android types: the JVM tests feed it real playlists.
 */
public final class StitchedAds {

    /** Where FFmpeg's hls demuxer starts a live playlist: 3 from the end. */
    public static final int LIVE_EDGE_SEGMENTS = 3;

    private static final String TWITCH_AD_CLASS = "twitch-stitched-ad";
    private static final String LIVE_TITLE = "live";

    /** What the live edge is. */
    public static final class Edge {
        /** Whether any segment FFmpeg would start on is an ad. */
        public final boolean ad;
        /** How long until the ad window ends, from the newest segment's
         *  date; -1 when no window says (a cue with no duration). */
        public final long remainingMs;
        /** The playlist's EXT-X-TARGETDURATION, or -1. */
        public final long targetDurationMs;
        /** Segments in the playlist; ads among them. */
        public final int segments;
        public final int adSegments;

        Edge(boolean ad, long remainingMs, long targetDurationMs, int segments, int adSegments) {
            this.ad = ad;
            this.remainingMs = remainingMs;
            this.targetDurationMs = targetDurationMs;
            this.segments = segments;
            this.adSegments = adSegments;
        }
    }

    private static final class Window {
        final long start;
        final long end;

        Window(long start, long end) {
            this.start = start;
            this.end = end;
        }
    }

    private StitchedAds() {
    }

    /** The live edge of a media playlist's text. A null or non-playlist text
     *  is "no ad". */
    public static Edge atLiveEdge(String text) {
        if (text == null) {
            return new Edge(false, -1, -1, 0, 0);
        }
        List<Window> windows = new ArrayList<>();
        List<Boolean> isAd = new ArrayList<>();
        List<Long> dates = new ArrayList<>();
        List<Long> durations = new ArrayList<>();
        List<String> titles = new ArrayList<>();
        List<Boolean> cued = new ArrayList<>();
        boolean twitch = false;
        boolean inCue = false;
        boolean pendingCue = false;
        long target = -1;
        long nextDate = Long.MIN_VALUE;   // the next segment's date, carried forward
        long pendingDate = Long.MIN_VALUE;
        String pendingTitle = null;
        long pendingDuration = -1;

        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("#EXT-X-TARGETDURATION:")) {
                target = secondsToMs(line.substring("#EXT-X-TARGETDURATION:".length()));
            } else if (line.startsWith("#EXT-X-DATERANGE:")) {
                String cls = attribute(line, "CLASS");
                boolean twitchAd = TWITCH_AD_CLASS.equals(cls);
                boolean scte = line.contains("SCTE35-OUT=");
                if (twitchAd || scte) {
                    twitch |= twitchAd;
                    long start = date(attribute(line, "START-DATE"));
                    long dur = secondsToMs(attribute(line, "DURATION"));
                    if (dur < 0) {
                        dur = secondsToMs(attribute(line, "PLANNED-DURATION"));
                    }
                    if (start != Long.MIN_VALUE && dur > 0) {
                        windows.add(new Window(start, start + dur));
                    }
                }
            } else if (line.startsWith("#EXT-X-PROGRAM-DATE-TIME:")) {
                pendingDate = date(line.substring("#EXT-X-PROGRAM-DATE-TIME:".length()));
            } else if (line.startsWith("#EXT-X-CUE-OUT-CONT")) {
                pendingCue = true;
            } else if (line.startsWith("#EXT-X-CUE-OUT")) {
                inCue = true;
            } else if (line.startsWith("#EXT-X-CUE-IN")) {
                inCue = false;
            } else if (line.startsWith("#EXTINF:")) {
                String v = line.substring("#EXTINF:".length());
                int comma = v.indexOf(',');
                pendingDuration = secondsToMs(comma >= 0 ? v.substring(0, comma) : v);
                pendingTitle = comma >= 0 ? v.substring(comma + 1).trim() : "";
            } else if (!line.startsWith("#") && pendingTitle != null) {
                long d = pendingDate != Long.MIN_VALUE ? pendingDate : nextDate;
                dates.add(d);
                durations.add(pendingDuration);
                titles.add(pendingTitle);
                cued.add(inCue || pendingCue);
                nextDate = d != Long.MIN_VALUE && pendingDuration > 0 ? d + pendingDuration : Long.MIN_VALUE;
                pendingDate = Long.MIN_VALUE;
                pendingTitle = null;
                pendingCue = false;
            }
        }

        int ads = 0;
        List<Long> windowEnds = new ArrayList<>();   // the ad window a segment is in, or MIN
        for (int i = 0; i < titles.size(); i++) {
            boolean ad = cued.get(i);
            long d = dates.get(i);
            long windowEnd = Long.MIN_VALUE;
            if (d != Long.MIN_VALUE) {
                for (Window w : windows) {
                    if (d >= w.start && d < w.end) {
                        ad = true;
                        windowEnd = Math.max(windowEnd, w.end);
                    }
                }
            }
            windowEnds.add(windowEnd);
            if (!ad && twitch && d == Long.MIN_VALUE) {
                String t = titles.get(i);
                ad = !t.isEmpty() && !LIVE_TITLE.equals(t);
            }
            isAd.add(ad);
            if (ad) {
                ads++;
            }
        }

        int n = titles.size();
        boolean edgeAd = false;
        for (int i = Math.max(0, n - LIVE_EDGE_SEGMENTS); i < n; i++) {
            edgeAd |= isAd.get(i);
        }
        // How long the windows of the edge's ad segments still run past the
        // newest segment: 0 once they ended (the ad's tail is still in the
        // edge, the stream follows); -1 when no window says (a cue, a title).
        long remaining = -1;
        if (edgeAd && n > 0 && dates.get(n - 1) != Long.MIN_VALUE) {
            long newestEnd = dates.get(n - 1) + Math.max(0, durations.get(n - 1));
            for (int i = Math.max(0, n - LIVE_EDGE_SEGMENTS); i < n; i++) {
                if (windowEnds.get(i) != Long.MIN_VALUE) {
                    remaining = Math.max(remaining, Math.max(0, windowEnds.get(i) - newestEnd));
                }
            }
        }
        return new Edge(edgeAd, remaining, target, n, ads);
    }

    /** A quoted or bare attribute of an EXT-X tag, or null. */
    static String attribute(String line, String name) {
        int at = 0;
        while (true) {
            int i = line.indexOf(name + "=", at);
            if (i < 0) {
                return null;
            }
            char before = i > 0 ? line.charAt(i - 1) : ':';
            if (before != ',' && before != ':') {
                at = i + 1;   // a longer name ending in this one (X-...-CLASS)
                continue;
            }
            int v = i + name.length() + 1;
            if (v < line.length() && line.charAt(v) == '"') {
                int end = line.indexOf('"', v + 1);
                return end > v ? line.substring(v + 1, end) : null;
            }
            int end = line.indexOf(',', v);
            return (end < 0 ? line.substring(v) : line.substring(v, end)).trim();
        }
    }

    private static long secondsToMs(String s) {
        if (s == null) {
            return -1;
        }
        try {
            return Math.round(Double.parseDouble(s.trim()) * 1000.0);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static long date(String s) {
        if (s == null) {
            return Long.MIN_VALUE;
        }
        String t = s.trim();
        try {
            return Instant.parse(t).toEpochMilli();
        } catch (DateTimeParseException e) {
            // An offset instead of Z ("+00:00"): ISO_INSTANT takes only Z
            // before Java 12, which older Android follows.
            try {
                return OffsetDateTime.parse(t).toInstant().toEpochMilli();
            } catch (DateTimeParseException e2) {
                return Long.MIN_VALUE;
            }
        }
    }
}
