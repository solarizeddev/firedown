package com.solarized.firedown.glide;

import android.graphics.Bitmap;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Base64;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.bumptech.glide.load.Options;
import com.bumptech.glide.load.ResourceDecoder;
import com.bumptech.glide.load.engine.Resource;
import com.bumptech.glide.load.engine.bitmap_recycle.BitmapPool;
import com.bumptech.glide.load.resource.bitmap.BitmapResource;
import com.bumptech.glide.request.target.Target;
import com.solarized.firedown.hls.ImageHeaders;

import org.mozilla.gecko.GeckoThread;
import org.mozilla.gecko.util.ImageDecoder;
import org.mozilla.geckoview.GeckoResult;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;

/**
 * JPEG XL pictures, decoded by Gecko: Android has no JPEG XL decoder, and the
 * browser engine offers image/jxl to sites, so pages are served it. Gecko's
 * own decoder (GeckoView's ImageDecoder, the one Firefox uses for favicons)
 * reads the bytes from a data: URI: nothing is written to disk (a private
 * tab's picture included) and nothing is fetched again (the capture's
 * request, with its headers, already brought the bytes).
 *
 * <p>APPENDED to Glide's bitmap bucket, like {@link AvifFallback}. Gecko
 * decodes in the app's own process, so a picture's declared size is checked
 * first ({@link #MAX_PIXELS}), one decode runs at a time (a waiting decode
 * gives up rather than hold one of Glide's few threads), and while Gecko is
 * not ready, or after a decode that did not answer in time, the decoder
 * refuses at once for a while: the tile shows its glyph, nothing is marked
 * for good. An animated JPEG XL gives its first frame.
 */
public final class JxlFallback {

    /** 4096 x 4096, the AVIF fallback's bound: a full-size frame is 64 MB. */
    static final long MAX_PIXELS = 4096L * 4096L;

    /** The bytes read for a picture at most (the data: URI is 4/3 of it). */
    static final int MAX_BYTES = 8 * 1024 * 1024;

    /** Enough for the size header behind a JPEG XL container's first boxes. */
    private static final int HEAD_BYTES = 256;

    /** How long a tile waits for Gecko's answer. */
    static final long DECODE_TIMEOUT_MS = 3_000;

    /** How long a decode waits for another one to finish. */
    private static final long LOCK_WAIT_MS = 500;

    /** No decode is tried for this long after one did not answer. */
    private static final long REFUSE_AFTER_TIMEOUT_MS = 30_000;

    private static final ReentrantLock DECODE_LOCK = new ReentrantLock();

    private static volatile long sRefuseUntil;

    private JxlFallback() {
    }

    /** The picture's declared size when these bytes start a JPEG XL file, else null. */
    @Nullable
    static ImageHeaders.Info jxl(byte[] head, int length) {
        if (length < 2) {
            return null;
        }
        boolean bare = (head[0] & 0xFF) == 0xFF && (head[1] & 0xFF) == 0x0A;
        boolean container = length >= 12 && head[0] == 0 && head[1] == 0 && head[2] == 0 && head[3] == 12
                && head[4] == 'J' && head[5] == 'X' && head[6] == 'L' && head[7] == ' ';
        if (!bare && !container) {
            return null;
        }
        try {
            return ImageHeaders.read(head, length);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** True when the first bytes are a JPEG XL file of a size this decodes. */
    public static boolean isJxl(byte[] head, int length) {
        ImageHeaders.Info info = jxl(head, length);
        return info != null && info.width > 0 && info.height > 0
                && (long) info.width * info.height <= MAX_PIXELS;
    }

    /**
     * The picture, scaled down to cover {@code reqWidth} x {@code reqHeight}
     * (either may be {@link Target#SIZE_ORIGINAL}); null when it is not a
     * JPEG XL of a size this decodes, Gecko is not ready or did not answer
     * within {@code timeoutMs}.
     */
    @Nullable
    public static Bitmap decode(@NonNull byte[] data, int length, int reqWidth, int reqHeight, long timeoutMs) {
        if (length <= 0 || length > MAX_BYTES || !isJxl(data, Math.min(length, HEAD_BYTES))) {
            return null;
        }
        if (SystemClock.elapsedRealtime() < sRefuseUntil) {
            return null;
        }
        if (!GeckoThread.isStateAtLeast(GeckoThread.State.PROFILE_READY)) {
            return null;
        }
        boolean locked = false;
        try {
            locked = DECODE_LOCK.tryLock(LOCK_WAIT_MS, TimeUnit.MILLISECONDS);
            if (!locked) {
                return null;
            }
            String uri = "data:image/jxl;base64," + Base64.encodeToString(data, 0, length, Base64.NO_WRAP);
            // Natural size: Gecko scales to a square for a desired length.
            GeckoResult<Bitmap> result = ImageDecoder.instance().decode(uri, 0);
            Bitmap full;
            try {
                full = result.poll(timeoutMs);
            } catch (TimeoutException e) {
                sRefuseUntil = SystemClock.elapsedRealtime() + REFUSE_AFTER_TIMEOUT_MS;
                return null;
            }
            if (full == null) {
                return null;
            }
            return scaleToCover(full, reqWidth, reqHeight);
        } catch (Throwable e) {
            // Gecko's refusal (a broken file), an interrupt, memory.
            return null;
        } finally {
            if (locked) {
                DECODE_LOCK.unlock();
            }
        }
    }

    @NonNull
    private static Bitmap scaleToCover(@NonNull Bitmap full, int reqWidth, int reqHeight) {
        if (reqWidth == Target.SIZE_ORIGINAL || reqHeight == Target.SIZE_ORIGINAL
                || reqWidth <= 0 || reqHeight <= 0) {
            return full;
        }
        float factor = Math.max((float) reqWidth / full.getWidth(), (float) reqHeight / full.getHeight());
        if (factor >= 1f) {
            return full;
        }
        int width = Math.max(1, Math.round(full.getWidth() * factor));
        int height = Math.max(1, Math.round(full.getHeight() * factor));
        Bitmap scaled = Bitmap.createScaledBitmap(full, width, height, true);
        if (scaled != full) {
            full.recycle();
        }
        return scaled;
    }

    @Nullable
    static Resource<Bitmap> resource(@Nullable Bitmap bitmap, @NonNull BitmapPool pool) {
        return bitmap == null ? null : BitmapResource.obtain(bitmap, pool);
    }

    /** A Glide stream (a captured picture, a page's image, a restored file). */
    public static final class StreamDecoder implements ResourceDecoder<InputStream, Bitmap> {

        private final BitmapPool mPool;

        public StreamDecoder(@NonNull BitmapPool pool) {
            mPool = pool;
        }

        @Override
        public boolean handles(@NonNull InputStream source, @NonNull Options options) throws IOException {
            byte[] head = new byte[HEAD_BYTES];
            int n = readUpTo(source, head, HEAD_BYTES);
            return isJxl(head, n);
        }

        @Nullable
        @Override
        public Resource<Bitmap> decode(@NonNull InputStream source, int width, int height,
                                       @NonNull Options options) throws IOException {
            byte[] bytes = readAll(source);
            if (bytes == null) {
                return null;
            }
            return resource(JxlFallback.decode(bytes, bytes.length, width, height, DECODE_TIMEOUT_MS), mPool);
        }
    }

    /** A Glide byte buffer. */
    public static final class ByteBufferDecoder implements ResourceDecoder<ByteBuffer, Bitmap> {

        private final BitmapPool mPool;

        public ByteBufferDecoder(@NonNull BitmapPool pool) {
            mPool = pool;
        }

        @Override
        public boolean handles(@NonNull ByteBuffer source, @NonNull Options options) {
            int n = Math.min(HEAD_BYTES, source.remaining());
            byte[] head = new byte[n];
            for (int i = 0; i < n; i++) {
                head[i] = source.get(source.position() + i);
            }
            return isJxl(head, n);
        }

        @Nullable
        @Override
        public Resource<Bitmap> decode(@NonNull ByteBuffer source, int width, int height,
                                       @NonNull Options options) {
            ByteBuffer copy = source.duplicate();
            if (copy.remaining() > MAX_BYTES) {
                return null;
            }
            byte[] bytes = new byte[copy.remaining()];
            copy.get(bytes);
            return resource(JxlFallback.decode(bytes, bytes.length, width, height, DECODE_TIMEOUT_MS), mPool);
        }
    }

    /** A downloaded file (Downloads, the Safe Folder). */
    public static final class FileDecoder implements ResourceDecoder<ParcelFileDescriptor, Bitmap> {

        private final BitmapPool mPool;

        public FileDecoder(@NonNull BitmapPool pool) {
            mPool = pool;
        }

        @Override
        public boolean handles(@NonNull ParcelFileDescriptor source, @NonNull Options options) {
            try {
                // pread leaves the descriptor's position where the next decoder expects it.
                byte[] head = new byte[HEAD_BYTES];
                int n = Os.pread(source.getFileDescriptor(), head, 0, HEAD_BYTES, 0);
                return isJxl(head, n);
            } catch (ErrnoException | IOException | RuntimeException e) {
                return false;
            }
        }

        @Nullable
        @Override
        public Resource<Bitmap> decode(@NonNull ParcelFileDescriptor source, int width, int height,
                                       @NonNull Options options) throws IOException {
            long size = source.getStatSize();
            if (size <= 0 || size > MAX_BYTES) {
                return null;
            }
            byte[] bytes = new byte[(int) size];
            int total = 0;
            try {
                while (total < bytes.length) {
                    int n = Os.pread(source.getFileDescriptor(), bytes, total, bytes.length - total, total);
                    if (n <= 0) {
                        break;
                    }
                    total += n;
                }
            } catch (ErrnoException e) {
                return null;
            }
            return resource(JxlFallback.decode(bytes, total, width, height, DECODE_TIMEOUT_MS), mPool);
        }
    }

    private static int readUpTo(@NonNull InputStream in, byte[] buffer, int count) throws IOException {
        int total = 0;
        while (total < count) {
            int n = in.read(buffer, total, count - total);
            if (n < 0) {
                break;
            }
            total += n;
        }
        return total;
    }

    @Nullable
    private static byte[] readAll(@NonNull InputStream in) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        int total = 0;
        while (true) {
            if (total == buffer.length) {
                if (buffer.length >= MAX_BYTES) {
                    return null;
                }
                byte[] bigger = new byte[Math.min(MAX_BYTES, buffer.length * 2)];
                System.arraycopy(buffer, 0, bigger, 0, total);
                buffer = bigger;
            }
            int n = in.read(buffer, total, buffer.length - total);
            if (n < 0) {
                break;
            }
            total += n;
        }
        byte[] out = new byte[total];
        System.arraycopy(buffer, 0, out, 0, total);
        return out;
    }
}
