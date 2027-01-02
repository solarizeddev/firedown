package com.solarized.firedown.phone.fragments;

import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.format.Formatter;
import android.text.style.StyleSpan;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.navigation.NavBackStackEntry;

import com.bumptech.glide.request.RequestOptions;
import com.solarized.firedown.GlideHelper;
import com.solarized.firedown.R;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.glide.MimeTypeThumbnail;
import com.solarized.firedown.p2pshare.P2pShareController;
import com.solarized.firedown.p2pshare.ShareState;
import com.solarized.firedown.utils.FileUriHelper;
import com.solarized.firedown.utils.NavigationUtils;

import dagger.hilt.android.AndroidEntryPoint;

/**
 * Receive: a tapped link or a scanned code becomes a request (who, what, how
 * big), and nothing connects before Accept. Its picture is not shown then: it
 * would have to pass through our server.
 */
@AndroidEntryPoint
public class P2pReceiveFragment extends P2pShareBaseFragment {

    /** Nav arg: a whole offer ({@code FDS1.}) or a short one ({@code FDO1.<id>}). */
    public static final String ARG_OFFER_CODE = "p2p.offer.code";

    /** Stands in for the sender's name while the sentence is formatted. */
    private static final String NAME_MARK = "\uE000";

    /** What the file card's picture was drawn for. */
    private String mDrawnFile;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater,
                             @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        View view = inflater.inflate(R.layout.fragment_p2p_receive, container, false);
        mToolbar = view.findViewById(R.id.toolbar);
        View accept = view.findViewById(R.id.p2p_accept);
        View decline = view.findViewById(R.id.p2p_decline);
        view.findViewById(R.id.p2p_scan_code).setOnClickListener(v -> scan());
        accept.setOnClickListener(v -> {
            accept.setEnabled(false);
            decline.setEnabled(false);
            mP2pController.acceptOffer();
        });
        decline.setOnClickListener(v -> mP2pController.declineOffer());
        return view;
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        observeScanResult();
        // Once: a recreated screen gets its args again, and attaches to the
        // running session through the state instead.
        Bundle args = getArguments();
        if (savedInstanceState == null && args != null) {
            onArrival(args);
        }
    }

    /**
     * A tapped link. Called for this screen's own args, and by DownloadsActivity
     * while this screen is already on top: a second copy of it would be brought
     * up before the first is taken down, whose onDestroyView would then decline
     * the session the link had just started.
     */
    public void onArrival(@NonNull Bundle args) {
        String code = args.getString(ARG_OFFER_CODE);
        if (code != null && !code.isEmpty()) {
            receive(code, true);
        }
    }

    private void receive(@NonNull String code, boolean byLink) {
        if (refuseWhileBusy()) {
            return;
        }
        if (code.startsWith(P2pShareController.OFFER_REF_PREFIX)) {
            mP2pController.startReceiveFromOfferRef(
                    code.substring(P2pShareController.OFFER_REF_PREFIX.length()), byLink);
        } else {
            mP2pController.startReceive(code, byLink);
        }
    }

    private void scan() {
        NavigationUtils.navigateSafe(mNavController, R.id.p2p_scan, P2pScanFragment.forOffer());
    }

    /** The scanner answers through this screen's back-stack entry. */
    private void observeScanResult() {
        NavBackStackEntry entry = mNavController == null ? null : mNavController.getCurrentBackStackEntry();
        if (entry == null) {
            return;
        }
        entry.getSavedStateHandle().<String>getLiveData(P2pScanFragment.RESULT_CODE)
                .observe(getViewLifecycleOwner(), code -> {
                    if (code == null || code.isEmpty()) {
                        return;
                    }
                    // Consumed: a recreate must not deliver it again.
                    entry.getSavedStateHandle().set(P2pScanFragment.RESULT_CODE, "");
                    receive(code, false);
                });
    }

    @Override
    public void onDestroyView() {
        ShareState state = mP2pController.peekState();
        if (state != null && state.role == ShareState.Role.RECEIVE) {
            if (!state.isLive()) {
                mP2pController.dismissFinished();
            } else if (!state.isInTransfer() && !requireActivity().isChangingConfigurations()) {
                // A request nobody answered is a no.
                mP2pController.declineOffer();
            }
        }
        mDrawnFile = null;
        super.onDestroyView();
    }

    @Override
    protected int destinationId() {
        return R.id.p2p_receive;
    }

    /* ── rendering ──────────────────────────────────────────────────────── */

    @Override
    protected void render(@NonNull View view, @Nullable ShareState state) {
        ShareState mine = state != null && state.role == ShareState.Role.RECEIVE ? state : null;
        boolean request = mine != null && mine.stage == ShareState.Stage.OFFERED;
        view.findViewById(R.id.p2p_idle).setVisibility(mine == null ? View.VISIBLE : View.GONE);
        view.findViewById(R.id.p2p_request).setVisibility(request ? View.VISIBLE : View.GONE);
        view.findViewById(R.id.p2p_request_buttons).setVisibility(request ? View.VISIBLE : View.GONE);
        view.findViewById(R.id.p2p_transfer).setVisibility(
                mine != null && !request ? View.VISIBLE : View.GONE);
        if (mine == null) {
            return;
        }
        if (request) {
            bindRequest(view, mine);
            return;
        }
        boolean known = mine.fileName != null;
        view.findViewById(R.id.p2p_file_card).setVisibility(known ? View.VISIBLE : View.GONE);
        if (known) {
            ((TextView) view.findViewById(R.id.p2p_file_name)).setText(mine.fileName);
            bindPicture(view, mine);
            bindFileCard(view, mine, mine.fileSize);
        }
        Act cancel = new Act(R.string.cancel, this::confirmCancel);
        switch (mine.stage) {
            case PREPARING, READY -> showMessage(view, getString(R.string.p2p_preparing), null, true,
                    null, null, cancel);
            case TRANSFERRING -> showMessage(view, mine.peerDevice == null || mine.peerDevice.isEmpty()
                            ? getString(R.string.p2p_receiving)
                            : getString(R.string.p2p_receiving_from, mine.peerDevice),
                    transferBody(mine), false, null, null, cancel);
            case DONE -> showMessage(view, getString(R.string.p2p_done_received), null, false,
                    mine.received == null ? null
                            : new Act(R.string.p2p_open, () -> openItemWith(mine.received)),
                    null, new Act(R.string.p2p_done, this::closeFinished));
            case ERROR -> showFailure(view, mine, mine.retryCode == null
                            ? new Act(R.string.p2p_scan_code, this::scan)
                            : new Act(R.string.p2p_try_again,
                                    () -> receive(mine.retryCode, mine.arrivedRemote)),
                    new Act(R.string.cancel, this::closeFinished));
            default -> showMessage(view, getString(R.string.p2p_state_connecting),
                    getString(R.string.p2p_can_leave), true, null, null, cancel);
        }
    }

    /** The type's picture until the file is here, then its own. */
    private void bindPicture(@NonNull View view, @NonNull ShareState state) {
        DownloadEntity received = state.received;
        String key = received != null ? received.getFilePath() : state.fileName;
        if (key == null || key.equals(mDrawnFile)) {
            return;
        }
        mDrawnFile = key;
        if (received != null) {
            GlideHelper.load(received, new RequestOptions(), view.findViewById(R.id.p2p_thumb));
        } else {
            ((ImageView) view.findViewById(R.id.p2p_thumb)).setImageDrawable(
                    MimeTypeThumbnail.generateDrawable(requireContext(), mimeOf(state), true));
        }
    }

    @NonNull
    private static String mimeOf(@NonNull ShareState state) {
        return state.mime == null ? "" : state.mime;
    }

    private void bindRequest(@NonNull View view, @NonNull ShareState state) {
        view.findViewById(R.id.p2p_accept).setEnabled(true);
        view.findViewById(R.id.p2p_decline).setEnabled(true);
        TextView from = view.findViewById(R.id.p2p_request_from);
        String device = state.peerDevice == null ? "" : state.peerDevice.trim();
        if (device.isEmpty()) {
            from.setText(R.string.p2p_wants_to_send_unknown);
        } else {
            // The name goes where the translation puts it, in bold.
            String text = getString(R.string.p2p_wants_to_send, NAME_MARK);
            SpannableStringBuilder styled = new SpannableStringBuilder(text);
            int at = text.indexOf(NAME_MARK);
            if (at >= 0) {
                styled.replace(at, at + NAME_MARK.length(), device);
                styled.setSpan(new StyleSpan(Typeface.BOLD), at, at + device.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            from.setText(styled);
        }
        ((TextView) view.findViewById(R.id.p2p_request_name)).setText(state.fileName);
        ((TextView) view.findViewById(R.id.p2p_request_size)).setText(
                Formatter.formatShortFileSize(requireContext(), state.fileSize));
        String mime = mimeOf(state);
        ImageView icon = view.findViewById(R.id.p2p_request_icon);
        icon.setBackgroundTintList(ColorStateList.valueOf(MimeTypeThumbnail.groundColor(requireContext())));
        icon.setImageResource(FileUriHelper.getMimeTypeIcon(mime));
        // An unknown type is just "File", never "BIN File".
        boolean unknown = mime.isEmpty() || "application/octet-stream".equalsIgnoreCase(mime);
        icon.setContentDescription(unknown ? getString(R.string.media_type_file)
                : FileUriHelper.getLongMimeText(requireContext(), mime));
    }
}
