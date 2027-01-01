package com.solarized.firedown.hls;

import java.util.ArrayList;
import java.util.List;

/**
 * The video tracks of an MP4 or MOV whose codec no extractor here knows
 * (ProRes, Motion JPEG and the other editing and camera codecs of QuickTime),
 * from the moov's own tables: such a file is listed and saved as it is, as
 * FFmpeg listed it. Motion JPEG gives its frame as well.
 */
final class Mp4Tracks {

    static final class Track {
        /** FFmpeg's name for the codec, or the sample entry's own four characters. */
        String codecName;
        int width;
        int height;
        long durationUs;
        /** Where a sample is, and its size; 0 for a file whose tables do not say. */
        long sampleAt;
        int sampleSize;
    }

    private Mp4Tracks() {}

    /** Each video track; the sample located is the one {@code share} (0 to 1) of the way in. */
    static List<Track> video(byte[] moov, double share) {
        List<Track> out = new ArrayList<>();
        for (int[] trak : children(moov, 8, SourceSampleEntry.size(moov, 0), "trak")) {
            try {
                Track t = track(moov, trak, share);
                if (t != null) {
                    out.add(t);
                }
            } catch (ArrayIndexOutOfBoundsException e) {
                // Tables that run past their boxes: this track is not told.
            }
        }
        return out;
    }

    private static Track track(byte[] d, int[] trak, double share) {
        int[] mdia = child(d, trak, "mdia");
        int[] hdlr = child(d, mdia, "hdlr");
        if (hdlr == null || !"vide".equals(SourceSampleEntry.type(d, hdlr[0] + 4))) {
            return null;
        }
        int[] stbl = child(d, child(d, mdia, "minf"), "stbl");
        int[] stsd = child(d, stbl, "stsd");
        if (stsd == null || stsd[0] + 8 + 36 > stsd[1]) {
            return null;
        }
        Track t = new Track();
        int entry = stsd[0] + 8;
        t.codecName = codec(SourceSampleEntry.type(d, entry));
        t.width = u16(d, entry + 32);
        t.height = u16(d, entry + 34);
        int[] mdhd = child(d, mdia, "mdhd");
        if (mdhd != null) {
            boolean wide = d[mdhd[0]] == 1;
            long scale = u32(d, mdhd[0] + (wide ? 20 : 12));
            long length = wide ? u32(d, mdhd[0] + 24) << 32 | u32(d, mdhd[0] + 28) : u32(d, mdhd[0] + 16);
            t.durationUs = scale > 0 && length > 0 ? (long) ((double) length / scale * 1_000_000) : 0;
        }
        locate(d, stbl, t, share);
        return t;
    }

    private static void locate(byte[] d, int[] stbl, Track t, double share) {
        int[] stsz = child(d, stbl, "stsz");
        int[] stsc = child(d, stbl, "stsc");
        int[] stco = child(d, stbl, "stco");
        boolean wide = stco == null;
        stco = wide ? child(d, stbl, "co64") : stco;
        if (stsz == null || stsc == null || stco == null) {
            return;
        }
        long fixed = u32(d, stsz[0] + 4);
        int samples = (int) Math.min(Integer.MAX_VALUE, u32(d, stsz[0] + 8));
        int chunks = (int) Math.min(Integer.MAX_VALUE, u32(d, stco[0] + 4));
        int runs = (int) Math.min(Integer.MAX_VALUE, u32(d, stsc[0] + 4));
        int wanted = (int) (samples * share);
        int first = 0;
        for (int run = 0; run < runs; run++) {
            int at = stsc[0] + 8 + run * 12;
            long from = u32(d, at);
            long to = run + 1 < runs ? u32(d, at + 12) : chunks + 1L;
            long perChunk = u32(d, at + 4);
            if (perChunk <= 0 || from < 1 || to < from) {
                return;
            }
            long inRun = (to - from) * perChunk;
            if (wanted - first >= inRun) {
                first += (int) inRun;
                continue;
            }
            int chunk = (int) (from - 1 + (wanted - first) / perChunk);
            int inChunk = (int) ((wanted - first) % perChunk);
            int c = stco[0] + 8 + chunk * (wide ? 8 : 4);
            long offset = wide ? u32(d, c) << 32 | u32(d, c + 4) : u32(d, c);
            for (int s = wanted - inChunk; s < wanted; s++) {
                offset += fixed > 0 ? fixed : u32(d, stsz[0] + 12 + s * 4);
            }
            long size = fixed > 0 ? fixed : u32(d, stsz[0] + 12 + wanted * 4);
            if (offset > 0 && size > 0 && size <= MediaProbe.KEYFRAME_MAX_BYTES) {
                t.sampleAt = offset;
                t.sampleSize = (int) size;
            }
            return;
        }
    }

    private static String codec(String fourcc) {
        switch (fourcc) {
            case "jpeg": case "mjpa": case "mjpb": case "AVDJ": case "dmb1":
                return "mjpeg";
            case "apch": case "apcn": case "apcs": case "apco": case "ap4h": case "ap4x":
                return "prores";
            case "AVdn": case "AVdh":
                return "dnxhd";
            case "CFHD":
                return "cfhd";
            case "yuv2": case "yuvs": case "2vuy": case "v210": case "v308": case "v408": case "raw ":
                return "rawvideo";
            case "rle ":
                return "qtrle";
            case "SVQ3":
                return "svq3";
            case "cvid":
                return "cinepak";
            case "png ":
                return "png";
            default:
                return fourcc.trim();
        }
    }

    /** The bodies {@code {from, to}} of a box's children of this type. */
    private static List<int[]> children(byte[] d, int from, int to, String type) {
        List<int[]> out = new ArrayList<>();
        int end = Math.min(d.length, to);
        for (int p = from; p + 8 <= end; p += Math.max(8, SourceSampleEntry.size(d, p))) {
            if (type.equals(SourceSampleEntry.type(d, p))) {
                out.add(new int[] {p + 8, Math.min(end, p + SourceSampleEntry.size(d, p))});
            }
        }
        return out;
    }

    private static int[] child(byte[] d, int[] parent, String type) {
        if (parent == null) {
            return null;
        }
        List<int[]> c = children(d, parent[0], parent[1], type);
        return c.isEmpty() ? null : c.get(0);
    }

    private static int u16(byte[] d, int p) {
        return (d[p] & 0xFF) << 8 | d[p + 1] & 0xFF;
    }

    private static long u32(byte[] d, int p) {
        return (long) (d[p] & 0xFF) << 24 | (d[p + 1] & 0xFF) << 16 | (d[p + 2] & 0xFF) << 8 | d[p + 3] & 0xFF;
    }
}
