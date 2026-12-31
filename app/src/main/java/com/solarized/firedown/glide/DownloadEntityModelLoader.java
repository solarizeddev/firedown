package com.solarized.firedown.glide;



import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.bumptech.glide.Priority;
import com.bumptech.glide.load.DataSource;
import com.bumptech.glide.load.Options;
import com.bumptech.glide.load.data.DataFetcher;
import com.bumptech.glide.load.model.ModelLoader;
import com.bumptech.glide.signature.ObjectKey;
import com.solarized.firedown.data.RestoredFileAccess;
import com.solarized.firedown.data.entity.DownloadEntity;
import java.io.FileNotFoundException;
import java.io.IOException;


public class DownloadEntityModelLoader implements ModelLoader<DownloadEntity, ParcelFileDescriptor> {


    private static final String TAG = DownloadEntityModelLoader.class.getSimpleName();

    private final Context mContext;

    public DownloadEntityModelLoader(@NonNull Context context) {
        mContext = context.getApplicationContext();
    }


    @Nullable
    @Override
    public LoadData<ParcelFileDescriptor> buildLoadData(@NonNull DownloadEntity downloadEntity, int width, int height, @NonNull Options options) {
        // ObjectKey hashes via object.toString().getBytes(). DownloadEntity does
        // not override toString(), so Object.toString() includes
        // System.identityHashCode — a per-process value that differs every cold
        // start, causing Glide's RESOURCE disk cache to never hit. Use a stable
        // string key derived from the row id; the per-frame ".signature(...)"
        // applied at the call site discriminates regenerate-thumbnail changes.
        return new LoadData<>(
                new ObjectKey("download_entity:" + downloadEntity.getId()),
                new DownloadEnitityDataFetcher(mContext, downloadEntity));
    }

    @Override
    public boolean handles(@NonNull DownloadEntity downloadEntity) {
        // Video and audio are MediaFileModelLoader's: disjoint, or Glide would
        // fall through to this loader (and its own video decoder) after a
        // failed MediaFile decode.
        return !downloadEntity.isFileEncrypted()
                && !MediaFile.handles(downloadEntity.getFileMimeType());
    }

    /**
     * The download's file opened read-only: the owned file directly when this
     * install can read it, else through the persisted SAF restore grant for a
     * foreign-owned RESTORED file (which a bare File open would EACCES). Null
     * when neither works.
     */
    @Nullable
    static ParcelFileDescriptor open(@NonNull Context context, @NonNull DownloadEntity entity) {
        return RestoredFileAccess.openReadOnly(context, pathOf(entity));
    }

    /** The path {@link #open} reads, for an error message. */
    static String pathOf(@NonNull DownloadEntity entity) {
        String filePath = entity.getFilePath();
        return !TextUtils.isEmpty(filePath) ? filePath : entity.getFileImg();
    }


    private static class DownloadEnitityDataFetcher implements DataFetcher<ParcelFileDescriptor> {

        private final Context mContext;

        private final DownloadEntity mDownloadEntity;

        private ParcelFileDescriptor mParcelFileDescriptor;

        public DownloadEnitityDataFetcher(Context context, DownloadEntity downloadEntity){
            mContext = context;
            mDownloadEntity = downloadEntity;

        }
        @Override
        public void loadData(@NonNull Priority priority, @NonNull DataCallback<? super ParcelFileDescriptor> callback) {

            mParcelFileDescriptor = open(mContext, mDownloadEntity);

            if (mParcelFileDescriptor == null) {
                FileNotFoundException e = new FileNotFoundException("Unreadable: " + pathOf(mDownloadEntity));
                Log.e(TAG, "loadData", e);
                callback.onLoadFailed(e);
                return;
            }


            callback.onDataReady(mParcelFileDescriptor);

        }

        @Override
        public void cleanup() {
            if(mParcelFileDescriptor != null){
                try {
                    mParcelFileDescriptor.close();
                } catch (IOException e) {
                    Log.e(TAG, "cleanup", e);
                }
                mParcelFileDescriptor = null;
            }
        }

        @Override
        public void cancel() {
        }

        @NonNull
        @Override
        public Class<ParcelFileDescriptor> getDataClass() {
            return ParcelFileDescriptor.class;
        }

        @NonNull
        @Override
        public DataSource getDataSource() {
            return DataSource.LOCAL;
        }
    }

}