package com.solarized.firedown.hls;

import java.util.HashMap;
import java.util.Map;

/**
 * Each track's CodecDelay (element 0x56AA, nanoseconds) from the head of a
 * Matroska/WebM file, by TrackNumber. Media3's Matroska reader turns it into
 * an encoder delay for Opus only; FFmpeg 9 writes it for MP3, AAC and Vorbis
 * as well (the samples a decoder drops at the start), so an audio track
 * copied out keeps its start trim.
 *
 * <p>Only the EBML header, the Segment and its Tracks are walked; a size that
 * runs past what was read ends the walk (the Tracks are near the start).
 */
public final class MatroskaDelays {

    private static final long EBML = 0x1A45DFA3L;
    private static final long SEGMENT = 0x18538067L;
    private static final long TRACKS = 0x1654AE6BL;
    private static final long TRACK_ENTRY = 0xAEL;
    private static final long TRACK_NUMBER = 0xD7L;
    private static final long CODEC_DELAY = 0x56AAL;
    /** Top-level elements walked at most. */
    private static final int MAX_ELEMENTS = 4096;

    private MatroskaDelays() {}

    /** TrackNumber → CodecDelay in ns, for the tracks that state one. */
    public static Map<Long, Long> parse(byte[] b, int n) {
        Map<Long, Long> out = new HashMap<>();
        int[] at = {0};
        long id = readId(b, n, at);
        if (id != EBML) {
            return out;
        }
        long size = readSize(b, n, at);
        if (size < 0 || at[0] + size > n) {
            return out;
        }
        at[0] += (int) size;
        id = readId(b, n, at);
        if (id != SEGMENT) {
            return out;
        }
        readSize(b, n, at); // often unknown (a live file): its children are walked to the end of what was read
        for (int count = 0; count < MAX_ELEMENTS && at[0] < n; count++) {
            long child = readId(b, n, at);
            long childSize = readSize(b, n, at);
            if (child < 0 || childSize < 0) {
                return out;
            }
            if (child == TRACKS) {
                long tracksEnd = childSize == Long.MAX_VALUE ? n : at[0] + childSize;
                tracks(b, (int) Math.min(n, tracksEnd), at[0], out);
                return out;
            }
            if (childSize == Long.MAX_VALUE) {
                // An element of unknown size before the Tracks: nothing after it can be found.
                return out;
            }
            long end = at[0] + childSize;
            if (end > n) {
                return out;
            }
            at[0] = (int) end;
        }
        return out;
    }

    private static void tracks(byte[] b, int end, int start, Map<Long, Long> out) {
        int[] at = {start};
        while (at[0] < end) {
            long id = readId(b, end, at);
            long size = readSize(b, end, at);
            if (id < 0 || size < 0 || size == Long.MAX_VALUE) {
                return;
            }
            long entryEnd = at[0] + size;
            if (entryEnd > end) {
                return;
            }
            if (id == TRACK_ENTRY) {
                long number = -1;
                long delay = 0;
                int[] p = {at[0]};
                while (p[0] < entryEnd) {
                    long e = readId(b, (int) entryEnd, p);
                    long s = readSize(b, (int) entryEnd, p);
                    if (e < 0 || s < 0 || p[0] + s > entryEnd) {
                        break;
                    }
                    if (e == TRACK_NUMBER) {
                        number = readUint(b, p[0], (int) s);
                    } else if (e == CODEC_DELAY) {
                        delay = readUint(b, p[0], (int) s);
                    }
                    p[0] += (int) s;
                }
                if (number >= 0 && delay > 0) {
                    out.put(number, delay);
                }
            }
            at[0] = (int) entryEnd;
        }
    }

    private static final long SEEK_HEAD = 0x114D9B74L;
    private static final long SEEK = 0x4DBBL;
    private static final long SEEK_ID = 0x53ABL;
    private static final long SEEK_POSITION = 0x53ACL;
    private static final long CUES = 0x1C53BB6BL;

    /**
     * Where the Cues start (absolute offset), from the head's SeekHead, or -1.
     * FFmpeg writes them after the last Cluster: on a long file they push the
     * last blocks out of a tail read, which is then taken before them.
     */
    public static long cuesOffset(byte[] b, int n) {
        int[] at = {0};
        if (readId(b, n, at) != EBML) {
            return -1;
        }
        long size = readSize(b, n, at);
        if (size < 0 || size == Long.MAX_VALUE || at[0] + size > n) {
            return -1;
        }
        at[0] += (int) size;
        if (readId(b, n, at) != SEGMENT) {
            return -1;
        }
        readSize(b, n, at);
        long segmentData = at[0];
        for (int count = 0; count < 64 && at[0] < n; count++) {
            long child = readId(b, n, at);
            long childSize = readSize(b, n, at);
            if (child < 0 || childSize < 0 || childSize == Long.MAX_VALUE || at[0] + childSize > n) {
                return -1;
            }
            int end = (int) (at[0] + childSize);
            if (child == SEEK_HEAD) {
                int[] p = {at[0]};
                while (p[0] < end) {
                    long e = readId(b, end, p);
                    long s = readSize(b, end, p);
                    if (e < 0 || s < 0 || s == Long.MAX_VALUE || p[0] + s > end) {
                        return -1;
                    }
                    if (e == SEEK) {
                        long seekId = -1;
                        long position = -1;
                        int[] q = {p[0]};
                        int seekEnd = (int) (p[0] + s);
                        while (q[0] < seekEnd) {
                            long f = readId(b, seekEnd, q);
                            long fs = readSize(b, seekEnd, q);
                            if (f < 0 || fs < 0 || fs == Long.MAX_VALUE || q[0] + fs > seekEnd) {
                                break;
                            }
                            if (f == SEEK_ID) {
                                seekId = readUint(b, q[0], (int) fs);
                            } else if (f == SEEK_POSITION) {
                                position = readUint(b, q[0], (int) fs);
                            }
                            q[0] += (int) fs;
                        }
                        if (seekId == CUES && position >= 0) {
                            return segmentData + position;
                        }
                    }
                    p[0] += (int) s;
                }
                return -1;
            }
            at[0] = end;
        }
        return -1;
    }

    private static final long BLOCK_GROUP = 0xA0L;
    private static final long BLOCK = 0xA1L;
    private static final long DISCARD_PADDING = 0x75A2L;

    /**
     * The DiscardPadding (ns) of the last BlockGroup of {@code track} in the
     * file's tail {@code b} (0 when it has none), or -1 when no group of the
     * track is there. FFmpeg writes it on a track's last block
     * only; a group is taken only when it parses whole and its Block names
     * the track (the tail starts anywhere, so a stray 0xA0 byte is ruled out).
     */
    public static long lastDiscardPaddingNs(byte[] b, int n, long track) {
        for (int i = n - 1; i >= 0; i--) {
            if ((b[i] & 0xFF) != BLOCK_GROUP) {
                continue;
            }
            int[] at = {i + 1};
            long size = readSize(b, n, at);
            if (size <= 0 || size == Long.MAX_VALUE || at[0] + size > n) {
                continue;
            }
            int end = (int) (at[0] + size);
            long blockTrack = -1;
            long discard = 0;
            boolean whole = true;
            int[] p = {at[0]};
            while (p[0] < end) {
                long id = readId(b, end, p);
                long s = readSize(b, end, p);
                if (id < 0 || s < 0 || s == Long.MAX_VALUE || p[0] + s > end) {
                    whole = false;
                    break;
                }
                if (id == BLOCK && s > 0) {
                    int[] q = {p[0]};
                    blockTrack = readSize(b, p[0] + (int) s, q);
                } else if (id == DISCARD_PADDING && s > 0 && s <= 8) {
                    discard = readInt(b, p[0], (int) s);
                }
                p[0] += (int) s;
            }
            if (whole && p[0] == end && blockTrack == track) {
                return Math.max(0, discard);
            }
        }
        return -1;
    }

    private static long readInt(byte[] b, int at, int len) {
        long v = b[at];
        for (int i = 1; i < len; i++) {
            v = (v << 8) | (b[at + i] & 0xFF);
        }
        return v;
    }

    /** An element ID (its marker bits kept), or -1. */
    private static long readId(byte[] b, int n, int[] at) {
        if (at[0] >= n) {
            return -1;
        }
        int first = b[at[0]] & 0xFF;
        int len = Integer.numberOfLeadingZeros(first) - 23;
        if (len < 1 || len > 4 || at[0] + len > n) {
            return -1;
        }
        long v = 0;
        for (int i = 0; i < len; i++) {
            v = (v << 8) | (b[at[0] + i] & 0xFF);
        }
        at[0] += len;
        return v;
    }

    /** A data size (marker bit removed), Long.MAX_VALUE for "unknown", or -1. */
    private static long readSize(byte[] b, int n, int[] at) {
        if (at[0] >= n) {
            return -1;
        }
        int first = b[at[0]] & 0xFF;
        int len = Integer.numberOfLeadingZeros(first) - 23;
        if (len < 1 || len > 8 || at[0] + len > n) {
            return -1;
        }
        long v = first & (0xFF >>> len);
        boolean allOnes = v == (0xFF >>> len);
        for (int i = 1; i < len; i++) {
            int x = b[at[0] + i] & 0xFF;
            v = (v << 8) | x;
            allOnes &= x == 0xFF;
        }
        at[0] += len;
        return allOnes ? Long.MAX_VALUE : v;
    }

    private static long readUint(byte[] b, int at, int len) {
        long v = 0;
        for (int i = 0; i < len && i < 8; i++) {
            v = (v << 8) | (b[at + i] & 0xFF);
        }
        return v;
    }
}
