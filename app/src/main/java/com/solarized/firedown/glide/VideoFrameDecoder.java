package com.solarized.firedown.glide;

import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.bumptech.glide.load.Options;
import com.bumptech.glide.load.ResourceDecoder;
import com.bumptech.glide.load.engine.Resource;
import com.bumptech.glide.load.engine.bitmap_recycle.BitmapPool;
import com.bumptech.glide.load.resource.bitmap.BitmapResource;
import com.bumptech.glide.load.resource.bitmap.DownsampleStrategy;
import com.bumptech.glide.load.resource.bitmap.VideoDecoder;
import com.bumptech.glide.request.target.Target;
import com.solarized.firedown.GlideRequestOptions;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;

/**
 * The frame of a finished video download, read on ONE MediaMetadataRetriever:
 * a file that crashes the phone's media service crashes it once per open, so
 * the first read, the search for a frame that is not flat and the read before
 * the position all share it. The only decoder of a video {@link MediaFile}.
 *
 * <p>The first read is Glide's ({@link VideoDecoder}'s decodeFrame): the
 * request's frame and option, the size its downsample strategy gives on
 * Android 8.1+, the full frame when that fails, and the HDR 180-degree fix.
 * When the request names a position ({@link GlideRequestOptions#FRAME}, the
 * list and the player's poster) a flat frame ({@link FlatFrame}) is replaced
 * by another ({@link FrameSearch}), and no frame at all by the keyframe
 * before the position (a short clip of one GOP, a Regenerate position past
 * the last keyframe).
 */
public final class VideoFrameDecoder implements ResourceDecoder<MediaFile, Bitmap> {

    /** Glide's {@code DEFAULT_FRAME_OPTION}. */
    private static final int DEFAULT_FRAME_OPTION = MediaMetadataRetriever.OPTION_CLOSEST_SYNC;

    private final BitmapPool mPool;
    private final File mCacheDir;

    public VideoFrameDecoder(BitmapPool pool, File cacheDir) {
        mPool = pool;
        mCacheDir = cacheDir;
    }

    @Override
    public boolean handles(@NonNull MediaFile source, @NonNull Options options) {
        return source.isVideo();
    }

    @Nullable
    @Override
    public Resource<Bitmap> decode(@NonNull MediaFile source, int width, int height,
                                   @NonNull Options options) throws IOException {
        Long position = options.get(GlideRequestOptions.FRAME);
        long positionUs = position != null && position > 0 ? position : 0;
        if (source.clipFirst()) {
            // Struck once: the file may be one that crashes the media
            // service, so its keyframe is read in Java first and the
            // platform's reader only opens our clip.
            Bitmap frame = clipFrame(source, width, positionUs);
            if (frame != null) {
                return BitmapResource.obtain(frame, mPool);
            }
        }
        try {
            return decodeWithRetriever(source, width, height, options);
        } catch (IOException e) {
            // A container the platform's reader cannot open (FLV, AVI, a TS it
            // refuses), or a file it reads no frame of: the Java probe finds a
            // keyframe and the retriever reads it from a one-frame MP4 of ours.
            Bitmap frame = source.clipFirst() ? null : clipFrame(source, width, positionUs);
            if (frame != null) {
                return BitmapResource.obtain(frame, mPool);
            }
            throw e;
        }
    }

    @Nullable
    private Bitmap clipFrame(MediaFile source, int width, long positionUs) {
        try {
            Os.lseek(source.descriptor().getFileDescriptor(), 0, OsConstants.SEEK_SET);
        } catch (ErrnoException e) {
            return null;
        }
        // Not closed: the descriptor is the MediaFile's.
        FileChannel channel = new FileInputStream(source.descriptor().getFileDescriptor()).getChannel();
        int maxWidth = width > 0 && width != Target.SIZE_ORIGINAL ? width : 0;
        // A Safe Folder file's frame is not written to the cache folder, not for a moment.
        return ClipFrame.fromFile(channel, source.clipAllowed() ? mCacheDir : null, maxWidth, positionUs);
    }

    private Resource<Bitmap> decodeWithRetriever(@NonNull MediaFile source, int width, int height,
                                                 @NonNull Options options) throws IOException {
        Long target = options.get(VideoDecoder.TARGET_FRAME);
        long frameUs = target != null ? target : VideoDecoder.DEFAULT_FRAME;
        Integer frameOption = options.get(VideoDecoder.FRAME_OPTION);
        int option = frameOption != null ? frameOption : DEFAULT_FRAME_OPTION;
        DownsampleStrategy strategy = options.get(DownsampleStrategy.OPTION);
        if (strategy == null) {
            strategy = DownsampleStrategy.DEFAULT;
        }
        Long position = options.get(GlideRequestOptions.FRAME);
        boolean search = position != null && position > 0;

        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            try {
                Os.lseek(source.descriptor().getFileDescriptor(), 0, OsConstants.SEEK_SET);
            } catch (ErrnoException e) {
                throw new IOException("Cannot rewind the file", e);
            }
            mmr.setDataSource(source.descriptor().getFileDescriptor());

            int[] size = scaledSize(mmr, width, height, strategy);
            Bitmap frame = null;
            if (size != null) {
                frame = FrameSearch.grab(mmr, frameUs, option, size[0], size[1]);
            }
            if (frame == null) {
                frame = FrameSearch.grab(mmr, frameUs, option, 0, 0);
            }
            frame = correctHdr180(mmr, frame);
            if (frame != null && !(search && FlatFrame.is(frame))) {
                return BitmapResource.obtain(frame, mPool);
            }
            if (search) {
                int searchWidth = size != null ? size[0] : 0;
                int searchHeight = size != null ? size[1] : 0;
                Bitmap found = FrameSearch.unflat(mmr, position, searchWidth, searchHeight);
                if (found == null && frame == null) {
                    found = FrameSearch.grab(mmr, position,
                            MediaMetadataRetriever.OPTION_PREVIOUS_SYNC, searchWidth, searchHeight);
                }
                if (found != null) {
                    if (frame != null) {
                        frame.recycle();
                    }
                    return BitmapResource.obtain(correctHdr180(mmr, found), mPool);
                }
            }
            if (frame != null) {
                return BitmapResource.obtain(frame, mPool);
            }
            throw new IOException("No video frame could be read");
        } catch (RuntimeException e) {
            throw new IOException("The video could not be read", e);
        } finally {
            close(mmr);
        }
    }

    /**
     * The frame size Glide asks the retriever for: the video's size (width
     * and height swapped for a 90 or 270 degree rotation) scaled by the
     * downsample strategy. Null where Glide reads the full frame: before
     * Android 8.1, an original-size target, no downsampling, or metadata it
     * cannot read.
     */
    @Nullable
    private static int[] scaledSize(MediaMetadataRetriever mmr, int width, int height,
                                    DownsampleStrategy strategy) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1
                || width == Target.SIZE_ORIGINAL || height == Target.SIZE_ORIGINAL
                || width <= 0 || height <= 0
                || strategy == DownsampleStrategy.NONE) {
            return null;
        }
        try {
            int videoWidth = Integer.parseInt(
                    mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            int videoHeight = Integer.parseInt(
                    mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            int rotation = Integer.parseInt(
                    mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION));
            if (rotation == 90 || rotation == 270) {
                int swap = videoWidth;
                videoWidth = videoHeight;
                videoHeight = swap;
            }
            float scale = strategy.getScaleFactor(videoWidth, videoHeight, width, height);
            int decodeWidth = Math.round(scale * videoWidth);
            int decodeHeight = Math.round(scale * videoHeight);
            if (decodeWidth <= 0 || decodeHeight <= 0) {
                return null;
            }
            return new int[]{decodeWidth, decodeHeight};
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * MediaMetadataRetriever turns the frame of an HDR video with a 180
     * degree rotation twice (upside down) on Android 11 and 12, and on the
     * Android 13 Pixel builds without the platform fix. Adapted from Glide's
     * VideoDecoder (Apache License 2.0).
     */
    @Nullable
    private static Bitmap correctHdr180(MediaMetadataRetriever mmr, @Nullable Bitmap frame) {
        if (frame == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !hdr180FixRequired()) {
            return frame;
        }
        try {
            int transfer = Integer.parseInt(
                    mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COLOR_TRANSFER));
            int standard = Integer.parseInt(
                    mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COLOR_STANDARD));
            boolean hdr = (transfer == MediaFormat.COLOR_TRANSFER_HLG
                    || transfer == MediaFormat.COLOR_TRANSFER_ST2084)
                    && standard == MediaFormat.COLOR_STANDARD_BT2020;
            if (!hdr) {
                return frame;
            }
            int rotation = Integer.parseInt(
                    mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION));
            if (Math.abs(rotation) != 180) {
                return frame;
            }
        } catch (RuntimeException e) {
            return frame;
        }
        Matrix matrix = new Matrix();
        matrix.postRotate(180, frame.getWidth() / 2.0f, frame.getHeight() / 2.0f);
        Bitmap rotated = Bitmap.createBitmap(frame, 0, 0, frame.getWidth(), frame.getHeight(),
                matrix, true);
        if (rotated != frame) {
            frame.recycle();
        }
        return rotated;
    }

    private static boolean hdr180FixRequired() {
        if (Build.MODEL.startsWith("Pixel") && Build.VERSION.SDK_INT == Build.VERSION_CODES.TIRAMISU) {
            return Build.ID.startsWith("TP1A") || Build.ID.startsWith("TD1A.220804.031");
        }
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU;
    }

    private static void close(MediaMetadataRetriever mmr) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                mmr.close();
            } else {
                mmr.release();
            }
        } catch (IOException | RuntimeException ignored) {
            // Nothing to do: the frame, if any, is already copied out.
        }
    }
}
