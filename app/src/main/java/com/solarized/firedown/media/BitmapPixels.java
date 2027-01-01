package com.solarized.firedown.media;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import androidx.annotation.Nullable;

import com.solarized.firedown.glide.GeckoImageFallback;
import com.solarized.firedown.hls.MediaProbe;

import java.nio.ByteBuffer;

/**
 * The Java probe's picture decoder: Android's own, at the smallest power-of-two
 * sample size that keeps the picture at about 8x the dHash's 9x8 grid (a
 * thumbnail and its full-size copy then reduce alike; Skia samples, it does
 * not average, below that). A JPEG XL, and an AVIF Android cannot decode, go
 * to Gecko's decoder ({@link GeckoImageFallback}), first where Android would
 * only refuse it slowly, as for the tiles.
 */
final class BitmapPixels implements MediaProbe.PixelDecoder {

    /** A decode larger than this is sampled down further, whatever the grid asks. */
    private static final long MAX_PIXELS = 1L << 20;

    /** How long a hash waits for Gecko (a capture thread waits). */
    private static final long GECKO_TIMEOUT_MS = 2_000;

    @Nullable
    @Override
    public MediaProbe.Pixels decode(byte[] data, int length, int width, int height, int minWidth, int minHeight) {
        try {
            // The picture's own size, not the header's (a header can be wrong or missing).
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, length, bounds);
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                width = bounds.outWidth;
                height = bounds.outHeight;
            }
            if (width <= 0 || height <= 0) {
                return null;
            }
            int sample = 1;
            while (width / (sample * 2) >= minWidth && height / (sample * 2) >= minHeight) {
                sample *= 2;
            }
            while ((long) (width / sample) * (height / sample) > MAX_PIXELS) {
                sample *= 2;
            }
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            o.inPreferredConfig = Bitmap.Config.ARGB_8888;
            int head = Math.min(length, GeckoImageFallback.HEAD_BYTES);
            Bitmap b = null;
            boolean geckoFirst = GeckoImageFallback.preferred(data, head);
            if (geckoFirst) {
                b = byGecko(data, length, width / sample, height / sample);
            }
            if (b == null) {
                b = BitmapFactory.decodeByteArray(data, 0, length, o);
            }
            if (b == null && !geckoFirst && GeckoImageFallback.decodes(data, head)) {
                b = byGecko(data, length, width / sample, height / sample);
            }
            if (b == null) {
                return null;
            }
            try {
                int w = b.getWidth();
                int h = b.getHeight();
                int[] argb = new int[w * h];
                b.getPixels(argb, 0, w, 0, 0, w, h);
                return new MediaProbe.Pixels(argb, w, h);
            } finally {
                b.recycle();
            }
        } catch (RuntimeException | OutOfMemoryError e) {
            return null;
        }
    }

    /** Gecko's decoder, with a short wait (a capture thread waits), never arming the tiles' refusal. */
    @Nullable
    private static Bitmap byGecko(byte[] data, int length, int width, int height) {
        try {
            return GeckoImageFallback.decode(data, length, Math.max(1, width), Math.max(1, height),
                    GECKO_TIMEOUT_MS, false);
        } catch (GeckoImageFallback.Busy e) {
            return null;
        }
    }
}
