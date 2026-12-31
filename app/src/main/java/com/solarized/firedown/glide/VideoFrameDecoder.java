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
 * Glide's own video frame decoder, and when its frame is one flat colour
 * (black in the film, or never decoded: {@link FlatFrame}), another frame of
 * the same file ({@link FrameSearch}). Registered before Glide's, for a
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
        Resource<Bitmap> frame = mGlide.decode(source, width, height, options);
        if (frame == null || !FlatFrame.is(frame.get())) {
            return frame;
        }
        Long position = options.get(GlideRequestOptions.FRAME);
        Bitmap found = search(source, position != null ? position : 0L, width, height);
        if (found == null) {
            return frame;
        }
        frame.recycle();
        return BitmapResource.obtain(found, mPool);
    }

    @Nullable
    private static Bitmap search(ParcelFileDescriptor source, long frameUs, int width, int height) {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            // Glide's decoder read the descriptor before and left its offset.
            Os.lseek(source.getFileDescriptor(), 0, OsConstants.SEEK_SET);
            mmr.setDataSource(source.getFileDescriptor());
            return FrameSearch.unflat(mmr, frameUs, width, height);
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
