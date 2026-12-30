package com.solarized.firedown.hls;

import java.util.Arrays;

/**
 * Where the NAL units of an Annex B sample are, for writing them length-
 * prefixed. The same split as Media3's {@code AnnexBUtils.findNalUnits} (a
 * unit ends at 00 00 00 or 00 00 01, zeros before a start code belong to
 * none), but over the array, three bytes a step, with nothing allocated per
 * sample: Media3's goes byte by byte through a ByteBuffer and copies the
 * sample four times, which was most of the time a 4K download took.
 */
final class NalUnits {

    private int[] starts = new int[16];
    private int[] ends = new int[16];
    private int count;

    /** Finds the units of {@code d[from, to)}. Throws {@link IllegalStateException} if it is not Annex B. */
    void find(byte[] d, int from, int to) {
        count = 0;
        int i = from;
        while (i < to) {
            // Zeros, then 01: the start code.
            int z = i;
            while (z < to && d[z] == 0) {
                z++;
            }
            if (z == to) {
                if (count == 0) {
                    throw new IllegalStateException("no NAL unit");
                }
                return;
            }
            if (d[z] != 1 || z - i < 2) {
                throw new IllegalStateException("not Annex B");
            }
            int start = z + 1;
            int end = end(d, start, to);
            add(start, end);
            i = end;
        }
    }

    private static int end(byte[] d, int from, int to) {
        int last = to - 2;
        int i = from;
        while (i < last) {
            byte c = d[i + 2];
            if ((c & 0xFE) != 0) {
                i += 3;
            } else if (d[i] == 0 && d[i + 1] == 0) {
                return i;
            } else {
                i++;
            }
        }
        return to;
    }

    private void add(int start, int end) {
        if (count == starts.length) {
            starts = Arrays.copyOf(starts, count * 2);
            ends = Arrays.copyOf(ends, count * 2);
        }
        starts[count] = start;
        ends[count++] = end;
    }

    int count() {
        return count;
    }

    int start(int unit) {
        return starts[unit];
    }

    int length(int unit) {
        return ends[unit] - starts[unit];
    }

    /** The sample's size with a four-byte length before each unit. */
    int avccSize() {
        int size = 4 * count;
        for (int i = 0; i < count; i++) {
            size += length(i);
        }
        return size;
    }
}
