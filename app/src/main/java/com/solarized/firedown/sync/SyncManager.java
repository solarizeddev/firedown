package com.solarized.firedown.sync;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MediatorLiveData;
import androidx.work.WorkInfo;

import com.solarized.firedown.Preferences;
import com.solarized.firedown.data.di.Qualifiers;
import com.solarized.firedown.data.repository.WebBookmarkDataRepository;
import com.solarized.firedown.sync.crypto.SyncIdentity;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

import javax.inject.Inject;
import javax.inject.Singleton;

import dagger.hilt.android.qualifiers.ApplicationContext;

/**
 * The bookmarks-sync facade the UI talks to: turn it on or off, show or adopt
 * the recovery code, delete what the backup place holds. Bookmarks travel
 * through the backup place the user chose ({@link SyncEngine}); there is no
 * Firedown server in it. This class owns the wiring between the bookmark
 * repository (tombstone-on-delete + change trigger) and the WorkManager
 * scheduler; the work itself runs in {@link SyncWorker}.
 */
@Singleton
public class SyncManager {

    /** Sync states for the Bookmarks toolbar indicator. */
    public static final int STATE_OFF = 0;     // disabled — tap to set up
    public static final int STATE_SYNCED = 1;  // enabled, idle, last run ok
    public static final int STATE_SYNCING = 2; // a sync is running now
    public static final int STATE_ERROR = 3;   // last terminal run failed

    /** Debounce window so a burst of bookmark edits coalesces into one push. */
    private static final long DEBOUNCE_MILLIS = 8000;

    /** Excluded from Auto Backup (see {@link #deviceId}). */
    private static final String LOCAL_PREFS = "backup_local";
    private static final String KEY_DEVICE_ID = "com.solarized.firedown.preferences.sync.device.id";

    private final Context context;
    private final WebBookmarkDataRepository repo;
    private final SharedPreferences prefs;
    private final SyncScheduler scheduler;
    private final Executor diskExecutor;
    private final Executor networkExecutor;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable debounced = this::syncNow;

    @Inject
    public SyncManager(@ApplicationContext Context context,
                       WebBookmarkDataRepository repo,
                       SharedPreferences prefs,
                       SyncScheduler scheduler,
                       @Qualifiers.DiskIO Executor diskExecutor,
                       @Qualifiers.Network Executor networkExecutor) {
        this.context = context;
        this.repo = repo;
        this.prefs = prefs;
        this.scheduler = scheduler;
        this.diskExecutor = diskExecutor;
        this.networkExecutor = networkExecutor;
    }

    /**
     * Wires repository semantics + scheduling from persisted state. Call at
     * boot. Sync switched on in a build that kept bookmarks on a server, with
     * no backup place chosen, has nowhere to go: it is switched off, and the
     * Bookmarks banner says so once. Bookmarks and recovery code stay.
     */
    public void init() {
        if (isEnabled() && !(hasCode() && hasPlace())) {
            prefs.edit()
                    .putBoolean(Preferences.SYNC_ENABLED, false)
                    .putBoolean(Preferences.SYNC_STOPPED, true)
                    .putBoolean(Preferences.SYNC_BANNER_DISMISSED, false)
                    .apply();
            scheduler.cancel();
        }
        boolean enabled = isEnabled();
        repo.setSyncEnabled(enabled);
        if (enabled) {
            repo.setSyncChangeTrigger(this::onLocalChange);
            scheduler.schedulePeriodic();
        }
    }

    public boolean isEnabled() {
        return prefs.getBoolean(Preferences.SYNC_ENABLED, false);
    }

    /** Whether a backup place is chosen; sync goes through it. */
    private boolean hasPlace() {
        return BackupStores.hasPlace(context, prefs);
    }

    /**
     * This phone's name among the account's bookmark files: random, made on
     * first use, and kept out of Auto Backup, or a restored phone would write
     * the other phone's file.
     */
    static synchronized String deviceId(Context context) {
        SharedPreferences local = context.getSharedPreferences(LOCAL_PREFS, Context.MODE_PRIVATE);
        String id = local.getString(KEY_DEVICE_ID, null);
        if (id == null) {
            id = BackupLayout.newObjectId();
            local.edit().putString(KEY_DEVICE_ID, id).apply();
        }
        return id;
    }

    public long lastSyncedAt() {
        return prefs.getLong(Preferences.SYNC_LAST_SYNCED_AT, 0);
    }

    /**
     * Turns sync on, under the recovery code the backup already uses. Needs a
     * code and a backup place ({@link CloudBackupManager#isSetUp()}); false
     * when one is missing.
     */
    public boolean enable() {
        if (!hasCode() || !hasPlace()) {
            return false;
        }
        prefs.edit().putBoolean(Preferences.SYNC_ENABLED, true)
                .remove(Preferences.SYNC_STOPPED).apply();
        init();
        syncNow();
        return true;
    }

    /**
     * Creates the shared account key on this device WITHOUT enabling any feature.
     * The key is the gateway: it must exist before bookmarks sync or the folder
     * backup can be turned on (the Backup screen disables those rows until it
     * does). It does NOT turn on bookmark sync, and unlike
     * {@link CloudBackupManager#createNewCode} it does NOT mark the backup in
     * use — creating a key commits the user to nothing but holding the key. The grouped
     * code is delivered to {@code onCode} (caller shows the "save this — it's the
     * only key" dialog with the mandatory saved-gate). No-op-safe if a key already
     * exists is the CALLER's responsibility (guard on {@link #hasCode()}); this
     * always overwrites, matching the other minting paths.
     */
    public void createRecoveryCode(Consumer<String> onCode) {
        byte[] code = SyncIdentity.generateRecoveryCode();
        new SyncSecrets(context).store(code);
        setUnsaved(true);
        String grouped = SyncIdentity.grouped(SyncIdentity.encodeRecoveryCode(code));
        SyncSecrets.wipe(code);
        if (onCode != null) {
            onCode.accept(grouped);
        }
    }

    /**
     * A new code the user has not said they saved. It is shown until then,
     * also when the first dialog went away with its screen.
     */
    public boolean isUnsaved() {
        return prefs.getBoolean(Preferences.SYNC_CODE_UNSAVED, false) && hasCode();
    }

    public void setUnsaved(boolean unsaved) {
        prefs.edit().putBoolean(Preferences.SYNC_CODE_UNSAVED, unsaved).apply();
    }

    /** Takes a new code back: nothing was stored under it yet. */
    public void dropUnsaved() {
        if (isUnsaved()) {
            new SyncSecrets(context).clear();
            setUnsaved(false);
        }
    }

    /** Whether a recovery code exists on this device (the account gateway). */
    public boolean hasCode() {
        return new SyncSecrets(context).hasCode();
    }

    /**
     * Links this device to an existing account from its recovery code — the
     * account-level restore for a fresh install / new device. Stores the code
     * (which re-derives the shared account — the storage key that decrypts the
     * backup folder's files and the account directory that names them) and marks
     * Backup in use so its screen reflects the restored data. Bookmark sync
     * stays as it was; switched on, it goes on under the new code.
     * {@code onResult} reports success/failure on the main thread.
     *
     * <p><b>Every cached per-account value is dropped with the old code</b> — this
     * is what makes adopting a code safe when the device ALREADY had one (the
     * two-devices-two-codes case, where the second device created its own before
     * being pointed at the first's account). The stored code is the account, so
     * anything derived from the previous one is now about a DIFFERENT account:
     * the last-synced/last-error pair would report the old account's sync as
     * this one's, and the durable backup
     * totals ({@code CLOUD_LAST_TOTAL_BYTES} / {@code CLOUD_LAST_FILE_COUNT})
     * paint the Backup hero before any folder read lands, so leaving them would
     * show the OTHER account's figures as this one's — confidently and with the
     * folder unreachable. All of it is re-derived on the next load, from the
     * folder's account directory (a different account id = a different directory, so
     * the previous account's files survive untouched under their own code,
     * which is the only key to them — hence the warning the caller shows
     * before this runs).
     */
    public void linkWithCode(String enteredCode, Consumer<Boolean> onResult) {
        diskExecutor.execute(() -> {
            boolean ok;
            try {
                byte[] code = SyncIdentity.decodeRecoveryCode(enteredCode);
                SyncIdentity.fromCode(code); // validates shape
                new SyncSecrets(context).store(code);
                SyncSecrets.wipe(code);
                prefs.edit()
                        .putBoolean(Preferences.CLOUD_BACKUP_ENABLED, true)
                        .remove(Preferences.SYNC_CODE_UNSAVED)
                        .remove(Preferences.SYNC_LAST_SYNCED_AT)
                        .remove(Preferences.SYNC_LAST_ERROR)
                        .remove(Preferences.CLOUD_LAST_TOTAL_BYTES)
                        .remove(Preferences.CLOUD_LAST_FILE_COUNT)
                        .apply();
                ok = true;
            } catch (Exception e) {
                ok = false;
            }
            final boolean success = ok;
            main.post(() -> {
                if (success) {
                    syncNow();
                }
                if (onResult != null) {
                    onResult.accept(success);
                }
            });
        });
    }

    /**
     * True when {@code text} decodes as a recovery code — the SHAPE check the
     * QR-scan path needs before it offers a scanned payload to the user.
     *
     * <p>Cheap and local: {@code decodeRecoveryCode} is Crockford base32 plus a
     * length assertion, no IO and no key material, so this is safe on the main
     * thread (unlike {@link #linkWithCode}, which writes the keystore). A
     * recovery code carries no prefix or magic bytes, so "is this one?" can only
     * be answered by trying the decode — which is exactly why the scanner is
     * given no prefix to match and the CALLER validates instead.
     *
     * <p>Shape only, never authenticity: any 32 bytes of valid base32 pass. A
     * well-formed code for an account that does not exist is indistinguishable
     * here and surfaces later as an empty account, which is the same outcome as
     * typing one — hence the user still confirms before it is stored.
     */
    public boolean looksLikeRecoveryCode(@Nullable String text) {
        if (text == null || text.trim().isEmpty()) {
            return false;
        }
        try {
            byte[] code = SyncIdentity.decodeRecoveryCode(text.trim());
            SyncSecrets.wipe(code);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Turns sync off. The bookmarks here, the files in the backup place and
     *  the recovery code, which the backup uses too, all stay. */
    public void disable() {
        prefs.edit().putBoolean(Preferences.SYNC_ENABLED, false).apply();
        repo.setSyncEnabled(false);
        repo.setSyncChangeTrigger(null);
        main.removeCallbacks(debounced);
        scheduler.cancel();
    }

    /** Whether the backup place may hold bookmarks: sync is on, or was. */
    public boolean hasBackedUpBookmarks() {
        return hasCode() && hasPlace() && (isEnabled() || lastSyncedAt() > 0);
    }

    /**
     * Turns sync off and deletes every phone's bookmarks file from the backup
     * place. Another phone still syncing writes its own again. When the place
     * refuses, sync is as it was and the user can retry. {@code onResult} is
     * posted to the main thread.
     */
    public void deleteFromBackup(Consumer<Boolean> onResult) {
        boolean wasOn = isEnabled();
        disable();
        networkExecutor.execute(() -> {
            boolean ok;
            byte[] code = new SyncSecrets(context).load();
            SyncWorker.RUNNING.lock(); // a pass under way may still write our file
            try {
                if (code != null) {
                    BackupStores.open(context, prefs)
                            .deleteBookmarks(SyncIdentity.fromCode(code).accountBase32());
                }
                ok = true;
            } catch (IOException | RuntimeException e) {
                ok = false;
            } finally {
                SyncWorker.RUNNING.unlock();
                SyncSecrets.wipe(code);
            }
            final boolean success = ok;
            main.post(() -> {
                if (success) {
                    prefs.edit().remove(Preferences.SYNC_LAST_SYNCED_AT).apply();
                } else if (wasOn) {
                    enable();
                }
                if (onResult != null) {
                    onResult.accept(success);
                }
            });
        });
    }

    /** Returns the grouped recovery code for display, or null if not set up. */
    public String recoveryCodeForDisplay() {
        byte[] code = new SyncSecrets(context).load();
        if (code == null) {
            return null;
        }
        String grouped = SyncIdentity.grouped(SyncIdentity.encodeRecoveryCode(code));
        SyncSecrets.wipe(code);
        return grouped;
    }

    /** Syncs as soon as the place allows; nothing when sync is off. */
    public void syncNow() {
        if (isEnabled()) {
            scheduler.syncNow();
        }
    }

    /**
     * Observable sync state for the Bookmarks toolbar indicator (one of the
     * {@code STATE_*} codes). Recomputed whenever the sync work changes — a
     * running job → SYNCING; otherwise OFF when disabled, ERROR when the last
     * terminal run failed, else SYNCED.
     */
    public LiveData<Integer> observeState() {
        MediatorLiveData<Integer> out = new MediatorLiveData<>();
        out.addSource(scheduler.observeWork(), infos -> out.setValue(computeState(infos)));
        return out;
    }

    private int computeState(List<WorkInfo> infos) {
        if (!isEnabled()) {
            return STATE_OFF;
        }
        if (infos != null) {
            for (WorkInfo wi : infos) {
                if (wi.getState() == WorkInfo.State.RUNNING) {
                    return STATE_SYNCING;
                }
            }
        }
        if (prefs.getBoolean(Preferences.SYNC_LAST_ERROR, false)) {
            return STATE_ERROR;
        }
        return STATE_SYNCED;
    }

    private void onLocalChange() {
        // Coalesce a burst of edits into one push (debounced on the main thread).
        main.removeCallbacks(debounced);
        main.postDelayed(debounced, DEBOUNCE_MILLIS);
    }
}
