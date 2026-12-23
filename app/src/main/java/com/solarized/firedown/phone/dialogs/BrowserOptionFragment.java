package com.solarized.firedown.phone.dialogs;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.view.ContextThemeWrapper;
import androidx.appcompat.widget.PopupMenu;
import androidx.appcompat.widget.Toolbar;
import androidx.core.content.ContextCompat;
import androidx.core.content.res.ResourcesCompat;
import androidx.core.graphics.ColorUtils;
import androidx.core.graphics.drawable.DrawableCompat;
import androidx.core.view.MenuProvider;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.ViewModelProvider;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearSmoothScroller;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;
import com.bumptech.glide.ListPreloader;
import com.bumptech.glide.RequestBuilder;
import com.bumptech.glide.RequestManager;
import com.bumptech.glide.integration.recyclerview.RecyclerViewPreloader;
import com.bumptech.glide.util.FixedPreloadSizeProvider;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.solarized.firedown.BuildConfig;
import com.solarized.firedown.GlideHelper;
import com.solarized.firedown.Keys;
import com.solarized.firedown.Preferences;
import com.solarized.firedown.R;
import com.solarized.firedown.data.capture.CaptureItem;
import com.solarized.firedown.data.capture.CaptureSections.BatchSummary;
import com.solarized.firedown.data.entity.BrowserDownloadEntity;
import com.solarized.firedown.data.entity.OptionEntity;
import com.solarized.firedown.data.models.BrowserDownloadViewModel;
import com.solarized.firedown.data.models.FragmentsOptionsViewModel;
import com.solarized.firedown.manager.DownloadRequest;
import com.solarized.firedown.phone.DownloadsActivity;
import com.solarized.firedown.data.capture.CaptureChoice;
import com.solarized.firedown.data.capture.CaptureFacts;
import com.solarized.firedown.data.capture.CaptureMark;
import com.solarized.firedown.ffmpegutils.FFmpegEntity;
import com.solarized.firedown.ffmpegutils.FFmpegUtils;
import com.solarized.firedown.data.models.GeckoStateViewModel;
import com.solarized.firedown.data.models.IncognitoStateViewModel;
import com.solarized.firedown.geckoview.GeckoState;
import com.solarized.firedown.phone.SettingsActivity;
import com.solarized.firedown.phone.VaultActivity;
import com.solarized.firedown.phone.fragments.BaseFocusFragment;
import com.solarized.firedown.ui.CaptureSpacingDecoration;
import com.solarized.firedown.ui.IncognitoColors;
import com.solarized.firedown.ui.OnItemClickListener;
import com.solarized.firedown.ui.adapters.BrowserOptionAdapter;
import com.solarized.firedown.utils.CaptureUrlActions;
import com.solarized.firedown.utils.NavigationUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

import javax.inject.Inject;
import dagger.hilt.android.AndroidEntryPoint;

@AndroidEntryPoint
public class BrowserOptionFragment extends BaseFocusFragment implements OnItemClickListener {

    @Inject SharedPreferences mSharedPreferences;
    private BrowserOptionAdapter mAdapter;
    private BrowserDownloadViewModel mBrowserDownloadViewModel;
    private FragmentsOptionsViewModel mFragmentsViewModel;
    private GridLayoutManager mLayoutManager;
    private Toolbar mToolbar;
    private MaterialCardView mBatchCard;
    private TextView mBatchText;
    private LinearProgressIndicator mBatchProgress;
    private View mDrmCard;
    private View mChoices;
    private MaterialButton mQuality;
    private MaterialButton mCaptions;
    private MaterialCardView mStartedCard;
    private TextView mStartedName;
    private TextView mStartedText;
    private MaterialButton mStartedChange;
    // The list's first row (a CaptureItem type), for the cards' bottom gap.
    private int mFirstItemType = RecyclerView.INVALID_TYPE;
    private boolean mIsIncognito;
    private int mScrollLimit;
    // Set by a tap that OPENS the fold, cleared by the first list that comes
    // back with it open: that list's commit scrolls the fold to the top.
    private boolean mRevealFoldOnCommit;

    // "Still scanning" indicator state. mBusyShown is the debounced, displayed
    // state; mListEmpty mirrors the latest list so a busy/empty change re-renders
    // the right state. Debounced so fast/aborting inspect tasks don't flash.
    // empty+busy → LCEE loading; content+busy → a toolbar spinner (action_progress).
    private MenuItem mProgressMenuItem;
    /** "Options" while selecting; null in the plain menu. */
    private MenuItem mOptionsMenuItem;
    private boolean mListEmpty = true;
    private boolean mBusyShown;
    private static final long SPINNER_HIDE_LINGER_MS = 500L;
    private final Handler mSpinnerHandler = new Handler(Looper.getMainLooper());
    private final Runnable mHideSpinner = () -> { mBusyShown = false; renderListState(); };

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mScrollLimit = Preferences.LIST_LIMIT;
        mIsIncognito = getArguments() != null && getArguments().getBoolean(Keys.IS_INCOGNITO, false);
        mBrowserDownloadViewModel = new ViewModelProvider(this).get(BrowserDownloadViewModel.class);
        mFragmentsViewModel = new ViewModelProvider(mActivity).get(FragmentsOptionsViewModel.class);
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {

        LayoutInflater themedInflater = container != null
                ? LayoutInflater.from(container.getContext())
                : inflater;

        View view = themedInflater.inflate(R.layout.fragment_dialog_browser_options, container, false);

        mToolbar = view.findViewById(R.id.toolbar);
        mLCEERecyclerView = view.findViewById(R.id.list_recycler_lcee);
        mLCEERecyclerView.setEmptyButtonVisibility(View.VISIBLE);
        // One empty state for the whole sheet.
        mLCEERecyclerView.setEmptyText(R.string.capture_empty_message);
        mLCEERecyclerView.setEmptySubText(R.string.capture_empty_subtext);
        mLCEERecyclerView.setEmptyImageView(R.drawable.ill_baloons);

        mBatchCard = view.findViewById(R.id.capture_batch_card);
        mBatchText = view.findViewById(R.id.capture_batch_text);
        mBatchProgress = view.findViewById(R.id.capture_batch_progress);
        mBatchCard.setOnClickListener(v -> openDownloads());
        mStartedCard = view.findViewById(R.id.capture_started_card);
        mStartedName = view.findViewById(R.id.capture_started_name);
        mStartedText = view.findViewById(R.id.capture_started_text);
        mStartedChange = view.findViewById(R.id.capture_started_change);
        mStartedCard.setOnClickListener(v -> openDownloads());
        mChoices = view.findViewById(R.id.capture_choices);
        mQuality = view.findViewById(R.id.capture_quality);
        mCaptions = view.findViewById(R.id.capture_captions);
        mQuality.setOnClickListener(v -> showQualityMenu());
        mCaptions.setOnClickListener(v -> showCaptionsMenu());
        mDrmCard = view.findViewById(R.id.capture_drm_card);
        view.findViewById(R.id.capture_drm_close).setOnClickListener(v -> {
            GeckoState state = currentGeckoState();
            if (state != null) state.dismissProtectedMediaNotice();
            renderDrmNotice();
        });

        if (mIsIncognito) {
            mToolbar.setPopupTheme(R.style.Theme_FireDown_Popup_Vault);
            int onSurface = IncognitoColors.getOnSurface(requireContext(), true);
            mToolbar.setTitleTextColor(onSurface);
            Drawable navIcon = mToolbar.getNavigationIcon();
            if (navIcon != null) DrawableCompat.setTint(navIcon, onSurface);
        }

        // The title starts where the tiles, the cards and the line under it do.
        mToolbar.setContentInsetsRelative(getResources().getDimensionPixelSize(R.dimen.address_bar_inset), 0);

        mLCEERecyclerView.setButtonListener(id -> {
            OptionEntity option = new OptionEntity();
            option.setId(id);
            mFragmentsViewModel.onOptionsSelected(option);
        });

        mRecyclerView = mLCEERecyclerView.getRecyclerView();
        // One grid for the whole mixed list: tiles two to a line, image
        // squares three (on a phone), the Images header and the fold row the
        // full line. The span count is the least common multiple of the two,
        // so both divide it. There is no list/grid toggle — the layout follows
        // the capture's type instead (see CaptureItem).
        int squareColumns = getResources().getInteger(R.integer.capture_columns);
        int tileColumns = getResources().getInteger(R.integer.capture_tile_columns);
        int columns = leastCommonMultiple(squareColumns, tileColumns);
        mLayoutManager = new GridLayoutManager(requireContext(), columns);
        mRecyclerView.setLayoutManager(mLayoutManager);

        // The view's own context, not the activity's: in a private tab the
        // sheet inflates under the incognito overlay, and the adapter resolves
        // its inks from the context it is given.
        mAdapter = new BrowserOptionAdapter(view.getContext(), this);
        mAdapter.setOnFoldClick(this::onFoldClick);
        mAdapter.setOnSelectionChanged(this::updateActionModeTitle);
        mLayoutManager.setSpanSizeLookup(new GridLayoutManager.SpanSizeLookup() {
            @Override
            public int getSpanSize(int position) {
                return mAdapter != null
                        ? mAdapter.spanSize(position, columns, squareColumns, tileColumns)
                        : columns;
            }
        });
        mRecyclerView.setAdapter(mAdapter);
        CaptureSpacingDecoration.attach(mRecyclerView);

        // The RecyclerView's own dimensions don't depend on the adapter
        // (it's match_parent inside the LCEE wrapper) — paging-driven
        // inserts can't resize it, so skip the outer remeasure pass.
        mRecyclerView.setHasFixedSize(true);
        // Default off-screen view cache is 2; bumping it to 8 keeps
        // viewholders that just left the viewport hot, so a quick
        // scroll-back doesn't go through onBindViewHolder again
        // (which would null the ImageView via clearSafe and re-fire
        // a Glide load).
        mRecyclerView.setItemViewCacheSize(8);

        // Defer the preloader and the load-more scroll listener via
        // RecyclerView.post — they have nothing to contribute to first
        // frame, and the bottom sheet's slide-in animation makes any
        // work scheduled here visibly stutter. Building Glide options,
        // RoundedCorners, and the RecyclerViewPreloader callback chain
        // all run AFTER the dialog has painted instead of during it.
        mRecyclerView.post(() -> {
            if (mRecyclerView == null || mAdapter == null) return;

            // Glide's memory cache evicts older bitmaps as the user scrolls
            // through a long list, so the original top-row thumbnails are
            // gone by the time the user scrolls back up — leaving a brief
            // empty frame plus a disk/network round-trip on rebind. Preload
            // 8 items ahead of the scroll direction so the cache stays
            // warm for the tiles about to enter the viewport (they decode at
            // the fixed browser-thumb size, so the preload and the bind share
            // a key). Not the squares: an SVG or GIF square loads through a
            // different branch with no fixed size.
            RequestManager glide = Glide.with(this);

            RecyclerViewPreloader<BrowserDownloadEntity> preloader = new RecyclerViewPreloader<>(
                    glide,
                    new ListPreloader.PreloadModelProvider<>() {
                        @NonNull
                        @Override
                        public List<BrowserDownloadEntity> getPreloadItems(int position) {
                            CaptureItem item = mAdapter != null ? mAdapter.getItemAt(position) : null;
                            if (item == null || item.entity == null
                                    || item.type != CaptureItem.TYPE_TILE) {
                                return Collections.emptyList();
                            }
                            return Collections.singletonList(item.entity);
                        }

                        @Nullable
                        @Override
                        public RequestBuilder<?> getPreloadRequestBuilder(@NonNull BrowserDownloadEntity entity) {
                            if (mAdapter == null) return null;
                            // The adapter's own options, so the preload-warmed
                            // bitmap and the bind-time request share a key.
                            return GlideHelper.preloadBrowser(glide, entity,
                                    mAdapter.optionsFor(entity, CaptureItem.TYPE_TILE));
                        }
                    },
                    new FixedPreloadSizeProvider<>(
                            GlideHelper.browserThumbWidth(),
                            GlideHelper.browserThumbHeight()),
                    8);
            mRecyclerView.addOnScrollListener(preloader);

            mRecyclerView.addOnScrollListener(new RecyclerView.OnScrollListener() {
                @Override
                public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
                    if (!recyclerView.canScrollVertically(1) && newState == RecyclerView.SCROLL_STATE_IDLE) {
                        mScrollLimit += Preferences.LIST_LIMIT;
                        mBrowserDownloadViewModel.loadMore(mScrollLimit);
                    }
                }
            });
        });

        mToolbar.invalidateMenu();
        mToolbar.addMenuProvider(new MenuProvider() {
            @Override
            public void onCreateMenu(@NonNull Menu menu, @NonNull MenuInflater menuInflater) {
                if(mIsIncognito){
                    menuInflater.inflate(mActionModeEnabled ? R.menu.menu_capture_action : R.menu.menu_capture_incognito, menu);
                }else{
                    menuInflater.inflate(mActionModeEnabled ? R.menu.menu_capture_action : R.menu.menu_capture, menu);
                }
                // The "scanning" spinner (absent in the action-mode menu).
                // Re-apply its visibility on every (re)inflate from the
                // current debounced busy state.
                mOptionsMenuItem = menu.findItem(R.id.action_options);
                updateOptionsItem();
                mProgressMenuItem = menu.findItem(R.id.action_progress);
                updateProgressIndicator();
                if (mIsIncognito) {
                    int onSurface = IncognitoColors.getOnSurface(requireContext(), true);
                    for (int i = 0; i < menu.size(); i++) {
                        Drawable icon = menu.getItem(i).getIcon();
                        if (icon != null) DrawableCompat.setTint(icon, onSurface);
                    }
                    Drawable overflow = mToolbar.getOverflowIcon();
                    if (overflow != null) DrawableCompat.setTint(overflow, onSurface);
                }
            }

            @Override
            public boolean onMenuItemSelected(@NonNull MenuItem menuItem) {
                int id = menuItem.getItemId();
                if (id == R.id.action_clear) {
                    mBrowserDownloadViewModel.clearBrowserDownloads();
                    return true;
                } else if (id == R.id.action_options) {
                    CaptureItem item = onlySelected();
                    if (item != null && item.choice.options) {
                        BrowserDownloadEntity entity = item.entity;
                        invalidateActionMode();
                        openOptions(entity, null);
                    }
                    return true;
                } else if (id == R.id.action_download) {
                    processBatchDownload();
                    return true;
                } else if (id == R.id.action_copy_url) {
                    copySelectedUrls();
                    return true;
                } else if (id == R.id.action_select_all) {
                    mAdapter.selectAll();
                    updateActionModeTitle();
                    return true;
                } else if (id == R.id.action_select_all_not) {
                    mAdapter.clearSelection();
                    updateActionModeTitle();
                    return true;
                } else if (id == R.id.action_help) {
                    openCaptureHelp();
                    return true;
                } else if (id == R.id.action_downloads) {
                    openDownloads();
                    return true;
                } else if (id == R.id.action_safe) {
                    mStartForResult.launch(new Intent(requireContext(), VaultActivity.class));
                    return true;
                } else if (id == R.id.action_settings) {
                    mStartForResult.launch(new Intent(requireContext(), SettingsActivity.class));
                    return true;
                }
                return false;
            }
        }, getViewLifecycleOwner(), Lifecycle.State.RESUMED);

        return view;
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        mBrowserDownloadViewModel.getCaptureItems(mScrollLimit).observe(getViewLifecycleOwner(), items -> {

            if (mActionModeEnabled) return;

            mListEmpty = items == null || items.isEmpty();
            mFirstItemType = mListEmpty ? RecyclerView.INVALID_TYPE : items.get(0).type;
            renderListState();
            renderChoices(items);
            renderDrmNotice();
            // The items carry their own presentation (sections, type labels,
            // marks), built in the view model for the list they belong to:
            // no adapter flags, no commit callback to flip them.
            submitListPreservingScroll(items);
        });

        mBrowserDownloadViewModel.getBatchSummary().observe(getViewLifecycleOwner(), this::renderBatch);

        mBrowserDownloadViewModel.getStarted().observe(getViewLifecycleOwner(), this::renderStarted);

        mBrowserDownloadViewModel.getInflight().observe(getViewLifecycleOwner(),
                count -> onInflightChanged(count == null ? 0 : count));

        mBrowserDownloadViewModel.update();
    }


    /**
     * Reacts to the in-flight inspect-task count. The spinner is small and
     * unobtrusive, so show it immediately when work starts and hide it after a
     * short linger once idle — the linger bridges the gaps between bursts so a
     * busy page (hundreds of rapid increments/decrements) doesn't strobe it.
     */
    private void onInflightChanged(int count) {
        if (BuildConfig.DEBUG && mToolbar != null) {
            mToolbar.setSubtitle(count > 0 ? ("queue: " + count) : null);
        }
        if (count > 0) {
            mSpinnerHandler.removeCallbacks(mHideSpinner);
            if (!mBusyShown) {
                mBusyShown = true;
                renderListState();
            }
        } else if (mBusyShown) {
            mSpinnerHandler.removeCallbacks(mHideSpinner);
            mSpinnerHandler.postDelayed(mHideSpinner, SPINNER_HIDE_LINGER_MS);
        }
    }

    /**
     * Owns the LCEE list state: content when non-empty, otherwise the empty
     * state. The toolbar spinner is the single "work happening" cue and is
     * driven independently — see {@link #updateProgressIndicator()} — so it
     * doesn't double up with a centre loading spinner.
     */
    private void renderListState() {
        if (!mActionModeEnabled) {
            if (mListEmpty) {
                mLCEERecyclerView.showEmpty();
            } else {
                mLCEERecyclerView.hideAll();
            }
        }
        updateProgressIndicator();
    }

    /** Open the "play the media before downloading" help screen (the toolbar's Help item). */
    private void openCaptureHelp() {
        OptionEntity option = new OptionEntity();
        option.setId(R.id.action_help);
        mFragmentsViewModel.onOptionsSelected(option);
    }

    /**
     * Toolbar "scanning" spinner — a global "background work" indicator. It
     * tracks only the in-flight count (debounced), independent of whether the
     * list is currently empty. No-op when the menu isn't inflated or is the
     * action-mode menu.
     */
    private void updateProgressIndicator() {
        if (mProgressMenuItem != null) {
            mProgressMenuItem.setVisible(mBusyShown && !mActionModeEnabled);
        }
    }

    /**
     * Submit a new capture list while keeping the user's scroll fixed. The list
     * re-sorts on every emit (current-visit media floats to the top), so as
     * captures stream in — 200+ while a live feed loads — items would
     * otherwise insert/move above the viewport and reflow the grid under the
     * user's finger. Anchor on the first visible item's uid + its top offset and
     * restore it after the diff commits: new rows land off-screen above (scroll
     * up to reveal) instead of yanking the view. When nothing is scrolled past
     * (first load / at the top) we don't anchor, so fresh captures show normally.
     */
    private void submitListPreservingScroll(List<CaptureItem> items) {
        if (mAdapter == null) return;
        if (mLayoutManager == null) {
            mAdapter.submitList(items);
            return;
        }
        if (mRevealFoldOnCommit) {
            int fold = foldPosition(items);
            if (fold < 0) {
                mRevealFoldOnCommit = false;
            } else if (items.get(fold).open) {
                mRevealFoldOnCommit = false;
                mAdapter.submitList(items, () -> revealFold(fold));
                return;
            }
        }
        int firstPos = mLayoutManager.findFirstVisibleItemPosition();
        List<CaptureItem> current = mAdapter.getCurrentList();
        if (firstPos <= 0 || firstPos >= current.size()) {
            // Nothing meaningful to anchor (at the top, or first load).
            mAdapter.submitList(items);
            return;
        }
        // Anchor on the first visible CAPTURE (a header or the divider has no
        // identity that survives a re-sort).
        int anchorPos = firstPos;
        while (anchorPos < current.size() && !current.get(anchorPos).isCapture()) {
            anchorPos++;
        }
        if (anchorPos >= current.size()) {
            mAdapter.submitList(items);
            return;
        }
        final int anchorUid = current.get(anchorPos).uid();
        final View anchorView = mLayoutManager.findViewByPosition(anchorPos);
        final int anchorOffset = anchorView != null ? anchorView.getTop() : 0;
        mAdapter.submitList(items, () -> {
            if (mLayoutManager == null || items == null) return;
            for (int i = 0; i < items.size(); i++) {
                if (items.get(i).isCapture() && items.get(i).uid() == anchorUid) {
                    mLayoutManager.scrollToPositionWithOffset(i, anchorOffset);
                    return;
                }
            }
        });
    }

    /**
     * The fold's own tap (and the screen reader's expand / collapse). Opening
     * it puts the earlier captures UNDER the fold, and the fold usually ends
     * the list, at the bottom of the screen: the captures landed out of
     * sight, the only visible change was the chevron, and the list read as
     * having grown somewhere the user had to go and find (reported
     * on-device). So a tap that opens it scrolls the fold to the top once the
     * opened list is in, and the earlier captures fill the screen under it.
     * Only the tap: the view model also opens the fold by itself on a page
     * that has caught nothing yet, and that must not move the list. Closing
     * scrolls nothing.
     */
    private void onFoldClick() {
        if (mAdapter == null) return;
        List<CaptureItem> current = mAdapter.getCurrentList();
        int fold = foldPosition(current);
        mRevealFoldOnCommit = fold >= 0 && !current.get(fold).open;
        // The view model publishes the rebuilt list synchronously, so the
        // flag has to be set before this call, not after.
        mBrowserDownloadViewModel.toggleEarlier();
    }

    private static int foldPosition(@Nullable List<CaptureItem> items) {
        if (items == null) return -1;
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).type == CaptureItem.TYPE_FOLD) {
                return i;
            }
        }
        return -1;
    }

    /** Scrolls the fold to the top of the list, or as far as the list goes
     *  when what it opened is shorter than the screen. */
    private void revealFold(int position) {
        if (mLayoutManager == null || mRecyclerView == null) return;
        LinearSmoothScroller scroller = new LinearSmoothScroller(mRecyclerView.getContext()) {
            @Override
            protected int getVerticalSnapPreference() {
                return SNAP_TO_START;
            }
        };
        scroller.setTargetPosition(position);
        mLayoutManager.startSmoothScroll(scroller);
    }

    /**
     * Shows the DRM card while the page on screen holds a DRM-protected video
     * (GeckoState.hasProtectedMediaHere): that video is never offered, and
     * without the card the sheet would leave it missing with no reason.
     * Checked with each list change, so a notice that lands while the sheet
     * is open shows too. Its close hides it for this visit of the page.
     */
    private void renderDrmNotice() {
        if (mDrmCard == null) return;
        GeckoState state = currentGeckoState();
        boolean show = state != null && state.hasProtectedMediaHere()
                && !state.isProtectedMediaNoticeDismissed();
        mDrmCard.setVisibility(show ? View.VISIBLE : View.GONE);
        applyCardSpacing();
    }

    @Nullable
    private GeckoState currentGeckoState() {
        return mIsIncognito
                ? new ViewModelProvider(mActivity).get(IncognitoStateViewModel.class).peekCurrentGeckoState()
                : new ViewModelProvider(mActivity).get(GeckoStateViewModel.class).peekCurrentGeckoState();
    }

    /**
     * The gap under the cards above the list. The list's first row decides
     * it, because rows bring different space of their own: a tile or a
     * square none, so the card keeps the sheet's 16dp; a section header its
     * own 16dp of top padding, so the card adds nothing; the fold 12dp
     * (CaptureSpacingDecoration), so the card adds the rest. Either way the
     * card sits 16dp above what follows. Two cards are one grid gap apart.
     */
    private void applyCardSpacing() {
        if (mDrmCard == null || mBatchCard == null) return;
        float density = getResources().getDisplayMetrics().density;
        int toList;
        if (mFirstItemType == CaptureItem.TYPE_HEADER) toList = 0;
        else if (mFirstItemType == CaptureItem.TYPE_FOLD) toList = Math.round(4 * density);
        else toList = Math.round(16 * density);
        boolean drmShown = mDrmCard.getVisibility() == View.VISIBLE;
        setBottomMargin(mDrmCard, toList);
        setBottomMargin(mStartedCard, drmShown
                ? getResources().getDimensionPixelSize(R.dimen.list_spacing) : toList);
        setBottomMargin(mBatchCard, drmShown
                ? getResources().getDimensionPixelSize(R.dimen.list_spacing) : toList);
    }

    private static void setBottomMargin(@NonNull View view, int margin) {
        ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) view.getLayoutParams();
        if (lp.bottomMargin == margin) return;
        lp.bottomMargin = margin;
        view.setLayoutParams(lp);
    }

    /**
     * The batch card above the list: "Saved 3 of 20 · 4 downloading · 13
     * pending", the batch's overall progress along its bottom edge. Hidden
     * while no batch is in flight; once every item settled it stays, as the
     * record of what the batch did, until the sheet closes.
     */
    private void renderBatch(@Nullable BatchSummary summary) {
        if (mBatchCard == null) return;
        if (summary == null || summary.total == 0) {
            mBatchCard.setVisibility(View.GONE);
            return;
        }
        Context context = mBatchCard.getContext();
        SpannableStringBuilder text = new SpannableStringBuilder(
                getString(R.string.capture_batch_saved, summary.saved, summary.total));
        text.setSpan(new ForegroundColorSpan(MaterialColors.getColor(context,
                        com.google.android.material.R.attr.colorOnSurface, Color.BLACK)),
                0, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.setSpan(new StyleSpan(Typeface.BOLD), 0, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (summary.downloading > 0) {
            text.append(" · ").append(getResources().getQuantityString(
                    R.plurals.capture_batch_downloading, summary.downloading, summary.downloading));
        }
        if (summary.pending > 0) {
            text.append(" · ").append(getResources().getQuantityString(
                    R.plurals.capture_batch_pending, summary.pending, summary.pending));
        }
        if (summary.failed > 0) {
            text.append(" · ");
            int start = text.length();
            text.append(getResources().getQuantityString(
                    R.plurals.capture_batch_failed, summary.failed, summary.failed));
            text.setSpan(new ForegroundColorSpan(MaterialColors.getColor(context,
                            androidx.appcompat.R.attr.colorError, Color.RED)),
                    start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        mBatchText.setText(text);
        if (summary.isDone()) {
            mBatchProgress.setVisibility(View.GONE);
        } else {
            mBatchProgress.setIndicatorColor(ContextCompat.getColor(context, R.color.progress_indicator));
            mBatchProgress.setTrackColor(ColorUtils.setAlphaComponent(
                    MaterialColors.getColor(context, android.R.attr.colorPrimary, Color.BLACK), 0x33));
            mBatchProgress.setProgressCompat(summary.percent,
                    mBatchProgress.getVisibility() == View.VISIBLE);
            mBatchProgress.setVisibility(View.VISIBLE);
        }
        mBatchCard.setVisibility(View.VISIBLE);
        applyCardSpacing();
    }

    // ========================================================================
    // The standing choice, and the download a tap just started
    // ========================================================================

    /** "Quality: up to 1080p · Captions: English", each while it changes what a
     *  tap in this list saves. */
    private void renderChoices(@Nullable List<CaptureItem> items) {
        if (mChoices == null) return;
        boolean quality = items != null && CaptureChoice.anyQuality(items);
        boolean captions = items != null && CaptureChoice.anyCaptions(items);
        CaptureChoice.Setting setting = mBrowserDownloadViewModel.getSetting();
        mQuality.setVisibility(quality ? View.VISIBLE : View.GONE);
        mCaptions.setVisibility(captions ? View.VISIBLE : View.GONE);
        setChoice(mQuality, R.string.capture_quality_line, qualityName(setting.maxQuality));
        setChoice(mCaptions, R.string.capture_captions_line,
                setting.captions ? capitalized(Locale.getDefault().getDisplayLanguage())
                        : getString(R.string.capture_captions_off));
        mChoices.setVisibility(quality || captions ? View.VISIBLE : View.GONE);
    }

    /** The value in the brighter ink: it is what changes. */
    private void setChoice(@NonNull MaterialButton button, int line, @NonNull String value) {
        String text = getString(line, value);
        SpannableStringBuilder shown = new SpannableStringBuilder(text);
        int at = text.lastIndexOf(value);
        if (at >= 0) {
            shown.setSpan(new ForegroundColorSpan(MaterialColors.getColor(button,
                            com.google.android.material.R.attr.colorOnSurface)),
                    at, at + value.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        button.setText(shown);
    }

    @NonNull
    private String qualityName(int maxQuality) {
        return maxQuality == CaptureChoice.BEST ? getString(R.string.capture_quality_best)
                : getString(R.string.capture_quality_up_to, maxQuality + "p");
    }

    /** "up to 1080p" inside the line, "Up to 1080p" as an entry of its own. */
    @NonNull
    private static String capitalized(@NonNull String text) {
        return text.substring(0, 1).toUpperCase(Locale.getDefault()) + text.substring(1);
    }

    private void showQualityMenu() {
        PopupMenu popup = choiceMenu(mQuality);
        int now = mBrowserDownloadViewModel.getSetting().maxQuality;
        for (int quality : CaptureChoice.qualities()) {
            popup.getMenu().add(1, quality, Menu.NONE, capitalized(qualityName(quality)))
                    .setChecked(quality == now);
        }
        popup.getMenu().setGroupCheckable(1, true, true);
        popup.setOnMenuItemClickListener(item -> {
            mBrowserDownloadViewModel.setMaxQuality(item.getItemId());
            return true;
        });
        popup.show();
    }

    private void showCaptionsMenu() {
        PopupMenu popup = choiceMenu(mCaptions);
        boolean now = mBrowserDownloadViewModel.getSetting().captions;
        popup.getMenu().add(1, 0, Menu.NONE, R.string.capture_captions_off).setChecked(!now);
        popup.getMenu().add(1, 1, Menu.NONE, getString(R.string.capture_captions_mine_named,
                Locale.getDefault().getDisplayLanguage())).setChecked(now);
        popup.getMenu().setGroupCheckable(1, true, true);
        popup.setOnMenuItemClickListener(item -> {
            mBrowserDownloadViewModel.setCaptions(item.getItemId() == 1);
            return true;
        });
        popup.show();
    }

    @NonNull
    private PopupMenu choiceMenu(@NonNull View anchor) {
        return new PopupMenu(new ContextThemeWrapper(requireContext(), mIsIncognito
                ? R.style.Theme_FireDown_Popup_Vault : R.style.Theme_FireDown_Popup), anchor);
    }

    /** "Downloading in 1080p · Change", then how it went. */
    private void renderStarted(@Nullable BrowserDownloadViewModel.Started started) {
        if (mStartedCard == null) return;
        if (started == null) {
            mStartedCard.setVisibility(View.GONE);
            return;
        }
        int state = started.mark != null ? started.mark.state : CaptureMark.PROGRESS;
        String text;
        if (state == CaptureMark.SAVED) {
            text = getString(R.string.capture_status_saved);
            if (started.quality != null) text += " · " + started.quality;
        } else if (state == CaptureMark.FAILED) {
            text = getString(R.string.capture_status_failed);
        } else {
            text = started.quality != null ? getString(R.string.capture_downloading_in, started.quality)
                    : getString(R.string.downloading);
        }
        mStartedText.setText(text);
        // Which of them, when several run: Change is about this one.
        mStartedName.setText(BrowserOptionAdapter.tileTitle(mStartedName.getContext(), started.capture));
        mStartedChange.setContentDescription(getString(R.string.capture_change) + ", " + mStartedName.getText());
        // Invisible, not gone: the card keeps its height and its words' place.
        mStartedChange.setVisibility(started.replaceable != null ? View.VISIBLE : View.INVISIBLE);
        mStartedChange.setOnClickListener(v -> openOptions(started.capture, started.replaceable));
        mStartedCard.setVisibility(View.VISIBLE);
        applyCardSpacing();
    }

    /**
     * The sheet starts {@code request} for this capture now.
     *
     * @param captions what is saved with it; in a replacement, those the first
     *                 tap saved already are taken out
     * @return whether a card says so (else the caller's message does)
     */
    boolean onDownloadStarting(@NonNull BrowserDownloadEntity entity, @NonNull DownloadRequest request,
                               @NonNull ArrayList<DownloadRequest> captions, boolean replaces) {
        ArrayList<DownloadRequest> all = new ArrayList<>(captions);
        if (replaces) captions.removeIf(c -> mBrowserDownloadViewModel.alreadySaved(entity, c));
        return mBrowserDownloadViewModel.trackStarted(entity, request, all);
    }

    /** The options page of one capture; what it starts takes the place of
     *  {@code replaces}, a running download, when there is one. */
    private void openOptions(@NonNull BrowserDownloadEntity entity, @Nullable OptionEntity.Replaced replaces) {
        OptionEntity option = new OptionEntity();
        option.setId(R.id.item_download_more);
        option.setBrowserDownloadEntity(entity);
        option.setReplaces(replaces);
        mFragmentsViewModel.onOptionsSelected(option);
    }

    /** The one capture selected, or null with none or several. */
    @Nullable
    private CaptureItem onlySelected() {
        if (mAdapter == null || mAdapter.getSelectedSize() != 1) return null;
        int uid = mAdapter.getSelected().iterator().next();
        for (CaptureItem item : mAdapter.getCurrentList()) {
            if (item.isCapture() && item.uid() == uid) return item;
        }
        return null;
    }

    private void updateOptionsItem() {
        if (mOptionsMenuItem == null) return;
        CaptureItem item = onlySelected();
        mOptionsMenuItem.setVisible(item != null && item.choice.options);
    }

    /** What a tap on this item saves, as requests: its own, then its captions'. */
    @NonNull
    private static DownloadRequest requestOf(@NonNull CaptureItem item) {
        FFmpegEntity stream = item.choice.stream;
        // The capture's default goes the way it always did.
        return stream == null || stream == CaptureFacts.defaultVariant(item.entity, FFmpegUtils.FFmpegEntityComparator)
                ? DownloadRequest.from(item.entity) : DownloadRequest.from(item.entity, stream);
    }

    @NonNull
    private static ArrayList<DownloadRequest> captionsOf(@NonNull CaptureItem item) {
        ArrayList<DownloadRequest> captions = new ArrayList<>();
        if (item.choice.caption != null) captions.add(DownloadRequest.from(item.choice.caption));
        return captions;
    }

    /** Downloads, or the Safe Folder in a private tab (whose downloads land
     *  there). The toolbar item and the batch card both land here. */
    private void openDownloads() {
        Class<?> target = mIsIncognito ? VaultActivity.class : DownloadsActivity.class;
        mStartForResult.launch(new Intent(requireContext(), target));
    }

    // ========================================================================
    // Click handling
    // ========================================================================

    @Override
    public void onItemClick(int position, int resId) {
        if (position == RecyclerView.NO_POSITION) return;

        BrowserDownloadEntity entity = mAdapter.getEntityAt(position);
        if (entity == null) return;

        if (mActionModeEnabled) {
            mAdapter.toggleSelected(position);
            updateActionModeTitle();
            return;
        }

        if (resId == R.id.item) {
            CaptureItem item = mAdapter.getItemAt(position);
            if (item != null && item.isCapture()) handlePrimaryItemClick(item);
        } else if (resId == R.id.item_download_more) {
            // A screen reader's action on the tile (it has no button).
            openOptions(entity, null);
        }
    }

    private void handlePrimaryItemClick(@NonNull CaptureItem item) {
        BrowserDownloadEntity entity = item.entity;
        DownloadRequest request = requestOf(item);
        ArrayList<DownloadRequest> captions = captionsOf(item);
        if (mSharedPreferences.getBoolean(Preferences.SETTINGS_SAVE_ASK, Preferences.DEFAULT_SETTINGS_SAVE_ASK)) {
            // "Ask filename" setting is on — navigate to save dialog (entity still needed for display)
            Bundle bundle = new Bundle();
            bundle.putParcelable(Keys.ITEM_ID, entity);
            bundle.putParcelable(Keys.DOWNLOAD_REQUEST, request);
            bundle.putParcelableArrayList(Keys.DOWNLOAD_REQUEST_LIST, captions);
            NavigationUtils.navigateSafe(mNavController, R.id.dialog_save_file, bundle);
        } else {
            OptionEntity option = new OptionEntity();
            option.setId(R.id.start_download);
            option.setBrowserDownloadEntity(entity);
            option.setDownloadRequest(request);
            option.setDownloadRequests(captions);
            mFragmentsViewModel.onOptionsSelected(option);
        }
    }

    // ========================================================================
    // Batch download
    // ========================================================================

    private void processBatchDownload() {
        ArrayList<DownloadRequest> requests = new ArrayList<>();
        ArrayList<BrowserDownloadEntity> captures = new ArrayList<>();
        HashSet<Integer> selectedIds = mAdapter.getSelected();

        for (CaptureItem item : mAdapter.getCurrentList()) {
            BrowserDownloadEntity entity = item.entity;
            if (entity != null && selectedIds.contains(entity.getUid())) {
                requests.add(requestOf(item));
                requests.addAll(captionsOf(item));
                captures.add(entity);
            }
        }

        OptionEntity option = new OptionEntity();
        option.setId(R.id.start_multiple_download);
        option.setDownloadRequests(requests);
        mFragmentsViewModel.onOptionsSelected(option);
        // The batch card counts these down; the rows and squares carry their
        // own marks either way.
        mBrowserDownloadViewModel.startBatch(captures);
        invalidateActionMode();
    }

    /**
     * Multi-select Copy URL: every selected capture's {@link
     * CaptureUrlActions#externalUrl} in list order, one per line (a
     * playlist / Radio Browser batch pastes as-is). Captures with no plain
     * http(s) URL are skipped silently — an empty result copies nothing.
     * Exits selection like the batch download does.
     */
    private void copySelectedUrls() {
        ArrayList<String> urls = new ArrayList<>();
        HashSet<Integer> selectedIds = mAdapter.getSelected();
        for (CaptureItem item : mAdapter.getCurrentList()) {
            BrowserDownloadEntity entity = item.entity;
            if (entity == null || !selectedIds.contains(entity.getUid())) continue;
            String url = CaptureUrlActions.externalUrl(entity);
            if (url != null) {
                urls.add(url);
            }
        }
        CaptureUrlActions.copy(requireView(), urls);
        invalidateActionMode();
    }

    // ========================================================================
    // Action mode
    // ========================================================================

    @Override
    public void onLongClick(int position, int resId) {
        if (mAdapter.getEntityAt(position) == null) return;
        if (!mActionModeEnabled) {
            sendOptionEvent(R.id.divider, null);
            mActionModeEnabled = true;
            mAdapter.setActionMode(true);
            mAdapter.toggleSelected(position);
            updateActionModeTitle();
            mToolbar.invalidateMenu();
            setChoicesEnabled(false);
        }
    }

    /** Still there while selecting, so the tile under the finger doesn't
     *  move, but not to be changed: the list holds still too. */
    private void setChoicesEnabled(boolean enabled) {
        mQuality.setEnabled(enabled);
        mCaptions.setEnabled(enabled);
        mChoices.setAlpha(enabled ? 1f : 0.38f);
        mStartedChange.setEnabled(enabled);
    }

    public boolean isActionMode() {
        return mActionModeEnabled;
    }

    public void invalidateActionMode() {
        mActionModeEnabled = false;
        mAdapter.clearSelection();
        mAdapter.setActionMode(false);
        setChoicesEnabled(true);
        mToolbar.setTitle(R.string.navigation_captured);
        mToolbar.setBackgroundColor(ResourcesCompat.getColor(getResources(), R.color.transparent, null));
        mToolbar.invalidateMenu();
        mBrowserDownloadViewModel.update();
        sendOptionEvent(R.id.divider, null);
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    private void sendOptionEvent(int id, BrowserDownloadEntity entity) {
        OptionEntity option = new OptionEntity();
        option.setId(id);
        option.setBrowserDownloadEntity(entity);
        mFragmentsViewModel.onOptionsSelected(option);
    }

    private void updateActionModeTitle() {
        mToolbar.setTitle(getString(R.string.action_mode_selected, mAdapter.getSelectedSize()));
        updateOptionsItem();
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        mSpinnerHandler.removeCallbacks(mHideSpinner);
        mToolbar = null;
        mBatchCard = null;
        mDrmCard = null;
        mChoices = null;
        mQuality = null;
        mCaptions = null;
        mStartedCard = null;
        mStartedName = null;
        mStartedText = null;
        mStartedChange = null;
        mOptionsMenuItem = null;
        mBatchText = null;
        mBatchProgress = null;
        mAdapter = null;
        mLayoutManager = null;
        mProgressMenuItem = null;
    }

    @Override
    public void onItemVariantClick(int position, int variant, int resId) {
        if (position == RecyclerView.NO_POSITION) return;
        CaptureItem item = mAdapter.getItemAt(position);
        if (item != null && item.isCapture()) {
            handlePrimaryItemClick(item);
        }
    }

    /** The grid's span count for two per-line counts: both must divide it. */
    private static int leastCommonMultiple(int a, int b) {
        int x = Math.max(1, a);
        int y = Math.max(1, b);
        int p = x;
        int q = y;
        while (q != 0) {
            int t = p % q;
            p = q;
            q = t;
        }
        return x / p * y;
    }
}
