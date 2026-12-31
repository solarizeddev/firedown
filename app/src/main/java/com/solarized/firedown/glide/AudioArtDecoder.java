package com.solarized.firedown.glide;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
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

import java.io.IOException;

/**
 * The cover art embedded in a finished audio download (ID3 APIC, MP4 covr,
 * FLAC PICTURE), read by the platform's MediaMetadataRetriever. A file with
 * none gives the frame of a video track when it holds one (an mp4 labelled
 * audio), else nothing and the tile shows the audio glyph. The only decoder
 * of an audio {@link MediaFile}: one open per attempt.
 */
public final class AudioArtDecoder implements ResourceDecoder<MediaFile, Bitmap> {

    private final BitmapPool mPool;

    public AudioArtDecoder(BitmapPool pool) {
        mPool = pool;
    }

    @Override
    public boolean handles(@NonNull MediaFile source, @NonNull Options options) {
        return source.isAudio();
    }

    @Nullable
    @Override
    public Resource<Bitmap> decode(@NonNull MediaFile source, int width, int height,
                                   @NonNull Options options) {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            Os.lseek(source.descriptor().getFileDescriptor(), 0, OsConstants.SEEK_SET);
            mmr.setDataSource(source.descriptor().getFileDescriptor());
            Bitmap bitmap = art(mmr.getEmbeddedPicture(), width, height);
            if (bitmap == null) {
                // A download labelled audio that holds video (an mp4): its
                // frame, from the same retriever.
                Long target = options.get(VideoDecoder.TARGET_FRAME);
                bitmap = FrameSearch.grab(mmr, target != null ? target : VideoDecoder.DEFAULT_FRAME,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC, width, height);
            }
            return bitmap != null ? BitmapResource.obtain(bitmap, mPool) : null;
        } catch (ErrnoException | RuntimeException e) {
            return null;
        } finally {
            try {
                mmr.release();
            } catch (IOException | RuntimeException ignored) {
                // The picture, if any, is already copied out.
            }
        }
    }

    @Nullable
    private static Bitmap art(@Nullable byte[] art, int width, int height) {
        if (art == null) {
            return null;
        }
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(art, 0, art.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return null;
        }
        BitmapFactory.Options decode = new BitmapFactory.Options();
        decode.inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, width, height);
        return BitmapFactory.decodeByteArray(art, 0, art.length, decode);
    }

    /** The largest power of two that keeps the picture at least the target size. */
    static int sampleSize(int width, int height, int targetWidth, int targetHeight) {
        if (targetWidth <= 0 || targetHeight <= 0) {
            return 1;
        }
        int sample = 1;
        while (width / (sample * 2) >= targetWidth && height / (sample * 2) >= targetHeight) {
            sample *= 2;
        }
        return sample;
    }
}
