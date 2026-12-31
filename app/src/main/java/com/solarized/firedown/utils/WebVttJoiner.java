package com.solarized.firedown.utils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Joins an HLS subtitle rendition's WebVTT pieces into one file whose times
 * start with the video.
 *
 * <p>Each piece states where its clock stands on the stream's
 * ({@code X-TIMESTAMP-MAP=LOCAL:…,MPEGTS:…}), and the stream's own clock starts
 * anywhere (Kick: 62 s in). The first piece's map is where the video starts;
 * every later one is read against it. After a discontinuity the stream's clock
 * may start anew: a new map there counts from the piece's place in the
 * playlist. A piece without a map has LOCAL 0 at MPEGTS 0. A clock may also
 * start anew without a word (a stitched ad packaged on its own), and the first
 * piece may be missing; the piece's place decides then: its first cue belongs
 * inside its own stretch of the playlist.
 *
 * <p>A cue that spans two pieces is in both, whole or cut at the border: it is
 * written once. Style and region blocks are kept, each once.
 *
 * <p>Pure Java, so the JVM tests run it.
 */
public final class WebVttJoiner {

    private static final Pattern MAP = Pattern.compile("^X-TIMESTAMP-MAP\\s*=\\s*(.*)$");
    private static final Pattern LOCAL = Pattern.compile("LOCAL:\\s*([\\d:.]+)");
    private static final Pattern MPEGTS = Pattern.compile("MPEGTS:\\s*(\\d+)");
    private static final Pattern TIMING = Pattern.compile(
            "^((?:\\d+:)?\\d{1,2}:\\d{2}[.,]\\d{1,3})\\s+-->\\s+((?:\\d+:)?\\d{1,2}:\\d{2}[.,]\\d{1,3})(.*)$");

    /** The MPEG-TS clock counts to 2^33 and starts over. */
    private static final long WRAP = 1L << 33;
    /** How many cues back a repeated one is looked for: those on screen together. */
    private static final int LOOK_BACK = 32;

    private static final class Cue {
        long startMs;
        long endMs;
        String settings;
        String text;
    }

    private final Set<String> mBlocks = new LinkedHashSet<>();
    private final List<Cue> mCues = new ArrayList<>();

    private boolean mStarted;
    /** The map of the clock in force: its LOCAL and MPEGTS, and the file time it stands at. */
    private long mBaseLocalMs;
    private long mBaseTs;
    private long mBaseAtMs;

    /**
     * @param text          the piece's body; null or empty for one that is missing
     * @param startMs       where the piece begins in the playlist
     * @param lengthMs      how long it is there
     * @param discontinuity whether an EXT-X-DISCONTINUITY precedes it
     */
    public void add(String text, long startMs, long lengthMs, boolean discontinuity) {
        if (text == null || text.isEmpty()) return;
        String[] blocks = strip(text.replace("\uFEFF", "").replace("\r\n", "\n").replace('\r', '\n'))
                .split("\n{2,}");
        if (!blocks[0].trim().startsWith("WEBVTT")) return;

        long localMs = 0;
        long ts = 0;
        for (String line : blocks[0].split("\n")) {
            Matcher map = MAP.matcher(line.trim());
            if (!map.matches()) continue;
            Matcher local = LOCAL.matcher(map.group(1));
            Matcher mpegts = MPEGTS.matcher(map.group(1));
            if (local.find() && mpegts.find()) {
                localMs = parseTime(local.group(1));
                ts = Long.parseLong(mpegts.group(1)) % WRAP;
            }
        }
        boolean sameMap = mStarted && localMs == mBaseLocalMs && ts == mBaseTs;
        if (!mStarted || (discontinuity && !sameMap)) {
            mBaseLocalMs = localMs;
            mBaseTs = ts;
            mBaseAtMs = mStarted ? startMs : 0;
            mStarted = true;
        }
        long shift = shift(localMs, ts);
        Cue first = firstCue(blocks);
        if (first != null && !inside(first, shift, startMs, lengthMs)
                && inside(first, startMs - localMs, startMs, lengthMs)) {
            mBaseLocalMs = localMs;
            mBaseTs = ts;
            mBaseAtMs = startMs;
            shift = startMs - localMs;
        }

        for (int i = 1; i < blocks.length; i++) {
            addBlock(blocks[i], shift);
        }
    }

    /** From this piece's clock to the file's. */
    private long shift(long localMs, long ts) {
        long ticks = ts - mBaseTs;
        if (ticks > WRAP / 2) ticks -= WRAP;
        if (ticks < -WRAP / 2) ticks += WRAP;
        return mBaseAtMs - localMs + Math.round(ticks / 90d);
    }

    /** Whether the cue, moved so, is on screen during the piece (a second to spare). */
    private static boolean inside(Cue cue, long shift, long startMs, long lengthMs) {
        return cue.startMs + shift < startMs + lengthMs + 1000 && cue.endMs + shift > startMs - 1000;
    }

    private static Cue firstCue(String[] blocks) {
        for (int i = 1; i < blocks.length; i++) {
            Cue cue = parseCue(strip(blocks[i]));
            if (cue != null) return cue;
        }
        return null;
    }

    private void addBlock(String block, long shift) {
        String trimmed = strip(block);
        if (trimmed.isEmpty() || trimmed.startsWith("NOTE")) return;
        if (trimmed.startsWith("STYLE") || trimmed.startsWith("REGION")) {
            mBlocks.add(trimmed);
            return;
        }
        Cue cue = parseCue(trimmed);
        if (cue == null) return;
        cue.startMs = Math.max(0, cue.startMs + shift);
        cue.endMs += shift;
        if (cue.endMs > cue.startMs) addCue(cue);
    }

    /** A block's cue on its piece's own clock; null for one with no timing or no text. */
    private static Cue parseCue(String block) {
        if (block.startsWith("NOTE") || block.startsWith("STYLE") || block.startsWith("REGION")) return null;
        String[] lines = block.split("\n");
        // The timing is the first line, or the second after an identifier.
        for (int i = 0; i < Math.min(2, lines.length); i++) {
            Matcher m = TIMING.matcher(lines[i].trim());
            if (!m.matches()) continue;
            Cue cue = new Cue();
            cue.startMs = parseTime(m.group(1));
            cue.endMs = parseTime(m.group(2));
            cue.settings = m.group(3).trim();
            StringBuilder text = new StringBuilder();
            for (int j = i + 1; j < lines.length; j++) {
                if (j > i + 1) text.append('\n');
                text.append(lines[j]);
            }
            cue.text = text.toString();
            return cue.text.trim().isEmpty() ? null : cue;
        }
        return null;
    }

    private void addCue(Cue cue) {
        for (int i = mCues.size() - 1; i >= Math.max(0, mCues.size() - LOOK_BACK); i--) {
            Cue held = mCues.get(i);
            if (held.text.equals(cue.text) && held.settings.equals(cue.settings)
                    && cue.startMs <= held.endMs && cue.endMs >= held.startMs) {
                held.startMs = Math.min(held.startMs, cue.startMs);
                held.endMs = Math.max(held.endMs, cue.endMs);
                return;
            }
        }
        mCues.add(cue);
    }

    public int cueCount() {
        return mCues.size();
    }

    /** The whole file. */
    public String build() {
        StringBuilder out = new StringBuilder("WEBVTT\n\n");
        for (String block : mBlocks) {
            out.append(block).append("\n\n");
        }
        mCues.sort((a, b) -> Long.compare(a.startMs, b.startMs));
        for (Cue cue : mCues) {
            out.append(formatTime(cue.startMs)).append(" --> ").append(formatTime(cue.endMs));
            if (!cue.settings.isEmpty()) out.append(' ').append(cue.settings);
            out.append('\n').append(cue.text).append("\n\n");
        }
        return out.toString();
    }

    /** Blank lines around a block only: a cue's own indentation is its text's. */
    private static String strip(String block) {
        int from = 0;
        int to = block.length();
        while (from < to && block.charAt(from) == '\n') from++;
        while (to > from && Character.isWhitespace(block.charAt(to - 1))) to--;
        return block.substring(from, to);
    }

    static long parseTime(String time) {
        String[] parts = time.replace(',', '.').split(":");
        double seconds = 0;
        for (String part : parts) {
            seconds = seconds * 60 + (part.isEmpty() ? 0 : Double.parseDouble(part));
        }
        return Math.round(seconds * 1000);
    }

    static String formatTime(long ms) {
        return String.format(Locale.ROOT, "%02d:%02d:%02d.%03d",
                ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000);
    }
}
