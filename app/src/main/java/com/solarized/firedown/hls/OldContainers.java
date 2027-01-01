package com.solarized.firedown.hls;

import androidx.annotation.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Containers the web still holds and no reader here (nor Media3) opens: ASF
 * (Windows Media), AIFF and CAF. Their facts are all in the file's head; they
 * are saved as served, so nothing else is needed. The names are FFmpeg's.
 */
final class OldContainers {

    private static final String ASF_HEADER = "3026b2758e66cf11a6d900aa0062ce6c";
    private static final String ASF_FILE = "a1dcab8c47a9cf118ee400c00c205365";
    private static final String ASF_STREAM = "9107dcb7b7a9cf118ee600c00c205365";
    private static final String ASF_AUDIO = "409e69f84d5bcf11a8fd00805f5c442b";
    private static final String ASF_VIDEO = "c0ef19bc4d5bcf11a8fd00805f5c442b";

    private OldContainers() {
    }

    /** A file's mime by its first bytes, or null when it is none of these. */
    @Nullable
    static String mime(byte[] b) {
        ProbeResult r = new ProbeResult();
        if (!read(b, b.length, -1, r)) {
            return null;
        }
        switch (r.formatName) {
            case "asf":
                return r.hasAudio() && !r.hasVideo() ? "audio/x-ms-wma" : "video/x-ms-wmv";
            case "aiff":
                return "audio/x-aiff";
            default:
                return "audio/x-caf";
        }
    }

    /** Fills {@code res} from the head; false when the file is none of these. */
    static boolean read(byte[] b, int n, long fileLength, ProbeResult res) {
        if (n >= 30 && guid(b, 0).equals(ASF_HEADER)) {
            res.formatName = "asf";
            asf(b, n, res);
            return true;
        }
        if (n >= 12 && ascii(b, 0).equals("FORM") && (ascii(b, 8).equals("AIFF") || ascii(b, 8).equals("AIFC"))) {
            res.formatName = "aiff";
            aiff(b, n, ascii(b, 8).equals("AIFC"), res);
            return true;
        }
        if (n >= 8 && ascii(b, 0).equals("caff") && b[4] == 0 && b[5] == 1) {
            res.formatName = "caf";
            caf(b, n, fileLength, res);
            return true;
        }
        return false;
    }

    // ------------------------------------------------- ASF (little-endian)

    private static void asf(byte[] b, int n, ProbeResult res) {
        long p = 30;
        while (p + 24 <= n) {
            int at = (int) p;
            long size = le(b, at + 16, 8);
            if (size < 24) {
                return;
            }
            String id = guid(b, at);
            if (id.equals(ASF_FILE) && p + 24 + 68 <= n) {
                int d = at + 24;
                boolean broadcast = (le(b, d + 64, 4) & 1) != 0;
                // The play duration holds the preroll too.
                long us = le(b, d + 40, 8) / 10 - le(b, d + 56, 8) * 1000;
                res.durationUs = broadcast ? 0 : Math.max(0, us);
            } else if (id.equals(ASF_STREAM) && p + 24 + 54 <= n) {
                asfStream(b, at + 24, n, res);
            }
            if (size > n - p) {
                return; // past the head (or a size no file has)
            }
            p += size;
        }
    }

    private static void asfStream(byte[] b, int d, int n, ProbeResult res) {
        String type = guid(b, d);
        int t = d + 54;
        if (type.equals(ASF_VIDEO) && t + 11 + 20 <= n) {
            // A BITMAPINFOHEADER after the window's size.
            int h = t + 11;
            ProbeResult.Stream s = new ProbeResult.Stream(ProbeResult.VIDEO, videoCodec(ascii(b, h + 16)));
            s.width = (int) le(b, h + 4, 4);
            s.height = Math.abs((int) le(b, h + 8, 4));
            res.streams.add(s);
        } else if (type.equals(ASF_AUDIO) && t + 12 <= n) {
            ProbeResult.Stream s = new ProbeResult.Stream(ProbeResult.AUDIO, audioCodec((int) le(b, t, 2)));
            s.channels = (int) le(b, t + 2, 2);
            s.sampleRate = (int) le(b, t + 4, 4);
            s.bitRate = (int) le(b, t + 8, 4) * 8;
            res.streams.add(s);
        }
    }

    private static String videoCodec(String fourcc) {
        switch (fourcc.toUpperCase(Locale.ROOT)) {
            case "WMV1": return "wmv1";
            case "WMV2": return "wmv2";
            case "WMV3": return "wmv3";
            case "WVC1":
            case "WMVA": return "vc1";
            case "MP43": return "msmpeg4v3";
            case "MP42": return "msmpeg4v2";
            case "H264": return "h264";
            default: return "none";
        }
    }

    private static String audioCodec(int tag) {
        switch (tag) {
            case 0x160: return "wmav1";
            case 0x161: return "wmav2";
            case 0x162: return "wmapro";
            case 0x163: return "wmalossless";
            case 0x0A: return "wmavoice";
            case 0x55: return "mp3";
            case 0xFF:
            case 0x1610: return "aac";
            case 0x2000: return "ac3";
            default: return "none";
        }
    }

    // --------------------------------------------- AIFF, CAF (big-endian)

    private static void aiff(byte[] b, int n, boolean compressed, ProbeResult res) {
        long p = 12;
        while (p + 8 <= n) {
            int at = (int) p;
            long size = be(b, at + 4, 4);
            if (ascii(b, at).equals("COMM") && p + 8 + 18 <= n) {
                int d = at + 8;
                int channels = (int) be(b, d, 2);
                long frames = be(b, d + 2, 4);
                int bits = (int) be(b, d + 6, 2);
                double rate = extended(b, d + 8);
                String kind = compressed && p + 8 + 22 <= n ? ascii(b, d + 18) : "NONE";
                ProbeResult.Stream s = new ProbeResult.Stream(ProbeResult.AUDIO, pcm(kind, bits));
                s.channels = channels;
                s.sampleRate = (int) rate;
                if (s.codecName.startsWith("pcm_")) {
                    s.bitRate = (int) (rate * channels * ((bits + 7) / 8 * 8));
                }
                res.streams.add(s);
                if (rate > 0) {
                    res.durationUs = (long) (frames * 1e6 / rate);
                }
                return;
            }
            p += 8 + size + (size & 1);
        }
    }

    private static String pcm(String kind, int bits) {
        int bytes = (bits + 7) / 8;
        switch (kind) {
            case "NONE":
            case "twos": return bytes <= 1 ? "pcm_s8" : "pcm_s" + bytes * 8 + "be";
            case "sowt": return bytes <= 1 ? "pcm_s8" : "pcm_s" + bytes * 8 + "le";
            case "fl32":
            case "FL32": return "pcm_f32be";
            case "fl64":
            case "FL64": return "pcm_f64be";
            case "ulaw":
            case "ULAW": return "pcm_mulaw";
            case "alaw":
            case "ALAW": return "pcm_alaw";
            case "ima4": return "adpcm_ima_qt";
            default: return "none";
        }
    }

    private static void caf(byte[] b, int n, long fileLength, ProbeResult res) {
        long p = 8;
        double rate = 0;
        long bytesPerPacket = 0;
        long framesPerPacket = 0;
        while (p + 12 <= n) {
            int at = (int) p;
            String type = ascii(b, at);
            long size = be(b, at + 4, 8);
            int d = at + 12;
            if (type.equals("desc") && p + 12 + 32 <= n) {
                rate = Double.longBitsToDouble(be(b, d, 8));
                String id = ascii(b, d + 8);
                long flags = be(b, d + 12, 4);
                bytesPerPacket = be(b, d + 16, 4);
                framesPerPacket = be(b, d + 20, 4);
                int bits = (int) be(b, d + 28, 4);
                ProbeResult.Stream s = new ProbeResult.Stream(ProbeResult.AUDIO, cafCodec(id, flags, bits));
                s.channels = (int) be(b, d + 24, 4);
                s.sampleRate = (int) rate;
                if (bytesPerPacket > 0 && framesPerPacket > 0) {
                    s.bitRate = (int) (rate * bytesPerPacket * 8 / framesPerPacket);
                }
                res.streams.add(s);
            } else if (type.equals("pakt") && p + 12 + 16 <= n && rate > 0) {
                // The frames that are sound, without the priming.
                res.durationUs = (long) (be(b, d + 8, 8) * 1e6 / rate);
            } else if (type.equals("data") && rate > 0 && bytesPerPacket > 0) {
                // -1: to the end of the file. Four bytes count edits.
                long bytes = size >= 0 ? size - 4 : fileLength - p - 16;
                if (bytes > 0) {
                    res.durationUs = (long) (bytes / (double) bytesPerPacket * framesPerPacket * 1e6 / rate);
                }
            }
            if (size < 0 || size > n - p - 12) {
                return;
            }
            p += 12 + size;
        }
    }

    private static String cafCodec(String id, long flags, int bits) {
        switch (id) {
            case "lpcm":
                return ((flags & 1) != 0 ? "pcm_f" + bits : "pcm_s" + bits)
                        + (bits == 8 ? "" : (flags & 2) != 0 ? "le" : "be");
            case "aac ": return "aac";
            case "alac": return "alac";
            case "ima4": return "adpcm_ima_qt";
            case "ulaw": return "pcm_mulaw";
            case "alaw": return "pcm_alaw";
            case ".mp3": return "mp3";
            case "opus": return "opus";
            case "flac": return "flac";
            default: return "none";
        }
    }

    /** An 80-bit IEEE float (a sample rate). */
    private static double extended(byte[] b, int p) {
        int exponent = (int) be(b, p, 2) & 0x7FFF;
        long mantissa = be(b, p + 2, 8);
        double m = (mantissa >>> 1) * 2.0;
        return m * Math.pow(2, exponent - 16383 - 63);
    }

    private static long be(byte[] b, int p, int count) {
        long v = 0;
        for (int i = 0; i < count; i++) {
            v = v << 8 | (b[p + i] & 0xFF);
        }
        return v;
    }

    private static long le(byte[] b, int p, int count) {
        long v = 0;
        for (int i = count - 1; i >= 0; i--) {
            v = v << 8 | (b[p + i] & 0xFF);
        }
        return v;
    }

    private static String ascii(byte[] b, int p) {
        return new String(b, p, 4, StandardCharsets.ISO_8859_1);
    }

    private static String guid(byte[] b, int p) {
        StringBuilder s = new StringBuilder(32);
        for (int i = 0; i < 16; i++) {
            s.append(Character.forDigit((b[p + i] >> 4) & 0xF, 16)).append(Character.forDigit(b[p + i] & 0xF, 16));
        }
        return s.toString();
    }
}
