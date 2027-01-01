package com.solarized.firedown.hls;

import androidx.annotation.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * A picture's format and size, read from its header: the probe's image half.
 * Every format keeps its size near the start, in a fixed place: PNG's IHDR,
 * JPEG's SOF segment, GIF's logical screen, WebP's VP8, VP8L or VP8X chunk,
 * BMP's info header, an ICO's first directory entry, a TIFF's first IFD, the
 * {@code ispe} property of an AVIF/HEIF's primary item, and a JPEG XL's size
 * header (bare or inside its container's {@code jxlc}/{@code jxlp} box).
 *
 * <p>The names are FFmpeg's (format "png_pipe", codec "png"), what the
 * capture code was written against. Nothing here decodes a pixel.
 */
public final class ImageHeaders {

    /** FFmpeg's names for what was read, and the size. */
    public static final class Info {
        public final String formatName;
        public final String codecName;
        public final int width;
        public final int height;
        /** An animated GIF, APNG, WebP or JPEG XL. */
        public final boolean animated;
        /** The ftyp major brand of an AVIF/HEIF, else null. */
        @Nullable public final String majorBrand;

        Info(String formatName, String codecName, int width, int height,
             boolean animated, @Nullable String majorBrand) {
            this.formatName = formatName;
            this.codecName = codecName;
            this.width = width;
            this.height = height;
            this.animated = animated;
            this.majorBrand = majorBrand;
        }
    }

    private ImageHeaders() {}

    /**
     * Whether an AVIF keeps its colour at 4:4:4 or 4:2:2, by its AV1
     * configuration box (an alpha plane has one of its own, with no colour).
     */
    public static boolean avifFullChroma(byte[] b, int len) {
        if (len < 12 || !ascii(b, 4, 4).equals("ftyp")) {
            return false;
        }
        for (int p = 12; p + 8 <= len; p++) {
            if (b[p] == 'a' && b[p + 1] == 'v' && b[p + 2] == '1' && b[p + 3] == 'C' && (b[p + 4] & 0xFF) == 0x81) {
                int flags = b[p + 6];
                boolean mono = (flags & 0x10) != 0;
                boolean halfWidth = (flags & 0x08) != 0;
                boolean halfHeight = (flags & 0x04) != 0;
                if (!mono && !(halfWidth && halfHeight)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * The picture in {@code b} (its first bytes; a JPEG's SOF can sit behind
     * a large EXIF block, so give it what is at hand), or null when it is not
     * one of these formats or its header is cut before the size.
     */
    @Nullable
    public static Info read(byte[] b, int len) {
        if (len >= 4 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0x0A) {
            return jxlCodestream(b, 0, len);
        }
        if (len >= 12 && u32(b, 0) == 12 && ascii(b, 4, 4).equals("JXL ")
                && u32(b, 8) == 0x0D0A870AL) {
            return jxlContainer(b, len);
        }
        if (len >= 24 && u32(b, 0) == 0x89504E47L && u32(b, 4) == 0x0D0A1A0AL) {
            return png(b, len);
        }
        if (len >= 4 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
            return jpeg(b, len);
        }
        if (len >= 10 && ascii(b, 0, 3).equals("GIF")) {
            return gif(b, len);
        }
        if (len >= 16 && ascii(b, 0, 4).equals("RIFF") && ascii(b, 8, 4).equals("WEBP")) {
            return webp(b, len);
        }
        if (len >= 26 && b[0] == 'B' && b[1] == 'M') {
            return bmp(b, len);
        }
        if (len >= 22 && u16le(b, 0) == 0 && u16le(b, 2) == 1 && u16le(b, 4) > 0) {
            return ico(b, len);
        }
        if (len >= 16 && ((b[0] == 'I' && b[1] == 'I' && u16le(b, 2) == 42)
                || (b[0] == 'M' && b[1] == 'M' && u16be(b, 2) == 42))) {
            return tiff(b, len);
        }
        if (len >= 16 && ascii(b, 4, 4).equals("ftyp")) {
            return heif(b, len);
        }
        return null;
    }

    // ---------------------------------------------------------------- JPEG XL

    /**
     * A JPEG XL container (ISO/IEC 18181-2): the codestream is the payload of
     * its {@code jxlc} box, or split over {@code jxlp} boxes whose payload
     * starts with a 4-byte index; the size header is at the codestream's start.
     */
    @Nullable
    private static Info jxlContainer(byte[] b, int len) {
        long p = 12;
        while (p + 8 <= len) {
            long size = u32(b, (int) p);
            String type = ascii(b, (int) p + 4, 4);
            long header = 8;
            if (size == 1) {
                if (p + 16 > len) {
                    return null;
                }
                size = (u32(b, (int) p + 8) << 32) | u32(b, (int) p + 12);
                header = 16;
            } else if (size == 0) {
                size = len - p;
            }
            if (size < header) {
                return null;
            }
            if (type.equals("jxlc")) {
                return jxlCodestream(b, (int) (p + header), len);
            }
            if (type.equals("jxlp")) {
                return jxlCodestream(b, (int) (p + header + 4), len);
            }
            p += size;
        }
        return null;
    }

    /**
     * A JPEG XL codestream's SizeHeader and the start of its ImageMetadata
     * (ISO/IEC 18181-1 A.3, A.6), read the way FFmpeg's jpegxl_parse.c reads
     * them: an orientation of 5 to 8 swaps width and height, and an animation
     * header names the format jpegxl_anim (FFmpeg's animated demuxer).
     */
    @Nullable
    private static Info jxlCodestream(byte[] b, int off, int len) {
        if (off + 2 > len || (b[off] & 0xFF) != 0xFF || (b[off + 1] & 0xFF) != 0x0A) {
            return null;
        }
        Bits r = new Bits(b, off + 2, len);
        long height;
        long width;
        if (r.bit()) {
            height = (r.bits(5) + 1) << 3;
            width = widthFromRatio(height, (int) r.bits(3));
            if (width == 0) {
                width = (r.bits(5) + 1) << 3;
            }
        } else {
            height = 1 + r.u32(0, 0, 0, 0, 9, 13, 18, 30);
            width = widthFromRatio(height, (int) r.bits(3));
            if (width == 0) {
                width = 1 + r.u32(0, 0, 0, 0, 9, 13, 18, 30);
            }
        }
        if (r.overrun || width <= 0 || height <= 0 || width > (1 << 30) || height > (1 << 30)) {
            return null;
        }
        boolean animated = false;
        boolean allDefault = r.bit();
        if (!allDefault && r.bit()) {
            long orientation = r.bits(3);
            if (orientation > 3) {
                long t = width;
                width = height;
                height = t;
            }
            if (r.bit()) {
                // The intrinsic size: read past it.
                if (r.bit()) {
                    r.bits(5);
                    if (r.bits(3) == 0) {
                        r.bits(5);
                    }
                } else {
                    r.u32(0, 0, 0, 0, 9, 13, 18, 30);
                    if (r.bits(3) == 0) {
                        r.u32(0, 0, 0, 0, 9, 13, 18, 30);
                    }
                }
            }
            if (r.bit()) {
                // The preview header: read past it.
                if (r.bit()) {
                    r.u32(16, 32, 1, 33, 0, 0, 5, 9);
                    if (r.bits(3) == 0) {
                        r.u32(16, 32, 1, 33, 0, 0, 5, 9);
                    }
                } else {
                    r.u32(1, 65, 321, 1345, 6, 8, 10, 12);
                    if (r.bits(3) == 0) {
                        r.u32(1, 65, 321, 1345, 6, 8, 10, 12);
                    }
                }
            }
            animated = r.bit();
        }
        if (r.overrun) {
            // The size is known; only the animation flag was past the bytes at hand.
            animated = false;
        }
        int w = (int) width;
        int h = (int) height;
        return animated
                ? new Info("jpegxl_anim", "jpegxl_anim", w, h, true, null)
                : new Info("jpegxl_pipe", "jpegxl", w, h, false, null);
    }

    private static long widthFromRatio(long height, int ratio) {
        switch (ratio) {
            case 1: return height;
            case 2: return height * 12 / 10;
            case 3: return height * 4 / 3;
            case 4: return height * 3 / 2;
            case 5: return height * 16 / 9;
            case 6: return height * 5 / 4;
            case 7: return height * 2;
            default: return 0;
        }
    }

    /** JPEG XL's bit reader: least significant bit of each byte first. */
    private static final class Bits {
        private final byte[] b;
        private final int end;
        private long pos;
        boolean overrun;

        Bits(byte[] b, int start, int end) {
            this.b = b;
            this.end = Math.min(end, b.length);
            this.pos = (long) start * 8;
        }

        boolean bit() {
            int byteIndex = (int) (pos >> 3);
            if (byteIndex >= end) {
                overrun = true;
                return false;
            }
            int v = (b[byteIndex] >> (int) (pos & 7)) & 1;
            pos++;
            return v != 0;
        }

        long bits(int n) {
            long v = 0;
            for (int i = 0; i < n; i++) {
                if (bit()) {
                    v |= 1L << i;
                }
            }
            return v;
        }

        /** The spec's U32: a 2-bit selector, then that choice's constant plus its bits. */
        long u32(long c0, long c1, long c2, long c3, int u0, int u1, int u2, int u3) {
            int choice = (int) bits(2);
            long[] constants = {c0, c1, c2, c3};
            int[] extra = {u0, u1, u2, u3};
            return constants[choice] + (extra[choice] > 0 ? bits(extra[choice]) : 0);
        }
    }

    // ---------------------------------------------------------------- PNG

    @Nullable
    private static Info png(byte[] b, int len) {
        if (!ascii(b, 12, 4).equals("IHDR")) {
            return null;
        }
        int w = (int) u32(b, 16);
        int h = (int) u32(b, 20);
        // An acTL chunk before the first IDAT makes it an APNG (FFmpeg's
        // probe looks for the same chunk and names it "apng").
        boolean animated = false;
        long p = 8;
        while (p + 8 <= len) {
            long size = u32(b, (int) p);
            String type = ascii(b, (int) p + 4, 4);
            if (type.equals("acTL")) {
                animated = true;
                break;
            }
            if (type.equals("IDAT") || type.equals("IEND")) {
                break;
            }
            p += 12 + size;
        }
        if (w <= 0 || h <= 0) {
            return null;
        }
        return animated
                ? new Info("apng", "apng", w, h, true, null)
                : new Info("png_pipe", "png", w, h, false, null);
    }

    // ---------------------------------------------------------------- JPEG

    @Nullable
    private static Info jpeg(byte[] b, int len) {
        int p = 2;
        while (p + 4 <= len) {
            if ((b[p] & 0xFF) != 0xFF) {
                return null;
            }
            int marker = b[p + 1] & 0xFF;
            if (marker == 0xFF) {
                p++;
                continue;
            }
            if (marker == 0xD8 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                p += 2;
                continue;
            }
            if (marker == 0xD9 || marker == 0xDA) {
                return null;
            }
            int segment = u16be(b, p + 2);
            // SOF0..SOF15, not DHT (C4), JPG (C8) or DAC (CC).
            if (marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                if (p + 9 > len) {
                    return null;
                }
                int h = u16be(b, p + 5);
                int w = u16be(b, p + 7);
                if (w <= 0 || h <= 0) {
                    return null;
                }
                return new Info("jpeg_pipe", "mjpeg", w, h, false, null);
            }
            p += 2 + segment;
        }
        return null;
    }

    // ---------------------------------------------------------------- GIF

    @Nullable
    private static Info gif(byte[] b, int len) {
        String version = ascii(b, 3, 3);
        if (!version.equals("87a") && !version.equals("89a")) {
            return null;
        }
        int w = u16le(b, 6);
        int h = u16le(b, 8);
        if (w <= 0 || h <= 0) {
            return null;
        }
        return new Info("gif", "gif", w, h, gifFrames(b, len) > 1, null);
    }

    /** Image descriptors counted up to the second (or the end of what is at hand). */
    private static int gifFrames(byte[] b, int len) {
        int p = 13;
        if (len > 10 && (b[10] & 0x80) != 0) {
            p += 3 * (1 << ((b[10] & 0x07) + 1));
        }
        int frames = 0;
        while (p < len) {
            int code = b[p] & 0xFF;
            if (code == 0x2C) {
                if (++frames > 1 || p + 10 > len) {
                    return frames;
                }
                int flags = b[p + 9] & 0xFF;
                p += 10;
                if ((flags & 0x80) != 0) {
                    p += 3 * (1 << ((flags & 0x07) + 1));
                }
                p++;    // LZW minimum code size
                p = skipSubBlocks(b, len, p);
            } else if (code == 0x21) {
                p = skipSubBlocks(b, len, p + 2);
            } else {
                return frames;
            }
            if (p < 0) {
                return frames;
            }
        }
        return frames;
    }

    private static int skipSubBlocks(byte[] b, int len, int p) {
        while (p < len) {
            int size = b[p] & 0xFF;
            p += 1 + size;
            if (size == 0) {
                return p;
            }
        }
        return -1;
    }

    // ---------------------------------------------------------------- WebP

    @Nullable
    private static Info webp(byte[] b, int len) {
        String chunk = ascii(b, 12, 4);
        int w;
        int h;
        boolean animated = false;
        switch (chunk) {
            case "VP8 ":
                // Frame tag (3), start code 9D 01 2A, then 14-bit sizes.
                if (len < 30 || (b[23] & 0xFF) != 0x9D || (b[24] & 0xFF) != 0x01 || (b[25] & 0xFF) != 0x2A) {
                    return null;
                }
                w = u16le(b, 26) & 0x3FFF;
                h = u16le(b, 28) & 0x3FFF;
                break;
            case "VP8L":
                if (len < 25 || (b[20] & 0xFF) != 0x2F) {
                    return null;
                }
                long bits = u32le(b, 21);
                w = (int) (bits & 0x3FFF) + 1;
                h = (int) ((bits >> 14) & 0x3FFF) + 1;
                break;
            case "VP8X":
                if (len < 30) {
                    return null;
                }
                animated = (b[20] & 0x02) != 0;
                w = u24le(b, 24) + 1;
                h = u24le(b, 27) + 1;
                break;
            default:
                return null;
        }
        if (w <= 0 || h <= 0) {
            return null;
        }
        // An animated file is FFmpeg 9's webp_anim demuxer (the canvas size);
        // a still one its webp_pipe.
        return animated
                ? new Info("webp_anim", "webp_anim", w, h, true, null)
                : new Info("webp_pipe", "webp", w, h, false, null);
    }

    // ---------------------------------------------------------------- BMP

    @Nullable
    private static Info bmp(byte[] b, int len) {
        long header = u32le(b, 14);
        int w;
        int h;
        if (header == 12) {
            w = u16le(b, 18);
            h = u16le(b, 20);
        } else if (header >= 40 && len >= 26) {
            w = (int) u32le(b, 18);
            h = Math.abs((int) u32le(b, 22));
        } else {
            return null;
        }
        if (w <= 0 || h <= 0) {
            return null;
        }
        return new Info("bmp_pipe", "bmp", w, h, false, null);
    }

    // ---------------------------------------------------------------- ICO

    /**
     * The first directory entry, as FFmpeg's ico demuxer reports its first
     * stream: a PNG inside gives its own IHDR size, a bitmap the entry's
     * (0 meaning 256).
     */
    @Nullable
    private static Info ico(byte[] b, int len) {
        int w = b[6] & 0xFF;
        int h = b[7] & 0xFF;
        if (w == 0) w = 256;
        if (h == 0) h = 256;
        long offset = u32le(b, 18);
        String codec = "bmp";
        if (offset + 24 <= len && u32(b, (int) offset) == 0x89504E47L) {
            codec = "png";
            w = (int) u32(b, (int) offset + 16);
            h = (int) u32(b, (int) offset + 20);
        }
        if (w <= 0 || h <= 0) {
            return null;
        }
        return new Info("ico", codec, w, h, false, null);
    }

    // ---------------------------------------------------------------- TIFF

    @Nullable
    private static Info tiff(byte[] b, int len) {
        boolean le = b[0] == 'I';
        long ifd = le ? u32le(b, 4) : u32(b, 4);
        if (ifd + 2 > len) {
            return null;
        }
        int entries = le ? u16le(b, (int) ifd) : u16be(b, (int) ifd);
        int w = 0;
        int h = 0;
        for (int i = 0; i < entries; i++) {
            int e = (int) ifd + 2 + 12 * i;
            if (e + 12 > len) {
                break;
            }
            int tag = le ? u16le(b, e) : u16be(b, e);
            int type = le ? u16le(b, e + 2) : u16be(b, e + 2);
            long value;
            if (type == 3) {
                value = le ? u16le(b, e + 8) : u16be(b, e + 8);
            } else {
                value = le ? u32le(b, e + 8) : u32(b, e + 8);
            }
            if (tag == 256) {
                w = (int) value;
            } else if (tag == 257) {
                h = (int) value;
            }
        }
        if (w <= 0 || h <= 0) {
            return null;
        }
        return new Info("tiff_pipe", "tiff", w, h, false, null);
    }

    // ---------------------------------------------------------------- AVIF / HEIF

    /**
     * Brands that make an ISO file a picture, not a video: AVIF, HEIF with
     * HEVC pictures (single, and the hevc/hevx/hevm/hevs sequences), HEIF
     * with H.264 ones (avci, avcs) and the codec-neutral mif1/msf1.
     */
    public static boolean isImageBrand(@Nullable String brand) {
        if (brand == null) {
            return false;
        }
        switch (brand.trim().toLowerCase(Locale.ROOT)) {
            case "avif":
            case "avis":
            case "heic":
            case "heix":
            case "heim":
            case "heis":
            case "hevc":
            case "hevx":
            case "hevm":
            case "hevs":
            case "avci":
            case "avcs":
            case "mif1":
            case "msf1":
                return true;
            default:
                return false;
        }
    }

    private static boolean isSequenceBrand(String brand) {
        switch (brand) {
            case "avis":
            case "msf1":
            case "heis":
            case "hevc":
            case "hevx":
            case "hevm":
            case "hevs":
            case "avcs":
                return true;
            default:
                return false;
        }
    }

    /**
     * An AVIF/HEIF: the size of the primary item ({@code pitm}) from the
     * {@code ispe} property {@code ipma} gives it (the grid's own size for a
     * grid image), else the largest ispe. Codec from the item's type: av01 is
     * AV1, avc1 H.264, hvc1 HEVC.
     */
    @Nullable
    private static Info heif(byte[] b, int len) {
        long ftypSize = u32(b, 0);
        String brand = ascii(b, 8, 4);
        if (!isImageBrand(brand)) {
            return null;
        }
        long p = ftypSize;
        while (p + 8 <= len) {
            long size = u32(b, (int) p);
            String type = ascii(b, (int) p + 4, 4);
            if (size < 8) {
                return null;
            }
            if (type.equals("meta")) {
                long end = Math.min(len, p + size);
                return heifMeta(b, (int) p + 12, (int) end, brand);
            }
            p += size;
        }
        return null;
    }

    @Nullable
    private static Info heifMeta(byte[] b, int start, int end, String brand) {
        int primary = -1;
        String primaryType = null;
        int[] ispeW = new int[64];
        int[] ispeH = new int[64];
        boolean[] isIspe = new boolean[64];
        int propCount = 0;
        int[] assocItem = new int[256];
        int[][] assocProps = new int[256][];
        int assocCount = 0;
        Map<Integer, String> itemTypes = new HashMap<>();

        int p = start;
        while (p + 8 <= end) {
            int size = (int) u32(b, p);
            String type = ascii(b, p + 4, 4);
            if (size < 8 || p + size > end) {
                break;
            }
            int body = p + 8;
            switch (type) {
                case "pitm": {
                    int version = b[body] & 0xFF;
                    primary = version == 0 ? u16be(b, body + 4) : (int) u32(b, body + 4);
                    break;
                }
                case "iinf": {
                    int version = b[body] & 0xFF;
                    int q = body + 4 + (version == 0 ? 2 : 4);
                    while (q + 8 <= p + size) {
                        int infeSize = (int) u32(b, q);
                        if (infeSize < 8) {
                            break;
                        }
                        if (ascii(b, q + 4, 4).equals("infe")) {
                            int v = b[q + 8] & 0xFF;
                            if (v >= 2) {
                                int id = v == 2 ? u16be(b, q + 12) : (int) u32(b, q + 12);
                                int typeAt = q + 12 + (v == 2 ? 2 : 4) + 2;
                                if (typeAt + 4 <= end) {
                                    itemTypes.put(id, ascii(b, typeAt, 4));
                                }
                            }
                        }
                        q += infeSize;
                    }
                    break;
                }
                case "iprp": {
                    int q = body;
                    while (q + 8 <= p + size) {
                        int s = (int) u32(b, q);
                        String t = ascii(b, q + 4, 4);
                        if (s < 8) {
                            break;
                        }
                        if (t.equals("ipco")) {
                            int r = q + 8;
                            while (r + 8 <= q + s && propCount < 64) {
                                int ps = (int) u32(b, r);
                                if (ps < 8) {
                                    break;
                                }
                                if (ascii(b, r + 4, 4).equals("ispe") && r + 20 <= end) {
                                    ispeW[propCount] = (int) u32(b, r + 12);
                                    ispeH[propCount] = (int) u32(b, r + 16);
                                    isIspe[propCount] = true;
                                }
                                propCount++;
                                r += ps;
                            }
                        } else if (t.equals("ipma")) {
                            int version = b[q + 8] & 0xFF;
                            int flags = u24be(b, q + 9);
                            int count = (int) u32(b, q + 12);
                            int r = q + 16;
                            for (int i = 0; i < count && assocCount < 256 && r < q + s; i++) {
                                int id = version < 1 ? u16be(b, r) : (int) u32(b, r);
                                r += version < 1 ? 2 : 4;
                                int n = b[r] & 0xFF;
                                r++;
                                int[] props = new int[n];
                                for (int k = 0; k < n; k++) {
                                    if ((flags & 1) != 0) {
                                        props[k] = u16be(b, r) & 0x7FFF;
                                        r += 2;
                                    } else {
                                        props[k] = b[r] & 0x7F;
                                        r += 1;
                                    }
                                }
                                assocItem[assocCount] = id;
                                assocProps[assocCount] = props;
                                assocCount++;
                            }
                        }
                        q += s;
                    }
                    break;
                }
                default:
                    break;
            }
            p += size;
        }
        int w = 0;
        int h = 0;
        for (int i = 0; i < assocCount; i++) {
            if (assocItem[i] != primary) {
                continue;
            }
            for (int prop : assocProps[i]) {
                int index = prop - 1;   // 1-based, 0 = none
                if (index >= 0 && index < propCount && isIspe[index]) {
                    w = ispeW[index];
                    h = ispeH[index];
                }
            }
        }
        if (w <= 0 || h <= 0) {
            for (int i = 0; i < propCount; i++) {
                if (isIspe[i] && (long) ispeW[i] * ispeH[i] > (long) w * h) {
                    w = ispeW[i];
                    h = ispeH[i];
                }
            }
        }
        if (w <= 0 || h <= 0) {
            return null;
        }
        primaryType = itemTypes.get(primary);
        String codec = "hevc";
        if ("av01".equals(primaryType) || brand.startsWith("avi")) {
            codec = "av1";
        } else if ("avc1".equals(primaryType) || brand.startsWith("avc")) {
            codec = "h264";
        }
        return new Info("mov,mp4,m4a,3gp,3g2,mj2", codec, w, h, isSequenceBrand(brand), brand);
    }

    // ---------------------------------------------------------------- bytes

    private static String ascii(byte[] b, int off, int n) {
        if (off < 0 || off + n > b.length) {
            return "";
        }
        return new String(b, off, n, StandardCharsets.ISO_8859_1);
    }

    private static long u32(byte[] b, int off) {
        if (off < 0 || off + 4 > b.length) {
            return 0;
        }
        return ((b[off] & 0xFFL) << 24) | ((b[off + 1] & 0xFFL) << 16)
                | ((b[off + 2] & 0xFFL) << 8) | (b[off + 3] & 0xFFL);
    }

    private static long u32le(byte[] b, int off) {
        if (off < 0 || off + 4 > b.length) {
            return 0;
        }
        return (b[off] & 0xFFL) | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16) | ((b[off + 3] & 0xFFL) << 24);
    }

    private static int u24le(byte[] b, int off) {
        if (off < 0 || off + 3 > b.length) {
            return 0;
        }
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8) | ((b[off + 2] & 0xFF) << 16);
    }

    private static int u24be(byte[] b, int off) {
        if (off < 0 || off + 3 > b.length) {
            return 0;
        }
        return ((b[off] & 0xFF) << 16) | ((b[off + 1] & 0xFF) << 8) | (b[off + 2] & 0xFF);
    }

    private static int u16le(byte[] b, int off) {
        if (off < 0 || off + 2 > b.length) {
            return 0;
        }
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static int u16be(byte[] b, int off) {
        if (off < 0 || off + 2 > b.length) {
            return 0;
        }
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }
}
