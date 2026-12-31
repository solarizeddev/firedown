package com.solarized.firedown.hls;

import java.nio.charset.StandardCharsets;

/**
 * Packed audio segments (RFC 8216 3.4): raw ADTS AAC, MP3, AC-3 or E-AC-3
 * frames, normally behind an ID3 tag whose PRIV frame
 * {@code com.apple.streaming.transportStreamTimestamp} names the first
 * frame's time as a 33-bit 90 kHz MPEG-2 timestamp. Pure Java.
 */
final class PackedAudio {

    static final int NONE = 0;
    static final int AAC = 1;
    static final int MP3 = 2;
    static final int AC3 = 3;

    /** No timestamp in the segment's ID3 tags. */
    static final long NO_TIMESTAMP = -1;

    private static final String TIMESTAMP_OWNER = "com.apple.streaming.transportStreamTimestamp";
    /** ID3 tags read at most: a real segment carries one or two. */
    private static final int MAX_TAGS = 8;

    private PackedAudio() {}

    /** The offset of the first byte after the leading ID3v2 tags. */
    static int afterId3(byte[] b) {
        int p = 0;
        for (int n = 0; n < MAX_TAGS; n++) {
            int size = id3Size(b, p);
            if (size < 0) {
                break;
            }
            p += size;
        }
        return p;
    }

    /** What the bytes after any ID3 tags hold, or {@link #NONE}. */
    static int kind(byte[] b) {
        int p = afterId3(b);
        boolean id3 = p > 0;
        if (p + 4 > b.length) {
            return NONE;
        }
        int b0 = b[p] & 0xFF;
        int b1 = b[p + 1] & 0xFF;
        if (b0 == 0x0B && b1 == 0x77) {
            return AC3;
        }
        if (b0 != 0xFF) {
            return NONE;
        }
        if ((b1 & 0xF6) == 0xF0) {
            // ADTS: sync 0xFFF, layer 00.
            return aacFrameFits(b, p) || id3 ? AAC : NONE;
        }
        if ((b1 & 0xE0) == 0xE0 && (b1 & 0x06) != 0 && (b1 & 0x18) != 0x08) {
            // MPEG audio: sync 11 bits, a layer, not the reserved version.
            int bitrate = (b[p + 2] & 0xF0) >> 4;
            int rate = (b[p + 2] & 0x0C) >> 2;
            if (bitrate != 0 && bitrate != 0x0F && rate != 3) {
                return MP3;
            }
        }
        return NONE;
    }

    /** Without an ID3 tag a lone sync word is weak: the frame after it must start where the first says. */
    private static boolean aacFrameFits(byte[] b, int p) {
        if (p + 7 > b.length) {
            return false;
        }
        int len = ((b[p + 3] & 0x03) << 11) | ((b[p + 4] & 0xFF) << 3) | ((b[p + 5] & 0xE0) >> 5);
        if (len < 7) {
            return false;
        }
        int next = p + len;
        if (next == b.length) {
            return true;
        }
        return next + 1 < b.length && (b[next] & 0xFF) == 0xFF && (b[next + 1] & 0xF6) == 0xF0;
    }

    /** The 90 kHz timestamp of the transportStreamTimestamp PRIV frame, or {@link #NO_TIMESTAMP}. */
    static long timestamp(byte[] b) {
        int p = 0;
        for (int n = 0; n < MAX_TAGS; n++) {
            int size = id3Size(b, p);
            if (size < 0) {
                break;
            }
            long ts = privTimestamp(b, p, p + size);
            if (ts != NO_TIMESTAMP) {
                return ts;
            }
            p += size;
        }
        return NO_TIMESTAMP;
    }

    /** The whole size (header, body, footer) of an ID3v2 tag at p, or -1. */
    private static int id3Size(byte[] b, int p) {
        if (p + 10 > b.length || b[p] != 'I' || b[p + 1] != 'D' || b[p + 2] != '3') {
            return -1;
        }
        int body = syncsafe(b, p + 6);
        if (body < 0) {
            return -1;
        }
        int footer = (b[p + 5] & 0x10) != 0 ? 10 : 0;
        long size = 10L + body + footer;
        if (p + size > b.length) {
            return -1;
        }
        return (int) size;
    }

    private static int syncsafe(byte[] b, int p) {
        int v = 0;
        for (int i = 0; i < 4; i++) {
            int x = b[p + i] & 0xFF;
            if ((x & 0x80) != 0) {
                return -1;
            }
            v = (v << 7) | x;
        }
        return v;
    }

    private static long privTimestamp(byte[] b, int tag, int end) {
        int version = b[tag + 3] & 0xFF;
        int flags = b[tag + 5] & 0xFF;
        int p = tag + 10;
        if ((flags & 0x40) != 0 && p + 4 <= end) {
            // An extended header: skip it (its size is syncsafe in 2.4, plain in 2.3).
            int ext = version >= 4 ? syncsafe(b, p) : readInt(b, p) + 4;
            if (ext <= 0 || p + ext > end) {
                return NO_TIMESTAMP;
            }
            p += ext;
        }
        int bodyEnd = end - ((flags & 0x10) != 0 ? 10 : 0);
        while (p + 10 <= bodyEnd) {
            if (b[p] == 0) {
                // Padding.
                break;
            }
            String id = new String(b, p, 4, StandardCharsets.ISO_8859_1);
            int size = version >= 4 ? syncsafe(b, p + 4) : readInt(b, p + 4);
            int body = p + 10;
            if (size < 0 || body + size > bodyEnd) {
                break;
            }
            if (id.equals("PRIV")) {
                int zero = body;
                while (zero < body + size && b[zero] != 0) {
                    zero++;
                }
                String owner = new String(b, body, zero - body, StandardCharsets.ISO_8859_1);
                int data = zero + 1;
                if (owner.equals(TIMESTAMP_OWNER) && data + 8 <= body + size) {
                    long v = 0;
                    for (int i = 0; i < 8; i++) {
                        v = (v << 8) | (b[data + i] & 0xFF);
                    }
                    return v & 0x1FFFFFFFFL;
                }
            }
            p = body + size;
        }
        return NO_TIMESTAMP;
    }

    private static int readInt(byte[] b, int p) {
        return ((b[p] & 0xFF) << 24) | ((b[p + 1] & 0xFF) << 16) | ((b[p + 2] & 0xFF) << 8) | (b[p + 3] & 0xFF);
    }
}
