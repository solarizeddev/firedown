package com.solarized.firedown.hls;

/**
 * Puts right the time Media3's H262Reader guesses for an MPEG-2 picture whose
 * PES packet carried no PTS of its own (a program stream pack often starts two
 * small pictures, and only the first gets the packet's PTS). The reader gives
 * such a picture the previous picture's time plus one frame, which is right in
 * decode order only: a B-frame is shown before the reference decoded ahead of
 * it, so it lands on another frame's time and the order breaks.
 *
 * <p>The picture header's {@code temporal_reference} (ISO/IEC 13818-2 6.3.9) is
 * its place in display order within the GOP, so a guessed time becomes the
 * previous picture's plus the difference of the two references, in frames. A
 * time is taken as guessed only when it is exactly the reader's previous time
 * plus a frame (its own arithmetic, from the sequence header's frame rate)
 * while the references say otherwise: a real PTS agrees with them. A GOP
 * header starts the references over. Pure Java: the JDK harness runs it.
 */
final class Mpeg2Times {

    /** frame_rate_code 1-8 (13818-2 table 6-4) as numerator, denominator. */
    private static final int[][] RATES = {{24000, 1001}, {24, 1}, {25, 1}, {30000, 1001},
            {30, 1}, {50, 1}, {60000, 1001}, {60, 1}};

    /** One frame, µs, as the reader computes it; 0 before a sequence header. */
    private long frameUs;
    /** The reader's own time for the previous picture, and the one written. */
    private long previousReaderUs = Long.MIN_VALUE;
    private long previousUs;
    private int previousTr = -1;

    /** The picture's time, corrected when the reader guessed it. */
    long correct(byte[] d, int from, int to, long timeUs) {
        int tr = -1;
        boolean gop = false;
        for (int i = from; i + 7 < to; i++) {
            if (d[i] != 0 || d[i + 1] != 0 || d[i + 2] != 1) {
                continue;
            }
            int code = d[i + 3] & 0xFF;
            if (code == 0xB3) {
                int rate = d[i + 7] & 0x0F;
                if (rate >= 1 && rate <= RATES.length) {
                    // H262Reader's own arithmetic, so a guess matches it exactly.
                    frameUs = 1_000_000L * RATES[rate - 1][1] / RATES[rate - 1][0];
                }
            } else if (code == 0xB8) {
                gop = true;
            } else if (code == 0x00) {
                tr = ((d[i + 4] & 0xFF) << 2) | ((d[i + 5] & 0xFF) >>> 6);
                break;
            }
        }
        if (tr < 0) {
            return timeUs;
        }
        long out = timeUs;
        if (!gop && frameUs > 0 && previousTr >= 0 && previousReaderUs != Long.MIN_VALUE) {
            int steps = tr - previousTr;
            boolean guessed = timeUs == previousReaderUs + frameUs;
            if (guessed && steps != 1) {
                out = previousUs + (long) steps * frameUs;
            }
        }
        previousReaderUs = timeUs;
        previousUs = out;
        previousTr = tr;
        return out;
    }
}
