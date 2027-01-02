package com.solarized.firedown.phone.fragments;

import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.bumptech.glide.request.RequestOptions;
import com.google.android.material.snackbar.Snackbar;
import com.solarized.firedown.GlideHelper;
import com.solarized.firedown.Keys;
import com.solarized.firedown.R;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.p2pshare.P2pCountdown;
import com.solarized.firedown.p2pshare.P2pSessionPolicy;
import com.solarized.firedown.p2pshare.P2pShareController;
import com.solarized.firedown.p2pshare.ShareState;
import com.solarized.firedown.p2pshare.ShareState.Handed;
import com.solarized.firedown.utils.FragmentArgs;
import com.solarized.firedown.utils.QrCodes;

import java.io.File;

import dagger.hilt.android.AndroidEntryPoint;

/**
 * Send: a link through any app, or a code on this screen. Both are the same
 * offer, minted as soon as the screen opens; a tap that comes before it is
 * ready is remembered. Once handed over the service carries the share and the
 * screen may be left; with nothing handed over, leaving ends it.
 */
@AndroidEntryPoint
public class P2pSendFragment extends P2pShareBaseFragment {

    private DownloadEntity mDownloadEntity;
    /** Decided in onCreateView (P2pSessionPolicy), acted on in onViewCreated. */
    private boolean mStartOnCreate;
    /** Tapped before the offer was ready, or how to hand over a new one. */
    private Handed mWanted = Handed.NOT_YET;
    private String mDrawnCode;
    private boolean mCodeFits;

    /** Repaints the minutes left. */
    private final Handler mTickHandler = new Handler(Looper.getMainLooper());
    private final Runnable mTick = this::repaint;

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Null when opened from the notification: the session's file is used.
        mDownloadEntity = FragmentArgs.parcelable(this, Keys.ITEM_ID, DownloadEntity.class);
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater,
                             @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        ShareState live = mP2pController.peekState();
        String argPath = mDownloadEntity == null ? null : mDownloadEntity.getFilePath();
        P2pSessionPolicy.SendEntry entry = P2pSessionPolicy.sendEntry(
                live != null,
                live != null && live.role == ShareState.Role.SEND,
                live != null && live.isLive(),
                live != null && live.isInTransfer(),
                live != null && live.entity != null ? live.entity.getFilePath() : null,
                argPath,
                savedInstanceState != null);
        switch (entry) {
            case ATTACH -> mDownloadEntity = live.entity;
            case START -> mStartOnCreate = true;
            case BUSY -> {
                Snackbar.make(requireActivity().findViewById(Window.ID_ANDROID_CONTENT),
                        R.string.p2p_busy_other_transfer, Snackbar.LENGTH_LONG).show();
                mDownloadEntity = null;
            }
            case NOTHING -> mDownloadEntity = null;
        }
        // Nothing to send, or a Safe Folder file, which never leaves the phone.
        if (mDownloadEntity == null || mDownloadEntity.isFileSafe()
                || mDownloadEntity.getFilePath() == null) {
            mStartOnCreate = false;
            if (mNavController != null) {
                mNavController.popBackStack();
            }
            return null;
        }

        View view = inflater.inflate(R.layout.fragment_p2p_send, container, false);
        mToolbar = view.findViewById(R.id.toolbar);
        GlideHelper.load(mDownloadEntity, new RequestOptions(), view.findViewById(R.id.p2p_thumb));
        ((TextView) view.findViewById(R.id.p2p_file_name))
                .setText(new File(mDownloadEntity.getFilePath()).getName());
        view.findViewById(R.id.p2p_way_link).setOnClickListener(v -> want(Handed.LINK));
        view.findViewById(R.id.p2p_way_code).setOnClickListener(v -> want(Handed.CODE));
        view.findViewById(R.id.p2p_code_cancel).setOnClickListener(v -> startOver(Handed.NOT_YET));
        return view;
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        if (mStartOnCreate) {
            mStartOnCreate = false;
            mP2pController.startSend(mDownloadEntity);
        }
    }

    @Override
    public void onDestroyView() {
        mTickHandler.removeCallbacks(mTick);
        ShareState state = mP2pController.peekState();
        if (state != null && state.role == ShareState.Role.SEND) {
            if (!state.isLive()) {
                mP2pController.dismissFinished();
            } else if (state.handed == Handed.NOT_YET && !state.isInTransfer()
                    && !requireActivity().isChangingConfigurations()) {
                mP2pController.stop(); // nobody has the offer, so nobody can take it
            }
        }
        mDrawnCode = null;
        super.onDestroyView();
    }

    @Override
    protected int destinationId() {
        return R.id.p2p_send;
    }

    private void repaint() {
        View view = getView();
        if (view != null) {
            render(view, mP2pController.peekState());
        }
    }

    /* ── handing it over ────────────────────────────────────────────────── */

    private void want(@NonNull Handed how) {
        ShareState state = mP2pController.peekState();
        if (state == null || state.role != ShareState.Role.SEND) {
            startOver(how); // cancelled from the notification meanwhile
            return;
        }
        mWanted = how;
        repaint();
    }

    /** A new offer of the same file; {@code then} is how it goes out once ready. */
    private void startOver(@NonNull Handed then) {
        if (refuseWhileBusy()) {
            return;
        }
        mWanted = then;
        mP2pController.startSend(mDownloadEntity);
    }

    /** Counts as sent once the sheet is up: "Copy" on it is not reported. */
    private void sendLink(@NonNull String link) {
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_TEXT, link);
        startActivity(Intent.createChooser(intent, getString(R.string.p2p_send_link)));
    }

    /* ── rendering ──────────────────────────────────────────────────────── */

    @Override
    protected void render(@NonNull View view, @Nullable ShareState state) {
        mTickHandler.removeCallbacks(mTick);
        ShareState mine = state != null && state.role == ShareState.Role.SEND ? state : null;
        if (mine != null && mine.stage == ShareState.Stage.READY && mine.shareLink != null
                && mWanted != Handed.NOT_YET) {
            Handed how = mWanted;
            mWanted = Handed.NOT_YET;
            if (how == Handed.LINK) {
                sendLink(mine.shareLink);
            }
            // Publishes, which draws this screen again; the same way twice
            // ("Send again") changes nothing and falls through.
            if (mine.handed != how) {
                mP2pController.markHanded(how);
                return;
            }
        }
        // The session measures the file itself; until then the list's size.
        bindFileCard(view, mine, mine != null && mine.fileSize > 0
                ? mine.fileSize : mDownloadEntity.getFileSize());
        boolean waiting = mine == null || mine.stage == ShareState.Stage.PREPARING
                || mine.stage == ShareState.Stage.READY;
        Handed handed = mine == null ? Handed.NOT_YET : mine.handed;
        view.findViewById(R.id.p2p_ways).setVisibility(
                waiting && handed == Handed.NOT_YET ? View.VISIBLE : View.GONE);
        view.findViewById(R.id.p2p_code).setVisibility(
                waiting && handed == Handed.CODE ? View.VISIBLE : View.GONE);
        view.findViewById(R.id.p2p_message).setVisibility(View.GONE);
        if (waiting) {
            bindWay(view, R.id.p2p_way_link_sub, R.id.p2p_way_link_spinner, R.id.p2p_way_link_chevron,
                    R.string.p2p_send_link_sub, mWanted == Handed.LINK);
            bindWay(view, R.id.p2p_way_code_sub, R.id.p2p_way_code_spinner, R.id.p2p_way_code_chevron,
                    R.string.p2p_show_code_sub, mWanted == Handed.CODE);
            if (handed != Handed.NOT_YET) {
                bindWaiting(view, mine);
            }
            return;
        }
        Act cancel = new Act(R.string.cancel, this::confirmCancel);
        boolean named = mine.peerDevice != null && !mine.peerDevice.isEmpty();
        switch (mine.stage) {
            case TRANSFERRING -> showMessage(view, named
                            ? getString(R.string.p2p_sending_to, mine.peerDevice)
                            : getString(R.string.p2p_sending),
                    transferBody(mine), false, null, null, cancel);
            case DONE -> showMessage(view, named
                            ? getString(R.string.p2p_done_sent_to, mine.peerDevice)
                            : getString(R.string.p2p_done_sent),
                    null, false, null, null, new Act(R.string.p2p_done, this::closeFinished));
            case ERROR -> showFailure(view, mine, new Act(switch (handed) {
                case LINK -> R.string.p2p_send_new_link;
                case CODE -> R.string.p2p_show_new_code;
                case NOT_YET -> R.string.p2p_try_again;
            }, () -> startOver(handed)), new Act(R.string.cancel, this::closeFinished));
            default -> showMessage(view, getString(R.string.p2p_state_connecting),
                    getString(R.string.p2p_can_leave), true, null, null, cancel);
        }
    }

    private void bindWay(@NonNull View view, int subId, int spinnerId, int chevronId,
                         int subText, boolean preparing) {
        ((TextView) view.findViewById(subId)).setText(preparing ? R.string.p2p_preparing : subText);
        view.findViewById(spinnerId).setVisibility(preparing ? View.VISIBLE : View.GONE);
        view.findViewById(chevronId).setVisibility(preparing ? View.GONE : View.VISIBLE);
    }

    private void bindWaiting(@NonNull View view, @NonNull ShareState state) {
        long now = SystemClock.elapsedRealtime();
        int minutes = P2pCountdown.minutesLeft(state.offerExpiresAt, now);
        if (state.handed == Handed.LINK) {
            showMessage(view, getString(R.string.p2p_waiting),
                    join(getResources().getQuantityString(R.plurals.p2p_link_open_for, minutes, minutes),
                            getString(R.string.p2p_can_leave)),
                    false, null, new Act(R.string.p2p_send_again, () -> want(Handed.LINK)),
                    new Act(R.string.cancel, () -> startOver(Handed.NOT_YET)));
        } else {
            drawCode(view, state.shareLink);
            ((TextView) view.findViewById(R.id.p2p_code_title)).setText(
                    mCodeFits ? R.string.p2p_scan_this : R.string.p2p_qr_too_big);
            ((TextView) view.findViewById(R.id.p2p_code_body)).setText(
                    getResources().getQuantityString(R.plurals.p2p_code_open_for, minutes, minutes));
        }
        mTickHandler.postDelayed(mTick, P2pCountdown.nextTickMs(state.offerExpiresAt, now) + 50);
    }

    private void drawCode(@NonNull View view, @Nullable String link) {
        if (link == null || link.equals(mDrawnCode)) {
            return;
        }
        mDrawnCode = link;
        ImageView image = view.findViewById(R.id.p2p_qr);
        Bitmap code = QrCodes.encode(P2pShareController.qrTextOf(link));
        mCodeFits = code != null;
        image.setVisibility(mCodeFits ? View.VISIBLE : View.GONE);
        image.setImageBitmap(code);
    }
}
