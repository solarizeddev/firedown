package com.solarized.firedown.glide;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.bumptech.glide.Priority;
import com.bumptech.glide.load.DataSource;
import com.bumptech.glide.load.Options;
import com.bumptech.glide.load.data.DataFetcher;
import com.bumptech.glide.load.model.ModelLoader;
import com.bumptech.glide.load.model.ModelLoaderFactory;
import com.bumptech.glide.load.model.MultiModelLoaderFactory;
import com.bumptech.glide.signature.ObjectKey;
import com.solarized.firedown.BuildConfig;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.utils.FileUriHelper;

import java.io.FileNotFoundException;
import java.io.IOException;

/**
 * A finished video or audio download as a {@link MediaFile}, so its thumbnail
 * is read by {@link VideoFrameDecoder} / {@link AudioArtDecoder} alone, once
 * per attempt. Same source key as {@link DownloadEntityModelLoader}, which
 * keeps the thumbnails already in Glide's disk cache: its resource keys carry
 * no data class.
 */
public final class MediaFileModelLoader implements ModelLoader<DownloadEntity, MediaFile> {

    private static final String TAG = "MediaFileModelLoader";

    private final Context mContext;

    MediaFileModelLoader(@NonNull Context context) {
        mContext = context.getApplicationContext();
    }

    @Nullable
    @Override
    public LoadData<MediaFile> buildLoadData(@NonNull DownloadEntity entity, int width, int height,
                                             @NonNull Options options) {
        return new LoadData<>(new ObjectKey("download_entity:" + entity.getId()),
                new Fetcher(mContext, entity));
    }

    @Override
    public boolean handles(@NonNull DownloadEntity entity) {
        return !entity.isFileEncrypted() && MediaFile.handles(entity.getFileMimeType());
    }

    private static final class Fetcher implements DataFetcher<MediaFile> {

        private final Context mContext;
        private final DownloadEntity mEntity;
        private ParcelFileDescriptor mDescriptor;

        Fetcher(Context context, DownloadEntity entity) {
            mContext = context;
            mEntity = entity;
        }

        @Override
        public void loadData(@NonNull Priority priority,
                             @NonNull DataCallback<? super MediaFile> callback) {
            mDescriptor = DownloadEntityModelLoader.open(mContext, mEntity);
            if (mDescriptor == null) {
                FileNotFoundException e = new FileNotFoundException(
                        "Unreadable: " + DownloadEntityModelLoader.pathOf(mEntity));
                if (BuildConfig.DEBUG) {
                    Log.e(TAG, "loadData", e);
                }
                callback.onLoadFailed(e);
                return;
            }
            callback.onDataReady(new MediaFile(mDescriptor,
                    FileUriHelper.isVideo(mEntity.getFileMimeType()),
                    !mEntity.isFileSafe(),
                    ThumbnailStrikes.SHARED.isStruck(mEntity.getId())));
        }

        @Override
        public void cleanup() {
            if (mDescriptor != null) {
                try {
                    mDescriptor.close();
                } catch (IOException ignored) {
                    // Nothing to do: the decode is over.
                }
                mDescriptor = null;
            }
        }

        @Override
        public void cancel() {
        }

        @NonNull
        @Override
        public Class<MediaFile> getDataClass() {
            return MediaFile.class;
        }

        @NonNull
        @Override
        public DataSource getDataSource() {
            return DataSource.LOCAL;
        }
    }

    public static final class Factory implements ModelLoaderFactory<DownloadEntity, MediaFile> {

        private final Context mContext;

        public Factory(@NonNull Context context) {
            mContext = context.getApplicationContext();
        }

        @NonNull
        @Override
        public ModelLoader<DownloadEntity, MediaFile> build(@NonNull MultiModelLoaderFactory multiFactory) {
            return new MediaFileModelLoader(mContext);
        }

        @Override
        public void teardown() {
        }
    }
}
