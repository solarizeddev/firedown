package com.solarized.firedown.glide;

import android.graphics.Bitmap;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.bumptech.glide.load.Options;
import com.bumptech.glide.load.ResourceDecoder;
import com.bumptech.glide.load.engine.Resource;
import com.bumptech.glide.load.engine.bitmap_recycle.BitmapPool;
import com.bumptech.glide.load.resource.bitmap.VideoDecoder;
import com.solarized.firedown.GlideRequestOptions;
import com.solarized.firedown.utils.FileUriHelper;

import java.io.IOException;

/**
 * Glide's own video frame decoder, and FFmpeg's when that frame is blank: black
 * in the film, or never decoded ({@link FrameSearch}). Registered before it, for a finished
 * download's video at a position ({@link GlideRequestOptions#FRAME}); every
 * other request is Glide's, unchanged. A video it cannot decode throws, as
 * Glide's does, and the next decoders get their turn.
 */
public final class VideoFrameDecoder implements ResourceDecoder<ParcelFileDescriptor, Bitmap> {

    private final ResourceDecoder<ParcelFileDescriptor, Bitmap> mGlide;
    private final FFmpegPfdDecoder mFfmpeg;

    public VideoFrameDecoder(BitmapPool pool) {
        mGlide = VideoDecoder.parcel(pool);
        mFfmpeg = new FFmpegPfdDecoder(pool);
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
        if (frame == null || !FrameSearch.isBlank(frame.get()) || !mFfmpeg.handles(source, options)) return frame;
        Resource<Bitmap> found;
        try {
            found = mFfmpeg.decode(source, width, height, options);
        } catch (RuntimeException e) {
            Log.w("VideoFrameDecoder", "FFmpeg frame", e);
            return frame;
        }
        if (found == null) return frame;
        boolean better = FrameSearch.better(frame.get(), found.get()) != frame.get();
        (better ? frame : found).recycle();
        return better ? found : frame;
    }
}
