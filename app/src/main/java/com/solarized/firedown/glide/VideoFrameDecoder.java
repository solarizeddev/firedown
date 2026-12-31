package com.solarized.firedown.glide;

import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.os.ParcelFileDescriptor;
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
import com.bumptech.glide.load.resource.bitmap.VideoDecoder;
import com.solarized.firedown.GlideRequestOptions;
import com.solarized.firedown.utils.FileUriHelper;

import java.io.IOException;

/**
 * Glide's own video frame decoder, and another frame of the same file when
 * Glide's is one flat colour (black in the film, or never decoded:
 * {@link FlatFrame}) or when there is none: no keyframe at or after the
 * position (a short clip of one GOP, a Regenerate position past the last
 * keyframe), where Glide's decoder throws. Registered before Glide's, for a
 * finished download's video at a position ({@link GlideRequestOptions#FRAME});
 * every other request is Glide's, unchanged.
 */
public final class VideoFrameDecoder implements ResourceDecoder<ParcelFileDescriptor, Bitmap> {

    private final ResourceDecoder<ParcelFileDescriptor, Bitmap> mGlide;
    private final BitmapPool mPool;

    public VideoFrameDecoder(BitmapPool pool) {
        mGlide = VideoDecoder.parcel(pool);
        mPool = pool;
    }

    @Override
    public boolean handles(@NonNull ParcelFileDescriptor source, @NonNull Options options) throws IOException {
        Long frame = options.get(GlideRequestOptions.FRAME);
        return frame != null && frame > 0 && FileUriHelper.isVideo(options.get(GlideRequestOptions.MIMETYPE))
                && mGlide.handles(source, options);
    }

    @Nullable
    @Override
    public Resource<Bitmap> decode(@NonNull ParcelFileDescriptor source, int width, int height,
                                   @NonNull Options options) throws IOException {
        Resource<Bitmap> frame = null;
        Exception failure = null;
        try {
            frame = mGlide.decode(source, width, height, options);
        } catch (IOException | RuntimeException e) {
            failure = e;
        }
        if (frame != null && !FlatFrame.is(frame.get())) {
            return frame;
        }
        Long position = options.get(GlideRequestOptions.FRAME);
        Bitmap found = search(source, position != null ? position : 0L,
                cover(width), cover(height), frame == null);
        if (found != null) {
            if (frame != null) {
                frame.recycle();
            }
            return BitmapResource.obtain(found, mPool);
        }
        if (frame != null) {
            return frame;
        }
        if (failure instanceof IOException io) {
            throw io;
        }
        if (failure instanceof RuntimeException runtime) {
            throw runtime;
        }
        return null;
    }

    /**
     * Twice the target: Glide's own frame covers the target box and
     * {@code centerCrop} cuts it down, while MediaMetadataRetriever's scaled
     * read fits INSIDE the box it is given (a portrait clip in a landscape
     * tile came back a third of the tile's width and was stretched).
     */
    private static int cover(int size) {
        return size > 0 ? size * 2 : size;
    }

    /**
     * A frame that is not flat ({@link FrameSearch}); when Glide had none at
     * all, also the keyframe BEFORE the position, flat or not: a picture beats
     * the glyph.
     */
    @Nullable
    private static Bitmap search(ParcelFileDescriptor source, long frameUs, int width, int height,
                                 boolean anyFrame) {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            // Glide's decoder read the descriptor before and left its offset.
            Os.lseek(source.getFileDescriptor(), 0, OsConstants.SEEK_SET);
            mmr.setDataSource(source.getFileDescriptor());
            Bitmap found = FrameSearch.unflat(mmr, frameUs, width, height);
            if (found == null && anyFrame) {
                found = FrameSearch.grab(mmr, frameUs, MediaMetadataRetriever.OPTION_PREVIOUS_SYNC,
                        width, height);
            }
            return found;
        } catch (ErrnoException | RuntimeException e) {
            return null;
        } finally {
            try {
                mmr.release();
            } catch (IOException | RuntimeException ignored) {
                // Nothing to do: the frame, if any, is already copied out.
            }
        }
    }
}
