package com.solarized.firedown.hls;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * A fragmented MP4's duration when it states none (no {@code mehd}, no
 * {@code sidx}): its fragments read one after another, as FFmpeg's mov
 * demuxer does on a seekable input. Each {@code moof}'s track runs give the
 * end of its media ({@code tfdt} plus the sample durations, the track's
 * {@code trex} or {@code tfhd} default where a run states none); the longest
 * track, from its first sample, is the duration.
 *
 * <p>Only the boxes' headers and the small {@code moof}s are read: an
 * {@code mdat} is skipped (a seek on the phone; over HTTP a new ranged
 * request, or read through when it is short). Past the byte or request
 * budget the rest is estimated from what was read: media time per byte, times
 * the file's length.
 */
final class FragmentDuration {

    /** A moof larger than this is not one (a cut or misread file). */
    private static final int MAX_MOOF = 4 << 20;
    /** A moov larger than this is read no further (a fragmented one is small). */
    private static final int MAX_MOOV = 8 << 20;
    /** More track ids than this is not a real file (each traf can name a new one). */
    private static final int MAX_TRACKS = 64;

    private static final class TrackTime {
        long timescale;
        long defaultDuration;
        long first = -1;
        long end;
    }

    private FragmentDuration() {}

    /**
     * The duration in microseconds, or 0 when it cannot be told.
     *
     * @param budget     bytes this may read before estimating the rest
     * @param maxOpens   new positions this may open before estimating
     */
    static long of(TrackBytes r, long length, long budget, int maxOpens) throws IOException {
        return of(r, length, budget, maxOpens, () -> false);
    }

    /** As above, stopping (with the estimate) once {@code stop} says so. */
    static long of(TrackBytes r, long length, long budget, int maxOpens, BooleanSupplier stop)
            throws IOException {
        Map<Long, TrackTime> tracks = new HashMap<>();
        long p = 0;
        long startRead = r.bytesRead();
        int opens = 0;
        long lastMoofEndPos = 0;
        byte[] h = new byte[16];
        r.open(0);
        opens++;
        while (length < 0 || p + 8 <= length) {
            if (stop.getAsBoolean() || tracks.size() > MAX_TRACKS) {
                break;
            }
            if (r.position() != p) {
                long gap = p - r.position();
                if (gap > 0 && gap < MediaProbe.SKIP_LIMIT) {
                    skip(r, gap);
                } else {
                    if (++opens > maxOpens) {
                        break;
                    }
                    r.open(p);
                }
            }
            if (r.bytesRead() - startRead > budget) {
                break;
            }
            if (!readFully(r, h, 0, 8)) {
                break;
            }
            long size = u32(h, 0);
            String type = new String(h, 4, 4, StandardCharsets.ISO_8859_1);
            int header = 8;
            if (size == 1) {
                if (!readFully(r, h, 8, 8)) {
                    break;
                }
                size = u64(h, 8);
                header = 16;
            } else if (size == 0) {
                if (length < 0) {
                    break;
                }
                size = length - p;
            }
            if (size < header) {
                break;
            }
            if (type.equals("moov") && size <= MAX_MOOV) {
                byte[] box = new byte[(int) (size - header)];
                if (!readFully(r, box, 0, box.length)) {
                    break;
                }
                moov(box, tracks);
            } else if (type.equals("moof") && size <= MAX_MOOF) {
                byte[] box = new byte[(int) (size - header)];
                if (!readFully(r, box, 0, box.length)) {
                    break;
                }
                moof(box, tracks);
                lastMoofEndPos = p + size;
            }
            p += size;
        }
        long best = 0;
        for (TrackTime t : tracks.values()) {
            if (t.timescale <= 0 || t.first < 0) {
                continue;
            }
            best = Math.max(best, (t.end - t.first) * 1_000_000L / t.timescale);
        }
        boolean whole = length >= 0 && p + 8 > length;
        if (!whole && best > 0 && length > 0 && lastMoofEndPos > 0) {
            // Stopped early: the media time read so far, scaled to the file.
            best = (long) (best * ((double) length / Math.max(1, p)));
        }
        return best;
    }

    /** The moov's track timescales ({@code mdhd}) and default durations ({@code trex}). */
    static void moov(byte[] b, Map<Long, TrackTime> tracks) {
        int p = 0;
        while (p + 8 <= b.length) {
            long size = u32(b, p);
            String type = fourcc(b, p + 4);
            if (size < 8 || p + size > b.length) {
                return;
            }
            if (type.equals("trak")) {
                trak(b, p + 8, (int) (p + size), tracks);
            } else if (type.equals("mvex")) {
                int q = p + 8;
                while (q + 8 <= p + size) {
                    long s = u32(b, q);
                    if (s < 8) {
                        break;
                    }
                    if (fourcc(b, q + 4).equals("trex") && q + 24 <= b.length) {
                        long id = u32(b, q + 12);
                        track(tracks, id).defaultDuration = u32(b, q + 20);
                    }
                    q += s;
                }
            }
            p += size;
        }
    }

    private static void trak(byte[] b, int start, int end, Map<Long, TrackTime> tracks) {
        long id = -1;
        long timescale = 0;
        long mediaDuration = 0;
        int p = start;
        while (p + 8 <= end) {
            long size = u32(b, p);
            String type = fourcc(b, p + 4);
            if (size < 8 || p + size > end) {
                break;
            }
            if (type.equals("tkhd")) {
                int version = u8(b, p + 8);
                id = u32(b, p + 8 + 4 + (version == 1 ? 16 : 8));
            } else if (type.equals("mdia")) {
                int q = p + 8;
                while (q + 8 <= p + size) {
                    long s = u32(b, q);
                    if (s < 8) {
                        break;
                    }
                    if (fourcc(b, q + 4).equals("mdhd")) {
                        int version = u8(b, q + 8);
                        timescale = u32(b, q + 8 + 4 + (version == 1 ? 16 : 8));
                        int at = q + 8 + 4 + (version == 1 ? 20 : 12);
                        // Samples in the moov itself (a partly fragmented file):
                        // the fragments carry on after them.
                        mediaDuration = version == 1 ? u64(b, at) : u32(b, at);
                    }
                    q += s;
                }
            }
            p += size;
        }
        if (id >= 0) {
            TrackTime t = track(tracks, id);
            t.timescale = timescale;
            if (mediaDuration > 0 && mediaDuration != 0xFFFFFFFFL) {
                t.first = 0;
                t.end = mediaDuration;
            }
        }
    }

    /** Each traf's media end: tfdt + the run's sample durations. */
    static void moof(byte[] b, Map<Long, TrackTime> tracks) {
        int p = 0;
        while (p + 8 <= b.length) {
            long size = u32(b, p);
            if (size < 8 || p + size > b.length) {
                return;
            }
            if (fourcc(b, p + 4).equals("traf")) {
                traf(b, p + 8, (int) (p + size), tracks);
            }
            p += size;
        }
    }

    private static void traf(byte[] b, int start, int end, Map<Long, TrackTime> tracks) {
        TrackTime t = null;
        long defaultDuration = -1;
        long base = -1;
        long total = 0;
        int p = start;
        while (p + 8 <= end) {
            long size = u32(b, p);
            String type = fourcc(b, p + 4);
            if (size < 8 || p + size > end) {
                break;
            }
            int body = p + 8;
            if (type.equals("tfhd")) {
                int flags = u24(b, body + 1);
                t = track(tracks, u32(b, body + 4));
                int q = body + 8;
                if ((flags & 0x01) != 0) q += 8;
                if ((flags & 0x02) != 0) q += 4;
                if ((flags & 0x08) != 0) {
                    defaultDuration = u32(b, q);
                }
            } else if (type.equals("tfdt")) {
                int version = u8(b, body);
                base = version == 1 ? u64(b, body + 4) : u32(b, body + 4);
            } else if (type.equals("trun") && t != null) {
                int flags = u24(b, body + 1);
                long count = u32(b, body + 4);
                int q = body + 8;
                if ((flags & 0x01) != 0) q += 4;
                if ((flags & 0x04) != 0) q += 4;
                int per = 0;
                boolean hasDuration = (flags & 0x100) != 0;
                if (hasDuration) per += 4;
                if ((flags & 0x200) != 0) per += 4;
                if ((flags & 0x400) != 0) per += 4;
                if ((flags & 0x800) != 0) per += 4;
                long fallback = defaultDuration >= 0 ? defaultDuration : t.defaultDuration;
                if (hasDuration) {
                    for (long i = 0; i < count && q + 4 <= p + size; i++) {
                        total += u32(b, q);
                        q += per;
                    }
                } else {
                    total += count * fallback;
                }
            }
            p += size;
        }
        if (t == null) {
            return;
        }
        if (base < 0) {
            // No tfdt: the run follows the last one.
            base = t.end;
        }
        if (t.first < 0 || base < t.first) {
            t.first = base;
        }
        t.end = Math.max(t.end, base + total);
    }

    private static TrackTime track(Map<Long, TrackTime> tracks, long id) {
        TrackTime t = tracks.get(id);
        if (t == null) {
            t = new TrackTime();
            tracks.put(id, t);
        }
        return t;
    }

    private static void skip(TrackBytes r, long n) throws IOException {
        byte[] buf = new byte[(int) Math.min(n, 64 << 10)];
        while (n > 0) {
            int k = r.read(buf, 0, (int) Math.min(buf.length, n));
            if (k < 0) {
                return;
            }
            n -= k;
        }
    }

    private static boolean readFully(TrackBytes r, byte[] b, int off, int len) throws IOException {
        while (len > 0) {
            int k = r.read(b, off, len);
            if (k < 0) {
                return false;
            }
            off += k;
            len -= k;
        }
        return true;
    }

    private static String fourcc(byte[] b, int p) {
        if (p + 4 > b.length) {
            return "";
        }
        return new String(b, p, 4, StandardCharsets.ISO_8859_1);
    }

    private static long u32(byte[] b, int p) {
        if (p < 0 || p + 4 > b.length) {
            return 0;
        }
        return ((b[p] & 0xFFL) << 24) | ((b[p + 1] & 0xFFL) << 16) | ((b[p + 2] & 0xFFL) << 8) | (b[p + 3] & 0xFFL);
    }

    private static int u8(byte[] b, int p) {
        if (p < 0 || p >= b.length) {
            return 0;
        }
        return b[p] & 0xFF;
    }

    private static int u24(byte[] b, int p) {
        if (p < 0 || p + 3 > b.length) {
            return 0;
        }
        return ((b[p] & 0xFF) << 16) | ((b[p + 1] & 0xFF) << 8) | (b[p + 2] & 0xFF);
    }

    private static long u64(byte[] b, int p) {
        return (u32(b, p) << 32) | u32(b, p + 4);
    }
}
