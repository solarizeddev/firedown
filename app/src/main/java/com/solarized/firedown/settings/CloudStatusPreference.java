package com.solarized.firedown.settings;

import android.content.Context;
import android.content.res.ColorStateList;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;
import androidx.preference.Preference;
import androidx.preference.PreferenceViewHolder;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;
import com.solarized.firedown.R;
import com.solarized.firedown.settings.ui.FlatPreference;
import com.solarized.firedown.sync.BackupStores;

import java.util.function.Supplier;

/**
 * The Backup status card: the words on the start side, a glyph on a disc on
 * the end side, the buttons under both.
 *
 * <ul>
 *   <li><b>Not set up</b>: what a backup is, "Set up backup", and that a new
 *       phone finds its backup by choosing the same place.</li>
 *   <li><b>Set up</b>: the place over the size, then the file count. No
 *       button: a backup that needs nothing shows none.</li>
 *   <li><b>The place does not answer</b>: the struck cloud, what to do, and
 *       two buttons, try again (or reconnect) and another place.</li>
 * </ul>
 *
 * A running transfer replaces the line under the title.
 */
public class CloudStatusPreference extends Preference implements FlatPreference {

    private boolean mSetUp;
    /** Whether the folder answered on the last read. Meaningful only while
     *  set up; defaults to true so a cold bind never flashes the lost state. */
    private boolean mReachable = true;
    private boolean mActive;
    private int mFileCount = -1;
    private long mTotalBytes = -1;
    /** Empty when unknown. */
    private String mProvider = "";
    private String mLocation = "";
    /** The kind of place: for a WebDAV server or an S3 bucket the lost
     *  state names it. */
    @NonNull
    private BackupStores.Place mPlace = BackupStores.Place.FOLDER;
    /** In a cloud app, whose lost state has its own remedy. */
    private boolean mCloudApp;
    /** The card's button labels, 0 = no button. */
    @StringRes
    private int mActionLabel;
    @Nullable
    private Runnable mAction;
    @StringRes
    private int mSecondLabel;
    @Nullable
    private Runnable mSecond;

    public CloudStatusPreference(Context context, AttributeSet attrs) {
        super(context, attrs);
        setLayoutResource(R.layout.preference_cloud_status);
        setSelectable(false);
    }

    public void setSetUp(boolean setUp) {
        if (mSetUp != setUp) {
            mSetUp = setUp;
            notifyChanged();
        }
    }

    /** The folder answered (true) or is lost (false) on the latest read. */
    public void setReachable(boolean reachable) {
        if (mReachable != reachable) {
            mReachable = reachable;
            notifyChanged();
        }
    }

    /** A transfer (backup/restore) is running — overrides the line under
     *  the title. */
    public void setActive(boolean active) {
        if (mActive != active) {
            mActive = active;
            notifyChanged();
        }
    }

    /** Backed-up usage from the folder listing ({@code -1} = unknown). */
    public void setUsage(int fileCount, long totalBytes) {
        if (mFileCount != fileCount || mTotalBytes != totalBytes) {
            mFileCount = fileCount;
            mTotalBytes = totalBytes;
            notifyChanged();
        }
    }

    /** The kind of place, which words the lost state. */
    public void setPlace(@NonNull BackupStores.Place place, boolean cloudApp) {
        if (mPlace != place || mCloudApp != cloudApp) {
            mPlace = place;
            mCloudApp = cloudApp;
            notifyChanged();
        }
    }

    /** Who holds the place ("Google Drive") and where in it ("Google Drive ›
     *  Backups"). */
    public void setProvider(@Nullable String provider, @Nullable String location) {
        String who = provider == null ? "" : provider;
        String where = location == null ? "" : location;
        if (!who.equals(mProvider) || !where.equals(mLocation)) {
            mProvider = who;
            mLocation = where;
            notifyChanged();
        }
    }

    /** The card's buttons: a label of 0 hides one. The runnables are kept even
     *  when the labels are unchanged (the fragment rebuilds them). */
    public void setActions(@StringRes int label, @Nullable Runnable action,
                           @StringRes int secondLabel, @Nullable Runnable second) {
        mAction = action;
        mSecond = second;
        if (mActionLabel != label || mSecondLabel != secondLabel) {
            mActionLabel = label;
            mSecondLabel = secondLabel;
            notifyChanged();
        }
    }

    @Override
    public void onBindViewHolder(@NonNull PreferenceViewHolder holder) {
        super.onBindViewHolder(holder);
        Context ctx = getContext();
        ImageView glyph = (ImageView) holder.findViewById(R.id.cb_glyph);
        TextView eyebrow = (TextView) holder.findViewById(R.id.cb_eyebrow);
        TextView title = (TextView) holder.findViewById(R.id.cb_title);
        TextView body = (TextView) holder.findViewById(R.id.cb_body);
        MaterialButton action = (MaterialButton) holder.findViewById(R.id.cb_action);
        MaterialButton second = (MaterialButton) holder.findViewById(R.id.cb_action_second);
        TextView hint = (TextView) holder.findViewById(R.id.cb_hint);
        if (glyph == null || eyebrow == null || title == null || body == null
                || action == null || second == null || hint == null) {
            return;
        }

        // Every view is set in every branch: the holder recycles.
        int onSurface = MaterialColors.getColor(title,
                com.google.android.material.R.attr.colorOnSurface);
        int error = MaterialColors.getColor(title,
                androidx.appcompat.R.attr.colorError);
        int brand = MaterialColors.getColor(glyph, R.attr.brandInk);
        boolean lost = mSetUp && !mReachable;

        boolean named = mSetUp && !lost && !TextUtils.isEmpty(mLocation);
        eyebrow.setText(named ? mLocation : "");
        eyebrow.setVisibility(named ? View.VISIBLE : View.GONE);

        glyph.setImageResource(lost ? R.drawable.cloud_off_24 : R.drawable.cloud_upload_24);
        glyph.setImageTintList(ColorStateList.valueOf(lost ? error : brand));
        title.setTextColor(onSurface);
        title.setText(titleText(ctx));
        String line = bodyText(ctx);
        body.setText(line);
        body.setVisibility(TextUtils.isEmpty(line) ? View.GONE : View.VISIBLE);

        bindButton(action, mActionLabel, () -> mAction);
        bindButton(second, mSecondLabel, () -> mSecond);
        // Alone it takes the row; beside another each takes its label.
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) action.getLayoutParams();
        boolean alone = mSecondLabel == 0;
        lp.width = alone ? 0 : ViewGroup.LayoutParams.WRAP_CONTENT;
        lp.weight = alone ? 1f : 0f;
        action.setLayoutParams(lp);
        hint.setVisibility(mSetUp ? View.GONE : View.VISIBLE);
    }

    private static void bindButton(MaterialButton button, @StringRes int label,
                                   Supplier<Runnable> action) {
        if (label == 0) {
            button.setVisibility(View.GONE);
            button.setOnClickListener(null);
            return;
        }
        button.setText(label);
        button.setVisibility(View.VISIBLE);
        button.setOnClickListener(v -> {
            Runnable run = action.get();
            if (run != null) {
                run.run();
            }
        });
    }

    private String titleText(Context ctx) {
        if (!mSetUp) {
            return ctx.getString(R.string.backup_hero_setup_title);
        }
        if (!mReachable) {
            return lostTitle(ctx, mProvider);
        }
        if (mFileCount == 0) {
            return ctx.getString(R.string.cloud_status_empty_title);
        }
        if (mTotalBytes < 0) {
            return ctx.getString(R.string.folder_backup_hero_title);
        }
        return ctx.getString(R.string.backup_hero_size,
                Formatter.formatShortFileSize(ctx, mTotalBytes));
    }

    /**
     * The line under the title. What to do when the folder is lost wins (the
     * button below it says the same); then a running transfer; then the ⋮-menu hint for an empty backup or
     * "N files · encrypted end-to-end" (the title already IS the size).
     */
    private String bodyText(Context ctx) {
        if (!mSetUp) {
            return ctx.getString(R.string.backup_hero_setup_body);
        }
        if (!mReachable) {
            return ctx.getString(switch (mPlace) {
                case WEBDAV -> R.string.webdav_lost_body;
                case S3 -> R.string.s3_lost_body;
                default -> mCloudApp ? R.string.backup_lost_cloud_body
                        : R.string.folder_backup_lost_body;
            });
        }
        if (mActive) {
            return ctx.getString(R.string.settings_cloud_backup_active);
        }
        if (mFileCount == 0) {
            return ctx.getString(R.string.cloud_status_empty_body);
        }
        if (mFileCount < 0) {
            return "";
        }
        String files = ctx.getResources().getQuantityString(
                R.plurals.settings_cloud_backup_file_count, mFileCount, mFileCount);
        return files + " · " + ctx.getString(R.string.cloud_backup_header_encrypted);
    }

    /** The lost state's title, shared with the Backups list's header so the
     *  two say the same thing. */
    static String lostTitle(@NonNull Context ctx, @Nullable String provider) {
        return ctx.getString(R.string.backup_lost_title, TextUtils.isEmpty(provider)
                ? ctx.getString(R.string.settings_cloud_backup_title) : provider);
    }
}
