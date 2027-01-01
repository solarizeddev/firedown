package com.solarized.firedown.hls;

import java.nio.ByteBuffer;

/**
 * A decoded 4:2:0 frame as a video decoder lays it out (three planes with
 * their own row and pixel strides, 8 bits a sample, or 10 in the upper bits of
 * two bytes), and its pixels as ARGB. An HDR10 picture is brought to the
 * screen's range: shown as it is it would be grey and dark.
 */
public final class YuvFrame {

    /** How the colours were made ({@link #matrix}). */
    public static final int BT601 = 0;
    public static final int BT709 = 1;
    public static final int BT2020 = 2;

    public ByteBuffer y;
    public ByteBuffer u;
    public ByteBuffer v;
    public int yRow;
    public int uRow;
    public int vRow;
    public int yPixel;
    public int uPixel;
    public int vPixel;
    /** Two bytes a sample, the value in the upper bits (P010). */
    public boolean wide;
    /** The picture inside the planes. */
    public int left;
    public int top;
    public int width;
    public int height;
    public int matrix;
    public boolean fullRange;
    /** SMPTE ST 2084 (PQ). HLG is made to be shown as it is. */
    public boolean pq;

    /** What white is in a PQ picture (ITU-R BT.2408), and the brightest light kept apart from it, in nits. */
    private static final double WHITE = 203;
    private static final double PEAK = 1000;
    private static final int LINEAR = 1 << 12;

    /** Every {@code step}-th pixel both ways, {@link IntraPicture#sampled} sides. */
    public int[] argb(int step) {
        double kr = matrix == BT601 ? 0.299 : matrix == BT709 ? 0.2126 : 0.2627;
        double kb = matrix == BT601 ? 0.114 : matrix == BT709 ? 0.0722 : 0.0593;
        double kg = 1 - kr - kb;
        float luma = (float) (1 / (fullRange ? 255.0 : 219.0));
        float chroma = (float) (1 / (fullRange ? 255.0 : 224.0));
        float black = fullRange ? 0 : 16;
        float rv = (float) (2 * (1 - kr));
        float bu = (float) (2 * (1 - kb));
        float gv = (float) (2 * (1 - kr) * kr / kg);
        float gu = (float) (2 * (1 - kb) * kb / kg);
        float[] light = pq ? lightOfPq() : null;
        byte[] gamma = pq ? gamma() : null;
        int[] out = new int[IntraPicture.sampled(width, step) * IntraPicture.sampled(height, step)];
        for (int row = 0, o = 0; row < height; row += step) {
            int yAt = (top + row) * yRow;
            int uAt = (top + row >> 1) * uRow;
            int vAt = (top + row >> 1) * vRow;
            for (int col = 0; col < width; col += step) {
                int x = left + col;
                float l = (sample(y, yAt + x * yPixel) - black) * luma;
                float cb = (sample(u, uAt + (x >> 1) * uPixel) - 128) * chroma;
                float cr = (sample(v, vAt + (x >> 1) * vPixel) - 128) * chroma;
                float r = l + rv * cr;
                float g = l - gu * cb - gv * cr;
                float b = l + bu * cb;
                out[o++] = pq ? toned(r, g, b, light, gamma)
                        : 0xFF000000 | to8(r) << 16 | to8(g) << 8 | to8(b);
            }
        }
        return out;
    }

    /** A sample on the 8-bit scale, with the fraction two more bits give. */
    private float sample(ByteBuffer plane, int at) {
        return wide ? (plane.get(at + 1) & 0xFF) + (plane.get(at) & 0xFF) / 256f : plane.get(at) & 0xFF;
    }

    private static int to8(float c) {
        return IntraPicture.clamp(Math.round(c * 255));
    }

    /** PQ to light, BT.2020 to BT.709, the highlights rolled off, and back to a screen's signal. */
    private static int toned(float r, float g, float b, float[] light, byte[] gamma) {
        float lr = light[index(r, light.length)];
        float lg = light[index(g, light.length)];
        float lb = light[index(b, light.length)];
        float sr = Math.max(0, 1.6605f * lr - 0.5876f * lg - 0.0728f * lb);
        float sg = Math.max(0, -0.1246f * lr + 1.1329f * lg - 0.0083f * lb);
        float sb = Math.max(0, -0.0182f * lr - 0.1006f * lg + 1.1187f * lb);
        float max = Math.max(sr, Math.max(sg, sb));
        // Extended Reinhard on the strongest colour: the hue stays.
        float peak = (float) (PEAK / WHITE);
        float scale = (1 + max / (peak * peak)) / (1 + max);
        return 0xFF000000 | (gamma[index(sr * scale, gamma.length)] & 0xFF) << 16
                | (gamma[index(sg * scale, gamma.length)] & 0xFF) << 8
                | gamma[index(sb * scale, gamma.length)] & 0xFF;
    }

    private static int index(float c, int length) {
        return c <= 0 ? 0 : Math.min(length - 1, Math.round(c * (length - 1)));
    }

    /** ST 2084's signal to light, {@link #WHITE} nits being 1. */
    private static float[] lightOfPq() {
        float[] t = new float[1024];
        for (int i = 0; i < t.length; i++) {
            double p = Math.pow(i / (double) (t.length - 1), 32 / 2523.0);
            double l = Math.pow(Math.max(0, p - 0.8359375) / (18.8515625 - 18.6875 * p), 16384 / 2610.0);
            t[i] = (float) (l * 10_000 / WHITE);
        }
        return t;
    }

    private static byte[] gamma() {
        byte[] t = new byte[LINEAR];
        for (int i = 0; i < t.length; i++) {
            t[i] = (byte) Math.round(255 * Math.pow(i / (double) (t.length - 1), 1 / 2.2));
        }
        return t;
    }
}
