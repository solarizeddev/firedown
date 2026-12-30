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
 * Glide's own video frame decoder, and FFmpeg's when that one fails or its
 * frame is one flat colour: black in the film, or never decoded
 * ({@link FlatFrame}). Registered before it, for a finished download's video at
 * a position ({@link GlideRequestOptions#FRAME}); every other request is
 * Glide's, unchanged. FFmpeg comes in here, not later in Glide's own order,
 * because Glide's decoder would first fail on the same file once more (for an
 * FLV, crash Samsung's media.extractor a second time).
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
        Resource<Bitmap> frame;
        try {
            frame = mGlide.decode(source, width, height, options);
        } catch (IOException | RuntimeException e) {
            Resource<Bitmap> found = ffmpeg(source, width, height, options);
            if (found == null) throw e;
            return found;
        }
        if (frame != null && !FlatFrame.is(frame.get())) return frame;
        Resource<Bitmap> found = ffmpeg(source, width, height, options);
        if (frame == null || found == null) return frame == null ? found : frame;
        boolean better = FlatFrame.better(frame.get(), found.get()) != frame.get();
        (better ? frame : found).recycle();
        return better ? found : frame;
    }

    @Nullable
    private Resource<Bitmap> ffmpeg(ParcelFileDescriptor source, int width, int height, Options options) {
        try {
            return mFfmpeg.handles(source, options) ? mFfmpeg.decode(source, width, height, options) : null;
        } catch (RuntimeException e) {
            Log.w("VideoFrameDecoder", "FFmpeg frame", e);
            return null;
        }
    }
}
