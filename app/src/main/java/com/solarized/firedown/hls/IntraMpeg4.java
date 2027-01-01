package com.solarized.firedown.hls;

import androidx.annotation.Nullable;

import com.solarized.firedown.hls.IntraPicture.Bits;
import com.solarized.firedown.hls.IntraPicture.Vlc;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * An I-VOP of MPEG-4 Part 2 video (ISO/IEC 14496-2): Simple and Advanced
 * Simple Profile, what DivX 4 on and Xvid write. Both quantisers, prediction
 * of DC and AC, video packets, interlaced pictures. Shapes, static sprites,
 * data partitioning and the studio profiles are refused.
 */
final class IntraMpeg4 {

    private static final int[] DEFAULT_INTRA_MATRIX = {
            8, 17, 18, 19, 21, 23, 25, 27, 17, 18, 19, 21, 23, 25, 27, 28, 20, 21, 22, 23, 24, 26, 28, 30,
            21, 22, 23, 24, 26, 28, 30, 32, 22, 23, 24, 26, 28, 30, 32, 35, 23, 24, 26, 28, 30, 32, 35, 38,
            25, 26, 28, 30, 32, 35, 38, 41, 27, 28, 30, 32, 35, 38, 41, 45};
    private static final int[] ALTERNATE_HORIZONTAL = {
            0, 1, 2, 3, 8, 9, 16, 17, 10, 11, 4, 5, 6, 7, 15, 14, 13, 12, 19, 18, 24, 25, 32, 33, 26, 27, 20, 21,
            22, 23, 28, 29, 30, 31, 34, 35, 40, 41, 48, 49, 42, 43, 36, 37, 38, 39, 44, 45, 46, 47, 50, 51, 56, 57,
            58, 59, 52, 53, 54, 55, 60, 61, 62, 63};
    private static final int[] DC_VLC_BELOW = {32, 13, 15, 17, 19, 21, 23, 0};
    private static final int[] QUANT_CHANGE = {-1, -2, 1, 2};

    /** Table B.6, the intra types: the chroma pattern, 4 more with a new quantiser, 8 the stuffing. */
    private static final Vlc MCBPC = new Vlc("1", "001", "010", "011", "0001", "000001", "000010", "000011",
            "000000001");
    private static final Vlc CBPY = new Vlc("0011", "00101", "00100", "1001", "00011", "0111", "000010", "1011",
            "00010", "000011", "0101", "1010", "0100", "1000", "0110", "11");
    private static final Vlc DC_LUMA = new Vlc("011", "11", "10", "010", "001", "0001", "00001", "000001", "0000001",
            "00000001", "000000001", "0000000001", "00000000001");
    private static final Vlc DC_CHROMA = new Vlc("11", "10", "01", "001", "0001", "00001", "000001", "0000001",
            "00000001", "000000001", "0000000001", "00000000001", "000000000001");

    /** Table B.16: value = last << 12 | run << 6 | level, without the sign; 0 the escape. */
    private static final Vlc AC;
    /** The largest level of a (last, run), and the largest run of a (last, level). */
    private static final int[][] MAX_LEVEL = new int[2][64];
    private static final int[][] MAX_RUN = new int[2][64];

    static {
        String[] codes = {
                // last 0: each run's codes, from level 1 on
                "10 110 1111 01101 01100 010101 010011 010010 0010111 00011111 00011110 00011101 000100101 000100100"
                        + " 000100011 000100001 0000100001 0000100000 0000001111 0000001110 00000000111 00000000110"
                        + " 00000100000 00000100001 000001010000 000001010001 000001010010",
                "1110 010100 0010110 00011100 000100000 000011111 0000001101 00000100010 000001010011 000001010101",
                "01011 0010101 000011110 0000001100 000001010110", "010001 00011011 000011101 0000001011",
                "010000 000100010 0000001010", "001101 000011100 0000001000", "0010010 000011011 000001010100",
                "0010100 000011010 000001010111", "00011001 0000001001", "00011000 00000100011", "00010111",
                "000011001", "000011000", "0000000111", "000001011000", null,
                // last 1
                "0111 001100 00010110 000010111 0000000110 00000000101 00000000100 000001011001",
                "001111 000010110 0000000101", "001110 0000000100", "0010001 00000100100", "0010000 00000100101",
                "0010011 000001011010", "00010101 000001011011", "00010100", "00010011", "00011010", "000010101",
                "000010100", "000010011", "000010010", "000010001", "00000100110", "00000100111", "000001011100",
                "000001011101", "000001011110", "000001011111"};
        String[] table = new String[2 << 12];
        table[0] = "0000011";
        int last = 0;
        int run = 0;
        for (String c : codes) {
            if (c == null) {
                last = 1;
                run = 0;
                continue;
            }
            List<String> levels = new ArrayList<>(Arrays.asList(c.split(" ")));
            for (int l = 1; l <= levels.size(); l++) {
                table[last << 12 | run << 6 | l] = levels.get(l - 1);
                MAX_RUN[last][l] = run;
            }
            MAX_LEVEL[last][run] = levels.size();
            run++;
        }
        AC = new Vlc(table);
    }

    private int objectVersion = 1;
    private int width;
    private int height;
    private int timeBits;
    private boolean interlaced;
    private boolean mpegQuant;
    private boolean resyncMarkers;
    private final int[] matrix = DEFAULT_INTRA_MATRIX.clone();

    private IntraPicture picture;
    private int perRow;
    private int count;
    private boolean alternateVertical;
    private int dcVlcBelow;
    private int quant;

    // Per 8x8 block, luma then each chroma in grids of their own: what the next blocks are predicted from.
    private int[][] dc;
    private int[][] acs;
    private int[] quants;
    /** The packet a macroblock came in; only blocks of the same one predict. */
    private int[] packets;
    private int packet;

    private final int[] block = new int[64];

    @Nullable
    IntraPicture decode(byte[] config, byte[] data) {
        if (!units(config)) {
            return null;
        }
        return units(data) ? picture : null;
    }

    /** False for a stream this does not read. */
    private boolean units(byte[] d) {
        int at = IntraPicture.startCode(d, 0);
        while (at + 4 <= d.length && picture == null) {
            int next = IntraPicture.startCode(d, at + 4);
            int code = d[at + 3] & 0xFF;
            Bits b = new Bits(d, at + 4, next);
            if (code == 0xB5) {
                objectVersion = b.flag() ? b.take(4) : 1;
            } else if (code >= 0x20 && code <= 0x2F) {
                if (!layer(b)) {
                    return false;
                }
            } else if (code == 0xB6 && width > 0) {
                plane(b);
            }
            at = next;
        }
        return true;
    }

    private boolean layer(Bits b) {
        b.skip(1 + 8);
        int version = objectVersion;
        if (b.flag()) {
            version = b.take(4);
            b.skip(3);
        }
        if (b.take(4) == 15) {
            b.skip(16);
        }
        if (b.flag()) {
            b.skip(3);
            if (b.flag()) {
                b.skip(79);
            }
        }
        if (b.take(2) != 0) {
            return false;
        }
        b.skip(1);
        int resolution = b.take(16);
        timeBits = Math.max(1, 32 - Integer.numberOfLeadingZeros(Math.max(1, resolution) - 1));
        b.skip(1);
        if (b.flag()) {
            b.skip(timeBits);
        }
        b.skip(1);
        width = b.take(13);
        b.skip(1);
        height = b.take(13);
        b.skip(1);
        interlaced = b.flag();
        b.skip(1);
        int sprite = b.take(version == 1 ? 1 : 2);
        if (sprite == 1) {
            return false;
        }
        if (sprite == 2) {
            b.skip(6 + 2 + 1);
        }
        if (b.flag()) {
            // Not 8 bits a sample.
            return false;
        }
        mpegQuant = b.flag();
        System.arraycopy(DEFAULT_INTRA_MATRIX, 0, matrix, 0, 64);
        if (mpegQuant) {
            if (b.flag()) {
                matrix(b, matrix);
            }
            if (b.flag()) {
                matrix(b, new int[64]);
            }
        }
        if (version != 1) {
            b.skip(1);
        }
        if (!b.flag()) {
            // Complexity estimation: fields in every VOP header this does not read.
            return false;
        }
        resyncMarkers = !b.flag();
        boolean partitioned = b.flag();
        return !partitioned && !b.over();
    }

    /** A matrix may stop short with a 0: its last value fills the rest. */
    private static void matrix(Bits b, int[] m) {
        int last = 8;
        boolean ended = false;
        for (int i = 0; i < 64; i++) {
            int v = ended ? 0 : b.take(8);
            ended |= v == 0;
            last = v == 0 ? last : v;
            m[IntraPicture.ZIGZAG[i]] = last;
        }
    }

    private void time(Bits b) {
        while (b.flag() && !b.over()) {
            continue;
        }
        b.skip(1 + timeBits + 1);
    }

    private void plane(Bits b) {
        if (b.take(2) != 0) {
            return;
        }
        time(b);
        if (!b.flag()) {
            return;
        }
        dcVlcBelow = DC_VLC_BELOW[b.take(3)];
        alternateVertical = false;
        if (interlaced) {
            b.skip(1);
            alternateVertical = b.flag();
        }
        quant = b.take(5);
        IntraPicture p = IntraPicture.create(width, height, 1);
        if (p == null || quant == 0) {
            return;
        }
        perRow = p.stride / 16;
        count = perRow * ((height + 15) / 16);
        int n = perRow * (p.rows / 16);
        dc = new int[][] {new int[n * 4], new int[n], new int[n]};
        acs = new int[][] {new int[n * 4 * 14], new int[n * 14], new int[n * 14]};
        quants = new int[n];
        packets = new int[n];
        packet = 1;
        picture = p;
        int done = 0;
        int mb = 0;
        while (mb < count) {
            if (!macroblock(b, mb)) {
                // Damage: on with the next packet, when there is one.
                if (!resyncMarkers || !nextPacket(b)) {
                    break;
                }
                mb = packetHeader(b);
                continue;
            }
            done++;
            mb++;
            if (resyncMarkers && mb < count && atResync(b)) {
                mb = packetHeader(b);
            }
        }
        if (done == 0) {
            picture = null;
        }
    }

    /** Whether the next byte boundary, past its 0111 stuffing, starts a video packet; then b is there. */
    private static boolean atResync(Bits b) {
        int pad = 8 - (b.bit & 7);
        if (b.peek(pad) != (1 << pad - 1) - 1) {
            return false;
        }
        int was = b.bit;
        b.skip(pad);
        if (b.left() > 17 && b.peek(17) == 1) {
            return true;
        }
        b.bit = was;
        return false;
    }

    private static boolean nextPacket(Bits b) {
        b.bit = (b.bit >> 3) + 1 << 3;
        for (; b.left() > 32; b.skip(8)) {
            if (b.peek(17) == 1) {
                return true;
            }
        }
        return false;
    }

    /** The macroblock the packet starts with, or {@link #count} for none. */
    private int packetHeader(Bits b) {
        b.skip(17);
        int mb = b.take(Math.max(1, 32 - Integer.numberOfLeadingZeros(count - 1)));
        int q = b.take(5);
        if (b.flag()) {
            time(b);
            b.skip(2);
            dcVlcBelow = DC_VLC_BELOW[b.take(3)];
        }
        packet++;
        quant = q != 0 ? q : quant;
        return b.over() ? count : mb;
    }

    private boolean macroblock(Bits b, int mb) {
        int type;
        do {
            type = MCBPC.read(b);
            if (type == Vlc.BAD || b.over()) {
                return false;
            }
        } while (type == 8);
        boolean predictAc = b.flag();
        int luma = CBPY.read(b);
        if (luma == Vlc.BAD) {
            return false;
        }
        int coded = luma << 2 | type & 3;
        boolean dcVlc = quant < dcVlcBelow;
        if (type >= 4) {
            quant = Math.max(1, Math.min(31, quant + QUANT_CHANGE[b.take(2)]));
        }
        boolean fields = interlaced && b.flag();
        quants[mb] = quant;
        packets[mb] = packet;
        IntraPicture p = picture;
        int row = mb / perRow;
        int column = mb % perRow;
        for (int i = 0; i < 6; i++) {
            if (!block(b, mb, i, (coded >> 5 - i & 1) != 0, predictAc, dcVlc)) {
                packets[mb] = 0;
                return false;
            }
            if (i < 4) {
                int at = row * 16 * p.stride + column * 16 + (i & 1) * 8;
                IntraPicture.put(block, p.y, at + (i >> 1) * (fields ? 1 : 8) * p.stride, p.stride * (fields ? 2 : 1));
            } else {
                IntraPicture.put(block, i == 4 ? p.cb : p.cr, row * 8 * p.chromaStride + column * 8, p.chromaStride);
            }
        }
        return !b.over();
    }

    /** DC_scaler, 7.4.4.1. */
    private static int dcScale(int q, boolean luma) {
        if (q <= 4) {
            return 8;
        }
        if (luma) {
            return q <= 8 ? 2 * q : q <= 24 ? q + 8 : 2 * q - 16;
        }
        return q <= 24 ? (q + 13) / 2 : q - 6;
    }

    /** {@code a / b} to the nearest, halves away from zero. */
    private static int divide(int a, int b) {
        return a >= 0 ? (a + b / 2) / b : -((-a + b / 2) / b);
    }

    private boolean block(Bits b, int mb, int i, boolean coded, boolean predictAc, boolean dcVlc) {
        Arrays.fill(block, 0);
        boolean luma = i < 4;
        int plane = luma ? 0 : i - 3;
        int across = luma ? 2 : 1;
        int wide = perRow * across;
        int bx = mb % perRow * across + (luma ? i & 1 : 0);
        int by = mb / perRow * across + (luma ? i >> 1 : 0);
        int at = by * wide + bx;
        boolean left = bx > 0 && same(mb, bx - 1, by, across);
        boolean above = by > 0 && same(mb, bx, by - 1, across);
        boolean corner = bx > 0 && by > 0 && same(mb, bx - 1, by - 1, across);
        int[] d = dc[plane];
        int dcA = left ? d[at - 1] : 1024;
        int dcB = corner ? d[at - wide - 1] : 1024;
        int dcC = above ? d[at - wide] : 1024;
        boolean fromAbove = Math.abs(dcA - dcB) < Math.abs(dcB - dcC);

        int next = 0;
        if (dcVlc) {
            int size = (luma ? DC_LUMA : DC_CHROMA).read(b);
            if (size == Vlc.BAD) {
                return false;
            }
            if (size > 0) {
                int v = b.take(size);
                block[0] = v < 1 << size - 1 ? v - (1 << size) + 1 : v;
                if (size > 8) {
                    b.skip(1);
                }
            }
            next = 1;
        }
        int[] scan = alternateVertical ? IntraPicture.ALTERNATE
                : !predictAc ? IntraPicture.ZIGZAG
                : fromAbove ? ALTERNATE_HORIZONTAL : IntraPicture.ALTERNATE;
        if (coded && !coefficients(b, scan, next)) {
            return false;
        }

        // Prediction: of the levels, in this block's quantiser.
        int scale = dcScale(quant, luma);
        block[0] = Math.max(0, Math.min(2047, (block[0] + divide(fromAbove ? dcC : dcA, scale)) * scale));
        d[at] = block[0];
        int[] kept = acs[plane];
        if (predictAc && (fromAbove ? above : left)) {
            int from = (fromAbove ? at - wide : at - 1) * 14 + (fromAbove ? 0 : 7);
            int theirs = quants[macroblockOf(fromAbove ? bx : bx - 1, fromAbove ? by - 1 : by, across)];
            for (int k = 1; k < 8; k++) {
                block[fromAbove ? k : k * 8] += divide(kept[from + k - 1] * theirs, quant);
            }
        }
        for (int k = 1; k < 8; k++) {
            kept[at * 14 + k - 1] = block[k];
            kept[at * 14 + 6 + k] = block[k * 8];
        }

        int sum = block[0];
        for (int k = 1; k < 64; k++) {
            int l = block[k];
            if (l == 0) {
                continue;
            }
            int m = Math.abs(l);
            int v = mpegQuant ? 2 * m * matrix[k] * quant / 16 : quant * (2 * m + 1) - (quant & 1 ^ 1);
            block[k] = l < 0 ? -Math.min(2048, v) : Math.min(2047, v);
            sum += block[k];
        }
        if (mpegQuant && (sum & 1) == 0) {
            block[63] ^= 1;
        }
        IntraPicture.idct(block);
        return true;
    }

    private int macroblockOf(int bx, int by, int across) {
        return by / across * perRow + bx / across;
    }

    private boolean same(int mb, int bx, int by, int across) {
        return packets[macroblockOf(bx, by, across)] == packets[mb];
    }

    private boolean coefficients(Bits b, int[] scan, int i) {
        while (true) {
            int v = AC.read(b);
            if (v == Vlc.BAD || b.over()) {
                return false;
            }
            int last;
            int run;
            int level;
            if (v != 0) {
                last = v >> 12;
                run = v >> 6 & 63;
                level = v & 63;
            } else if (b.take(2) == 3) {
                // Fixed lengths, a marker on each side of the level.
                last = b.take(1);
                run = b.take(6);
                b.skip(1);
                level = b.take(12) << 20 >> 20;
                b.skip(1);
                i += run;
                if (i > 63 || level == 0) {
                    return false;
                }
                block[scan[i++]] = level;
                if (last == 1) {
                    return true;
                }
                continue;
            } else {
                // One bit for a larger level, two for a longer run.
                b.skip(-2);
                boolean longer = b.flag();
                if (longer) {
                    b.skip(1);
                }
                v = AC.read(b);
                if (v == Vlc.BAD || v == 0) {
                    return false;
                }
                last = v >> 12;
                run = v >> 6 & 63;
                level = v & 63;
                if (longer) {
                    run += MAX_RUN[last][level] + 1;
                } else {
                    level += MAX_LEVEL[last][run];
                }
            }
            i += run;
            if (i > 63) {
                return false;
            }
            block[scan[i++]] = b.flag() ? -level : level;
            if (last == 1) {
                return true;
            }
        }
    }
}
