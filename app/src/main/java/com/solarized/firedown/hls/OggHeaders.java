package com.solarized.firedown.hls;

import androidx.annotation.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * An Ogg file's logical streams, read from its first pages (the BOS pages,
 * each opening one stream with its identification header), and how long each
 * runs, from the granule position of its last page.
 *
 * <p>For the files Media3's OggExtractor cannot read: it follows the first
 * stream only and knows Vorbis, Opus and FLAC, so a Theora video (Wikimedia's
 * {@code .ogv}) or a file that opens with an Ogg Skeleton stream is refused
 * whole, its Vorbis sound included. The names are FFmpeg's (format "ogg",
 * codecs theora, vorbis, opus, flac, speex).
 */
final class OggHeaders {

    static final int THEORA = 1;
    static final int VORBIS = 2;
    static final int OPUS = 3;
    static final int FLAC = 4;
    static final int SPEEX = 5;
    /** Ogg Skeleton and anything else with no picture or sound. */
    static final int OTHER = 0;

    static final class Stream {
        final long serial;
        final int kind;
        int width;
        int height;
        /** Theora: frames per second as a fraction. */
        long fpsNum;
        long fpsDen;
        /** Theora: the granule position's frame split. */
        int keyframeShift;
        /** Theora 3.2.1 and later count a page's granule from frame 1. */
        boolean granuleCountsFrames;
        int sampleRate;
        int channels;
        /** Opus: samples to skip at the start. */
        int preSkip;
        int bitRate;

        Stream(long serial, int kind) {
            this.serial = serial;
            this.kind = kind;
        }

        String codecName() {
            switch (kind) {
                case THEORA: return "theora";
                case VORBIS: return "vorbis";
                case OPUS: return "opus";
                case FLAC: return "flac";
                case SPEEX: return "speex";
                default: return "none";
            }
        }

        /** How far a granule position reaches, in microseconds; -1 when it says nothing. */
        long granuleUs(long granule) {
            if (granule < 0) {
                return -1;
            }
            switch (kind) {
                case THEORA: {
                    if (fpsNum <= 0 || fpsDen <= 0) {
                        return -1;
                    }
                    long frames = (granule >>> keyframeShift) + (granule & ((1L << keyframeShift) - 1));
                    if (!granuleCountsFrames) {
                        frames++;
                    }
                    return frames * fpsDen * 1_000_000L / fpsNum;
                }
                case OPUS:
                    return Math.max(0, granule - preSkip) * 1_000_000L / 48_000;
                case VORBIS:
                case FLAC:
                case SPEEX:
                    return sampleRate > 0 ? granule * 1_000_000L / sampleRate : -1;
                default:
                    return -1;
            }
        }
    }

    private OggHeaders() {}

    /**
     * The streams the BOS pages at the start of {@code b} open, or null when
     * {@code b} is not an Ogg file or holds no BOS page.
     */
    @Nullable
    static List<Stream> streams(byte[] b, int n) {
        List<Stream> out = new ArrayList<>();
        int p = 0;
        while (p + 27 <= n && ascii(b, p, 4).equals("OggS")) {
            int type = b[p + 5] & 0xFF;
            if ((type & 0x02) == 0) {
                break; // The first page that opens no stream ends the headers.
            }
            long serial = u32le(b, p + 14);
            int segments = b[p + 26] & 0xFF;
            int bodyStart = p + 27 + segments;
            if (bodyStart > n) {
                break;
            }
            int first = 0;
            for (int i = 0; i < segments; i++) {
                int lace = b[p + 27 + i] & 0xFF;
                first += lace;
                if (lace < 255) {
                    break;
                }
            }
            int body = 0;
            for (int i = 0; i < segments; i++) {
                body += b[p + 27 + i] & 0xFF;
            }
            int packetEnd = Math.min(n, bodyStart + first);
            out.add(identify(serial, b, bodyStart, packetEnd));
            p = bodyStart + body;
        }
        return out.isEmpty() ? null : out;
    }

    /** True when Media3 would refuse the file: a Theora stream, or a first stream it does not read. */
    static boolean needsOwnReader(List<Stream> streams) {
        for (Stream s : streams) {
            if (s.kind == THEORA) {
                return true;
            }
        }
        int first = streams.get(0).kind;
        return first != VORBIS && first != OPUS && first != FLAC;
    }

    private static Stream identify(long serial, byte[] b, int s, int e) {
        int len = e - s;
        if (len >= 42 && (b[s] & 0xFF) == 0x80 && ascii(b, s + 1, 6).equals("theora")) {
            Stream t = new Stream(serial, THEORA);
            int vmaj = b[s + 7] & 0xFF;
            int vmin = b[s + 8] & 0xFF;
            int vrev = b[s + 9] & 0xFF;
            t.width = (int) u24be(b, s + 14);
            t.height = (int) u24be(b, s + 17);
            t.fpsNum = u32be(b, s + 22);
            t.fpsDen = u32be(b, s + 26);
            t.bitRate = (int) u24be(b, s + 37);
            t.keyframeShift = (((b[s + 40] & 0xFF) << 8 | (b[s + 41] & 0xFF)) >> 5) & 0x1F;
            t.granuleCountsFrames = (vmaj << 16 | vmin << 8 | vrev) >= 0x030201;
            return t;
        }
        if (len >= 16 && (b[s] & 0xFF) == 0x01 && ascii(b, s + 1, 6).equals("vorbis")) {
            Stream v = new Stream(serial, VORBIS);
            v.channels = b[s + 11] & 0xFF;
            v.sampleRate = (int) u32le(b, s + 12);
            if (len >= 24) {
                v.bitRate = (int) u32le(b, s + 20);
            }
            return v;
        }
        if (len >= 16 && ascii(b, s, 8).equals("OpusHead")) {
            Stream o = new Stream(serial, OPUS);
            o.channels = b[s + 9] & 0xFF;
            o.preSkip = (b[s + 10] & 0xFF) | (b[s + 11] & 0xFF) << 8;
            o.sampleRate = 48_000; // FFmpeg's, the decoder's rate
            return o;
        }
        if (len >= 30 && (b[s] & 0xFF) == 0x7F && ascii(b, s + 1, 4).equals("FLAC")
                && ascii(b, s + 9, 4).equals("fLaC")) {
            Stream f = new Stream(serial, FLAC);
            int si = s + 17; // STREAMINFO after its 4-byte block header
            f.sampleRate = ((b[si + 10] & 0xFF) << 12) | ((b[si + 11] & 0xFF) << 4) | ((b[si + 12] & 0xFF) >> 4);
            f.channels = ((b[si + 12] >> 1) & 0x07) + 1;
            return f;
        }
        if (len >= 52 && ascii(b, s, 8).equals("Speex   ")) {
            Stream x = new Stream(serial, SPEEX);
            x.sampleRate = (int) u32le(b, s + 36);
            x.channels = (int) u32le(b, s + 48);
            return x;
        }
        return new Stream(serial, OTHER);
    }

    /**
     * The granule position of the last page of stream {@code serial} in
     * {@code b} (the file's tail), or -1 when none of its pages is there.
     */
    static long lastGranule(byte[] b, int n, long serial) {
        long granule = -1;
        for (int p = 0; p + 27 <= n; p++) {
            if (b[p] != 'O' || b[p + 1] != 'g' || b[p + 2] != 'g' || b[p + 3] != 'S' || b[p + 4] != 0) {
                continue;
            }
            if (u32le(b, p + 14) != serial) {
                continue;
            }
            long g = u32le(b, p + 6) | (u32le(b, p + 10) << 32);
            if (g != -1L) {
                granule = g; // pages only move forward: the last one wins
            }
        }
        return granule;
    }

    private static String ascii(byte[] b, int off, int n) {
        if (off < 0 || off + n > b.length) {
            return "";
        }
        return new String(b, off, n, StandardCharsets.ISO_8859_1);
    }

    private static long u32le(byte[] b, int off) {
        return (b[off] & 0xFFL) | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16) | ((b[off + 3] & 0xFFL) << 24);
    }

    private static long u32be(byte[] b, int off) {
        return ((b[off] & 0xFFL) << 24) | ((b[off + 1] & 0xFFL) << 16)
                | ((b[off + 2] & 0xFFL) << 8) | (b[off + 3] & 0xFFL);
    }

    private static long u24be(byte[] b, int off) {
        return ((b[off] & 0xFFL) << 16) | ((b[off + 1] & 0xFFL) << 8) | (b[off + 2] & 0xFFL);
    }
}
