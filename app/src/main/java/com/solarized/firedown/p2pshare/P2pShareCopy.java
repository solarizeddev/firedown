package com.solarized.firedown.p2pshare;

import androidx.annotation.NonNull;
import androidx.annotation.StringRes;

import com.solarized.firedown.R;

/**
 * What a failed share says: one title and, when there is something to add, one
 * line under it. One mapping for both screens and the final notification.
 */
public final class P2pShareCopy {

    private P2pShareCopy() {
    }

    @StringRes
    public static int errorTitle(@NonNull String code) {
        return switch (code) {
            case ShareState.ERROR_LOST, ShareState.ERROR_STALLED -> R.string.p2p_error_lost;
            case ShareState.ERROR_ENDED -> R.string.p2p_error_ended;
            case ShareState.ERROR_TIMEOUT -> R.string.p2p_error_timeout;
            case ShareState.ERROR_BAD_CODE -> R.string.p2p_error_bad_code;
            case ShareState.ERROR_NO_PATH, ShareState.ERROR_ANSWER -> R.string.p2p_error_connect;
            default -> R.string.p2p_error_generic;
        };
    }

    /**
     * 0 = the title says it all.
     *
     * @param vpnActive     a VPN is up on THIS phone: most likely what closed
     *                      the direct path, and something the user can change
     * @param relayMissing  the share ran without our relay, so a pair on two
     *                      networks had nothing to try
     * @param arrivedRemote receiver: the offer came by link. Nobody answering
     *                      then usually means that the sender is gone, since a
     *                      link keeps showing a request for as long as the
     *                      offer is kept; the text says "may", it is not known
     */
    @StringRes
    public static int errorBody(@NonNull String code, boolean sender, boolean vpnActive,
                                boolean arrivedRemote, boolean relayMissing) {
        return switch (code) {
            case ShareState.ERROR_NO_PATH -> {
                if (vpnActive) {
                    yield R.string.p2p_error_no_path_vpn;
                }
                if (relayMissing) {
                    yield R.string.p2p_error_no_path_norelay;
                }
                yield !sender && arrivedRemote
                        ? R.string.p2p_error_no_path_link : R.string.p2p_error_no_path;
            }
            case ShareState.ERROR_ANSWER -> R.string.p2p_error_no_path_link;
            case ShareState.ERROR_LOST, ShareState.ERROR_STALLED, ShareState.ERROR_ENDED,
                 ShareState.ERROR_BAD_CODE ->
                    sender ? 0 : R.string.p2p_ask_again;
            default -> 0;
        };
    }
}
