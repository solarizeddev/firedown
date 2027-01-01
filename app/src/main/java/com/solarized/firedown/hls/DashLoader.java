package com.solarized.firedown.hls;

import androidx.annotation.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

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
            if (vFile && aFile) {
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
            if (a.singleFile()) {
                Split split = split(a, period);
                segs = split.segments;
                initUrl = split.initUrl;
                initOffset = split.initOffset;
                initLength = split.initLength;
            }
            HlsMediaPlaylist.InitSection init = initUrl != null
                    ? new HlsMediaPlaylist.InitSection(initUrl, initOffset, initLength, null, sequence) : null;
            for (DashManifest.Seg s : segs) {
                long start = period.startUs + s.startUs;
                segments.add(new HlsMediaPlaylist.Segment(s.url, s.durationUs, start, sequence++,
                        period.index, s.offset, s.length, null, init, false, HlsMediaPlaylist.NO_DATE, s.optional));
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

    private static final class Split {
        final List<DashManifest.Seg> segments;
        @Nullable final String initUrl;
        final long initOffset;
        final long initLength;

        Split(List<DashManifest.Seg> segments, @Nullable String initUrl, long initOffset, long initLength) {
            this.segments = segments;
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
        return new Split(segs, initUrl, initOffset, initLength);
    }

    /**
     * A sidx box's references as byte-range segments ({@code at}: where the box
     * starts in the file), or null when it is not a sidx, points at other sidx
     * boxes, or is cut short.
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
            out.add(new DashManifest.Seg(url, offset, refSize, DashManifest.ticksToUs(t - earliest, timescale),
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
}
