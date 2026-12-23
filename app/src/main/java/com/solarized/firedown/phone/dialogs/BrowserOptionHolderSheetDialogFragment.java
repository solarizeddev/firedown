package com.solarized.firedown.phone.dialogs;


import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.os.Bundle;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentManager;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleEventObserver;
import androidx.lifecycle.ViewModelProvider;
import androidx.navigation.NavBackStackEntry;
import androidx.navigation.NavDestination;

import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.snackbar.Snackbar;
import com.solarized.firedown.BaseActivity;
import com.solarized.firedown.Preferences;
import com.solarized.firedown.R;
import com.solarized.firedown.data.entity.BrowserDownloadEntity;
import com.solarized.firedown.data.entity.OptionEntity;
import com.solarized.firedown.data.models.BrowserDownloadViewModel;
import com.solarized.firedown.data.models.FragmentsOptionsViewModel;
import com.solarized.firedown.data.repository.DownloadDataRepository;
import com.solarized.firedown.data.repository.TaskRepository;
import com.solarized.firedown.manager.DownloadIntents;
import com.solarized.firedown.manager.DownloadRequest;
import com.solarized.firedown.manager.ReplaceDownload;
import com.solarized.firedown.IntentActions;
import com.solarized.firedown.Keys;
import com.solarized.firedown.utils.NavigationUtils;

import java.util.ArrayList;

import javax.inject.Inject;

import dagger.hilt.android.AndroidEntryPoint;



@AndroidEntryPoint
public class BrowserOptionHolderSheetDialogFragment extends BaseBottomSheetDialogFragment {

    private static final String TAG = BrowserOptionHolderSheetDialogFragment.class.getSimpleName();

    private FragmentsOptionsViewModel mFragmentsViewModel;

    @Inject SharedPreferences mSharedPreferences;
    @Inject DownloadDataRepository mDownloads;
    @Inject TaskRepository mTasks;

    private FrameLayout mFrameHolder;

    private View mDivider;

    private View mAnchorView;

    private int mFrameDecorWidth;

    private int mFrameDecorHeight;
    /** The LIST page's fixed frame height (recomputed on rotation) — restored
     *  by applyContentHeightForPage when a pushed page pops. */
    private int mFrameFullHeight;



    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mFragmentsViewModel = new ViewModelProvider(mActivity).get(FragmentsOptionsViewModel.class);
    }



    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);

        boolean isLandscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE;

        FrameLayout.LayoutParams layoutParams = (FrameLayout.LayoutParams) mFrameHolder.getLayoutParams();

        // Subtract content_frame's own top margin (drag-handle clearance) so the
        // margin doesn't add to the sheet's total height — keeps the sheet flush
        // just under the toolbar instead of overlapping it.
        if (isLandscape) {
            mFrameFullHeight = mFrameDecorWidth - mActionBarSize - layoutParams.topMargin;
        } else {
            mFrameFullHeight = mFrameDecorHeight - mActionBarSize - layoutParams.topMargin;
        }
        // A pushed page (item menu / variant picker) is WRAP-height — don't
        // stomp it with the list's fixed height mid-rotation; the pop
        // restores the recomputed value via applyContentHeightForPage.
        if (getChildFragmentManager().getBackStackEntryCount() == 0) {
            layoutParams.height = mFrameFullHeight;
        }

        // setLayoutParams already schedules a layout pass — the explicit
        // requestLayout() forced a redundant measure-and-layout cycle.
        mFrameHolder.setLayoutParams(layoutParams);
    }

    @Override
    public void onStart() {
        super.onStart();
        if (mView != null) {
            BottomSheetBehavior<View> mBottomBehavior = BottomSheetBehavior.from((View) mView.getParent());
            // Belt-and-braces opt-out from the portrait 640dp cap that
            // BaseBottomSheetDialogFragment applies. This sheet sizes
            // its own inner FrameLayout to visibleRect.height() -
            // actionBarSize so capping the wrapper would leave a tall
            // empty gap above the chrome. isMaxHeightCapped() already
            // returns false on this subclass, but if a future
            // refactor of super.onStart() loses the hook the explicit
            // -1 here keeps the sheet rendering correctly.
            mBottomBehavior.setMaxHeight(-1);
            mBottomBehavior.setState(BottomSheetBehavior.STATE_EXPANDED);
        }
    }

    @Override
    protected boolean isMaxHeightCapped() {
        return false;
    }


    @Override
    public void onDestroyView() {
        super.onDestroyView();
        mAnchorView = null;
        mDivider = null;
        mFrameHolder = null;
        mView = null;
    }


    @Override
    public void onAttach(@NonNull Context context) {
        super.onAttach(context);
        if (context instanceof Activity)
            mActivity = (BaseActivity) context;
    }

    @Override
    public void onDetach() {
        super.onDetach();
        mActivity = null;
    }


    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater,
                             @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {

        LayoutInflater themedInflater = container != null
                ? LayoutInflater.from(container.getContext())
                : inflater;

        mView = themedInflater.inflate(R.layout.fragment_dialog_browser_options_holder, container, false);

        mAnchorView = mView.findViewById(R.id.anchor_view);
        mDivider = mView.findViewById(R.id.divider);
        mFrameHolder = mView.findViewById(R.id.content_frame);

        FrameLayout.LayoutParams layoutParams = (FrameLayout.LayoutParams) mFrameHolder.getLayoutParams();

        Rect visibleRect = new Rect();
        mActivity.getWindow().getDecorView().getWindowVisibleDisplayFrame(visibleRect);

        mFrameDecorHeight = visibleRect.height();
        mFrameDecorWidth = visibleRect.width();

        // Subtract content_frame's own top margin (drag-handle clearance) so the
        // margin doesn't add to the sheet's total height — keeps the sheet flush
        // just under the toolbar instead of overlapping it.
        layoutParams.height = visibleRect.height() - mActionBarSize - layoutParams.topMargin;
        // Kept for the per-page height toggle: the LIST page restores this
        // full height when a pushed page (item menu / variant picker) pops.
        mFrameFullHeight = layoutParams.height;
        // setLayoutParams already schedules a layout pass — the explicit
        // requestLayout() forced a redundant measure-and-layout cycle.
        mFrameHolder.setLayoutParams(layoutParams);

        return mView;
    }

    /**
     * Sizes the sheet per PAGE. The captured LIST needs the full-height sheet
     * (the fixed height computed in onCreateView); the pushed pages — the
     * item menu and the variant picker, whose roots wrap — should be HUGGED
     * by the sheet instead of inheriting the list's height with a void under
     * a handful of rows (maintainer's on-device review). Toggled on child
     * back-stack changes. NOTE the contract this creates: EVERY pushed page
     * must be WRAP-honest — a match_parent root does NOT self-select full
     * height (under the WRAP frame's AT_MOST it measures to content, which is
     * how the full-height-designed help page collapsed into misaligned
     * stacking before it was converted to a wrap column). The sheet's own max
     * height/width caps are untouched.
     */
    private void applyContentHeightForPage() {
        if (mView == null || mFrameHolder == null) {
            return;
        }
        boolean paged = getChildFragmentManager().getBackStackEntryCount() > 0;
        ViewGroup.LayoutParams frameParams = mFrameHolder.getLayoutParams();
        if (frameParams != null) {
            frameParams.height = paged
                    ? ViewGroup.LayoutParams.WRAP_CONTENT
                    : mFrameFullHeight;
            mFrameHolder.setLayoutParams(frameParams);
        }
        ViewGroup.LayoutParams rootParams = mView.getLayoutParams();
        if (rootParams != null) {
            rootParams.height = paged
                    ? ViewGroup.LayoutParams.WRAP_CONTENT
                    : ViewGroup.LayoutParams.MATCH_PARENT;
            mView.setLayoutParams(rootParams);
        }
        // The bottom-sheet container has to re-measure for the behavior to
        // reposition the sheet — and ONCE is not enough on a page→page
        // replace (menu → picker): the back-stack listener fires while the
        // slide animation still holds BOTH child views in the frame, so the
        // pass that runs now measures against the OUTGOING page too, and the
        // sheet was observed keeping the previous page's height (the picker
        // squeezed into the menu's height on-device). Re-measure on the next
        // frame AND once after the slide animation has released the old view.
        requestSheetRemeasure();
        mFrameHolder.post(this::requestSheetRemeasure);
        mFrameHolder.postDelayed(this::requestSheetRemeasure, SHEET_REMEASURE_DELAY_MS);
    }

    /** One slide_in_right/slide_out_left cycle plus margin — when the second
     *  remeasure runs, the outgoing page's view is gone and the frame wraps
     *  the CURRENT page alone. */
    private static final long SHEET_REMEASURE_DELAY_MS = 400L;

    /** Marks the whole sheet chain dirty (frame → holder root → the
     *  design_bottom_sheet container → the coordinator) so BottomSheetBehavior
     *  re-runs its layout with the current page's measured height. */
    private void requestSheetRemeasure() {
        if (!isAdded() || mView == null || mFrameHolder == null) {
            return;
        }
        mFrameHolder.requestLayout();
        View node = mView;
        for (int i = 0; i < 3 && node.getParent() instanceof View; i++) {
            node = (View) node.getParent();
            node.requestLayout();
        }
    }

    private static void putReplaces(@NonNull Bundle args, @Nullable OptionEntity.Replaced replaces) {
        if (replaces == null) return;
        args.putInt(Keys.REPLACES, replaces.row());
        args.putString(Keys.REPLACES_URL, replaces.url());
    }

    /** The other half: what a page or a dialog was told to replace. */
    @Nullable
    static OptionEntity.Replaced replacesIn(@Nullable Bundle args) {
        String url = args != null ? args.getString(Keys.REPLACES_URL) : null;
        return url != null ? new OptionEntity.Replaced(args.getInt(Keys.REPLACES), url) : null;
    }

    /**
     * Starts one capture's download with the captions that go with it, in
     * place of a running one when the option names its row, and says so in
     * which quality.
     */
    private void startCapture(@NonNull OptionEntity option, @NonNull DownloadRequest request) {
        if (mActivity == null) return;
        ArrayList<DownloadRequest> captions = new ArrayList<>();
        if (option.getDownloadRequests() != null) {
            captions.addAll(option.getDownloadRequests());
        }
        boolean replaces = option.getReplaces() != null;
        Fragment list = getChildFragmentManager().findFragmentByTag(BrowserOptionFragment.class.getSimpleName());
        if (replaces && list instanceof BrowserOptionFragment sheet) {
            sheet.dropSavedCaptions(captions);
        }
        ArrayList<DownloadRequest> requests = new ArrayList<>();
        requests.add(request);
        requests.addAll(captions);
        if (replaces) {
            ReplaceDownload.start(mActivity, mDownloads, mTasks, option.getReplaces(), requests);
        } else {
            DownloadIntents.start(mActivity, requests);
        }
        BrowserDownloadEntity entity = option.getBrowserDownloadEntity();
        String quality = entity != null ? BrowserDownloadViewModel.qualityOf(entity, request) : null;
        showDownloadSnackbar(mAnchorView, request.isSaveToVault(), quality != null
                ? getString(R.string.capture_downloading_in, quality) : getString(R.string.downloading));
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        getChildFragmentManager().addOnBackStackChangedListener(
                this::applyContentHeightForPage);

        // Defer the child fragment commit to the next frame so the bottom
        // sheet's slide-in animation paints the holder layout first; the
        // child's onCreateView (RecyclerView setup, adapter, ViewModel
        // observers, menu provider) is heavy and otherwise lands inside
        // the same UI tick as the dialog show, making the animation
        // visibly stutter on launch.
        mFrameHolder.post(() -> {
            // mIsIncognito is captured at observation time, so re-check
            // the host state — if the dialog was dismissed before the
            // post fires (rapid back-press), skip the transaction.
            if (!isAdded() || isStateSaved()) return;

            BrowserOptionFragment browserOptionFragment = new BrowserOptionFragment();

            Bundle childArgs = new Bundle();
            childArgs.putBoolean(Keys.IS_INCOGNITO, mIsIncognito);
            browserOptionFragment.setArguments(childArgs);

            getChildFragmentManager().beginTransaction()
                    .replace(R.id.content_frame, browserOptionFragment, BrowserOptionFragment.class.getSimpleName())
                    .commit();
        });

        mFragmentsViewModel.getOptionsEvent().observe(getViewLifecycleOwner(), optionEntity -> {
            int id = optionEntity.getId();

            if (id == R.id.item_download_more) {
                dismissDownloadSnackbar();
                // A capture's options (the caret on its tile)
                // as an IN-SHEET page; never a second bottom sheet stacked on
                // this one (sheets don't stack — Material guidance and the
                // Downloads sheet's own in-place Media-tools precedent).
                Bundle bundle = new Bundle();
                bundle.putBoolean(Keys.IS_INCOGNITO, mIsIncognito);
                bundle.putParcelable(Keys.ITEM_ID, optionEntity.getBrowserDownloadEntity());
                putReplaces(bundle, optionEntity.getReplaces());
                BrowserOptionVariantsFragment variantsFragment = new BrowserOptionVariantsFragment();
                variantsFragment.setArguments(bundle);
                getChildFragmentManager().beginTransaction()
                        .setCustomAnimations(R.anim.slide_in_right, R.anim.slide_out_left, R.anim.slide_in_left, R.anim.slide_out_right)
                        .replace(R.id.content_frame, variantsFragment)
                        .addToBackStack(BrowserOptionVariantsFragment.class.getSimpleName())
                        .commit();

            } else if (id == R.id.cancel_button) {
                getChildFragmentManager().popBackStack();

            } else if (id == R.id.button) {
                // Variant picker "Download" button. Pop the WHOLE child stack
                // back to the list (the picker is the only page today, so
                // this equals a single pop; kept inclusive so a page ever
                // pushed under it can't become a dead end after a download
                // just started).
                getChildFragmentManager().popBackStack(null,
                        FragmentManager.POP_BACK_STACK_INCLUSIVE);
                DownloadRequest request = optionEntity.getDownloadRequest();
                if (request != null) {
                    if (mSharedPreferences.getBoolean(Preferences.SETTINGS_SAVE_ASK, Preferences.DEFAULT_SETTINGS_SAVE_ASK)) {
                        // Need to navigate to save dialog — pass entity for display, request for download
                        BrowserDownloadEntity entity = optionEntity.getBrowserDownloadEntity();
                        Bundle bundle = new Bundle();
                        bundle.putParcelable(Keys.ITEM_ID, entity);
                        bundle.putParcelable(Keys.DOWNLOAD_REQUEST, request);
                        // The ticked captions are not asked about (their names
                        // are "<Title> [lang].srt" already), but start only
                        // once the video's name is confirmed.
                        bundle.putParcelableArrayList(Keys.DOWNLOAD_REQUEST_LIST, optionEntity.getDownloadRequests());
                        putReplaces(bundle, optionEntity.getReplaces());
                        NavigationUtils.navigateSafe(mNavController, R.id.dialog_save_file, bundle);
                    } else {
                        startCapture(optionEntity, request);
                    }
                }

            } else if (id == R.id.empty_button || id == R.id.action_help) {
                // empty_button: the empty-state help affordance.
                // action_help: the toolbar Help item — same help screen, but
                // reachable when the list is non-empty (captured some media, but
                // not the embedded video the user still needs to play).
                BrowserOptionHelpFragment helpFragment = new BrowserOptionHelpFragment();
                getChildFragmentManager().beginTransaction()
                        .setCustomAnimations(R.anim.slide_in_right, R.anim.slide_out_left, R.anim.slide_in_left, R.anim.slide_out_right)
                        .replace(R.id.content_frame, helpFragment)
                        .addToBackStack(BrowserOptionHelpFragment.class.getSimpleName())
                        .commit();

            } else if (id == R.id.divider) {
                int visibility = mDivider.getVisibility();
                mDivider.setVisibility(visibility == View.GONE ? View.VISIBLE : View.GONE);

            } else if (id == R.id.start_multiple_download) {
                // Batch download — new path uses DownloadRequests
                ArrayList<DownloadRequest> requests = optionEntity.getDownloadRequests();
                if (requests != null && !requests.isEmpty()) {
                    startDownloads(requests, mAnchorView);
                }

            } else if (id == R.id.start_download) {
                // Direct download — new path uses DownloadRequest
                DownloadRequest request = optionEntity.getDownloadRequest();
                if (request != null) {
                    startCapture(optionEntity, request);
                }
            }
        });

        ((BottomSheetDialog) requireDialog()).getOnBackPressedDispatcher().addCallback(new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                FragmentManager fragmentManager = getChildFragmentManager();
                if (fragmentManager.getBackStackEntryCount() > 0) {
                    fragmentManager.popBackStack();
                } else if (fragmentManager.findFragmentByTag(BrowserOptionFragment.class.getSimpleName()) != null) {
                    BrowserOptionFragment childFragment = (BrowserOptionFragment) fragmentManager.findFragmentByTag(BrowserOptionFragment.class.getSimpleName());
                    if (childFragment != null && childFragment.isActionMode()) {
                        childFragment.invalidateActionMode();
                    } else {
                        mNavController.popBackStack();
                    }
                } else {
                    mNavController.popBackStack();
                }
            }
        });

        NavDestination currentDestination = mNavController.getCurrentDestination();

        if (currentDestination == null || currentDestination.getId() != R.id.dialog_browser_options)
            return;

        final NavBackStackEntry navBackStackEntry = mNavController.getBackStackEntry(R.id.dialog_browser_options);

        final LifecycleEventObserver observer = (source, event) -> {
            Log.d(TAG, "LifecycleEventObserver: " + event.name());
            if (event.equals(Lifecycle.Event.ON_RESUME)) {
                if (navBackStackEntry.getSavedStateHandle().contains(IntentActions.DOWNLOAD)) {
                    OptionEntity optionEntity = navBackStackEntry.getSavedStateHandle().get(IntentActions.DOWNLOAD);
                    navBackStackEntry.getSavedStateHandle().remove(IntentActions.DOWNLOAD);
                    if (optionEntity != null) {
                        // Prefer the request that came in (preserves variant
                        // stream selection); fall back to building one from
                        // the entity if SaveFileDialog only forwarded that.
                        DownloadRequest request = optionEntity.getDownloadRequest();
                        if (request == null) {
                            BrowserDownloadEntity entity = optionEntity.getBrowserDownloadEntity();
                            if (entity != null) {
                                request = DownloadRequest.from(entity);
                            }
                        }
                        if (request != null) {
                            startCapture(optionEntity, request);
                        }
                    } else {
                        Snackbar snackbar = Snackbar.make(mFrameHolder.getRootView(), R.string.error_general, Snackbar.LENGTH_LONG);
                        snackbar.show();
                    }
                }
            }
        };
        navBackStackEntry.getLifecycle().addObserver(observer);

        getViewLifecycleOwner().getLifecycle().addObserver((LifecycleEventObserver) (source, event) -> {
            if (event.equals(Lifecycle.Event.ON_DESTROY)) {
                navBackStackEntry.getLifecycle().removeObserver(observer);
            }
        });
    }
}