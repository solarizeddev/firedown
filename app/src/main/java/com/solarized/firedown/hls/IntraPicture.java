package com.solarized.firedown.hls;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;

import java.util.Arrays;

/**
 * One intra picture of MPEG-1, MPEG-2 or MPEG-4 Part 2 video (DivX, Xvid),
 * decoded in Java: phones less and less have a decoder for them, and a
 * thumbnail needs one picture, which stands alone. {@link IntraMpeg2} and
 * {@link IntraMpeg4} fill it; what they share is here (the bits, the variable
 * length codes, the inverse DCT, the planes).
 */
@OptIn(markerClass = UnstableApi.class)
public final class IntraPicture {

    /** Past this a picture is refused: 8 bytes a pixel while it becomes a bitmap. */
    private static final int MAX_PIXELS = 4096 * 2304;

    public final int width;
    public final int height;
    /** The planes in whole macroblocks: {@link #stride} x {@link #rows}, the chroma halved as its format says. */
    final int stride;
    final int rows;
    final int chromaStride;
    final int chromaRows;
    final byte[] y;
    final byte[] cb;
    final byte[] cr;

    /** {@code chroma}: 1 = 4:2:0, 2 = 4:2:2. Null for a size no thumbnail is made of. */
    @Nullable
    static IntraPicture create(int width, int height, int chroma) {
        if (width <= 0 || height <= 0 || (long) width * height > MAX_PIXELS || chroma < 1 || chroma > 2) {
            return null;
        }
        return new IntraPicture(width, height, chroma);
    }

    private IntraPicture(int width, int height, int chroma) {
        this.width = width;
        this.height = height;
        stride = (width + 15) / 16 * 16;
        // In pairs of macroblock rows: each field of a field-coded picture has whole ones.
        rows = (height + 31) / 32 * 32;
        chromaStride = stride / 2;
        chromaRows = chroma == 1 ? rows / 2 : rows;
        y = new byte[stride * rows];
        cb = new byte[chromaStride * chromaRows];
        cr = new byte[chromaStride * chromaRows];
        Arrays.fill(y, (byte) 16);
        Arrays.fill(cb, (byte) 128);
        Arrays.fill(cr, (byte) 128);
    }

    /** The picture of a keyframe of one of these codecs, or null: another codec, or not decodable. */
    @Nullable
    public static IntraPicture decode(Keyframe k) {
        Format f = k.format;
        byte[] config = f.initializationData.isEmpty() ? new byte[0] : f.initializationData.get(0);
        try {
            if (MimeTypes.VIDEO_MPEG2.equals(f.sampleMimeType) || MimeTypes.VIDEO_MPEG.equals(f.sampleMimeType)) {
                return new IntraMpeg2().decode(config, k.data);
            }
            if (MimeTypes.VIDEO_MP4V.equals(f.sampleMimeType)) {
                return new IntraMpeg4().decode(config, k.data);
            }
        } catch (ArrayIndexOutOfBoundsException e) {
            // Damaged past what the checks see: no picture.
        }
        return null;
    }

    /** A side of the picture when one pixel in {@code step} is taken. */
    public static int sampled(int side, int step) {
        return (side + step - 1) / step;
    }

    /**
     * Every {@code step}-th pixel both ways as ARGB, {@link #sampled} sides;
     * video range, BT.709 from 720 lines on, else BT.601.
     */
    public int[] argb(int step) {
        boolean hd = height >= 720;
        int crR = hd ? 1836 : 1634;
        int cbG = hd ? 218 : 401;
        int crG = hd ? 546 : 832;
        int cbB = hd ? 2163 : 2066;
        int shift = chromaRows == rows ? 0 : 1;
        int[] out = new int[sampled(width, step) * sampled(height, step)];
        for (int row = 0, o = 0; row < height; row += step) {
            int yAt = row * stride;
            int cAt = (row >> shift) * chromaStride;
            for (int col = 0; col < width; col += step) {
                int l = 1192 * ((y[yAt + col] & 0xFF) - 16) + 512;
                int u = (cb[cAt + (col >> 1)] & 0xFF) - 128;
                int v = (cr[cAt + (col >> 1)] & 0xFF) - 128;
                out[o++] = 0xFF000000 | clamp(l + crR * v >> 10) << 16
                        | clamp(l - cbG * u - crG * v >> 10) << 8 | clamp(l + cbB * u >> 10);
            }
        }
        return out;
    }

    static int clamp(int v) {
        return v < 0 ? 0 : Math.min(v, 255);
    }

    /** One block's samples into a plane, every {@code step}-th row's start {@code step} apart. */
    static void put(int[] block, byte[] plane, int at, int step) {
        for (int i = 0, b = 0; i < 8; i++, at += step) {
            for (int j = 0; j < 8; j++) {
                plane[at + j] = (byte) clamp(block[b++]);
            }
        }
    }

    // ---- the inverse DCT ----------------------------------------------------

    private static final int[] COS = new int[64];

    static {
        for (int x = 0; x < 8; x++) {
            for (int u = 0; u < 8; u++) {
                COS[x * 8 + u] = (int) Math.round((u == 0 ? Math.sqrt(0.125) : 0.5)
                        * Math.cos((2 * x + 1) * u * Math.PI / 16) * 4096);
            }
        }
    }

    /** ITU-T H.262 Annex A, in place: coefficients (row, then column) to samples. */
    static void idct(int[] b) {
        int[] t = new int[64];
        for (int r = 0; r < 64; r += 8) {
            if ((b[r] | b[r + 1] | b[r + 2] | b[r + 3] | b[r + 4] | b[r + 5] | b[r + 6] | b[r + 7]) == 0) {
                continue;
            }
            for (int x = 0; x < 8; x++) {
                int s = 0;
                for (int u = 0; u < 8; u++) {
                    s += COS[x * 8 + u] * b[r + u];
                }
                // 12 bits of scale, 5 kept for the second pass.
                t[r + x] = s + 64 >> 7;
            }
        }
        for (int c = 0; c < 8; c++) {
            for (int x = 0; x < 8; x++) {
                int s = 0;
                for (int u = 0; u < 8; u++) {
                    s += COS[x * 8 + u] * t[u * 8 + c];
                }
                b[x * 8 + c] = s + (1 << 16) >> 17;
            }
        }
    }

    static final int[] ZIGZAG = {
            0, 1, 8, 16, 9, 2, 3, 10, 17, 24, 32, 25, 18, 11, 4, 5, 12, 19, 26, 33, 40, 48, 41, 34, 27, 20, 13, 6,
            7, 14, 21, 28, 35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51, 58, 59, 52, 45, 38, 31,
            39, 46, 53, 60, 61, 54, 47, 55, 62, 63};
    /** H.262's alternate scan, MPEG-4's alternate vertical one. */
    static final int[] ALTERNATE = {
            0, 8, 16, 24, 1, 9, 2, 10, 17, 25, 32, 40, 48, 56, 57, 49, 41, 33, 26, 18, 3, 11, 4, 12, 19, 27, 34, 42,
            50, 58, 35, 43, 51, 59, 20, 28, 5, 13, 6, 14, 21, 29, 36, 44, 52, 60, 37, 45, 53, 61, 22, 30, 7, 15, 23,
            31, 38, 46, 54, 62, 39, 47, 55, 63};

    // ---- bits and codes -----------------------------------------------------

    /** Bits of {@code [pos, end)}; zeros past the end, which {@link #over} tells. */
    static final class Bits {
        final byte[] d;
        final int endBit;
        int bit;

        Bits(byte[] d, int from, int to) {
            this.d = d;
            this.bit = from * 8;
            this.endBit = to * 8;
        }

        /** The next {@code n} (at most 24) bits, not taken. */
        int peek(int n) {
            int at = bit >> 3;
            int v = 0;
            for (int i = 0; i < 4; i++) {
                int k = at + i;
                v = v << 8 | (k * 8 < endBit ? d[k] & 0xFF : 0);
            }
            return v << (bit & 7) >>> 32 - n;
        }

        int take(int n) {
            if (n == 0) {
                return 0;
            }
            int v = peek(n);
            bit += n;
            return v;
        }

        boolean flag() {
            return take(1) != 0;
        }

        void skip(int n) {
            bit += n;
        }

        boolean over() {
            return bit > endBit;
        }

        /** An unsigned Exp-Golomb code. */
        int ue() {
            int zeros = 0;
            while (zeros < 24 && !flag()) {
                zeros++;
            }
            return (1 << zeros) - 1 + take(zeros);
        }

        int left() {
            return endBit - bit;
        }
    }

    /** A variable length code: its values by the next {@link #max} bits. */
    static final class Vlc {
        static final int BAD = Integer.MIN_VALUE;
        private final int max;
        private final int[] value;
        private final byte[] length;

        /** {@code codes[i]}: value {@code i}'s bits as text ("0010"), null for none. */
        Vlc(String... codes) {
            int m = 0;
            for (String c : codes) {
                m = c == null ? m : Math.max(m, c.length());
            }
            max = m;
            value = new int[1 << m];
            length = new byte[1 << m];
            for (int i = 0; i < codes.length; i++) {
                if (codes[i] != null) {
                    add(codes[i], i);
                }
            }
        }

        private void add(String code, int v) {
            int rest = max - code.length();
            int first = Integer.parseInt(code, 2) << rest;
            Arrays.fill(value, first, first + (1 << rest), v);
            Arrays.fill(length, first, first + (1 << rest), (byte) code.length());
        }

        /** The next code's value, or {@link #BAD}. */
        int read(Bits b) {
            int p = b.peek(max);
            if (length[p] == 0) {
                return BAD;
            }
            b.skip(length[p]);
            return value[p];
        }
    }

    /** {@code from} on, the offset of the next start code's prefix (00 00 01), else the length. */
    static int startCode(byte[] d, int from) {
        for (int i = from; i + 3 < d.length; i++) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) {
                return i;
            }
        }
        return d.length;
    }
}
