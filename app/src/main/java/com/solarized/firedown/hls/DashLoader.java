package com.solarized.firedown.hls;

import androidx.annotation.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The chosen Representations of a DASH manifest as finished playlists
 * ({@link HlsMediaPlaylist#finished}) for {@link HlsDownloader#download} and
 * {@link HlsDownloader#downloadPair}: each Period a discontinuity sequence,
 * each segment its URL and byte range, the Initialization its init section.
 *
 * <p>A SegmentBase file is split by its sidx: read from the index range the
 * manifest states, else looked for in the file's first 64 KB. A file with no
 * sidx, or whose sidx points at other sidx boxes, or a WebM file (its index is
 * Cues, not a sidx), is one segment read as a stream, the way a single file is
 * ({@link HlsDownloader#downloadFile}).
 */
public final class DashLoader {

    /** What of a file is read to look for a sidx the manifest does not point at. */
    static final int SIDX_SEARCH_BYTES = 64 << 10;

    private final HlsDownloader downloader;

    public DashLoader(HlsDownloader downloader) {
        this.downloader = downloader;
    }

    /** How a chosen set of Representations is downloaded. */
    public static final class Plan {
        /** Whole files: the two-file merge ({@link TrackMerger}), or one file alone. */
        @Nullable public final String videoFile;
        @Nullable public final String audioFile;
        /** Segments: {@link HlsDownloader#download} or {@link HlsDownloader#downloadPair}. */
        @Nullable public final HlsMediaPlaylist video;
        @Nullable public final HlsMediaPlaylist audio;

        Plan(@Nullable String videoFile, @Nullable String audioFile,
             @Nullable HlsMediaPlaylist video, @Nullable HlsMediaPlaylist audio) {
            this.videoFile = videoFile;
            this.audioFile = audioFile;
            this.video = video;
            this.audio = audio;
        }

        public boolean files() {
            return videoFile != null || audioFile != null;
        }
    }

    /**
     * A single Period whose chosen Representations are each one file
     * (SegmentBase) is downloaded as files, through the two-file merge, which
     * reads MP4, WebM and the rest by range (the HLS segment reader does not
     * take WebM). Anything else becomes playlists.
     */
    public Plan plan(DashManifest m, DashResolver.Choice c) throws IOException, HlsUnsupportedException {
        if (m.periods.size() == 1) {
            DashManifest.Representation v = c.video != null ? c.video.get(0) : null;
            DashManifest.Representation a = c.audio != null ? c.audio.get(0) : null;
            boolean vFile = v == null || DashManifest.addressing(v).singleFile();
            boolean aFile = a == null || DashManifest.addressing(a).singleFile();
            // A ClearKey track is decrypted by the segment reader: its
            // single file is split by its sidx, as for several Periods.
            boolean clearKey = (v != null && (v.clearKeyUrl != null || v.pageKeyed))
                    || (a != null && (a.clearKeyUrl != null || a.pageKeyed));
            if (vFile && aFile && !clearKey) {
                return new Plan(v != null ? v.baseUrl : null, a != null ? a.baseUrl : null, null, null);
            }
        }
        HlsMediaPlaylist video = c.video != null ? playlist(m, c.video) : null;
        HlsMediaPlaylist audio = c.audio != null ? playlist(m, c.audio) : null;
        return new Plan(null, null, video, audio);
    }

    /**
     * One track's playlist: {@code reps} has one entry per Period (null where
     * the Period has no such track).
     */
    public HlsMediaPlaylist playlist(DashManifest m, List<DashManifest.Representation> reps)
            throws IOException, HlsUnsupportedException {
        List<HlsMediaPlaylist.Segment> segments = new ArrayList<>();
        long sequence = 0;
        long target = 0;
        long end = 0;
        for (int i = 0; i < reps.size(); i++) {
            DashManifest.Representation r = reps.get(i);
            if (r == null) {
                continue;
            }
            DashManifest.Period period = m.periods.get(i);
            DashManifest.Addressing a = DashManifest.addressing(r);
            List<DashManifest.Seg> segs = a.segments;
            String initUrl = a.initUrl;
            long initOffset = a.initOffset;
            long initLength = a.initLength;
            long pto = DashManifest.ptoUs(r);
            long periodDuration = periodDurationUs(m, period);
            if (a.singleFile()) {
                Split split = split(a, period);
                segs = split.mediaTimed ? inPeriod(split.segments, pto, periodDuration) : split.segments;
                initUrl = split.initUrl;
                initOffset = split.initOffset;
                initLength = split.initLength;
            }
            HlsMediaPlaylist.InitSection init = initUrl != null
                    ? new HlsMediaPlaylist.InitSection(initUrl, initOffset, initLength, null, sequence) : null;
            HlsMediaPlaylist.Key key = clearKey(r, period);
            for (DashManifest.Seg s : segs) {
                long start = period.startUs + s.startUs;
                segments.add(new HlsMediaPlaylist.Segment(s.url, s.durationUs, start, sequence++,
                        period.index, s.offset, s.length, key, init, false, HlsMediaPlaylist.NO_DATE, s.optional,
                        null, false, true, pto, periodDuration));
                target = Math.max(target, s.durationUs);
                end = Math.max(end, start + s.durationUs);
            }
        }
        if (segments.isEmpty()) {
            throw new IOException("the DASH representation lists no segment");
        }
        long duration = m.durationUs > 0 ? m.durationUs : end;
        return HlsMediaPlaylist.finished(segments, duration, target);
    }

    /**
     * What a live manifest's playlists carry from one reload to the next: the
     * clock ({@link DashManifest#addressing(DashManifest.Representation, long, long)}),
     * a number per Period that only grows (Periods slide out of the manifest,
     * so their index there moves), and each lane's nominal segment length.
     */
    public static final class Live {
        /** Presentation time now, µs since availabilityStartTime, or {@link DashManifest#NOT_LIVE}. */
        public long nowUs = DashManifest.NOT_LIVE;
        public long timeShiftUs = -1;
        /**
         * Where the recording ends: the start of the first Period this cannot
         * read ({@link DashResolver.Choice#endPeriod}), -1 when none. Once the
         * clock passes it every earlier segment is listed and the playlist is
         * finished.
         */
        public long endUs = -1;
        /** The newest 4096 Periods: hours of ad breaks, the oldest long gone from every manifest. */
        private final Map<String, Integer> periods = new LinkedHashMap<String, Integer>(64, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
                return size() > 4096;
            }
        };
        private int nextPeriod;
        final long[] nominalUs = new long[2];

        /** The Period's discontinuity sequence: its number the first time it was seen, for good. */
        public int sequenceOf(DashManifest.Period p) {
            String key = DashManifest.periodKey(p);
            Integer n = periods.get(key);
            if (n == null) {
                n = nextPeriod++;
                periods.put(key, n);
            }
            return n;
        }

        /** A copy to build a trial playlist with: numbering Periods in it changes nothing here. */
        Live copy() {
            Live c = new Live();
            c.nowUs = nowUs;
            c.timeShiftUs = timeShiftUs;
            c.endUs = endUs;
            c.periods.putAll(periods);
            c.nextPeriod = nextPeriod;
            c.nominalUs[0] = nominalUs[0];
            c.nominalUs[1] = nominalUs[1];
            return c;
        }

        /**
         * Numbers the manifest's Periods in its order, before any lane is
         * built: a Period with sound and no picture must not be numbered in
         * the audio lane's pass, after later ones the video lane numbered.
         */
        public void numberPeriods(DashManifest m) {
            for (DashManifest.Period p : m.periods) {
                sequenceOf(p);
            }
        }
    }

    /**
     * One lane of a live manifest as a live playlist ({@link HlsMediaPlaylist#live}),
     * or a finished one when the manifest has turned static. Each segment is
     * named by its Period and its start ({@link HlsMediaPlaylist.Segment#id}),
     * never its URL, which a server may sign anew on every reload; its media
     * sequence and wall-clock date come from its start, so they run on across
     * Periods.
     */
    public HlsMediaPlaylist livePlaylist(DashManifest m, @Nullable List<DashManifest.Representation> reps, Live live,
                                  int lane) throws IOException, HlsUnsupportedException {
        List<HlsMediaPlaylist.Segment> segments = new ArrayList<>();
        long target = live.nominalUs[lane];
        boolean finished = !m.dynamic;
        if (reps != null) {
            for (int i = 0; i < reps.size(); i++) {
                DashManifest.Representation r = reps.get(i);
                if (r == null) {
                    continue;
                }
                DashManifest.Period period = m.periods.get(i);
                DashManifest.Addressing a;
                if (finished) {
                    try {
                        a = DashManifest.addressing(r);
                    } catch (IOException e) {
                        // Too long to list whole (an epoch start), or of unknown
                        // length: read by the clock, every segment of a Period
                        // that has ended counted as there.
                        long at = live.nowUs;
                        if (period.durationUs >= 0) {
                            at = Math.max(at, period.startUs + period.durationUs + DashManifest.LIVE_MARGIN_US);
                        }
                        a = DashManifest.addressing(r, at, live.timeShiftUs);
                    }
                } else {
                    a = DashManifest.addressing(r, live.nowUs, live.timeShiftUs);
                }
                if (a.singleFile()) {
                    throw new HlsUnsupportedException("a live SegmentBase representation");
                }
                int sequence = live.sequenceOf(period);
                String key = DashManifest.periodKey(period);
                // Named by Period and representation: a re-signed URL is the same section.
                HlsMediaPlaylist.InitSection init = a.initUrl != null
                        ? new HlsMediaPlaylist.InitSection(a.initUrl, a.initOffset, a.initLength, null, 0,
                        key + "/" + r.id + "/init") : null;
                long periodDuration = periodDurationUs(m, period);
                long pto = DashManifest.ptoUs(r);
                HlsMediaPlaylist.Key segKey = clearKey(r, period);
                for (DashManifest.Seg s : a.segments) {
                    long start = period.startUs + s.startUs;
                    if (live.nominalUs[lane] <= 0) {
                        live.nominalUs[lane] = Math.max(1, s.durationUs);
                    }
                    long nominal = live.nominalUs[lane];
                    long number = Math.round(start / (double) nominal);
                    long date = m.availabilityStartMs != DashManifest.NOT_LIVE
                            ? m.availabilityStartMs + start / 1000 : HlsMediaPlaylist.NO_DATE;
                    segments.add(new HlsMediaPlaylist.Segment(s.url, s.durationUs, start, number, sequence,
                            s.offset, s.length, segKey, init, false, date, s.optional,
                            key + "@" + Math.round(start / 1000.0), s.computed, true, pto, periodDuration));
                    target = Math.max(target, s.durationUs);
                }
            }
        }
        if (target <= 0) {
            target = 2_000_000;
        }
        long duration = finished && m.durationUs > 0 ? m.durationUs : -1;
        if (!finished && live.endUs >= 0 && live.nowUs != DashManifest.NOT_LIVE
                && live.nowUs >= live.endUs + DashManifest.LIVE_MARGIN_US) {
            // Every segment before the Period that cannot be read is listed: the end.
            return HlsMediaPlaylist.finished(segments, -1, target);
        }
        return finished ? HlsMediaPlaylist.finished(segments, duration, target)
                : HlsMediaPlaylist.live(segments, duration, target);
    }

    /**
     * How long a Period lasts, where that matters: at a join, so the sound
     * past it does not push the next Period's picture later. The last
     * Period's is -1 (nothing follows it: its tail is kept, as FFmpeg keeps
     * it), and so is one that states none.
     */
    static long periodDurationUs(DashManifest m, DashManifest.Period period) {
        boolean last = period.index == m.periods.size() - 1;
        if (last || period.durationUs <= 0) {
            return -1;
        }
        return period.durationUs;
    }

    /**
     * The sidx references a Period plays: the media of [pto, pto + duration)
     * ({@code duration} -1: to the end), placed at their presentation time in
     * the Period. Several Periods can share one file, each playing a part of
     * it (a programme split by ad breaks); downloading the whole file for each
     * fetched it once per Period, the samples outside dropped by the remuxer's
     * Period window. Nothing is dropped when no reference overlaps (a PTO the
     * index does not reach): the file is then read whole, as before.
     */
    static List<DashManifest.Seg> inPeriod(List<DashManifest.Seg> segs, long ptoUs, long durationUs) {
        List<DashManifest.Seg> out = new ArrayList<>();
        for (DashManifest.Seg s : segs) {
            long end = s.startUs + s.durationUs;
            // A reference that reaches into the Period by under a millisecond
            // is the previous part: the PTO and the index come from different
            // timescales, and a rounded PTO lands a few µs off the cut.
            if (end <= ptoUs + EDGE_US || (durationUs > 0 && s.startUs >= ptoUs + durationUs - EDGE_US)) {
                continue;
            }
            out.add(new DashManifest.Seg(s.url, s.offset, s.length, s.startUs - ptoUs, s.durationUs, s.optional));
        }
        if (!out.isEmpty() || segs.isEmpty()) {
            return out.isEmpty() ? segs : out;
        }
        // No reference in the window (a PTO the index does not reach): the
        // whole file, placed from its first reference, as before.
        long first = segs.get(0).startUs;
        for (DashManifest.Seg s : segs) {
            out.add(new DashManifest.Seg(s.url, s.offset, s.length, s.startUs - first, s.durationUs, s.optional));
        }
        return out;
    }

    /** How far a reference may reach past a Period's edge and still belong to the next part. */
    static final long EDGE_US = 1000;

    private static final class Split {
        final List<DashManifest.Seg> segments;
        /** The segments' times are media times (a sidx), not times in the Period. */
        final boolean mediaTimed;
        @Nullable final String initUrl;
        final long initOffset;
        final long initLength;

        Split(List<DashManifest.Seg> segments, @Nullable String initUrl, long initOffset, long initLength) {
            this(segments, false, initUrl, initOffset, initLength);
        }

        Split(List<DashManifest.Seg> segments, boolean mediaTimed, @Nullable String initUrl, long initOffset,
                long initLength) {
            this.segments = segments;
            this.mediaTimed = mediaTimed;
            this.initUrl = initUrl;
            this.initOffset = initOffset;
            this.initLength = initLength;
        }
    }

    /** A SegmentBase file as byte-range segments, else as one whole segment. */
    private Split split(DashManifest.Addressing a, DashManifest.Period period) throws IOException {
        String url = a.fileUrl;
        long periodUs = Math.max(0, period.durationUs);
        List<DashManifest.Seg> whole = new ArrayList<>();
        whole.add(new DashManifest.Seg(url, 0, -1, 0, periodUs, false));
        byte[] index;
        long indexAt;
        long initOffset = a.initOffset;
        long initLength = a.initLength;
        if (a.indexLength > 0) {
            index = downloader.fetchRange(url, a.indexOffset, a.indexLength);
            indexAt = a.indexOffset;
        } else {
            byte[] head = downloader.fetchRange(url, 0, SIDX_SEARCH_BYTES);
            if (head.length >= 4 && (head[0] & 0xFF) == 0x1A && (head[1] & 0xFF) == 0x45
                    && (head[2] & 0xFF) == 0xDF && (head[3] & 0xFF) == 0xA3) {
                return new Split(whole, null, 0, -1); // WebM: its index is Cues
            }
            long at = findTopLevel(head, "sidx");
            if (at < 0) {
                return new Split(whole, null, 0, -1);
            }
            index = Arrays.copyOfRange(head, (int) at, head.length);
            indexAt = at;
            if (a.initUrl == null) {
                initOffset = 0;
                initLength = at;
            }
        }
        if (index.length >= 4 && (index[0] & 0xFF) == 0x1A && (index[1] & 0xFF) == 0x45) {
            return new Split(whole, null, 0, -1);
        }
        List<DashManifest.Seg> segs = parseSidx(index, indexAt, url);
        if (segs == null) {
            return new Split(whole, null, 0, -1);
        }
        String initUrl = a.initUrl != null ? a.initUrl : url;
        if (initLength <= 0) {
            // No init range stated: everything before the index (ftyp + moov).
            initOffset = 0;
            initLength = indexAt;
        }
        return new Split(segs, true, initUrl, initOffset, initLength);
    }

    /**
     * A sidx box's references as byte-range segments ({@code at}: where the box
     * starts in the file), or null when it is not a sidx, points at other sidx
     * boxes, or is cut short. Their times are media times, from the
     * index's earliest presentation time on.
     */
    @Nullable
    static List<DashManifest.Seg> parseSidx(byte[] b, long at, String url) {
        if (b.length < 32 || !type(b, 4).equals("sidx")) {
            return null;
        }
        long size = u32(b, 0);
        int version = b[8] & 0xFF;
        long timescale = u32(b, 16);
        int p = 20;
        long earliest;
        long firstOffset;
        if (version == 0) {
            earliest = u32(b, p);
            firstOffset = u32(b, p + 4);
            p += 8;
        } else {
            if (b.length < p + 16) {
                return null;
            }
            earliest = u64(b, p);
            firstOffset = u64(b, p + 8);
            p += 16;
        }
        int count = ((b[p + 2] & 0xFF) << 8) | (b[p + 3] & 0xFF);
        p += 4;
        if (timescale <= 0 || b.length < p + (long) count * 12 || size < p + (long) count * 12) {
            return null;
        }
        List<DashManifest.Seg> out = new ArrayList<>();
        long offset = at + size + firstOffset;
        long t = earliest;
        for (int i = 0; i < count; i++) {
            long word = u32(b, p);
            if ((word & 0x80000000L) != 0) {
                return null; // a reference to another sidx
            }
            long refSize = word & 0x7FFFFFFFL;
            long d = u32(b, p + 4);
            out.add(new DashManifest.Seg(url, offset, refSize, DashManifest.ticksToUs(t, timescale),
                    DashManifest.ticksToUs(d, timescale), false));
            offset += refSize;
            t += d;
            p += 12;
        }
        return out.isEmpty() ? null : out;
    }

    /** The offset of the first top-level box of this type in {@code b}, or -1. */
    static long findTopLevel(byte[] b, String type) {
        long p = 0;
        while (p + 8 <= b.length) {
            long size = u32(b, (int) p);
            String t = type(b, (int) p + 4);
            if (size == 1 && p + 16 <= b.length) {
                size = u64(b, (int) p + 8);
            }
            if (t.equals(type)) {
                return p;
            }
            if (size < 8) {
                return -1;
            }
            p += size;
        }
        return -1;
    }

    private static String type(byte[] b, int off) {
        if (off + 4 > b.length) {
            return "";
        }
        return new String(b, off, 4, StandardCharsets.ISO_8859_1);
    }

    private static long u32(byte[] b, int off) {
        return ((b[off] & 0xFFL) << 24) | ((b[off + 1] & 0xFFL) << 16) | ((b[off + 2] & 0xFFL) << 8) | (b[off + 3] & 0xFFL);
    }

    private static long u64(byte[] b, int off) {
        return (u32(b, off) << 32) | u32(b, off + 4);
    }

    /** A ClearKey track's key (its license URL and stated KIDs), or null. */
    @Nullable
    private static HlsMediaPlaylist.Key clearKey(DashManifest.Representation r, DashManifest.Period period) {
        return r.clearKeyUrl != null
                ? HlsMediaPlaylist.Key.dashClearKey(r.clearKeyUrl, r.defaultKids, period.manifestUrl) : null;
    }
}
