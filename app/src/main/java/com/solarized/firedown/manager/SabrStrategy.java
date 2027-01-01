package com.solarized.firedown.manager;

import com.solarized.firedown.BuildConfig;
import com.solarized.firedown.utils.MediaTags;

import com.solarized.firedown.utils.BrowserHeaders;
import android.os.Build;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.solarized.firedown.StoragePaths;
import com.solarized.firedown.data.Download;
import com.solarized.firedown.geckoview.PoTokenGenerator;
import com.solarized.firedown.hls.HlsUnsupportedException;
import com.solarized.firedown.hls.TrackMerger;
import com.solarized.firedown.hls.Uninterruptible;
import com.solarized.firedown.media.StreamEntity;
import com.solarized.firedown.media.MediaInfo;
import com.solarized.firedown.media.MetadataReader;
import com.solarized.firedown.media.MetadataReaders;
import com.solarized.firedown.media.StreamInfo;
import com.solarized.firedown.sabr.Fmp4Muxer;
import com.solarized.firedown.sabr.HiddenPlayerPool;
import com.solarized.firedown.sabr.SabrDownloader;
import com.solarized.firedown.sabr.SabrMessages;
import com.solarized.firedown.utils.FileUriHelper;
import com.solarized.firedown.utils.MessageHelper;
import com.solarized.firedown.utils.WebUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Map;
import org.apache.commons.io.FilenameUtils;

import java.io.File;
import java.io.IOException;

/**
 * SABR (Server-Adaptive Bitrate) download strategy.
 *
 * Downloads video and audio segments via YouTube's SABR protocol using
 * MWEB client identity with BotGuard PO token for attestation, interleaving
 * them into ONE fragmented MP4 as they arrive ({@link Fmp4Muxer}). That file
 * is the download: no raw per-track copy is kept, FFmpeg only ever
 * stream-copies the inline file itself when its probe refuses it.
 */
public class SabrStrategy implements DownloadStrategy {

    private static final String TAG = SabrStrategy.class.getSimpleName();

    // The download phase fills the whole 0–100% bar; the subsequent FFmpeg
    // mux is shown as an indeterminate "Finishing…" state, not a determinate
    // slice, so it no longer needs a reserved weight.
    private static final int DOWNLOAD_WEIGHT = 100;
    /** A live recording ends with this much room left (or half of what there was). */
    private static final long LIVE_SPACE_FLOOR_BYTES = 500L << 20;

    /** Minimum time the "Finishing…" state is held on screen. The mux can be
     *  sub-second (stream copy), too fast for the UI to ever render the state
     *  before FINISHED replaces it; this guarantees it's perceptible. */
    private static final long MIN_FINISHING_VISIBLE_MS = 700;

    /** Written by the download thread, read by stop() on the engine thread. */
    private volatile SabrDownloader sabrDownloader;
    /** The finalization's work (probe, remux), so a Delete can stop it;
     *  guarded by {@link #ffmpegLock} (never stop a freed object). */
    private final Object ffmpegLock = new Object();
    private MetadataReader activeReader;
    private TrackMerger activeRemux;
    /** The capture's tags, written again by the remux. */
    @Nullable private Map<String, String> tags;
    private DownloadCallback callback;
    private DownloadContext context;
    private volatile boolean stopped;
    private Fmp4Muxer muxer;

    @Override
    public void execute(DownloadRequest request, DownloadContext context, DownloadCallback callback)
            throws IOException {
        this.callback = callback;
        this.context = context;

        // ====================================================================
        // 1. Validate SABR parameters
        // ====================================================================

        String sabrUrl = request.getSabrUrl();
        String sabrConfig = request.getSabrConfig();

        if (TextUtils.isEmpty(sabrUrl) || TextUtils.isEmpty(sabrConfig)) {
            Log.e(TAG, "Missing SABR data, cannot proceed");
            callback.onError(MessageHelper.IOEXCEPTION);
            return;
        }

        // ====================================================================
        // 2. Resolve output file path
        // ====================================================================

        String mimeType = request.getMimeType();
        if (TextUtils.isEmpty(mimeType)) mimeType = FileUriHelper.MIMETYPE_MP4;
        callback.onMimeResolved(mimeType);

        File file = context.getOutputFile();
        String ext = FileUriHelper.getFileExtensionFromMimeType(mimeType);
        if (TextUtils.isEmpty(ext)) ext = "mp4";
        file = new File(file.getParent(),
                FileUriHelper.baseNameOf(file.getName()) + "." + ext);
        String resolvedPath = callback.onFilePathResolved(file.getAbsolutePath());
        file = new File(resolvedPath);

        if (TextUtils.isEmpty(request.getDescription())) {
            callback.onDescriptionResolved(WebUtils.getTitle(request.getOrigin()));
        }

        // ====================================================================
        // 3. Configure and run SABR downloader
        // ====================================================================

        // try/finally so the inline muxer's file handle is closed on every
        // exit path, including the uncaught IOException from
        // sabrDownloader.download() (network error). close() is idempotent —
        // the normal path also calls it before validation.
        try {
            executeInternal(request, file);
        } catch (IOException e) {
            // The network gave up mid-download (the downloader's retries
            // ran out). The row becomes an ERROR that restarts from zero, so
            // the partial file is no download: drop it rather than leave a
            // truncated video in the public folder. A user's stop never gets
            // here, it ends the download without an exception.
            if (muxer != null) {
                muxer.close();
            }
            if (!stopped && !context.isStopped() && file.exists()) {
                file.delete();
            }
            throw e;
        } finally {
            if (muxer != null) {
                muxer.close();
            }
        }
    }


    private void executeInternal(DownloadRequest request, File file)
            throws IOException {
        sabrDownloader = new SabrDownloader(context.getOkHttpClient());
        sabrDownloader.setStreamingUrl(request.getSabrUrl());
        sabrDownloader.setUstreamerConfig(request.getSabrConfig());

        // The stream session comes from a REAL player: a hidden watch page
        // of the player pool (HiddenPlayerSessions) loads the video, and its
        // player's first stream request hands over the stream URL with the
        // player's own n, the ustreamer config, the client version, the
        // visitor and the player's own PO token. Nothing is minted or solved
        // here, and nothing falls back: a page that cannot deliver ends the
        // download with its reason.
        session = acquireSession(request, false);
        if (session == null) {
            return;
        }
        applySession(session);
        String poToken = session.poToken;
        Log.d(TAG, "Player session: token " + (poToken == null ? 0 : poToken.length()) + " chars");

        // Mid-stream attestation (STREAM_PROTECTION_STATUS 3): a NEW player
        // session, asked ahead of the queue, replaces the URL, config and
        // token, and the download resumes from its position.
        sabrDownloader.setPoTokenRefresher(() -> {
            HiddenPlayerPool.PlayerSession renewed = acquireSession(request, true);
            if (renewed == null) return null;
            // The download continues only on the same encodes: another
            // last-modified is another file, and its segments would not fit.
            if (!sameEncode(session, renewed, request.getSabrVideoItag())
                    || !sameEncode(session, renewed, request.getSabrAudioItag())) {
                Log.w(TAG, "The renewed session serves other encodes: the download ends (a retry starts over)");
                return null;
            }
            session = renewed;
            sabrDownloader.renewSession(renewed.streamingUrl, renewed.ustreamerConfig, renewed.poToken);
            if (!TextUtils.isEmpty(renewed.clientVersion)) {
                sabrDownloader.setClientInfo(SabrMessages.CLIENT_MWEB, renewed.clientVersion);
            }
            return renewed.poToken;
        });

        sabrDownloader.setDevice(Build.VERSION.RELEASE, BrowserHeaders.getMobileUserAgentString());

        // The tile's qualities, as this session serves them: the itag the
        // user picked, with the session's own last-modified and xtags.
        SabrMessages.FormatId videoFmt = formatIn(session, request.getSabrVideoItag(),
                request.getSabrVideoLastModified(), request.getSabrVideoXtags());
        SabrMessages.FormatId audioFmt = formatIn(session, request.getSabrAudioItag(),
                request.getSabrAudioLastModified(), request.getSabrAudioXtags());
        if (videoFmt == null || audioFmt == null) {
            Log.e(TAG, "The player session no longer offers itag "
                    + (videoFmt == null ? request.getSabrVideoItag() : request.getSabrAudioItag()));
            callback.onError(MessageHelper.IOEXCEPTION);
            return;
        }

        sabrDownloader.setVideoFormat(videoFmt);
        sabrDownloader.setAudioFormat(audioFmt);

        // DownloadRequest carries durationTime in microseconds (sourced from
        // FFprobe metadata or the JS path's ms→µs conversion). SabrDownloader
        // expects milliseconds, so convert once here.
        long durationMs = request.getDurationTime() / 1000;
        sabrDownloader.setDurationMs(durationMs);
        // A live broadcast, as the player says (videoDetails.isLive): no end to
        // reach. Not the URL's source=yt_live_broadcast alone: a broadcast that
        // just ended still carries it, and recorded "live" it would finish as
        // its last few seconds.
        boolean live = session.live;
        if (!live && session.streamingUrl.contains("source=yt_live_broadcast")) {
            Log.i(TAG, "A past broadcast (not live now): downloaded as a video");
        }
        sabrDownloader.setLive(live);
        sabrDownloader.setExpectedVideoId(session.videoId);
        if (live) {
            Log.i(TAG, "Live broadcast: recording from the live edge");
            // The row shows a recording (no percentage) and offers Finish.
            callback.onLiveStream(true);
        }
        sabrDownloader.setTargetResolution(request.getSabrTargetHeight());

        String audioTrackId = request.getSabrAudioTrackId();
        if (!TextUtils.isEmpty(audioTrackId)) {
            sabrDownloader.setAudioTrackId(audioTrackId);
        }

        // Unified progress: SABR download = 0-95%
        sabrDownloader.setProgressListener((downloadedMs, totalMs, videoSegs, audioSegs) -> {
            if (stopped) return;
            int dlPct = totalMs > 0
                    ? Math.min((int)(downloadedMs * DOWNLOAD_WEIGHT / totalMs), DOWNLOAD_WEIGHT)
                    : 0;
            // The inline muxer writes the output file as the segments arrive,
            // so its length IS the downloaded-so-far figure a direct-to-file
            // download reports (0 until both inits are in and the header is
            // written — a beat, not the whole download).
            reportProgress(dlPct, downloadedMs, totalMs, file.length());
        });

        // Inline fMP4 muxer: interleaves video+audio into `file` as segments
        // arrive, so the playable file is ready the instant the download ends.
        // It is the ONLY copy of the download — no raw per-track streams are
        // kept beside it (they doubled the disk writes and the peak disk space
        // of every download). It self-fails on anything it can't handle, and
        // the end of the download probe-validates `file`; see step 5.
        muxer = live ? new Fmp4Muxer(file, SabrDownloader.LIVE_MAX_MS, true)
                : new Fmp4Muxer(file, durationMs);
        // The capture's title and author in the file (MediaTags); a tag that
        // cannot be built is left out, never failing the download.
        tags = MediaTags.of(request.getTitle(), request.getDescription(), file.getAbsolutePath());
        muxer.setTags(tags);
        sabrDownloader.setMuxSink(muxer);
        File folder = file.getParentFile();
        if (live && folder != null) {
            // Ends while there is room: a full disk would cost the recording.
            long floor = Math.min(LIVE_SPACE_FLOOR_BYTES, folder.getUsableSpace() / 2);
            sabrDownloader.setLiveRoomLow(() -> floor > 0 && folder.getUsableSpace() < floor);
        }

        Log.d(TAG, "Starting SABR download: video=" + request.getSabrVideoItag()
                + " audio=" + request.getSabrAudioItag()
                + " duration=" + durationMs + "ms"
                + " target=" + request.getSabrTargetHeight() + "p"
                + (poToken != null ? " poToken=yes" : " poToken=no"));

        // Report initial progress so UI shows 0%
        reportProgress(0, 0, durationMs);

        SabrDownloader.Result result;
        try {
            result = sabrDownloader.download();
        } catch (SabrDownloader.SabrException e) {
            Log.e(TAG, "SABR download failed: " + e.getMessage(), e);

            if (isDeleted()) {
                if (muxer != null) muxer.close();   // before the file goes (else its sidx write fails on a deleted file)
                if (file.exists()) file.delete();
                return;
            }

            // The partial file goes with the error: the row restarts from
            // zero, and a truncated video left in the public folder (and the
            // gallery) is the broken file this path exists to prevent.
            if (!stopped && !context.isStopped()) {
                if (muxer != null) {
                    muxer.close();
                }
                if (file.exists()) {
                    file.delete();
                }
            }

            // A server-refused download ERRORS — no salvage. This used to
            // fall through and mux whatever segments existed, which
            // finalized an attestation-stopped download (62 s of a
            // 100-minute video) as a FINISHED entry: a broken-looking file
            // with no honest error anywhere (reported on-device — the row
            // said complete, playback showed nothing sensible). The
            // deliberate partial path is the USER's stop/finish, handled
            // below via `stopped`; a SabrException (attestation after the
            // re-mint attempts, malformed config, player reload) is the
            // server ending the download, and the honest outcome is an
            // ERROR row the user can retry. A refused stream URL says so: a
            // retry sends the same URL, only a new capture of the page helps.
            callback.onError(sabrDownloader.isStreamUrlRefused()
                    ? MessageHelper.STREAM_REFUSED : MessageHelper.IOEXCEPTION);
            return;
        }

        // ====================================================================
        // 4. Handle delete — abort, no mux
        // ====================================================================

        if (isDeleted()) {
            Log.d(TAG, "Download deleted, cleaning up");
            if (muxer != null) muxer.close();
            if (file.exists()) file.delete();
            return;
        }

        // Check if anything arrived
        if (result.videoSegments == 0 || result.videoBytes == 0) {
            Log.w(TAG, "No video data downloaded");
            if (file.exists()) file.delete();
            if (!stopped) {
                callback.onError(MessageHelper.IOEXCEPTION);
            }
            return;
        }

        Log.d(TAG, "SABR download phase complete: "
                + result.videoBytes / 1024 + "KB video + "
                + result.audioBytes / 1024 + "KB audio"
                + (stopped ? " (user stopped, partial)" : ""));

        // ====================================================================
        // 5. Validate the inline mux. A user finish included: close() patches
        //    the partial file to its real length, and that IS the playable
        //    partial the user asked for.
        // ====================================================================

        // Validation (and the rare remux below) runs after the bytes are in.
        // Rather than freeze the bar near the top, flip the row into an
        // indeterminate "Finishing…" state for its duration. onProcessing() is
        // honoured even when sealed, so this also covers the user-finish path
        // (which seals to FINISHED first).
        // A Finish interrupts this thread as well as stopping it; the flag
        // would cut every wait below short (the "Finishing…" hold) and make
        // any interruptible IO here fail. The stop itself is `stopped`.
        if (stopped) Thread.interrupted();
        callback.onProcessing();
        long finishingShownAt = System.currentTimeMillis();

        // The inline fMP4 is the download. close() writes the seek index and
        // patches the durations; the probe then has to read it as a real
        // container with a duration and a video stream. A file the muxer gave
        // up on AFTER its header (a torn fragment, an index that did not fit)
        // is still ISO-BMFF up to that point, so it is read again track by
        // track and rewritten as a classic MP4 (TrackMerger.remuxFile), and
        // the copy is probed the same way. Nothing else is left
        // to try: an unusable result is an ERROR row, never a FINISHED row over
        // a broken file.
        muxer.close();
        // The check and the repair run on a thread of their own: a Finish or
        // the system timeout interrupts this one, and Media3's reads throw on
        // an interrupted thread, which would read as a broken file. A Delete
        // stops them through stop().
        final File written = file;
        long inlineDuration = Uninterruptible.run("sabr-finish", () -> {
            long d = 0;
            if (muxer.isHeaderWritten() && written.exists() && written.length() > 0) {
                d = probePlayableDuration(written);
            }
            if (d <= 0 && muxer.hasHeader() && !isDeleted()
                    && written.exists() && written.length() > 0) {
                Log.w(TAG, "Inline fMP4 " + (muxer.isFailed() ? "muxer gave up" : "failed the probe")
                        + " — remuxing it");
                d = remuxInline(written);
            }
            return d;
        }, 0L);

        // Delete arrived during the download or the validation
        if (isDeleted()) {
            if (file.exists()) file.delete();
            return;
        }

        if (inlineDuration <= 0) {
            Log.e(TAG, "SABR output unusable (muxer failed=" + muxer.isFailed()
                    + " header=" + muxer.hasHeader() + " bytes=" + file.length() + ")");
            // A broken file must not sit behind a FINISHED row. The user-finish
            // path has sealed FINISHED already and onError is a no-op on a
            // sealed task, so the file is removed: onRunComplete then turns a
            // FINISHED row with no file into ERROR/FILE_NOT_FOUND, retryable.
            if (file.exists()) file.delete();
            callback.onError(MessageHelper.IOEXCEPTION);
            return;
        }
        Log.d(TAG, "Inline fMP4 validated: " + inlineDuration + "ms, " + file.length() + " bytes");

        // Hand the just-probed file duration to the task so its post-download
        // refreshMetadataFromFile can skip re-probing the SAME file seconds
        // later. The duplicate probe was pure waste on every SABR finish, and
        // in the user-finish repro the second probe was the step that never
        // returned (row stuck on "Finishing…" forever).
        callback.onFileDurationProbed(inlineDuration);

        // The validation is a probe of a local file, so for a small clip it
        // completes in well under a second — fast enough that the "Finishing…"
        // state would be written and then overwritten by FINISHED within one
        // frame, and the Paging differ coalesces the two so the user never
        // sees it. Hold the state on screen for a short minimum so the
        // transition is always perceptible. Applies to the user-finish path
        // too (a tiny partial probes just as fast).
        long shownFor = System.currentTimeMillis() - finishingShownAt;
        if (shownFor < MIN_FINISHING_VISIBLE_MS) {
            sleep(MIN_FINISHING_VISIBLE_MS - shownFor);
        }

        // ====================================================================
        // 6. Done
        // ====================================================================

        // Stopped (user finish): the partial file is the download.
        if (stopped) {
            if (file.exists() && file.length() > 0) {
                callback.onImgResolved(file.getAbsolutePath());
                callback.onFileSizeKnown(file.length());
            }
            // Boundary log — everything after this line is DownloadTask/
            // RunnableManager territory (onRunComplete → recycleTask), so a
            // "Finishing…" row stuck with this line printed puts the wedge
            // there, not in the strategy.
            Log.d(TAG, "user finish: partial file finalized ("
                    + file.length() + " bytes)");
            return;
        }

        // Normal completion
        reportProgress(100, file.length(), file.length());
        callback.onImgResolved(file.getAbsolutePath());
        callback.onFileSizeKnown(file.length());
        callback.onStatusChanged(Download.FINISHED);
        Log.d(TAG, "download finished: " + file.length() + " bytes");
    }

    // ========================================================================
    // Stop / Delete
    // ========================================================================

    @Override
    public void stop() {
        stopped = true;
        SabrDownloader d = sabrDownloader;
        if (d != null) {
            d.abort();
        }
        // A Delete also stops the finalization's FFmpeg work (a probe, or the
        // stream-copy remux of a large file, which could otherwise hold the
        // row on "Finishing…" after the "deleted" snackbar). A Finish or the
        // system timeout leaves it alone: they want the file.
        if (isDeleted()) {
            synchronized (ffmpegLock) {
                if (activeReader != null) activeReader.stop();
                if (activeRemux != null) activeRemux.stop();
            }
        }
    }

    private boolean isDeleted() {
        return context != null && context.isDeleted();
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    /** Interruptible sleep — re-flags the thread interrupt on wake so the
     *  download thread's cancellation path still sees it. */
    private static void sleep(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void reportProgress(int percent, long downloaded, long total) {
        reportProgress(percent, downloaded, total, -1);
    }

    /**
     * As {@link #reportProgress(int, long, long)}; {@code bytes} is kept for
     * the callers but not reported — DownloadTask.onProgress reads the growing
     * size from the file itself, and paces every report.
     */
    private void reportProgress(int percent, long downloaded, long total, long bytes) {
        if (callback == null) return;
        // Raw: DownloadTask.onProgress paces every report (one owner).
        // No onFileSizeKnown here: that is a ROW WRITE (it must survive a
        // seal), and a tick is not one any more — onProgress reads the
        // growing size from the file itself (LiveProgressStore).
        callback.onProgress(Math.min(percent, 100), downloaded, total);
    }

    /**
     * Probe-validates a muxed file before it is trusted as the download: it
     * must read as a real container with a positive duration and at least one
     * video stream. A muxer bug that produced a malformed file fails here, and
     * the caller remuxes or errors instead — so an unverified muxer can never
     * ship a broken download.
     *
     * @return the probed duration when the file is a playable mux, {@code 0}
     *         otherwise. Returning the duration (rather than a boolean) lets the
     *         caller forward it via {@code onFileDurationProbed} so the task's
     *         post-download refresh doesn't probe the same file a second time.
     */
    private long probePlayableDuration(File file) {
        MetadataReader reader = MetadataReaders.create("sabr");
        synchronized (ffmpegLock) {
            activeReader = reader;
        }
        try {
            if (isDeleted()) return 0;   // deleted already: nothing to validate
            MediaInfo meta = reader.getStreamInfo(file.getAbsolutePath(), null, false);
            if (meta == null || meta.getDuration() <= 0) {
                return 0;
            }
            ArrayList<StreamEntity> streams = reader.getStreams();
            if (streams == null) {
                return 0;
            }
            for (StreamEntity stream : streams) {
                if (stream != null
                        && stream.getCodecType() == StreamInfo.CodecType.VIDEO.getValue()) {
                    return meta.getDuration();
                }
            }
            return 0;
        } catch (Exception e) {
            return 0;
        } finally {
            synchronized (ffmpegLock) {
                activeReader = null;
                reader.stop();
                reader.release();
            }
        }
    }

    /**
     * Rewrites the inline fragmented MP4 at {@code file} as a classic MP4
     * beside it and moves the copy over the original: Media3 reads each track
     * of the muxer's own output (a header plus the fragments written so far
     * is enough, which is exactly what a muxer that gave up after its header
     * leaves), and {@link TrackMerger} writes them. A file that ends inside a
     * fragment keeps what came before. The copy is probed like the original
     * before it replaces it.
     *
     * @return the probed duration of the remuxed file, {@code 0} when the
     *         input could not be read or the copy did not probe either (the
     *         original is left as it was; the caller decides)
     */
    private long remuxInline(File file) {
        File tmp = StoragePaths.sabrRemuxTempFor(file);
        if (tmp.exists() && !tmp.delete()) {
            Log.e(TAG, "remux: stale temp in the way: " + tmp);
            return 0;
        }
        TrackMerger merger = new TrackMerger(null, Collections.emptyMap());
        merger.setTags(tags);
        synchronized (ffmpegLock) {
            activeRemux = merger;
        }
        String outcome;
        try {
            if (isDeleted()) return 0;   // deleted already: no remux
            TrackMerger.Result r = merger.remuxFile(file, tmp, null);
            outcome = "samples=" + r.samples + (r.stopped ? " (stopped)" : "");
        } catch (HlsUnsupportedException e) {
            outcome = "unsupported: " + e.getMessage();
        } catch (IOException e) {
            // A file cut inside a fragment: what came before is indexed.
            outcome = (merger.indexWritten() ? "cut, kept what was read: " : "failed: ") + e.getMessage();
        } finally {
            synchronized (ffmpegLock) {
                activeRemux = null;
            }
        }
        long duration = 0;
        if (!isDeleted() && tmp.exists() && tmp.length() > 0) {
            duration = probePlayableDuration(tmp);
        }
        if (duration > 0 && tmp.renameTo(file)) {
            Log.d(TAG, "remux: classic MP4 in place (" + file.length() + " bytes, " + outcome + ")");
            return duration;
        }
        Log.e(TAG, "remux failed: " + outcome + " probed=" + duration);
        if (tmp.exists()) tmp.delete();
        return 0;
    }

    /** The current player session (renewed on an attestation demand). */
    private volatile HiddenPlayerPool.PlayerSession session;
    /** How long a download waits for a hidden page's player to hand over its session. */
    private static final long SESSION_WAIT_MS = 75_000;

    /**
     * A player session for the request's video from the pool, or null after
     * reporting the error (or a stop). {@code urgent} for a renewal mid-download.
     */
    @Nullable
    private HiddenPlayerPool.PlayerSession acquireSession(@NonNull DownloadRequest request, boolean urgent) {
        PoTokenGenerator gen = context.getPoTokenGenerator();
        String videoId = request.getSabrVideoId();
        if (gen == null || TextUtils.isEmpty(videoId)) {
            Log.e(TAG, "No player pool or no video id");
            if (!urgent) callback.onError(MessageHelper.IOEXCEPTION);
            return null;
        }
        // acquire() blocks for up to SESSION_WAIT_MS while the pool's own work
        // runs on the main thread: from there it could only time out.
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            if (BuildConfig.DEBUG) throw new IllegalStateException("acquireSession on the main thread");
            Log.e(TAG, "acquireSession on the main thread");
            if (!urgent) callback.onError(MessageHelper.IOEXCEPTION);
            return null;
        }
        long t0 = SystemClock.elapsedRealtime();
        try {
            HiddenPlayerPool.PlayerSession s = gen.players().pool().acquire(videoId, request.isSaveToVault(),
                    SESSION_WAIT_MS, () -> stopped || context.isStopped(), urgent);
            Log.d(TAG, "Player session for " + videoId + " in " + (SystemClock.elapsedRealtime() - t0) + "ms");
            return s;
        } catch (HiddenPlayerPool.SessionFailure e) {
            Log.w(TAG, "No player session for " + videoId + ": " + e.getMessage());
            if (!urgent && !stopped && !context.isStopped()) callback.onError(sessionError(e.getMessage()));
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /**
     * The row's error for a session that never came: the page's own answer
     * when it said why (sign-in; a video its player will not play), else a
     * connection error (the page did not load or its player did not start in
     * time, which a retry with signal can fix).
     */
    static int sessionError(@Nullable String reason) {
        if (reason == null) return MessageHelper.IOEXCEPTION;
        if (reason.startsWith("LOGIN_REQUIRED")) return MessageHelper.NEEDS_LOGIN;
        if (reason.startsWith("private tabs closed")) return MessageHelper.PRIVATE_TABS_CLOSED;
        if (reason.startsWith("UNPLAYABLE") || reason.startsWith("ERROR")
                || reason.startsWith("LIVE_STREAM_OFFLINE") || reason.startsWith("AGE_")
                || reason.startsWith("CONTENT_CHECK_REQUIRED") || reason.startsWith("no SABR stream")
                || reason.startsWith("NO_STREAM")) {
            return MessageHelper.YOUTUBE_UNAVAILABLE;
        }
        return MessageHelper.IOEXCEPTION;
    }

    private void applySession(@NonNull HiddenPlayerPool.PlayerSession s) {
        sabrDownloader.setStreamingUrl(s.streamingUrl);
        sabrDownloader.setUstreamerConfig(s.ustreamerConfig);
        if (!TextUtils.isEmpty(s.poToken)) sabrDownloader.setPoToken(s.poToken);
        if (!TextUtils.isEmpty(s.clientVersion)) {
            sabrDownloader.setClientInfo(SabrMessages.CLIENT_MWEB, s.clientVersion);
        }
    }

    private static boolean sameEncode(@NonNull HiddenPlayerPool.PlayerSession a,
                                      @NonNull HiddenPlayerPool.PlayerSession b, int itag) {
        if (a.formats.isEmpty() || b.formats.isEmpty()) return true;
        String[] fa = a.formats.get(itag);
        String[] fb = b.formats.get(itag);
        return fa != null && fb != null && fa[0].equals(fb[0]);
    }

    /** The itag as the session serves it, or null when the session lacks it. */
    @Nullable
    private static SabrMessages.FormatId formatIn(@NonNull HiddenPlayerPool.PlayerSession s, int itag,
                                                  String capturedLastModified, String capturedXtags) {
        if (s.formats.isEmpty()) {
            return new SabrMessages.FormatId(itag, parseLongSafe(capturedLastModified), capturedXtags);
        }
        String[] f = s.formats.get(itag);
        if (f == null) return null;
        return new SabrMessages.FormatId(itag, parseLongSafe(f[0]), f[1]);
    }

    private static long parseLongSafe(String value) {
        if (value == null || value.isEmpty()) return 0;
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}