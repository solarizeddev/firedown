package com.solarized.firedown.phone.fragments;

import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.drawable.DrawableCompat;
import androidx.core.view.MenuProvider;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.ViewModelProvider;
import androidx.paging.LoadState;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.color.MaterialColors;
import com.google.android.material.snackbar.Snackbar;
import com.solarized.firedown.Preferences;
import com.solarized.firedown.R;
import com.solarized.firedown.data.TaskEvent;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.data.models.DownloadsViewModel;
import com.solarized.firedown.data.models.TaskViewModel;
import com.solarized.firedown.manager.ServiceActions;
import com.solarized.firedown.ui.adapters.DownloadItemAdapter;
import com.solarized.firedown.ui.diffs.DownloadDiffCallback;
import com.solarized.firedown.ui.OnItemClickListener;
import com.solarized.firedown.utils.FileUriHelper;
import com.solarized.firedown.Keys;
import com.solarized.firedown.utils.NavigationUtils;


public class VaultFragment extends BaseDownloadFragment implements OnItemClickListener {

    private static final String TAG = VaultFragment.class.getSimpleName();

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mGridPreference = Preferences.SORT_VAULT_LIST;
        mDestinationTitle = R.string.navigation_vault;
        mCurrentDestinationId = R.id.vault;
        // Grid is the default view for the vault too (matches Downloads). No
        // semantic inversion (the stored bool still means grid=true) and the
        // default isn't persisted, so an untouched install gets grid while
        // anyone who explicitly toggled to list keeps their stored choice — no
        // new pref key needed.
        mEnableGrid = mSharedPreferences.getBoolean(mGridPreference, true);

        mDownloadsViewModel = new ViewModelProvider(this).get(DownloadsViewModel.class);
        mTaskViewModel = new ViewModelProvider(this).get(TaskViewModel.class);

        // Ensure the vault opens with no search filter
        mDownloadsViewModel.search(null);

        setupBackPressLogic();

    }

    /** The Safe Folder never leaves the device — no backed-up badge here. */
    @Override
    protected boolean showsCloudBadges() {
        return false;
    }

    @Override
    protected boolean isSafeFolder() {
        return true;
    }

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        View v = inflater.inflate(R.layout.fragment_vault, container, false);
        initViews(v);
        setupRecyclerView();
        setupToolbar();
        return v;
    }



    private void setupToolbar() {
        Drawable overflowIcon = mToolbar.getOverflowIcon();
        if (overflowIcon != null) {
            DrawableCompat.setTint(overflowIcon, MaterialColors.getColor(mToolbar, com.google.android.material.R.attr.colorOnSurface));
        }
        mToolbar.setContentInsetsAbsolute(getResources().getDimensionPixelSize(R.dimen.address_bar_inset), 0);
        mToolbar.setNavigationOnClickListener(v -> {
            if (mListLocked) navigateToCancelDialog();
            else if (mActionModeEnabled) stopActionMode();
            else if (isSearchActive()) closeSearchBar();
            else mActivity.leaveScreen();
        });

        mToolbar.addMenuProvider(new MenuProvider() {
            @Override
            public void onCreateMenu(@NonNull Menu menu, @NonNull MenuInflater inflater) {
                if(mActionModeEnabled){
                    inflater.inflate(mListLocked ? R.menu.menu_action_empty : R.menu.menu_action_vault, menu);
                }else{
                    inflater.inflate(R.menu.menu_vault, menu);
                    if (isSearchActive()) {
                        // Search field owns the toolbar row — hide every icon
                        // (open/close calls invalidateMenu to re-evaluate).
                        for (int i = 0; i < menu.size(); i++) menu.getItem(i).setVisible(false);
                    } else {
                        MenuItem actionView = menu.findItem(R.id.action_view);
                        if (actionView != null) actionView.setIcon(mEnableGrid ? R.drawable.ic_view_list_24 : R.drawable.ic_grid_view_24);
                    }
                }
            }

            @Override
            public boolean onMenuItemSelected(@NonNull MenuItem item) {
                return handleMenuAction(item);
            }
        }, getViewLifecycleOwner(), Lifecycle.State.RESUMED);
    }
    private void initViews(View v) {
        mBottomProgressView = v.findViewById(R.id.bottom_progress_view);
        mToolbar = v.findViewById(R.id.toolbar);
        mLCEERecyclerView = v.findViewById(R.id.list_recycler_lcee);
        attachBottomBarCover();
        setupSearchBar(v);
    }

    private void setupRecyclerView() {
        mRecyclerView = mLCEERecyclerView.getRecyclerView();
        mAdapter = new DownloadItemAdapter(getContext(), new DownloadDiffCallback(), this, mEnableGrid);
        observeLiveProgress();
        seedGroupingSort();
        mRecyclerView.setAdapter(mAdapter);
        mRecyclerView.setVerticalScrollBarEnabled(true);

        // Use optimized base class logic for spans and decorations
        configureRecyclerView(mAdapter, mEnableGrid);

        mAdapter.addLoadStateListener(loadStates -> {
            if (mAdapter == null || mLCEERecyclerView == null) return null;
            if (loadStates.getRefresh() instanceof LoadState.NotLoading) {
                if (mAdapter.getItemCount() == 0) {
                    if (isSearchActive() && mSearchEdit != null && mSearchEdit.getText().length() > 0) {
                        // Live search with no matches — "no results", not "the
                        // Safe Folder is empty" (same split as Downloads/History/
                        // Bookmarks search-empty).
                        mLCEERecyclerView.setEmptyText(R.string.empty_list_query);
                        mLCEERecyclerView.setEmptyImageView(R.drawable.ill_small_search);
                    } else {
                        // Safe-Folder-specific copy + the presents illustration,
                        // not the generic balloons / "your downloads will appear
                        // here" (this list is the Safe Folder, not Downloads; it
                        // previously fell through to the recycler_empty_layout
                        // defaults).
                        mLCEERecyclerView.setEmptyText(R.string.empty_list_vault);
                        mLCEERecyclerView.setEmptyImageView(R.drawable.ill_presents);
                    }
                    mLCEERecyclerView.showEmpty();
                }else{
                    mLCEERecyclerView.hideAll();
                }
            }
            handleTransitionTiming();
            return null;
        });
    }


    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        postponeEnterTransition();
        observeViewModelData();
        setupNavigationResultObserver();
    }


    /* Only an unlock moves rows out of this list; a lock run from Downloads only adds rows here. */
    @Override
    protected boolean locksList(ServiceActions action) {
        return action == ServiceActions.DECRYPTION;
    }

    private void observeViewModelData(){
        // Started and Progress are read from the running task (below).
        mTaskViewModel.getObservableEvent().observe(getViewLifecycleOwner(), event -> {
            if (event instanceof TaskEvent.Finished finished) {
                if (finished.getAction() == ServiceActions.ENCRYPTION) return;
                handleTaskFinish(finished.getAction(), finished.getResult());

            } else if (event instanceof TaskEvent.Deleted deleted) {
                showActionSnackbar(R.plurals.complete_delete_files_text, deleted.getCount(), mCurrentDestinationId == R.id.vault);

            } else if (event instanceof TaskEvent.Error error) {
                showActionSnackbar(R.plurals.move_file_fail, error.getCount(), mCurrentDestinationId == R.id.vault);

            } else if (event instanceof TaskEvent.Cancelled) {
                if (isShowingRunningTask()) return;
                mOperationActive = false;
                mListLocked = false;
                stopActionMode();
            }
        });
        observeRunningTask();


        // Observe the specific "Safe" data stream
        mDownloadsViewModel.getSafe().observe(getViewLifecycleOwner(), data ->
                mAdapter.submitData(getLifecycle(), data));

        // Per-group aggregates for header subtitles. Vault uses the
        // separate getSafeAggregates() stream so the count/size reflects
        // only vault-stored items, never the regular downloads list.
        mDownloadsViewModel.getSafeAggregates().observe(getViewLifecycleOwner(),
                aggregates -> { if (aggregates != null) mAdapter.setAggregates(aggregates); });
    }

    @Override
    public void onItemClick(int position, int resId) {

        if (position == RecyclerView.NO_POSITION)
            return;

        Object item = mAdapter.peek(position);
        if (!(item instanceof DownloadEntity e))
            return;

        if (mActionModeEnabled) {
            mAdapter.setSelected(position);
            setActionModeTitle(mAdapter.getSelectedSize());
            return;
        }

        Log.d(TAG, "Vault id: " + getResources().getResourceEntryName(resId));

        if (resId == R.id.item) {
            if (FileUriHelper.isVideo(e.getFileMimeType()) || FileUriHelper.isImage(e.getFileMimeType())) {
                startPlayerActivity(e);
            } else {
                Snackbar.make(mActivity.getSnackAnchorView(), R.string.vault_unsupported, Snackbar.LENGTH_LONG).show();
            }
        } else if (resId == R.id.item_download_action) {
            Bundle bundle = new Bundle();
            bundle.putParcelable(Keys.ITEM_ID, e);
            bundle.putInt(Keys.ITEM_POSITION, position);
            bundle.putBoolean(Keys.IS_INCOGNITO, true);
            NavigationUtils.navigateSafe(mNavController, R.id.dialog_download_options, R.id.vault, bundle);
        }
    }


    @Override
    public void onLongClick(int p, int r) {
        Object item = mAdapter.peek(p);
        if (!(item instanceof DownloadEntity)) return;

        // Don't enter action mode while searching — the two modes conflict
        if (isSearchActive()) return;

        startActionMode(p);
    }

    @Override
    public void onItemVariantClick(int p, int v, int r) {}


}