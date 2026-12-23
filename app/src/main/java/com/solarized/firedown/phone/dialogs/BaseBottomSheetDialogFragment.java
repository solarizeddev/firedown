package com.solarized.firedown.phone.dialogs;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.Bundle;
import android.view.View;
import androidx.activity.result.ActivityResult;
import androidx.activity.result.ActivityResultCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.fragment.app.Fragment;
import androidx.navigation.NavController;
import androidx.navigation.fragment.NavHostFragment;
import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialogFragment;
import com.google.android.material.snackbar.Snackbar;
import com.solarized.firedown.BaseActivity;
import com.solarized.firedown.R;
import com.solarized.firedown.geckoview.GeckoRuntimeHelper;
import com.solarized.firedown.manager.DownloadIntents;
import com.solarized.firedown.manager.DownloadRequest;
import com.solarized.firedown.phone.DownloadsActivity;
import com.solarized.firedown.Keys;
import com.solarized.firedown.phone.VaultActivity;
import com.solarized.firedown.ui.IncognitoColors;

import java.util.ArrayList;
import java.util.Optional;

import javax.inject.Inject;

import dagger.hilt.android.AndroidEntryPoint;

@AndroidEntryPoint
public class BaseBottomSheetDialogFragment extends BottomSheetDialogFragment {

    private static final String TAG = BaseBottomSheetDialogFragment.class.getName();
    protected BaseActivity mActivity;
    protected View mView;
    protected int mActionBarSize;
    protected boolean mIsIncognito;
    protected NavController mNavController;
    /**
     * The bottom system-bar inset the insets listener last applied as the
     * sheet view's bottom padding. {@link #applyBottomSheetMaxHeight()} adds
     * it to the cap: the behaviour's max height bounds the sheet ROOT, and the
     * root's padded band is chrome, not content (see that method).
     */
    private int mSheetBottomInset;

    @Inject
    protected GeckoRuntimeHelper mGeckoRuntimeHelper;

    protected final ActivityResultLauncher<Intent> mStartForResult = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(),
            new ActivityResultCallback<>() {
                @Override
                public void onActivityResult(ActivityResult result) {
                    // Defensive: process-recreation race can dispatch
                    // the result after onDetach nulled mActivity.
                    if (mActivity == null) return;
                    if (result.getResultCode() == Activity.RESULT_OK) {
                        Optional<Intent> optionalIntent = Optional.ofNullable(result.getData());
                        optionalIntent.ifPresent(intent -> mActivity.handleIntent(intent));
                    }
                }
            });


    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        ViewCompat.setOnApplyWindowInsetsListener(mView, (v, windowInsets) -> {
            Insets insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() |
                    WindowInsetsCompat.Type.displayCutout());
            // Horizontal insets only apply when the sheet spans edge-to-edge
            // (portrait, no width cap). When bottom_sheet_max_width > 0 the sheet
            // is width-capped and CENTERED (landscape/tablet), so it never
            // reaches the screen's side edges — padding it by the full-window
            // left/right inset would shove its content inward by a cutout/gesture
            // inset that isn't near the sheet at all. That was the spurious left
            // margin on gesture-nav devices with a landscape display cutout
            // (e.g. Pixel 10 XL, whose camera cutout becomes a side inset when
            // rotated); a 3-button-nav device has left/right == 0 in landscape,
            // which is why the bug was invisible there. The bottom inset is
            // always kept.
            boolean widthCapped =
                    getResources().getDimensionPixelSize(R.dimen.bottom_sheet_max_width) > 0;
            int left = widthCapped ? 0 : insets.left;
            int right = widthCapped ? 0 : insets.right;
            v.setPadding(left, 0, right, insets.bottom);
            // The cap is resolved in onStart, before the window has dispatched
            // its insets; re-apply it once the padding it must allow for is
            // known (and again if the inset ever changes — a rotation).
            if (insets.bottom != mSheetBottomInset) {
                mSheetBottomInset = insets.bottom;
                applyBottomSheetMaxHeight();
            }
            return WindowInsetsCompat.CONSUMED;
        });
    }


    @Override
    public void onStart() {
        super.onStart();
        applyBottomSheetWidth();
        applyBottomSheetMaxHeight();
        if (mView == null) return;
        BottomSheetBehavior<View> behavior = BottomSheetBehavior.from((View) mView.getParent());

        // Skip the half-collapsed state on drag-down (user lands directly on
        // dismissed) and open fully on first show. Without this, in landscape
        // the sheet appears at its peek height — a tiny strip at the bottom
        // of an already-short viewport that's hard to even see.
        behavior.setSkipCollapsed(true);
        behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
    }


    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // Activities are declared android:configChanges="orientation|screenSize|..."
        // in the manifest, so rotation doesn't recreate the activity / fragment
        // and onStart never re-runs. Without this hook, the maxWidth picked up
        // when the sheet first opened (e.g. portrait → no cap) sticks across
        // the rotation and the user sees an edge-to-edge sheet in landscape
        // until they dismiss and reopen. Re-resolve the dimen against the new
        // configuration's resources and re-apply.
        applyBottomSheetWidth();
        applyBottomSheetMaxHeight();
    }


    /**
     * Reads {@code R.dimen.bottom_sheet_max_width} from the current
     * configuration and applies it to the sheet's {@link BottomSheetBehavior}.
     * A value of 0 (the portrait default sentinel) clears the cap by
     * passing {@code -1} (BottomSheetBehavior's NO_MAX_SIZE), which is
     * what we want when transitioning landscape → portrait.
     */
    private void applyBottomSheetWidth() {
        if (mView == null || mView.getParent() == null) return;
        BottomSheetBehavior<View> behavior = BottomSheetBehavior.from((View) mView.getParent());
        int maxWidthPx = getResources().getDimensionPixelSize(R.dimen.bottom_sheet_max_width);
        behavior.setMaxWidth(maxWidthPx > 0 ? maxWidthPx : -1);
        // setMaxWidth doesn't trigger a relayout itself in current Material
        // versions; nudge the parent to remeasure so the new cap takes
        // effect immediately rather than on the next layout pass.
        ((View) mView.getParent()).requestLayout();
    }

    /**
     * Mirror of {@link #applyBottomSheetWidth()} for height. Stops sheets
     * with very long content (e.g. file-info descriptions, blocked-trackers
     * lists) from growing to fill the entire viewport, which would push the
     * drag handle off-screen and make the sheet stop reading as a sheet —
     * past the cap, the sheet's own scrollable content scrolls.
     *
     * <p>Same sentinel as the width path: 0 means "no cap" (used in
     * landscape, where the viewport is already height-constrained and
     * any further cap would feel cramped). Subclasses can opt out
     * entirely via {@link #isMaxHeightCapped()} — the browser-options
     * sheet sizes itself to fill up to the toolbar and the dimen cap
     * was leaving a 640dp-tall stub plus a large gap above the chrome.</p>
     *
     * <p>The cap bounds the CONTENT; the bottom system-bar inset is added on
     * top. The behaviour measures the sheet ROOT, and the root carries the
     * navigation-bar inset as bottom padding (the insets listener in
     * {@link #onViewCreated}), so a cap of exactly the content height took
     * that band out of the content: a sheet whose content is clamped to the
     * cap (the browser popup, {@code popup_content} at EXACTLY
     * {@link #resolveMaxHeightPx()}) opened one nav-bar inset BELOW the
     * toolbar it was sized to meet and clipped its last row by the same
     * amount under the gesture bar (reported on-device, 1.1.99). A
     * wrap_content sheet never showed it (its content shrinks into the
     * padded band), which is why the shared 640dp cap looked right. Which
     * is also why the cap is re-applied from the listener: the inset is
     * not known in onStart.</p>
     */
    private void applyBottomSheetMaxHeight() {
        if (mView == null || mView.getParent() == null) return;
        BottomSheetBehavior<View> behavior = BottomSheetBehavior.from((View) mView.getParent());
        if (!isMaxHeightCapped()) {
            behavior.setMaxHeight(-1);
            ((View) mView.getParent()).requestLayout();
            return;
        }
        int maxHeightPx = resolveMaxHeightPx();
        behavior.setMaxHeight(maxHeightPx > 0 ? maxHeightPx + mSheetBottomInset : -1);
        ((View) mView.getParent()).requestLayout();
    }

    /**
     * The cap in px applied when {@link #isMaxHeightCapped()} is true.
     * Defaults to {@code R.dimen.bottom_sheet_max_height} — 640dp in portrait,
     * and the 0 sentinel in landscape, which {@link #applyBottomSheetMaxHeight()}
     * turns back into "no cap".
     *
     * <p>Split out from the on/off hook because a cap is TWO independent
     * decisions — whether to bound the sheet, and what to bound it to — and a
     * sheet can want a ceiling that isn't the shared dimen. The browser popup
     * caps to the height the Capture sheet occupies instead (see
     * {@code PopupBrowserSheetDialogFragment}). Re-resolved on every
     * {@code onStart} and configuration change, so an override may read the
     * live configuration/window.
     */
    protected int resolveMaxHeightPx() {
        return getResources().getDimensionPixelSize(R.dimen.bottom_sheet_max_height);
    }

    /**
     * Hook for subclasses that fill the viewport on purpose (e.g. the
     * browser-options holder, which sizes its inner FrameLayout to
     * {@code visibleRect.height() - actionBarSize}). Defaults true to
     * preserve the existing 640dp cap for every short-content sheet.
     */
    protected boolean isMaxHeightCapped() {
        return true;
    }

    @Override
    public int getTheme() {
        return mIsIncognito
                ? R.style.Theme_FireDown_BottomSheetVaultDialogTheme
                : super.getTheme();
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

    @Override
    public void onDestroy() {
        super.onDestroy();
        mView = null;
        mNavController = null;
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mIsIncognito = getArguments() != null && getArguments().getBoolean(Keys.IS_INCOGNITO, false);
        mActionBarSize = getResources().getDimensionPixelSize(R.dimen.app_bar_size);
        // Lenient on purpose: a sheet shown with show(FragmentManager, tag)
        // rather than navigated to (UpdateAvailableSheet, from BaseActivity's
        // onResume) can land on ANY activity, including ones whose
        // content_frame is not a NavHostFragment, and FragmentManager also
        // re-creates it there after process death. Throwing here crashed
        // 1.1.97 for a sheet that never navigates. Sheets that DO navigate are
        // only ever reached through a NavHostFragment, so they still get one.
        mNavController = findNavControllerOrNull();
    }

    @Nullable
    private NavController findNavControllerOrNull() {
        Fragment fragment = mActivity.getSupportFragmentManager().findFragmentById(R.id.content_frame);
        if (fragment instanceof NavHostFragment) {
            return ((NavHostFragment) fragment).getNavController();
        }
        return null;
    }

    @NonNull
    public NavController getNavController() {
        Fragment fragment = mActivity.getSupportFragmentManager().findFragmentById(R.id.content_frame);
        if (!(fragment instanceof NavHostFragment)) {
            throw new IllegalStateException("Activity " + this
                    + " does not have a NavHostFragment");
        }
        return ((NavHostFragment) fragment).getNavController();
    }

    // ========================================================================
    // Download dispatch — new path (DownloadRequest)
    // ========================================================================

    protected void startDownload(DownloadRequest request, View anchorView) {
        if (mActivity == null) return;

        DownloadIntents.start(mActivity, request);

        showDownloadSnackbar(anchorView, request.isSaveToVault());
    }

    protected void startDownloads(ArrayList<DownloadRequest> requests, View anchorView) {
        if (mActivity == null || requests == null || requests.isEmpty()) return;

        DownloadIntents.start(mActivity, requests);

        boolean anyVault = false;
        for (DownloadRequest r : requests) {
            if (r.isSaveToVault()) { anyVault = true; break; }
        }
        showDownloadSnackbar(anchorView, anyVault);
    }


    // ========================================================================
    // Shared snackbar
    // ========================================================================

    @Nullable private Snackbar mDownloadSnackbar;

    /** Takes the message away: a page that opens over the list has its buttons
     *  where the message stands. */
    protected void dismissDownloadSnackbar() {
        if (mDownloadSnackbar != null) {
            mDownloadSnackbar.dismiss();
            mDownloadSnackbar = null;
        }
    }

    private void showDownloadSnackbar(View anchorView, CharSequence text) {
        if (anchorView == null) return;

        Snackbar snackbar = Snackbar.make(anchorView.getRootView(), text, Snackbar.LENGTH_LONG);
        snackbar.setAnchorView(anchorView);
        snackbar.setAction(R.string.file_view, view -> {
            Intent downloadsIntent = new Intent(mActivity, DownloadsActivity.class);
            mStartForResult.launch(downloadsIntent);
        });
        mDownloadSnackbar = snackbar;
        snackbar.show();
    }

    protected void showDownloadSnackbar(View anchorView, boolean vault) {
        showDownloadSnackbar(anchorView, vault, getString(R.string.downloading));
    }

    /** @param text what a download outside the Safe Folder says */
    protected void showDownloadSnackbar(View anchorView, boolean vault, CharSequence text) {
        if (anchorView == null) return;
        if (vault) {
            mDownloadSnackbar = Snackbar.make(anchorView.getRootView(), R.string.download_saved_to_vault, Snackbar.LENGTH_LONG)
                    .setAnchorView(anchorView)
                    .setTextColor(IncognitoColors.getOnSurface(mActivity, vault))
                    .setBackgroundTint(IncognitoColors.getSurface(mActivity, vault))
                    .setActionTextColor(IncognitoColors.getPrimary(mActivity, vault))
                    .setAction(R.string.open, v -> {
                        Intent safeIntent = new Intent(mActivity, VaultActivity.class);
                        mActivity.startActivity(safeIntent);
                    });
            mDownloadSnackbar.show();
        } else {
            showDownloadSnackbar(anchorView, text);
        }
    }


}