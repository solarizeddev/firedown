package com.solarized.firedown.glide;

import android.graphics.Bitmap;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.bumptech.glide.load.Options;
import com.bumptech.glide.load.ResourceDecoder;
import com.bumptech.glide.load.engine.Resource;
import com.bumptech.glide.load.engine.bitmap_recycle.BitmapPool;
import com.bumptech.glide.load.resource.bitmap.BitmapResource;
import com.bumptech.glide.request.target.Target;

import org.aomedia.avif.android.AvifDecoder;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

/**
 * AVIF pictures Android cannot decode, decoded by libavif (dav1d inside).
 * Android decodes AVIF only from 12, and not every AVIF there (4:4:4 and
 * animated ones came back as the glyph on an Android 12 phone). These
 * decoders are APPENDED to Glide's bitmap bucket, so Android's own decoder
 * still answers first and this one runs only when it failed: no change for
 * a picture the phone reads, and no software decode where hardware works.
 *
 * libavif has no sampled decode: the whole picture is decoded, then scaled
 * to what Glide asked for. A picture over {@link #MAX_PIXELS} is refused,
 * and one decode runs at a time, so a page of large AVIFs cannot hold
 * several full-size bitmaps at once. An animated AVIF gives its first frame.
 */
public final class AvifFallback {

    /** 4096 x 4096. A full-size ARGB bitmap of this is 64 MB (native memory). */
    static final long MAX_PIXELS = 4096L * 4096L;

    /** The bytes read for a whole picture at most. */
    static final int MAX_BYTES = 32 * 1024 * 1024;

    /** Enough for the ftyp box libavif looks at to say "AVIF". */
    private static final int HEAD_BYTES = 64;

    private static final Object DECODE_LOCK = new Object();

    private AvifFallback() {
    }

    /** True when the first bytes are an AVIF file type box. */
    public static boolean isAvif(byte[] head, int length) {
        if (length < 12) {
            return false;
        }
        try {
            ByteBuffer direct = ByteBuffer.allocateDirect(length);
            direct.put(head, 0, length);
            direct.flip();
            return AvifDecoder.isAvifImage(direct);
        } catch (RuntimeException | UnsatisfiedLinkError e) {
            return false;
        }
    }

    /**
     * The picture in {@code data} (a DIRECT buffer, position 0), scaled down
     * to cover {@code reqWidth} x {@code reqHeight} (either may be
     * {@link Target#SIZE_ORIGINAL}). Null when it is not AVIF, too large, or
     * libavif failed.
     */
    @Nullable
    public static Bitmap decode(@NonNull ByteBuffer data, int reqWidth, int reqHeight,
                                @Nullable BitmapPool pool) {
        try {
            int length = data.remaining();
            AvifDecoder.Info info = new AvifDecoder.Info();
            if (!AvifDecoder.getInfo(data, length, info)) {
                return null;
            }
            if (info.width <= 0 || info.height <= 0
                    || (long) info.width * info.height > MAX_PIXELS) {
                return null;
            }
            Bitmap full;
            synchronized (DECODE_LOCK) {
                full = pool != null
                        ? pool.get(info.width, info.height, Bitmap.Config.ARGB_8888)
                        : Bitmap.createBitmap(info.width, info.height, Bitmap.Config.ARGB_8888);
                if (!AvifDecoder.decode(data, length, full)) {
                    release(full, pool);
                    return null;
                }
            }
            return scaleToCover(full, reqWidth, reqHeight, pool);
        } catch (RuntimeException | UnsatisfiedLinkError | OutOfMemoryError e) {
            return null;
        }
    }

    @NonNull
    private static Bitmap scaleToCover(@NonNull Bitmap full, int reqWidth, int reqHeight,
                                       @Nullable BitmapPool pool) {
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
            release(full, pool);
        }
        return scaled;
    }

    private static void release(@NonNull Bitmap bitmap, @Nullable BitmapPool pool) {
        if (pool != null) {
            pool.put(bitmap);
        } else {
            bitmap.recycle();
        }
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
            return isAvif(head, n);
        }

        @Nullable
        @Override
        public Resource<Bitmap> decode(@NonNull InputStream source, int width, int height,
                                       @NonNull Options options) throws IOException {
            byte[] bytes = readAll(source);
            if (bytes == null) {
                return null;
            }
            ByteBuffer direct = ByteBuffer.allocateDirect(bytes.length);
            direct.put(bytes);
            direct.flip();
            return resource(AvifFallback.decode(direct, width, height, mPool), mPool);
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
            return isAvif(head, n);
        }

        @Nullable
        @Override
        public Resource<Bitmap> decode(@NonNull ByteBuffer source, int width, int height,
                                       @NonNull Options options) {
            ByteBuffer direct = source;
            if (!source.isDirect() || source.position() != 0) {
                ByteBuffer copy = source.duplicate();
                direct = ByteBuffer.allocateDirect(copy.remaining());
                direct.put(copy);
                direct.flip();
            }
            return resource(AvifFallback.decode(direct, width, height, mPool), mPool);
        }
    }

    /** A downloaded file (Downloads, the Safe Folder): mapped, never copied. */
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
                return isAvif(head, n);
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
            // Not closed here: closing the stream would close Glide's descriptor.
            FileChannel channel = new FileInputStream(source.getFileDescriptor()).getChannel();
            ByteBuffer mapped = channel.map(FileChannel.MapMode.READ_ONLY, 0, size);
            return resource(AvifFallback.decode(mapped, width, height, mPool), mPool);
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
