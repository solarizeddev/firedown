package com.solarized.firedown.hls;

/**
 * The capture list's perceptual hash of a picture (the native probe's
 * {@code metadata_compute_dhash}, in Java): the picture reduced to 9x8 grey
 * by averaging each output pixel's area, then one bit per horizontal pair
 * of each row, set when the left pixel is brighter. Two copies of one
 * picture at any size give hashes a few bits apart; BrowserDownloadRepository
 * folds them at a Hamming distance of 8 or less.
 *
 * <p>Grey is BT.601 luma from RGB; the native code took swscale's grey of
 * the decoded frame. An affine difference in range does not change a
 * comparison, so the two agree up to rounding and the decoders' own output.
 */
public final class DHash {

    static final int W = 9;
    static final int H = 8;

    private DHash() {}

    /**
     * The hash of {@code argb} ({@code width} x {@code height}, row-major,
     * 0xAARRGGBB; alpha is ignored, as swscale ignores it), or 0 for an empty
     * picture. 0 means "no hash" to the caller.
     */
    public static long of(int[] argb, int width, int height) {
        if (width <= 0 || height <= 0 || argb.length < (long) width * height) {
            return 0;
        }
        double[] grey = new double[W * H];
        double sx = (double) width / W;
        double sy = (double) height / H;
        for (int oy = 0; oy < H; oy++) {
            double y0 = oy * sy;
            double y1 = y0 + sy;
            for (int ox = 0; ox < W; ox++) {
                double x0 = ox * sx;
                double x1 = x0 + sx;
                double sum = 0;
                double area = 0;
                for (int y = (int) y0; y < Math.min(height, (int) Math.ceil(y1)); y++) {
                    double wy = Math.min(y1, y + 1) - Math.max(y0, y);
                    if (wy <= 0) {
                        continue;
                    }
                    int row = y * width;
                    for (int x = (int) x0; x < Math.min(width, (int) Math.ceil(x1)); x++) {
                        double wx = Math.min(x1, x + 1) - Math.max(x0, x);
                        if (wx <= 0) {
                            continue;
                        }
                        int c = argb[row + x];
                        double luma = 0.299 * ((c >> 16) & 0xFF) + 0.587 * ((c >> 8) & 0xFF)
                                + 0.114 * (c & 0xFF);
                        sum += luma * wx * wy;
                        area += wx * wy;
                    }
                }
                grey[oy * W + ox] = area > 0 ? sum / area : 0;
            }
        }
        return fromGrey(grey);
    }

    /** The hash of a 9x8 grey picture, row-major (what the native code compared). */
    public static long fromGrey(double[] grey) {
        long hash = 0;
        int bit = 0;
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < H; x++) {
                // Rounded as the 8-bit output the native code compared, so a
                // tie there is a tie here.
                if (Math.round(grey[y * W + x]) > Math.round(grey[y * W + x + 1])) {
                    hash |= 1L << bit;
                }
                bit++;
            }
        }
        return hash;
    }

    /** Bits that differ. */
    public static int distance(long a, long b) {
        return Long.bitCount(a ^ b);
    }
}
