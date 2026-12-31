package com.solarized.firedown.glide;

import android.os.ParcelFileDescriptor;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.solarized.firedown.utils.FileUriHelper;

/**
 * A finished video or audio download opened for its thumbnail. A data class
 * of its own so only {@link VideoFrameDecoder} and {@link AudioArtDecoder}
 * decode it: given a {@link ParcelFileDescriptor}, Glide also runs its own
 * video decoder after ours fails, once per decode path, and every open of a
 * file that crashes the phone's media service crashes it again.
 */
public final class MediaFile {

    private final ParcelFileDescriptor mDescriptor;
    private final boolean mVideo;

    MediaFile(@NonNull ParcelFileDescriptor descriptor, boolean video) {
        mDescriptor = descriptor;
        mVideo = video;
    }

    @NonNull
    public ParcelFileDescriptor descriptor() {
        return mDescriptor;
    }

    public boolean isVideo() {
        return mVideo;
    }

    public boolean isAudio() {
        return !mVideo;
    }

    /** Whether a download of this type is read as a {@link MediaFile}. */
    static boolean handles(@Nullable String mimeType) {
        return FileUriHelper.isVideo(mimeType) || FileUriHelper.isAudio(mimeType);
    }
}
