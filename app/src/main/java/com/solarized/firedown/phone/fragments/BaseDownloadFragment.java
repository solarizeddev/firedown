package com.solarized.firedown.phone.fragments;


import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.animation.Animation;
import android.view.animation.AnimationUtils;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleEventObserver;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.Observer;
import androidx.lifecycle.SavedStateHandle;
import androidx.navigation.NavBackStackEntry;
import androidx.navigation.NavDestination;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;

import com.bumptech.glide.Glide;
import com.bumptech.glide.ListPreloader;
import com.bumptech.glide.RequestBuilder;
import com.bumptech.glide.RequestManager;
import com.bumptech.glide.integration.recyclerview.RecyclerViewPreloader;
import com.bumptech.glide.request.RequestOptions;
import com.bumptech.glide.util.FixedPreloadSizeProvider;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.snackbar.Snackbar;
import com.solarized.firedown.BaseActivity;
import com.solarized.firedown.GlideHelper;
import com.solarized.firedown.IntentActions;
import com.solarized.firedown.Keys;
import com.solarized.firedown.R;
import com.solarized.firedown.Sorting;
import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.data.entity.OptionEntity;
import com.solarized.firedown.data.models.DownloadsViewModel;
import com.solarized.firedown.data.models.TaskViewModel;
import com.solarized.firedown.manager.ServiceActions;
import com.solarized.firedown.manager.ItemLists;
import com.solarized.firedown.manager.tasks.TaskManager;
import com.solarized.firedown.phone.DownloadsActivity;
import com.solarized.firedown.phone.SettingsActivity;
import com.solarized.firedown.phone.VaultActivity;
import com.solarized.firedown.sync.CloudBackupManager;
import com.solarized.firedown.sync.VaultBackupWorker;
import com.solarized.firedown.ui.EqualSpacingItemDecoration;
import com.solarized.firedown.ui.RecyclerPadding;
import com.solarized.firedown.ui.adapters.DownloadItemAdapter;
import com.solarized.firedown.utils.AppNotifications;
import com.solarized.firedown.utils.NavigationUtils;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import javax.inject.Inject;

import dagger.hilt.android.AndroidEntryPoint;

@AndroidEntryPoint
public abstract class BaseDownloadFragment extends BaseFocusFragment {

    /* Long enough to read and reach the action; it is shown once. */
    private static final int NOTIFICATIONS_HINT_MS = 8000;

    @Inject
    protected SharedPreferences mSharedPreferences;

    /** Source of the persisted section GROUPING, so a freshly created adapter
     *  starts on the user's stored sort instead of the SORT_DATE default (see
     *  {@link #seedGroupingSort}). */
    @Inject
    protected Sorting mSorting;

    @Inject
    protected CloudBackupManager mCloudBackup;

    protected DownloadsViewModel mDownloadsViewModel;

    protected TaskViewModel mTaskViewModel;

    protected DownloadItemAdapter mAdapter;

    /**
     * Seeds a freshly created adapter with the persisted grouping so its rows
     * drop the field the section headers already state from the FIRST bind —
     * the same value {@link com.solarized.firedown.data.models.DownloadsViewModel}
     * seeds its own initial state from. Without this the adapter would sit on
     * its SORT_DATE default until the user next changed the sort, which is only
     * correct for users who never left the default.
     */
    protected void seedGroupingSort() {
        if (mAdapter != null && mSorting != null) {
            mAdapter.setGroupingSort(mSorting.getCurrentSortLocal());
        }
    }

    protected GridLayoutManager mGridLayoutManager;

    protected boolean mEnableGrid;

    /** Whether the last configureRecyclerView ran in dense-mosaic mode
     *  (grid + images-only filter). Lets refreshGridDensityIfChanged()
     *  reconfigure only on an actual density transition. */
    private boolean mDenseGrid;

    /** RecyclerView that {@link #installThumbnailPreloader} last attached the
     *  preload OnScrollListener to. configureRecyclerView() runs repeatedly on
     *  grid/list toggle (don't double-attach), but rotation rebuilds the
     *  fragment view and gives us a fresh RecyclerView (do attach again). */
    private RecyclerView mPreloaderInstalledOn;

    protected boolean mPaused;

    protected String mGridPreference;

    protected int mDestinationTitle;

    protected int mCurrentDestinationId;

    protected int mNotificationAction;


    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);

        configureRecyclerView(mAdapter, mEnableGrid);

    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        observeBackupCompletions();
        // The bottom bar's Downloads button stays coral for a minute after
        // a group finishes, or until this list has been seen: a group that
        // finishes while the list is on screen ends it at once.
        (isSafeFolder() ? mTaskViewModel.getSafeProgress() : mTaskViewModel.getRegularProgress())
                .observe(getViewLifecycleOwner(), progress -> {
                    if (progress != null && progress.isFinished() && isResumed()) {
                        mTaskViewModel.markDownloadsSeen(isSafeFolder());
                    }
                });
    }

    @Override
    public void onResume() {
        super.onResume();
        mPaused = false;
        refreshCloudBadges();
        mTaskViewModel.markDownloadsSeen(isSafeFolder());
    }

    /** The Safe Folder's list ({@code VaultFragment}) rather than Downloads. */
    protected boolean isSafeFolder() {
        return false;
    }

    /**
     * Whether this list shows the "backed up to cloud" thumbnail badge. The Safe
     * Folder never leaves the device, so {@code VaultFragment} overrides this to
     * false — the badge is meaningless there.
     */
    protected boolean showsCloudBadges() {
        return true;
    }

    /**
     * Refreshes the set of backed-up content keys that drives the per-row cloud
     * badge (see {@link DownloadItemAdapter#setBackedUpKeys}). Runs on resume so a
     * file backed up while away picks up its badge on return. Cheap + gated: a
     * user without a backup folder gets an empty set with no folder read, and the
     * adapter no-ops when the set is unchanged.
     */
    private void refreshCloudBadges() {
        if (!showsCloudBadges() || mAdapter == null) {
            return;
        }
        // Cached-first: the last successful pull's keys mark the rows on
        // resume with no round-trip (the marks used to pop in a beat after
        // the list); the fresh pull below updates them, and the adapter
        // no-ops on an unchanged set.
        Set<String> cached = mCloudBackup.cachedBackedUpKeys();
        if (cached != null) {
            mAdapter.setBackedUpKeys(cached);
        }
        mCloudBackup.loadBackedUpKeys(keys -> {
            if (mAdapter != null) {
                mAdapter.setBackedUpKeys(keys);
            }
        });
    }

    /**
     * Backup-work ids already seen SUCCEEDED by this view's observer. The FIRST
     * emission after (re)registering only SEEDS it — WorkManager replays every
     * finished work it still remembers, and those keys are what onResume's
     * {@link #refreshCloudBadges} just loaded — so only a backup that completes
     * while this screen is actually up triggers a re-pull. Null between views
     * (reset in {@link #observeBackupCompletions}) so a recreated view re-seeds
     * instead of treating the replay as fresh completions.
     */
    private @Nullable Set<UUID> mSeenBackupSuccesses;

    /**
     * Re-pulls the badge keys when a backup FINISHES while this screen is up.
     * Without this the cloud mark only appeared after leaving and returning
     * (onResume is the only other trigger) — and staying put is exactly the flow
     * the "Backing up…" snackbar encourages. Observed by TAG, not per-request
     * id, so it also catches backups this fragment didn't enqueue (the
     * finished-notification action, a pre-rotation view's enqueue). WORK_TAG
     * covers restores too, so infos are filtered to backup work by the
     * bname: identity tag ({@code isBackupWork} — the home pill's hasBackupTag
     * rule); a restore changes no badge and must not cost a manifest pull.
     * The refresh coalesces per emission, and setBackedUpKeys no-ops on an
     * unchanged set, so the cost is one manifest pull per completed batch.
     */
    private void observeBackupCompletions() {
        if (!showsCloudBadges()) {
            return;
        }
        mSeenBackupSuccesses = null;
        WorkManager wm = WorkManager.getInstance(requireContext().getApplicationContext());
        wm.getWorkInfosByTagLiveData(CloudBackupManager.WORK_TAG)
                .observe(getViewLifecycleOwner(), infos -> {
                    if (infos == null) {
                        return;
                    }
                    boolean seeding = mSeenBackupSuccesses == null;
                    if (seeding) {
                        mSeenBackupSuccesses = new HashSet<>();
                    }
                    boolean newSuccess = false;
                    // The in-flight rows: every emission (the seed included —
                    // a backup running when the screen opens is in flight NOW)
                    // hands the adapter the current map; it rebinds only the
                    // rows whose entry changed.
                    Map<String, Integer> inFlight = new HashMap<>();
                    for (WorkInfo info : infos) {
                        if (!isBackupWork(info)) {
                            continue;
                        }
                        WorkInfo.State state = info.getState();
                        if (state == WorkInfo.State.SUCCEEDED) {
                            if (mSeenBackupSuccesses.add(info.getId()) && !seeding) {
                                newSuccess = true;
                            }
                        } else if (!state.isFinished()) {
                            inFlight.put(backupProgressKey(info), backupPercent(info));
                        }
                    }
                    if (mAdapter != null) {
                        mAdapter.setBackupProgress(inFlight);
                    }
                    if (newSuccess) {
                        refreshCloudBadges();
                    }
                });
    }

    /**
     * The row key of an in-flight backup: the full name from the progress
     * data once the worker runs, else the (truncated) {@code bname:} tag while
     * it is only enqueued — both through {@link VaultBackupWorker#progressKey},
     * which truncates the same way, so the two states of one backup key alike
     * and alike with the row.
     */
    private static String backupProgressKey(WorkInfo info) {
        String name = info.getProgress().getString(VaultBackupWorker.KEY_NAME);
        long size = 0;
        for (String tag : info.getTags()) {
            if (name == null && tag.startsWith(VaultBackupWorker.TAG_NAME)) {
                name = tag.substring(VaultBackupWorker.TAG_NAME.length());
            } else if (tag.startsWith(VaultBackupWorker.TAG_SIZE)) {
                try {
                    size = Long.parseLong(tag.substring(VaultBackupWorker.TAG_SIZE.length()));
                } catch (NumberFormatException ignored) {
                    // a foreign tag shape — the key then matches no row, which
                    // is the honest outcome
                }
            }
        }
        return VaultBackupWorker.progressKey(name, size);
    }

    /** Whole percent of an in-flight backup, -1 before its first progress
     *  (enqueued, or running but not yet past the thumbnail step). */
    private static int backupPercent(WorkInfo info) {
        long total = info.getProgress().getLong(VaultBackupWorker.KEY_PROGRESS_TOTAL, 0);
        if (total <= 0) {
            return -1;
        }
        long done = info.getProgress().getLong(VaultBackupWorker.KEY_PROGRESS_DONE, 0);
        return (int) Math.min(100, Math.max(0, done * 100 / total));
    }

    /** Whether this WORK_TAG-tagged work is a BACKUP (carries the bname:
     *  identity tag) rather than a restore — the tag payload is truncated
     *  display data, but its PREFIX is a reliable discriminator. */
    private static boolean isBackupWork(WorkInfo info) {
        for (String tag : info.getTags()) {
            if (tag.startsWith(VaultBackupWorker.TAG_NAME)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void onPause() {
        mPaused = true;
        super.onPause();
    }

    protected void setupBackPressLogic() {
        mActivity.getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (mListLocked) navigateToCancelDialog();
                else if (mActionModeEnabled) stopActionMode();
                else if (isSearchActive()) closeSearchBar();
                else if (mOperationActive) navigateToCancelDialog();
                else if (clearFilterOnBack()) { /* a filter was active; clearing it consumes Back */ }
                else {
                    setEnabled(false);
                    mActivity.getOnBackPressedDispatcher().onBackPressed();
                }
            }
        });
    }

    /**
     * Hook for unwinding a transient filter on Back before leaving the
     * screen. Default: nothing to clear. {@code DownloadFragment} overrides
     * it to deselect an active filter chip (reverting to the unfiltered
     * list) so Back widens the view back rather than ejecting the user.
     *
     * @return true if a filter was active and got cleared (Back consumed).
     */
    protected boolean clearFilterOnBack() {
        return false;
    }


    protected void navigateToCancelDialog() {
        NavigationUtils.navigateSafe(mNavController, R.id.dialog_cancel_operation, mCurrentDestinationId);
    }

    protected void handleTaskCancellation() {
        if (mNotificationAction == ServiceActions.AUDIO_ENCODE.getValue()) handleItemAction(IntentActions.DOWNLOAD_CANCEL_AUDIO_ENCODE, null);
        else if (mNotificationAction == ServiceActions.MAKE_GIF.getValue()) handleItemAction(IntentActions.DOWNLOAD_CANCEL_MAKE_GIF, null);
        else if (mNotificationAction == ServiceActions.COMPRESS.getValue()) handleItemAction(IntentActions.DOWNLOAD_CANCEL_COMPRESS, null);
        else if (mNotificationAction == ServiceActions.EXTRACT.getValue()) handleItemAction(IntentActions.DOWNLOAD_CANCEL_EXTRACT, null);
        else if (mNotificationAction == ServiceActions.SAVE_FRAME.getValue()) handleItemAction(IntentActions.DOWNLOAD_CANCEL_SAVE_FRAME, null);
        else if (mNotificationAction == ServiceActions.ENCRYPTION.getValue()) handleItemAction(IntentActions.CANCEL_ENCRYPTION, null);
        else if (mNotificationAction == ServiceActions.DECRYPTION.getValue()) handleItemAction(IntentActions.CANCEL_DECRYPTION, null);
    }

    /** Route the live search query to the downloads/vault list. */
    @Override
    protected void onSearchQueryChanged(String query) {
        mDownloadsViewModel.search(query);
    }

    protected void showActionSnackbar(int res, int count, boolean incognito) {
        Snackbar snackbar = makeSnackbar(mActivity.getSnackAnchorView(), getResources().getQuantityString(res, count, count), incognito);
        snackbar.show();
    }

    protected void showErrorSnackbar(int textResId) {
        if (mActivity == null) return;
        makeSnackbar(mActivity.getSnackAnchorView(), textResId,
                mCurrentDestinationId == R.id.vault).show();
    }

    protected void setupNavigationResultObserver() {
        NavDestination navDestination = mNavController.getCurrentDestination();

        if(navDestination == null)
            return;

        final NavBackStackEntry entry = mNavController.getBackStackEntry(navDestination.getId());

        LifecycleEventObserver observer = (source, event) -> {
            if (event == Lifecycle.Event.ON_RESUME) {
                if(mPaused && navDestination.getId() == R.id.vault){
                    NavigationUtils.navigateSafe(mNavController, R.id.action_vault_to_lock);
                }
                SavedStateHandle handle = entry.getSavedStateHandle();
                // Storage screen result — independent of the chain below:
                // A Storage legend row posts this (a chip id); the sort dialog posts
                // DOWNLOAD_SORT below. "Review storage" no longer round-trips here —
                // it opens its own review list (StorageReviewFragment).
                if (handle.contains(IntentActions.STORAGE_FILTER)) {
                    Integer chipId = handle.get(IntentActions.STORAGE_FILTER);
                    handle.remove(IntentActions.STORAGE_FILTER);
                    if (chipId != null) applyStorageFilter(chipId);
                }
                if (handle.contains(IntentActions.DOWNLOAD_SORT)) {
                    OptionEntity option = handle.get(IntentActions.DOWNLOAD_SORT);
                    if (option != null) {
                        mDownloadsViewModel.setSortType(option.getId());
                        // The rows must also drop whatever the NEW headers state
                        // (see DownloadItemAdapter.setGroupingSort). Applied here
                        // rather than deferred to the new paging generation: this
                        // only adds/removes a text token — it can't reflow spans
                        // the way the dense-mosaic flip can, so there's no
                        // old-list-in-new-presentation frame to avoid.
                        if (mAdapter != null) mAdapter.setGroupingSort(option.getId());
                    }
                    handle.remove(IntentActions.DOWNLOAD_SORT);
                } else if (handle.contains(IntentActions.DOWNLOAD_ITEM)) {
                    OptionEntity option = handle.get(IntentActions.DOWNLOAD_ITEM);
                    handle.remove(IntentActions.DOWNLOAD_ITEM);
                    if (option != null) handleOptionSelection(option);
                } else if (handle.contains(IntentActions.ACTION_MODE)) {
                    stopActionMode();
                    handle.remove(IntentActions.ACTION_MODE);
                } else if (handle.contains(IntentActions.ACTION_TASK)) {
                    handleTaskCancellation();
                    handle.remove(IntentActions.ACTION_TASK);
                } else if (handle.contains(IntentActions.DOWNLOAD_START_MAKE_GIF)) {
                    // GifMakerFragment hands its params back here instead
                    // of starting the service itself (see
                    // GifMakerFragment.startGifMakerTask).
                    Bundle gifArgs = handle.get(IntentActions.DOWNLOAD_START_MAKE_GIF);
                    handle.remove(IntentActions.DOWNLOAD_START_MAKE_GIF);
                    if (gifArgs != null && mActivity != null) {
                        Intent gifIntent = new Intent(mActivity, TaskManager.class);
                        gifIntent.setAction(IntentActions.DOWNLOAD_START_MAKE_GIF);
                        gifIntent.putExtras(gifArgs);
                        mActivity.startService(gifIntent);
                        mOperationActive = true;
                    }
                } else if (handle.contains(IntentActions.DOWNLOAD_START_SAVE_FRAME)) {
                    // FrameGrabberFragment hands its params back here, same
                    // as the GIF flow above.
                    Bundle frameArgs = handle.get(IntentActions.DOWNLOAD_START_SAVE_FRAME);
                    handle.remove(IntentActions.DOWNLOAD_START_SAVE_FRAME);
                    if (frameArgs != null && mActivity != null) {
                        Intent frameIntent = new Intent(mActivity, TaskManager.class);
                        frameIntent.setAction(IntentActions.DOWNLOAD_START_SAVE_FRAME);
                        frameIntent.putExtras(frameArgs);
                        mActivity.startService(frameIntent);
                        mOperationActive = true;
                    }
                }
            }
        };
        entry.getLifecycle().addObserver(observer);
        getViewLifecycleOwner().getLifecycle().addObserver((LifecycleEventObserver) (s, e) -> {
            if (e == Lifecycle.Event.ON_DESTROY) entry.getLifecycle().removeObserver(observer);
        });
    }

    protected void handleOptionSelection(@NonNull OptionEntity option) {
        DownloadEntity entity = option.getDownloadEntity();
        int iconId = option.getId();
        Bundle bundle = new Bundle();
        bundle.putParcelable(Keys.ITEM_ID, entity);
        bundle.putBoolean(Keys.IS_INCOGNITO, mCurrentDestinationId == R.id.vault);
        if (iconId == R.drawable.ic_web_24) {
            openItemWith(entity);
        } else if (iconId == R.drawable.ic_baseline_image_24) {
            mDownloadsViewModel.updateDownloadThumb(entity);
        } else if (iconId == R.drawable.ic_share_24) {
            shareItem(entity);
        } else if (iconId == R.drawable.ic_p2p_send_24) {
            // "Send directly" — P2P WebRTC share, a full nav destination
            // (same pattern as gif_maker/frame_grabber). The session is the
            // controller's and outlives the screen (P2pShareService).
            NavigationUtils.navigateSafe(mNavController, R.id.p2p_send, bundle);
        } else if (iconId == R.drawable.cloud_upload_24) {
            // "Back up to <folder>" — encrypt + copy this finished download
            // into the backup folder. Action-driven: sets up the (shared)
            // recovery code and the folder on demand if either is missing.
            // While THIS file's backup is in flight the same row reads
            // "Cancel backup" (the sheet was opened with BACKUP_IN_FLIGHT),
            // and the tap cancels instead: the row's in-flight state is what
            // tells the user a backup is running, so the way to stop it has
            // to be right there too, not only in the Backups list.
            if (mAdapter != null && mAdapter.isBackupInFlight(entity)) {
                VaultBackupWorker.cancel(requireContext(), entity);
                showErrorSnackbar(R.string.cloud_backup_transfer_cancelled);
            } else {
                startCloudBackup(entity);
            }
        } else if (iconId == R.drawable.ic_edit_24) {
            NavigationUtils.navigateSafe(mNavController, R.id.dialog_rename, bundle);
        } else if (iconId == R.id.action_delete || iconId == R.drawable.ic_baseline_delete_24) {
            NavigationUtils.navigateSafe(mNavController, R.id.dialog_delete_files, bundle);
        } else if (iconId == R.drawable.ic_headphones_24) {
            if (refuseWhileTaskRuns()) return;
            handleItemAction(IntentActions.DOWNLOAD_START_AUDIO_ENCODE, entity);
            mOperationActive = true;
        } else if (iconId == R.drawable.ic_gif_box_24) {
            if (refuseWhileTaskRuns()) return;
            NavigationUtils.navigateSafe(mNavController, R.id.gif_maker, bundle);
        } else if (iconId == R.drawable.ic_photo_camera_24) {
            if (refuseWhileTaskRuns()) return;
            NavigationUtils.navigateSafe(mNavController, R.id.frame_grabber, bundle);
        } else if (iconId == R.drawable.ic_lock_24) {
            if (refuseWhileTaskRuns()) return;
            handleItemAction(IntentActions.LOCK_FOR_ENCRYPTION, entity);
            mOperationActive = true;
            mListLocked = true;
            startActionMode(option.getPosition());
        } else if (iconId == R.drawable.ic_lock_open_right_24) {
            if (refuseWhileTaskRuns()) return;
            handleItemAction(IntentActions.START_DECRYPTION, entity);
            mOperationActive = true;
            mListLocked = true;
            startActionMode(option.getPosition());
        } else if (iconId == R.drawable.ic_baseline_archive_24) {
            if (refuseWhileTaskRuns()) return;
            handleItemAction(IntentActions.DOWNLOAD_START_COMPRESS, entity);
            mOperationActive = true;
        } else if (iconId == R.drawable.ic_baseline_unarchive_24) {
            if (refuseWhileTaskRuns()) return;
            handleItemAction(IntentActions.DOWNLOAD_START_EXTRACT, entity);
            mOperationActive = true;
        }else if (iconId == R.drawable.ic_travel_explore_24) {
            openSourceUrl(entity);
        } else if (iconId == R.drawable.ic_info_24) {
            NavigationUtils.navigateSafe(mNavController, R.id.dialog_file_info, bundle);
        } else if (iconId == R.drawable.ic_download_done_24) {
            String action = IntentActions.DOWNLOAD_FINISH;
            handleItemAction(action, entity);
        } else if (iconId == R.drawable.ic_refresh_24) {
            String action = IntentActions.DOWNLOAD_RESTART;
            handleItemAction(action, entity);
        }
    }

    /**
     * Backs a finished download up to the backup folder. Reuses the shared
     * recovery code when one exists (bookmark sync or a prior backup);
     * otherwise runs a one-time setup that mints and shows the code first
     * ("it's the only key"), then sends the user to choose the folder.
     */
    private void startCloudBackup(DownloadEntity entity) {
        if (entity == null || entity.getFilePath() == null) {
            return;
        }
        startCloudBackup(Collections.singletonList(entity));
    }

    /**
     * Backs up one OR MORE finished downloads (the multi-select path passes the
     * selected set). The shared recovery code is minted on first use with ONE
     * setup dialog for the whole batch — not one per file.
     */
    private void startCloudBackup(List<DownloadEntity> entities) {
        List<DownloadEntity> targets = new ArrayList<>();
        for (DownloadEntity e : entities) {
            if (e != null && e.getFilePath() != null) {
                targets.add(e);
            }
        }
        if (targets.isEmpty()) {
            return;
        }
        if (!mCloudBackup.hasAccount()) {
            showCloudBackupSetupDialog(targets);
        } else if (!mCloudBackup.hasFolder()) {
            openBackupScreenForFolder();
        } else {
            enqueueCloudBackup(targets);
        }
    }

    /**
     * The code exists but no folder has been chosen yet: a backup cannot be
     * enqueued (the worker would fail at once with SLUG_NOT_SET_UP), so hand
     * the user to the Backup screen, whose CTA is "Choose backup folder" in
     * exactly this state. The SAF picker is not launched from here on
     * purpose — the screen explains WHERE the folder goes (any provider:
     * Drive, Dropbox, Nextcloud, an SD card) before the system picker opens
     * cold, and it is the one place the folder is managed afterwards. The
     * selection is not carried across: once the folder is set, the same
     * tap on the download sheet backs the file up.
     */
    private void openBackupScreenForFolder() {
        if (mActivity == null) {
            return;
        }
        Snackbar bar = makeSnackbar(mActivity.getSnackAnchorView(),
                R.string.folder_backup_choose_first, mCurrentDestinationId == R.id.vault);
        bar.setAction(R.string.folder_backup_choose_cta, v -> {
            if (mActivity == null) {
                return;
            }
            Intent intent = new Intent(mActivity, SettingsActivity.class);
            intent.putExtra(SettingsActivity.EXTRA_OPEN_CLOUD_BACKUP, true);
            startActivity(intent);
        });
        bar.show();
    }

    /** First-time setup confirm before minting the recovery code. */
    private void showCloudBackupSetupDialog(List<DownloadEntity> targets) {
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.cloud_backup_setup_title)
                .setMessage(R.string.cloud_backup_setup_message)
                .setPositiveButton(R.string.cloud_backup_setup_create, (dialog, which) -> {
                    String grouped = mCloudBackup.createNewCode();
                    showCloudBackupCodeDialog(grouped, targets);
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    /**
     * Shows the freshly-minted recovery code with a "save this, no recovery" gate
     * (reuses the bookmark-sync show-code layout), then continues the backup —
     * to the folder step when none is chosen yet, else straight to the
     * enqueue. The code is the only key to the backup, so the user must
     * acknowledge they saved it before anything is written.
     */
    private void showCloudBackupCodeDialog(String grouped, List<DownloadEntity> targets) {
        if (grouped == null) {
            showErrorSnackbar(R.string.settings_cloud_backup_code_unavailable);
            return;
        }
        View view = getLayoutInflater().inflate(R.layout.dialog_sync_show_code, null);
        TextView codeText = view.findViewById(R.id.sync_code_text);
        codeText.setText(grouped);
        CheckBox savedCheck = view.findViewById(R.id.sync_code_saved_check);
        savedCheck.setVisibility(View.VISIBLE);

        AlertDialog dialog = new MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.settings_sync_code_created_title)
                .setView(view)
                .setNeutralButton(R.string.settings_sync_code_copy, null)
                .setPositiveButton(R.string.settings_sync_code_done, null)
                .setCancelable(false)
                .create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v ->
                copyRecoveryCode(grouped));
        Button done = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        done.setEnabled(false);
        savedCheck.setOnCheckedChangeListener((b, checked) -> done.setEnabled(checked));
        done.setOnClickListener(v -> {
            dialog.dismiss();
            if (mCloudBackup.hasFolder()) {
                enqueueCloudBackup(targets);
            } else {
                openBackupScreenForFolder();
            }
        });
    }

    private void copyRecoveryCode(String grouped) {
        // A clipboard write is a binder call into system_server; never let a
        // dying clipboard service crash the app (see AutoCompleteView hardening).
        try {
            ClipboardManager cm = (ClipboardManager)
                    requireContext().getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText(
                        getString(R.string.settings_cloud_backup_title), grouped));
                showErrorSnackbar(R.string.settings_sync_code_copied);
            }
        } catch (RuntimeException ignored) {
            // Clipboard unavailable — the code is still shown for manual copy.
        }
    }

    /** Enqueues a backup worker for each target and shows ONE "Backing up…"
     *  snackbar for the whole batch (per-file dedup is handled by the unique
     *  content key, so a re-tapped file never double-uploads). */
    private void enqueueCloudBackup(List<DownloadEntity> targets) {
        WorkManager wm = WorkManager.getInstance(requireContext().getApplicationContext());
        for (DownloadEntity entity : targets) {
            enqueueOneBackup(wm, entity);
        }
        // "Backing up…" with a View action → the backed-up files list (live
        // per-item progress shows there). No success snackbar — the list is the
        // confirmation; only a failure is surfaced per file below.
        showBackupStartedSnackbar();
    }

    /** Enqueues the foreground backup worker for one download and reports a
     *  terminal FAILURE with a snackbar (the batch caller owns the started one).
     *  The request shape + unique-work key live in {@link VaultBackupWorker#enqueue}
     *  (shared with the finished-notification action); this method only adds the
     *  lifecycle-bound failure observer no notification path can have. */
    private void enqueueOneBackup(WorkManager wm, DownloadEntity entity) {
        OneTimeWorkRequest request = VaultBackupWorker.enqueue(requireContext(), entity);

        final LiveData<WorkInfo> live = wm.getWorkInfoByIdLiveData(request.getId());
        live.observe(getViewLifecycleOwner(), new Observer<WorkInfo>() {
            @Override
            public void onChanged(WorkInfo info) {
                if (info == null || !info.getState().isFinished()) {
                    return;
                }
                live.removeObserver(this);
                if (!isAdded()) {
                    return;
                }
                if (info.getState() == WorkInfo.State.FAILED) {
                    // The worker's own slug → sentence mapping, so this says the
                    // same thing the Backups list and the notification say.
                    String slug = info.getOutputData().getString(
                            VaultBackupWorker.KEY_ERROR_SLUG);
                    showErrorSnackbar(VaultBackupWorker.failureSummaryRes(slug));
                }
            }
        });
    }

    /** "Backing up…" snackbar with a View action → the backed-up-files list. */
    private void showBackupStartedSnackbar() {
        if (mActivity == null) {
            return;
        }
        Snackbar bar = makeSnackbar(mActivity.getSnackAnchorView(),
                R.string.cloud_backup_started, mCurrentDestinationId == R.id.vault);
        bar.setAction(R.string.cloud_backup_view, v -> {
            // Activity-parented snackbar — the tap can outlive the fragment
            // (the new-tab Switch NPE's defect class): a null mActivity NPEs
            // the Intent ctor and Fragment.startActivity throws when detached.
            if (mActivity == null) {
                return;
            }
            Intent intent = new Intent(mActivity, SettingsActivity.class);
            intent.putExtra(SettingsActivity.EXTRA_OPEN_CLOUD_BACKUP_FILES, true);
            startActivity(intent);
        });
        bar.show();
    }

    /** Storage screen hand-back: check {@code chipId}'s filter chip, or clear
     *  the filter for {@code View.NO_ID}. Only the Downloads list has a chip
     *  rail; the vault ignores it. */
    protected void applyStorageFilter(int chipId) {
    }

    protected boolean handleMenuAction(MenuItem item) {
        int id = item.getItemId();
        if (id == R.id.action_search) {
            openSearchBar();
        } else if (id == R.id.action_sort) {
            Bundle bundle = new Bundle();
            bundle.putBoolean(Keys.IS_INCOGNITO, mCurrentDestinationId == R.id.vault);
            NavigationUtils.navigateSafe(mNavController, R.id.dialog_sort, mCurrentDestinationId, bundle);
        } else if (id == R.id.action_view) {
            mEnableGrid = !mEnableGrid;
            mAdapter.enableGrid(mEnableGrid);
            configureRecyclerView(mAdapter, mEnableGrid);
            item.setIcon(mEnableGrid ? R.drawable.ic_view_list_24 : R.drawable.ic_grid_view_24);
            mSharedPreferences.edit().putBoolean(mGridPreference, mEnableGrid).apply();
        } else if (id == R.id.action_delete) {
            ArrayList<DownloadEntity> list = mAdapter.getSelectedEntities();
            Bundle bundle = new Bundle();
            ItemLists.put(bundle, list);
            bundle.putBoolean(Keys.IS_INCOGNITO, mCurrentDestinationId == R.id.vault);
            NavigationUtils.navigateSafe(mNavController, R.id.dialog_delete_files, mCurrentDestinationId, bundle);
        } else if (id == R.id.action_cipher) {
            if (refuseWhileTaskRuns()) return true;
            ArrayList<DownloadEntity> list = getSelectedItems();
            handleListItemsAction(IntentActions.LOCK_FOR_ENCRYPTION, list);
            mOperationActive = true;
            mListLocked = true;
            mToolbar.invalidateMenu();
        } else if (id == R.id.action_decipher) {
            if (refuseWhileTaskRuns()) return true;
            ArrayList<DownloadEntity> list = getSelectedItems();
            handleListItemsAction(IntentActions.START_DECRYPTION, list);
            mOperationActive = true;
            mListLocked = true;
            mToolbar.invalidateMenu();
            return true;
        } else if (id == R.id.action_compress) {
            if (refuseWhileTaskRuns()) return true;
            ArrayList<DownloadEntity> list = getSelectedItems();
            handleListItemsAction(IntentActions.DOWNLOAD_START_COMPRESS, list);
            mOperationActive = true;
            // The selection is in the intent; an archive only adds a file,
            // so the list goes back to normal at once.
            stopActionMode();
        }else if (id == R.id.action_share) {
            ArrayList<String> paths = new ArrayList<>();
            for (DownloadEntity entity : mAdapter.getSelectedEntities()) {
                if (entity.getFilePath() != null) {
                    paths.add(entity.getFilePath());
                }
            }
            shareItems(paths);
        } else if (id == R.id.action_cloud_backup_selected) {
            // Back up the selected finished, non-vault downloads into the backup folder.
            // Mirror the per-item gating (no error, not in-progress, not safe, has
            // a file) so an in-progress / errored selection is skipped, not sent.
            List<DownloadEntity> eligible = new ArrayList<>();
            boolean hadSafe = false;
            for (DownloadEntity e : mAdapter.getSelectedEntities()) {
                if (e.isFileSafe()) {
                    // The vault never leaves the device (the mirror/P2P-send
                    // contract) — but say so, don't silently drop the file.
                    hadSafe = true;
                } else if (e.getFileErrorType() == Download.PROGRESS
                        && e.getFileStatus() != Download.PROGRESS
                        && e.getFilePath() != null) {
                    eligible.add(e);
                }
            }
            if (eligible.isEmpty()) {
                showErrorSnackbar(hadSafe
                        ? R.string.cloud_backup_safe_excluded
                        : R.string.cloud_backup_none_eligible);
            } else {
                startCloudBackup(eligible);
            }
            stopActionMode();
        } else if (id == R.id.action_select_all) {
            // The loaded rows at once, then every row of the list: the list
            // jumps, so rows above or below may not be loaded. NOT in a search:
            // the rows loaded may still be the list from before the query, and
            // a file that is no result must never be selected (Delete is the
            // next tap). There the results themselves are the selection.
            boolean search = isSearchActive();
            if (search) {
                mSelectionRound++;   // replaces the selection: nothing to prune
            } else {
                mAdapter.selectAll();
                setActionModeTitle(mAdapter.getSelectedSize());
            }
            int generation = mAdapter.getSelectionGeneration();
            mDownloadsViewModel.listRows(mCurrentDestinationId == R.id.vault, rows -> {
                // Dropped when the selection changed after the tap (a row
                // unticked, deselect all, action mode closed).
                if (mAdapter == null || mAdapter.getSelectionGeneration() != generation) return;
                if (search) mAdapter.selectOnly(rows);
                else mAdapter.selectAll(rows);
                setActionModeTitle(mAdapter.getSelectedSize());
            });
        } else if (id == R.id.action_deselect_all) {
            mAdapter.deselectAll();
            setActionModeTitle(mAdapter.getSelectedSize());
        } else if (id == R.id.action_storage) {
            NavigationUtils.navigateSafe(mNavController, R.id.storage);
        } else if (id == R.id.action_receive) {
            NavigationUtils.navigateSafe(mNavController, R.id.p2p_receive);
        } else if (id == R.id.action_cloud_backup) {
            Intent intent = new Intent(mActivity, SettingsActivity.class);
            // Routing, two ways:
            //  - set up (code + folder) → the backed-up-files list (useful);
            //  - everything else       → the Backup screen, which handles the
            //    remaining states itself: a keyed user with no folder gets the
            //    "Choose backup folder" CTA, a keyless user gets the Create /
            //    "I have a recovery code" gateway (key-first gate).
            String extra = mCloudBackup.isSetUp()
                    ? SettingsActivity.EXTRA_OPEN_CLOUD_BACKUP_FILES
                    : SettingsActivity.EXTRA_OPEN_CLOUD_BACKUP;
            intent.putExtra(extra, true);
            startActivity(intent);
        }
        return true;
    }

    protected ArrayList<DownloadEntity> getSelectedItems() {
        return mAdapter.getSelectedFinishedEntities();
    }


    /**
     * Releases the postponed enter transition once the list has laid
     * out the first paging page. Two release paths:
     *
     * <ul>
     *   <li>onPreDraw — fires after the first frame's measure/layout
     *       completes, so the user sees the populated list rather
     *       than a blank window during the transition.</li>
     *   <li>Hard timeout — guards against pathological slow DB / IO
     *       on cold-start. Without it, the postponed transition could
     *       leave the user staring at a blank window for hundreds of
     *       ms if the first paging page is unusually slow.
     *       startPostponedEnterTransition is idempotent on a fragment
     *       that's already released, so racing the two paths is safe.</li>
     * </ul>
     */
    protected void handleTransitionTiming() {
        final ViewGroup parent = (ViewGroup) requireView().getParent();
        if (parent == null) {
            startPostponedEnterTransition();
            return;
        }
        parent.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                parent.getViewTreeObserver().removeOnPreDrawListener(this);
                startPostponedEnterTransition();
                return true;
            }
        });
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (isAdded()) startPostponedEnterTransition();
        }, TRANSITION_RELEASE_TIMEOUT_MS);
    }

    /** Upper bound on how long we'll keep the cold-start enter transition
     *  postponed while waiting for the first paging page to land. Picked
     *  to comfortably exceed a fast SSD-backed query (~50 ms) and a slow
     *  cold DB open (~150 ms) without leaving the user staring at a
     *  blank window if something goes wrong upstream. */
    private static final long TRANSITION_RELEASE_TIMEOUT_MS = 350L;


    /**
     * Shows a "View" button on the completion bar that opens the just-created
     * file, when the Finished event carried the produced {@link DownloadEntity}.
     * A task's output is often a different type than the active filter chip
     * (save-frame → image under a video filter, extract-audio → audio, etc.),
     * so the new item can be hidden in the list; {@code openItem} opens it
     * directly and sidesteps the filter. Hides the button when there's no
     * single artifact to show (e.g. multi-file extract passes a count).
     */
    private void offerViewAction(Object obj) {
        DownloadEntity entity = obj instanceof DownloadEntity ? (DownloadEntity) obj : null;
        if (entity != null) {
            mBottomProgressView.setActionButtonVisibility(View.VISIBLE);
            mBottomProgressView.setActionButtonText(R.string.file_view);
            mBottomProgressView.setActionButtonListener(v -> openItem(entity, null));
        } else {
            mBottomProgressView.setActionButtonVisibility(View.GONE);
        }
    }

    protected void handleTaskFinish(ServiceActions action, Object obj) {
        mShownTaskId = NO_TASK;
        mOperationActive = false;
        mListLocked = false;
        stopActionMode();

        if (action == ServiceActions.AUDIO_ENCODE) {
            mBottomProgressView.setProgress(100);
            mBottomProgressView.setTitle(R.string.task_audio_finished);
            /* The extracted audio is a different type than a video filter,
             * so it may be hidden in the list. Offer a View that opens it
             * directly, sidestepping the active filter. */
            offerViewAction(obj);
        } else if (action == ServiceActions.MAKE_GIF) {
            mBottomProgressView.setProgress(100);
            mBottomProgressView.setTitle(R.string.task_gif_finished);
            /* GifMakerTask passes the just-created entity through the
             * Finished event so we can offer a one-tap View action that
             * launches PlayerActivity directly — same shape as the
             * Vault encryption/decryption finish UIs. */
            offerViewAction(obj);
        } else if (action == ServiceActions.ERROR_AUDIO_ENCODE) {
            /* Native encoder rejected the input (jni_encoder_start
             * prepare error) — most commonly because the source has no
             * audio stream or uses a codec FFmpeg can't decode. Flip
             * the strip's title so it doesn't slide away mid-progress,
             * and pop a snackbar so the failure is actually noticed. */
            mBottomProgressView.setTitle(R.string.task_audio_failed);
            mBottomProgressView.setActionButtonVisibility(View.GONE);
            showErrorSnackbar(R.string.task_audio_failed);
        } else if (action == ServiceActions.ERROR_MAKE_GIF) {
            mBottomProgressView.setTitle(R.string.task_gif_failed);
            mBottomProgressView.setActionButtonVisibility(View.GONE);
            showErrorSnackbar(R.string.task_gif_failed);
        } else if (action == ServiceActions.CANCEL_AUDIO_ENCODE) {
            /* User-initiated cancel — brief acknowledgment in the bar
             * itself before the existing slide-down hides it. No
             * snackbar: the user just tapped Cancel, they know what
             * they did; the title flip is enough to confirm the task
             * actually stopped (vs. e.g. failing silently). Cancel
             * button hidden because there's nothing left to cancel. */
            mBottomProgressView.setTitle(R.string.task_audio_cancelled);
            mBottomProgressView.setActionButtonVisibility(View.GONE);
        } else if (action == ServiceActions.CANCEL_MAKE_GIF) {
            mBottomProgressView.setTitle(R.string.task_gif_cancelled);
            mBottomProgressView.setActionButtonVisibility(View.GONE);
        } else if (action == ServiceActions.COMPRESS) {
            mBottomProgressView.setProgress(100);
            mBottomProgressView.setTitle(R.string.task_compress_finished);
            offerViewAction(obj);
        } else if (action == ServiceActions.ERROR_COMPRESS) {
            mBottomProgressView.setTitle(R.string.task_compress_failed);
            mBottomProgressView.setActionButtonVisibility(View.GONE);
            showErrorSnackbar(R.string.task_compress_failed);
        } else if (action == ServiceActions.CANCEL_COMPRESS) {
            mBottomProgressView.setTitle(R.string.task_compress_cancelled);
            mBottomProgressView.setActionButtonVisibility(View.GONE);
        } else if (action == ServiceActions.EXTRACT) {
            /* Extracted files land in this very list (the repository feeds
             * it), so there's nothing to "View" — just report how many came
             * out and let the slide-down hide the bar. */
            int count = obj instanceof Integer ? (Integer) obj : 0;
            mBottomProgressView.setProgress(100);
            mBottomProgressView.setTitle(String.format("%s (%d)", getString(R.string.task_extract_finished), count));
            mBottomProgressView.setActionButtonVisibility(View.GONE);
        } else if (action == ServiceActions.ERROR_EXTRACT) {
            mBottomProgressView.setTitle(R.string.task_extract_failed);
            mBottomProgressView.setActionButtonVisibility(View.GONE);
            showErrorSnackbar(R.string.task_extract_failed);
        } else if (action == ServiceActions.CANCEL_EXTRACT) {
            mBottomProgressView.setTitle(R.string.task_extract_cancelled);
            mBottomProgressView.setActionButtonVisibility(View.GONE);
        } else if (action == ServiceActions.SAVE_FRAME) {
            mBottomProgressView.setProgress(100);
            mBottomProgressView.setTitle(R.string.task_frame_finished);
            /* Saved frame is an image — hidden under a video filter. Offer
             * a View that opens it directly. */
            offerViewAction(obj);
        } else if (action == ServiceActions.ERROR_SAVE_FRAME) {
            mBottomProgressView.setTitle(R.string.task_frame_failed);
            mBottomProgressView.setActionButtonVisibility(View.GONE);
            showErrorSnackbar(R.string.task_frame_failed);
        } else if (action == ServiceActions.CANCEL_SAVE_FRAME) {
            mBottomProgressView.setTitle(R.string.task_frame_cancelled);
            mBottomProgressView.setActionButtonVisibility(View.GONE);
        } else if (action == ServiceActions.ENCRYPTION) {
            setupEncryptionFinishUI((int) obj);
        } else if(action == ServiceActions.DECRYPTION) {
            setupDecryptionFinishUI((int) obj);
        }

        Animation anim = AnimationUtils.loadAnimation(getContext(), R.anim.slide_down);
        anim.setAnimationListener(new Animation.AnimationListener() {
            @Override public void onAnimationEnd(Animation a) {
                if (mBottomProgressView != null && !mOperationActive) mBottomProgressView.setVisibility(View.GONE);
            }
            @Override public void onAnimationStart(Animation a) {}
            @Override public void onAnimationRepeat(Animation a) {}
        });
        mBottomProgressView.startAnimation(anim);
    }


    protected void setupDecryptionFinishUI(int quantity) {
        boolean visible = quantity > 0;
        String tt = getResources().getQuantityString(R.plurals.complete_move_files_text, quantity, quantity);
        mBottomProgressView.setTitle(String.format("%s (%s)", getString(R.string.task_decryption_finished), tt));
        mBottomProgressView.setProgress(100);
        mBottomProgressView.setVisibility(visible ? View.VISIBLE : View.GONE);
        mBottomProgressView.setActionButtonVisibility(visible ? View.VISIBLE : View.GONE);
        if (visible) {
            mBottomProgressView.setActionButtonText(R.string.file_view);
            mBottomProgressView.setActionButtonListener(v -> startActivity(
                    BaseActivity.screenIntent(requireContext(), DownloadsActivity.class)));
        }
    }

    protected void setupEncryptionFinishUI(int quantity) {
        boolean visible = quantity > 0;
        String tt = getResources().getQuantityString(R.plurals.complete_move_files_text, quantity, quantity);
        mBottomProgressView.setTitle(String.format("%s (%s)", getString(R.string.task_encryption_finished), tt));
        mBottomProgressView.setProgress(100);
        mBottomProgressView.setVisibility(visible ? View.VISIBLE : View.GONE);
        mBottomProgressView.setActionButtonVisibility(visible ? View.VISIBLE : View.GONE);
        if (visible) {
            mBottomProgressView.setActionButtonText(R.string.file_view);
            mBottomProgressView.setActionButtonListener(v -> startActivity(
                    BaseActivity.screenIntent(requireContext(), VaultActivity.class)));
        }
    }

    /**
     * Number of single-span rows the subclass prepends via
     * {@link androidx.recyclerview.widget.ConcatAdapter} before the
     * paged DownloadItemAdapter. Used by the SpanSizeLookup so those
     * leading rows take the full grid width and the date-divider
     * lookup against the inner adapter is shifted accordingly.
     * Default 0 — overridden by {@code DownloadFragment} when its
     * incognito-in-progress header is visible.
     */
    protected int getLeadingHeaderCount() {
        return 0;
    }

    /**
     * Whether the active filter narrows the list to images only (the
     * images/GIF chips) — the one filtered view whose grid tiles carry no
     * text at all, so it renders as a denser square mosaic. Default false;
     * {@code DownloadFragment} overrides by reading its chip rail (the
     * vault has no chip rail and stays at the normal density).
     */
    protected boolean isDenseImageFilterActive() {
        return false;
    }

    /**
     * Re-runs {@link #configureRecyclerView} when a filter change crossed
     * the dense-mosaic boundary (images filter checked/unchecked in grid
     * mode). Gated on an actual transition so the chip taps that don't
     * change density (video → audio) skip the notifyDataSetChanged the
     * reconfigure implies.
     */
    protected void refreshGridDensityIfChanged() {
        if (mAdapter == null || mRecyclerView == null) {
            return;
        }
        boolean dense = mEnableGrid && isDenseImageFilterActive();
        if (dense != mDenseGrid) {
            configureRecyclerView(mAdapter, mEnableGrid);
        }
    }

    /** Running rows' progress comes from memory (LiveProgressStore), not from
     *  a row write per tick: hand the store to the adapter and rebind the
     *  progress of running rows when it moves. Call right after the adapter
     *  is created, from onCreateView. */
    protected void observeLiveProgress() {
        com.solarized.firedown.data.repository.LiveProgressStore store = mDownloadsViewModel.getLiveProgress();
        mAdapter.setLiveProgress(store);
        store.changes().observe(getViewLifecycleOwner(), v -> {
            if (mAdapter != null) mAdapter.onLiveProgressChanged();
        });
    }

    protected void configureRecyclerView(DownloadItemAdapter adapter, boolean isGrid) {
        if (mRecyclerView == null) return;

        // RecyclerView's own size doesn't depend on adapter contents (it's
        // match_parent in the layout). Telling it so skips extra measure passes.
        mRecyclerView.setHasFixedSize(true);
        // Default off-screen view cache is 2; bumping it means a quick
        // scroll-back doesn't re-bind (and re-trigger Glide loads) for the
        // rows that just left the viewport. Sized to roughly half the
        // paging page size (Preferences.LIST_LIMIT = 25) so the cache
        // typically holds the previous viewport plus a row or two of
        // headroom — past that the recycled-view pool takes over and
        // re-bind is cheap.
        mRecyclerView.setItemViewCacheSize(12);
        // A pool with room for a screenful of each row type (5 by default):
        // see DownloadItemAdapter.newRecycledViewPool. Set once — a mode
        // switch keeps the same pool.
        if (!(mRecyclerView.getRecycledViewPool() instanceof DownloadItemAdapter.RowPool)) {
            mRecyclerView.setRecycledViewPool(DownloadItemAdapter.newRecycledViewPool());
        }

        installThumbnailPreloader(adapter);

        // 1. Get or Create LayoutManager
        // Dense mode: grid + images-only filter → square bare tiles at a
        // denser span. Density there costs no information — every tile is
        // already a pure thumbnail (no title by the hide-title-for-images
        // rule; the active filter chip states the type, so no mime chip).
        boolean dense = isGrid && isDenseImageFilterActive();
        mDenseGrid = dense;
        // Field-only setter; the enableGrid(isGrid) below notifies and
        // re-resolves every view type, so the dense flag must be set first.
        adapter.setDenseImages(dense);
        if (mRecyclerView.getRecycledViewPool() instanceof DownloadItemAdapter.RowPool pool) {
            pool.setMode(dense ? DownloadItemAdapter.RowPool.MODE_DENSE
                    : isGrid ? DownloadItemAdapter.RowPool.MODE_GRID : DownloadItemAdapter.RowPool.MODE_LIST);
        }
        int spans = getResources().getInteger(dense
                ? R.integer.image_grid_dense_number
                : isGrid ? R.integer.image_grid_number : R.integer.image_list_number);

        if (mGridLayoutManager == null) {
            // If it's null or the wrong type, set a new one
            mGridLayoutManager = new GridLayoutManager(requireContext(), spans);
            mRecyclerView.setLayoutManager(mGridLayoutManager);
        } else {
            // If it exists, just update the span count
            mGridLayoutManager.setSpanCount(spans);
        }

        // Headers must span the full width so they don't sit in a single grid cell.
        // Subclasses may prepend rows via ConcatAdapter (e.g. DownloadFragment's
        // incognito-in-progress hint) — getLeadingHeaderCount() reports how many
        // such rows exist so the lookup spans them full-width and shifts the
        // adapter position when querying for date-divider headers.
        mGridLayoutManager.setSpanSizeLookup(new GridLayoutManager.SpanSizeLookup() {
            @Override
            public int getSpanSize(int position) {
                int leading = getLeadingHeaderCount();
                if (position < leading) {
                    return mGridLayoutManager.getSpanCount();
                }
                int innerPos = position - leading;
                if (innerPos < 0 || innerPos >= adapter.getItemCount()) {
                    return 1;
                }
                if (adapter.getItemViewType(innerPos) == Download.HEADER) {
                    return mGridLayoutManager.getSpanCount();
                }
                return 1;
            }
        });

        // 2. Handle Decorations — same EqualSpacingItemDecoration for
        // list and grid. List rows are 1-span, full-width; the decoration
        // gives them list_spacing on every side and halfSpacing between,
        // matching the gutter grid tiles get. Was CardViewListItemDecoration
        // for list (which only emitted top/bottom on the first/last item
        // and relied on per-card marginStart/marginEnd for horizontal
        // spacing). With the card margins removed, list items lost their
        // gutter; switching the list to EqualSpacingItemDecoration too
        // restores it without re-adding per-row layout margins.
        //
        // attachUniform, not the per-position edges: a download inserted
        // above shifts every grid tile after it into the other column
        // without a rebind, and per-position offsets stayed the old
        // column's (a tile flush with the screen edge) — the Captured
        // sheet's bug, seen there first. Same geometry, nothing to go stale.
        int spacing = getResources().getDimensionPixelSize(R.dimen.list_spacing);
        while (mRecyclerView.getItemDecorationCount() > 0) {
            mRecyclerView.removeItemDecorationAt(0);
        }

        EqualSpacingItemDecoration.attachUniform(mRecyclerView, spacing);

        // 3. Update Adapter state
        adapter.enableGrid(isGrid);
    }


    /**
     * Warms Glide's memory cache 8 items ahead of the scroll direction so
     * the FFmpeg-decoded video frames (and image / PDF / APK thumbnails)
     * for rows about to enter the viewport are already in memory by the
     * time {@code onBindViewHolder} fires. Big win for fast scroll-back
     * after a long scroll: without preloading, the original top-row
     * bitmaps have been LRU-evicted and bind has to redo the FFmpeg
     * decode.
     *
     * No-op for non-thumbnail mime types — {@link GlideHelper#preloadDownload}
     * returns null for those and the preloader skips them.
     *
     * Mirrors the BrowserOptionFragment pattern but keyed on the paging
     * adapter's {@code peek(position)} rather than {@code getCurrentList()}
     * (PagingDataAdapter doesn't expose the latter).
     */
    private void installThumbnailPreloader(DownloadItemAdapter adapter) {
        if (mRecyclerView == null || mPreloaderInstalledOn == mRecyclerView) return;

        RequestManager glide = Glide.with(this);
        RequestOptions baseOptions = new RequestOptions();

        RecyclerViewPreloader<DownloadEntity> preloader = new RecyclerViewPreloader<>(
                glide,
                new ListPreloader.PreloadModelProvider<DownloadEntity>() {
                    @NonNull
                    @Override
                    public List<DownloadEntity> getPreloadItems(int listPosition) {
                        // The RecyclerView's adapter is a ConcatAdapter whose
                        // banners come first: its positions are not the
                        // downloads adapter's (the window was shifted by the
                        // banner count).
                        int position = listPosition - getLeadingHeaderCount();
                        if (position < 0 || position >= adapter.getItemCount()) {
                            return Collections.emptyList();
                        }
                        // peek() — like get() but never triggers placeholder
                        // resolution, so it's safe from a scroll listener.
                        Object item = adapter.peek(position);
                        if (!(item instanceof DownloadEntity entity)) {
                            return Collections.emptyList();
                        }
                        // Only finished downloads have a real thumbnail to
                        // warm; in-progress / errored / queued rows render
                        // a sync mime-type drawable in the bind path.
                        if (entity.getFileStatus() != Download.FINISHED) {
                            return Collections.emptyList();
                        }
                        return Collections.singletonList(entity);
                    }

                    @Nullable
                    @Override
                    public RequestBuilder<?> getPreloadRequestBuilder(@NonNull DownloadEntity entity) {
                        RequestBuilder<?> request = GlideHelper.preloadDownload(glide, entity, baseOptions);
                        // The SAME key as the bind: into(ImageView) adds
                        // optionalCenterCrop for the thumbnail's centerCrop,
                        // and the transformation is part of the memory and
                        // disk keys — without it every preload decoded a
                        // frame the bind never used and the bind decoded its
                        // own. LOW: the rows on screen go first. (Not inside
                        // preloadDownload: the backup preview uses it uncropped.)
                        return request == null ? null
                                : request.optionalCenterCrop().priority(com.bumptech.glide.Priority.LOW);
                    }
                },
                new FixedPreloadSizeProvider<>(
                        GlideHelper.downloadThumbWidth(),
                        GlideHelper.downloadThumbHeight()),
                // 8 ahead — kept conservative on purpose. Bumping this
                // floods Glide with concurrent FFmpeg decodes during
                // fast cold-start scroll (every preload kicks a fresh
                // MediaMetadataRetriever / FFmpegThumbnailer chain),
                // and the decode contention hurts the visible bind more
                // than the prefetch helps the next viewport. A larger
                // window only pays off if Glide's decoders can finish
                // ahead of the scroll, which isn't true with FFmpeg in
                // the chain.
                8);
        mRecyclerView.addOnScrollListener(preloader);
        mPreloaderInstalledOn = mRecyclerView;
    }


    @Override
    public void onDestroyView() {
        // Drop the cached pointer to the destroyed RecyclerView before
        // BaseFocusFragment nulls mRecyclerView — otherwise this field
        // pins the dead view subtree until the fragment instance dies
        // (or until the next configureRecyclerView re-installs).
        mPreloaderInstalledOn = null;
        super.onDestroyView();
    }


    /* True while vault lock or unlock runs: those move rows out of this
     * list while it runs, so the list is dimmed and takes no input (the
     * action menu empty, Back asks to cancel) until the task ends. A GIF,
     * audio, frame or archive task only adds a file: the list stays live,
     * and only the bottom bar reports it. The lock used to apply to every
     * task and never held: the dim only painted, so taps went through it. */
    protected boolean mListLocked;

    /* Whether this action moves rows OUT of this screen's list. A vault
     * move into this list (unlock seen from Downloads, lock seen from the
     * Safe Folder) only adds rows: the bar shows it, the list stays live. */
    protected boolean locksList(ServiceActions action) {
        return action == ServiceActions.ENCRYPTION || action == ServiceActions.DECRYPTION;
    }

    /* The running task the bar shows, by RunningTask id; NO_TASK when the
     * bar shows none or the task's Finished was handled here. */
    private static final long NO_TASK = -1L;
    private long mShownTaskId = NO_TASK;

    /**
     * The bar follows TaskRepository's running task, which a screen reads
     * whenever its view comes up: a Downloads screen opened mid-task (the
     * app left and reopened, the GIF maker popped back, another activity
     * on top) shows the task's progress and Cancel, where the single-shot
     * Started never reached it. Call it after the events observer, so a
     * task's Finished is handled before the task is seen gone.
     */
    protected void observeRunningTask() {
        // A new view has a new bar: the fragment outlives its view on the
        // back stack (the GIF maker on top), and the id it kept would skip
        // handleTaskStart for the task still running.
        mShownTaskId = NO_TASK;
        mTaskViewModel.getRunningTask().observe(getViewLifecycleOwner(), task -> {
            if (task == null) {
                if (mShownTaskId != NO_TASK) {
                    onShownTaskGone();
                }
                return;
            }
            if (task.getId() != mShownTaskId) {
                mShownTaskId = task.getId();
                handleTaskStart(task.getAction());
            }
            mBottomProgressView.setProgress(task.getPercent());
        });
    }

    /* A Cancelled event comes from a screen opened for a result closing (an
     * authentication the user backed out of), not from the running task: it
     * must not unlock a list a task is still moving rows out of. */
    protected boolean isShowingRunningTask() {
        return mShownTaskId != NO_TASK;
    }

    /* The task ended and this screen never got its Finished (another screen
     * took it, or it never came): put the screen back as if it had. */
    private void onShownTaskGone() {
        mShownTaskId = NO_TASK;
        mOperationActive = false;
        if (mListLocked) {
            mListLocked = false;
            stopActionMode();
        }
        mBottomProgressView.clearAnimation();
        mBottomProgressView.setVisibility(View.GONE);
    }

    /* TaskManager runs one task at a time and the bar reports one, so a
     * second start is refused here, with a reason. The service's own count,
     * not mOperationActive: task events are single-shot, so a task that
     * finishes while another screen observes leaves this fragment's flag
     * set, and the gate would then refuse every start. A start slipping in
     * before the service counts the first is queued behind it, safely. */
    protected boolean refuseWhileTaskRuns() {
        boolean running = mTaskViewModel != null && mTaskViewModel.isTaskInFlight();
        if (running && mActivity != null) {
            Snackbar bar = makeSnackbar(mActivity.getSnackAnchorView(), R.string.task_busy,
                    mCurrentDestinationId == R.id.vault);
            // Above the task's bar, which says which task it is.
            if (mBottomProgressView != null && mBottomProgressView.getVisibility() == View.VISIBLE) {
                bar.setAnchorView(mBottomProgressView);
            }
            bar.show();
        }
        return running;
    }

    /* With the list live during a task, its last row must still scroll
     * clear of the bar laid over it. */
    protected void attachBottomBarCover() {
        if (mBottomProgressView == null) return;
        mBottomProgressView.setOnCoverChangedListener(height -> {
            if (mRecyclerView != null) RecyclerPadding.setCoverBottom(mRecyclerView, height);
        });
    }

    protected  void handleTaskStart(ServiceActions action) {
        mNotificationAction = action.getValue();
        mOperationActive = true;
        if (locksList(action)) {
            mListLocked = true;
            mRecyclerView.suppressLayout(true);
            mLCEERecyclerView.showDimView();
            mToolbar.invalidateMenu();
        }

        mBottomProgressView.clearAnimation();
        mBottomProgressView.setProgress(0);
        mBottomProgressView.setVisibility(View.VISIBLE);
        mBottomProgressView.setActionButtonVisibility(View.VISIBLE);
        mBottomProgressView.setActionButtonText(android.R.string.cancel);

        if(action == ServiceActions.ENCRYPTION) {
            mBottomProgressView.setTitle(R.string.vault_encrypting);
            mBottomProgressView.setActionButtonListener(v -> handleItemAction(IntentActions.CANCEL_ENCRYPTION, null));
        }else if(action == ServiceActions.DECRYPTION) {
            mBottomProgressView.setTitle(R.string.vault_decrypting);
            mBottomProgressView.setActionButtonListener(v -> handleItemAction(IntentActions.CANCEL_DECRYPTION, null));
        }else if(action == ServiceActions.AUDIO_ENCODE){
            mBottomProgressView.setTitle(R.string.download_saving_audio);
            mBottomProgressView.setActionButtonListener(v -> handleItemAction(IntentActions.DOWNLOAD_CANCEL_AUDIO_ENCODE, null));
        }else if(action == ServiceActions.MAKE_GIF){
            mBottomProgressView.setTitle(R.string.download_saving_gif);
            mBottomProgressView.setActionButtonListener(v -> handleItemAction(IntentActions.DOWNLOAD_CANCEL_MAKE_GIF, null));
        }else if(action == ServiceActions.COMPRESS){
            mBottomProgressView.setTitle(R.string.download_saving_compress);
            mBottomProgressView.setActionButtonListener(v -> handleItemAction(IntentActions.DOWNLOAD_CANCEL_COMPRESS, null));
        }else if(action == ServiceActions.EXTRACT){
            mBottomProgressView.setTitle(R.string.download_saving_extract);
            mBottomProgressView.setActionButtonListener(v -> handleItemAction(IntentActions.DOWNLOAD_CANCEL_EXTRACT, null));
        }else if(action == ServiceActions.SAVE_FRAME){
            mBottomProgressView.setTitle(R.string.download_saving_frame);
            mBottomProgressView.setActionButtonListener(v -> handleItemAction(IntentActions.DOWNLOAD_CANCEL_SAVE_FRAME, null));
        }

        hintIfNotificationsOff(action);
    }

    /* A task keeps going after the user leaves, with its progress and Cancel
     * in a notification; with the app's notifications off, nobody sees it.
     * Said once per install, and not for a frame grab, which takes a second. */
    private void hintIfNotificationsOff(ServiceActions action) {
        if (mActivity == null || action == ServiceActions.SAVE_FRAME) {
            return;
        }
        if (AppNotifications.enabled(mActivity)) {
            return;
        }
        if (!AppNotifications.claimTaskHint(mActivity)) {
            return;
        }
        Snackbar bar = makeSnackbar(mActivity.getSnackAnchorView(),
                R.string.task_notifications_off, mCurrentDestinationId == R.id.vault);
        bar.setDuration(NOTIFICATIONS_HINT_MS);
        bar.setAnchorView(mBottomProgressView);
        bar.setAction(R.string.navigation_settings, v -> {
            // Activity-parented: the tap can outlive the fragment.
            if (mActivity == null) {
                return;
            }
            AppNotifications.openSettings(mActivity);
        });
        bar.show();
    }

    protected void stopActionMode() {
        mActionModeEnabled = false;
        if (mLCEERecyclerView != null) mLCEERecyclerView.hideDimView();
        if (mRecyclerView != null) mRecyclerView.suppressLayout(false);
        if (mAdapter != null) {
            mAdapter.clearSelected();
            mAdapter.setActionMode(false);
        }
        resumeSearchBar();   // a selection among search results: back to them
        if (isSearchActive()) mToolbar.setTitle("");
        else mToolbar.setTitle(mDestinationTitle);
        mToolbar.invalidateMenu();
    }


    /** A row ticked or unticked while selecting. */
    protected void toggleSelected(int position) {
        mAdapter.setSelected(position);
        setActionModeTitle(mAdapter.getSelectedSize());
        dropWhatIsNoResult();
    }

    /**
     * In a search, after every tick: a row touched may be from the list the
     * results were about to replace. It would stay selected, unseen, for
     * Delete to take. Nothing left ends the selection.
     */
    private void dropWhatIsNoResult() {
        if (!isSearchActive()) return;
        int round = mSelectionRound;
        mDownloadsViewModel.listRows(mCurrentDestinationId == R.id.vault, rows -> {
            if (mAdapter == null || !mActionModeEnabled || mListLocked || round != mSelectionRound) return;
            if (!mAdapter.retainSelected(rows)) return;
            if (mAdapter.isSelectedEmpty()) stopActionMode();
            else setActionModeTitle(mAdapter.getSelectedSize());
        });
    }

    /** Counts selections, so an answer for an earlier one is ignored. */
    private int mSelectionRound;

    protected void startActionMode(int position) {
        mActionModeEnabled = true;
        mSelectionRound++;
        if (isSearchActive()) {
            // The results settle first (typing is debounced): "Select all" is
            // the search on screen, and the field no longer changes it.
            mDownloadsViewModel.flushSearch();
            suspendSearchBar();
        }
        mAdapter.setActionMode(true);
        mAdapter.setSelected(position);
        dropWhatIsNoResult();
        setActionModeTitle(mAdapter.getSelectedSize());
        mToolbar.invalidateMenu();
    }

    /**
     * missing method: Displays the bottom progress view with an entrance animation.
     */
    protected void showBottomProgress(String title) {
        if (mBottomProgressView != null) {
            mBottomProgressView.setTitle(title);
            mBottomProgressView.setProgress(0);
            mBottomProgressView.setVisibility(View.VISIBLE);
        }
    }


    /**
     * Helper to safely get the first visible item position, preventing NullPointerExceptions.
     */
    protected int getFirstVisiblePosition() {
        if (mRecyclerView != null) {
            RecyclerView.LayoutManager layoutManager = mRecyclerView.getLayoutManager();
            if (layoutManager instanceof GridLayoutManager) {
                return ((GridLayoutManager) layoutManager).findFirstVisibleItemPosition();
            }
        }
        return RecyclerView.NO_POSITION;
    }
}