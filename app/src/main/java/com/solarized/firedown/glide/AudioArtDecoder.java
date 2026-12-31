package com.solarized.firedown.glide;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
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
import com.solarized.firedown.GlideRequestOptions;
import com.solarized.firedown.utils.FileUriHelper;

import java.io.IOException;

/**
 * The cover art embedded in a finished audio download (ID3 APIC, MP4 covr,
 * FLAC PICTURE), read by the platform's MediaMetadataRetriever. A file with
 * none decodes to nothing and the tile shows the audio glyph.
 */
public final class AudioArtDecoder implements ResourceDecoder<ParcelFileDescriptor, Bitmap> {

    private final BitmapPool mPool;

    public AudioArtDecoder(BitmapPool pool) {
        mPool = pool;
    }

    @Override
    public boolean handles(@NonNull ParcelFileDescriptor source, @NonNull Options options) {
        return FileUriHelper.isAudio(options.get(GlideRequestOptions.MIMETYPE));
    }

    @Nullable
    @Override
    public Resource<Bitmap> decode(@NonNull ParcelFileDescriptor source, int width, int height,
                                   @NonNull Options options) {
        byte[] art = embeddedPicture(source);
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
        Bitmap bitmap = BitmapFactory.decodeByteArray(art, 0, art.length, decode);
        return bitmap != null ? BitmapResource.obtain(bitmap, mPool) : null;
    }

    @Nullable
    private static byte[] embeddedPicture(ParcelFileDescriptor source) {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            Os.lseek(source.getFileDescriptor(), 0, OsConstants.SEEK_SET);
            mmr.setDataSource(source.getFileDescriptor());
            return mmr.getEmbeddedPicture();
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
