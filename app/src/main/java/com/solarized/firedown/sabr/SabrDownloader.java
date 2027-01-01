package com.solarized.firedown.sabr;

import android.util.Base64;
import android.util.Log;

import com.solarized.firedown.BuildConfig;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import okhttp3.Connection;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * YouTube SABR (Server-Adaptive Bitrate) downloader.
 * Downloads video and audio segments via YouTube's SABR protocol using
 * ANDROID_VR client identity (no PO token required), handing every video and
 * audio segment to a {@link SegmentSink} as it lands (the inline fMP4 muxer).
 * Usage:
 *   SabrDownloader dl = new SabrDownloader(okHttpClient);
 *   dl.setStreamingUrl(sabrUrl);
 *   dl.setUstreamerConfig(base64Config);
 *   dl.setVideoFormat(new SabrMessages.FormatId(137, lmt, xtags));
 *   dl.setAudioFormat(new SabrMessages.FormatId(140, lmt, xtags));
 *   dl.setDurationMs(180000);
 *   dl.setMuxSink(new Fmp4Muxer(outputFile, 180000));
 *   SabrDownloader.Result result = dl.download();
 */
public class SabrDownloader {
    private static final String TAG = "SabrDownloader";

    /** Attempts per request on a network error. (Test hook: the harness lowers it.) */
    static int MAX_RETRIES = 10;
    private static final int MAX_BACKOFF_MS = 8000;
    private static final int BACKOFF_MULTIPLIER_MS = 500;
    private static final int REQUEST_TIMEOUT_MS = 60000;
    private static final MediaType PROTO_TYPE = MediaType.get("application/x-protobuf");

    private final OkHttpClient client;

    /**
     * The googlevideo address the last request's connection went to (set by
     * the network interceptor), and whether this download has logged an HTTP
     * refusal yet. Diagnostics only: a deterministic 403 on the stream URL is
     * either an unsolved n or a URL bound (ip=) to an address the request did
     * not leave from, typically IPv4 in the URL and IPv6 on the wire.
     */
    private volatile String lastRemoteAddress;
    private boolean httpRefusalLogged;

    /**
     * Retries an HTTP refusal of the stream URL gets: one, for a single edge
     * answering wrongly. The same URL is sent each time, so a refusal that
     * holds is the URL's (an n the server rejects, an expired URL, an ip=
     * the request did not leave from), and more retries only stretch the
     * error out before the download ends.
     */
    private static final int STREAM_REFUSAL_RETRIES = 1;
    private static final int STREAM_REFUSAL_RETRY_MS = 1000;
    private boolean streamUrlRefused;

    // Configuration (set before calling download())
    private String streamingUrl;
    private byte[] ustreamerConfig;
    private byte[] poToken;
    private SabrMessages.FormatId videoFormat;
    private SabrMessages.FormatId audioFormat;
    private long durationMs;
    private String audioTrackId = "";
    private int targetResolution = 1080;
    private int clientName = SabrMessages.CLIENT_WEB;
    private String clientVersion = null;
    // The phone as the attesting page reports it: the stream requests
    // must come from the same browser the PO token was attested in.
    private String osVersion = null;
    private String mobileUserAgent = "Mozilla/5.0 (Android 12; Mobile; rv:151.0) Gecko/151.0 Firefox/151.0";

    // Session state (managed internally)
    private int requestNumber = 0;
    private SabrMessages.NextRequestPolicy nextRequestPolicy;
    private final Map<Integer, SabrMessages.SabrContextUpdate> sabrContexts = new HashMap<>();
    private final Set<Integer> activeSabrContextTypes = new HashSet<>();

    // Format tracking
    private final Map<String, FormatState> initializedFormats = new HashMap<>();
    private String videoFormatKey;
    private String audioFormatKey;

    // Cancellation
    private volatile boolean aborted = false;
    private volatile boolean attestationRequired = false;

    // Fatal protocol-level error raised during UMP parsing. Set by the
    // SABR_ERROR and RELOAD_PLAYER_RESPONSE cases inside the parser lambda;
    // inspected by processUmpResponse after readStream returns. Used instead
    // of throwing RuntimeException out of the lambda, which previously
    // escaped all the way up and killed the worker thread.
    private SabrException fatalError;

    /** Callback for download progress */
    public interface ProgressListener {
        void onProgress(long downloadedMs, long totalMs, int videoSegments, int audioSegments);
    }

    /**
     * Sink that receives every completed segment as it lands, used to interleave
     * video+audio into a single fragmented MP4 during the download (see
     * {@link Fmp4Muxer}). It is the ONLY place the bytes go: the downloader
     * keeps no copy of its own, so a download with no sink discards its media
     * (the harness runs the protocol that way).
     */
    public interface SegmentSink {
        void onSegment(boolean isAudio, boolean isInit, long durationMs, byte[] data);
    }

    /**
     * Mints a fresh PO token when the server demands attestation mid-stream
     * (STREAM_PROTECTION_STATUS 3). Wired by SabrStrategy to
     * PoTokenGenerator; called on the download worker thread (blocking is
     * fine — it's the same thread the strategy minted the initial token on).
     * Returns the base64url token, or null/empty when minting failed.
     */
    public interface PoTokenRefresher {
        String refreshPoToken();
    }

    private ProgressListener progressListener;
    private SegmentSink muxSink;
    private PoTokenRefresher poTokenRefresher;

    /**
     * CONSECUTIVE failed renewals tolerated (each a new hidden player
     * session and its token). One normally settles a demand; past three in
     * a row with no progress the server is refusing the session, and more
     * renewals won't change the answer.
     *
     * <p>Consecutive, not lifetime: {@link #attestationRefreshCount} resets
     * on forward progress, because that proves the recovery worked. Demands
     * track media position rather than elapsed time, so a long video can
     * legitimately draw several within one short download, and each is a
     * fresh budget rather than a step toward failing it.</p>
     */
    private static final int MAX_ATTESTATION_REFRESHES = 3;
    private int attestationRefreshCount = 0;

    /** Re-mints performed by this download, never reset — the backstop that
     *  makes resetting {@link #attestationRefreshCount} on progress safe. */
    private int attestationRefreshTotal = 0;

    /**
     * Loop backstop: the most re-mints one download may perform, in total.
     *
     * <p>The consecutive cap above cannot bound this on its own, because it
     * resets on forward progress — so a server answering with segments AND
     * status=3 together would reset the budget every pass and re-mint
     * forever. That case is bounded by the media running out, but "bounded
     * by the length of the video" is not a bound worth relying on: it would
     * mean a real ~3 s attestation per segment.
     *
     * <p>SCALED, not fixed. Demands track media position, so a long video
     * legitimately draws more of them than a short one — a fixed ceiling
     * fails exactly the long videos it would be meant to protect (a
     * previous version of this used a flat 10 and was wrong for that
     * reason). One per five minutes of media, floor eight, is far above any
     * plausible real cadence while still being finite.
     */
    private int attestationBudgetTotal() {
        return (int) Math.max(8, (live ? LIVE_MAX_MS : durationMs) / (5 * 60 * 1000));
    }

    public SabrDownloader(OkHttpClient client) {
        this.client = client.newBuilder()
                .readTimeout(REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .addNetworkInterceptor(chain -> {
                    Connection connection = chain.connection();
                    if (connection != null && connection.socket().getInetAddress() != null) {
                        lastRemoteAddress = connection.socket().getInetAddress().getHostAddress();
                    }
                    return chain.proceed(chain.request());
                })
                .build();
    }

    // --- Configuration ---

    public void setStreamingUrl(String url) { this.streamingUrl = url; }
    public void setUstreamerConfig(String base64) {
        this.ustreamerConfig = Base64.decode(base64, Base64.URL_SAFE | Base64.NO_WRAP);
    }

    public void setPoToken(String base64) {
        // Original base64url string for URL pot= parameter
        this.poToken = base64 != null ? Base64.decode(base64, Base64.URL_SAFE | Base64.NO_WRAP) : null;
        this.attestationPending = false;
        this.tokenAccepted = false;
    }

    /** Media arrived on the current token in a response where the server
     *  reported nothing about it (no status 2 since the token was applied,
     *  no status 3 in that response). */
    private volatile boolean tokenAccepted = false;

    public boolean isTokenAccepted() { return tokenAccepted; }

    /** Status 2 ("attestation pending") was seen since the current token
     *  was applied: the server has not accepted THIS token. A session whose
     *  token it accepts sends no protection status at all. */
    private volatile boolean attestationPending = false;

    public boolean isAttestationPending() { return attestationPending; }

    /** How many refreshes in a row the server has demanded with no forward
     *  progress between them, the one being asked for included. */
    public int getConsecutiveAttestationRefreshes() { return attestationRefreshCount; }
    public void setVideoFormat(SabrMessages.FormatId fmt) { this.videoFormat = fmt; }
    public void setAudioFormat(SabrMessages.FormatId fmt) { this.audioFormat = fmt; }
    public void setDurationMs(long ms) { this.durationMs = ms; }

    // --- Live broadcasts (a stream URL with source=yt_live_broadcast) ---
    //
    // Learned on a device (2026-12, a 24/7 stream): the first request at the
    // live edge (playerTimeMs = MAX_SAFE_INTEGER, what the player sends)
    // answers with LIVE_METADATA (head sequence + time), a SABR_SEEK and the
    // head segment of each track. Every segment is self-initialising (its own
    // ftyp+moov, see Fmp4Muxer's live mode), its media header names a start
    // time but no duration, segments are 5 s, FORMAT_INITIALIZATION_METADATA
    // comes again in EVERY response, and a request from 0 is answered from
    // the far end of the DVR window (12 h back), so the next request always
    // asks from the newest segment's end.

    /** A live broadcast: recorded from the live edge until it ends, the user
     *  finishes it, or {@link #LIVE_MAX_MS}. */
    private boolean live;
    public void setLive(boolean live) { this.live = live; }
    public boolean isLive() { return live; }
    /** The video the stream is (a live stream can carry stitched ad segments
     *  of other videos; those are dropped). Null = not checked. */
    private String expectedVideoId;
    public void setExpectedVideoId(String id) { this.expectedVideoId = id; }

    /** The first request at the live edge: JavaScript's MAX_SAFE_INTEGER. */
    static final long LIVE_EDGE_MS = 9007199254740991L;
    /** A recording stops at this much media: the index slot at the file's
     *  start is sized for it (12 bytes a second, about 1 MB). Without the app
     *  on screen Android's own 6 h limit comes first. */
    public static final long LIVE_MAX_MS = 24L * 60 * 60 * 1000;
    /** Live: true once the recording should end for want of room on the disk. */
    private BooleanSupplier liveRoomLow = () -> false;
    public void setLiveRoomLow(BooleanSupplier check) { this.liveRoomLow = check; }
    /** No new segment, and the head not moving, for this long: the broadcast
     *  ended. (Test hook: the harness shortens it.) */
    static long LIVE_END_MS = 90_000;
    /** No new segment for this long even with the head moving: the recording
     *  is stuck, it ends there. (Test hook.) */
    static long LIVE_STUCK_MS = 5 * 60_000;
    /** The wait between requests at the head when nothing new came. */
    static long LIVE_POLL_MS = 2_500;
    /** A segment's length when neither its trun nor two in a row say. */
    static final long LIVE_DEFAULT_SEGMENT_MS = 5000;
    /** Session reloads in a row (no new media between) a recording allows. */
    static final int LIVE_MAX_RELOADS = 5;

    private long liveFirstVideoStartMs = -1;
    private long liveLastVideoStartMs = -1;
    private long liveSegmentMs = 0;
    private long liveSeekMs = -1;
    private long liveHeadSeq = -1;
    /** When the stream last showed it is alive: its head moved, or it sent
     *  a segment (an ad's included). */
    private long liveAliveAt;
    private boolean reloadRequested;

    /** Live: media recorded so far (the first video segment's start to the
     *  newest one's end). */
    public long getLiveRecordedMs() {
        if (liveFirstVideoStartMs < 0) return 0;
        return liveLastVideoStartMs + (liveSegmentMs > 0 ? liveSegmentMs : LIVE_DEFAULT_SEGMENT_MS) - liveFirstVideoStartMs;
    }

    /** Live: where the next request asks from. */
    private long liveNextPosition(long current) {
        if (liveLastVideoStartMs >= 0) {
            return liveLastVideoStartMs + (liveSegmentMs > 0 ? liveSegmentMs : LIVE_DEFAULT_SEGMENT_MS);
        }
        return liveSeekMs >= 0 ? liveSeekMs : current;
    }
    public void setAudioTrackId(String id) { this.audioTrackId = id; }
    public void setTargetResolution(int height) { this.targetResolution = height; }
    public void setClientInfo(int clientName, String clientVersion) {
        this.clientName = clientName;
        this.clientVersion = clientVersion;
    }
    public void setDevice(String osVersion, String mobileUserAgent) {
        this.osVersion = osVersion;
        if (mobileUserAgent != null && !mobileUserAgent.isEmpty()) {
            this.mobileUserAgent = mobileUserAgent;
        }
    }
    public void setProgressListener(ProgressListener l) { this.progressListener = l; }
    public void setMuxSink(SegmentSink sink) { this.muxSink = sink; }
    public void setPoTokenRefresher(PoTokenRefresher r) { this.poTokenRefresher = r; }

    /**
     * A new player session for the same video (an attestation demand mid-
     * download): its stream URL, config and token replace the old ones, and
     * everything the old session's server handed out (SABR contexts, the
     * next-request policy with its playback cookie) is dropped. Called on the
     * download thread, from the refresher.
     */
    public void renewSession(String url, String ustreamerConfigBase64, String poTokenBase64) {
        setStreamingUrl(url);
        setUstreamerConfig(ustreamerConfigBase64);
        if (poTokenBase64 != null && !poTokenBase64.isEmpty()) setPoToken(poTokenBase64);
        sabrContexts.clear();
        activeSabrContextTypes.clear();
        nextRequestPolicy = null;
    }

    /**
     * True when the download ended AT THE ATTESTATION WALL — the server was
     * demanding attestation when it died. That covers TWO terminal paths,
     * and the flag is deliberately true on both: the budget-exhausted path
     * (the token was REJECTED — fresh mints kept being refused) and the
     * mint-failed path (the token drew a status-3 and no replacement could
     * be minted, a network failure). Either way the token the caller has
     * cached is the one the server just answered status-3 to, so it is
     * stale for a retry and must be dropped — which is all this flag is
     * consumed for ({@code SabrStrategy} → {@code PoTokenGenerator
     * .invalidate}). Stays false for every other {@link SabrException}
     * cause (malformed config, player reload), whose token is innocent.
     *
     * <p>Only meaningful after {@link #download} has thrown: the flag is
     * cleared on each successful refresh, so it can only still be set on a
     * path that ended inside the attestation block.</p>
     */
    public boolean isAttestationRejected() { return attestationRequired; }

    /**
     * True once {@link #download} has thrown because googlevideo refused the
     * stream URL itself (401/403/404/410 on a retry too). The capture that
     * produced the URL cannot be downloaded; a new capture of the page can.
     */
    public boolean isStreamUrlRefused() { return streamUrlRefused; }
    /**
     * Stops the download: the loop ends at its next check, and the request in
     * flight is CANCELLED. A live stream's request at the head is held open by
     * the server until the next segment exists (~5 s), and a blocking socket
     * read ignores the thread interrupt, so without the cancel a Delete or
     * Finish waited for it (seen on a Pixel: the "deleted" snackbar, then the
     * row still there for a few seconds).
     */
    public void abort() {
        this.aborted = true;
        okhttp3.Call call = currentCall;
        if (call != null) {
            try {
                call.cancel();
            } catch (RuntimeException ignored) {
                // the loop sees `aborted` either way
            }
        }
    }

    /** The request in flight, for {@link #abort()}. */
    private volatile okhttp3.Call currentCall;

    // --- Download result ---

    public static class Result {
        public final long durationMs;
        public final int videoSegments;
        public final int audioSegments;
        /** Media bytes handed to the sink per track (init segments included). */
        public final long videoBytes;
        public final long audioBytes;

        public Result(long durationMs, int videoSegs, int audioSegs,
                      long videoBytes, long audioBytes) {
            this.durationMs = durationMs;
            this.videoSegments = videoSegs;
            this.audioSegments = audioSegs;
            this.videoBytes = videoBytes;
            this.audioBytes = audioBytes;
        }
    }

    // --- Format state tracking ---

    private static class FormatState {
        SabrMessages.FormatInitMetadata metadata;
        long downloadedDurationMs;
        int lastSegmentNumber = -1;
        /** Live: the first and newest segment start times, and the cadence. */
        long liveFirstStartMs = -1;
        long liveLastStartMs = -1;
        long liveSegmentMs = 0;
        final Set<Integer> downloadedSegments = new HashSet<>();
    }

    // --- Main download loop ---

    /**
     * Download the video+audio via SABR protocol. Every completed segment goes
     * to the {@link SegmentSink}; nothing is written to disk here.
     *
     * @return Result with the segment and byte counts per track
     * @throws IOException on network errors
     * @throws SabrException on protocol errors
     */
    public Result download() throws IOException, SabrException {
        if (streamingUrl == null) throw new SabrException("Streaming URL not set");
        if (ustreamerConfig == null) throw new SabrException("Ustreamer config not set");
        if (videoFormat == null || audioFormat == null) throw new SabrException("Formats not set");

        // `aborted` is NOT reset here: one downloader runs one download, and a
        // Stop/Finish that landed between the session lease and this call
        // must still stop it (resetting it here dropped such a stop).
        requestNumber = 0;
        initializedFormats.clear();
        sabrContexts.clear();
        activeSabrContextTypes.clear();
        nextRequestPolicy = null;
        videoFormatKey = null;
        audioFormatKey = null;
        fatalError = null;

        // Auto-detect client identity from c= param in the streaming URL.
        // The serverAbrStreamingUrl already has c=WEB or c=MWEB baked in by YouTube.
        // The protobuf body's clientInfo.clientName MUST match this, or we get 403.
        if (streamingUrl.contains("&c=WEB&") || streamingUrl.contains("?c=WEB&")) {
            if (clientName != SabrMessages.CLIENT_WEB) {
                Log.d(TAG, "URL has c=WEB, overriding client identity from MWEB to WEB");
                clientName = SabrMessages.CLIENT_WEB;
            }
        } else if (streamingUrl.contains("&c=MWEB&") || streamingUrl.contains("?c=MWEB&")) {
            if (clientName != SabrMessages.CLIENT_MWEB) {
                Log.d(TAG, "URL has c=MWEB, overriding client identity from WEB to MWEB");
                clientName = SabrMessages.CLIENT_MWEB;
            }
        }
        Log.d(TAG, "Using client identity: " + (clientName == SabrMessages.CLIENT_MWEB ? "MWEB" : "WEB")
                + " (cver=" + clientVersion + ")");

        liveFirstVideoStartMs = -1;
        liveLastVideoStartMs = -1;
        liveSegmentMs = 0;
        liveSeekMs = -1;
        liveHeadSeq = -1;
        reloadRequested = false;
        int liveReloads = 0;
        long liveLastProgressAt = System.currentTimeMillis();
        liveAliveAt = liveLastProgressAt;
        long playerTimeMs = live ? LIVE_EDGE_MS : 0;
        int totalVideoSegments = 0;
        int totalAudioSegments = 0;
        long totalVideoBytes = 0;
        long totalAudioBytes = 0;
        int noProgressCount = 0;
        int redirectCount = 0;
        // Only the last segment, under 5 s long, is still missing: worth
        // asking for, not worth failing a finished video over.
        boolean onlyTailLeft = false;

        while ((live || playerTimeMs < durationMs) && !aborted) {
            Log.d(TAG, "Fetching segments at position " + playerTimeMs + "ms / " + durationMs + "ms");

            // Respect server backoff
            if (nextRequestPolicy != null && nextRequestPolicy.backoffTimeMs > 0) {
                Log.d(TAG, "Server backoff: " + nextRequestPolicy.backoffTimeMs + "ms");
                sleep(nextRequestPolicy.backoffTimeMs);
            }

            // Build and send request
            SegmentResult segResult;
            try {
                segResult = fetchWithRetry(playerTimeMs);
            } catch (IOException ioe) {
                if (live && liveFirstVideoStartMs >= 0) {
                    // The network gave out (after fetchWithRetry's retries):
                    // what was recorded is the recording.
                    Log.w(TAG, "Live: the connection failed, the recording ends here: " + ioe.getMessage());
                    break;
                }
                if (onlyTailLeft) {
                    Log.w(TAG, "Last segment not fetched: " + ioe.getMessage());
                    break;
                }
                throw ioe;
            } catch (SabrException se) {
                if (live && reloadRequested && poTokenRefresher != null
                        && liveReloads < LIVE_MAX_RELOADS && !aborted) {
                    // The server wants a new player session (a long
                    // recording outlives its URL): lease one and go on.
                    reloadRequested = false;
                    liveReloads++;
                    Log.w(TAG, "Live: player reload requested, renewing the session ("
                            + liveReloads + "/" + LIVE_MAX_RELOADS + ")");
                    String fresh = null;
                    try {
                        fresh = poTokenRefresher.refreshPoToken();
                    } catch (Exception e) {
                        Log.w(TAG, "Live: session renewal failed", e);
                    }
                    if (fresh != null && !fresh.isEmpty()) {
                        setPoToken(fresh);
                        liveLastProgressAt = System.currentTimeMillis();
                        liveAliveAt = liveLastProgressAt;
                        continue;
                    }
                }
                if (aborted) break; // a Stop or Finish during the renewal
                if (live && liveFirstVideoStartMs >= 0) {
                    // A recording is what was recorded: the server ending the
                    // stream session ends the recording, it does not void it.
                    Log.w(TAG, "Live: the server ended the session, the recording ends here: "
                            + se.getMessage());
                    break;
                }
                if (onlyTailLeft) {
                    Log.w(TAG, "Last segment not served: " + se.getMessage());
                    break;
                }
                // Protocol-level error from the server (sabr.malformed_config,
                // reload requested, etc.). Not transient — stop downloading and
                // surface the failure to the caller.
                Log.w(TAG, "SABR protocol error, stopping download: " + se.getMessage());
                throw se;
            }
            if (segResult == null) {
                Log.w(TAG, "Failed to fetch segments after retries");
                break;
            }

            // Hand the segments to the sink
            int newSegments = 0;
            for (CompletedSegment seg : segResult.segments) {
                if (seg.isAudio) {
                    totalAudioSegments++;
                    totalAudioBytes += seg.data.length;
                } else {
                    totalVideoSegments++;
                    totalVideoBytes += seg.data.length;
                }
                // The inline muxer self-fails on anything unexpected; the
                // caller probe-validates its output afterwards.
                if (muxSink != null) {
                    muxSink.onSegment(seg.isAudio, seg.segmentNumber == 0,
                            seg.durationMs, seg.data);
                }
                newSegments++;
            }

            // Update player time from format state (live: from the segments'
            // own start times; their headers carry no duration)
            long prevPlayerTime = playerTimeMs;
            playerTimeMs = live ? liveNextPosition(playerTimeMs) : getDownloadedDuration();

            // Forward progress proves the last re-mint WORKED, so the
            // budget resets. Without this the count is a LIFETIME cap per
            // download rather than a run of consecutive failures, and a
            // download re-challenged a third time was failed on the spot
            // even though both earlier recoveries had succeeded.
            //
            // Demands track MEDIA POSITION, not elapsed time — the first
            // one lands around a minute of media, which on a fast
            // connection is a second or two into the transfer — so a long
            // video can legitimately draw many of them within a short
            // download. That is why there is no lifetime ceiling here: a
            // fixed one would fail exactly the long videos it was meant
            // to protect.
            //
            // Progress is what keeps this bounded, and it has to be the
            // SAME test the stall detector uses below, not merely
            // "segments arrived": a response carrying segments AND
            // status=3 together would otherwise reset the budget every
            // pass and never reach it, an unbounded re-mint loop costing
            // a real attestation plus the server's backoff each time.
            // Position only ever advances toward duration, so a download
            // that keeps recovering keeps finishing; one that stops
            // advancing stops resetting and hits the consecutive cap.
            if (playerTimeMs > prevPlayerTime && poToken != null
                    && !attestationPending && !attestationRequired) {
                tokenAccepted = true;
            }
            if (playerTimeMs > prevPlayerTime && attestationRefreshCount > 0) {
                Log.d(TAG, "Progress after re-mint — attestation budget reset");
                attestationRefreshCount = 0;
            }

            // Report progress (live: the media recorded, no total)
            if (progressListener != null) {
                progressListener.onProgress(live ? getLiveRecordedMs() : playerTimeMs,
                        live ? 0 : durationMs, totalVideoSegments, totalAudioSegments);
            }

            // Attestation demanded (status=3 seen while parsing this
            // response — any segments that rode alongside it are already
            // written above). Recover by minting a FRESH PO token and
            // continuing from the current position, or throw. This must
            // NEVER fall through to the normal completion return: it used
            // to (log-and-return the partial Result), and the strategy
            // finalized a 62-second truncation of a 100-minute video as a
            // FINISHED download — a broken-looking file with no honest
            // error anywhere (reported on-device).
            if (attestationRequired) {
                // Out of budget: either the same token keeps being refused
                // (consecutive cap) or this download has re-minted far more
                // often than any real one should (loop backstop). More
                // minting will not change the answer.
                if (aborted) break; // a Stop or Finish: the partial is the download
                if (onlyTailLeft) {
                    Log.w(TAG, "Last segment not served: attestation required");
                    break;
                }
                if (poTokenRefresher == null
                        || attestationRefreshCount >= MAX_ATTESTATION_REFRESHES
                        || attestationRefreshTotal >= attestationBudgetTotal()) {
                    if (live && liveFirstVideoStartMs >= 0) {
                        Log.w(TAG, "Live: attestation refused, the recording ends here");
                        break;
                    }
                    throw new SabrException("Attestation required by server — PO token "
                            + (poToken == null ? "missing" : "rejected")
                            + " after " + attestationRefreshCount + " consecutive ("
                            + attestationRefreshTotal + " total) refresh attempts ("
                            + playerTimeMs + "ms / " + durationMs + "ms downloaded)");
                }
                attestationRefreshCount++;
                attestationRefreshTotal++;
                Log.w(TAG, "Attestation required at " + playerTimeMs + "ms"
                        + " — a new player session for its token (attempt "
                        + attestationRefreshCount + "/" + MAX_ATTESTATION_REFRESHES
                        + ", " + attestationRefreshTotal + " total)");
                String fresh = null;
                try {
                    fresh = poTokenRefresher.refreshPoToken();
                } catch (Exception e) {
                    Log.w(TAG, "New player session failed", e);
                }
                if (fresh == null || fresh.isEmpty()) {
                    if (aborted) break;
                    if (live && liveFirstVideoStartMs >= 0) {
                        Log.w(TAG, "Live: no new player session, the recording ends here");
                        break;
                    }
                    // Nothing was minted AT ALL — the page was unreachable,
                    // the attestation fetch failed, or it timed out. That is
                    // a connection failure, not a refused token, and it must
                    // not be dressed up as one: the old message said "PO
                    // token rejected" for it, which sends the next debugging
                    // round after YouTube instead of after the network.
                    //
                    // Fail NOW rather than spending the second attempt.
                    // Re-minting seconds later over the same broken network
                    // just repeats the failure, and the honest end state is
                    // an ERROR row the user retries when they have signal —
                    // which restarts cleanly.
                    throw new SabrException("Could not get a new player session — network or"
                            + " YouTube page unavailable ("
                            + playerTimeMs + "ms / " + durationMs + "ms downloaded)");
                }
                setPoToken(fresh);
                attestationRequired = false;
                if (live) {
                    liveLastProgressAt = System.currentTimeMillis();
                    liveAliveAt = liveLastProgressAt;
                }
                Log.i(TAG, "New player session applied, resuming at " + playerTimeMs + "ms");
                continue;
            }

            if (live) {
                if (segResult.gotRedirect) {
                    if (++redirectCount > 10) {
                        Log.w(TAG, "Live: too many redirects (" + redirectCount + "), the recording ends");
                        break;
                    }
                    continue;
                }
                long now = System.currentTimeMillis();
                if (newSegments > 0 && playerTimeMs > prevPlayerTime) {
                    liveLastProgressAt = now;
                    liveAliveAt = now;
                    redirectCount = 0;
                    liveReloads = 0;
                } else if (now - liveLastProgressAt >= LIVE_END_MS && now - liveAliveAt >= LIVE_END_MS) {
                    Log.i(TAG, "Live: nothing new for " + (now - liveLastProgressAt)
                            + "ms and the head still (" + liveHeadSeq + "), the broadcast ended");
                    break;
                } else if (now - liveLastProgressAt >= LIVE_STUCK_MS) {
                    Log.w(TAG, "Live: no new segment for " + (now - liveLastProgressAt)
                            + "ms while the head moves (" + liveHeadSeq + "), the recording ends here");
                    break;
                }
                if (getLiveRecordedMs() >= LIVE_MAX_MS) {
                    Log.i(TAG, "Live: the recording reached its cap (" + LIVE_MAX_MS + "ms)");
                    break;
                }
                if (liveRoomLow.getAsBoolean()) {
                    Log.w(TAG, "Live: storage low, the recording ends here");
                    break;
                }
                if (newSegments == 0) {
                    // At the head: the next segment is not out yet.
                    sleep(LIVE_POLL_MS);
                }
                continue;
            }

            // Detect completion:
            // 1. Within 5 seconds of duration → close enough (rounding in
            //    ticks→ms), unless a format's last segment is still out: one
            //    shorter than that was never fetched, and the picture ended
            //    up to 5 s before the sound.
            onlyTailLeft = durationMs - playerTimeMs < 5000 && playerTimeMs > 0 && lastSegmentMissing();
            if (durationMs - playerTimeMs < 5000 && playerTimeMs > 0 && !onlyTailLeft) {
                Log.d(TAG, "Within 5s of duration, treating as complete ("
                        + playerTimeMs + "/" + durationMs + "ms)");
                break;
            }

            // 2. Got a redirect → use new URL, don't count as stall
            if (segResult.gotRedirect) {
                Log.d(TAG, "Got redirect, continuing with new URL");
                // Don't count redirects as stalls, but limit redirect chains
                redirectCount++;
                if (redirectCount > 10) {
                    Log.w(TAG, "Too many redirects (" + redirectCount + "), aborting");
                    break;
                }
                continue;
            }

            // 3. Got segments → reset stall counter, continue
            if (newSegments > 0 && playerTimeMs > prevPlayerTime) {
                noProgressCount = 0;
                redirectCount = 0;
                continue;
            }

            // 4. No new segments and no redirect → count as stall
            noProgressCount++;
            if (noProgressCount >= 5) {
                Log.d(TAG, "No progress after " + noProgressCount + " attempts, download complete");
                break;
            }
            Log.d(TAG, "No new segments (attempt " + noProgressCount + "/5), retrying...");
        }

        Log.i(TAG, "Download complete: " + totalVideoSegments + " video + "
                + totalAudioSegments + " audio segments, "
                + playerTimeMs + "ms / " + durationMs + "ms");

        return new Result(durationMs, totalVideoSegments, totalAudioSegments,
                totalVideoBytes, totalAudioBytes);
    }

    // --- Request building ---

    private byte[] buildRequestBody(long playerTimeMs) {
        // Collect active SABR contexts
        List<SabrMessages.SabrContextUpdate> activeContexts = new ArrayList<>();
        List<Integer> unsentTypes = new ArrayList<>();
        for (SabrMessages.SabrContextUpdate ctx : sabrContexts.values()) {
            if (activeSabrContextTypes.contains(ctx.type)) {
                activeContexts.add(ctx);
            } else {
                unsentTypes.add(ctx.type);
            }
        }

        // Build buffered ranges from format state
        List<byte[]> bufferedRanges = buildBufferedRanges();

        // Selected formats (only after initialization)
        SabrMessages.FormatId[] selected = null;
        if (!initializedFormats.isEmpty()) {
            selected = new SabrMessages.FormatId[]{ videoFormat, audioFormat };
        }

        return SabrMessages.buildAbrRequest(
                playerTimeMs,
                targetResolution,
                audioTrackId,
                new SabrMessages.FormatId[]{ videoFormat },
                new SabrMessages.FormatId[]{ audioFormat },
                selected,
                bufferedRanges.toArray(new byte[0][]),
                ustreamerConfig,
                poToken,
                nextRequestPolicy != null ? nextRequestPolicy.playbackCookieRaw : null,
                activeContexts.toArray(new SabrMessages.SabrContextUpdate[0]),
                unsentTypes.stream().mapToInt(i -> i).toArray(),
                clientName,
                clientVersion,
                osVersion
        );
    }

    private List<byte[]> buildBufferedRanges() {
        List<byte[]> ranges = new ArrayList<>();
        for (FormatState state : initializedFormats.values()) {
            if (state.downloadedSegments.isEmpty() || state.metadata == null) continue;
            if (live) {
                // What is held, on the stream's own clock: the server sends
                // the segments after it.
                if (state.liveFirstStartMs < 0) continue;
                int first = Integer.MAX_VALUE, last = 0;
                for (int seg : state.downloadedSegments) {
                    first = Math.min(first, seg);
                    last = Math.max(last, seg);
                }
                long seg = state.liveSegmentMs > 0 ? state.liveSegmentMs : LIVE_DEFAULT_SEGMENT_MS;
                long dur = state.liveLastStartMs + seg - state.liveFirstStartMs;
                SabrMessages.TimeRange tr = new SabrMessages.TimeRange();
                tr.startTicks = state.liveFirstStartMs;
                tr.durationTicks = dur;
                tr.timescale = 1000;
                ranges.add(SabrMessages.buildBufferedRange(state.metadata.formatId,
                        state.liveFirstStartMs, dur, first, last, tr));
                continue;
            }

            // Use accumulated duration and actual segment range
            long totalDurationMs = state.downloadedDurationMs;
            if (totalDurationMs <= 0) continue;

            // Find min/max segment numbers (excluding init segment 0)
            int startSeg = Integer.MAX_VALUE;
            int endSeg = 0;
            for (int seg : state.downloadedSegments) {
                if (seg == 0) continue; // skip init segment
                startSeg = Math.min(startSeg, seg);
                endSeg = Math.max(endSeg, seg);
            }
            if (startSeg == Integer.MAX_VALUE) continue; // only had init segment

            SabrMessages.TimeRange tr = new SabrMessages.TimeRange();
            tr.startTicks = 0;
            tr.durationTicks = totalDurationMs;
            tr.timescale = 1000;

            ranges.add(SabrMessages.buildBufferedRange(
                    state.metadata.formatId,
                    0, totalDurationMs,
                    startSeg, endSeg, tr
            ));
        }
        return ranges;
    }

    // --- Network ---


    private static class SegmentResult {
        List<CompletedSegment> segments = new ArrayList<>();
        boolean gotMediaHeaders = false;
        boolean gotRedirect = false;
    }

    private static class CompletedSegment {
        String formatKey;
        byte[] data;
        boolean isAudio;
        int segmentNumber;
        long durationMs;
    }

    private SegmentResult fetchWithRetry(long playerTimeMs) throws IOException, SabrException {
        int refusals = 0;
        for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
            if (aborted) return null;

            try {
                SegmentResult result = fetchAndProcess(playerTimeMs);
                return result;
            } catch (SabrException se) {
                // Protocol error (server rejected us). Not transient; don't retry.
                // Caller (download()) catches and stops gracefully.
                throw se;
            } catch (StreamRefusedException refused) {
                refusals++;
                if (refusals > STREAM_REFUSAL_RETRIES) {
                    streamUrlRefused = true;
                    throw new SabrException("Stream URL refused: HTTP " + refused.code
                            + " — the capture must be taken again", refused);
                }
                if (BuildConfig.DEBUG) {
                    Log.w(TAG, "HTTP " + refused.code + " on the stream URL, retrying once in "
                            + STREAM_REFUSAL_RETRY_MS + "ms");
                }
                sleep(STREAM_REFUSAL_RETRY_MS);
            } catch (IOException e) {
                // A cancelled call (abort): a stop, not a network error to retry.
                if (aborted) return null;
                String msg = e.getMessage() != null ? e.getMessage() : "";
                boolean isDns = msg.contains("resolve host") || msg.contains("No address");
                boolean isConnectionReset = msg.contains("connection abort")
                        || msg.contains("Connection reset") || msg.contains("ECONNRESET");

                if (attempt == MAX_RETRIES) throw e;

                // DNS errors: short retry — usually resolves within seconds
                // Connection resets: medium retry — CDN may have dropped us
                // Other errors: standard exponential backoff
                int backoff;
                if (isDns) {
                    backoff = Math.min(1000 * attempt, 5000); // 1s, 2s, 3s, 4s, 5s cap
                } else if (isConnectionReset) {
                    backoff = Math.min(500 * (1 << (attempt - 1)), 4000);
                } else {
                    backoff = Math.min(BACKOFF_MULTIPLIER_MS * (1 << (attempt - 1)), MAX_BACKOFF_MS);
                }

                Log.w(TAG, "Attempt " + attempt + "/" + MAX_RETRIES + " failed"
                        + (isDns ? " (DNS)" : isConnectionReset ? " (reset)" : "")
                        + ", retrying in " + backoff + "ms: " + msg);
                sleep(backoff);
            }
        }
        return null;
    }

    private SegmentResult fetchAndProcess(long playerTimeMs) throws IOException, SabrException {
        byte[] body = buildRequestBody(playerTimeMs);
        String url = streamingUrl;

        if (clientVersion == null) {
            throw new SabrException("No client version set — cannot build SABR request");
        }

        // Add params that the real MWEB YouTube player adds dynamically.
        // From HAR capture of working browser SABR request:
        //   rn (request number), cver (client version), alr=yes, cpn (client playback nonce)
        // NOTE: pot= is NOT in the browser's URL — PO token is only in the protobuf body.
        String sep = url.contains("?") ? "&" : "?";
        url += sep + "rn=" + requestNumber
                + "&cver=" + clientVersion
                + "&alr=yes"
                + "&cpn=" + generateCpn();
        requestNumber++;

        // Log full URL on first request only
        if (requestNumber == 1) {
            int mid = Math.min(url.length(), 500);
            Log.d(TAG, "SABR URL[0]: " + url.substring(0, mid));
            if (url.length() > 500) Log.d(TAG, "SABR URL[1]: " + url.substring(500));
        }
        Log.d(TAG, "SABR request to: " + url.substring(0, Math.min(url.length(), 120))
                + " (" + body.length + " bytes)");

        // Headers must match the client that generated the streaming URL.
        // From HAR: the browser uses mobile Firefox UA with m.youtube.com origin.
        String origin, referer, userAgent;
        if (clientName == SabrMessages.CLIENT_MWEB) {
            origin = "https://m.youtube.com";
            referer = "https://m.youtube.com/";
            // The UA the browser uses on m.youtube.com
            userAgent = mobileUserAgent;
        } else {
            origin = "https://www.youtube.com";
            referer = "https://www.youtube.com/";
            userAgent = "Mozilla/5.0 (X11; Linux x86_64; rv:149.0) Gecko/20100101 Firefox/149.0";
        }

        Request request = new Request.Builder()
                .url(url)
                .post(RequestBody.create(body, PROTO_TYPE))
                .addHeader("User-Agent", userAgent)
                .addHeader("Accept", "*/*")
                .addHeader("Accept-Language", "en-US")
                .addHeader("Accept-Encoding", "identity")
                .addHeader("Origin", origin)
                .addHeader("Referer", referer)
                .addHeader("Sec-Fetch-Dest", "empty")
                .addHeader("Sec-Fetch-Mode", "cors")
                .addHeader("Sec-Fetch-Site", "cross-site")
                .build();

        okhttp3.Call call = client.newCall(request);
        currentCall = call;
        if (aborted) call.cancel();   // an abort that landed before the call was published
        try (Response response = call.execute()) {
            if (!response.isSuccessful()) {
                logHttpRefusal(response, url);
                if (isStreamRefusal(response.code())) {
                    throw new StreamRefusedException(response.code());
                }
                throw new IOException("SABR request failed: " + response.code() + " " + response.message());
            }
            return processUmpResponse(response.body().byteStream());
        } finally {
            currentCall = null;
        }
    }

    // --- UMP response processing ---

    /**
     * Reads one response. Segments are marked as held while the response is
     * read ({@link #handleMediaEnd}), but reach the sink only once it was read
     * whole: if it fails part-way (a dropped connection, a protocol error),
     * the marks it made are UNDONE, so the next request does not report them
     * as buffered and the server sends them again. Without this a connection
     * drop mid-response left a hole in the file that the download did not see
     * (harness case 10h: 11 of 12 segments, finished as complete).
     */
    private SegmentResult processUmpResponse(InputStream in) throws IOException, SabrException {
        SegmentResult result = new SegmentResult();
        long[] liveSnap = live ? new long[]{liveFirstVideoStartMs, liveLastVideoStartMs, liveSegmentMs} : null;
        // The objects too: a response that repeats a format's metadata
        // replaces its FormatState (VOD), and a failure must put the old one back.
        Map<String, FormatState> refSnap = new HashMap<>(initializedFormats);
        Map<String, long[]> stateSnap = new HashMap<>();
        for (Map.Entry<String, FormatState> e : initializedFormats.entrySet()) {
            FormatState st = e.getValue();
            stateSnap.put(e.getKey(), new long[]{st.lastSegmentNumber, st.downloadedDurationMs,
                    st.liveFirstStartMs, st.liveLastStartMs, st.liveSegmentMs});
        }
        boolean ok = false;
        try {
            readUmp(in, result);
            ok = true;
            return result;
        } finally {
            if (!ok) {
                for (Map.Entry<String, FormatState> e : refSnap.entrySet()) {
                    if (initializedFormats.get(e.getKey()) != e.getValue()) {
                        initializedFormats.put(e.getKey(), e.getValue());
                    }
                }
                for (CompletedSegment seg : result.segments) {
                    FormatState st = initializedFormats.get(seg.formatKey);
                    if (st != null) st.downloadedSegments.remove(seg.segmentNumber);
                }
                for (Map.Entry<String, FormatState> e : initializedFormats.entrySet()) {
                    if (stateSnap.containsKey(e.getKey())) continue;
                    // A format first seen in the failed response: nothing of it is held.
                    FormatState st = e.getValue();
                    st.lastSegmentNumber = -1;
                    st.downloadedDurationMs = 0;
                    st.liveFirstStartMs = -1;
                    st.liveLastStartMs = -1;
                    st.liveSegmentMs = 0;
                }
                for (Map.Entry<String, long[]> e : stateSnap.entrySet()) {
                    FormatState st = initializedFormats.get(e.getKey());
                    if (st == null) continue;
                    long[] v = e.getValue();
                    st.lastSegmentNumber = (int) v[0];
                    st.downloadedDurationMs = v[1];
                    st.liveFirstStartMs = v[2];
                    st.liveLastStartMs = v[3];
                    st.liveSegmentMs = v[4];
                }
                if (liveSnap != null) {
                    liveFirstVideoStartMs = liveSnap[0];
                    liveLastVideoStartMs = liveSnap[1];
                    liveSegmentMs = liveSnap[2];
                }
                if (!result.segments.isEmpty()) {
                    Log.w(TAG, "Response failed part-way: " + result.segments.size()
                            + " whole segment(s) un-marked, to be asked for again");
                }
            }
        }
    }

    private void readUmp(InputStream in, SegmentResult result) throws IOException, SabrException {

        // Partial segment accumulation: headerId -> (formatKey, chunks, mediaHeader)
        Map<Integer, PartialSegment> partials = new HashMap<>();

        // Previously, SABR_ERROR and RELOAD_PLAYER_RESPONSE threw RuntimeException
        // wrapping SabrException to escape the functional-interface lambda (which
        // can't throw checked exceptions). That RuntimeException then propagated
        // through readStream → fetchAndProcess → fetchWithRetry (whose catch was
        // IOException-only) → download → the worker thread, crashing the process.
        //
        // The fix: use UmpReader's existing "return true = stop" contract. The
        // lambda writes the error to the `fatalError` field and returns true;
        // readStream returns cleanly; we inspect the field after and throw
        // SabrException as a checked exception. No thread-killing runtime leaks.
        fatalError = null;

        UmpReader.readStream(in, (partType, data, offset, length) -> {
            try {
                switch (partType) {
                    case UmpReader.FORMAT_INITIALIZATION_METADATA:
                        handleFormatInit(data, offset, length);
                        break;

                    case UmpReader.NEXT_REQUEST_POLICY:
                        nextRequestPolicy = SabrMessages.NextRequestPolicy.decode(data, offset, length);
                        Log.d(TAG, "NextRequestPolicy: backoff=" + nextRequestPolicy.backoffTimeMs + "ms");
                        break;

                    case UmpReader.MEDIA_HEADER:
                        handleMediaHeader(data, offset, length, partials);
                        result.gotMediaHeaders = true;
                        break;

                    case UmpReader.MEDIA:
                        handleMediaData(data, offset, length, partials);
                        break;

                    case UmpReader.MEDIA_END:
                        handleMediaEnd(data, offset, length, partials, result);
                        break;

                    case UmpReader.SABR_REDIRECT:
                        SabrMessages.SabrRedirect redirect = SabrMessages.SabrRedirect.decode(data, offset, length);
                        if (redirect.url != null && !redirect.url.isEmpty()) {
                            Log.i(TAG, "SABR redirect to: " + redirect.url);
                            streamingUrl = redirect.url;
                            result.gotRedirect = true;
                        }
                        break;

                    case UmpReader.SABR_ERROR:
                        SabrMessages.SabrError error = SabrMessages.SabrError.decode(data, offset, length);
                        Log.e(TAG, "SABR error: type=" + error.type + " code=" + error.code);
                        fatalError = new SabrException(
                                "SABR error: " + error.type + " (code " + error.code + ")");
                        return true; // stop reading — caller will throw fatalError

                    case UmpReader.SABR_CONTEXT_UPDATE:
                        SabrMessages.SabrContextUpdate ctx = SabrMessages.SabrContextUpdate.decode(data, offset, length);
                        if (ctx.value != null && ctx.value.length > 0) {
                            // writePolicy 1 = KEEP_EXISTING
                            if (ctx.writePolicy != 1 || !sabrContexts.containsKey(ctx.type)) {
                                sabrContexts.put(ctx.type, ctx);
                            }
                            if (ctx.sendByDefault) {
                                activeSabrContextTypes.add(ctx.type);
                            }
                        }
                        break;

                    case UmpReader.SABR_CONTEXT_SENDING_POLICY:
                        SabrMessages.SabrContextSendingPolicy policy =
                                SabrMessages.SabrContextSendingPolicy.decode(data, offset, length);
                        for (int t : policy.startPolicy) activeSabrContextTypes.add(t);
                        for (int t : policy.stopPolicy) activeSabrContextTypes.remove(t);
                        for (int t : policy.discardPolicy) sabrContexts.remove(t);
                        break;

                    case UmpReader.STREAM_PROTECTION_STATUS:
                        SabrMessages.StreamProtectionStatus sps =
                                SabrMessages.StreamProtectionStatus.decode(data, offset, length);
                        if (sps.status == 3) {
                            // Attestation required — YouTube demands PO token
                            // proof. The download loop reacts: it re-mints a
                            // fresh token via the PoTokenRefresher and resumes,
                            // or throws if that isn't possible — it must NEVER
                            // finish quietly here, see the loop's comment.
                            Log.w(TAG, "Stream protection: attestation required (status=3)");
                            attestationRequired = true;
                        } else if (sps.status == 2) {
                            Log.w(TAG, "Stream protection: attestation pending");
                            attestationPending = true;
                        }
                        break;

                    case UmpReader.LIVE_METADATA:
                        if (live) {
                            ProtobufWire.Reader r = new ProtobufWire.Reader(data, offset, length);
                            while (r.hasRemaining()) {
                                int tag = r.readTag();
                                if ((tag >>> 3) == 3 && (tag & 7) == 0) {
                                    long h = r.readVarint();
                                    if (h > liveHeadSeq) {
                                        if (liveHeadSeq >= 0) liveAliveAt = System.currentTimeMillis();
                                        liveHeadSeq = h;
                                    }
                                } else {
                                    r.skipField(tag & 7);
                                }
                            }
                        }
                        break;

                    case UmpReader.SABR_SEEK:
                        if (live) {
                            long ticks = -1, scale = 0;
                            ProtobufWire.Reader r = new ProtobufWire.Reader(data, offset, length);
                            while (r.hasRemaining()) {
                                int tag = r.readTag();
                                if ((tag >>> 3) == 1 && (tag & 7) == 0) ticks = r.readVarint();
                                else if ((tag >>> 3) == 2 && (tag & 7) == 0) scale = r.readVarint();
                                else r.skipField(tag & 7);
                            }
                            if (ticks >= 0 && scale > 0) liveSeekMs = ticks * 1000 / scale;
                        }
                        break;

                    case UmpReader.RELOAD_PLAYER_RESPONSE:
                        Log.w(TAG, "Server requested player reload");
                        reloadRequested = true;
                        fatalError = new SabrException("Player reload requested");
                        return true; // stop reading — caller will throw fatalError

                    default:
                        // Known parts we intentionally ignore (player-only, not needed for download).
                        // SNACKBAR_MESSAGE is a 2-byte {int32 id} the player maps to a
                        // toast string ("video quality changed", ...); it carries no
                        // media, no policy and no error, so a download has nothing to do
                        // with it. Server errors arrive as SABR_ERROR, never here.
                        if (partType != UmpReader.SELECTABLE_FORMATS
                                && partType != UmpReader.SNACKBAR_MESSAGE
                                && partType != UmpReader.PLAYBACK_START_POLICY
                                && partType != UmpReader.REQUEST_IDENTIFIER
                                && partType != UmpReader.START_BW_SAMPLING_HINT
                                && partType != UmpReader.ALLOWED_CACHED_FORMATS
                                && partType != UmpReader.SERVER_DRIVEN_CANCELLATION) {
                            Log.d(TAG, "Unhandled UMP part: " + UmpReader.partTypeName(partType)
                                    + " (" + length + " bytes)");
                        }
                        break;
                }
            } catch (RuntimeException re) {
                // Swallow parser-level failures (malformed bytes, bounds violations,
                // schema drift) so one bad part doesn't kill the whole download.
                // Fatal protocol errors now go through fatalError + return true,
                // so anything RuntimeException reaching here is genuinely unexpected.
                Throwable cause = re.getCause() != null ? re.getCause() : re;
                if (cause instanceof IllegalStateException
                        || cause instanceof IndexOutOfBoundsException
                        || cause instanceof NumberFormatException
                        || re instanceof IllegalStateException
                        || re instanceof IndexOutOfBoundsException) {
                    Log.w(TAG, "Failed to decode UMP part "
                            + UmpReader.partTypeName(partType)
                            + " (" + length + " bytes): " + cause.getMessage());
                } else {
                    // Unknown runtime failure — don't silently swallow, but don't
                    // crash either. Log with stack so it's visible if it happens.
                    Log.e(TAG, "Unexpected RuntimeException in UMP part "
                            + UmpReader.partTypeName(partType), re);
                }
            }
            return false; // continue reading
        });

        // If the parser stopped for a fatal protocol reason, surface it as a
        // checked SabrException so the retry loop and caller can handle it.
        if (fatalError != null) {
            SabrException toThrow = fatalError;
            fatalError = null;
            throw toThrow;
        }
    }

    // --- UMP part handlers ---

    private void handleFormatInit(byte[] data, int offset, int length) {
        SabrMessages.FormatInitMetadata meta = SabrMessages.FormatInitMetadata.decode(data, offset, length);
        String key = meta.formatKey();

        FormatState state = live ? initializedFormats.get(key) : null;
        if (state == null) {
            state = new FormatState();
            initializedFormats.put(key, state);
        }
        state.metadata = meta;
        if (live) {
            // Every live response repeats it: what was recorded stays recorded.
            if (meta.formatId != null) {
                if (meta.mimeType.startsWith("audio/")) audioFormatKey = key;
                else videoFormatKey = key;
            }
            return;
        }

        // Correct duration if metadata provides a reasonable value
        long metaDuration = meta.durationMs();
        if (metaDuration > 0) {
            // Sanity: metadata duration should be within 10x of innertube duration
            // If wildly different, the calculation is likely wrong — keep original
            if (durationMs <= 0 || (metaDuration < durationMs * 10 && metaDuration > durationMs / 10)) {
                if (metaDuration != durationMs) {
                    Log.d(TAG, "Correcting duration: " + durationMs + " -> " + metaDuration);
                    durationMs = metaDuration;
                }
            } else {
                Log.w(TAG, "Ignoring suspicious metadata duration: " + metaDuration
                        + "ms (innertube says " + durationMs + "ms)");
            }
        }

        // Track which format key is video vs audio
        if (meta.formatId != null) {
            if (meta.mimeType.startsWith("audio/")) {
                audioFormatKey = key;
            } else {
                videoFormatKey = key;
            }
        }

        Log.d(TAG, "Format initialized: " + key + " (" + meta.mimeType
                + ") segments=" + meta.endSegmentNumber);
    }

    private static class PartialSegment {
        String formatKey;
        SabrMessages.MediaHeader header;
        ByteArrayOutputStream chunks = new ByteArrayOutputStream();
    }

    private void handleMediaHeader(byte[] data, int offset, int length,
                                   Map<Integer, PartialSegment> partials) {
        SabrMessages.MediaHeader header = SabrMessages.MediaHeader.decode(data, offset, length);
        String formatKey = header.formatKey();

        FormatState state = initializedFormats.get(formatKey);
        if (state == null) {
            Log.w(TAG, "MediaHeader for unknown format: " + formatKey);
            return;
        }

        // A live stream's stitched ad is another video's segment: not ours.
        if (live && expectedVideoId != null && header.videoId != null
                && !header.videoId.isEmpty() && !header.videoId.equals(expectedVideoId)) {
            Log.d(TAG, "Live: segment of another video (" + header.videoId + ") dropped");
            liveAliveAt = System.currentTimeMillis(); // an ad break: the stream is alive
            return;
        }

        // Skip segments we've already downloaded
        int segNum = header.isInitSeg ? 0 : header.sequenceNumber;
        if (state.downloadedSegments.contains(segNum)) {
            Log.d(TAG, "Skipping already-downloaded segment " + segNum + " for " + formatKey);
            return;
        }

        PartialSegment partial = new PartialSegment();
        partial.formatKey = formatKey;
        partial.header = header;
        partials.put(header.headerId, partial);
    }

    private void handleMediaData(byte[] data, int offset, int length,
                                 Map<Integer, PartialSegment> partials) {
        if (length < 1) return;
        int headerId = data[offset] & 0xFF;
        PartialSegment partial = partials.get(headerId);
        if (partial == null) return;
        // Skip first byte (headerId), rest is media data
        partial.chunks.write(data, offset + 1, length - 1);
    }

    private void handleMediaEnd(byte[] data, int offset, int length,
                                Map<Integer, PartialSegment> partials,
                                SegmentResult result) {
        if (length < 1) return;
        int headerId = data[offset] & 0xFF;
        PartialSegment partial = partials.remove(headerId);
        if (partial == null) return;

        FormatState state = initializedFormats.get(partial.formatKey);
        if (state == null) return;

        byte[] segmentData = partial.chunks.toByteArray();

        // Verify content length
        if (partial.header.contentLength > 0 && segmentData.length != partial.header.contentLength) {
            Log.w(TAG, "Content length mismatch: expected " + partial.header.contentLength
                    + " got " + segmentData.length + " for segment " + partial.header.sequenceNumber);
            return;
        }

        int segNum = partial.header.isInitSeg ? 0 : partial.header.sequenceNumber;

        // Skip if already downloaded (belt-and-suspenders with handleMediaHeader check)
        if (state.downloadedSegments.contains(segNum)) {
            return;
        }

        // Calculate duration: use durationMs if available, otherwise compute from timeRange
        long segDurationMs = partial.header.durationMs;
        if (segDurationMs <= 0 && partial.header.timeRange != null
                && partial.header.timeRange.timescale > 0
                && partial.header.timeRange.durationTicks > 0) {
            segDurationMs = (long) Math.ceil(
                    (double) partial.header.timeRange.durationTicks
                            / partial.header.timeRange.timescale * 1000.0);
        }

        if (live) {
            long start = partial.header.startMs;
            if (state.liveFirstStartMs < 0 || start < state.liveFirstStartMs) state.liveFirstStartMs = start;
            if (start > state.liveLastStartMs) {
                int seqDelta = partial.header.sequenceNumber - state.lastSegmentNumber;
                if (state.liveLastStartMs >= 0 && state.lastSegmentNumber >= 0 && seqDelta > 0) {
                    // The cadence, also across a gap.
                    state.liveSegmentMs = (start - state.liveLastStartMs) / seqDelta;
                } else if (state.liveSegmentMs <= 0) {
                    // The first segment: its own length, from its trun.
                    long own = Fmp4Muxer.segmentDurationMs(segmentData);
                    if (own > 0) state.liveSegmentMs = own;
                }
                state.liveLastStartMs = start;
            }
            boolean video = !partial.formatKey.equals(audioFormatKey) && !partial.header.isAudio();
            if (video) {
                if (liveFirstVideoStartMs < 0) liveFirstVideoStartMs = start;
                if (state.liveSegmentMs > 0) liveSegmentMs = state.liveSegmentMs;
                liveLastVideoStartMs = Math.max(liveLastVideoStartMs, start);
            }
        }

        // Build completed segment
        CompletedSegment seg = new CompletedSegment();
        seg.data = segmentData;
        seg.isAudio = partial.formatKey.equals(audioFormatKey) || partial.header.isAudio();
        seg.segmentNumber = segNum;
        seg.formatKey = partial.formatKey;
        seg.durationMs = segDurationMs;
        result.segments.add(seg);

        // Update format state
        state.downloadedSegments.add(segNum);
        state.lastSegmentNumber = Math.max(state.lastSegmentNumber, segNum);
        state.downloadedDurationMs += segDurationMs;

        Log.d(TAG, (seg.isAudio ? "Audio" : "Video") + " segment " + segNum
                + " (" + segmentData.length + " bytes, " + segDurationMs + "ms)"
                + " total=" + state.downloadedDurationMs + "ms");
    }

    // --- Helpers ---

    /** Whether the picture or the sound being downloaded states its last
     *  segment's number and it is not here. */
    private boolean lastSegmentMissing() {
        for (FormatState state : initializedFormats.values()) {
            SabrMessages.FormatId id = state.metadata == null ? null : state.metadata.formatId;
            if (id == null || (videoFormat == null || id.itag != videoFormat.itag)
                    && (audioFormat == null || id.itag != audioFormat.itag)) {
                continue;
            }
            if (state.metadata.endSegmentNumber > 0
                    && state.lastSegmentNumber < state.metadata.endSegmentNumber) {
                return true;
            }
        }
        return false;
    }

    private long getDownloadedDuration() {
        // Use video format duration as the main progress indicator
        for (FormatState state : initializedFormats.values()) {
            if (state.metadata.mimeType != null && state.metadata.mimeType.startsWith("video/")) {
                return state.downloadedDurationMs;
            }
        }
        // Fall back to any format
        long max = 0;
        for (FormatState state : initializedFormats.values()) {
            max = Math.max(max, state.downloadedDurationMs);
        }
        return max;
    }

    /** Sleeps in short slices, so a Stop/Finish/Delete (abort) ends it at once
     *  even when nothing interrupts the thread. */
    private void sleep(long ms) {
        long end = System.currentTimeMillis() + ms;
        try {
            while (!aborted) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) return;
                Thread.sleep(Math.min(left, 100));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Once per download: what an HTTP refusal of the stream URL can tell
     * apart. The URL's ip= against the family the request left over (the
     * connection's remote address family), the n it carried (compare with the
     * capture's "[Process] SABR URL out" and "[Transform]" lines), and the
     * body, which googlevideo usually leaves empty.
     */
    private void logHttpRefusal(Response response, String url) {
        // The line carries the user's own address: debug and diagnostic
        // builds only (a published build strips logging anyway).
        if (!BuildConfig.DEBUG && !BuildConfig.DIAGNOSTIC) return;
        if (httpRefusalLogged) return;
        httpRefusalLogged = true;
        String body = "";
        try {
            if (response.body() != null) body = response.body().string();
        } catch (Exception ignored) {
        }
        if (body.length() > 300) body = body.substring(0, 300) + "…";
        String urlIp = queryParam(url, "ip");
        if (urlIp != null) {
            // Percent-encoded in the URL: an IPv6 address arrives as 2a02%3A…
            try {
                urlIp = URLDecoder.decode(urlIp, "UTF-8");
            } catch (Exception ignored) {
            }
        }
        String remote = lastRemoteAddress;
        String urlFamily = urlIp == null ? "none" : urlIp.indexOf(':') >= 0 ? "IPv6" : "IPv4";
        String wireFamily = remote == null ? "unknown" : remote.indexOf(':') >= 0 ? "IPv6" : "IPv4";
        boolean mismatch = urlIp != null && remote != null && !urlFamily.equals(wireFamily);
        Log.w(TAG, "HTTP " + response.code() + " on the stream URL: bound to ip=" + urlIp
                + " (" + urlFamily + "), request went over " + wireFamily
                + (remote != null ? " to " + remote : "")
                + (mismatch ? " — ADDRESS FAMILY MISMATCH" : "")
                + ", n=" + queryParam(url, "n") + ", c=" + queryParam(url, "c")
                + ", body=" + (body.isEmpty() ? "(empty)" : "\"" + body + "\""));
    }

    /** One query parameter's raw (still percent-encoded) value, or null. */
    private static String queryParam(String url, String name) {
        int q = url.indexOf('?');
        if (q < 0) return null;
        for (String pair : url.substring(q + 1).split("&")) {
            int eq = pair.indexOf('=');
            String key = eq < 0 ? pair : pair.substring(0, eq);
            if (key.equals(name)) return eq < 0 ? "" : pair.substring(eq + 1);
        }
        return null;
    }

    /** Generate a client playback nonce (cpn) — 16 random chars from [A-Za-z0-9_-] */
    private static final String CPN_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    private String cpn = null;
    private String generateCpn() {
        if (cpn == null) {
            StringBuilder sb = new StringBuilder(16);
            Random rng = new Random();
            for (int i = 0; i < 16; i++) sb.append(CPN_CHARS.charAt(rng.nextInt(CPN_CHARS.length())));
            cpn = sb.toString();
        }
        return cpn;
    }

    /** A status that refuses the URL itself; 5xx and 429 stay transient. */
    private static boolean isStreamRefusal(int code) {
        return code == 401 || code == 403 || code == 404 || code == 410;
    }

    /** googlevideo answered the stream URL with {@link #isStreamRefusal}. */
    private static class StreamRefusedException extends IOException {
        final int code;

        StreamRefusedException(int code) {
            super("SABR request failed: HTTP " + code);
            this.code = code;
        }
    }

    // --- Exception ---

    public static class SabrException extends Exception {
        public SabrException(String message) { super(message); }
        public SabrException(String message, Throwable cause) { super(message, cause); }
    }
}