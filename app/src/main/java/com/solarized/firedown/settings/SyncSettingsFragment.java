package com.solarized.firedown.settings;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.format.DateUtils;
import android.text.TextUtils;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.drawable.DrawableCompat;
import androidx.preference.Preference;
import androidx.preference.PreferenceCategory;
import androidx.preference.PreferenceScreen;
import androidx.preference.SwitchPreferenceCompat;
import androidx.work.WorkInfo;
import androidx.navigation.NavBackStackEntry;
import androidx.navigation.NavController;
import androidx.navigation.fragment.NavHostFragment;
import androidx.work.WorkManager;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;
import com.google.android.material.snackbar.Snackbar;
import com.solarized.firedown.AppLock;
import com.solarized.firedown.BuildConfig;
import com.solarized.firedown.Preferences;
import com.solarized.firedown.R;
import com.solarized.firedown.StoragePaths;
import com.solarized.firedown.phone.fragments.P2pScanFragment;
import com.solarized.firedown.sync.BackupPlaces;
import com.solarized.firedown.sync.BackupStores;
import com.solarized.firedown.sync.CloudBackupManager;
import com.solarized.firedown.sync.FolderStore;
import com.solarized.firedown.sync.SyncManager;
import com.solarized.firedown.sync.SyncSecrets;
import com.solarized.firedown.sync.VaultBackupWorker;
import com.solarized.firedown.sync.crypto.SyncIdentity;
import com.solarized.firedown.ui.SecureDialogBuilder;
import com.solarized.firedown.utils.NavigationUtils;
import com.solarized.firedown.utils.QrCodes;
import com.solarized.firedown.utils.Utils;

import java.io.File;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;

import javax.inject.Inject;

import dagger.hilt.android.AndroidEntryPoint;

/**
 * Settings → Backup. Encrypted copies of downloads, and bookmarks, in a place
 * of the user's choosing ({@link CloudBackupManager}, {@link SyncManager}).
 *
 * <p><b>Setting up</b> is one button: choose the place, then the app looks for
 * a backup already there. One found is opened with its recovery code; none
 * means a new code, shown once with an "I've saved it" gate. So nobody is
 * asked for a code before there is something it opens, and a new phone needs
 * nothing but the same place. A process that dies between the steps leaves a
 * place with no code, and the same button goes on from there.
 *
 * <p>The card binds {@link CloudBackupManager#lastStatus()} at once and the
 * fresh read updates it in place. The manager keeps only successful reads, so
 * a place that stopped answering is remembered here ({@link #mLastLoaded}).
 */
@AndroidEntryPoint
public class SyncSettingsFragment extends BasePreferenceFragment
        implements Preference.OnPreferenceClickListener {

    @Inject
    SyncManager mSyncManager;

    @Inject
    AppLock mAppLock;

    @Inject
    CloudBackupManager mCloudBackup;

    private CloudStatusPreference mStatus;
    private Preference mFiles;
    /** Where the backup is; a tap changes it. */
    private Preference mFolderRow;
    private Preference mDeleteDoor;
    private SwitchPreferenceCompat mAutoSwitch;
    private SwitchPreferenceCompat mBookmarksSwitch;
    private Preference mShowCode;
    private PreferenceCategory mUseGroup;
    private PreferenceCategory mAutoGroup;
    private PreferenceCategory mDeleteGroup;

    /** True while a transfer is running, so a usage refresh doesn't clobber the
     *  live "Transfer in progress…" status. */
    private boolean mTransferActive;

    /**
     * The latest {@link CloudBackupManager#loadStatus} answer this screen
     * received, reachable or not. {@link CloudBackupManager#lastStatus()} keeps
     * only SUCCESSFUL reads, so the folder-lost fact lives here; cleared
     * whenever the manager forgets its own cache (a new folder, an erase, a
     * code swap) so a stale "lost" can't outlive the folder that was lost.
     */
    @Nullable
    private CloudBackupManager.Status mLastLoaded;

    /** Shown while the picked place is checked or looked into. */
    @Nullable
    private Snackbar mCheckingSnackbar;
    /** One look at a time: a second answer would open a second dialog. */
    private boolean mLooking;
    /** The scanner was opened from "There is a backup here". */
    private boolean mScanningForFound;
    /** The new code's dialog, which waits for "I've saved it". */
    private AlertDialog mNewCode;

    /** Last bookmark-sync state seen, so the failure snackbar fires only on a
     *  fresh SYNCING -> ERROR transition (not on every entry with a stale
     *  error). Ported from the retired focused Bookmarks screen. */
    private int mSyncState = SyncManager.STATE_OFF;

    /** SAF "create document" for exporting the recovery code to a text file. */
    private final ActivityResultLauncher<String> mExportCodePicker =
            registerForActivityResult(new ActivityResultContracts.CreateDocument("text/plain"),
                    this::onExportFilePicked);

    /**
     * SAF "open document tree" — the backup folder picker. The user picks ANY
     * folder the system offers (a cloud account via its documents provider,
     * the SD card, the phone); a write check runs on it, then the app takes a
     * persistable read+write grant and keeps everything under
     * {@code <picked>/Firedown Backup/<account>/}. The same launcher serves
     * first choice, change and re-choose-after-lost.
     */
    private final ActivityResultLauncher<Uri> mFolderPicker =
            registerForActivityResult(new ActivityResultContracts.OpenDocumentTree(),
                    this::onFolderPicked);

    /**
     * A removable volume's OWN picker intent
     * ({@code StorageVolume.createOpenDocumentTreeIntent()}, API 29+): the
     * same ACTION_OPEN_DOCUMENT_TREE pre-pointed at the card, so its result
     * is the same tree grant and lands in the same {@link #onFolderPicked}.
     */
    private final ActivityResultLauncher<Intent> mVolumePicker =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(),
                    result -> onFolderPicked(result.getResultCode() == Activity.RESULT_OK
                            && result.getData() != null ? result.getData().getData() : null));

    @Override
    public void onViewCreated(@NonNull View view, Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        // A recovery code scanned off another device's QR comes back through this
        // fragment's own back-stack entry — see observeScanResult. Registered
        // here (not lazily when the scanner opens) so the result still lands
        // after a process death or config change while the scanner was up.
        observeScanResult();
        // The "Where to back up" sheet's pick, the same mechanism and for the
        // same reason (a pick made just before a rotation still lands).
        observePlaceResult();
        observeServerResult();
        // Live status: while a backup/restore runs, the hero caption reads
        // "Transfer in progress…" instead of the static usage.
        WorkManager.getInstance(requireContext().getApplicationContext())
                .getWorkInfosByTagLiveData(CloudBackupManager.WORK_TAG)
                .observe(getViewLifecycleOwner(), infos -> {
                    boolean active = false;
                    if (infos != null) {
                        for (WorkInfo wi : infos) {
                            WorkInfo.State s = wi.getState();
                            // RUNNING always counts (backup or restore, both are
                            // transfers). ENQUEUED counts only for IDENTIFIED
                            // backups: a legacy pre-tag WorkSpec parked in retry
                            // backoff is not transferring anything — it held
                            // "Transfer in progress…" on this screen for hours
                            // with no actual transfer (on-device ghost).
                            if (s == WorkInfo.State.RUNNING
                                    || (s == WorkInfo.State.ENQUEUED && hasBackupTag(wi)
                                            && !VaultBackupWorker.isWaiting(wi))) {
                                active = true;
                                break;
                            }
                        }
                    }
                    // Only react to a TRANSITION: this LiveData also emits on
                    // every worker progress tick, and an unconditional
                    // updateState() here re-read the folder per percent — the
                    // idle→active and active→idle edges are the only ones that
                    // change what this screen shows.
                    if (active != mTransferActive) {
                        mTransferActive = active;
                        updateState();
                    }
                });
        // A bookmark sync that fails while this screen is open (a toggle-on run
        // OR a background run) surfaces a snackbar, gated on SYNCING -> ERROR so
        // a stale error on entry shows nothing (ported from the retired
        // BookmarksSyncFragment).
        mSyncManager.observeState().observe(getViewLifecycleOwner(), state -> {
            int next = state == null ? SyncManager.STATE_OFF : state;
            if (next == SyncManager.STATE_ERROR && mSyncState == SyncManager.STATE_SYNCING) {
                snackbar(getString(R.string.settings_sync_failed));
            }
            if (next != mSyncState) {
                mSyncState = next;
                updateState(); // reflect a finished sync in the last-synced summary
            }
        });
    }

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        super.onCreatePreferences(savedInstanceState, rootKey);

        setPreferencesFromResource(R.xml.settings_sync, rootKey);

        mStatus = findPreference(Preferences.SETTINGS_CLOUD_BACKUP_STATUS);
        mFiles = findPreference(Preferences.SETTINGS_CLOUD_BACKUP_FILES);
        mFolderRow = findPreference(Preferences.SETTINGS_CLOUD_BACKUP_FOLDER);
        mDeleteDoor = findPreference(Preferences.SETTINGS_CLOUD_DELETE);
        mAutoSwitch = findPreference(Preferences.CLOUD_BACKUP_AUTO);
        mBookmarksSwitch = findPreference(Preferences.SYNC_ENABLED);
        mShowCode = findPreference(Preferences.SETTINGS_SYNC_SHOW_CODE);
        mUseGroup = findPreference(Preferences.SETTINGS_CLOUD_GROUP_USE);
        mAutoGroup = findPreference(Preferences.SETTINGS_CLOUD_GROUP_AUTO);
        mDeleteGroup = findPreference(Preferences.SETTINGS_CLOUD_GROUP_DELETE);

        if (mFiles != null) {
            mFiles.setOnPreferenceClickListener(this);
        }
        if (mFolderRow != null) {
            mFolderRow.setOnPreferenceClickListener(this);
        }
        if (mDeleteDoor != null) {
            mDeleteDoor.setOnPreferenceClickListener(this);
        }
        if (mAutoSwitch != null) {
            mAutoSwitch.setOnPreferenceChangeListener((pref, newValue) -> {
                mCloudBackup.setAutomatic(Boolean.TRUE.equals(newValue));
                updateState();
                return false;
            });
        }
        if (mBookmarksSwitch != null) {
            // Never let the switch self-persist — SyncManager owns SYNC_ENABLED
            // and the switch is re-synced from isEnabled() in updateState().
            mBookmarksSwitch.setOnPreferenceChangeListener((pref, newValue) -> {
                boolean want = Boolean.TRUE.equals(newValue);
                if (want) {
                    // The switch is disabled until there is a code and a
                    // place, so this cannot fail here.
                    mSyncManager.enable();
                } else {
                    mSyncManager.disable();
                    snackbar(getString(R.string.settings_sync_signed_out));
                }
                updateState();
                return false;
            });
        }
        if (mShowCode != null) {
            mShowCode.setOnPreferenceClickListener(this);
        }
        tintIcons();
        updateState();
        addDebugAccountIdRow();
    }

    @Override
    public void onResume() {
        super.onResume();
        // Bookmark sync can be toggled on its focused screen, and a backup /
        // restore / delete elsewhere can change usage — refresh rows + hero on
        // every return. A manager that forgot its cache (an erase, a code swap)
        // is the signal that OUR last answer is about a different folder/account
        // too, so it goes with it.
        if (mCloudBackup.lastStatus() == null) {
            mLastLoaded = null;
        }
        updateState();
        showNewCode();
    }

    @Override
    public void onDestroyView() {
        if (mNewCode != null) {
            mNewCode.dismiss(); // shown again by onResume until it is saved
            mNewCode = null;
        }
        super.onDestroyView();
    }

    @Override
    public void onDestroy() {
        if (isRemoving() || requireActivity().isFinishing()) {
            mCloudBackup.forgetWaiting();
        }
        super.onDestroy();
    }

    @Override
    public boolean onPreferenceClick(Preference preference) {
        String key = preference.getKey();
        switch (key) {
            case Preferences.SETTINGS_CLOUD_BACKUP_FOLDER -> changeFolder();
            case Preferences.SETTINGS_CLOUD_BACKUP_FILES ->
                    NavigationUtils.navigateSafe(mNavController, R.id.action_sync_to_files);
            case Preferences.SETTINGS_CLOUD_DELETE ->
                    NavigationUtils.navigateSafe(mNavController, R.id.action_sync_to_delete);
            case Preferences.SETTINGS_SYNC_SHOW_CODE -> showCodeChoices();
        }
        return true;
    }

    /** Shows what there is: the card alone until the backup is set up. */
    private void updateState() {
        boolean setUp = mCloudBackup.isSetUp();
        boolean on = mSyncManager.isEnabled();
        if (mAutoSwitch != null) {
            mAutoSwitch.setChecked(mCloudBackup.isAutomatic());
            mAutoSwitch.setSummary(mCloudBackup.waitsForWifi()
                    ? R.string.backup_auto_wifi : R.string.backup_auto_local);
        }
        if (mBookmarksSwitch != null) {
            mBookmarksSwitch.setChecked(on);
            mBookmarksSwitch.setSummary(on ? lastSyncedSummary()
                    : getString(R.string.settings_sync_switch_summary));
        }
        if (mShowCode != null) {
            // A code made before this phone had a place is still the user's.
            mShowCode.setVisible(mCloudBackup.hasAccount());
        }
        if (mFiles != null) {
            mFiles.setVisible(setUp);
        }
        setGroupVisible(mUseGroup, mCloudBackup.hasAccount());
        setGroupVisible(mAutoGroup, setUp);
        setGroupVisible(mDeleteGroup, setUp);
        updateStatus(setUp);
    }

    private static void setGroupVisible(@Nullable PreferenceCategory group, boolean visible) {
        if (group != null) {
            group.setVisible(visible);
        }
    }

    /** What is known at once, then the fresh read. */
    private void updateStatus(boolean setUp) {
        if (mStatus == null) {
            return;
        }
        mStatus.setActive(mTransferActive);
        showStatus(setUp, knownStatus());
        if (!setUp) {
            return;
        }
        mCloudBackup.loadStatus(status -> {
            if (!isAdded() || mStatus == null) {
                return;
            }
            mLastLoaded = status;
            showStatus(status.setUp, status);
        });
    }

    private void showStatus(boolean setUp, @Nullable CloudBackupManager.Status status) {
        boolean lost = setUp && status != null && status.setUp && !status.reachable;
        mStatus.setPlace(mCloudBackup.place(), mCloudBackup.isCloudApp(), mCloudBackup.isOnPhone());
        mStatus.setProvider(mCloudBackup.providerLabel(), mCloudBackup.locationLabel());
        mStatus.setSetUp(setUp);
        mStatus.setReachable(!lost);
        mStatus.setUsage(status != null ? status.fileCount : mCloudBackup.lastKnownFileCount(),
                status != null ? status.totalBytes : mCloudBackup.lastKnownTotalBytes());
        // Lost, the card's own button changes the place.
        applyFolderRow(setUp && !lost);
        if (mFiles != null) {
            mFiles.setSummary(lost ? lastSeenSummary()
                    : getString(R.string.settings_cloud_backup_files_summary));
        }
        if (!setUp) {
            mStatus.setActions(R.string.backup_hero_setup_cta, this::setUpBackup, 0, null);
        } else if (!lost) {
            mStatus.setActions(0, null, 0, null);
        } else if (mCloudBackup.usesServer()) {
            mStatus.setActions(R.string.webdav_reconnect_cta, this::openServer,
                    R.string.backup_choose_place, this::showPlaceChooser);
        } else {
            mStatus.setActions(R.string.backup_try_again, this::tryAgain,
                    R.string.backup_choose_place, this::showPlaceChooser);
        }
    }

    /** Asks the place again; the card says so until it answers. */
    private void tryAgain() {
        View view = getView();
        if (view != null) {
            showChecking(view, R.string.folder_backup_checking);
        }
        mCloudBackup.loadStatus(status -> {
            hideChecking();
            if (isAdded() && mStatus != null) {
                mLastLoaded = status;
                showStatus(status.setUp, status);
            }
        });
    }

    /** "Last seen: 14 files, 854 MB", or nothing when it never answered. */
    @Nullable
    private String lastSeenSummary() {
        int files = mCloudBackup.lastKnownFileCount();
        long bytes = mCloudBackup.lastKnownTotalBytes();
        if (files < 0 || bytes < 0) {
            return null;
        }
        return getString(R.string.backup_last_seen,
                getResources().getQuantityString(
                        R.plurals.settings_cloud_backup_file_count, files, files),
                Utils.getFileSize(bytes));
    }

    /** Which kind of place the folder row's glyph shows now (null = the
     *  XML's), so the icon is swapped only when the kind changes. */
    @Nullable
    private BackupStores.Place mFolderRowPlace;

    private void applyFolderRow(boolean show) {
        if (mFolderRow == null) {
            return;
        }
        mFolderRow.setVisible(show);
        if (!show) {
            return;
        }
        BackupStores.Place place = mCloudBackup.place();
        if (mFolderRowPlace != place) {
            // Only on a change: setIcon rebinds the row, and this runs twice
            // per screen update. Tinted like every other settings icon
            // (tintIcons ran at inflate, before this drawable existed).
            mFolderRowPlace = place;
            mFolderRow.setIcon(switch (place) {
                case WEBDAV -> R.drawable.dns_24;
                case S3 -> R.drawable.database_24;
                default -> R.drawable.folder_24;
            });
            Drawable icon = mFolderRow.getIcon();
            if (icon != null) {
                DrawableCompat.setTint(icon, MaterialColors.getColor(requireContext(),
                        android.R.attr.textColorSecondary, 0));
            }
        }
        // A bucket is named with its provider ("photos · S3 · Backblaze B2"):
        // a bucket name alone does not say where it lives.
        mFolderRow.setSummary(switch (place) {
            case WEBDAV -> getString(R.string.webdav_folder_row, mCloudBackup.locationLabel());
            case S3 -> getString(R.string.s3_folder_row, mCloudBackup.locationLabel(),
                    mCloudBackup.providerLabel());
            default -> Utils.capitalize(mCloudBackup.locationLabel());
        });
    }

    /**
     * The status to paint before the fresh read lands: this screen's own last
     * answer when it has one (it may say LOST, which the manager's cache never
     * does), else the manager's last successful snapshot.
     */
    @Nullable
    private CloudBackupManager.Status knownStatus() {
        if (mLastLoaded != null) {
            return mLastLoaded;
        }
        return mCloudBackup.lastStatus();
    }

    /** The place first; with a place and no code (left half-way), on from
     *  there. */
    private void setUpBackup() {
        if (mCloudBackup.hasFolder() && !mCloudBackup.hasAccount()) {
            lookForBackup(null);
        } else {
            showPlaceChooser();
        }
    }

    /**
     * The place is chosen and answers; whether there is a backup in it decides
     * what comes next, also for a phone that has a code: the backup there may
     * be another phone's.
     */
    private void onPlaceSet() {
        mLastLoaded = null;
        updateState();
        lookForBackup(null);
    }

    /** {@code code} is one just scanned, put in the field. */
    private void lookForBackup(@Nullable String code) {
        View view = getView();
        if (mLooking || view == null) {
            return;
        }
        mLooking = true;
        boolean hadCode = mCloudBackup.hasAccount();
        showChecking(view, R.string.backup_looking);
        mCloudBackup.findBackups(found -> {
            mLooking = false;
            hideChecking();
            if (!isAdded() || getView() == null || mCloudBackup.hasAccount() != hadCode) {
                return;
            }
            if (hadCode && (!found.looked || found.ours || found.accounts.isEmpty()
                    || found.accounts.equals(mSharedPreferences.getStringSet(
                            Preferences.CLOUD_BACKUP_OTHERS, null)))) {
                onSetUpComplete();
            } else if (!found.looked) {
                // Not "none": a new backup started now would hide the old one.
                Snackbar.make(getView(), getString(R.string.backup_look_failed,
                                mCloudBackup.providerLabel()), Snackbar.LENGTH_INDEFINITE)
                        .setAction(R.string.backup_try_again, v -> lookForBackup(code))
                        .show();
            } else if (found.accounts.isEmpty()) {
                createCode();
            } else {
                showFound(found.accounts, code);
            }
        });
    }

    private void showFound(@NonNull Set<String> accounts, @Nullable String code) {
        View view = getLayoutInflater().inflate(R.layout.dialog_backup_found, null);
        TextView message = view.findViewById(R.id.found_message);
        String found = Utils.capitalize(
                getString(R.string.backup_found_message, mCloudBackup.locationLabel()));
        message.setText(mCloudBackup.hasAccount()
                ? found + "\n\n" + getString(R.string.backup_found_replaces) : found);
        TextInputLayout layout = view.findViewById(R.id.found_code_layout);
        TextInputEditText field = view.findViewById(R.id.found_code);
        if (code != null) {
            field.setText(code);
        }
        AlertDialog dialog = new SecureDialogBuilder(requireContext())
                .setTitle(R.string.backup_found_title)
                .setView(view)
                .create();
        view.findViewById(R.id.found_open).setOnClickListener(v -> {
            String typed = field.getText() == null ? "" : field.getText().toString().trim();
            if (!mSyncManager.looksLikeRecoveryCode(typed)) {
                layout.setError(getString(R.string.settings_sync_link_bad));
                return;
            }
            if (!CloudBackupManager.opens(typed, accounts)) {
                layout.setError(getString(R.string.backup_found_wrong));
                return;
            }
            dialog.dismiss();
            mCloudBackup.forgetCachedStatus();
            mLastLoaded = null;
            mSyncManager.linkWithCode(typed, ok -> {
                if (!isAdded()) {
                    return;
                }
                if (!ok) {
                    snackbar(getString(R.string.settings_sync_link_bad));
                    return;
                }
                mSharedPreferences.edit().putBoolean(Preferences.CLOUD_BACKUP_OFFER_RESTORE, true).apply();
                onSetUpComplete();
                NavigationUtils.navigateSafe(mNavController, R.id.action_sync_to_files);
            });
        });
        view.findViewById(R.id.found_scan).setOnClickListener(v -> {
            dialog.dismiss();
            openRecoveryCodeScanner(true);
        });
        view.findViewById(R.id.found_new).setOnClickListener(v -> {
            dialog.dismiss();
            mSharedPreferences.edit().putStringSet(Preferences.CLOUD_BACKUP_OTHERS, accounts).apply();
            createCode();
        });
        dialog.show();
    }

    private void onSetUpComplete() {
        updateState();
        mCloudBackup.onSetUp(started -> {
            if (started > 0 && isAdded()) {
                snackbar(getString(R.string.cloud_backup_started));
            }
        });
    }

    private void showChecking(@NonNull View view, int text) {
        hideChecking();
        mCheckingSnackbar = Snackbar.make(view, text, Snackbar.LENGTH_INDEFINITE);
        mCheckingSnackbar.show();
    }

    private void hideChecking() {
        if (mCheckingSnackbar != null) {
            mCheckingSnackbar.dismiss();
            mCheckingSnackbar = null;
        }
    }

    /**
     * The folder row's tap. A folder that HOLDS files confirms first, because
     * the change is not what it looks like: nothing moves, the old folder
     * keeps its files under the same code, and they leave the Backups list
     * until that folder is chosen again (restore them first to bring them
     * along). That consequence used to live only in CLAUDE.md; it belongs at
     * the decision. An empty folder, or one never read, goes straight to the
     * chooser.
     */
    private void changeFolder() {
        CloudBackupManager.Status known = knownStatus();
        int files = known != null && known.fileCount >= 0
                ? known.fileCount : mCloudBackup.lastKnownFileCount();
        if (files <= 0) {
            showPlaceChooser();
            return;
        }
        new SecureDialogBuilder(requireContext())
                .setTitle(R.string.folder_backup_change_title)
                .setMessage(getString(R.string.folder_backup_change_message,
                        mCloudBackup.locationLabel()))
                .setPositiveButton(R.string.backup_choose_place,
                        (dialog, which) -> showPlaceChooser())
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    /** One card per kind of place ({@link BackupPlacesSheetDialogFragment}).
     *  The pick comes back through {@link #observePlaceResult}: the system
     *  pickers are registered here. */
    private void showPlaceChooser() {
        NavigationUtils.navigateSafe(mNavController, R.id.action_sync_to_places);
    }

    /**
     * The place picked in the sheet, delivered to this fragment's own
     * back-stack entry (the scanner's pattern, {@link #observeScanResult}).
     * Consumed with {@code set(null)}, never {@code remove()}, which would
     * detach this LiveData from the handle. Handled on the next frame: the
     * sheet hands the pick over from inside its own pop, and the WebDAV and
     * S3 branches navigate.
     */
    private void observePlaceResult() {
        NavBackStackEntry entry = NavHostFragment.findNavController(this).getCurrentBackStackEntry();
        if (entry == null) {
            return;
        }
        entry.getSavedStateHandle()
                .getLiveData(BackupPlacesSheetDialogFragment.RESULT, (Integer) null)
                .observe(getViewLifecycleOwner(), place -> {
                    if (place == null) {
                        return;
                    }
                    entry.getSavedStateHandle().set(BackupPlacesSheetDialogFragment.RESULT,
                            (Integer) null);
                    View view = getView();
                    if (view != null) {
                        view.post(() -> openPlace(place));
                    }
                });
    }

    private void openPlace(int place) {
        Context context = getContext();
        if (context == null || !isAdded()) {
            return;
        }
        switch (place) {
            case BackupPlacesSheetDialogFragment.PLACE_SERVER -> openServer();
            case BackupPlacesSheetDialogFragment.PLACE_VOLUME -> {
                // Asked again here: a card pulled since the sheet opened
                // falls back to the plain picker.
                BackupPlaces.Volume volume = BackupPlaces.removable(context);
                if (volume == null) {
                    launchPicker(null, null);
                    return;
                }
                String label = TextUtils.isEmpty(volume.label)
                        ? getString(R.string.folder_backup_provider_sd) : volume.label;
                launchPicker(volume.intent, volume.intent != null
                        ? null : getString(R.string.folder_backup_place_volume_sub, label));
            }
            // Cloud and "Somewhere else" open the plain picker with no toast:
            // for cloud the sheet's guide page showed the ☰ a moment ago.
            default -> launchPicker(null, null);
        }
    }

    /** The server page, on the kind in use and filled in from what is saved. */
    private void openServer() {
        NavigationUtils.navigateSafe(mNavController, R.id.action_sync_to_server);
    }

    /** A server accepted the sign-in and is the place now. */
    private void observeServerResult() {
        NavBackStackEntry entry = NavHostFragment.findNavController(this).getCurrentBackStackEntry();
        if (entry == null) {
            return;
        }
        entry.getSavedStateHandle()
                .getLiveData(ServerConnectFragment.RESULT, (Boolean) null)
                .observe(getViewLifecycleOwner(), connected -> {
                    if (connected == null) {
                        return;
                    }
                    entry.getSavedStateHandle().set(ServerConnectFragment.RESULT, (Boolean) null);
                    View view = getView();
                    if (view != null) {
                        view.post(this::onPlaceSet);
                    }
                });
    }

    /**
     * Opens the system folder picker: a volume's own intent when the chooser
     * row carried one (the picker opens on the card), else the plain picker
     * pre-pointed at the current folder when there is one (a hint the picker
     * is free to ignore). {@code hint} is toasted as the picker opens, for
     * the one row that needs it there: a removable volume with no picker
     * intent of its own (before API 29), found under the picker's ☰.
     */
    private void launchPicker(@Nullable Intent intent, @Nullable String hint) {
        try {
            if (intent != null) {
                mVolumePicker.launch(intent);
            } else {
                mFolderPicker.launch(mCloudBackup.folderStore().treeUri());
            }
        } catch (ActivityNotFoundException e) {
            snackbar(getString(R.string.folder_backup_pick_unavailable));
            return;
        }
        Context context = getContext();
        if (hint != null && context != null) {
            Toast.makeText(context, hint, Toast.LENGTH_LONG).show();
        }
    }

    /**
     * The folder picker's result, GUARDED: a tree that is the app's own
     * download directory or anything under it (the phone's
     * {@code Download/Firedown}, which also holds the {@code backup/} folder
     * the download-list mirror writes — a folder literally named backup, the
     * natural wrong pick) is a second copy on the same storage as the
     * originals. It survives a deleted file and not a lost phone, which is
     * what the feature is for, so the pick is questioned once: choose another
     * (back to the picker) or use it anyway (adopted like any other). The
     * guard knows only the external-storage provider's paths; a cloud
     * provider's tree has no path and is never questioned.
     */
    private void onFolderPicked(@Nullable Uri treeUri) {
        if (treeUri == null) {
            return; // user backed out of the picker
        }
        Context context = getContext();
        if (context == null) {
            return;
        }
        File downloads = new File(StoragePaths.getDownloadPath(context));
        if (FolderStore.treeIsWithin(treeUri, downloads)) {
            String label = FolderStore.treePathLabel(treeUri);
            if (TextUtils.isEmpty(label)) {
                label = downloads.getName();
            }
            new SecureDialogBuilder(context)
                    .setTitle(R.string.folder_backup_guard_title)
                    .setMessage(getString(R.string.folder_backup_guard_message, label))
                    .setPositiveButton(R.string.folder_backup_guard_choose_other,
                            (dialog, which) -> showPlaceChooser())
                    .setNegativeButton(R.string.folder_backup_guard_use_anyway,
                            (dialog, which) -> adoptPickedFolder(treeUri))
                    .show();
            return;
        }
        adoptPickedFolder(treeUri);
    }

    /**
     * Adopts a picked tree once it passes the write check
     * ({@link CloudBackupManager#checkAndAdoptFolder}): a folder the provider
     * will not let us create, write and delete in is refused HERE, at the
     * choice, instead of surfacing as the first backup failing later. On
     * success the store takes the persistable grant and remembers the tree;
     * the cached status is about the PREVIOUS folder, so this screen's own
     * last answer is dropped before the re-read, and the hero rebinds from
     * the fresh listing (a folder that already holds this account's backups,
     * a reinstall pointed back at its Drive folder, lists them straight
     * away). The adopt happens in the manager, so a pick still lands if the
     * user left this screen while the check ran.
     */
    private void adoptPickedFolder(@NonNull Uri treeUri) {
        View view = getView();
        if (view != null) {
            showChecking(view, R.string.folder_backup_checking);
        }
        mCloudBackup.checkAndAdoptFolder(treeUri, adopted -> {
            hideChecking();
            if (!isAdded()) {
                return;
            }
            if (!adopted) {
                showUnwritable(treeUri);
                return;
            }
            boolean hadCode = mCloudBackup.hasAccount();
            onPlaceSet();
            String provider = mCloudBackup.providerLabel();
            if (hadCode && !TextUtils.isEmpty(provider)) {
                snackbar(getString(R.string.folder_backup_folder_set, provider));
            }
        });
    }

    /** The write check refused the pick: say where, and offer the chooser
     *  again. The current folder, if any, was left as it was. */
    private void showUnwritable(@NonNull Uri treeUri) {
        String where = mCloudBackup.folderStore().providerLabelOf(treeUri);
        new SecureDialogBuilder(requireContext())
                .setTitle(R.string.folder_backup_unwritable_title)
                .setMessage(getString(R.string.folder_backup_unwritable_message, where))
                .setPositiveButton(R.string.folder_backup_guard_choose_other,
                        (dialog, which) -> showPlaceChooser())
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    /** The code's two doors, in one row: show it, or use another phone's. */
    private void showCodeChoices() {
        String[] choices = {
                getString(R.string.settings_sync_show_code_title),
                getString(R.string.settings_sync_link_title),
        };
        new SecureDialogBuilder(requireContext())
                .setTitle(R.string.settings_sync_cat_code)
                .setItems(choices, (dialog, which) -> {
                    if (which == 0) {
                        authThenShowCode();
                    } else {
                        showLinkDialog();
                    }
                })
                .show();
    }

    /**
     * Reveals the recovery code behind a device-auth check (biometric / PIN /
     * pattern) when the device has a secure lock — the code is the master secret
     * for everything backed up, so a borrowed/unlocked phone shouldn't surface
     * it from a tap. When no biometric or device credential is enrolled there is
     * nothing to authenticate against, so it reveals directly.
     */
    private void authThenShowCode() {
        authThenReveal(() -> showCodeDialog(mSyncManager.recoveryCodeForDisplay(), false));
    }

    /**
     * A new recovery code, shown with Done waiting for "I've saved it": the
     * code is the only key, so it is never made and left unseen. Never over an
     * existing one.
     */
    private void createCode() {
        if (mSyncManager.hasCode()) {
            onSetUpComplete();
            return;
        }
        mSyncManager.createRecoveryCode(grouped -> {
            if (isResumed()) { // else onResume shows it
                showNewCode();
                updateState();
            }
        });
    }

    private void showNewCode() {
        if (mNewCode == null && mSyncManager.isUnsaved()) {
            mNewCode = showCodeDialog(mSyncManager.recoveryCodeForDisplay(), true);
        }
    }

    /**
     * Runs {@code onAuth} behind a device-auth check (biometric / PIN / pattern)
     * when the device has a secure lock. Both revealing the recovery code and
     * exporting it to a file expose the master key for everything backed up, so
     * both gate through here. With no biometric / device credential enrolled
     * there is nothing to authenticate against, so {@code onAuth} runs directly.
     */
    private void authThenReveal(Runnable onAuth) {
        if (!mAppLock.isBiometricEnabled()) {
            onAuth.run();
            return;
        }
        BiometricPrompt prompt = new BiometricPrompt(this,
                ContextCompat.getMainExecutor(requireContext()),
                new BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationSucceeded(@NonNull BiometricPrompt.AuthenticationResult result) {
                        if (isAdded()) {
                            onAuth.run();
                        }
                    }
                });
        // DEVICE_CREDENTIAL is allowed (PIN/pattern fallback); with it set, no
        // negative button may be configured (the API rejects it) — mirror LockActivity.
        BiometricPrompt.PromptInfo info = new BiometricPrompt.PromptInfo.Builder()
                .setTitle(getString(R.string.settings_sync_show_code_title))
                .setSubtitle(getString(R.string.settings_sync_auth_subtitle))
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG
                        | BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                .build();
        prompt.authenticate(info);
    }

    /**
     * Point-of-action caveat before exporting: the file is plaintext, so it's a
     * transport to the user's password manager, not a vault. Explained BEFORE the
     * file lands (the in-file caveat is only read afterwards). On Continue → the
     * SAF picker directly — the ONLY entry is the reveal dialog's Save-to-file
     * button, which already sits behind the device auth (view mode) or the
     * just-created key (create mode), so the old second auth here was a
     * double-prompt.
     */
    private void showExportCaveatDialog() {
        new SecureDialogBuilder(requireContext())
                .setTitle(R.string.settings_sync_export_title)
                .setMessage(R.string.settings_sync_export_caveat_message)
                .setPositiveButton(R.string.settings_sync_export_continue, (dialog, which) -> {
                    // Some phones have no app answering CREATE_DOCUMENT (the
                    // system Files app disabled or removed by the vendor).
                    try {
                        mExportCodePicker.launch(getString(R.string.settings_sync_export_file_name));
                    } catch (ActivityNotFoundException e) {
                        // A toast: the recovery-code dialog stays open above
                        // the fragment and would cover a snackbar.
                        Toast.makeText(requireContext(), R.string.settings_sync_export_failed,
                                Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    /**
     * SAF create-document result: write the recovery code (with a short "this is
     * the only key" preamble) to the chosen file. The write runs off the main
     * thread; the result is reported in a snackbar. The plaintext-on-disk exposure
     * is the same as the existing Copy action and is a deliberate user action,
     * already behind the device-auth gate above.
     */
    private void onExportFilePicked(@Nullable Uri uri) {
        if (uri == null) {
            return; // user cancelled the picker
        }
        String grouped = mSyncManager.recoveryCodeForDisplay();
        if (grouped == null) {
            snackbar(getString(R.string.settings_sync_code_unavailable));
            return;
        }
        Context appContext = requireContext().getApplicationContext();
        String body = getString(R.string.settings_sync_export_file_body, grouped);
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            boolean ok = writeTextToUri(appContext, uri, body);
            main.post(() -> {
                if (isAdded()) {
                    snackbar(getString(ok
                            ? R.string.settings_sync_export_done
                            : R.string.settings_sync_export_failed));
                }
            });
        }, "sync-code-export").start();
    }

    private static boolean writeTextToUri(Context ctx, Uri uri, String text) {
        try (OutputStream os = ctx.getContentResolver().openOutputStream(uri, "wt")) {
            if (os == null) {
                return false;
            }
            os.write(text.getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * "I have a recovery code" — links this device to an existing account (the
     * key that decrypts a backup folder another install wrote) via
     * {@link SyncManager#linkWithCode}, which stores the code WITHOUT enabling
     * bookmark sync. Reuses the code-input dialog layout.
     *
     * <p>The code alone joins nothing. Under the hosted service one code WAS
     * one backup; now it is the key plus the NAME of the account directory
     * inside whatever folder each device chose, so two devices meet only when
     * they also use the same folder. Every string on this door therefore ends
     * in "then choose the same backup folder" — the copy shipped for a cycle
     * as "both devices will share one backup", which sent a second phone to
     * an empty Backups list expecting files that live in a folder it had
     * never picked.
     *
     * <p>When this device ALREADY has a code, adopting another one is a REPLACE
     * and is confirmed first. The warning is not ceremony: the recovery code is
     * the ONLY key to what sits under it, so a user who never saved the current
     * one is about to lose reach of their own backed-up files — nothing is
     * deleted in the folder, it simply becomes unreadable from here. The
     * confirm step therefore points at the Recovery code row (save it first)
     * rather than trying to be clever, and it is the one place this screen
     * asks twice.
     */
    private void showLinkDialog() {
        if (mCloudBackup.hasAccount()) {
            new SecureDialogBuilder(requireContext())
                    .setTitle(R.string.settings_sync_link_replace_title)
                    .setMessage(R.string.settings_sync_link_replace_message)
                    .setPositiveButton(R.string.settings_sync_link_replace_action,
                            (d, w) -> showLinkCodeInput())
                    .setNegativeButton(R.string.cancel, null)
                    .show();
            return;
        }
        showLinkCodeInput();
    }

    /** The code-input half, reached directly pre-key and via the replace
     *  confirmation once a code already exists. */
    private void showLinkCodeInput() {
        showLinkCodeInput(null);
    }

    /**
     * The code-input half. {@code prefill} carries a code that arrived by QR
     * scan, so the scan lands back HERE rather than linking straight through:
     * the user sees what was decoded and still presses Restore. A QR is a
     * bearer secret pointed at a camera — an accidental frame (a sticker, a
     * screenshot on someone's screen, the wrong device's code) should not be
     * able to swap the account with no confirmation step, and the review is
     * free because this dialog already exists.
     *
     * @param prefill decoded scan result, or null when opened normally
     */
    private void showLinkCodeInput(@Nullable String prefill) {
        View view = getLayoutInflater().inflate(R.layout.dialog_sync_restore, null);
        TextInputEditText input = view.findViewById(R.id.sync_code);
        if (prefill != null) {
            input.setText(prefill);
        }
        new SecureDialogBuilder(requireContext())
                .setTitle(R.string.settings_sync_link_dialog_title)
                .setMessage(R.string.settings_sync_link_dialog_message)
                .setView(view)
                // Scan is the NEUTRAL action: it dismisses this dialog, opens the
                // shared scanner, and the result re-opens it prefilled (see
                // observeScanResult). It does not replace typing — a camera-less
                // device, or one scanning a screen it cannot focus on, still has
                // the field and the clipboard.
                .setNeutralButton(R.string.settings_sync_link_scan,
                        (dialog, which) -> openRecoveryCodeScanner(false))
                .setPositiveButton(R.string.settings_sync_link_replace_action, (dialog, which) -> {
                    String code = input.getText() == null ? "" : input.getText().toString().trim();
                    if (TextUtils.isEmpty(code)) {
                        return;
                    }
                    // The account is changing, so the cached status snapshot is
                    // about a DIFFERENT account (SyncManager clears the durable
                    // half of the same problem). Dropped BEFORE updateState so
                    // no surface can repaint the old figures in between.
                    mCloudBackup.forgetCachedStatus();
                    mLastLoaded = null;
                    mSyncManager.linkWithCode(code, ok -> {
                        if (!isAdded()) {
                            return;
                        }
                        updateState();
                        snackbar(getString(ok ? R.string.settings_sync_link_ok
                                : R.string.settings_sync_link_bad));
                    });
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private String lastSyncedSummary() {
        long at = mSyncManager.lastSyncedAt();
        if (at <= 0) {
            return getString(R.string.settings_sync_never_synced);
        }
        CharSequence rel = DateUtils.getRelativeTimeSpanString(
                at, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS);
        return getString(R.string.settings_sync_last_synced, rel);
    }

    /**
     * Shows the grouped recovery code with a copy action and the no-recovery
     * warning. Two modes via {@code requireSaved}: VIEWING an existing code
     * (account already set up, behind the device-auth gate) hides the checkbox and
     * Done is always enabled; CREATING a fresh key ({@link #createCode}) shows the
     * "I've saved it" checkbox and gates Done on it — the key is the only copy, so
     * it must not be created and dismissed unsaved. The dialog is non-cancelable in
     * the create mode so Done (post-check) is the only exit, not a stray outside-tap.
     */
    @Nullable
    private AlertDialog showCodeDialog(@Nullable String grouped, boolean isNew) {
        if (grouped == null) {
            snackbar(getString(R.string.settings_sync_code_unavailable));
            return null;
        }
        View view = getLayoutInflater().inflate(R.layout.dialog_sync_show_code, null);
        TextView codeText = view.findViewById(R.id.sync_code_text);
        codeText.setText(grouped);

        CheckBox savedCheck = view.findViewById(R.id.sync_code_saved_check);
        savedCheck.setVisibility(isNew ? View.VISIBLE : View.GONE);
        bindCodeQr(view, grouped);

        AlertDialog dialog = new SecureDialogBuilder(requireContext())
                .setCancelable(!isNew)
                .setTitle(isNew
                        ? R.string.settings_sync_code_created_title
                        : R.string.settings_sync_show_code_title)
                .setView(view)
                .create();
        view.findViewById(R.id.sync_code_copy)
                .setOnClickListener(v -> copyToClipboard(grouped));
        view.findViewById(R.id.sync_code_save_file)
                .setOnClickListener(v -> showExportCaveatDialog());
        Button done = view.findViewById(R.id.sync_code_done);
        done.setEnabled(!isNew);
        savedCheck.setOnCheckedChangeListener((b, checked) -> done.setEnabled(checked));
        done.setOnClickListener(v -> {
            dialog.dismiss();
            if (isNew) {
                mNewCode = null;
                mSyncManager.setUnsaved(false);
                onSetUpComplete();
            }
        });
        View other = view.findViewById(R.id.sync_code_other);
        other.setVisibility(isNew ? View.VISIBLE : View.GONE);
        other.setOnClickListener(v -> {
            // The wrong folder or account was looked in: back to the place.
            dialog.dismiss();
            mNewCode = null;
            mSyncManager.dropUnsaved();
            mLastLoaded = null;
            updateState();
            showPlaceChooser();
        });
        dialog.show();
        return dialog;
    }

    /**
     * The shared scanner, for a recovery code: any text counts, and the code is
     * checked here. A dialog, so that this screen is still there for the result.
     */
    private void openRecoveryCodeScanner(boolean forFound) {
        mScanningForFound = forFound;
        NavController nav = NavHostFragment.findNavController(this);
        Bundle args = new Bundle();
        args.putInt(P2pScanFragment.ARG_TITLE_RES, R.string.settings_sync_scan_title);
        nav.navigate(R.id.action_sync_to_scan, args);
    }

    /**
     * Consumes a scanned code off this fragment's OWN back-stack entry (the
     * scanner sets it on the previous entry, which is us).
     *
     * <p>Consumed with {@code set(key, null)}, NEVER {@code remove(key)} —
     * remove() DETACHES the handle's cached LiveData for that key, so a second
     * scan in the same session would silently never arrive. That trap is
     * documented from the Backups item sheet; it is the same handle mechanism
     * here.
     *
     * <p>An unparseable payload is reported and dropped rather than prefilled:
     * a QR that decodes to some other app's text is not a typo to correct, and
     * putting it in the field would invite pressing Restore on it.
     */
    private void observeScanResult() {
        NavBackStackEntry entry = NavHostFragment.findNavController(this).getCurrentBackStackEntry();
        if (entry == null) {
            return;
        }
        entry.getSavedStateHandle()
                .getLiveData(P2pScanFragment.RESULT_CODE, (String) null)
                .observe(getViewLifecycleOwner(), code -> {
                    if (code == null) {
                        return;
                    }
                    entry.getSavedStateHandle().set(P2pScanFragment.RESULT_CODE, (String) null);
                    String trimmed = code.trim();
                    if (!mSyncManager.looksLikeRecoveryCode(trimmed)) {
                        snackbar(getString(R.string.settings_sync_scan_bad));
                        return;
                    }
                    if (mCloudBackup.hasAccount() && !mScanningForFound) {
                        showLinkCodeInput(trimmed);
                    } else {
                        // For the backup just found; looked for again, since
                        // the scanner may have outlived this view.
                        mScanningForFound = false;
                        lookForBackup(trimmed);
                    }
                });
    }

    /** The same code as a QR, swapped in for the text. A payload the encoder
     *  refuses hides the button. */
    private void bindCodeQr(@NonNull View view, @NonNull String grouped) {
        MaterialButton toggle = view.findViewById(R.id.sync_code_qr_toggle);
        View codePanel = view.findViewById(R.id.sync_code_panel);
        View qrPanel = view.findViewById(R.id.sync_code_qr_panel);
        ImageView image = view.findViewById(R.id.sync_code_qr);
        Bitmap qr = QrCodes.encode(grouped);
        if (qr == null) {
            toggle.setVisibility(View.GONE);
            return;
        }
        image.setImageBitmap(qr);
        toggle.addOnCheckedChangeListener((button, checked) -> {
            qrPanel.setVisibility(checked ? View.VISIBLE : View.GONE);
            codePanel.setVisibility(checked ? View.GONE : View.VISIBLE);
            button.setContentDescription(getString(checked
                    ? R.string.settings_sync_code_hide_qr : R.string.settings_sync_code_show_qr));
        });
    }

    private void copyToClipboard(String text) {
        // A clipboard write is a binder call into system_server; never let a
        // dying clipboard service crash the app (see AutoCompleteView hardening).
        try {
            ClipboardManager cm = (ClipboardManager)
                    requireContext().getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText(
                        getString(R.string.settings_sync_title), text));
                snackbar(getString(R.string.settings_sync_code_copied));
            }
        } catch (RuntimeException e) {
            // Clipboard unavailable — the code is still shown for manual copy.
        }
    }

    /**
     * Debug-only row showing the ACCOUNT ID (Crockford base32) — the name of
     * this account's directory under {@code <folder>/Firedown Backup/}, so a
     * dev can find the right subtree in a file manager; tap copies it. Never
     * added in a release build; absent until a code exists.
     */
    private void addDebugAccountIdRow() {
        if (!BuildConfig.DEBUG) {
            return;
        }
        PreferenceScreen screen = getPreferenceScreen();
        if (screen == null || !mSyncManager.hasCode()) {
            return;
        }
        String base32;
        try {
            byte[] code = new SyncSecrets(requireContext()).load();
            if (code == null) {
                return;
            }
            base32 = SyncIdentity.fromCode(code).accountBase32();
        } catch (RuntimeException e) {
            return; // debug convenience only — never let it break the screen
        }
        Preference row = new Preference(requireContext());
        row.setKey("debug.account.id");
        row.setPersistent(false);
        row.setTitle("Account id (debug)");
        row.setSummary(base32 + " — tap to copy; the account directory under Firedown Backup/");
        row.setOnPreferenceClickListener(pref -> {
            copyToClipboard(base32);
            return true;
        });
        screen.addPreference(row);
    }

    /** Whether a WorkInfo carries the backup identity tags stamped at enqueue
     *  (restores and legacy pre-tag WorkSpecs don't). */
    private static boolean hasBackupTag(WorkInfo wi) {
        for (String tag : wi.getTags()) {
            if (tag.startsWith(VaultBackupWorker.TAG_NAME)) {
                return true;
            }
        }
        return false;
    }

    private void snackbar(String text) {
        View view = getView();
        if (view != null) {
            Snackbar.make(view, text, Snackbar.LENGTH_LONG).show();
        }
    }
}
