package com.solarized.firedown.phone.fragments;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Bundle;
import android.text.format.Formatter;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.snackbar.Snackbar;
import com.solarized.firedown.R;
import com.solarized.firedown.p2pshare.P2pShareController;
import com.solarized.firedown.p2pshare.P2pShareCopy;
import com.solarized.firedown.p2pshare.ShareState;
import com.solarized.firedown.ui.SecureDialogBuilder;
import com.solarized.firedown.utils.NavigationUtils;

import javax.inject.Inject;

/**
 * What the Send and Receive screens share. Both are windows onto
 * {@link P2pShareController}'s session, never its owner: they observe
 * {@link P2pShareController#getState()} and repaint everything from each
 * {@link ShareState}, so a screen opened onto a running session (the
 * notification, a rotation) shows what the one that started it would. Leaving
 * does not end a transfer; the service carries it. Only Cancel does.
 *
 * <p>Both show the file card and one message card: a title, a line, and the
 * buttons of that moment ({@link #showMessage}).
 */
public abstract class P2pShareBaseFragment extends BaseFocusFragment {

    @Inject
    protected P2pShareController mP2pController;

    private int mShownNoticeSeq;

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        if (mToolbar != null) {
            mToolbar.setNavigationOnClickListener(v -> close());
        }
        ViewCompat.setOnApplyWindowInsetsListener(view.findViewById(R.id.p2p_content), (v, windowInsets) -> {
            Insets bars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(bars.left, 0, bars.right, bars.bottom);
            return windowInsets;
        });
        mP2pController.getState().observe(getViewLifecycleOwner(), this::onStateChanged);
    }

    private void onStateChanged(@Nullable ShareState state) {
        View view = getView();
        if (view == null) {
            return;
        }
        if (state != null && state.notice != null && state.noticeSeq != mShownNoticeSeq) {
            mShownNoticeSeq = state.noticeSeq;
            if (ShareState.NOTICE_DECLINED.equals(state.notice)) {
                makeSnack(R.string.p2p_declined);
            }
            // Dropped from the state, so that a screen attached later does not
            // say it again.
            mP2pController.consumeNotice(state.noticeSeq);
        }
        render(view, state);
    }

    /** Repaint the whole screen from the snapshot ({@code null} = no session). */
    protected abstract void render(@NonNull View view, @Nullable ShareState state);

    /** The nav destination id of the concrete screen (for pop). */
    protected abstract int destinationId();

    protected void close() {
        NavigationUtils.popBackStackSafe(mNavController, destinationId());
    }

    /**
     * Cancel: asked about while bytes move, so that a stray tap does not throw
     * a half-done transfer away. Ends the session and leaves.
     */
    protected void confirmCancel() {
        if (!mP2pController.isTransferActive()) {
            mP2pController.stop();
            close();
            return;
        }
        new SecureDialogBuilder(requireContext())
                .setMessage(R.string.p2p_abandon_message)
                .setPositiveButton(R.string.p2p_abandon_confirm, (d, w) -> {
                    mP2pController.stop();
                    close();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    /** The outcome was seen: drop it and leave. */
    protected void closeFinished() {
        mP2pController.dismissFinished();
        close();
    }

    @Override
    public void onResume() {
        super.onResume();
        // A code is being scanned off this screen, or a transfer watched.
        if (mActivity != null) {
            mActivity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    @Override
    public void onPause() {
        if (mActivity != null) {
            mActivity.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        super.onPause();
    }

    protected void makeSnack(int textResId) {
        View view = getView();
        if (view != null) {
            Snackbar.make(view, textResId, Snackbar.LENGTH_LONG).show();
        }
    }

    /** True = refused, and said so: another transfer is moving bytes. */
    protected boolean refuseWhileBusy() {
        if (mP2pController.isBusyWithTransfer()) {
            makeSnack(R.string.p2p_busy_other_transfer);
            return true;
        }
        return false;
    }

    /* ── the two cards ──────────────────────────────────────────────────── */

    /**
     * The file card's second line and bar: the numbers while bytes move, else
     * the size, with the check once it is over.
     */
    protected void bindFileCard(@NonNull View root, @Nullable ShareState state, long size) {
        boolean moving = state != null && state.stage == ShareState.Stage.TRANSFERRING;
        LinearProgressIndicator bar = root.findViewById(R.id.p2p_progress_bar);
        bar.setVisibility(moving ? View.VISIBLE : View.GONE);
        root.findViewById(R.id.p2p_done_icon).setVisibility(
                state != null && state.stage == ShareState.Stage.DONE ? View.VISIBLE : View.GONE);
        String tag;
        if (!moving) {
            tag = size > 0 ? Formatter.formatShortFileSize(requireContext(), size) : "";
        } else if (state.reconnecting) {
            tag = getString(R.string.p2p_reconnecting);
        } else {
            tag = getString(R.string.p2p_progress_of,
                    Formatter.formatShortFileSize(requireContext(), state.done),
                    Formatter.formatShortFileSize(requireContext(), state.total),
                    Formatter.formatShortFileSize(requireContext(), state.rate));
        }
        if (moving) {
            bar.setProgress(percentOf(state));
        }
        ((TextView) root.findViewById(R.id.p2p_file_tag)).setText(tag);
    }

    protected static int percentOf(@NonNull ShareState state) {
        return state.total > 0 ? (int) (state.done * 100 / state.total) : 0;
    }

    /** One button of the message card. */
    protected record Act(int label, @NonNull Runnable run) {
    }

    /**
     * The message card. {@code main} is the filled button, {@code again} the
     * quieter one, {@code dismiss} the one that ends or leaves, drawn with a
     * border when it stands alone.
     */
    protected void showMessage(@NonNull View root, @NonNull CharSequence title, @Nullable CharSequence body,
                               boolean spinner, @Nullable Act main, @Nullable Act again,
                               @Nullable Act dismiss) {
        root.findViewById(R.id.p2p_message).setVisibility(View.VISIBLE);
        TextView titleView = root.findViewById(R.id.p2p_message_title);
        // A live region speaks on every setText.
        if (!title.toString().contentEquals(titleView.getText())) {
            titleView.setText(title);
        }
        TextView bodyView = root.findViewById(R.id.p2p_message_body);
        bodyView.setText(body);
        bodyView.setVisibility(body == null || body.length() == 0 ? View.GONE : View.VISIBLE);
        root.findViewById(R.id.p2p_message_spinner).setVisibility(spinner ? View.VISIBLE : View.GONE);
        boolean alone = main == null && again == null;
        bindAct(root, R.id.p2p_action, main);
        bindAct(root, R.id.p2p_action_again, again);
        bindAct(root, R.id.p2p_dismiss_alone, alone ? dismiss : null);
        bindAct(root, R.id.p2p_dismiss, alone ? null : dismiss);
    }

    private static void bindAct(@NonNull View root, int id, @Nullable Act act) {
        MaterialButton button = root.findViewById(id);
        button.setVisibility(act == null ? View.GONE : View.VISIBLE);
        if (act != null) {
            button.setText(act.label());
            button.setOnClickListener(v -> act.run().run());
        }
    }

    /**
     * Under "Sending to …" / "Receiving from …". Which way the file goes is
     * said only once known, and only when it is not straight to the phone.
     */
    @NonNull
    protected String transferBody(@NonNull ShareState state) {
        String leave = getString(R.string.p2p_can_leave);
        return Boolean.TRUE.equals(state.relayed)
                ? join(leave, getString(R.string.p2p_relayed)) : leave;
    }

    protected void showFailure(@NonNull View root, @NonNull ShareState state, @Nullable Act main,
                               @NonNull Act dismiss) {
        String code = state.errorCode == null ? ShareState.ERROR_ENGINE : state.errorCode;
        int bodyRes = P2pShareCopy.errorBody(code, state.role == ShareState.Role.SEND, isVpnActive(),
                state.arrivedRemote, Boolean.FALSE.equals(state.relayAvailable));
        String body = bodyRes == 0 ? "" : getString(bodyRes);
        boolean cut = ShareState.ERROR_LOST.equals(code) || ShareState.ERROR_STALLED.equals(code);
        int percent = percentOf(state);
        if (cut && percent > 0) {
            body = join(body, getString(R.string.p2p_goes_on_from, percent));
        }
        showMessage(root, getString(P2pShareCopy.errorTitle(code)), body, false, main, null, dismiss);
    }

    /** Two sentences; Chinese and Japanese take no space between them. */
    @NonNull
    protected static String join(@NonNull String first, @NonNull String second) {
        if (first.isEmpty() || first.endsWith("。")) {
            return first + second;
        }
        return first + " " + second;
    }

    /** Best effort: any failure reads as "no VPN", it only picks a sentence. */
    private boolean isVpnActive() {
        try {
            ConnectivityManager manager = (ConnectivityManager) requireContext()
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            Network network = manager == null ? null : manager.getActiveNetwork();
            NetworkCapabilities caps = network == null ? null : manager.getNetworkCapabilities(network);
            return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
        } catch (RuntimeException e) {
            return false;
        }
    }
}
