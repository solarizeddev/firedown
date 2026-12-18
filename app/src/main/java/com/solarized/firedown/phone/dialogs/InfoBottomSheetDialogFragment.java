package com.solarized.firedown.phone.dialogs;

import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.TypedArray;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.snackbar.Snackbar;
import com.solarized.firedown.Preferences;
import com.solarized.firedown.R;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.data.entity.InfoEntity;
import com.solarized.firedown.ui.adapters.InfoAdapter;
import com.solarized.firedown.ui.OnItemClickListener;
import com.solarized.firedown.ui.diffs.InfoDiffCallback;
import com.solarized.firedown.utils.DateUtils;
import com.solarized.firedown.utils.FileUriHelper;
import com.solarized.firedown.utils.FragmentArgs;
import com.solarized.firedown.Keys;
import com.solarized.firedown.utils.Utils;

import java.util.ArrayList;

public class InfoBottomSheetDialogFragment extends BaseBottomSheetDialogFragment implements View.OnClickListener, OnItemClickListener {

    private DownloadEntity mDownloadEntity;

    private InfoAdapter mAdapter;

    @Override
    public void onCreate(Bundle savedInstanceState){
        super.onCreate(savedInstanceState);

        mDownloadEntity = FragmentArgs.parcelable(this, Keys.ITEM_ID, DownloadEntity.class);
        // Null on restore is handled by onCreateDialog / onCreateView —
        // dialog dismisses on show, view returns null.
    }

    @NonNull
    @Override
    public Dialog onCreateDialog(@Nullable Bundle savedInstanceState) {
        if (mDownloadEntity == null) {
            Dialog dialog = new Dialog(requireContext());
            dialog.setOnShowListener(d -> dismissAllowingStateLoss());
            return dialog;
        }
        return super.onCreateDialog(savedInstanceState);
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater,
                             @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {

        if (mDownloadEntity == null) return null;

        // get the views and attach the listener

        mView = inflater.inflate(R.layout.fragment_dialog_download_info, container,
                false);

        String mimeType = mDownloadEntity.getFileMimeType();

        boolean media = FileUriHelper.isMimeTypeMedia(mimeType) || FileUriHelper.isVideo(mimeType) || FileUriHelper.isAudio(mimeType);

        String description = mDownloadEntity.getFileDescription();

        String[] mLocalDataSet = getResources().getStringArray(media ? R.array.download_details_media_items : R.array.download_details_items);

        TypedArray ids = getResources().obtainTypedArray(media ? R.array.download_details_media_items_ids : R.array.download_details_items_ids);

        ArrayList<InfoEntity> mData = new ArrayList<>();

        for(int i = 0; i < mLocalDataSet.length; i++){
            int resId = ids.getResourceId(i, R.id.info_details_default);
            if(resId == R.id.info_details_description){
                if(!TextUtils.isEmpty(description) || hasFullTitle(mDownloadEntity)) mData.add(new InfoEntity(resId, InfoEntity.ITEM, mLocalDataSet[i]));
            }else if(resId == R.id.info_details_language){
                // Only subtitle downloads carry a language; skip the row otherwise.
                if(!TextUtils.isEmpty(mDownloadEntity.getFileLanguage())) mData.add(new InfoEntity(resId, InfoEntity.ITEM, mLocalDataSet[i]));
            }else if(resId == R.id.info_details_resolution){
                // Images carry a resolution, and so does a video downloaded
                // from a quality list (DownloadRequest's picked rendition);
                // skip the row otherwise.
                if(!TextUtils.isEmpty(mDownloadEntity.getFileResolution())) mData.add(new InfoEntity(resId, InfoEntity.ITEM, mLocalDataSet[i]));
            }else if(resId == R.id.info_details_origin){
                // No web origin (e.g. a P2P-received file, or a long-press
                // "save image") — skip the row rather than show an empty value.
                if(!TextUtils.isEmpty(mDownloadEntity.getOriginUrl())) mData.add(new InfoEntity(resId, InfoEntity.ITEM, mLocalDataSet[i]));
            }else if(resId == R.id.info_details_url){
                if(!TextUtils.isEmpty(mDownloadEntity.getFileUrl())) mData.add(new InfoEntity(resId, InfoEntity.ITEM, mLocalDataSet[i]));
            }else{
                mData.add(new InfoEntity(resId, InfoEntity.ITEM, mLocalDataSet[i]));
            }
        }

        mData.add(new InfoEntity(R.id.info_details_final, InfoEntity.ITEM_FINAL, ""));

        ids.recycle();

        RecyclerView mRecyclerView = mView.findViewById(R.id.recycler_view);

        mAdapter = new InfoAdapter( new InfoDiffCallback(),this, mDownloadEntity);

        mRecyclerView.setAdapter(mAdapter);

        mAdapter.submitList(mData);

        return mView;

    }

    @Override
    public void onClick(View view) {

    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        mAdapter = null;
    }

    @Override
    public void onItemClick(int position, int resId) {
        if (resId == R.id.button) {
            mNavController.popBackStack();
        } else {
            if(position == RecyclerView.NO_POSITION)
                return;
            InfoEntity infoEntity = mAdapter.getCurrentList().get(position);
            int id = infoEntity.getId();
            String clipboardText = infoEntity.getText();
            if(id == R.id.info_details_name) {
                clipboardText = mDownloadEntity.getFileName();
            } else if(id == R.id.info_details_description) {
                clipboardText = describe(mDownloadEntity, mDownloadEntity.getFileDescription());
            } else if(id == R.id.info_details_size) {
                clipboardText = Utils.getFileSize(mDownloadEntity.getFileSize());
            } else if(id == R.id.info_details_modified) {
                clipboardText = DateUtils.getFileDate(mDownloadEntity.getFileDate());
            } else if(id == R.id.info_details_origin) {
                clipboardText = mDownloadEntity.getOriginUrl();
            } else if(id == R.id.info_details_path) {
                clipboardText = mDownloadEntity.getFilePath();
            } else if(id == R.id.info_details_duration) {
                String duration = mDownloadEntity.getDurationFormatted();
                clipboardText = TextUtils.isEmpty(duration) ? "00:00" : duration;
            } else if(id == R.id.info_details_url) {
                clipboardText = mDownloadEntity.getFileUrl();
            } else if(id == R.id.info_details_language) {
                clipboardText = mDownloadEntity.getFileLanguage();
            } else if(id == R.id.info_details_resolution) {
                clipboardText = mDownloadEntity.getFileResolution();
            }
            ClipboardManager clipboard = (ClipboardManager) mActivity.getSystemService(Context.CLIPBOARD_SERVICE);
            ClipData clip = ClipData.newPlainText(Preferences.CLIPBOARD_LABEL, clipboardText);
            clipboard.setPrimaryClip(clip);
            Dialog dialog = getDialog();
            if (dialog != null) {
                Window window = dialog.getWindow();
                if(window != null){
                    Snackbar snackbar = Snackbar.make(window.getDecorView(), R.string.clipboard, Snackbar.LENGTH_LONG);
                    snackbar.setAnchorView(R.id.anchor_view);
                    snackbar.show();
                }

            }
        }
    }

    @Override
    public void onLongClick(int position, int resId) {

    }

    @Override
    public void onItemVariantClick(int position, int variant, int resId) {

    }


    /** One line of at most {@link #AUTHOR_MAX_CHARS}: an author, not a text. */
    static boolean isShortLine(String s) {
        String t = s.trim();
        return t.length() <= AUTHOR_MAX_CHARS && t.indexOf('\n') < 0;
    }

    static final int AUTHOR_MAX_CHARS = 80;

    /**
     * The Description row: "author - full title" — the description (an X
     * post's "@handle", a YouTube channel), then the capture's full title when
     * it says more than the file name (file_title: a long one was cut to make
     * the name). One row — a separate Title row repeated the Name row's
     * opening words. The row is capped to a few lines (InfoAdapter); a tap
     * copies all of it.
     */
    public static String describe(DownloadEntity entity, String description) {
        boolean title = hasFullTitle(entity);
        boolean desc = description != null && !description.trim().isEmpty();
        // A description that already starts with the title says it all.
        if (title && desc && description.trim().startsWith(entity.getFileTitle().trim())) return description.trim();
        // "author - title" when the description is an author (a handle, a
        // channel); a long one (a page's meta text, an old YouTube row's video
        // description) goes after the title, or the 4-line cap hides the title.
        if (title && desc && isShortLine(description)) return description.trim() + " - " + entity.getFileTitle().trim();
        if (title && desc) return entity.getFileTitle().trim() + "\n" + description.trim();
        if (title) return entity.getFileTitle().trim();
        return description;
    }

    /** Whether the row's stored title is more than its file name says: a
     *  title that was cut to make the name, not one equal to it. */
    static boolean hasFullTitle(DownloadEntity entity) {
        String title = entity.getFileTitle();
        if (title == null || title.trim().isEmpty()) return false;
        String name = entity.getFileName();
        if (name == null) return true;
        // Compare the title AS a file name would spell it (illegal characters
        // as spaces, the 150 cap) with the file's base without a "(n)"
        // collision counter: only a title the name really cut shows.
        String base = FileUriHelper.baseNameOf(name).trim();
        String asName = FileUriHelper.baseNameOf(
                FileUriHelper.sanitizeFileName(FileUriHelper.decodeName(title.trim()))).trim();
        // As is first ("Movie (2024)" is its own title), then without a
        // collision counter ("Movie(1)").
        return !asName.equals(base) && !asName.equals(base.replaceFirst("\\(\\d+\\)$", "").trim());
    }
}
