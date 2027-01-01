package com.solarized.firedown.hls;

import androidx.annotation.Nullable;

import com.solarized.firedown.hls.IntraPicture.Bits;
import com.solarized.firedown.hls.IntraPicture.Vlc;

import java.util.Arrays;

/**
 * An I picture of MPEG-1 (ISO/IEC 11172-2) or MPEG-2 (ITU-T H.262) video:
 * 4:2:0 and 4:2:2, frames and fields, every quantiser and scan. A picture
 * whose other field is not intra is shown from the one that is.
 */
final class IntraMpeg2 {

    private static final int[] DEFAULT_INTRA_MATRIX = {
            8, 16, 19, 22, 26, 27, 29, 34, 16, 16, 22, 24, 27, 29, 34, 37, 19, 22, 26, 27, 29, 34, 34, 38,
            22, 22, 26, 27, 29, 34, 37, 40, 22, 26, 27, 29, 32, 35, 40, 48, 26, 27, 29, 32, 35, 40, 48, 58,
            26, 27, 29, 34, 38, 46, 56, 69, 27, 29, 35, 38, 46, 56, 69, 83};
    private static final int[] NON_LINEAR_SCALE = {
            0, 1, 2, 3, 4, 5, 6, 7, 8, 10, 12, 14, 16, 18, 20, 22, 24, 28, 32, 36, 40, 44, 48, 52, 56, 64, 72, 80,
            88, 96, 104, 112};

    /** Table B.1; 34 is the escape, 35 MPEG-1's stuffing. */
    private static final Vlc ADDRESS_INCREMENT = new Vlc(null, "1", "011", "010", "0011", "0010", "00011", "00010",
            "0000111", "0000110", "00001011", "00001010", "00001001", "00001000", "00000111", "00000110",
            "0000010111", "0000010110", "0000010101", "0000010100", "0000010011", "0000010010", "00000100011",
            "00000100010", "00000100001", "00000100000", "00000011111", "00000011110", "00000011101", "00000011100",
            "00000011011", "00000011010", "00000011001", "00000011000", "00000001000", "00000001111");
    /** Table B.10, without the sign. */
    private static final Vlc MOTION_CODE = new Vlc("1", "01", "001", "0001", "000011", "0000101", "0000100",
            "0000011", "000001011", "000001010", "000001001", "0000010001", "0000010000", "0000001111", "0000001110",
            "0000001101", "0000001100");
    private static final Vlc DC_LUMA = new Vlc("100", "00", "01", "101", "110", "1110", "11110", "111110", "1111110",
            "11111110", "111111110", "111111111");
    private static final Vlc DC_CHROMA = new Vlc("00", "01", "10", "110", "1110", "11110", "111110", "1111110",
            "11111110", "111111110", "1111111110", "1111111111");

    private static final int END = 0;
    private static final int ESCAPE = 1;
    /** Tables B.14 and B.15: run << 8 | level, without the sign. */
    private static final Vlc AC_ZERO = coefficients(false);
    private static final Vlc AC_ONE = coefficients(true);

    private boolean mpeg2;
    private int width;
    private int height;
    private int chroma = 1;
    private final int[] lumaMatrix = DEFAULT_INTRA_MATRIX.clone();
    private final int[] chromaMatrix = DEFAULT_INTRA_MATRIX.clone();

    private boolean intra;
    /** 1 top field, 2 bottom field, 3 frame. */
    private int structure;
    private int dcPrecision;
    private boolean framePredFrameDct;
    private boolean concealment;
    private boolean nonLinear;
    private boolean alternateScan;
    private final int[] fCode = new int[2];
    private Vlc ac;

    @Nullable private IntraPicture picture;
    private int fieldsDone;
    private int macroblocks;

    private final int[] dc = new int[3];
    private final int[] block = new int[64];

    /** {@code config}: the sequence header, when the samples do not repeat it. */
    @Nullable
    IntraPicture decode(byte[] config, byte[] data) {
        units(config);
        units(data);
        if (picture == null || macroblocks == 0) {
            return null;
        }
        if (fieldsDone == 1 || fieldsDone == 2) {
            doubleField(picture, fieldsDone == 2);
        }
        return picture;
    }

    private void units(byte[] d) {
        int at = IntraPicture.startCode(d, 0);
        while (at + 4 <= d.length) {
            int next = IntraPicture.startCode(d, at + 4);
            int code = d[at + 3] & 0xFF;
            Bits b = new Bits(d, at + 4, next);
            if (code == 0xB3) {
                sequence(b);
            } else if (code == 0xB5) {
                extension(b);
            } else if (code == 0x00) {
                if (picture != null && fieldsDone == 3) {
                    return;
                }
                pictureHeader(b);
            } else if (code >= 1 && code <= 0xAF && intra) {
                // A damaged slice ends at its damage: the rest is worth showing.
                slice(b, code);
            }
            at = next;
        }
    }

    private void sequence(Bits b) {
        width = b.take(12);
        height = b.take(12);
        b.skip(4 + 4 + 18 + 1 + 10 + 1);
        System.arraycopy(DEFAULT_INTRA_MATRIX, 0, lumaMatrix, 0, 64);
        if (b.flag()) {
            matrix(b, lumaMatrix);
        }
        System.arraycopy(lumaMatrix, 0, chromaMatrix, 0, 64);
        mpeg2 = false;
        chroma = 1;
    }

    private static void matrix(Bits b, int[] m) {
        for (int i = 0; i < 64; i++) {
            m[IntraPicture.ZIGZAG[i]] = Math.max(1, b.take(8));
        }
    }

    private void extension(Bits b) {
        int id = b.take(4);
        if (id == 1) {
            mpeg2 = true;
            b.skip(8 + 1);
            chroma = b.take(2);
            width |= b.take(2) << 12;
            height |= b.take(2) << 12;
        } else if (id == 3) {
            if (b.flag()) {
                matrix(b, lumaMatrix);
                System.arraycopy(lumaMatrix, 0, chromaMatrix, 0, 64);
            }
            if (b.flag()) {
                b.skip(64 * 8);
            }
            if (b.flag()) {
                matrix(b, chromaMatrix);
            }
        } else if (id == 8) {
            fCode[0] = b.take(4);
            fCode[1] = b.take(4);
            b.skip(8);
            dcPrecision = b.take(2);
            structure = b.take(2);
            b.skip(1);
            framePredFrameDct = b.flag();
            concealment = b.flag();
            nonLinear = b.flag();
            ac = b.flag() ? AC_ONE : AC_ZERO;
            alternateScan = b.flag();
        }
    }

    private void pictureHeader(Bits b) {
        b.skip(10);
        intra = b.take(3) == 1;
        structure = 3;
        dcPrecision = 0;
        framePredFrameDct = true;
        concealment = false;
        nonLinear = false;
        alternateScan = false;
        ac = AC_ZERO;
    }

    private void slice(Bits b, int code) {
        if (structure == 0) {
            return;
        }
        if (picture == null) {
            picture = IntraPicture.create(width, height, chroma);
            if (picture == null) {
                intra = false;
                return;
            }
        }
        boolean field = structure != 3;
        int row = code - 1;
        if (mpeg2 && height > 2800) {
            row += b.take(3) << 7;
        }
        int scale = scale(b.take(5));
        if (mpeg2 && b.peek(1) == 1) {
            b.skip(9);
        }
        while (b.flag()) {
            b.skip(8);
        }
        Arrays.fill(dc, 128 << dcPrecision);
        int perRow = picture.stride / 16;
        int mbRows = (height + 15) / 16;
        if (mpeg2) {
            mbRows = field ? (height + 31) / 32 : Math.min(picture.rows / 16, mbRows + 1);
        }
        int column = -1;
        while (b.left() > 0 && b.peek(23) != 0) {
            int step = 0;
            int v;
            while ((v = ADDRESS_INCREMENT.read(b)) >= 34) {
                step += v == 34 ? 33 : 0;
                if (b.over()) {
                    return;
                }
            }
            if (v == Vlc.BAD) {
                return;
            }
            column += step + v;
            if (column >= perRow) {
                // MPEG-1 slices run on over the rows.
                row += column / perRow;
                column %= perRow;
            }
            if (row >= mbRows) {
                return;
            }
            boolean quant = !b.flag();
            if (quant && !b.flag()) {
                return;
            }
            boolean fieldDct = !field && !framePredFrameDct && b.flag();
            if (quant) {
                scale = scale(b.take(5));
            }
            if (concealment) {
                if (field) {
                    b.skip(1);
                }
                if (!vector(b, fCode[0]) || !vector(b, fCode[1])) {
                    return;
                }
                b.skip(1);
            }
            if (scale == 0 || !macroblock(b, row, column, scale, field, fieldDct)) {
                return;
            }
            macroblocks++;
            fieldsDone |= structure;
        }
    }

    private int scale(int code) {
        return nonLinear ? NON_LINEAR_SCALE[code] : 2 * code;
    }

    private static boolean vector(Bits b, int fCode) {
        int code = MOTION_CODE.read(b);
        if (code == Vlc.BAD) {
            return false;
        }
        if (code != 0) {
            b.skip(1 + (fCode > 1 && fCode < 10 ? fCode - 1 : 0));
        }
        return true;
    }

    private boolean macroblock(Bits b, int row, int column, int scale, boolean field, boolean fieldDct) {
        IntraPicture p = picture;
        int lines = field ? 2 : 1;
        int from = structure == 2 ? 1 : 0;
        int yAt = (row * 16 * lines + from) * p.stride + column * 16;
        for (int i = 0; i < 4; i++) {
            if (!block(b, 0, lumaMatrix, scale)) {
                return false;
            }
            int at = fieldDct ? yAt + (i >> 1) * p.stride : yAt + (i >> 1) * 8 * lines * p.stride;
            IntraPicture.put(block, p.y, at + (i & 1) * 8, p.stride * (fieldDct ? 2 : lines));
        }
        boolean tall = p.chromaRows == p.rows;
        int cAt = (row * (tall ? 16 : 8) * lines + from) * p.chromaStride + column * 8;
        boolean chromaFields = fieldDct && tall;
        for (int i = 0; i < (tall ? 4 : 2); i++) {
            if (!block(b, 1 + (i & 1), chromaMatrix, scale)) {
                return false;
            }
            int at = chromaFields ? cAt + (i >> 1) * p.chromaStride : cAt + (i >> 1) * 8 * lines * p.chromaStride;
            IntraPicture.put(block, (i & 1) == 0 ? p.cb : p.cr, at, p.chromaStride * (chromaFields ? 2 : lines));
        }
        return true;
    }

    /** The next block's samples into {@link #block}. */
    private boolean block(Bits b, int component, int[] matrix, int scale) {
        Arrays.fill(block, 0);
        int size = (component == 0 ? DC_LUMA : DC_CHROMA).read(b);
        if (size == Vlc.BAD) {
            return false;
        }
        if (size > 0) {
            int v = b.take(size);
            dc[component] += v < 1 << size - 1 ? v - (1 << size) + 1 : v;
        }
        block[0] = dc[component] * (8 >> dcPrecision);
        int sum = block[0];
        int[] scan = alternateScan ? IntraPicture.ALTERNATE : IntraPicture.ZIGZAG;
        int i = 0;
        while (true) {
            int v = ac.read(b);
            if (v == END) {
                break;
            }
            if (v == Vlc.BAD || b.over()) {
                return false;
            }
            int run;
            int level;
            if (v == ESCAPE) {
                run = b.take(6);
                if (mpeg2) {
                    level = b.take(12) << 20 >> 20;
                } else {
                    level = b.take(8) << 24 >> 24;
                    if (level == 0) {
                        level = b.take(8);
                    } else if (level == -128) {
                        level = b.take(8) - 256;
                    }
                }
            } else {
                run = v >> 8;
                level = v == FIRST ? 1 : v & 0xFF;
                level = b.flag() ? -level : level;
            }
            i += run + 1;
            if (i > 63) {
                return false;
            }
            int at = scan[i];
            int c = level * matrix[at] * scale / 16;
            if (!mpeg2 && (c & 1) == 0) {
                c -= Integer.signum(c);
            }
            c = Math.max(-2048, Math.min(2047, c));
            block[at] = c;
            sum += c;
        }
        if (mpeg2 && (sum & 1) == 0) {
            block[63] ^= 1;
        }
        IntraPicture.idct(block);
        return true;
    }

    /** The lines of the field that came, in place of the other's. */
    private static void doubleField(IntraPicture p, boolean bottom) {
        doubleLines(p.y, p.stride, bottom);
        doubleLines(p.cb, p.chromaStride, bottom);
        doubleLines(p.cr, p.chromaStride, bottom);
    }

    private static void doubleLines(byte[] plane, int stride, boolean bottom) {
        for (int at = 0; at + 2 * stride <= plane.length; at += 2 * stride) {
            System.arraycopy(plane, bottom ? at + stride : at, plane, bottom ? at : at + stride, stride);
        }
    }

    private static Vlc coefficients(boolean one) {
        String[] t = new String[32 << 8];
        // The codes both tables share: "run/level code".
        put(t, "3/3 000000011100 4/3 000000010010 6/2 000000011110 7/2 000000010101 8/2 000000010001"
                + " 17/1 000000011111 18/1 000000011010 19/1 000000011001 20/1 000000010111 21/1 000000010110"
                + " 1/6 0000000010110 1/7 0000000010101 2/5 0000000010100 3/4 0000000010011 5/3 0000000010010"
                + " 9/2 0000000010001 10/2 0000000010000 22/1 0000000011111 23/1 0000000011110 24/1 0000000011101"
                + " 25/1 0000000011100 26/1 0000000011011"
                + " 0/16 00000000011111 0/17 00000000011110 0/18 00000000011101 0/19 00000000011100"
                + " 0/20 00000000011011 0/21 00000000011010 0/22 00000000011001 0/23 00000000011000"
                + " 0/24 00000000010111 0/25 00000000010110 0/26 00000000010101 0/27 00000000010100"
                + " 0/28 00000000010011 0/29 00000000010010 0/30 00000000010001 0/31 00000000010000"
                + " 0/32 000000000011000 0/33 000000000010111 0/34 000000000010110 0/35 000000000010101"
                + " 0/36 000000000010100 0/37 000000000010011 0/38 000000000010010 0/39 000000000010001"
                + " 0/40 000000000010000 1/8 000000000011111 1/9 000000000011110 1/10 000000000011101"
                + " 1/11 000000000011100 1/12 000000000011011 1/13 000000000011010 1/14 000000000011001"
                + " 1/15 0000000000010011 1/16 0000000000010010 1/17 0000000000010001 1/18 0000000000010000"
                + " 6/3 0000000000010100 11/2 0000000000011010 12/2 0000000000011001 13/2 0000000000011000"
                + " 14/2 0000000000010111 15/2 0000000000010110 16/2 0000000000010101 27/1 0000000000011111"
                + " 28/1 0000000000011110 29/1 0000000000011101 30/1 0000000000011100 31/1 0000000000011011");
        put(t, one
                ? "0/1 10 1/1 010 0/2 110 2/1 00101 0/3 0111 3/1 00111 4/1 000110 1/2 00110 5/1 000111 6/1 0000110"
                + " 7/1 0000100 0/4 11100 2/2 0000111 8/1 0000101 9/1 1111000 0/5 11101 0/6 000101 1/3 1111001"
                + " 3/2 00100110 10/1 1111010 11/1 00100001 12/1 00100101 13/1 00100100 0/7 000100 1/4 00100111"
                + " 2/3 11111100 4/2 11111101 5/2 000000100 14/1 000000101 15/1 000000111 16/1 0000001101"
                + " 0/8 1111011 0/9 1111100 0/10 00100011 0/11 00100010 1/5 00100000 2/4 0000001100"
                + " 0/12 11111010 0/13 11111011 0/14 11111110 0/15 11111111"
                : "0/1 11 1/1 011 0/2 0100 2/1 0101 0/3 00101 3/1 00111 4/1 00110 1/2 000110 5/1 000111 6/1 000101"
                + " 7/1 000100 0/4 0000110 2/2 0000100 8/1 0000111 9/1 0000101 0/5 00100110 0/6 00100001"
                + " 1/3 00100101 3/2 00100100 10/1 00100111 11/1 00100011 12/1 00100010 13/1 00100000"
                + " 0/7 0000001010 1/4 0000001100 2/3 0000001011 4/2 0000001111 5/2 0000001001 14/1 0000001110"
                + " 15/1 0000001101 16/1 0000001000 0/8 000000011101 0/9 000000011000 0/10 000000010011"
                + " 0/11 000000010000 1/5 000000011011 2/4 000000010100"
                + " 0/12 0000000011010 0/13 0000000011001 0/14 0000000011000 0/15 0000000010111");
        // Run 0 level 1 sits at 1, which is the escape here: it is moved.
        t[FIRST] = t[1];
        t[END] = one ? "0110" : "10";
        t[ESCAPE] = "000001";
        return new Vlc(t);
    }

    /** Where run 0, level 1 is kept: run 0, a level no table has. */
    private static final int FIRST = 0xFF;

    private static void put(String[] t, String pairs) {
        String[] s = pairs.trim().split(" ");
        for (int i = 0; i < s.length; i += 2) {
            int slash = s[i].indexOf('/');
            t[Integer.parseInt(s[i].substring(0, slash)) << 8 | Integer.parseInt(s[i].substring(slash + 1))] = s[i + 1];
        }
    }
}
