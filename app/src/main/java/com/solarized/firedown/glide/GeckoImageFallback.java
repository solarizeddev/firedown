package com.solarized.firedown.glide;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The pictures Android cannot decode, decoded by Gecko: JPEG XL (Android has
 * no decoder, and the browser engine offers image/jxl to sites, so pages are
 * served it) and AVIF (Android decodes it only from 12, and not every AVIF
 * there: 4:4:4 and animated ones came back as the glyph on an Android 12
 * phone). Gecko's own decoder (GeckoView's ImageDecoder, the one Firefox uses
 * for favicons; dav1d for AVIF) reads the bytes from a data: URI: nothing is
 * written to disk (a private tab's picture included) and nothing is fetched
 * again (the capture's request, with its headers, already brought the
 * bytes). It replaced libavif, which shipped a second AV1 decoder.
 *
 * <p>APPENDED to Glide's bitmap bucket: Android's own decoder answers first,
 * and this runs only when it failed. Gecko decodes at the picture's natural
 * size in the app's own process, so the declared size is checked first
 * ({@link #MAX_PIXELS}) and decodes share a budget counted in megapixels
 * ({@link #BUDGET_MP}): small pictures run two or three at a time, a large
 * one alone, and a tile waits for its turn ({@link #SLOT_WAIT_MS}) as it did
 * behind libavif's lock. A slot is held until Gecko answers (or
 * {@link #HOLD_CAP_MS}), not until the tile stops waiting, so timed-out
 * decodes cannot pile up inside Gecko. When Gecko is not ready, no slot
 * comes, or Gecko does not answer, the decoder throws {@link Busy}: a
 * failure the download thumbnail path treats as transient, never as "this
 * file has no thumbnail". After a decode that did not answer, decodes are
 * refused for a while (5 s, 30 s after two in a row; any success resets it).
 * An animated picture gives its first frame.
 *
 * <p>One kind is asked of Gecko FIRST ({@link #preferred}, the same decoders
 * prepended): an AVIF whose colour is not 4:2:0, on a phone without the dav1d
 * codec. Android's AV1 decoder there makes several codecs before it refuses
 * such a file, 0.7 to 0.8 s a picture, and Gecko decodes it in 40 ms.
 *
 * <p>It also answers for TIFF, which neither Android nor Gecko reads: that is
 * {@link TiffImage}, in Java, under the same slots.
 */
public final class GeckoImageFallback {

    /** 4096 x 4096: a full-size frame is 64 MB. */
    static final long MAX_PIXELS = 4096L * 4096L;

    /** The bytes read for a picture at most (the data: URI is 4/3 of it). */
    static final int MAX_BYTES = 8 * 1024 * 1024;
    /** The same for a TIFF, decoded here in Java. */
    static final int MAX_TIFF_BYTES = 32 * 1024 * 1024;

    /** Enough for an AVIF's ispe behind its meta boxes, and a JPEG XL container's size header. */
    public static final int HEAD_BYTES = 4096;

    /** How long a tile waits for Gecko's answer. */
    static final long DECODE_TIMEOUT_MS = 3_000;

    /** How long a decode waits for its share of the budget. */
    static final long SLOT_WAIT_MS = 5_000;

    /** How long a decode waits for Gecko to be ready on a cold start. */
    static final long READY_WAIT_MS = 3_000;

    /** The decode budget, in megapixels. */
    static final int BUDGET_MP = 16;

    /** A picture above this many bytes or megapixels takes the whole budget. */
    private static final int LARGE_BYTES = 1024 * 1024;
    private static final int LARGE_MP = 4;

    /** A slot Gecko never answered for is freed after this long. */
    static final long HOLD_CAP_MS = 30_000;

    private static final long REFUSE_FIRST_MS = 5_000;
    private static final long REFUSE_AGAIN_MS = 30_000;

    private static final Semaphore BUDGET = new Semaphore(BUDGET_MP, true);

    /** Waits out the answers a tile stopped waiting for, then frees their slots. */
    private static final ExecutorService LATE_ANSWERS = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "gecko-image-late");
        t.setDaemon(true);
        return t;
    });

    private static volatile long sRefuseUntil;
    private static final AtomicInteger TIMEOUTS_IN_A_ROW = new AtomicInteger();

    /**
     * Gecko could not take the picture now (not ready, no slot, no answer in
     * time): nothing is known about the file, and a later try may decode it.
     */
    public static final class Busy extends IOException {
        Busy(String message) {
            super(message);
        }
    }

    private GeckoImageFallback() {
    }

    /**
     * What these first bytes are, as far as this decoder goes: "image/jxl" or
     * "image/avif" with the picture's declared size, else null.
     */
    @Nullable
    static Kind kindOf(byte[] head, int length) {
        if (length < 12) {
            return null;
        }
        boolean jxlBare = (head[0] & 0xFF) == 0xFF && (head[1] & 0xFF) == 0x0A;
        boolean jxlBox = head[0] == 0 && head[1] == 0 && head[2] == 0 && head[3] == 12
                && head[4] == 'J' && head[5] == 'X' && head[6] == 'L' && head[7] == ' ';
        String mime;
        if (jxlBare || jxlBox) {
            mime = "image/jxl";
        } else if (avifBrand(head, length)) {
            mime = "image/avif";
        } else {
            return null;
        }
        ImageHeaders.Info info;
        try {
            info = ImageHeaders.read(head, length);
        } catch (RuntimeException e) {
            return null;
        }
        // An unknown size is refused: the pixel cap is the only memory guard.
        if (info == null || info.width <= 0 || info.height <= 0
                || (long) info.width * info.height > MAX_PIXELS) {
            return null;
        }
        return new Kind(mime, info.width, info.height);
    }

    /** An ftyp box whose major or a compatible brand is avif or avis (AV1 image or sequence). */
    private static boolean avifBrand(byte[] b, int length) {
        if (b[4] != 'f' || b[5] != 't' || b[6] != 'y' || b[7] != 'p') {
            return false;
        }
        long size = ((b[0] & 0xFFL) << 24) | ((b[1] & 0xFFL) << 16) | ((b[2] & 0xFFL) << 8) | (b[3] & 0xFFL);
        int end = (int) Math.min(size, length);
        if (end < 16) {
            return false;
        }
        for (int p = 8; p + 4 <= end; p += 4) {
            if (p == 12) {
                continue; // minor version
            }
            if (b[p] == 'a' && b[p + 1] == 'v' && b[p + 2] == 'i' && (b[p + 3] == 'f' || b[p + 3] == 's')) {
                return true;
            }
        }
        return false;
    }

    static final class Kind {
        final String mime;
        final int width;
        final int height;

        Kind(String mime, int width, int height) {
            this.mime = mime;
            this.width = width;
            this.height = height;
        }
    }

    /** True when the first bytes are a JPEG XL or AVIF of a size this decodes,
     *  or a TIFF, which Gecko has no decoder for either ({@link TiffImage}). */
    public static boolean decodes(byte[] head, int length) {
        return TiffImage.isTiff(head, length) || kindOf(head, length) != null;
    }

    /**
     * An AVIF Android would only refuse, slowly, and Gecko can take now. A
     * failure here leaves it to Android and the appended decoders as before.
     */
    private static boolean preferred(byte[] head, int length) {
        return ImageHeaders.avifFullChroma(head, length) && !Av1Codec.HAS_DAV1D
                && SystemClock.elapsedRealtime() >= sRefuseUntil
                && GeckoThread.isStateAtLeast(GeckoThread.State.PROFILE_READY)
                && kindOf(head, length) != null;
    }

    /** Whether Android decodes AV1 with dav1d, which reads every chroma (asked once, when first needed). */
    private static final class Av1Codec {
        static final boolean HAS_DAV1D = find();

        private static boolean find() {
            try {
                for (MediaCodecInfo c : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                    if (!c.isEncoder() && c.getName().contains("dav1d")) {
                        return true;
                    }
                }
            } catch (RuntimeException e) {
                // The media service is down: Android first, as before.
                return true;
            }
            return false;
        }
    }

    /** The largest file read, by its first bytes: a TIFF is mostly not packed. */
    private static int maxBytes(byte[] head, int length) {
        return TiffImage.isTiff(head, length) ? MAX_TIFF_BYTES : MAX_BYTES;
    }

    /** A strip of a TIFF that is a JPEG. */
    @Nullable
    private static TiffImage decodeJpeg(byte[] jpeg, int maxWidth, int maxHeight) {
        // The JPEG's own header decides what is allocated, so it is asked first.
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0
                || bounds.outWidth > maxWidth || bounds.outHeight > maxHeight) {
            return null;
        }
        Bitmap b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
        if (b == null) {
            return null;
        }
        try {
            int w = b.getWidth();
            int h = b.getHeight();
            int[] argb = new int[w * h];
            b.getPixels(argb, 0, w, 0, 0, w, h);
            return new TiffImage(argb, w, h);
        } finally {
            b.recycle();
        }
    }

    @Nullable
    private static Bitmap decodeTiff(@NonNull byte[] data, int length, int reqWidth, int reqHeight) throws Busy {
        // One at a time, and none beside Gecko's: a small file can unpack to
        // a strip of 64 MB.
        try {
            if (!BUDGET.tryAcquire(BUDGET_MP, SLOT_WAIT_MS, TimeUnit.MILLISECONDS)) {
                throw new Busy("no decode slot");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Busy("interrupted");
        }
        try {
            // Target.SIZE_ORIGINAL is negative: the picture's own size.
            TiffImage image = TiffImage.decode(data, length, reqWidth, reqHeight,
                    GeckoImageFallback::decodeJpeg);
            return image == null ? null : scaleToCover(Bitmap.createBitmap(
                    image.argb, image.width, image.height, Bitmap.Config.ARGB_8888), reqWidth, reqHeight);
        } catch (OutOfMemoryError e) {
            return null;
        } finally {
            BUDGET.release(BUDGET_MP);
        }
    }

    /**
     * The picture, scaled down to cover {@code reqWidth} x {@code reqHeight}
     * (either may be {@link Target#SIZE_ORIGINAL}); null when it is not a
     * picture this decodes or Gecko refused it (a broken file).
     *
     * @param armRefusal whether a decode that does not answer refuses the
     *                   next ones for a while (tiles); the probe's hash waits
     *                   less and never does
     * @throws Busy when Gecko could not take it now
     */
    @Nullable
    public static Bitmap decode(@NonNull byte[] data, int length, int reqWidth, int reqHeight, long timeoutMs,
                                boolean armRefusal) throws Busy {
        if (TiffImage.isTiff(data, length)) {
            return decodeTiff(data, length, reqWidth, reqHeight);
        }
        if (length <= 0 || length > MAX_BYTES) {
            return null;
        }
        Kind kind = kindOf(data, Math.min(length, HEAD_BYTES));
        if (kind == null) {
            return null;
        }
        if (SystemClock.elapsedRealtime() < sRefuseUntil) {
            throw new Busy("refusing after a decode that did not answer");
        }
        awaitGecko();
        int megapixels = (int) Math.min(BUDGET_MP, Math.max(1, ((long) kind.width * kind.height + 999_999) / 1_000_000));
        int permits = length > LARGE_BYTES || megapixels > LARGE_MP ? BUDGET_MP : megapixels;
        try {
            if (!BUDGET.tryAcquire(permits, SLOT_WAIT_MS, TimeUnit.MILLISECONDS)) {
                throw new Busy("no decode slot");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Busy("interrupted");
        }
        Slot slot = new Slot(permits);
        GeckoResult<Bitmap> result;
        try {
            String uri = "data:" + kind.mime + ";base64," + Base64.encodeToString(data, 0, length, Base64.NO_WRAP);
            result = ImageDecoder.instance().decode(uri, decodeLength(kind, reqWidth, reqHeight));
        } catch (Throwable e) {
            slot.release();
            return null;
        }
        Bitmap full;
        try {
            full = result.poll(timeoutMs);
        } catch (TimeoutException e) {
            if (armRefusal) {
                int n = TIMEOUTS_IN_A_ROW.incrementAndGet();
                sRefuseUntil = SystemClock.elapsedRealtime() + (n >= 2 ? REFUSE_AGAIN_MS : REFUSE_FIRST_MS);
            }
            // Gecko is still decoding: the slot stays taken until it answers.
            final GeckoResult<Bitmap> late = result;
            try {
                LATE_ANSWERS.execute(() -> {
                    try {
                        Bitmap b = late.poll(HOLD_CAP_MS);
                        if (b != null) {
                            b.recycle();
                        }
                    } catch (Throwable ignored) {
                        // No answer in the cap, or a refusal: either way the slot is free now.
                    } finally {
                        slot.release();
                    }
                });
            } catch (RuntimeException rejected) {
                slot.release();
            }
            throw new Busy("no answer in " + timeoutMs + " ms");
        } catch (Throwable e) {
            // Gecko's refusal (a broken file), an interrupt, memory.
            slot.release();
            return null;
        }
        slot.release();
        if (full == null) {
            return null;
        }
        TIMEOUTS_IN_A_ROW.set(0);
        try {
            return scaleToCover(full, reqWidth, reqHeight);
        } catch (RuntimeException | OutOfMemoryError e) {
            return null;
        }
    }

    /**
     * The longest side to ask Gecko for: the picture scaled to COVER the size
     * Glide asked (a centre-cropped tile), 0 for its natural size. Firedown's
     * GeckoView (patch 0015) decodes a still picture straight to it, aspect
     * kept; a stock GeckoView ignores it for raster pictures and answers at
     * full size, which scaleToCover then reduces.
     */
    static int decodeLength(Kind kind, int reqWidth, int reqHeight) {
        if (reqWidth == Target.SIZE_ORIGINAL || reqHeight == Target.SIZE_ORIGINAL
                || reqWidth <= 0 || reqHeight <= 0) {
            return 0;
        }
        double factor = Math.max((double) reqWidth / kind.width, (double) reqHeight / kind.height);
        if (factor >= 1.0) {
            return 0;
        }
        return (int) Math.ceil(Math.max(kind.width, kind.height) * factor);
    }

    /** A cold start: Gecko's profile is read a moment after the app starts. */
    private static void awaitGecko() throws Busy {
        long until = SystemClock.elapsedRealtime() + READY_WAIT_MS;
        while (!GeckoThread.isStateAtLeast(GeckoThread.State.PROFILE_READY)) {
            if (SystemClock.elapsedRealtime() >= until) {
                throw new Busy("Gecko not ready");
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new Busy("interrupted");
            }
        }
    }

    /** A share of the budget, given back once, whichever comes first. */
    private static final class Slot {
        private final int permits;
        private final AtomicBoolean released = new AtomicBoolean();

        Slot(int permits) {
            this.permits = permits;
        }

        void release() {
            if (released.compareAndSet(false, true)) {
                BUDGET.release(permits);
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
        private final boolean mFirst;

        /** @param first asked before Android, for {@link #preferred} pictures only */
        public StreamDecoder(@NonNull BitmapPool pool, boolean first) {
            mPool = pool;
            mFirst = first;
        }

        @Override
        public boolean handles(@NonNull InputStream source, @NonNull Options options) throws IOException {
            byte[] head = new byte[HEAD_BYTES];
            int n = readUpTo(source, head, HEAD_BYTES);
            return mFirst ? preferred(head, n) : decodes(head, n);
        }

        @Nullable
        @Override
        public Resource<Bitmap> decode(@NonNull InputStream source, int width, int height,
                                       @NonNull Options options) throws IOException {
            byte[] bytes = readAll(source);
            if (bytes == null) {
                return null;
            }
            return resource(GeckoImageFallback.decode(bytes, bytes.length, width, height, DECODE_TIMEOUT_MS, true), mPool);
        }
    }

    /** A Glide byte buffer. */
    public static final class ByteBufferDecoder implements ResourceDecoder<ByteBuffer, Bitmap> {

        private final BitmapPool mPool;
        private final boolean mFirst;

        /** @param first asked before Android, for {@link #preferred} pictures only */
        public ByteBufferDecoder(@NonNull BitmapPool pool, boolean first) {
            mPool = pool;
            mFirst = first;
        }

        @Override
        public boolean handles(@NonNull ByteBuffer source, @NonNull Options options) {
            int n = Math.min(HEAD_BYTES, source.remaining());
            byte[] head = new byte[n];
            for (int i = 0; i < n; i++) {
                head[i] = source.get(source.position() + i);
            }
            return mFirst ? preferred(head, n) : decodes(head, n);
        }

        @Nullable
        @Override
        public Resource<Bitmap> decode(@NonNull ByteBuffer source, int width, int height,
                                       @NonNull Options options) throws IOException {
            ByteBuffer copy = source.duplicate();
            byte[] head = new byte[Math.min(8, copy.remaining())];
            copy.duplicate().get(head);
            if (copy.remaining() > maxBytes(head, head.length)) {
                return null;
            }
            byte[] bytes = new byte[copy.remaining()];
            copy.get(bytes);
            return resource(GeckoImageFallback.decode(bytes, bytes.length, width, height, DECODE_TIMEOUT_MS, true), mPool);
        }
    }

    /** A downloaded file (Downloads, the Safe Folder). */
    public static final class FileDecoder implements ResourceDecoder<ParcelFileDescriptor, Bitmap> {

        private final BitmapPool mPool;
        private final boolean mFirst;

        /** @param first asked before Android, for {@link #preferred} pictures only */
        public FileDecoder(@NonNull BitmapPool pool, boolean first) {
            mPool = pool;
            mFirst = first;
        }

        @Override
        public boolean handles(@NonNull ParcelFileDescriptor source, @NonNull Options options) {
            try {
                // pread leaves the descriptor's position where the next decoder expects it.
                byte[] head = new byte[HEAD_BYTES];
                int n = Os.pread(source.getFileDescriptor(), head, 0, HEAD_BYTES, 0);
                return mFirst ? preferred(head, n) : decodes(head, n);
            } catch (ErrnoException | IOException | RuntimeException e) {
                return false;
            }
        }

        @Nullable
        @Override
        public Resource<Bitmap> decode(@NonNull ParcelFileDescriptor source, int width, int height,
                                       @NonNull Options options) throws IOException {
            long size = source.getStatSize();
            byte[] head = new byte[8];
            try {
                int n = Os.pread(source.getFileDescriptor(), head, 0, head.length, 0);
                if (size <= 0 || size > maxBytes(head, n)) {
                    return null;
                }
            } catch (ErrnoException e) {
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
            return resource(GeckoImageFallback.decode(bytes, total, width, height, DECODE_TIMEOUT_MS, true), mPool);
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
                int max = maxBytes(buffer, total);
                if (buffer.length >= max) {
                    return null;
                }
                byte[] bigger = new byte[Math.min(max, buffer.length * 2)];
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
