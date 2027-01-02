package com.solarized.firedown.p2pshare;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.solarized.firedown.data.entity.DownloadEntity;

/**
 * One share session as the screens and the foreground service see it — a
 * SNAPSHOT published by {@link P2pShareController} on every change (through
 * {@link P2pShareController#getState()}), never the controller's live
 * fields. The screens are windows onto the session, not its owners: a
 * screen that is created while a session is already running renders this
 * snapshot and is indistinguishable from one that started it, which is what
 * lets the sender leave the screen (the service carries the transfer) and
 * come back through the notification.
 *
 * <p>Everything a screen could need to repaint from scratch is here: the
 * role and stage, the file (the sender's {@link DownloadEntity} for its card,
 * the receiver's name/size/mime from the parsed offer), the peer's device
 * name, the share link, its expiry and how it was handed over, progress, the
 * live path's relayed/direct fact, the error, the received row, and a
 * one-shot {@link #notice} keyed by {@link #noticeSeq} so a screen shows each
 * once.
 *
 * <p>Mutable on purpose — the controller edits its private copy and
 * publishes {@link #copy()}; observers must treat what they receive as
 * read-only.
 */
public final class ShareState {

    public enum Role { SEND, RECEIVE }

    /**
     * Stages, in the order a session walks them. {@code READY} is the
     * sender's "offer minted, waiting for someone to accept"; {@code OFFERED} is the receiver's
     * preview (Accept / Decline). {@code DONE}/{@code ERROR} are TERMINAL:
     * the engine and servers are already torn down, the snapshot stays so
     * the screen can show the outcome until it is dismissed.
     */
    public enum Stage { PREPARING, READY, OFFERED, CONNECTING, CONNECTED, TRANSFERRING, DONE, ERROR }

    /** Error code for an offer nobody accepted within its lifetime. */
    public static final String ERROR_TIMEOUT = "timeout";
    /** Engine: no connection came up between the two phones. */
    public static final String ERROR_NO_PATH = "no-path";
    /** Receiver: the answer reached the sender on no path. */
    public static final String ERROR_ANSWER = "answer";
    /** The scanned or tapped code is unreadable, or its link has expired. */
    public static final String ERROR_BAD_CODE = "bad-code";
    /** Error code for an engine that failed to come up or died mid-share. */
    public static final String ERROR_ENGINE = "engine";
    /** Engine: a path that carried bytes died (the network changed under it). */
    public static final String ERROR_LOST = "lost";
    /** Engine: the channel stayed open but nothing moved for the watchdog's window. */
    public static final String ERROR_STALLED = "stalled";
    /** Engine: the other phone cancelled, or failed and said so. */
    public static final String ERROR_ENDED = "ended";

    @NonNull public Role role;
    @NonNull public Stage stage = Stage.PREPARING;

    /** Sender only: the download being shared (the file card, re-attach). */
    @Nullable public DownloadEntity entity;
    /** The shared file as the OTHER side sees it (offer fields). */
    @Nullable public String fileName;
    public long fileSize;
    @Nullable public String mime;

    /** The other device's name; a sender learns it from the answer (empty
     *  from an older receiver). */
    @Nullable public String peerDevice;

    /** How the sender hands the file over. */
    public enum Handed { NOT_YET, LINK, CODE }

    /**
     * Sender: the share link (READY onward), for the share sheet and the QR
     * alike. Decided once per offer and never changed after: a code on screen
     * may have a camera on it.
     */
    @Nullable public String shareLink;
    @NonNull public Handed handed = Handed.NOT_YET;
    /**
     * Sender: end of the offer's lifetime on {@code SystemClock.elapsedRealtime}
     * (READY onward); the screen counts it down. Not wall-clock, so a clock
     * change can't jump the countdown. 0 until the offer is minted.
     */
    public long offerExpiresAt;

    /** Receiver: the offer arrived by link (phones apart). */
    public boolean arrivedRemote;
    /** Receiver, after an error: the short code that could not be looked up. */
    @Nullable public String retryCode;
    public long done;
    public long total;
    public long rate;
    /** A live-connection blip while transferring (bar frozen, not stuck). */
    public boolean reconnecting;
    /** The selected path, once known: TRUE relayed, FALSE direct, null unknown. */
    @Nullable public Boolean relayed;
    /**
     * Whether this session got relay (TURN) credentials: FALSE = the share
     * runs direct+STUN only (offline, the API unreachable, the relay not
     * deployed), so a later no-path names that instead of blaming the
     * network; null until the fetch settled.
     */
    @Nullable public Boolean relayAvailable;

    /** ERROR stage: the engine/controller error code. */
    @Nullable public String errorCode;
    /** DONE stage: bytes moved. */
    public long bytes;
    /** Receiver DONE: the FINISHED download row (its picture, Open). */
    @Nullable public DownloadEntity received;

    /** The receiver said no (sender, READY stays). */
    public static final String NOTICE_DECLINED = "declined";
    /** One-shot message for the screen (see {@link #noticeSeq}); a NOTICE_* key. */
    @Nullable public String notice;
    public int noticeSeq;

    public ShareState(@NonNull Role role) {
        this.role = role;
    }

    @NonNull
    public ShareState copy() {
        ShareState s = new ShareState(role);
        s.stage = stage;
        s.entity = entity;
        s.fileName = fileName;
        s.fileSize = fileSize;
        s.mime = mime;
        s.peerDevice = peerDevice;
        s.shareLink = shareLink;
        s.handed = handed;
        s.offerExpiresAt = offerExpiresAt;
        s.arrivedRemote = arrivedRemote;
        s.retryCode = retryCode;
        s.done = done;
        s.total = total;
        s.rate = rate;
        s.reconnecting = reconnecting;
        s.relayed = relayed;
        s.relayAvailable = relayAvailable;
        s.errorCode = errorCode;
        s.bytes = bytes;
        s.received = received;
        s.notice = notice;
        s.noticeSeq = noticeSeq;
        return s;
    }

    /** True until the session reached DONE or ERROR. */
    public boolean isLive() {
        return stage != Stage.DONE && stage != Stage.ERROR;
    }

    /** True once bytes are moving (a progress event fired, not yet done). */
    public boolean isTransferring() {
        return stage == Stage.TRANSFERRING;
    }

    /**
     * True from the moment both sides committed (the sender's engine applied
     * an answer, the receiver accepted) until the end: CONNECTING, CONNECTED
     * or TRANSFERRING. A new session must not replace one in this phase
     * ({@link P2pSessionPolicy#blocksNewSession}).
     */
    public boolean isInTransfer() {
        return stage == Stage.CONNECTING || stage == Stage.CONNECTED
                || stage == Stage.TRANSFERRING;
    }
}
