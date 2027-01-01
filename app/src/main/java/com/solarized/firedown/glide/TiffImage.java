package com.solarized.firedown.glide;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Arrays;
import java.util.BitSet;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * The first picture of a TIFF file as ARGB pixels. Neither Android nor Gecko
 * reads TIFF; the FFmpeg decoder that did is gone. Plain Java, no Android
 * class, so the unit test runs it.
 *
 * <p>Reads what TIFFs on the web are: strips or tiles, uncompressed, LZW,
 * Deflate or PackBits, 1 to 16 bits a sample, grey, RGB, palette or CMYK, with
 * or without alpha, samples together or in planes, both byte orders, every
 * orientation; and strips that are JPEGs (YCbCr or grey), through the caller's
 * JPEG decoder. Not: fax compression, the old JPEG kind, Lab, floating point,
 * BigTIFF. Those answer null, as does a damaged file.
 */
final class TiffImage {

    // A page's file is not to be trusted: every loop and every array below is
    // bounded by these, not by what the file says.

    /** Largest picture read, in pixels of the file. */
    static final long MAX_PIXELS = 100L * 1000 * 1000;
    /** Largest picture returned; a larger one is thinned out. */
    static final long MAX_OUT_PIXELS = 8L * 1024 * 1024;
    /** All strips or tiles together, unpacked. */
    static final long MAX_UNPACKED_BYTES = 800L * 1024 * 1024;
    /** Strips or tiles: a large file may have one for every row. */
    static final int MAX_CHUNKS = 100_000;
    /** The same when each is a JPEG of its own. */
    static final int MAX_JPEG_CHUNKS = 4096;
    private static final int MAX_ENTRIES = 256;
    private static final int MAX_JPEG_TABLES = 64 * 1024;
    /** Largest strip or tile once unpacked (one is held at a time). */
    static final int MAX_CHUNK_BYTES = 64 * 1024 * 1024;

    private static final int WHITE_IS_ZERO = 0;
    private static final int BLACK_IS_ZERO = 1;
    private static final int RGB = 2;
    private static final int PALETTE = 3;
    private static final int CMYK = 5;
    private static final int YCBCR = 6;
    private static final int JPEG = 7;

    /** Decodes one whole JPEG (a strip or tile); null when it cannot, or when
     *  the JPEG says it is larger than the TIFF said. */
    interface JpegDecoder {
        @Nullable
        TiffImage decode(byte[] jpeg, int maxWidth, int maxHeight);
    }

    final int[] argb;
    final int width;
    final int height;

    TiffImage(int[] argb, int width, int height) {
        this.argb = argb;
        this.width = width;
        this.height = height;
    }

    /** A classic TIFF's first four bytes, either byte order. */
    static boolean isTiff(@NonNull byte[] b, int length) {
        return length >= 8 && b.length >= 8
                && (b[0] == 'I' && b[1] == 'I' && b[2] == 42 && b[3] == 0
                || b[0] == 'M' && b[1] == 'M' && b[2] == 0 && b[3] == 42);
    }

    /**
     * @param reqWidth  the size wanted, or 0 or less for the picture's own; a
     *                  larger picture is thinned out to no less than twice this
     * @return null when the file is not one of the kinds above, or is damaged
     */
    @Nullable
    static TiffImage decode(@NonNull byte[] data, int length, int reqWidth, int reqHeight,
                            @NonNull JpegDecoder jpeg) {
        if (!isTiff(data, length)) {
            return null;
        }
        try {
            return new Reader(data, Math.min(length, data.length), jpeg).read(reqWidth, reqHeight);
        } catch (DataFormatException | RuntimeException e) {
            return null;
        }
    }

    private static final class Reader {
        private final byte[] d;
        private final int length;
        private final boolean little;
        private final JpegDecoder jpeg;

        private int width;
        private int height;
        private int[] bits = {1};
        private int compression = 1;
        private int photometric = -1;
        private int orientation = 1;
        private int samples = 1;
        private long rowsPerStrip = Long.MAX_VALUE;
        private boolean planes;
        private int predictor = 1;
        private int fillOrder = 1;
        private int[] sampleFormat = {1};
        private int[] extra = {};
        private int[] palette;
        private int tileWidth;
        private int tileHeight;
        private long[] offsets;
        private long[] counts;
        private byte[] jpegTables = {};
        /** Packed bytes still allowed: strips that all name the same bytes end here. */
        private long inputLeft;
        @Nullable private Inflater inflater;
        private final int[] lzwStart = new int[4096];
        private final int[] lzwLength = new int[4096];

        Reader(byte[] d, int length, JpegDecoder jpeg) {
            this.jpeg = jpeg;
            this.d = d;
            this.length = length;
            little = d[0] == 'I';
            inputLeft = 2L * length;
        }

        private int u8(long at) {
            if (at < 0 || at >= length) throw new IllegalArgumentException("past the end");
            return d[(int) at] & 0xff;
        }

        private int u16(long at) {
            return little ? u8(at) | u8(at + 1) << 8 : u8(at) << 8 | u8(at + 1);
        }

        private long u32(long at) {
            return little ? u16(at) | (long) u16(at + 2) << 16 : (long) u16(at) << 16 | u16(at + 2);
        }

        private int value(long entry) {
            return Math.toIntExact(values(entry, 1, true)[0]);
        }

        private long[] values(long entry, int max) {
            return values(entry, max, false);
        }

        /** An entry's numbers, at most {@code max}: more is no picture, or is cut off ({@code first}). */
        private long[] values(long entry, int max, boolean first) {
            int type = u16(entry + 2);
            long count = u32(entry + 4);
            int size = type == 1 || type == 7 ? 1 : type == 3 ? 2 : type == 4 ? 4 : 0;
            long at = count * size <= 4 ? entry + 8 : u32(entry + 8);
            if (first) count = Math.min(count, max);
            if (size == 0 || count <= 0 || count > max || count * size > length) {
                throw new IllegalArgumentException("entry");
            }
            long[] out = new long[(int) count];
            for (int i = 0; i < out.length; i++, at += size) {
                out[i] = size == 1 ? u8(at) : size == 2 ? u16(at) : u32(at);
            }
            return out;
        }

        private static int[] ints(long[] v) {
            int[] out = new int[v.length];
            for (int i = 0; i < v.length; i++) out[i] = (int) v[i];
            return out;
        }

        private static byte[] bytes(long[] v) {
            byte[] out = new byte[v.length];
            for (int i = 0; i < v.length; i++) out[i] = (byte) v[i];
            return out;
        }

        private void directory() {
            long at = u32(4);
            int entries = Math.min(u16(at), MAX_ENTRIES);
            at += 2;
            BitSet seen = new BitSet();
            for (int i = 0; i < entries; i++, at += 12) {
                int tag = u16(at);
                if (seen.get(tag)) continue;
                seen.set(tag);
                switch (tag) {
                    case 256: width = value(at); break;
                    case 257: height = value(at); break;
                    case 258: bits = ints(values(at, 8)); break;
                    case 259: compression = value(at); break;
                    case 262: photometric = value(at); break;
                    case 266: fillOrder = value(at); break;
                    case 273: case 324: offsets = values(at, 4 * MAX_CHUNKS); break;
                    case 274: orientation = value(at); break;
                    case 277: samples = value(at); break;
                    case 278: rowsPerStrip = values(at, 1, true)[0]; break;
                    case 279: case 325: counts = values(at, 4 * MAX_CHUNKS); break;
                    case 284: planes = value(at) == 2; break;
                    case 317: predictor = value(at); break;
                    case 320: palette = ints(values(at, 3 * 256)); break;
                    case 322: tileWidth = value(at); break;
                    case 323: tileHeight = value(at); break;
                    case 338: extra = ints(values(at, 8)); break;
                    case 339: sampleFormat = ints(values(at, 8)); break;
                    case 347: jpegTables = bytes(values(at, MAX_JPEG_TABLES)); break;
                    default: break;
                }
            }
        }

        private boolean readable() {
            if (width <= 0 || height <= 0 || (long) width * height > MAX_PIXELS
                    || tileWidth < 0 || tileWidth > 0xffff || tileHeight < 0 || tileHeight > 0xffff
                    || offsets == null || counts == null && offsets.length > 1 || samples < 1 || samples > 8 || fillOrder != 1
                    || predictor != 1 && predictor != 2) {
                return false;
            }
            if (compression == JPEG) {
                // RGB in a JPEG without a marker that says so reads as YCbCr.
                return bits[0] == 8 && !planes && (photometric == YCBCR || photometric == BLACK_IS_ZERO);
            }
            int colours = photometric == RGB ? 3 : photometric == CMYK ? 4
                    : photometric == WHITE_IS_ZERO || photometric == BLACK_IS_ZERO || photometric == PALETTE ? 1 : 0;
            if (colours == 0 || samples < colours) return false;
            for (int b : bits) {
                if (b != bits[0]) return false;
            }
            for (int f : sampleFormat) {
                if (f != 1) return false;
            }
            int b = bits[0];
            if (b != 8 && b != 16 && (b != 1 && b != 2 && b != 4 || samples != 1 || predictor != 1)) return false;
            return photometric != PALETTE || b <= 8 && palette != null && palette.length >= 3 << b;
        }

        @Nullable
        TiffImage read(int reqWidth, int reqHeight) throws DataFormatException {
            try {
                return picture(reqWidth, reqHeight);
            } finally {
                if (inflater != null) inflater.end();
            }
        }

        @Nullable
        private TiffImage picture(int reqWidth, int reqHeight) throws DataFormatException {
            directory();
            if (!readable()) return null;
            boolean turned = orientation >= 5 && orientation <= 8;
            int wantWidth = turned ? reqHeight : reqWidth;
            int wantHeight = turned ? reqWidth : reqHeight;
            int step = 1;
            if (wantWidth > 0 && wantHeight > 0) {
                step = Math.max(1, Math.min(width / wantWidth, height / wantHeight) / 2);
            }
            while ((long) ((width + step - 1) / step) * ((height + step - 1) / step) > MAX_OUT_PIXELS) step++;
            int outWidth = (width + step - 1) / step;
            int outHeight = (height + step - 1) / step;

            boolean tiled = tileWidth > 0 && tileHeight > 0;
            int chunkWidth = tiled ? tileWidth : width;
            int chunkHeight = tiled ? tileHeight : (int) Math.min(rowsPerStrip <= 0 ? height : rowsPerStrip, height);
            int across = (width + chunkWidth - 1) / chunkWidth;
            int down = (height + chunkHeight - 1) / chunkHeight;
            int perPixel = planes ? 1 : samples;
            if ((long) across * down > (compression == JPEG ? MAX_JPEG_CHUNKS : MAX_CHUNKS)) return null;
            if (compression == JPEG) {
                int[] out = jpegChunks(step, outWidth, outHeight, chunkWidth, chunkHeight, across, down);
                return out == null ? null : orient(out, outWidth, outHeight);
            }
            long rowBytes = ((long) chunkWidth * perPixel * bits[0] + 7) / 8;
            if (rowBytes * chunkHeight > MAX_CHUNK_BYTES
                    || rowBytes * chunkHeight * across * down * (planes ? samples : 1) > MAX_UNPACKED_BYTES) return null;

            // Up to four samples of a pixel, one byte each, first sample lowest.
            int[] raw = new int[outWidth * outHeight];
            int kept = Math.min(samples, photometric == CMYK ? 4 : photometric == RGB ? 4 : 2);
            byte[] chunk = new byte[(int) (rowBytes * chunkHeight)];
            for (int plane = 0; plane < (planes ? kept : 1); plane++) {
                for (int row = 0; row < down; row++) {
                    int top = row * chunkHeight;
                    int rows = tiled ? chunkHeight : Math.min(chunkHeight, height - top);
                    for (int col = 0; col < across; col++) {
                        int index = (plane * down + row) * across + col;
                        unpack(index, chunk, (int) (rowBytes * rows));
                        if (predictor == 2) undoPredictor(chunk, (int) rowBytes, rows, perPixel);
                        int left = col * chunkWidth;
                        int lastRow = Math.min(rows, height - top);
                        int lastColumn = Math.min(chunkWidth, width - left);
                        for (int y = (step - top % step) % step; y < lastRow; y += step) {
                            int out = (top + y) / step * outWidth;
                            for (int x = (step - left % step) % step; x < lastColumn; x += step) {
                                int at = out + (left + x) / step;
                                if (planes) {
                                    raw[at] |= sample(chunk, y * (int) rowBytes, x) << 8 * plane;
                                } else {
                                    int v = 0;
                                    for (int s = 0; s < kept; s++) {
                                        v |= sample(chunk, y * (int) rowBytes, x * samples + s) << 8 * s;
                                    }
                                    raw[at] = v;
                                }
                            }
                        }
                    }
                }
            }
            colour(raw);
            return orient(raw, outWidth, outHeight);
        }

        /** Strips or tiles that are JPEGs: the shared tables go into each. */
        @Nullable
        private int[] jpegChunks(int step, int outWidth, int outHeight, int chunkWidth, int chunkHeight,
                                 int across, int down) {
            if ((long) chunkWidth * chunkHeight > MAX_CHUNK_BYTES / 4) return null;
            int[] out = new int[outWidth * outHeight];
            int tables = jpegTables.length > 4 ? jpegTables.length - 2 : 0; // less its end marker
            for (int index = 0; index < across * down; index++) {
                int start = Math.toIntExact(offsets[index]);
                int count = packed(index, start);
                int skip = tables > 0 ? 2 : 0; // the strip's own start marker
                byte[] whole = new byte[tables + count - skip];
                System.arraycopy(jpegTables, 0, whole, 0, tables);
                System.arraycopy(d, start + skip, whole, tables, count - skip);
                TiffImage part = jpeg.decode(whole, chunkWidth, chunkHeight);
                if (part == null) return null;
                int top = index / across * chunkHeight;
                int left = index % across * chunkWidth;
                int rows = Math.min(part.height, height - top);
                int columns = Math.min(part.width, width - left);
                for (int y = (step - top % step) % step; y < rows; y += step) {
                    for (int x = (step - left % step) % step; x < columns; x += step) {
                        out[(top + y) / step * outWidth + (left + x) / step] = part.argb[y * part.width + x];
                    }
                }
            }
            return out;
        }

        /** One sample as a byte; a palette index as it is. */
        private int sample(byte[] chunk, int row, int i) {
            switch (bits[0]) {
                case 8: return chunk[row + i] & 0xff;
                case 16: return chunk[row + 2 * i + (little ? 1 : 0)] & 0xff;
                default:
                    int b = bits[0];
                    int bit = i * b;
                    int v = (chunk[row + (bit >> 3)] & 0xff) >> 8 - b - (bit & 7) & (1 << b) - 1;
                    return photometric == PALETTE ? v : v * 255 / ((1 << b) - 1);
            }
        }

        private void colour(int[] px) {
            int colours = photometric == RGB ? 3 : photometric == CMYK ? 4 : 1;
            // 1: colour already multiplied by alpha, 2: not. 0 says nothing of alpha.
            int alphaKind = samples > colours && colours < 4 && extra.length > 0 ? extra[0] : 0;
            boolean alpha = alphaKind == 1 || alphaKind == 2;
            int entries = palette == null ? 0 : palette.length / 3;
            for (int i = 0; i < px.length; i++) {
                int v = px[i];
                int a = alpha ? v >>> 8 * colours & 0xff : 0xff;
                int r = v & 0xff;
                int g = r;
                int b = r;
                switch (photometric) {
                    case WHITE_IS_ZERO: r = g = b = 255 - r; break;
                    case RGB: g = v >>> 8 & 0xff; b = v >>> 16 & 0xff; break;
                    case PALETTE:
                        int index = r;
                        r = palette[index] >> 8;
                        g = palette[entries + index] >> 8;
                        b = palette[2 * entries + index] >> 8;
                        break;
                    case CMYK:
                        int k = 255 - (v >>> 24);
                        r = (255 - (v & 0xff)) * k / 255;
                        g = (255 - (v >>> 8 & 0xff)) * k / 255;
                        b = (255 - (v >>> 16 & 0xff)) * k / 255;
                        break;
                    default: break;
                }
                if (alphaKind == 1 && a > 0 && a < 255) {
                    r = Math.min(255, r * 255 / a);
                    g = Math.min(255, g * 255 / a);
                    b = Math.min(255, b * 255 / a);
                }
                px[i] = a << 24 | r << 16 | g << 8 | b;
            }
        }

        private TiffImage orient(int[] px, int w, int h) {
            if (orientation < 2 || orientation > 8) return new TiffImage(px, w, h);
            boolean turned = orientation >= 5;
            int ow = turned ? h : w;
            int oh = turned ? w : h;
            int[] out = new int[px.length];
            for (int y = 0; y < oh; y++) {
                for (int x = 0; x < ow; x++) {
                    int sx;
                    int sy;
                    switch (orientation) {
                        case 2: sx = w - 1 - x; sy = y; break;
                        case 3: sx = w - 1 - x; sy = h - 1 - y; break;
                        case 4: sx = x; sy = h - 1 - y; break;
                        case 5: sx = y; sy = x; break;
                        case 6: sx = y; sy = h - 1 - x; break;
                        case 7: sx = w - 1 - y; sy = h - 1 - x; break;
                        default: sx = w - 1 - y; sy = x; break;
                    }
                    out[y * ow + x] = px[sy * w + sx];
                }
            }
            return new TiffImage(out, ow, oh);
        }

        private void undoPredictor(byte[] b, int rowBytes, int rows, int perPixel) {
            int unit = bits[0] / 8;
            for (int y = 0; y < rows; y++) {
                int row = y * rowBytes;
                for (int i = perPixel * unit; i + unit <= rowBytes; i += unit) {
                    int at = row + i;
                    int before = at - perPixel * unit;
                    if (unit == 1) {
                        b[at] += b[before];
                    } else {
                        int lo = little ? 0 : 1;
                        int hi = 1 - lo;
                        int sum = (b[at + lo] & 0xff | (b[at + hi] & 0xff) << 8)
                                + (b[before + lo] & 0xff | (b[before + hi] & 0xff) << 8);
                        b[at + lo] = (byte) sum;
                        b[at + hi] = (byte) (sum >> 8);
                    }
                }
            }
        }

        /** How many packed bytes strip or tile {@code index} has, off the allowance. */
        private int packed(int index, int start) {
            long count = counts == null ? length - start : counts[index];
            count = Math.max(0, Math.min(count, length - start));
            inputLeft -= count;
            if (inputLeft < 0) throw new IllegalArgumentException("strips over strips");
            return (int) count;
        }

        /** Strip or tile {@code index} into {@code out}; what a cut file lacks stays 0. */
        private void unpack(int index, byte[] out, int size) throws DataFormatException {
            Arrays.fill(out, 0, size, (byte) 0);
            if (index >= offsets.length) throw new IllegalArgumentException("no such strip");
            long from = offsets[index];
            if (from >= length) return;
            int start = (int) from;
            int end = start + packed(index, start);
            switch (compression) {
                case 1:
                    System.arraycopy(d, start, out, 0, Math.min(size, end - start));
                    break;
                case 5:
                    lzw(start, end, out, size);
                    break;
                case 8:
                case 32946:
                    if (inflater == null) inflater = new Inflater();
                    else inflater.reset();
                    inflater.setInput(d, start, end - start);
                    int total = 0;
                    while (total < size) {
                        int n = inflater.inflate(out, total, size - total);
                        if (n <= 0) break;
                        total += n;
                    }
                    break;
                case 32773:
                    int at = start;
                    int to = 0;
                    while (at < end && to < size) {
                        int n = d[at++];
                        if (n >= 0) {
                            int run = Math.min(n + 1, Math.min(size - to, end - at));
                            System.arraycopy(d, at, out, to, run);
                            at += n + 1;
                            to += run;
                        } else if (n != -128 && at < end) {
                            int run = Math.min(1 - n, size - to);
                            Arrays.fill(out, to, to + run, d[at++]);
                            to += run;
                        }
                    }
                    break;
                default:
                    throw new IllegalArgumentException("compression " + compression);
            }
        }

        /** TIFF's LZW: high bit first, codes widen one early. */
        private void lzw(int at, int end, byte[] out, int size) {
            // A code's text is where it was first written: start and length in out.
            int[] start = lzwStart;
            int[] len = lzwLength;
            int next = 258;
            int width = 9;
            int previous = -1;
            int held = 0;
            int heldBits = 0;
            int to = 0;
            int previousAt = 0;
            int previousLen = 0;
            while (to < size) {
                while (heldBits < width) {
                    if (at >= end) return;
                    held = held << 8 | d[at++] & 0xff;
                    heldBits += 8;
                }
                int code = held >>> heldBits - width & (1 << width) - 1;
                heldBits -= width;
                held &= (1 << heldBits) - 1;
                if (code == 257) return;
                if (code == 256) {
                    next = 258;
                    width = 9;
                    previous = -1;
                    continue;
                }
                int here = to;
                int n;
                if (code < 256) {
                    out[to++] = (byte) code;
                    n = 1;
                } else if (code < next) {
                    n = len[code];
                    for (int i = 0, from = start[code]; i < n && to < size; i++) out[to++] = out[from + i];
                } else if (code == next && previous >= 0) {
                    n = previousLen + 1;
                    for (int i = 0; i < n && to < size; i++) out[to++] = out[previousAt + i];
                } else {
                    throw new IllegalArgumentException("lzw code");
                }
                if (previous >= 0 && next < 4096) {
                    start[next] = previousAt;
                    len[next] = previousLen + 1;
                    next++;
                }
                if (next >= (1 << width) - 1 && width < 12) width++;
                previous = code;
                previousAt = here;
                previousLen = n;
            }
        }
    }
}
