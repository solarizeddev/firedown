package com.solarized.firedown.glide;

import android.graphics.Bitmap;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.bumptech.glide.load.Options;
import com.bumptech.glide.load.ResourceDecoder;
import com.bumptech.glide.load.engine.Resource;
import com.bumptech.glide.load.engine.bitmap_recycle.BitmapPool;
import com.bumptech.glide.load.resource.bitmap.BitmapResource;
import com.bumptech.glide.load.resource.bitmap.DownsampleStrategy;
import com.solarized.firedown.BuildConfig;
import com.solarized.firedown.GlideRequestOptions;
import com.solarized.firedown.ffmpegutils.FFmpegThumbnailer;
import com.solarized.firedown.utils.BitmapUtils;
import com.solarized.firedown.utils.FileUriHelper;

import java.io.FileDescriptor;
import java.io.IOException;
import java.util.Locale;

/**
 * Native-FFmpeg video-frame fallback for the {@link ParcelFileDescriptor} decode
 * path — the path a FINISHED download uses ({@code DownloadEntity ->
 * ParcelFileDescriptor}, {@link DownloadEntityModelLoader}). Glide's built-in
 * MediaMetadataRetriever/skia decoders run first on that PFD; this is APPENDED
 * after them, so it only runs when they FAIL — e.g. a codec/container MMR + the
 * platform image decoder can't handle (AV1, some HEVC/odd MP4s), which otherwise
 * ends on the mime glyph. Symptom in logs: {@code skia: Failed to create image
 * decoder ... 'unimplemented'} then a still-image {@code ExifInterface} /
 * {@code magic number: 0} failure while decoding a video PFD, and no thumbnail.
 *
 * <p>The sibling {@link FFmpegUriDecoder} already does this for the Uri path, but
 * FFmpeg is only registered there — never for the PFD path finished downloads take
 * (see {@code GlideModule}), so MMR had no native backstop. Like FFmpegUriDecoder,
 * the native open uses the {@link GlideRequestOptions#FILEPATH} option, not the
 * source object; the PFD's {@link FileDescriptor} is used only as a SECOND open
 * target when the path can't be opened directly — the restored/foreign-owned
 * case, where only the content-URI fd is readable
 * ({@link com.solarized.firedown.utils.RestoredFileAccess}).
 *
 * <p>Gated to VIDEO mimes: images decode fine on the built-in still path, audio
 * cover art is MMR's job (FFmpeg's video-frame grab would just fail), and GIFs
 * must stay on Glide's animating path — so this never perturbs those LoadPaths.
 *
 * <p><b>Gated to a LOCAL path too — a remote FILEPATH is refused.</b> The
 * Captured sheet loads a poster-less video capture by its REMOTE media URL
 * (the Uri model → {@link FFmpegUriDecoder}, which runs on Glide's SOURCE
 * executor where network is allowed), and Glide disk-caches that fetch as
 * DATA. On the next bind Glide's data-cache stage hands the cached file to the
 * ParcelFileDescriptor decoders on the DISK-CACHE executor — whose threads
 * run a StrictMode policy that kills any network call. The built-ins fail on
 * the cached bytes (an HLS playlist is text), this fallback was reached, and
 * it opened the FILEPATH option — the https URL — over the network: on-device
 * (an X child playlist) {@code okhttpOpen aborted ... StrictMode ThreadPolicy
 * violation} on {@code glide-disk-cache-thread-0}, and the tile fell to the
 * glyph although the source path could have decoded it. {@link #handles}
 * therefore returns false for an http(s) FILEPATH: the remote frame grab is
 * the Uri/GlideUrl decoders' job, and declining here lets Glide fall through
 * the cache stages to the source stage that owns it.
 */
public class FFmpegPfdDecoder implements ResourceDecoder<ParcelFileDescriptor, Bitmap> {

    private static final String TAG = FFmpegPfdDecoder.class.getSimpleName();

    private final BitmapPool mBitmapPool;

    public FFmpegPfdDecoder(BitmapPool bitmapPool) {
        mBitmapPool = bitmapPool;
    }

    @Override
    public boolean handles(@NonNull ParcelFileDescriptor source, @NonNull Options options) {
        // Only a last-resort VIDEO frame grab. Audio/image/GIF/PDF PFDs are handled
        // by their own decoders (MMR cover art, the still-image path, the animating
        // GIF path, PdfDecoder), and adding FFmpeg to those LoadPaths would only add
        // a wasted failing attempt.
        String mime = options.get(GlideRequestOptions.MIMETYPE);
        if (mime == null || !FileUriHelper.isVideo(mime)) {
            return false;
        }
        // A remote path is never opened from here (see the class doc): this
        // decoder can be reached on the disk-cache executor, where network is a
        // StrictMode death, and the remote frame grab belongs to the Uri /
        // GlideUrl FFmpeg decoders on the source executor.
        return !isRemotePath(options.get(GlideRequestOptions.FILEPATH));
    }

    private static boolean isRemotePath(@Nullable String path) {
        if (path == null) {
            return false;
        }
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.startsWith("http://") || lower.startsWith("https://");
    }

    @Nullable
    @Override
    public Resource<Bitmap> decode(@NonNull ParcelFileDescriptor source, int outWidth, int outHeight,
                                   @NonNull Options options) {
        String filePath = options.get(GlideRequestOptions.FILEPATH);
        DownsampleStrategy downSampleStrategy = options.get(DownsampleStrategy.OPTION);
        if (downSampleStrategy == null) {
            downSampleStrategy = DownsampleStrategy.NONE;
        }

        // Seek position = the SAME frame the list/MMR path uses: GlideRequestOptions
        // .FRAME (= GlideHelper.effectiveThumbnailFrame — the ~2s black-skip offset,
        // OR the user-chosen / "Regenerate thumbnail" random position). Reading it
        // is what makes regenerate actually MOVE the frame here instead of always
        // decoding the same one. NOT the LENGTH option: it defaults to 0 (never
        // null), which would pass streamPos 0 = the black t=0 head frame every time.
        // FRAME <= 0 (a short clip, or unset) → -1 so native auto-seeks past the
        // black intro and falls back to the head for a genuinely short clip.
        Long frame = options.get(GlideRequestOptions.FRAME);
        long streamPos = (frame != null && frame > 0) ? frame : -1L;

        // Entry log: this decoder is only REACHED when the built-in MMR + still-
        // image PFD decoders already failed on this video. If you see the mime
        // glyph AND this line never prints, the fallback isn't being reached (build
        // / registration); if it prints and the frame still doesn't show, the two
        // decodeBy* failures below say why.
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "reached (built-in decoders failed): filePath=" + filePath
                    + " streamPos=" + streamPos + " out=" + outWidth + "x" + outHeight);
        }

        // Prefer the real path (owned local files — the common case). Fall back to
        // the open fd for a restored/foreign file whose absolute path FFmpeg can't
        // open directly but whose content-URI PFD is readable.
        // A blank frame gets a later one, as in VideoFrameDecoder. The auto
        // position is native's own, ~3 s in; a search from it starts there.
        Bitmap bitmap;
        try {
            bitmap = FrameSearch.find(streamPos, position -> {
                Bitmap b = decodeByPath(filePath, position, outWidth, outHeight);
                return b != null || source.getFileDescriptor() == null ? b
                        : decodeByFd(source.getFileDescriptor(), position, outWidth, outHeight);
            }, FrameSearch::isBlank, Bitmap::recycle);
        } catch (IOException e) {
            bitmap = null;
        }
        if (bitmap == null) {
            return null; // both open targets failed → Glide falls to the mime glyph
        }
        return resize(bitmap, downSampleStrategy, outWidth, outHeight);
    }

    @Nullable
    private Bitmap decodeByPath(@Nullable String path, long streamPos, int outWidth, int outHeight) {
        if (path == null || path.isEmpty()) {
            return null;
        }
        FFmpegThumbnailer thumbnailer = new FFmpegThumbnailer();
        try {
            if (thumbnailer.setDataSource(path, null) < 0) {
                if (BuildConfig.DEBUG) {
                    Log.d(TAG, "path setDataSource failed: " + path);
                }
                return null;
            }
            Bitmap bitmap = extract(thumbnailer, streamPos, outWidth, outHeight);
            // Every native failure surfaces only as a null here (getBitmap has
            // no error channel), so log it or the whole fallback fails
            // silently — exactly what made the AV1 mid-GOP-seek bug a
            // log-and-guess round.
            if (bitmap == null && BuildConfig.DEBUG) {
                Log.d(TAG, "path extract produced no frame: streamPos=" + streamPos
                        + " path=" + path);
            }
            return bitmap;
        } catch (Exception e) {
            if (BuildConfig.DEBUG) {
                Log.e(TAG, "FFmpeg PFD path decode", e);
            }
            return null;
        } finally {
            thumbnailer.release();
        }
    }

    @Nullable
    private Bitmap decodeByFd(@NonNull FileDescriptor fd, long streamPos, int outWidth, int outHeight) {
        FFmpegThumbnailer thumbnailer = new FFmpegThumbnailer();
        try {
            // Whoever read the descriptor before left its offset anywhere.
            Os.lseek(fd, 0, OsConstants.SEEK_SET);
            if (thumbnailer.setDataSource(fd, null) < 0) {
                if (BuildConfig.DEBUG) {
                    Log.d(TAG, "fd setDataSource failed");
                }
                return null;
            }
            Bitmap bitmap = extract(thumbnailer, streamPos, outWidth, outHeight);
            if (bitmap == null && BuildConfig.DEBUG) {
                Log.d(TAG, "fd extract produced no frame: streamPos=" + streamPos);
            }
            return bitmap;
        } catch (Exception e) {
            if (BuildConfig.DEBUG) {
                Log.e(TAG, "FFmpeg PFD fd decode", e);
            }
            return null;
        } finally {
            thumbnailer.release();
        }
    }

    /** Applies the target-size hint (native scales down during sws_scale rather
     *  than allocating at codec resolution — same as FFmpegUriDecoder) and grabs
     *  the frame at {@code streamPos}. */
    @Nullable
    private Bitmap extract(FFmpegThumbnailer thumbnailer, long streamPos, int outWidth, int outHeight) {
        if (outWidth > 0 && outHeight > 0) {
            thumbnailer.setTargetSizeHint(outWidth, outHeight);
        }
        return thumbnailer.getBitmap(streamPos);
    }

    /** Downsamples the native bitmap to the requested size (skips a no-op rescale
     *  when native already produced it at/below target via the size hint). */
    private Resource<Bitmap> resize(Bitmap bitmap, DownsampleStrategy strategy, int outWidth, int outHeight) {
        if (outWidth <= 0 || outHeight <= 0) {
            return BitmapResource.obtain(bitmap, mBitmapPool);
        }
        int originalWidth = bitmap.getWidth();
        int originalHeight = bitmap.getHeight();
        float scaleFactor = strategy.getScaleFactor(originalWidth, originalHeight, outWidth, outHeight);
        int decodeWidth = Math.round(scaleFactor * originalWidth);
        int decodeHeight = Math.round(scaleFactor * originalHeight);
        if (decodeWidth == originalWidth && decodeHeight == originalHeight) {
            return BitmapResource.obtain(bitmap, mBitmapPool);
        }
        Bitmap resized = BitmapUtils.getResizedBitmap(bitmap, decodeWidth, decodeHeight);
        return BitmapResource.obtain(resized, mBitmapPool);
    }
}
