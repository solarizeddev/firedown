package com.solarized.firedown.ui.adapters;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.ImageView;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.widget.AppCompatImageView;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.ColorUtils;
import androidx.paging.PagingDataAdapter;
import androidx.recyclerview.widget.DiffUtil;
import androidx.core.widget.ImageViewCompat;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.request.RequestOptions;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.color.MaterialColors;
import com.solarized.firedown.GlideHelper;
import com.solarized.firedown.glide.MimeTypeThumbnail;
import com.solarized.firedown.R;
import com.solarized.firedown.Sorting;
import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.data.entity.DownloadSeparatorEntity;
import com.solarized.firedown.sync.CloudBackupManager;
import com.solarized.firedown.sync.VaultBackupWorker;
import com.solarized.firedown.ui.CloudMark;
import com.solarized.firedown.ui.FallbackInks;
import com.solarized.firedown.ui.OnItemClickListener;
import com.solarized.firedown.ui.ProgressOverlayView;
import com.solarized.firedown.utils.DateOrganizer;
import com.solarized.firedown.utils.DateUtils;
import com.solarized.firedown.utils.FileUriHelper;
import com.solarized.firedown.utils.DownloadSortOrganizer;
import com.solarized.firedown.utils.GroupAggregate;
import com.solarized.firedown.utils.MessageHelper;
import com.solarized.firedown.utils.SelectionStyling;
import com.solarized.firedown.utils.Tracing;
import com.solarized.firedown.utils.Utils;
import com.solarized.firedown.utils.WebUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public class DownloadItemAdapter extends PagingDataAdapter<Object, RecyclerView.ViewHolder> {

    private static final String TAG = "DownloadItemAdapter";

    /** The grid caption's text-shadow, applied over a PHOTO only (see
     *  {@link #applyGridTileGround}). The caption COLOURS are no longer set from
     *  code at all — the layout's white title / #E0FFFFFF duration / MimePrimary
     *  #F4F4F7 label now hold for every tile, so there is nothing to restore on
     *  recycle. */
    private static final int GRID_TEXT_SHADOW = 0x80000000;
    /** The grid layout's own photo-tile inks, restored on a holder that last
     *  showed a placeholder — must equal fragment_download_item_grid.xml's
     *  mime_duration textColor and the MimePrimary style's textColor. */
    private static final int GRID_META_WHITE = 0xE0FFFFFF;
    private static final int GRID_LABEL_WHITE = 0xFFF4F4F7;

    /** A P2P-received file stores a {@code p2p://<device-slug>} pseudo-URL as its
     *  file_url (see P2pShareController.finalizeReceivedFile). It has no web
     *  origin, so the "MIME · domain" meta line shows the transport name instead
     *  of the raw scheme string. */
    private static final String P2P_URL_PREFIX = "p2p://";

    /** A file restored from the backup folder whose ORIGINAL origin wasn't recorded
     *  stores a {@code cloud://firedown} pseudo-URL (see
     *  VaultRestoreWorker.RESTORED_ORIGIN_FALLBACK). Like the p2p one it has no
     *  web origin, so the meta line shows the feature's user-facing name rather
     *  than the raw scheme string — "cloud://firedown" on a row read as a bug.
     *  (A restore that DID know its origin keeps the real domain and never
     *  reaches here.) */
    private static final String CLOUD_URL_PREFIX = "cloud://";

    private final Context mContext;
    private final OnItemClickListener mOnItemClickListener;
    private final HashSet<Integer> mSelected;
    /** Each selected row as it was when selected. The list jumps (Paging
     *  REFRESHES where a fling lands and drops what was loaded), so a
     *  selected row can be unloaded by the time Delete / Share / Move asks
     *  for the selection: a scan of the loaded rows alone left it out while
     *  the count still showed it. The loaded copy wins when there is one. */
    private final java.util.HashMap<Integer, DownloadEntity> mSelectedRows = new java.util.HashMap<>();
    /** Bumped by every selection change the user makes (a toggle, deselect
     *  all, clear), so a "Select all" whose rows arrive late is dropped when
     *  the selection changed after the tap (it would re-select what was
     *  unticked or deselected meanwhile). */
    private int mSelectionGeneration;

    public int getSelectionGeneration() { return mSelectionGeneration; }
    private final int mColorNormal;
    private final int mColorSelected;
    private final Drawable mChecked;
    private final Drawable mUnChecked;
    /** The inline cloud-backup mark (list facts line + grid meta row); ONE
     *  shared implementation, see {@link CloudMark}. */
    private final CloudMark mCloudMark;
    private final RequestOptions mRequestOptions;
    /** Backgrounds for download rows. Active and finished now share
     *  the same surface — the live signal moved to a thicker, tinted
     *  LinearProgressIndicator under the filename. Stacked active
     *  rows used to read as one heavy warm block under the
     *  "Downloading" section; the per-row bar is per-row by definition
     *  and stacks cleanly. List items want plain surface (transparent
     *  against the page); grid items keep the surfaceContainerHigh
     *  placeholder the layout originally set. */
    private final int mDefaultListBg;
    private final int mDefaultGridBg;
    /** Selected-state tonal wash for each surface — primaryContainer
     *  layered at 20% over the respective default. Stroke alone
     *  wasn't loud enough to confirm "did I really pick these?" at
     *  scroll speed; the wash makes the selected set readable from
     *  across the screen without going as loud as a full
     *  primaryContainer fill. */
    private final int mSelectedListBg;
    private final int mSelectedGridBg;
    /** Brand accent for the list-mode mime label, also used as the
     *  progress bar indicator colour. */
    private final int mDefaultPrimary;
    private final int mDefaultPrimaryAlpha;
    /** colorOnSurfaceVariant resolved once at construction; the list-mode
     *  action button's icon tint. setActionIcon was previously calling
     *  MaterialColors.getColor inline on every bind, which is a theme
     *  attribute resolution per row — caching the int once removes that
     *  lookup from the hot scroll path. */
    /** Progress-bar indicator — a deeper coral in light theme so the bar
     *  separates from its own track. See R.color.progress_indicator. */
    private final int mProgressIndicator;
    private final int mActionIconTintList;
    /** ColorStateList wrappers cached per surface — setIconTint takes a
     *  ColorStateList, and wrapping a plain int with valueOf allocates
     *  on every bind. Two surfaces (grid = white, list =
     *  colorOnSurfaceVariant), so two cached lists cover every call. */
    private final ColorStateList mActionIconTintListCsl;
    private final ColorStateList mActionIconTintGridCsl;
    /** The caption inks a grid tile takes on the mime fallback ground — see
     *  {@link #applyGridTileGround}. */
    private final FallbackInks mFallbackInks;
    private boolean mActionMode;
    private boolean mEnabled;
    private boolean mEnableGrid;
    /** Images-only filtered grid → square bare tiles (no scrim/title/chip/
     *  action button) at a denser span. Set by configureRecyclerView; the
     *  setter doesn't notify because configureRecyclerView always follows
     *  with {@link #enableGrid}, whose notifyDataSetChanged re-resolves
     *  every view type. */
    private boolean mDenseImages;
    /** Hide the mime label/chip — active while a single-type filter chip
     *  is checked (the chip rail already states the type). See
     *  {@link #setMimeSuppressed}. */
    private boolean mSuppressMime;

    /** The active section GROUPING ({@link Sorting} SORT_*). A row must not
     *  repeat what the section header above it already states — the same
     *  redundancy rule as {@link #setMimeSuppressed} (which drops the type when
     *  the filter chip states it), applied one level up to the sort headers.
     *  See {@link #setGroupingSort} for exactly which fields qualify and why
     *  size/alphabet deliberately do NOT. */
    private int mGroupingSort = Sorting.SORT_DATE;

    /** Buckets a row's own date into {@link DateOrganizer}'s categories so a row
     *  can tell whether the header above it states its date EXACTLY (Today /
     *  Yesterday) without any per-row plumbing from the separator — the bucket
     *  is a pure function of the timestamp. Cheap (plain arithmetic, no
     *  Calendar), allocated once. */
    private final DateOrganizer mDateBuckets = new DateOrganizer();

    /** Content keys (name + size, see {@link CloudBackupManager#contentKey}) of
     *  files in the backup folder. A FINISHED row whose key is present shows a
     *  quiet "backed up" badge on its thumbnail. Empty = none loaded / no backup
     *  folder / folder unreachable — so a badge is shown ONLY for a positively
     *  known key, never a wrong "not backed up". Set by the fragment on resume
     *  ({@link #setBackedUpKeys}). */
    @NonNull private Set<String> mBackedUpKeys = Collections.emptySet();

    /** Backups IN FLIGHT, keyed by {@link VaultBackupWorker#progressKey} (the
     *  truncated-name content key both sides share) → whole percent, or -1
     *  while the work is enqueued / before its first byte. A FINISHED row with
     *  a key here shows the dimmed mark + "Backing up… · N%" in place of its
     *  facts, the in-progress form of the mark it gets on success (the
     *  Drive / Photos pattern: progress on the item, never a bar that owns
     *  the screen). Set per WorkManager emission by the fragment
     *  ({@link #setBackupProgress}); empty when nothing is running. */
    @NonNull private Map<String, Integer> mBackupProgress = Collections.emptyMap();

    /** Per-category aggregates used to fill the header subtitle
     *  ("N files · X MB"). Empty until the ViewModel's aggregator emits. */
    private final HeaderTotals mAggregates = new HeaderTotals();

    /** Localized "VÍDEO" / "IMAGEN" / etc. label per mime type, computed
     *  the first time we see a given mime then reused for every subsequent
     *  bind. The label is a resource string lookup, which goes through
     *  the theme + LocaleList; doing it on every bind for every visible
     *  row added up during cold-start scroll. Per-adapter (not static)
     *  so a configuration change that rebuilds the adapter under a new
     *  locale rebuilds the cache too. */
    private final HashMap<String, String> mMimeLabelCache = new HashMap<>(16);
    /** Same string with the list-mode trailing " · " separator already
     *  appended — saves a String concat per list-mode bind in addition
     *  to the resource lookup. */
    private final HashMap<String, String> mMimeLabelListCache = new HashMap<>(16);




    public DownloadItemAdapter(Context context, @NonNull DiffUtil.ItemCallback<Object> diffCallback,
                               OnItemClickListener onItemClickListener, boolean enableGrid) {
        super(diffCallback);
        mContext = context;
        mEnabled = true;
        mEnableGrid = enableGrid;
        mOnItemClickListener = onItemClickListener;
        mSelected = new HashSet<>();
        mColorNormal = ContextCompat.getColor(mContext, R.color.transparent);
        // Grid selection chrome — a 2dp stroke and the corner check, both sitting
        // OVER arbitrary artwork. That makes them ink, not a container fill, so
        // they take an accent-family ink rather than colorPrimaryContainer (a
        // proper pale/dark tone now, which would vanish here).
        // Selection chrome — check, radio, the grid tile's stroke — in the
        // theme's brandInk, through SelectionStyling like every other list
        // (see selectionInk's javadoc for why not colorPrimary).
        mColorSelected = SelectionStyling.selectionInk(context);
        mChecked = SelectionStyling.checkedDrawable(context);
        mUnChecked = SelectionStyling.uncheckedDrawable(context);
        mRequestOptions = new RequestOptions();
        mCloudMark = new CloudMark(context);

        // Default list-row card background is transparent — the
        // RecyclerView's parent already paints colorSurface, so
        // resolving the attr and re-painting the same colour on every
        // card was a no-op. The selected wash still blends primaryContainer
        // over the resolved colorSurface (selectedCardWashOver does
        // need a concrete base to layer onto; without it the 20% alpha
        // would read as a faint hint instead of a clear wash). Grid
        // tiles do live on a different elevation (colorSurfaceContainerHigh)
        // than the page, so their default still resolves the attr.
        mDefaultListBg = Color.TRANSPARENT;
        mDefaultGridBg = MaterialColors.getColor(context,
                com.google.android.material.R.attr.colorSurfaceContainerHigh, Color.TRANSPARENT);
        mSelectedListBg = SelectionStyling.selectedCardWashOver(context,
                com.google.android.material.R.attr.colorSurface);
        mSelectedGridBg = SelectionStyling.selectedCardWashOver(context,
                com.google.android.material.R.attr.colorSurfaceContainerHigh);
        mDefaultPrimary = MaterialColors.getColor(context,
                android.R.attr.colorPrimary, Color.BLACK);
        mDefaultPrimaryAlpha = ColorUtils
                .setAlphaComponent(mDefaultPrimary, 0x33);
        mProgressIndicator = ContextCompat.getColor(context, R.color.progress_indicator);
        mActionIconTintList = MaterialColors.getColor(context,
                com.google.android.material.R.attr.colorOnSurfaceVariant, Color.BLACK);
        mActionIconTintListCsl = ColorStateList.valueOf(mActionIconTintList);
        mActionIconTintGridCsl = ColorStateList.valueOf(Color.WHITE);
        mFallbackInks = FallbackInks.resolve(context);
    }


    @Override
    public void onViewRecycled(@NonNull RecyclerView.ViewHolder holder) {
        super.onViewRecycled(holder);
        if (holder instanceof DownloadViewHolder h) {
            GlideHelper.clearSafe(h.image);
            // Clear tag too — a bind after recycle calls setTag(null) and relies on it,
            // and any future caller reading the tag should not see a stale key.
            h.image.setTag(null);
            // Keep the cached label / domain strings on recycle. The
            // id-keyed equality checks in getFinishedLabel and the
            // domain-cache block already invalidate on entity change,
            // so leaving the values pinned across the pool round-trip
            // turns scroll-back into a cache hit when the pool hands
            // the holder back to the same entity. Trace data with
            // these nulled showed 100% miss rate
            // (finishedLabel:miss == bind:finished). The pinned
            // strings are ~20-50 bytes each; the alloc + format cost
            // they save on every recycled-pool rebind is the bigger
            // number on cold-start scroll.
        }
    }

    // ── Selection / state management ────────────────────────────────────
    // Selection is tracked by entity ID, NOT adapter position.
    // Positions shift when PagingData refreshes or separators are inserted/removed,
    // causing position-based selection to point at wrong items.

    /**
     * Sentinel passed in {@code payloads} so {@link #onBindViewHolder(
     * RecyclerView.ViewHolder, int, List)} can update selection chrome
     * (action mode + checkmark + stroke + action-button visibility)
     * without re-running the full bind path — the full bind allocates,
     * resolves mime text, kicks Glide loads, and rebuilds status views,
     * none of which change when the user enters action mode.
     */
    private static final Object PAYLOAD_SELECTION  = new Object();
    /** A running row's live progress moved (LiveProgressStore): only its
     *  progress views are rebound. */
    private static final Object PAYLOAD_PROGRESS = new Object();
    /** Running downloads' progress, in memory; null: rows show what is stored. */
    @Nullable private com.solarized.firedown.data.repository.LiveProgressStore mLiveProgress;
    /** The live value each running row was last bound with (by id): a tick
     *  notifies only the rows whose value changed. Main thread. */
    private final java.util.HashMap<Integer, com.solarized.firedown.data.repository.LiveProgressStore.Live> mShownLive = new java.util.HashMap<>();

    /** Per-group aggregates changed — only header subtitles need to
     *  re-render. Items ignore this payload entirely. */
    private static final Object PAYLOAD_AGGREGATES = new Object();

    /** One row's backup progress ticked (see {@link #setBackupProgress}):
     *  a row still in flight repaints only its facts line; a row whose
     *  backup just ENDED falls through to the full bind, so every
     *  presentation rule (mime label, size/date drops, the solid mark)
     *  re-applies from the one place that owns them. */
    private static final Object PAYLOAD_BACKUP = new Object();

    public void setActionMode(boolean value) {
        mActionMode = value;
        notifyItemRangeChanged(0, getItemCount(), PAYLOAD_SELECTION);
    }

    public void setSelected(int position) {
        Object item = peek(position);
        if (!(item instanceof DownloadEntity entity)) return;
        int id = entity.getId();
        mSelectionGeneration++;
        if (mSelected.contains(id)) {
            mSelected.remove(id);
            mSelectedRows.remove(id);
        } else {
            mSelected.add(id);
            mSelectedRows.put(id, entity);
        }
        notifyItemChanged(position, PAYLOAD_SELECTION);
    }

    public boolean isSelected(int entityId) {
        return mSelected.contains(entityId);
    }

    public int getSelectedSize() { return mSelected.size(); }
    public HashSet<Integer> getSelectedIds() { return mSelected; }
    /** @deprecated Use {@link #getSelectedIds()} — returns entity IDs, not positions. */
    @Deprecated
    public HashSet<Integer> getSelected() { return mSelected; }
    public boolean isSelectedEmpty() { return mSelected.isEmpty(); }
    public void clearSelected() { mSelected.clear(); mSelectedRows.clear(); mSelectionGeneration++; }

    public void setEnabled(boolean enabled) {
        mEnabled = enabled;
        notifyItemRangeChanged(0, getItemCount(), PAYLOAD_SELECTION);
    }

    /** Selects the LOADED rows at once; {@link #selectAll(List)} then adds
     *  every row of the list (read from the database: rows a jump unloaded
     *  are not in the adapter). */
    public void selectAll() {
        for (int i = 0; i < getItemCount(); i++) {
            if (peek(i) instanceof DownloadEntity entity) {
                mSelected.add(entity.getId());
                mSelectedRows.put(entity.getId(), entity);
            }
        }
        notifyItemRangeChanged(0, getItemCount(), PAYLOAD_SELECTION);
    }

    public void selectAll(@NonNull java.util.List<DownloadEntity> rows) {
        for (DownloadEntity entity : rows) {
            mSelected.add(entity.getId());
            if (!mSelectedRows.containsKey(entity.getId())) mSelectedRows.put(entity.getId(), entity);
        }
        notifyItemRangeChanged(0, getItemCount(), PAYLOAD_SELECTION);
    }

    /** These rows and no others, whatever was selected before. */
    public void selectOnly(@NonNull java.util.List<DownloadEntity> rows) {
        mSelected.clear();
        mSelectedRows.clear();
        selectAll(rows);
    }

    /** Unselects what is not among these rows. @return whether anything was. */
    public boolean retainSelected(@NonNull java.util.List<DownloadEntity> rows) {
        HashSet<Integer> ids = new HashSet<>();
        for (DownloadEntity row : rows) ids.add(row.getId());
        if (!mSelected.retainAll(ids)) return false;
        mSelectedRows.keySet().retainAll(ids);
        mSelectionGeneration++;
        notifyItemRangeChanged(0, getItemCount(), PAYLOAD_SELECTION);
        return true;
    }

    public void deselectAll() {
        mSelected.clear();
        mSelectedRows.clear();
        mSelectionGeneration++;
        notifyItemRangeChanged(0, getItemCount(), PAYLOAD_SELECTION);
    }

    /**
     * Returns all currently-selected DownloadEntity objects by scanning the snapshot.
     * This is the safe way to collect entities — never resolve by position.
     */
    public ArrayList<DownloadEntity> getSelectedEntities() {
        // The loaded copy of a selected row (the freshest), in list order;
        // then the selected rows no longer loaded, as they were selected.
        ArrayList<DownloadEntity> result = new ArrayList<>(mSelected.size());
        HashSet<Integer> found = new HashSet<>();
        for (int i = 0; i < getItemCount(); i++) {
            Object item = peek(i);
            if (item instanceof DownloadEntity entity && mSelected.contains(entity.getId())) {
                result.add(entity);
                found.add(entity.getId());
            }
        }
        for (Integer id : mSelected) {
            if (found.contains(id)) continue;
            DownloadEntity kept = mSelectedRows.get(id);
            if (kept != null) result.add(kept);
        }
        return result;
    }

    /**
     * Returns selected entities filtered to only FINISHED status.
     */
    public ArrayList<DownloadEntity> getSelectedFinishedEntities() {
        ArrayList<DownloadEntity> result = new ArrayList<>(mSelected.size());
        for (DownloadEntity entity : getSelectedEntities()) {
            if (entity.getFileStatus() == Download.FINISHED) result.add(entity);
        }
        return result;
    }

    @SuppressLint("NotifyDataSetChanged")
    public void enableGrid(boolean grid) {
        mEnableGrid = grid;
        notifyDataSetChanged();
    }

    /** See {@link #mDenseImages}. Field-only — call before enableGrid. */
    public void setDenseImages(boolean dense) {
        mDenseImages = dense;
    }

    /**
     * Hide the mime label/chip on every row — set while a single-type
     * filter chip is active, where stamping "VIDEO" on every tile merely
     * repeats what the checked chip already states. Must notify itself:
     * a filter change re-submits the paged list, but DiffUtil won't
     * rebind the items that survived the filter unchanged, so the flag
     * flip has to rebind them (no-op when the value didn't change, so
     * video → audio chip taps don't pay the rebind).
     */
    @SuppressLint("NotifyDataSetChanged")
    public void setMimeSuppressed(boolean suppressed) {
        if (mSuppressMime == suppressed) {
            return;
        }
        mSuppressMime = suppressed;
        notifyDataSetChanged();
    }

    /**
     * Sets the active section GROUPING so a row can drop the one fact its own
     * header already states — the {@link #setMimeSuppressed} rule (don't repeat
     * the checked chip) applied to the sort headers.
     *
     * <p>The rule: <b>drop the sorted-by field when the LINE it sits on
     * survives without it.</b> That second clause is doing real work — it is
     * why the domain is the one sorted field kept:
     * <ul>
     *   <li><b>SORT_DATE</b> → drop the date, in every BOUNDED bucket (Today /
     *       Yesterday / This Week / This Month). The header plus the list's own
     *       date ordering already places the row. OLDER keeps its date, being
     *       unbounded — see {@link #headerStatesDate}. Line 3 still reads
     *       "9,7 MB · 00:00:43".</li>
     *   <li><b>SORT_SIZE</b> → drop the size. Line 3 still reads
     *       "22 Jul 2026 · 00:00:43". (The bucket header is coarser than the
     *       row's exact figure, but under this sort the list is ordered by size,
     *       so position carries the comparison the number used to.)</li>
     *   <li><b>SORT_DOMAIN</b> → <b>kept.</b> The domain is one of only TWO
     *       tokens on line 2 ("VIDEO · youtube.com"); dropping it leaves a lone
     *       orphaned "VIDEO", which on-device read as broken rather than clean.
     *       The redundancy costs less than the orphan does. This is a LAYOUT
     *       constraint, not a hole in the principle — line 3 has three facts and
     *       survives losing one; line 2 has two and does not.</li>
     *   <li><b>SORT_ALPHABET</b> → nothing to drop; the header is one letter of
     *       a name the row must show in full.</li>
     * </ul>
     *
     * <p>Suppression is per SORT MODE, never per row, so every row in the list
     * drops the same field and the three-line rhythm and column alignment
     * survive — the property that makes this safe, unlike a per-row conditional
     * (see the grid-title rule: "same slot across every state").
     *
     * <p>Must notify itself for the same reason {@link #setMimeSuppressed}
     * does: the re-sort re-submits the paged list, but DiffUtil won't rebind
     * rows whose content is unchanged.
     */
    @SuppressLint("NotifyDataSetChanged")
    public void setGroupingSort(int sortType) {
        if (mGroupingSort == sortType) {
            return;
        }
        mGroupingSort = sortType;
        notifyDataSetChanged();
    }

    /**
     * Whether the section header above this row already locates it in time well
     * enough that the row's own absolute date adds nothing.
     *
     * <p>True while grouping BY date in every BOUNDED bucket — Today, Yesterday,
     * This Week, This Month. It is NOT limited to the exact (Today/Yesterday)
     * buckets: on-device, "Last 7 days" and "Last 30 days" still printing
     * "Jul 23, 2026" on every row read as the rule simply not working, and the
     * complaint is fair — the list is already in date order under this sort, so
     * position carries the ordering and the header carries the range. A day-level
     * date inside a ≤30-day window is detail, not orientation.
     *
     * <p>OLDER is the one bucket kept: it is UNBOUNDED (it can span years), so
     * with no date at all a row there would be genuinely unplaceable. The rule
     * is therefore "the header bounds it → drop it; the header doesn't → keep
     * it", which is also why the date survives under every non-date sort.
     */
    private boolean headerStatesDate(long fileDate) {
        if (mGroupingSort != Sorting.SORT_DATE) {
            return false;
        }
        return mDateBuckets.getCategory(fileDate) != DateOrganizer.CAT_OLDER;
    }

    /**
     * Sets the backed-up content keys (the backed-up badge source). A full
     * rebind is needed — the paged list didn't change, so DiffUtil won't rebind
     * the rows whose badge should now appear/disappear. No-op when unchanged
     * (the common resume where nothing was backed up meanwhile).
     */
    @SuppressLint("NotifyDataSetChanged")
    public void setBackedUpKeys(@NonNull Set<String> keys) {
        if (mBackedUpKeys.equals(keys)) {
            return;
        }
        mBackedUpKeys = keys;
        notifyDataSetChanged();
    }

    /**
     * Sets the in-flight backups (progress key → whole percent, -1 = not
     * started). Rebinds ONLY the rows whose entry appeared, moved or vanished,
     * with {@link #PAYLOAD_BACKUP} — a percent tick is one row's facts line,
     * never a list-wide rebind, and a backup runs to ~100 ticks. No-op on an
     * unchanged map (every WorkManager emission that carries no backup).
     */
    public void setBackupProgress(@NonNull Map<String, Integer> progress) {
        if (mBackupProgress.equals(progress)) {
            return;
        }
        Set<String> changed = new HashSet<>();
        for (Map.Entry<String, Integer> e : progress.entrySet()) {
            if (!e.getValue().equals(mBackupProgress.get(e.getKey()))) {
                changed.add(e.getKey());
            }
        }
        for (String key : mBackupProgress.keySet()) {
            if (!progress.containsKey(key)) {
                changed.add(key);
            }
        }
        mBackupProgress = progress;
        if (changed.isEmpty()) {
            return;
        }
        for (int i = 0; i < getItemCount(); i++) {
            Object item = peek(i);
            if (item instanceof DownloadEntity entity && changed.contains(backupKey(entity))) {
                notifyItemChanged(i, PAYLOAD_BACKUP);
            }
        }
    }

    /** Whether this file's backup is enqueued or running (the row shows the
     *  in-flight state; the sheet's backup row reads "Cancel backup"). */
    public boolean isBackupInFlight(@Nullable DownloadEntity entity) {
        if (entity == null || mBackupProgress.isEmpty() || entity.isFileSafe()) {
            return false;
        }
        return mBackupProgress.containsKey(backupKey(entity));
    }

    private static String backupKey(DownloadEntity entity) {
        return VaultBackupWorker.progressKey(entity.getFileName(), entity.getFileSize());
    }

    /** Whether this FINISHED, non-safe file is in the backup folder (its
     *  content key is in {@link #mBackedUpKeys}). Safe-folder files never leave
     *  the device, so they're never badged. */

    /**
     * The row's source label — the page domain, or the transport's own name
     * for the two pseudo-URL sources. Shared with the Storage review list so
     * a row reads the same on both surfaces.
     *
     * <p>{@code p2p://<device>}: no web origin — show the transport token "p2p"
     * (the pseudo URL's own scheme). WebUtils.getDomainName would echo the raw
     * "p2p://<device>" since URLUtil rejects the scheme; a bare "p2p" fits the
     * domain column (a source tag, not a UI phrase, so untranslated — see
     * p2p_source_label). {@code cloud://}: same treatment, reusing the
     * already-translated Settings title rather than minting a parallel string
     * for the same product noun.
     */
    public static String domainLabel(Context context, DownloadEntity entity) {
        String originUrl = entity.getOriginUrl();
        String fileUrl = entity.getFileUrl();
        String urlSource = TextUtils.isEmpty(originUrl) ? fileUrl : originUrl;
        if (urlSource != null && urlSource.startsWith(P2P_URL_PREFIX)) {
            return context.getString(R.string.p2p_source_label);
        }
        if (urlSource != null && urlSource.startsWith(CLOUD_URL_PREFIX)) {
            return context.getString(R.string.settings_cloud_backup_title);
        }
        return WebUtils.getDomainName(urlSource);
    }

    private boolean isBackedUp(DownloadEntity entity) {
        if (mBackedUpKeys.isEmpty() || entity.isFileSafe()) {
            return false;
        }
        return mBackedUpKeys.contains(
                CloudBackupManager.contentKey(entity.getFileName(), entity.getFileSize()));
    }

    @Nullable
    public DownloadEntity getDownloadEntity(int position) {
        Object item = peek(position);
        return item instanceof DownloadEntity entity ? entity : null;
    }

    // ── Live progress ──────────────────────────────────────────────────

    public void setLiveProgress(@Nullable com.solarized.firedown.data.repository.LiveProgressStore store) {
        mLiveProgress = store;
    }

    /** The row as shown: a running row with live progress takes it. Records
     *  what a running row was bound with. */
    private DownloadEntity live(DownloadEntity row) {
        if (mLiveProgress == null || row.getFileStatus() != Download.PROGRESS) return row;
        com.solarized.firedown.data.repository.LiveProgressStore.Live l = mLiveProgress.get(row.getId());
        if (l != null) mShownLive.put(row.getId(), l);
        return com.solarized.firedown.data.repository.LiveProgressStore.effective(row, l);
    }

    /**
     * The live store moved: rebind the progress of the loaded running rows
     * whose value changed (a payload — not a new list generation, which is
     * what a row write per tick used to cost). Main thread.
     */
    public void onLiveProgressChanged() {
        if (mLiveProgress == null) return;
        if (mLiveProgress.isEmpty()) {
            mShownLive.clear();   // nothing running: forget what rows showed
            return;
        }
        int n = getItemCount();
        // The header above them, alone (a payload: its text): the size of what
        // is running, once per tick.
        if (n > 0 && peek(0) instanceof DownloadSeparatorEntity sep
                && sep.getCategory() == DownloadSortOrganizer.ACTIVE_CATEGORY) {
            long bytes = runningBytes();
            if (bytes != mShownRunningBytes) {
                mShownRunningBytes = bytes;   // off screen it is not bound
                notifyItemChanged(0, PAYLOAD_AGGREGATES);
            }
        }
        for (int i = 0; i < n; i++) {
            if (peek(i) instanceof DownloadEntity e && e.getFileStatus() == Download.PROGRESS) {
                com.solarized.firedown.data.repository.LiveProgressStore.Live l = mLiveProgress.get(e.getId());
                if (l != null && !l.equals(mShownLive.get(e.getId()))) {
                    mShownLive.put(e.getId(), l);
                    notifyItemChanged(i, PAYLOAD_PROGRESS);
                } else if (l == null) {
                    // Ended: its terminal row write brings the next generation.
                    mShownLive.remove(e.getId());
                }
            }
        }
    }

    /** The rows bound with the glyph because their thumbnail failed once
     *  and waits for its check (GlideHelper's strikes). Main thread. */
    private final HashSet<Integer> mShownStruck = new HashSet<>();

    /** Binds again the loaded rows shown struck whose check has since
     *  decoded a thumbnail. */
    public void onThumbnailRecovered() {
        if (mShownStruck.isEmpty()) {
            return;
        }
        int n = getItemCount();
        for (int i = 0; i < n; i++) {
            if (peek(i) instanceof DownloadEntity e && mShownStruck.contains(e.getId())
                    && !GlideHelper.isThumbnailStruck(e.getId())) {
                mShownStruck.remove(e.getId());
                notifyItemChanged(i);
            }
        }
        // Ids no longer struck and not loaded: bound again when loaded.
        mShownStruck.removeIf(id -> !GlideHelper.isThumbnailStruck(id));
    }

    /** What the "Downloading" header was last bound with. Main thread. */
    private long mShownRunningBytes;

    /** The running downloads' bytes so far, from memory: their rows are a
     *  checkpoint behind. They are the first block of every sort. */
    private long runningBytes() {
        long bytes = 0;
        int n = getItemCount();
        for (int i = 0; i < n; i++) {
            Object item = peek(i);
            if (item == null) break;   // not loaded
            if (item instanceof DownloadSeparatorEntity sep) {
                if (sep.getCategory() != DownloadSortOrganizer.ACTIVE_CATEGORY) break;
            } else if (item instanceof DownloadEntity e && e.getFileStatus() == Download.PROGRESS) {
                com.solarized.firedown.data.repository.LiveProgressStore.Live l =
                        mLiveProgress == null ? null : mLiveProgress.get(e.getId());
                bytes += Math.max(0, l != null && l.bytes > 0 ? l.bytes : e.getFileSize());
            }
        }
        return bytes;
    }

    /** A header's count and size; the "Downloading" one's size is live. */
    private @Nullable GroupAggregate headerTotals(int category) {
        GroupAggregate totals = mAggregates.get(category);
        if (totals == null || category != DownloadSortOrganizer.ACTIVE_CATEGORY) return totals;
        mShownRunningBytes = runningBytes();
        return new GroupAggregate(totals.count, mShownRunningBytes);
    }

    // ── Section header aggregates ──────────────────────────────────────

    public void setAggregates(@NonNull Map<Integer, GroupAggregate> aggregates) {
        java.util.Set<Integer> changed = mAggregates.update(aggregates);
        if (changed.isEmpty()) return;
        // Only the HEADERS whose numbers changed, with a payload (items would
        // short out of it anyway, but a full rebind would re-fire Glide loads).
        // It notified the whole list: a running download grows its file on
        // every progress write, so the "Downloading" header's size changed
        // ~3× a second with five downloads, and each time RecyclerView ran a
        // change pass over every visible row — on a Galaxy A42 with 2,000 rows
        // the list missed 18.7 % of frames while flinging and the app sat at
        // ~73 % of a core idle (DownloadsScaleStressTest). An unloaded header
        // reads mAggregates when it binds.
        int n = getItemCount();
        for (int i = 0; i < n; i++) {
            if (peek(i) instanceof DownloadSeparatorEntity sep && changed.contains(sep.getCategory())) {
                notifyItemChanged(i, PAYLOAD_AGGREGATES);
            }
        }
    }

    // ── View types ──────────────────────────────────────────────────────

    /**
     * A Paging PLACEHOLDER (a row whose data is not loaded yet) is the size
     * of a real row in the current mode, never 0x0. It used to be
     * {@link Download#EMPTY}, a 0dp card: a fling to the bottom laid out
     * EVERY unloaded row on screen at zero height (an empty, dark space
     * under the loaded rows — the "black thumbnails that appear after a
     * while"), each of them bound, so Paging got hints across the whole
     * list at once and, with jumping on, jumped back and forth without
     * settling (DownloadsThumbnailStressTest on a Galaxy A42: 173 "visible"
     * rows, placeholders unloaded after 30 s). Now only the rows that
     * really fit on screen are placeholders there, and they ask for the
     * page they are in.
     */
    private static final int PLACEHOLDER_LIST = -1001;
    private static final int PLACEHOLDER_GRID = -1002;
    private static final int PLACEHOLDER_GRID_DENSE = -1003;

    private static boolean isPlaceholderType(int viewType) {
        return viewType == PLACEHOLDER_LIST || viewType == PLACEHOLDER_GRID || viewType == PLACEHOLDER_GRID_DENSE;
    }

    @Override
    public int getItemViewType(int position) {
        Object item = peek(position);
        if (item == null) {
            return mEnableGrid ? (mDenseImages ? PLACEHOLDER_GRID_DENSE : PLACEHOLDER_GRID) : PLACEHOLDER_LIST;
        }
        if (item instanceof DownloadSeparatorEntity) return Download.HEADER;
        if (item instanceof DownloadEntity entity) {
            int status = entity.getFileStatus();
            if (mEnableGrid && mDenseImages) {
                return switch (status) {
                    case Download.FINISHED -> Download.FINISHED_GRID_DENSE;
                    case Download.PROGRESS -> Download.PROGRESS_GRID_DENSE;
                    case Download.QUEUED   -> Download.QUEUED_GRID_DENSE;
                    case Download.ERROR    -> Download.ERROR_GRID_DENSE;
                    default -> status;
                };
            }
            return switch (status) {
                case Download.FINISHED -> mEnableGrid ? Download.FINISHED_GRID : Download.FINISHED;
                case Download.PROGRESS -> mEnableGrid ? Download.PROGRESS_GRID : Download.PROGRESS;
                case Download.QUEUED   -> mEnableGrid ? Download.QUEUED_GRID : Download.QUEUED;
                case Download.ERROR    -> mEnableGrid ? Download.ERROR_GRID : Download.ERROR;
                default -> status;
            };
        }
        return Download.EMPTY;
    }

    private boolean isGridType(int viewType) {
        return viewType == Download.FINISHED_GRID
                || viewType == Download.PROGRESS_GRID
                || viewType == Download.QUEUED_GRID
                || viewType == Download.ERROR_GRID
                || viewType == Download.PAUSED_GRID
                || isDenseType(viewType);
    }

    private boolean isDenseType(int viewType) {
        return viewType == Download.FINISHED_GRID_DENSE
                || viewType == Download.PROGRESS_GRID_DENSE
                || viewType == Download.QUEUED_GRID_DENSE
                || viewType == Download.ERROR_GRID_DENSE
                || viewType == Download.PAUSED_GRID_DENSE;
    }

    private int getStatus(int viewType) {
        return switch (viewType) {
            case Download.PROGRESS, Download.PROGRESS_GRID, Download.PROGRESS_GRID_DENSE -> Download.PROGRESS;
            case Download.FINISHED, Download.FINISHED_GRID, Download.FINISHED_GRID_DENSE -> Download.FINISHED;
            case Download.QUEUED, Download.QUEUED_GRID, Download.PAUSED_GRID,
                    Download.QUEUED_GRID_DENSE, Download.PAUSED_GRID_DENSE -> Download.QUEUED;
            case Download.ERROR, Download.ERROR_GRID, Download.ERROR_GRID_DENSE -> Download.ERROR;
            default -> -1;
        };
    }

    // ── Create ──────────────────────────────────────────────────────────

    @NonNull
    @Override
    public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        // Trace markers — visible in a Perfetto trace under the main
        // thread track so we can spot which step (inflate, bind, mime
        // resolution, etc) is actually blocking frames during cold-
        // start scroll. android.os.Trace.isEnabled is a cheap volatile
        // read when tracing isn't active, so the cost in non-trace
        // builds is negligible.
        Tracing.begin("DLA.onCreateViewHolder");
        try {
            LayoutInflater inflater = LayoutInflater.from(parent.getContext());

            if (viewType == Download.HEADER) {
                Tracing.begin("inflate:header");
                try {
                    return new HeaderViewHolder(
                            inflater.inflate(R.layout.fragment_item_header, parent, false));
                } finally { Tracing.end(); }
            }

            if (isPlaceholderType(viewType)) {
                // The real row layout of the mode, its content hidden: the
                // card keeps its size and ground, a skeleton until the row
                // loads (its view type then changes, so RecyclerView makes a
                // real holder for it).
                View row = inflater.inflate(viewType == PLACEHOLDER_GRID_DENSE
                        ? R.layout.fragment_download_item_grid_dense
                        : viewType == PLACEHOLDER_GRID
                                ? R.layout.fragment_download_item_grid
                                : R.layout.fragment_download_item, parent, false);
                View card = row.findViewById(R.id.item);
                if (card instanceof ViewGroup group) {
                    for (int i = 0; i < group.getChildCount(); i++) {
                        group.getChildAt(i).setVisibility(View.INVISIBLE);
                    }
                }
                if (card != null) {   // no ripple, no long-press, no D-pad stop
                    card.setClickable(false);
                    card.setLongClickable(false);
                    card.setFocusable(false);
                }
                row.setClickable(false);
                row.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
                row.setTag(R.id.download_pool_mode, viewType == PLACEHOLDER_GRID_DENSE ? RowPool.MODE_DENSE
                        : viewType == PLACEHOLDER_GRID ? RowPool.MODE_GRID : RowPool.MODE_LIST);
                return new EmptyViewHolder(row);
            }

            if (viewType == Download.EMPTY) {
                Tracing.begin("inflate:empty");
                try {
                    return new EmptyViewHolder(inflater.inflate(R.layout.fragment_download_empty_item, parent, false));
                } finally { Tracing.end(); }
            }

            boolean isGrid = isGridType(viewType);
            boolean isDense = isDenseType(viewType);
            int layoutRes = isDense
                    ? R.layout.fragment_download_item_grid_dense
                    : isGrid
                            ? R.layout.fragment_download_item_grid
                            : R.layout.fragment_download_item;

            Tracing.begin(isDense ? "inflate:row(dense)" : isGrid ? "inflate:row(grid)" : "inflate:row(list)");
            try {
                View row = inflater.inflate(layoutRes, parent, false);
                row.setTag(R.id.download_pool_mode,
                        isDense ? RowPool.MODE_DENSE : isGrid ? RowPool.MODE_GRID : RowPool.MODE_LIST);
                return new DownloadViewHolder(row, mOnItemClickListener, isDense);
            } finally { Tracing.end(); }
        } finally { Tracing.end(); }
    }

    // ── Bind ────────────────────────────────────────────────────────────

    /**
     * Partial bind path. setActionMode / selectAll / deselectAll /
     * setEnabled all flip selection chrome on every visible row; the
     * full bind would re-resolve mime text, rebuild status views, and
     * fire Glide loads (which re-decode FFmpeg thumbnails on miss).
     * When the only payload is {@link #PAYLOAD_SELECTION}, just update
     * the selection-related views and skip the rest.
     */
    @Override
    public void onBindViewHolder(@NonNull RecyclerView.ViewHolder viewHolder,
                                 int position,
                                 @NonNull List<Object> payloads) {
        Tracing.begin("DLA.onBindVH(payload)");
        try {
            if (!payloads.isEmpty()
                    && Collections.frequency(payloads, PAYLOAD_SELECTION) == payloads.size()
                    && viewHolder instanceof DownloadViewHolder holder) {
                Tracing.begin("bind:selectionOnly");
                try {
                    Object item = peek(position);
                    if (!(item instanceof DownloadEntity entity)) return;
                    boolean contains = mSelected.contains(entity.getId());
                    int viewType = getItemViewType(position);
                    int status = getStatus(viewType);
                    boolean isGrid = isGridType(viewType);

                    boolean washSelected = mActionMode && contains;
                    holder.item.setEnabled(mEnabled);
                    holder.item.setCardBackgroundColor(washSelected
                            ? (isGrid ? mSelectedGridBg : mSelectedListBg)
                            : (isGrid ? mDefaultGridBg  : mDefaultListBg));
                    holder.item.setStrokeColor(washSelected ? mColorSelected : mColorNormal);
                    holder.selected.setVisibility(mActionMode ? View.VISIBLE : View.GONE);
                    holder.selected.setImageDrawable(mActionMode ? (contains ? mChecked : mUnChecked) : null);
                    // The dense tile carries no action button (null-guarded).
                    if (holder.actionButton != null) {
                        holder.actionButton.setVisibility(mActionMode ? View.INVISIBLE : View.VISIBLE);
                        setActionIcon(holder, isGrid,
                                status == Download.QUEUED
                                        ? R.drawable.ic_clear_24
                                        : R.drawable.ic_baseline_more_vert_24);
                    }
                    return;
                } finally { Tracing.end(); }
            }

            // Backup-progress payload: a FINISHED row still in flight repaints
            // its facts line only. A row whose backup just ended (no entry
            // any more) deliberately falls through to the full bind below.
            if (!payloads.isEmpty()
                    && Collections.frequency(payloads, PAYLOAD_BACKUP) == payloads.size()
                    && viewHolder instanceof DownloadViewHolder holder) {
                Object item = peek(position);
                int viewType = getItemViewType(position);
                if (item instanceof DownloadEntity entity
                        && getStatus(viewType) == Download.FINISHED
                        && isBackupInFlight(entity)) {
                    Tracing.begin("bind:backupProgressOnly");
                    try {
                        bindBackupInFlight(holder, entity, isGridType(viewType));
                    } finally { Tracing.end(); }
                    return;
                }
            }

            // Live-progress payload: a running row's progress views only.
            if (!payloads.isEmpty()
                    && Collections.frequency(payloads, PAYLOAD_PROGRESS) == payloads.size()
                    && viewHolder instanceof DownloadViewHolder holder) {
                Object item = peek(position);
                int viewType = getItemViewType(position);
                if (item instanceof DownloadEntity entity && getStatus(viewType) == Download.PROGRESS) {
                    Tracing.begin("bind:progressOnly");
                    try {
                        bindProgress(holder, live(entity), isGridType(viewType));
                    } finally { Tracing.end(); }
                    return;
                }
            }

            // Aggregates-only payload: header subtitle text. Items ignore.
            if (!payloads.isEmpty()
                    && Collections.frequency(payloads, PAYLOAD_AGGREGATES) == payloads.size()) {
                Tracing.begin("bind:aggregatesOnly");
                try {
                    applyAggregatesPayload(viewHolder, position);
                } finally { Tracing.end(); }
                return;
            }

            // Anything else (or no payload, or mixed payloads) → full rebind.
            super.onBindViewHolder(viewHolder, position, payloads);
        } finally { Tracing.end(); }
    }

    private void applyAggregatesPayload(@NonNull RecyclerView.ViewHolder viewHolder, int position) {
        if (!(viewHolder instanceof HeaderViewHolder header)) return;
        Object item = peek(position);
        if (!(item instanceof DownloadSeparatorEntity sep)) return;
        GroupAggregate agg = headerTotals(sep.getCategory());
        if (agg != null) {
            header.subtitle.setVisibility(View.VISIBLE);
            header.subtitle.setText(formatGroupSubtitle(header.itemView.getContext(), agg));
        } else {
            header.subtitle.setVisibility(View.GONE);
        }
    }

    @Override
    public void onBindViewHolder(@NonNull RecyclerView.ViewHolder viewHolder, int position) {
        Tracing.begin("DLA.onBindVH(full)");
        try {
            bindFull(viewHolder, position);
        } finally { Tracing.end(); }
    }

    private void bindFull(@NonNull RecyclerView.ViewHolder viewHolder, int position) {
        Object item = getItem(position);
        if (item == null) return;

        if (viewHolder instanceof HeaderViewHolder header && item instanceof DownloadSeparatorEntity sep) {
            Tracing.begin("bind:header");
            try {
                int category = sep.getCategory();

                if (sep.getTitleResId() != 0) {
                    header.text.setText(header.itemView.getContext().getString(sep.getTitleResId()));
                } else {
                    header.text.setText(sep.getTitleText());
                }

                GroupAggregate agg = headerTotals(category);
                if (agg != null) {
                    header.subtitle.setVisibility(View.VISIBLE);
                    header.subtitle.setText(formatGroupSubtitle(header.itemView.getContext(), agg));
                } else {
                    header.subtitle.setVisibility(View.GONE);
                }
                return;
            } finally { Tracing.end(); }
        }

        if (!(viewHolder instanceof DownloadViewHolder holder) || !(item instanceof DownloadEntity stored))
            return;
        // A running row shows its live progress (LiveProgressStore), not the
        // last row write.
        DownloadEntity entity = live(stored);

        int viewType = getItemViewType(position);
        int status = getStatus(viewType);
        boolean isGrid = isGridType(viewType);
        boolean contains = mSelected.contains(entity.getId());

        String mimeType = entity.getFileMimeType();
        Log.d(TAG, "bind name=" + entity.getFileName() + " mime=" + mimeType);
        // Domain parse is URI + getHost + regex per call. Cache per
        // holder so repeated re-binds of the same row (selection
        // payload, action-mode toggles that miss the partial-bind path,
        // aggregate refresh) skip the parse. Keyed on entity id +
        // (originUrl|fileUrl) string identity, which is stable for any
        // row that hasn't actually changed source.
        long entityId = entity.getId();
        String domain;
        if (holder.cachedDomain != null
                && holder.cachedDomainEntityId == entityId) {
            // Same entity id → URL is stable (URL changes go through
            // delete+reinsert, so the id changes too). Skip the parse.
            // Was previously also gated on a string-identity check of
            // the URL ref, which broke on Room re-hydration: aggregate
            // / paging refresh rebuilds the DownloadEntity with a new
            // String for the same logical URL, missing the identity
            // check and dropping the cache. Trace showed 100% miss rate.
            domain = holder.cachedDomain;
        } else {
            Tracing.begin("bind:domainParse");
            try {
                domain = domainLabel(mContext, entity);
            } finally { Tracing.end(); }
            holder.cachedDomainEntityId = entityId;
            holder.cachedDomain = domain;
        }

        // ── Common fields ───────────────────────────────────────────
        holder.item.setEnabled(mEnabled);
        holder.item.setStrokeColor(mActionMode && contains ? mColorSelected : mColorNormal);
        holder.selected.setVisibility(mActionMode ? View.VISIBLE : View.GONE);
        holder.selected.setImageDrawable(mActionMode ? (contains ? mChecked : mUnChecked) : null);
        // Both surfaces render the mime as a weighted TEXT label (the chip is
        // gone — see the MimePrimary style header); they differ only in the
        // trailing separator. List mode carries ' · ' so it joins the domain
        // that follows ('VÍDEO · youtube.com'); grid mode is bare because there
        // the separator is prepended to the facts instead. Both forms are cached
        // per mime type — see mMimeLabelCache / mMimeLabelListCache. Without the
        // cache, every bind paid for a resource lookup (theme + LocaleList
        // resolution) plus a String concat on the list-mode path.
        // The dense tile has no mime view at all (the active filter chip
        // already states the type) — null-guarded. The normal tiles hide
        // it while a single-type filter is active (mSuppressMime), same
        // redundancy rule.
        // An ERROR / QUEUED grid tile hides the row (hideGridMimeRow); a
        // recycled holder gets it back here.
        setVisible(holder.rowMime, true);
        if (holder.mimeText != null) {
            String mimeLabel = mSuppressMime ? null : mimeLabelFor(mimeType, isGrid);
            if (TextUtils.isEmpty(mimeLabel)) {
                holder.mimeText.setVisibility(View.GONE);
            } else {
                holder.mimeText.setVisibility(View.VISIBLE);
                holder.mimeText.setText(mimeLabel);
            }
        }

        // ── Row surface ─────────────────────────────────────────────
        // Same default for active and finished rows. The active signal
        // lives in the thicker tinted LinearProgressIndicator (list) or
        // the ProgressOverlayView on the thumbnail (grid). During
        // action mode, selected rows take the tonal wash so the
        // selection set reads from across the screen — see the field
        // comment on mSelectedListBg for the why.
        boolean washSelected = mActionMode && contains;
        holder.item.setCardBackgroundColor(washSelected
                ? (isGrid ? mSelectedGridBg : mSelectedListBg)
                : (isGrid ? mDefaultGridBg  : mDefaultListBg));

        if (holder.fileName != null) {
            // Downloads is a file-manager view. In the GRID, the thumbnail
            // already identifies an image, so its (usually slug) filename is
            // noise — hide it for image types. Keep it for audio/video/docs/
            // subtitles, where the name is how you find the file (audio has no
            // real thumbnail). The list always shows the name. (Captured is a
            // preview/decision surface and keeps the title always — handled in
            // BrowserOptionAdapter, unchanged.)
            if (isGrid && FileUriHelper.isImage(mimeType)) {
                setVisible(holder.fileName, false);
            } else {
                String name = entity.getFileName();
                holder.fileName.setText(name);
                setVisible(holder.fileName, !TextUtils.isEmpty(name));
            }
        }
        // The domain is NOT dropped under SORT_DOMAIN, unlike the other sorted
        // fields — line 2 is a two-token unit and losing one orphans the other.
        // See setGroupingSort.
        if (holder.fileUrl != null) {
            holder.fileUrl.setText(domain);
            setVisible(holder.fileUrl, !TextUtils.isEmpty(domain));
        }


        // ── Action button icon ──────────────────────────────────────
        // The dense tile carries no per-item button — tap opens the
        // viewer, long-press enters selection; per-item actions live there.
        if (holder.actionButton != null) {
            holder.actionButton.setVisibility(mActionMode ? View.INVISIBLE : View.VISIBLE);
            setActionIcon(holder, isGrid,
                    status == Download.QUEUED ? R.drawable.ic_clear_24 : R.drawable.ic_baseline_more_vert_24);
        }

        // ── Reset all status views ──────────────────────────────────
        // The grid has no progress_row/progress_text (the download ring is the
        // readout); the list keeps them inside progress_row, whose visibility
        // drives its children — so resetting the row is enough.
        setVisible(holder.progressRow, false);
        setVisible(holder.statusText, false);
        setVisible(holder.imageProgress, false);
        setVisible(holder.mimeDuration, false);
        // Grid info block is shown by default; PROGRESS hides it so the
        // progress overlay owns the whole tile. The dense tile is a pure
        // thumbnail — its block stays hidden (bindErrorInner re-shows it
        // so an ERROR row still reads its message).
        setVisible(holder.bottomBlock, !holder.denseTile);

        // ── Status-specific binding ─────────────────────────────────
        switch (status) {
            case Download.PROGRESS -> bindProgress(holder, entity, isGrid);
            case Download.FINISHED -> bindFinished(holder, entity, isGrid);
            case Download.ERROR -> bindError(holder, entity, isGrid);
            case Download.QUEUED -> bindQueued(holder, entity, isGrid);
        }

        // Whether this row's thumbnail slot holds a REAL picture (image / video
        // frame / audio cover art / apk icon) or the generated MimeTypeThumbnail
        // FALLBACK card. Drives the grid tile's ground treatment below. This is
        // NOT a mime guess (which is wrong for cover-art audio — it decodes to a
        // real picture): GlideHelper.rendersMimeFallback mirrors load()'s exact
        // branch logic, so the ground matches what actually paints. See its
        // javadoc.
        boolean realThumbnail = !GlideHelper.rendersMimeFallback(entity);

        // ── Cloud-backup badge overlay (DENSE mosaic tile only) ─────
        // Only the bare dense tile keeps a corner overlay — it has no text at
        // all, so the thumbnail corner is the mark's only possible home; it
        // sits at the tile's BOTTOM-END (the Google-Photos placement: top
        // corners belong to controls — the selection check here — and status
        // lives at the bottom). The captioned GRID tile carries its mark as
        // the TRAILING item of the meta row (see CloudMark.trailing in
        // bindFinishedInner — the corner-overlay round was rejected on-device:
        // mirroring the ⋮ made the state read as chrome), and the LIST row
        // leads its facts line with it. cloudBadge is null on grid and list
        // holders now, hence the guard.
        //
        // The glyph is a BARE cloud, no check mark: at 12-14dp the tick inside
        // the silhouette is mush and reads as a smudge rather than a state —
        // and since the badge only appears for a positively-backed-up file, its
        // presence already carries the "done". Don't swap it back to the
        // cloud_done_* pair (cloud_done_24 is the BOOKMARK-SYNC state icon, a
        // larger surface with two real states — that one keeps its tick).
        if (holder.cloudBadge != null) {
            boolean backed = status == Download.FINISHED && isBackedUp(entity);
            holder.cloudBadge.setVisibility(backed ? View.VISIBLE : View.GONE);
        }

        holder.photoTile = status == Download.FINISHED && realThumbnail;
        applyGridTileGround(holder, isGrid, status, realThumbnail);
    }

    /**
     * Applies the grid tile's DIM and its caption INK, both keyed on ONE fact:
     * does the slot hold a real picture, or the generated mime placeholder?
     *
     * <p><b>Dim.</b> The {@code bottom_scrim} on {@code bottom_block} exists for
     * exactly one job: guaranteeing contrast over an <em>unknown,
     * arbitrary-brightness</em> video frame or photo. A tile rendering the
     * {@code MimeTypeThumbnail} fallback ({@link GlideHelper#rendersMimeFallback}
     * — art-less audio / doc / archive / …, and every PROGRESS / ERROR / QUEUED
     * tile, which paint the same ground) has a ground we chose, so the dim buys
     * nothing there and costs something: a gradient over a flat colour is
     * <em>visible as a gradient</em> — a vignette smudged across the bottom of
     * an otherwise clean tile. Same reasoning retires the text shadow.
     *
     * <p><b>Ink.</b> A photo takes the layout's white set (title white, mime
     * label {@code #F4F4F7}, facts {@code #E0FFFFFF}, a white ⋮) — the ink
     * that works over the scrim. The placeholder takes {@link FallbackInks}:
     * the ink the {@code mime_fallback_*} resources declare for the ground
     * they declare. In dark theme that is the same white set (the flip is a
     * no-op by value, on a warm charcoal); in LIGHT theme the ground is a warm
     * cream under DARK ink — onSurface / onSurfaceVariant, a coral status line
     * darkened to 4.5:1, an onSurfaceVariant ⋮ — the Files-by-Google shape,
     * with our hue. This is what lets the light theme have a light placeholder
     * at all: with the caption pinned white, the only ground that works is a
     * dark slab, and a dark warm slab is brown, so light theme used to show
     * five neutral-dark blocks above the fold.
     *
     * <p>History: an earlier version carried this exact two-ink split by
     * accident — the fallback ground was the brand wash composited over the
     * theme background, a pale pink nobody chose that no ink fit, so the tile
     * dropped to theme ink AND lost the scrim, shadow and white ⋮ as four
     * separate patches. That was deleted in favour of one literal dark ground
     * in both themes. The split is back on purpose now: the ground is a
     * designed per-theme resource, the inks are measured against it, and one
     * flag drives all of it. Don't resolve a theme attr here at bind time —
     * the ground does not follow the theme surface, so a surface ink is wrong
     * on it in one theme (the CloudBackup TransferVH lesson).
     *
     * <p>Runs LAST in the bind (after the per-status branches), so it owns the
     * final ink; must run on EVERY grid bind because the holder recycles
     * between photo and placeholder tiles. The list layout has no
     * {@code bottom_block}, so this is a no-op there (null-guarded). The
     * images-mosaic dense tile shows no caption at all — also untouched.
     */
    private void applyGridTileGround(DownloadViewHolder holder, boolean isGrid,
                                     int status, boolean realThumbnail) {
        if (!isGrid || holder.bottomBlock == null) return;
        // ONLY a real photo gets the dim + the white set. Every other tile —
        // the art-less FINISHED fallback, and the PROGRESS / ERROR / QUEUED
        // states, which all paint the same generated ground — is a flat colour
        // we chose, and takes the inks measured against it.
        boolean photo = status == Download.FINISHED && realThumbnail;
        holder.photoTile = photo;
        if (photo) {
            holder.bottomBlock.setBackgroundResource(R.drawable.bottom_scrim);
        } else {
            holder.bottomBlock.setBackground(null);
        }
        float shadowRadius = photo ? 2f : 0f;
        int shadowColor = photo ? GRID_TEXT_SHADOW : Color.TRANSPARENT;
        if (holder.fileName != null) {
            holder.fileName.setShadowLayer(shadowRadius, 0f, 1f, shadowColor);
            holder.fileName.setTextColor(photo ? Color.WHITE : mFallbackInks.title);
        }
        if (holder.mimeDuration != null) {
            holder.mimeDuration.setShadowLayer(shadowRadius, 0f, 1f, shadowColor);
            holder.mimeDuration.setTextColor(photo ? GRID_META_WHITE : mFallbackInks.meta);
        }
        if (holder.mimeText != null) {
            holder.mimeText.setShadowLayer(shadowRadius, 0f, 1f, shadowColor);
            holder.mimeText.setTextColor(photo ? GRID_LABEL_WHITE : mFallbackInks.label);
        }
        // The status line's ink is set by the per-status branch (all of them
        // paint the placeholder, so they already use mFallbackInks.status); a
        // FINISHED photo tile shows none. The ⋮ follows the same split.
        if (holder.actionButton instanceof ImageView btn) {
            ImageViewCompat.setImageTintList(btn, photo ? mActionIconTintGridCsl : mFallbackInks.action);
        }
    }

    private void bindProgress(DownloadViewHolder holder, DownloadEntity entity, boolean isGrid) {
        Tracing.begin(isGrid ? "bind:progress(grid)" : "bind:progress(list)");
        try {
            bindProgressInner(holder, entity, isGrid);
        } finally { Tracing.end(); }
    }

    private void bindProgressInner(DownloadViewHolder holder, DownloadEntity entity, boolean isGrid) {
        // "Finishing…": the bytes are fully downloaded and a post-download mux
        // pass is running (SABR). Rendered like the indeterminate 'retrieving'
        // state — a spinner, never a frozen percent — plus an explicit
        // "Finishing…" label so a muxing row reads as more than a generic
        // spinner (the list shows it in the progress row; the grid surfaces it
        // in the otherwise-hidden bottom caption).
        boolean processing = entity.getFileProgress() == Download.PROCESSING_PROGRESS;
        boolean retrieving = entity.getFileIsLive() || processing;

        if(isGrid){
            // Progress IS the artwork. During a download there's no thumbnail,
            // so a placeholder mime glyph carries nothing the progress + title
            // don't — drop it and let the ring own the picture zone. The ring is
            // constrained in the layout to the area above the title caption
            // (dense tiles, a bare square, fill the whole tile), so it never
            // overlaps the title. No bottom bar / inline percent — the ring's
            // own percent is the readout. (progress_row/progress_text don't
            // exist in the grid layout any more; null-safe either way.)
            if (holder.imageProgress != null) {
                holder.imageProgress.setVisibility(View.VISIBLE);
                holder.imageProgress.setIndeterminate(retrieving);
                // No percentage (a live recording, an unknown length): the
                // ring states the size as it grows, where a percentage goes,
                // or an endless ring says nothing. Not as a caption line: it
                // pushed the title up into the ring.
                holder.imageProgress.setIndeterminateLabel(
                        retrieving && !processing && entity.getFileSize() > 0
                                ? Utils.readableFileSize(entity.getFileSize()) : null);
                if (!retrieving) {
                    holder.imageProgress.setProgress(entity.getFileProgress());
                }
            }
            // No placeholder GLYPH — the ring is the focal element and a glyph
            // behind it would compete — but the tile still takes the fallback
            // GROUND rather than the bare card. Two reasons: it matches the
            // art-less finished tile beside it (a slot with no artwork looks the
            // same whatever the state), and it is what lets the scrim come off.
            // On the bare card the white title was 1.23:1 in LIGHT theme and the
            // scrim was the only thing holding it up; on this ground the title
            // takes FallbackInks (14.0:1 light / 14.0:1 dark) and the gradient
            // is pure decoration.
            // clearSafe cancels any in-flight load that could paint over it.
            GlideHelper.clearSafe(holder.image);
            holder.image.setImageDrawable(new ColorDrawable(
                    MimeTypeThumbnail.groundColor(holder.itemView.getContext())));
            holder.image.setTag(null);

            if (!holder.denseTile) {
                // Normal tile keeps the title in its caption below the ring
                // (dense is a bare square with no caption). With no thumbnail to
                // identify it, the title is the only identifier — so show it for
                // EVERY type, overriding the image-hide rule (which assumes a
                // real thumbnail exists).
                setVisible(holder.bottomBlock, true);
                setVisible(holder.mimeText, false);
                setVisible(holder.mimeDuration, false);
                if (holder.fileName != null) {
                    String name = entity.getFileName();
                    holder.fileName.setText(name);
                    setVisible(holder.fileName, !TextUtils.isEmpty(name));
                }
                // "Finishing…" (post-download mux) gets an explicit caption line
                // under the title; an ordinary download leans on the ring alone.
                if (processing && holder.statusText != null) {
                    holder.statusText.setText(R.string.download_finishing);
                    holder.statusText.setTextColor(mFallbackInks.status);
                    setVisible(holder.statusText, true);
                } else {
                    setVisible(holder.statusText, false);
                }
            }
        }else {
            setVisible(holder.progressRow, true);
            // Bar tints: indicator in brand coral (the 'live' signal)
            // and track in the same coral at ~20 % alpha so it reads
            // as a subtle channel beneath, not a saturated wash. M3
            // LinearProgressIndicator takes raw int colors; the
            // indicator color applies to both determinate and
            // indeterminate states.
            if (holder.progressBar != null) {
                // Indicator is progress_indicator, NOT colorPrimary: the bar has
                // to separate from its own track, and in light theme nothing
                // lighter than #f0716c can (white tops out at 2.88:1). See the
                // resource comment.
                holder.progressBar.setIndicatorColor(mProgressIndicator);
                holder.progressBar.setTrackColor(mDefaultPrimaryAlpha);
            }
            if(holder.progressText != null){
                holder.progressText.setText(
                        processing ? holder.itemView.getContext().getString(R.string.download_finishing)
                        : retrieving ? Utils.readableFileSize(entity.getFileSize())
                        : String.format(Locale.US, "%d%%", entity.getFileProgress()));
            }
            if(holder.progressBar != null){
                holder.progressBar.setIndeterminate(retrieving);
                if (!retrieving) holder.progressBar.setProgress(entity.getFileProgress());
            }
            Tracing.begin("Glide.loadFallback");
            try { GlideHelper.loadFallback(entity, holder.image); }
            finally { Tracing.end(); }
        }
    }

    private void bindFinished(DownloadViewHolder holder, DownloadEntity entity, boolean isGrid) {
        Tracing.begin(isGrid ? "bind:finished(grid)" : "bind:finished(list)");
        try {
            bindFinishedInner(holder, entity, isGrid);
        } finally { Tracing.end(); }
    }

    private void bindFinishedInner(DownloadViewHolder holder, DownloadEntity entity, boolean isGrid) {
        String mimeType = entity.getFileMimeType();
        // The type's secondary metadatum, shown as a distinct element (the badge
        // overlay in grid, appended to the finished meta line in list) — never
        // folded into the mime-type label.
        String secondary = secondaryMetaLabel(entity, mimeType);

        if (isGrid) {
            // Grid meta row reads "VIDEO · duration · size" (or
            // "VIDEO · resolution · size" for images), dropping whichever facts
            // something else on screen already states. Date always stays out —
            // the section header carries it, in grid as in list. (mimeDuration
            // is absent in the dense tile, which shows no text at all.)
            //
            // Which facts drop, and when: DownloadFacts.grid.
            if (holder.mimeDuration != null) {
                // The " · " separator is prepended HERE rather than appended to
                // the mime label, so neither token can leave a dangling
                // separator: a non-FINISHED tile hides mimeDuration entirely
                // (mime stands alone), and a filter-suppressed mime
                // (mSuppressMime) leaves the facts without a leading "·".
                // That's also why the layout gives mime_duration no start
                // margin — the separator carries the gap.
                String label = DownloadFacts.grid(secondary, entity.getFileSize(),
                        mGroupingSort == Sorting.SORT_SIZE, mSuppressMime);
                boolean mimeShown = holder.mimeText != null
                        && holder.mimeText.getVisibility() == View.VISIBLE;
                String shown = TextUtils.isEmpty(label) ? ""
                        : (mimeShown ? " · " + label : label);
                // ── Cloud-backup mark, TRAILING this row (see CloudMark.trailing;
                // the list's twin is the LEADING mark on its facts line). The
                // row stays visible for the mark alone when every text fact
                // dropped (a filtered file of unknown size) — a backed-up file
                // never loses its state to a display rule. gapBefore is off
                // only when nothing at all precedes the glyph in the row.
                if (isBackupInFlight(entity)) {
                    bindBackupInFlight(holder, entity, true);
                } else if (isBackedUp(entity)) {
                    holder.mimeDuration.setVisibility(View.VISIBLE);
                    holder.mimeDuration.setText(mCloudMark.trailing(
                            holder.mimeDuration, shown, !shown.isEmpty() || mimeShown));
                    // The span is invisible to TalkBack; say the state out loud.
                    holder.mimeDuration.setContentDescription(TextUtils.isEmpty(label)
                            ? mContext.getString(R.string.cloud_backed_up_desc)
                            : label + ", " + mContext.getString(R.string.cloud_backed_up_desc));
                } else if (!shown.isEmpty()) {
                    holder.mimeDuration.setVisibility(View.VISIBLE);
                    holder.mimeDuration.setText(shown);
                    holder.mimeDuration.setContentDescription(null);
                }
            }
        }

        if (!isGrid && holder.statusText != null) {
            holder.statusText.setTextColor(MaterialColors.getColor(
                    holder.statusText,
                    com.google.android.material.R.attr.colorOnSurfaceVariant));
            String facts = getFinishedLabel(holder, entity,
                    headerStatesDate(entity.getFileDate()),
                    mGroupingSort == Sorting.SORT_SIZE);
            // ── Cloud-backup mark, LEADING this line (Drive's placement) ──
            // Drive puts its status glyphs — shared, starred, unread — at the
            // head of the row's secondary line, at text size, and simply lets
            // rows without one start flush. Its meta line is therefore ragged
            // between rows and reads fine, which is the evidence that the
            // "ragged column" objection recorded against the 1.1.87 mark was
            // overweighted.
            //
            // It goes on THIS line and not the one above because line 2 opens
            // with the all-caps VIDEO label, which forms a hard vertical column
            // down the list — that column is the only thing that made an indent
            // visible. This line opens with a duration (0:26, 11:53, 2:38:25),
            // already a different width on every row, so there is no column for
            // the mark to break. It is also the dimmer housekeeping line, which
            // is the right register for a quiet state.
            //
            // LEADING, not inside the line: the three earlier attempts put the
            // mark BETWEEN the separator and the domain, i.e. inside a phrase,
            // where it interrupted the reading rather than prefixing it. A
            // leading mark also has only ONE gutter to get right.
            // No status check: bindFinishedInner is only reached from
            // 'case Download.FINISHED ->', so the row is finished by
            // construction (an in-flight or failed download isn't backed up).
            if (isBackupInFlight(entity)) {
                bindBackupInFlight(holder, entity, false);
            } else if (isBackedUp(entity)) {
                holder.statusText.setText(mCloudMark.leading(holder.statusText, facts));
                // The span is invisible to TalkBack; say the state out loud.
                holder.statusText.setContentDescription(
                        mContext.getString(R.string.cloud_backed_up_desc)
                                + (facts.isEmpty() ? "" : ", " + facts));
            } else {
                holder.statusText.setText(facts);
                holder.statusText.setContentDescription(null);
            }
            holder.statusText.setVisibility(View.VISIBLE);
        }

        Tracing.begin("Glide.load(finished)");
        try { GlideHelper.load(entity, mRequestOptions, holder.image); }
        finally { Tracing.end(); }
        if (GlideHelper.isThumbnailStruck(entity.getId())) {
            mShownStruck.add(entity.getId());
        }
    }

    /**
     * The in-flight form of the cloud mark: the dimmed glyph beside
     * "Backing up… · 32%" (or "Backing up…" before the first byte), IN PLACE
     * of the row's facts for the duration — the state is the one fact that
     * matters about the row right now, and the facts come back with the full
     * rebind the moment the work ends (see {@link #PAYLOAD_BACKUP}). Reached
     * from the full bind (a row scrolled in mid-backup) and from the progress
     * payload (a tick on a row already on screen), so both paint identically.
     *
     * <p>Grid: the meta row becomes the progress alone, the mime label hidden
     * for the duration — "VIDEO · Backing up… · 32% [cloud]" overran the tile
     * in the longer locales ("VÍDEO · Haciendo copia… · 32%"), and the mark
     * trails, so an overrun clipped the mark first. List: the facts line
     * leads with the dimmed mark like the solid one does.
     */
    private void bindBackupInFlight(DownloadViewHolder holder, DownloadEntity entity,
                                    boolean isGrid) {
        Integer pct = mBackupProgress.get(backupKey(entity));
        String label = mContext.getString(R.string.cloud_backup_transfer_uploading);
        if (pct != null && pct >= 0) {
            label = label + " · " + String.format(Locale.US, "%d%%", pct);
        }
        if (isGrid) {
            if (holder.mimeDuration == null) {
                return; // the dense tile shows no text at all
            }
            if (holder.mimeText != null) {
                holder.mimeText.setVisibility(View.GONE);
            }
            holder.mimeDuration.setVisibility(View.VISIBLE);
            holder.mimeDuration.setText(mCloudMark.trailing(
                    holder.mimeDuration, label, true, true));
            holder.mimeDuration.setContentDescription(label);
        } else if (holder.statusText != null) {
            holder.statusText.setTextColor(MaterialColors.getColor(
                    holder.statusText,
                    com.google.android.material.R.attr.colorOnSurfaceVariant));
            holder.statusText.setText(mCloudMark.leading(holder.statusText, label, true));
            holder.statusText.setContentDescription(label);
            holder.statusText.setVisibility(View.VISIBLE);
        }
    }


    /**
     * Returns the cached "<duration> · <size> · <date>" label, rebuilding only
     * when the holder is bound to a different entity or the row's size /
     * date actually changed (rare for FINISHED — these are terminal
     * fields). Saves one Utils.getFileSize, one DateUtils.getFileDate,
     * and one String concatenation per scroll re-bind of the same row.
     */
    private static String getFinishedLabel(DownloadViewHolder holder, DownloadEntity entity,
                                           boolean omitDate, boolean omitSize) {
        long id = entity.getId();
        long size = entity.getFileSize();
        long date = entity.getFileDate();
        // The omit flags are part of the key: the same row yields a different
        // label when the grouping changes (or when a "Today" row ages into
        // "Older"), so a stale cached label would otherwise survive the re-sort.
        if (holder.cachedFinishedLabel != null
                && holder.cachedFinishedKeyId == id
                && holder.cachedFinishedKeySize == size
                && holder.cachedFinishedKeyDate == date
                && holder.cachedFinishedKeyOmitDate == omitDate
                && holder.cachedFinishedKeyOmitSize == omitSize) {
            return holder.cachedFinishedLabel;
        }
        Tracing.begin("finishedLabel:miss");
        try {
            // Size and date each drop when the section header already groups
            // by it (setGroupingSort). The duration / resolution / language
            // LEADS, as in the grid caption: the two used to state the same
            // facts in opposite orders.
            String text = DownloadFacts.list(secondaryMetaLabel(entity, entity.getFileMimeType()),
                    size, omitSize, omitDate ? null : DateUtils.getFileDate(date));
            holder.cachedFinishedKeyId = id;
            holder.cachedFinishedKeySize = size;
            holder.cachedFinishedKeyDate = date;
            holder.cachedFinishedKeyOmitDate = omitDate;
            holder.cachedFinishedKeyOmitSize = omitSize;
            holder.cachedFinishedLabel = text;
            return text;
        } finally { Tracing.end(); }
    }

    private void bindError(DownloadViewHolder holder, DownloadEntity entity, boolean isGrid) {
        Tracing.begin(isGrid ? "bind:error(grid)" : "bind:error(list)");
        try {
            bindErrorInner(holder, entity, isGrid);
        } finally { Tracing.end(); }
    }

    private void bindErrorInner(DownloadViewHolder holder, DownloadEntity entity, boolean isGrid) {
        // The dense tile hides its scrim block by default (pure thumbnail);
        // an ERROR row is the one state that must surface text, so re-show
        // it. No-op for the other layouts (list has no block; grid shows it).
        setVisible(holder.bottomBlock, true);
        if (holder.statusText != null) {
            // The LIST takes colorPrimary (the accent, on the theme surface).
            // The GRID tile paints the mime fallback ground behind an ERROR row,
            // and on the light theme's cream colorPrimary is 2.1:1 — so the
            // grid takes FallbackInks.status, the brand hue darkened until it
            // clears 4.5:1 there (and colorPrimary itself in dark theme, where
            // it reads at 5.08:1 on the warm charcoal). mDefaultPrimary is the
            // cached android.R.attr.colorPrimary (com.google.android.material
            // .R.attr does not export colorPrimary; it lives in the platform /
            // appcompat namespace).
            holder.statusText.setTextColor(isGrid ? mFallbackInks.status : mDefaultPrimary);
            int errorId = MessageHelper.getResourceIdFromCode(entity.getFileErrorType());
            holder.statusText.setText(errorId);
            holder.statusText.setVisibility(View.VISIBLE);
        }
        hideGridMimeRow(holder, isGrid);
        Tracing.begin("Glide.loadFallback");
        try { GlideHelper.loadFallback(entity, holder.image); }
        finally { Tracing.end(); }
    }

    /**
     * A grid tile that states an error or "Queued" drops its mime row: with
     * title, type and status the caption is three lines tall and the title
     * runs over the centred glyph, which already says the type.
     */
    private void hideGridMimeRow(DownloadViewHolder holder, boolean isGrid) {
        if (!isGrid) {
            return;
        }
        setVisible(holder.mimeText, false);
        setVisible(holder.rowMime, false);
    }

    private void bindQueued(DownloadViewHolder holder, DownloadEntity entity, boolean isGrid) {
        Tracing.begin(isGrid ? "bind:queued(grid)" : "bind:queued(list)");
        try {
            bindQueuedInner(holder, entity, isGrid);
        } finally { Tracing.end(); }
    }

    private void bindQueuedInner(DownloadViewHolder holder, DownloadEntity entity, boolean isGrid) {
        // Both surfaces state the pending state in words — without the label, a
        // grid QUEUED tile is just glyph + title + mime and reads as a broken
        // FINISHED tile (nothing says it hasn't started; the X action icon is
        // the only tell). The INK splits per surface, the CloudBackup
        // TransferVH rule: the grid label sits on the mime fallback ground,
        // where a theme-surface ink is wrong in one theme or the other — there
        // it takes FallbackInks.status, the ink the tile's other two status
        // lines ("Finishing…", errors) already use on that ground (see
        // bindErrorInner). The list label is on the theme surface and keeps
        // the muted colorOnSurfaceVariant — coral there would make a calm
        // waiting state read like an error. (Dense-mosaic QUEUED is untouched:
        // its bottom_block stays hidden, the pure-thumbnail contract.)
        if (holder.statusText != null) {
            holder.statusText.setTextColor(isGrid
                    ? mFallbackInks.status
                    : MaterialColors.getColor(
                            holder.statusText,
                            com.google.android.material.R.attr.colorOnSurfaceVariant));
            holder.statusText.setText(R.string.download_queued);
            holder.statusText.setVisibility(View.VISIBLE);
        }
        hideGridMimeRow(holder, isGrid);
        Tracing.begin("Glide.loadFallback");
        try { GlideHelper.loadFallback(entity, holder.image); }
        finally { Tracing.end(); }
    }


    // ── Helpers ──────────────────────────────────────────────────────────

    private static void setVisible(@Nullable View view, boolean visible) {
        if (view != null) view.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    /**
     * Returns the cached mime label for the given mime type, lazily
     * populating both the bare and list-mode (with " · " suffix)
     * variants on first miss. Null-safe — a null mime type returns
     * null (the caller hides the label).
     */
    private @Nullable String mimeLabelFor(@Nullable String mimeType, boolean isGrid) {
        if (mimeType == null) return null;
        HashMap<String, String> cache = isGrid ? mMimeLabelCache : mMimeLabelListCache;
        String cached = cache.get(mimeType);
        if (cached != null) return cached;
        Tracing.begin("mimeLabel:miss");
        try {
            String base = FileUriHelper.getLongMimeText(mContext, mimeType);
            if (base == null) return null;
            String label = isGrid ? base : base + " · ";
            cache.put(mimeType, label);
            return label;
        } finally { Tracing.end(); }
    }

    /**
     * The single secondary metadatum for an item, chosen by type: duration
     * (video/audio), resolution (image), or language (subtitle). Rendered as a
     * distinct element — the badge overlay in grid, appended to the finished
     * meta line in list — never folded into the mime-type label.
     */
    private static @Nullable String secondaryMetaLabel(DownloadEntity entity, @Nullable String mimeType) {
        if (FileUriHelper.isVideo(mimeType) || FileUriHelper.isAudio(mimeType)) {
            return DateUtils.compactDuration(entity.getDurationFormatted());
        }
        if (FileUriHelper.isImage(mimeType) || FileUriHelper.isSVG(mimeType)) {
            return entity.getFileResolution();
        }
        return entity.getFileLanguage();
    }

    private void setActionIcon(DownloadViewHolder holder, boolean isGrid, int iconRes) {
        // The ⋮ is an AppCompatImageButton in both list and grid (it was a
        // MaterialButton: see Theme.FireDown.More.ImageButton).
        if (holder.actionButton instanceof ImageView btn) {
            btn.setImageResource(iconRes);
            // Cached tint CSL — see mActionIconTintListCsl. Was a
            // MaterialColors.getColor + ColorStateList.valueOf on every
            // bind; both are tiny on their own, but the bind path runs
            // for every visible row on every scroll, and the int never
            // changes after the theme is resolved.
            // The grid ⋮ follows the tile's ground (holder.photoTile — see
            // applyGridTileGround); this runs from the selection-payload rebind
            // too, where the ground pass does not, so it must not assume white.
            ImageViewCompat.setImageTintList(btn, isGrid
                    ? (holder.photoTile ? mActionIconTintGridCsl : mFallbackInks.action)
                    : mActionIconTintListCsl);
        }
    }

    // ── ViewHolders ─────────────────────────────────────────────────────

    /**
     * The Downloads list's recycled-view pool: room for a screenful and more
     * of each row type, instead of RecyclerView's 5.
     *
     * <p>Why: a grid screen shows ~14 tiles, split across several view types
     * (finished, error, placeholder, …), each with its own pool of 5. A fling
     * returns a screenful of tiles and asks for another, so the pool overflowed,
     * spares were dropped, and the next screen INFLATED new tiles — 11.8 ms
     * each on a Galaxy A42 (33 inflations in a warm ten-second fling trace,
     * ~70% of the frames that missed their deadline), against ~4 ms to rebind
     * a pooled one.
     *
     * <p>Sized as each type is seen, because the list is a ConcatAdapter that
     * isolates (renumbers) view types: the numbers are only known at runtime.
     * A row (real or placeholder) carries the mode it was inflated for
     * ({@code R.id.download_pool_mode}); the pool keeps only the current
     * mode's rows ({@link RowPool#setMode}: a grid/list/dense switch empties
     * it, and the old mode's rows recycled after it are dropped, as a full
     * pool drops — nothing asks for them again). A pooled tile holds no bitmap
     * (onViewRecycled clears its Glide request), so the cost is views only.
     * Headers get 8, banner holders the default.
     */
    public static RecyclerView.RecycledViewPool newRecycledViewPool() {
        return new RowPool();
    }

    public static final class RowPool extends RecyclerView.RecycledViewPool {
        public static final int MODE_LIST = 0;
        public static final int MODE_GRID = 1;
        public static final int MODE_DENSE = 2;
        static final int ROWS = 30;
        static final int HEADERS = 8;
        static final int DEFAULT = 5;   // RecyclerView's own
        /** The maximum set for each (runtime) type: re-applied whenever what a
         *  type needs differs, so a renumbering can never leave a row type at
         *  the header cap or the reverse. */
        private final android.util.SparseIntArray mMax = new android.util.SparseIntArray();
        private int mMode = -1;   // unknown: keep every mode

        /** The list's current mode; a change empties the pool. */
        public void setMode(int mode) {
            if (mode != mMode) {
                mMode = mode;
                clear();
            }
        }

        @Override
        public void putRecycledView(RecyclerView.ViewHolder scrap) {
            int want;
            if (scrap.itemView.getTag(R.id.download_pool_mode) instanceof Integer mode) {
                if (mMode >= 0 && mode != mMode) return;   // another mode's row: dropped
                want = ROWS;
            } else {
                want = scrap instanceof HeaderViewHolder ? HEADERS : DEFAULT;
            }
            int type = scrap.getItemViewType();
            if (mMax.get(type, -1) != want) {
                mMax.put(type, want);
                setMaxRecycledViews(type, want);
            }
            super.putRecycledView(scrap);
        }
    }

    static class DownloadViewHolder extends RecyclerView.ViewHolder
            implements View.OnClickListener, View.OnLongClickListener {

        final OnItemClickListener listener;
        final MaterialCardView item;
        final AppCompatImageView selected;
        final AppCompatImageView image;
        /** Absent (null) in the dense tile, which renders no text/chrome. */
        final @Nullable TextView mimeText;
        /** The grid tile's mime + facts row; null in the list and dense layouts. */
        final @Nullable View rowMime;
        final @Nullable TextView fileName;
        final @Nullable TextView fileUrl;
        final @Nullable View actionButton;
        /** Whether the grid tile currently shows a REAL picture (white ⋮ over
         *  the scrim) or the mime placeholder (FallbackInks.action). Written by
         *  applyGridTileGround on every full bind and READ by setActionIcon, so
         *  the selection-payload rebind — which re-tints the ⋮ without
         *  re-running the ground pass — keeps the placeholder ink. Shipped bug:
         *  after a multi-select round every visible placeholder tile came back
         *  with a white ⋮ on the light theme's cream, except the one row that
         *  happened to get a full bind. */
        boolean photoTile;
        /** True for the dense (images-filter) square tile — pure thumbnail;
         *  bindFull keeps its scrim block hidden except for ERROR. */
        final boolean denseTile;

        // Status-specific (nullable — not all layouts have all views)
        final @Nullable ProgressOverlayView imageProgress;
        final @Nullable View progressRow;
        final @Nullable TextView progressText;
        final @Nullable LinearProgressIndicator progressBar;
        // Unified FINISHED / QUEUED / ERROR slot. Replaces the three
        // separate TextViews — finishedText / queuedText / errorText —
        // that the layout used to carry as mutually-exclusive
        // children. The recycler builds one view per row instead of
        // three, and bind* methods set text + color directly.
        final @Nullable TextView statusText;
        final @Nullable TextView mimeDuration;
        final @Nullable View bottomBlock;
        /** Quiet "backed up to cloud" marker overlay, shown only for a FINISHED
         *  backed-up file — DENSE mosaic tile only now: the white shadowed
         *  cloud_badge at the tile's BOTTOM-END corner (the Google-Photos
         *  placement; a bare tile has no text line to carry the mark). The
         *  captioned grid tile appends it to the meta row (CloudMark.trailing)
         *  and the list row leads its facts line with it (CloudMark.leading), so
         *  this is null on both those holders. Fully declared in the layout;
         *  the adapter only toggles visibility. */
        final @Nullable AppCompatImageView cloudBadge;

        // Cache for the FINISHED row's "<size> - <date>" label. Built
        // from Utils.getFileSize + DateUtils.getFileDate, both of
        // which allocate; without the cache every bindFinished call
        // re-formats the same string. Keyed by id+size+date so a
        // size update (rare for FINISHED rows) invalidates cleanly,
        // and a recycled holder bound to a different entity rebuilds
        // on the first id mismatch. Cleared in onViewRecycled too.
        long cachedFinishedKeyId = Long.MIN_VALUE;
        long cachedFinishedKeySize = Long.MIN_VALUE;
        long cachedFinishedKeyDate = Long.MIN_VALUE;
        boolean cachedFinishedKeyOmitDate;
        boolean cachedFinishedKeyOmitSize;
        @Nullable String cachedFinishedLabel;

        // Cache for the parsed domain string. WebUtils.getDomainName
        // does URI construction + getHost + regex strip per call;
        // keyed by entity id only — URL field changes go through a
        // delete+reinsert (different id), so a matching id implies
        // the same logical URL. Earlier version also checked
        // string-identity of the URL reference and broke when Room
        // re-hydrated the entity (new String for same logical URL,
        // identity mismatch, cache always missed).
        long cachedDomainEntityId = Long.MIN_VALUE;
        @Nullable String cachedDomain;

        DownloadViewHolder(View view, OnItemClickListener onItemClickListener, boolean denseTile) {
            super(view);
            listener = onItemClickListener;
            this.denseTile = denseTile;

            item = view.findViewById(R.id.item);
            selected = view.findViewById(R.id.item_download_selected);
            image = view.findViewById(R.id.image);
            mimeText = view.findViewById(R.id.mime_text);
            rowMime = view.findViewById(R.id.row_mime);
            fileName = view.findViewById(R.id.file_name);
            fileUrl = view.findViewById(R.id.file_url);

            // Unified action button ID
            actionButton = view.findViewById(R.id.item_download_action);

            // Status views (null-safe across list/grid layouts)
            imageProgress = view.findViewById(R.id.image_progress);
            progressRow = view.findViewById(R.id.progress_row);
            progressText = view.findViewById(R.id.progress_text);
            progressBar = view.findViewById(R.id.progress_bar);
            statusText = view.findViewById(R.id.status_text);
            mimeDuration = view.findViewById(R.id.mime_duration);
            bottomBlock = view.findViewById(R.id.bottom_block);
            cloudBadge = view.findViewById(R.id.cloud_badge);

            image.setClipToOutline(true);

            item.setOnClickListener(this);
            item.setOnLongClickListener(this);
            selected.setOnClickListener(this);
            if (actionButton != null) {
                actionButton.setOnClickListener(this);
                Utils.expandTouchArea(actionButton);
            }
        }

        @Override
        public void onClick(View v) {
            // Use binding (local) position so peek() into this PagingDataAdapter
            // stays correct when wrapped in a ConcatAdapter that prepends rows.
            int pos = getBindingAdapterPosition();
            if (listener != null) listener.onItemClick(pos, v.getId());
        }

        @Override
        public boolean onLongClick(View v) {
            int pos = getBindingAdapterPosition();
            if (listener != null) {
                listener.onLongClick(pos, v.getId());
                return true;
            }
            return false;
        }
    }

    static class HeaderViewHolder extends RecyclerView.ViewHolder {
        final TextView text;
        final TextView subtitle;

        HeaderViewHolder(View view) {
            super(view);
            text     = view.findViewById(R.id.item_header);
            subtitle = view.findViewById(R.id.item_header_subtitle);
        }
    }

    /** "{n} files · {size}", or just "{n} files" when the total is
     *  unknown. fileSize comes from Content-Length at request creation
     *  time; HLS / live streams and any source without a length
     *  header land as 0, which would otherwise render the active
     *  "Downloading" section header as "2 files · 0 B" — accurate to
     *  the data but useless to read. Same gate handles the rare
     *  finished-but-size-unset edge case for free.
     *  <p>Pluralization is light — Java's
     *  {@code Resources.getQuantityString} is fine here but the
     *  English "1 file / N files" split is the only locale rule
     *  that matters for this header today. */
    private static String formatGroupSubtitle(@NonNull Context ctx, @NonNull GroupAggregate agg) {
        String files = ctx.getResources().getQuantityString(
                R.plurals.downloads_group_files, agg.count, agg.count);
        if (agg.totalSize <= 0) return files;
        return files + " · " + Utils.readableFileSize(agg.totalSize);
    }

    static class EmptyViewHolder extends RecyclerView.ViewHolder {
        EmptyViewHolder(View view) { super(view); }
    }
}