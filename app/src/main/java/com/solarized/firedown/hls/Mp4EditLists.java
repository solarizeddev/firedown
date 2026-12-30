package com.solarized.firedown.hls;

import java.nio.charset.StandardCharsets;

/**
 * The presentation offset each track's edit list (ISO 14496-12 8.6.6) gives,
 * read from an fMP4 init section.
 *
 * <p>Media3's fragmented-MP4 extractor applies an edit list only when it has
 * exactly one entry. FFmpeg (and others) write two: an empty edit (the track
 * starts later) and then the media start (skip the B-frame delay). Ignored,
 * that shifts audio against video by tens of milliseconds. So the remuxer
 * tells the extractor to ignore edit lists and applies this offset itself:
 * the sum of the leading empty edits minus the first media time.
 */
final class Mp4EditLists {

    /** Offsets for the first video and the first audio track, in microseconds. */
    long videoOffsetUs;
    long audioOffsetUs;

    private Mp4EditLists() {}

    static Mp4EditLists parse(byte[] init) {
        Mp4EditLists out = new Mp4EditLists();
        int moov = find(init, 0, init.length, "moov");
        if (moov < 0) {
            return out;
        }
        int moovEnd = moov + (int) size(init, moov);
        long movieTimescale = 1000;
        int mvhd = find(init, moov + 8, moovEnd, "mvhd");
        if (mvhd >= 0) {
            int version = init[mvhd + 8] & 0xFF;
            int ts = mvhd + 8 + 4 + (version == 1 ? 16 : 8);
            if (ts + 4 <= moovEnd) {
                movieTimescale = u32(init, ts);
            }
        }
        boolean videoDone = false;
        boolean audioDone = false;
        int p = moov + 8;
        while (p + 8 <= moovEnd) {
            long sz = size(init, p);
            if (sz < 8 || p + sz > moovEnd) {
                break;
            }
            if (type(init, p).equals("trak")) {
                int end = p + (int) sz;
                String handler = handler(init, p + 8, end);
                long trackTimescale = mediaTimescale(init, p + 8, end);
                long offset = offsetUs(init, p + 8, end, movieTimescale, trackTimescale);
                if ("vide".equals(handler) && !videoDone) {
                    out.videoOffsetUs = offset;
                    videoDone = true;
                } else if ("soun".equals(handler) && !audioDone) {
                    out.audioOffsetUs = offset;
                    audioDone = true;
                }
            }
            p += (int) sz;
        }
        return out;
    }

    private static long offsetUs(byte[] b, int start, int end, long movieTs, long trackTs) {
        int edts = find(b, start, end, "edts");
        if (edts < 0 || movieTs <= 0 || trackTs <= 0) {
            return 0;
        }
        int elst = find(b, edts + 8, edts + (int) size(b, edts), "elst");
        if (elst < 0) {
            return 0;
        }
        int version = b[elst + 8] & 0xFF;
        int count = (int) u32(b, elst + 12);
        int q = elst + 16;
        int boxEnd = elst + (int) size(b, elst);
        long emptyUs = 0;
        for (int i = 0; i < count; i++) {
            long duration;
            long mediaTime;
            if (version == 1) {
                if (q + 20 > boxEnd) {
                    return 0;
                }
                duration = u64(b, q);
                mediaTime = u64(b, q + 8);
                q += 20;
            } else {
                if (q + 12 > boxEnd) {
                    return 0;
                }
                duration = u32(b, q);
                mediaTime = (int) u32(b, q + 4);
                q += 12;
            }
            if (mediaTime == -1) {
                emptyUs += duration * 1_000_000L / movieTs;
            } else {
                return emptyUs - mediaTime * 1_000_000L / trackTs;
            }
        }
        return emptyUs;
    }

    private static String handler(byte[] b, int start, int end) {
        int mdia = find(b, start, end, "mdia");
        if (mdia < 0) {
            return null;
        }
        int hdlr = find(b, mdia + 8, mdia + (int) size(b, mdia), "hdlr");
        if (hdlr < 0 || hdlr + 20 > b.length) {
            return null;
        }
        return new String(b, hdlr + 16, 4, StandardCharsets.ISO_8859_1);
    }

    private static long mediaTimescale(byte[] b, int start, int end) {
        int mdia = find(b, start, end, "mdia");
        if (mdia < 0) {
            return 0;
        }
        int mdhd = find(b, mdia + 8, mdia + (int) size(b, mdia), "mdhd");
        if (mdhd < 0) {
            return 0;
        }
        int version = b[mdhd + 8] & 0xFF;
        int ts = mdhd + 12 + (version == 1 ? 16 : 8);
        return ts + 4 <= b.length ? u32(b, ts) : 0;
    }

    /** The offset of the first box of {@code type} among the siblings in [start, end), or -1. */
    private static int find(byte[] b, int start, int end, String type) {
        int p = start;
        while (p + 8 <= end && p + 8 <= b.length) {
            long sz = size(b, p);
            if (sz < 8 || p + sz > end) {
                return -1;
            }
            if (type(b, p).equals(type)) {
                return p;
            }
            p += (int) sz;
        }
        return -1;
    }

    private static long size(byte[] b, int p) {
        long s = u32(b, p);
        if (s == 1 && p + 16 <= b.length) {
            return u64(b, p + 8);
        }
        return s;
    }

    private static String type(byte[] b, int p) {
        return new String(b, p + 4, 4, StandardCharsets.ISO_8859_1);
    }

    private static long u32(byte[] b, int p) {
        return ((b[p] & 0xFFL) << 24) | ((b[p + 1] & 0xFFL) << 16) | ((b[p + 2] & 0xFFL) << 8) | (b[p + 3] & 0xFFL);
    }

    private static long u64(byte[] b, int p) {
        return (u32(b, p) << 32) | u32(b, p + 4);
    }
}
