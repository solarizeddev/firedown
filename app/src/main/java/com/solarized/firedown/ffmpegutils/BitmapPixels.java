package com.solarized.firedown.ffmpegutils;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import androidx.annotation.Nullable;

import com.solarized.firedown.glide.AvifFallback;
import com.solarized.firedown.glide.JxlFallback;
import com.solarized.firedown.hls.MediaProbe;

import java.nio.ByteBuffer;

/**
 * The Java probe's picture decoder: Android's own, at the smallest power-of-two
 * sample size that keeps the picture at about 8x the dHash's 9x8 grid (a
 * thumbnail and its full-size copy then reduce alike; Skia samples, it does
 * not average, below that). An AVIF Android cannot decode goes to libavif
 * ({@link AvifFallback}), a JPEG XL to Gecko's decoder ({@link JxlFallback}).
 */
final class BitmapPixels implements MediaProbe.PixelDecoder {

    /** A decode larger than this is sampled down further, whatever the grid asks. */
    private static final long MAX_PIXELS = 1L << 20;

    /** How long a JPEG XL hash waits for Gecko (a capture thread waits). */
    private static final long JXL_TIMEOUT_MS = 2_000;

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
            Bitmap b = BitmapFactory.decodeByteArray(data, 0, length, o);
            if (b == null && AvifFallback.isAvif(data, Math.min(length, 64))) {
                // An AVIF Android cannot read: libavif, scaled to the sample's size.
                ByteBuffer direct = ByteBuffer.allocateDirect(length);
                direct.put(data, 0, length);
                direct.flip();
                b = AvifFallback.decode(direct, Math.max(1, width / sample), Math.max(1, height / sample), null);
            }
            if (b == null && JxlFallback.isJxl(data, Math.min(length, 256))) {
                // A JPEG XL: Gecko's decoder, with a short wait (a capture thread waits).
                b = JxlFallback.decode(data, length, Math.max(1, width / sample), Math.max(1, height / sample),
                        JXL_TIMEOUT_MS);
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
}
