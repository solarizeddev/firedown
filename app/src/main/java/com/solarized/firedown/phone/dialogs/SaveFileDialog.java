package com.solarized.firedown.phone.dialogs;

import android.annotation.SuppressLint;
import android.app.Dialog;
import android.content.res.Resources;
import android.os.Bundle;
import android.text.InputFilter;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.os.BundleCompat;
import androidx.navigation.NavBackStackEntry;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.solarized.firedown.R;
import com.solarized.firedown.utils.Utils;
import com.solarized.firedown.data.entity.BrowserDownloadEntity;
import com.solarized.firedown.data.entity.OptionEntity;
import com.solarized.firedown.IntentActions;
import com.solarized.firedown.Keys;
import com.solarized.firedown.manager.DownloadRequest;
import com.solarized.firedown.utils.FileUriHelper;
import com.solarized.firedown.utils.FragmentArgs;

import java.util.Locale;


public class SaveFileDialog extends BaseDialogFragment {

    private static final String TAG = SaveFileDialog.class.getName();

    private String mFilename;

    private EditText mEditText;

    private BrowserDownloadEntity mBrowserDownloadEntity;

    /**
     * Optional — non-null when SaveFileDialog is the second step of the
     * variant-picker flow (BrowserOptionHolderSheetDialogFragment passes
     * the variant's pre-built DownloadRequest through so we don't lose
     * stream selection). Null for the primary-item-click flow, where we
     * build a fresh request from the entity on Download.
     */
    @Nullable
    private DownloadRequest mIncomingRequest;


    @Override
    public void onResume() {
        super.onResume();
        if (getDialog() != null && getDialog().getWindow() != null) {
            Resources resources = getResources();
            int width = Math.min((int)(resources.getDisplayMetrics().widthPixels*0.90), resources.getDimensionPixelOffset(R.dimen.max_dialog_width));
            getDialog().getWindow().setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT);
        }
    }



    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        BrowserDownloadEntity browserDownloadEntity =
                FragmentArgs.parcelable(this, Keys.ITEM_ID, BrowserDownloadEntity.class);

        if (browserDownloadEntity == null) {
            // Args lost on restore or never set — onCreateDialog dismisses
            // on first show so the user lands behind the dialog and can
            // re-tap Save.
            return;
        }

        mBrowserDownloadEntity = new BrowserDownloadEntity(browserDownloadEntity);

        // Optional: variant flow passes a pre-built request alongside the
        // entity. Keep it so the Download button can re-emit it (with the
        // user's filename override) and we don't lose stream selection.
        mIncomingRequest = FragmentArgs.parcelable(this, Keys.DOWNLOAD_REQUEST, DownloadRequest.class);

        mFilename = displayFilenameFor(mBrowserDownloadEntity);


    }


    /**
     * Filename to seed the EditText with. Captured-media entities from
     * a social post arrive with a human "Author - post text"
     * name and no extension — the downstream FFmpeg mux appends ".mp4"
     * when saving, but the dialog would otherwise show a bare (and often
     * trailing-dot) name. Strip dangling dots and append the extension
     * the saved file will actually have.
     */
    private static String displayFilenameFor(BrowserDownloadEntity entity) {
        String name = entity.getFileName();
        String ext = outputExtension(entity.getMimeType());
        if (TextUtils.isEmpty(name)) return "download." + ext;
        // A page's title is offered as the download will name it (cut where a
        // reader would); what the person then keeps is theirs, uncut.
        if (DownloadRequest.titleFromCapture(entity)) name = FileUriHelper.shortenTitle(name);
        // Only a REAL extension counts: "…interview. Andrew is a developer…"
        // has none, and used to be offered without its ".mp4".
        if (!name.equals(FileUriHelper.baseNameOf(name))) return name;
        String base = name.replaceAll("[.\\s]+$", "");
        if (base.isEmpty()) return "download." + ext;
        return base + "." + ext;
    }

    private static String outputExtension(String mime) {
        if (!TextUtils.isEmpty(mime)) {
            if (FileUriHelper.isAudio(mime)) {
                String ext = FileUriHelper.getFileExtensionFromMimeType(mime);
                if (!TextUtils.isEmpty(ext) && !"bin".equals(ext)) return ext;
                return "mp3";
            }
            if (FileUriHelper.isImage(mime)) {
                String ext = FileUriHelper.getFileExtensionFromMimeType(mime);
                if (!TextUtils.isEmpty(ext) && !"bin".equals(ext)) return ext;
                return "jpg";
            }
        }
        // Video / HLS / unknown all get muxed to mp4 by FFmpegMuxStrategy.
        return "mp4";
    }


    @NonNull
    @Override
    public Dialog onCreateDialog(@Nullable Bundle savedInstanceState) {

        if (mBrowserDownloadEntity == null) {
            // See onCreate — args parcelable was lost. Return a stub that
            // dismisses on first show so the lifecycle completes cleanly.
            Dialog dialog = new Dialog(requireContext());
            dialog.setOnShowListener(d -> dismissAllowingStateLoss());
            return dialog;
        }

        int themeResId = mIsIncognito
                ? R.style.Theme_FireDown_VaultDialogTheme
                : getTheme(); // or just use the default

        LayoutInflater inflater = getLayoutInflater();

        @SuppressLint("InflateParams") View v = inflater.inflate(R.layout.fragment_dialog_save_file, null);

        mEditText = v.findViewById(R.id.edit_text);

        mEditText.setFilters(new InputFilter[]{FileUriHelper.filenameInputFilter()});

        mEditText.requestFocus();

        mEditText.setText(mFilename);

        // Measure the FIELD, not mFilename: the filename InputFilter above
        // runs during setText and can strip characters (invisibles, illegal
        // filename chars a captured title carried), so the field's text can
        // be shorter than the string we set. setSelection(mFilename.length())
        // then lands past the end — IndexOutOfBoundsException "setSpan ends
        // beyond length", a shipped 1.1.90 crash. An index derived from the
        // field's own text is valid by construction.
        mEditText.setSelection(mEditText.getText().length());

        bindDestinationRow(v);

        return new MaterialAlertDialogBuilder(requireContext(), themeResId)
                .setTitle(getString(R.string.save_file))
                .setView(v)
                .setPositiveButton(getString(R.string.download), (dialog, which) -> {
                    String text = mEditText.getText().toString();
                    // The capture's full title, read BEFORE the typed name
                    // replaces the entity's: it is the row's file_title
                    // whatever the file is called.
                    String captureTitle = DownloadRequest.titleFromCapture(mBrowserDownloadEntity)
                            && !mBrowserDownloadEntity.isPageTitled()
                            ? mBrowserDownloadEntity.getFileName() : null;
                    if (!TextUtils.isEmpty(text)) {
                        mBrowserDownloadEntity.setFileName(text);
                        mBrowserDownloadEntity.setFileNameForced(true);
                    }
                    NavBackStackEntry navBackStackEntry = mNavController.getPreviousBackStackEntry();

                    if(navBackStackEntry != null){
                        OptionEntity optionEntity = new OptionEntity();
                        optionEntity.setBrowserDownloadEntity(mBrowserDownloadEntity);
                        // The holder's observer fires startDownload() only when
                        // a DownloadRequest is present. Variant flow gave us one
                        // upstream — re-emit it with the user's filename override
                        // so stream selection survives. Primary-item flow had no
                        // request; build a fresh one from the (now-mutated)
                        // entity.
                        // A typed name is the person's (forced, never shortened);
                        // a cleared field leaves the capture's own name, which
                        // the engine names exactly as it would without the dialog.
                        boolean typed = !TextUtils.isEmpty(text);
                        DownloadRequest outgoing = mIncomingRequest != null
                                ? mIncomingRequest.toBuilder()
                                        .name(mBrowserDownloadEntity.getFileName())
                                        .fileNameForced(typed || mIncomingRequest.isFileNameForced())
                                        .titleFromCapture(!typed && mIncomingRequest.isTitleFromCapture())
                                        .title(mIncomingRequest.getTitle() != null
                                                ? mIncomingRequest.getTitle() : captureTitle)
                                        .build()
                                : DownloadRequest.from(mBrowserDownloadEntity).toBuilder()
                                        .title(captureTitle)
                                        .build();
                        optionEntity.setDownloadRequest(outgoing);
                        // What the caller sent along, handed back as it came:
                        // the captions, and the download this one replaces.
                        Bundle args = requireArguments();
                        optionEntity.setDownloadRequests(BundleCompat.getParcelableArrayList(args,
                                Keys.DOWNLOAD_REQUEST_LIST, DownloadRequest.class));
                        optionEntity.setReplaces(BrowserOptionHolderSheetDialogFragment.replacesIn(args));
                        navBackStackEntry.getSavedStateHandle().set(IntentActions.DOWNLOAD, optionEntity);
                    }

                    mNavController.popBackStack();
                } )
                .setNegativeButton(getString(R.string.cancel), (dialog, which) -> {
                    mNavController.popBackStack();
                } )
                .create();
    }



    /**
     * Surfaces where the file will land. Incognito downloads are routed to
     * the private vault (DownloadRequest.from sets saveToVault from the
     * entity's incognito flag), so the row mirrors that with a distinct icon
     * and label, plus the size (when known) and output format.
     */
    private void bindDestinationRow(View v) {
        ImageView icon = v.findViewById(R.id.destination_icon);
        TextView text = v.findViewById(R.id.destination_text);

        String format = outputExtension(mBrowserDownloadEntity.getMimeType())
                .toUpperCase(Locale.ROOT);
        long length = mBrowserDownloadEntity.getFileLength();
        String sizeFormat = length > 0
                ? getString(R.string.save_dest_size_format, Utils.getFileSize(length), format)
                : format;

        icon.setImageResource(mIsIncognito
                ? R.drawable.ic_incognito_24
                : R.drawable.download_24);
        text.setText(getString(mIsIncognito
                ? R.string.save_dest_vault
                : R.string.save_dest_downloads, sizeFormat));
    }





    @Override
    public void onDestroyView() {
        super.onDestroyView();
        mEditText = null;
    }
}
