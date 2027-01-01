package com.solarized.firedown.hls;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Finds the media inside an obfuscated HLS segment, by content alone (the
 * URL's extension and the Content-Type say nothing: segments are served as
 * {@code .png}, {@code .jpg}, {@code .txt}, {@code image/png}...).
 *
 * <ul>
 *   <li>A whole PNG image in front of the stream (signature, IHDR ... IEND):
 *   skipped chunk by chunk. Also when the app's {@code TSInterceptor} has
 *   already removed the 8-byte signature (it does that, and only that, for an
 *   {@code image/png} answer), leaving the chunks.</li>
 *   <li>Any other prefix before MPEG-TS: the stream starts at the first
 *   offset where three sync bytes line up 188 bytes apart. Media3's reader
 *   gives up in HLS mode after two packets of bytes without sync, so the
 *   prefix has to go before it reads.</li>
 * </ul>
 * A segment already starting with TS or an ISO-BMFF box is returned as is.
 */
final class SegmentBytes {

    private static final byte[] PNG_SIGNATURE = {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    };
    private static final int TS_PACKET = 188;
    /** How far into a segment the TS start is looked for. */
    static final int MAX_PREFIX = 256 * 1024;

    private SegmentBytes() {}

    static byte[] unwrap(byte[] data) {
        if (startsWithMedia(data, 0)) {
            return data;
        }
        int start = 0;
        int afterPng = afterPng(data);
        if (afterPng > 0) {
            start = afterPng;
            if (startsWithMedia(data, start)) {
                return Arrays.copyOfRange(data, start, data.length);
            }
        }
        int ts = findTs(data, start);
        if (ts >= 0) {
            return Arrays.copyOfRange(data, ts, data.length);
        }
        return start > 0 ? Arrays.copyOfRange(data, start, data.length) : data;
    }

    /** An MPEG program stream's pack header at {@code p} (00 00 01 BA). */
    static boolean isProgramStream(byte[] b, int p) {
        return p + 4 <= b.length && b[p] == 0 && b[p + 1] == 0 && b[p + 2] == 1
                && (b[p + 3] & 0xFF) == 0xBA;
    }

    private static boolean startsWithMedia(byte[] b, int p) {
        if (p == 0 && PackedAudio.kind(b) != PackedAudio.NONE) {
            return true;
        }
        if (isProgramStream(b, p)) {
            return true;
        }
        if (p < b.length && b[p] == 0x47
                && (p + TS_PACKET >= b.length || b[p + TS_PACKET] == 0x47)) {
            return true;
        }
        if (p + 8 <= b.length) {
            String t = new String(b, p + 4, 4, StandardCharsets.ISO_8859_1);
            return t.equals("ftyp") || t.equals("styp") || t.equals("moof") || t.equals("moov")
                    || t.equals("sidx") || t.equals("emsg") || t.equals("prft");
        }
        return false;
    }

    /**
     * Whether a segment was cut short by a dropped connection that the
     * server's framing did not flag (a chunked answer whose connection closed
     * cleanly). Real segments end on a boundary: MPEG-TS on a whole packet,
     * fragmented MP4 on a whole box.
     */
    static boolean truncated(byte[] data) {
        byte[] media = unwrap(data);
        if (media.length == 0) {
            return false;
        }
        if (media[0] == 0x47) {
            return media.length % TS_PACKET != 0;
        }
        if (startsWithMedia(media, 0)) {
            return boxesCut(media);
        }
        return false;
    }

    /** Whether the top-level ISO-BMFF boxes run past the end of the bytes. */
    static boolean boxesCut(byte[] b) {
        long p = 0;
        while (p < b.length) {
            if (b.length - p < 8) {
                return true;
            }
            int i = (int) p;
            long size = ((b[i] & 0xFFL) << 24) | ((b[i + 1] & 0xFFL) << 16)
                    | ((b[i + 2] & 0xFFL) << 8) | (b[i + 3] & 0xFFL);
            if (size == 0) {
                // The box runs to the end of the file.
                return false;
            }
            if (size == 1) {
                if (b.length - p < 16) {
                    return true;
                }
                size = 0;
                for (int k = 8; k < 16; k++) {
                    size = (size << 8) | (b[i + k] & 0xFFL);
                }
            }
            if (size < 8) {
                // Not a box: whatever this is, it is not a cut we can judge.
                return false;
            }
            p += size;
        }
        return p > b.length;
    }

    /** The offset just after a leading PNG (with or without its signature), or -1. */
    static int afterPng(byte[] b) {
        int p;
        if (b.length >= 8 && Arrays.equals(Arrays.copyOf(b, 8), PNG_SIGNATURE)) {
            p = 8;
        } else if (b.length >= 8 && new String(b, 4, 4, StandardCharsets.ISO_8859_1).equals("IHDR")) {
            p = 0;
        } else {
            return -1;
        }
        // Chunks: length (4), type (4), data, CRC (4), up to and including IEND.
        while (p + 12 <= b.length && p < MAX_PREFIX) {
            long len = ((b[p] & 0xFFL) << 24) | ((b[p + 1] & 0xFFL) << 16)
                    | ((b[p + 2] & 0xFFL) << 8) | (b[p + 3] & 0xFFL);
            if (len > b.length) {
                return -1;
            }
            String type = new String(b, p + 4, 4, StandardCharsets.ISO_8859_1);
            long next = p + 12 + len;
            if (next > b.length) {
                return -1;
            }
            if (type.equals("IEND")) {
                return (int) next;
            }
            p = (int) next;
        }
        return -1;
    }

    /** Packets that must line up for a picture to be called a disguised TS. */
    private static final int COVERED_TS_PACKETS = 8;

    /**
     * Whether a picture's head ({@code n} bytes) is a cover for MPEG-TS: eight
     * packets in a row behind the picture's first bytes, by their sync bytes
     * and headers. The headers must differ among themselves (a continuity
     * counter moves), which a flat uncompressed picture's do not.
     */
    static boolean coversTs(byte[] b, int n) {
        int last = n - (COVERED_TS_PACKETS - 1) * TS_PACKET - 4;
        for (int i = 1; i <= last; i++) {
            if (b[i] != 0x47) {
                continue;
            }
            boolean packets = true;
            boolean moves = false;
            for (int k = 0; k < COVERED_TS_PACKETS && packets; k++) {
                int p = i + k * TS_PACKET;
                // Sync, no transport error, a payload or an adaptation field.
                packets = b[p] == 0x47 && (b[p + 1] & 0x80) == 0 && (b[p + 3] & 0x30) != 0;
                moves |= b[p + 1] != b[i + 1] || b[p + 2] != b[i + 2] || b[p + 3] != b[i + 3];
            }
            if (packets && moves) {
                return true;
            }
        }
        return false;
    }

    /** The first offset from {@code from} where three TS sync bytes line up, or -1. */
    static int findTs(byte[] b, int from) {
        int limit = Math.min(b.length, from + MAX_PREFIX);
        for (int i = from; i < limit; i++) {
            if (b[i] != 0x47) {
                continue;
            }
            int aligned = 1;
            for (int n = 1; n < 3 && i + n * TS_PACKET < b.length; n++) {
                if (b[i + n * TS_PACKET] != 0x47) {
                    aligned = 0;
                    break;
                }
                aligned++;
            }
            if (aligned >= 3 || (aligned > 0 && i + TS_PACKET >= b.length)) {
                return i;
            }
        }
        return -1;
    }
}
