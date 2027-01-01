package com.solarized.firedown.manager;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.Nullable;

import com.solarized.firedown.BuildConfig;
import com.solarized.firedown.data.CaptureFrameStore;
import com.solarized.firedown.utils.BrowserHeaders;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * An audio file's cover art: the picture the capture's tile shows (its
 * poster URL, or a frame of its own in {@link CaptureFrameStore}), as a JPEG
 * of at most {@link #MAX_SIDE} px, for the MP4 writer's {@code covr}. The
 * Downloads list shows an audio file's embedded picture only.
 *
 * <p>Best effort and bounded: a capture frame is memory only and may be gone;
 * a poster is fetched once ({@link #TIMEOUT_MS}, {@link #MAX_BYTES}) with a
 * Referer of the page's origin and none of the capture's credentials (the
 * poster is on another host); anything that fails gives no cover, never a
 * failed download.
 */
final class CoverArt {

    private static final String TAG = "CoverArt";
    static final int MAX_BYTES = 2 * 1024 * 1024;
    static final int MAX_SIDE = 600;
    static final int MAX_JPEG_BYTES = 400 * 1024;
    static final long TIMEOUT_MS = 5000;

    private CoverArt() {}

    @Nullable
    static byte[] load(@Nullable String source, @Nullable String origin, OkHttpClient client) {
        if (TextUtils.isEmpty(source)) {
            return null;
        }
        try {
            byte[] raw;
            if (CaptureFrameStore.isKey(source)) {
                raw = CaptureFrameStore.get(source);
            } else if (source.startsWith("https://") || source.startsWith("http://")) {
                raw = fetch(source, origin, client);
            } else {
                return null;
            }
            return raw != null ? toJpeg(raw) : null;
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "no cover: " + e.getMessage());
            }
            return null;
        }
    }

    @Nullable
    private static byte[] fetch(String url, @Nullable String origin, OkHttpClient client) throws IOException {
        Request.Builder b = new Request.Builder().url(url).header("Accept", "image/avif,image/webp,image/png,image/jpeg,*/*;q=0.8");
        String referer = origin != null ? BrowserHeaders.originWithSlash(origin) : null;
        if (!TextUtils.isEmpty(referer)) {
            b.header("Referer", referer);
        }
        OkHttpClient c = client.newBuilder().callTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS).build();
        try (Response r = c.newCall(b.build()).execute()) {
            ResponseBody body = r.body();
            if (!r.isSuccessful() || body == null) {
                return null;
            }
            if (body.contentLength() > MAX_BYTES) {
                return null;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            try (InputStream in = body.byteStream()) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    if (out.size() > MAX_BYTES) {
                        return null;
                    }
                }
            }
            return out.toByteArray();
        }
    }

    /** The picture as a JPEG whose longer side is at most {@link #MAX_SIDE}; null when it does not decode. */
    @Nullable
    private static byte[] toJpeg(byte[] raw) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(raw, 0, raw.length, bounds);
        int w = bounds.outWidth;
        int h = bounds.outHeight;
        if (w <= 0 || h <= 0 || (long) w * h > 40_000_000L) {
            return null;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        int sample = 1;
        while (Math.max(w, h) / (sample * 2) >= MAX_SIDE) {
            sample *= 2;
        }
        opts.inSampleSize = sample;
        Bitmap decoded = BitmapFactory.decodeByteArray(raw, 0, raw.length, opts);
        if (decoded == null) {
            return null;
        }
        Bitmap scaled = decoded;
        int side = Math.max(decoded.getWidth(), decoded.getHeight());
        if (side > MAX_SIDE) {
            float k = MAX_SIDE / (float) side;
            scaled = Bitmap.createScaledBitmap(decoded, Math.max(1, Math.round(decoded.getWidth() * k)),
                    Math.max(1, Math.round(decoded.getHeight() * k)), true);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        scaled.compress(Bitmap.CompressFormat.JPEG, 85, out);
        if (scaled != decoded) {
            scaled.recycle();
        }
        decoded.recycle();
        byte[] jpeg = out.toByteArray();
        return jpeg.length > 0 && jpeg.length <= MAX_JPEG_BYTES ? jpeg : null;
    }
}
