package com.solarized.firedown.manager;

import android.text.TextUtils;
import android.util.Log;


import com.solarized.firedown.BuildConfig;
import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.data.repository.DownloadDataRepository;
import com.solarized.firedown.data.repository.LiveProgressStore;
import com.solarized.firedown.donation.DonationPrompt;
import com.solarized.firedown.media.MediaEngine;
import com.solarized.firedown.media.StreamEntity;
import com.solarized.firedown.media.MediaInfo;
import com.solarized.firedown.media.MetadataReader;
import com.solarized.firedown.media.MetadataReaders;
import com.solarized.firedown.media.StreamInfo;
import com.solarized.firedown.media.MediaUtils;
import com.solarized.firedown.geckoview.PoTokenGenerator;
import com.solarized.firedown.utils.DataUris;
import com.solarized.firedown.utils.FileUriHelper;
import com.solarized.firedown.utils.GalleryPublisher;
import com.solarized.firedown.utils.MessageHelper;
import com.solarized.firedown.utils.Utils;

import org.apache.commons.io.FilenameUtils;

import java.io.File;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.OkHttpClient;

/**
 * Manages a single download's lifecycle.
 * Implements DownloadCallback to receive updates from the strategy.
 *
 * Thread-safety: the {@link #sealed} flag prevents strategy callbacks (running
 * on the download thread) from overwriting a terminal status set by
 * finishDownloadToExecutor / cancelDownloadTask (running on the engine's handler thread).
 */
public class DownloadTask implements DownloadCallback {

    private static final String TAG = DownloadTask.class.getSimpleName();

    private static final int MAX_FILENAME_RETRIES = 50;

    /** Single shared SecureRandom for ID generation — seeded once, used forever. */
    private static final SecureRandom ID_RANDOM = new SecureRandom();

    private final DownloadDataRepository repository;
    private final DownloadEngine engine;
    private final OkHttpClient okHttpClient;
    private final DownloadEntity entity;

    /** A live RECORDING: only a strategy's onLiveStream(true) says so. Not the
     *  entity's live flag, which onProgress also sets for any download of
     *  unknown length (no Content-Length), whose partial is NOT complete. */
    private volatile boolean liveRecording;

    public boolean isLive() {
        return liveRecording;
    }

    /** Once set, no callback may mutate the entity or write to the repository. */
    private final AtomicBoolean sealed = new AtomicBoolean(false);

    /** Set when onError sends MSG_ERROR — prevents onRunComplete from sending duplicate MSG_FINISH. */
    private final AtomicBoolean terminalMessageSent = new AtomicBoolean(false);

    /** Terminal status that {@link #onProcessing()} temporarily overrode to show
     *  the "Finishing…" state (user-finish seals to FINISHED before its mux);
     *  {@link #onRunComplete()} restores it. {@link Integer#MIN_VALUE} = unset. */
    private int mStatusBeforeFinishing = Integer.MIN_VALUE;

    /** This run is a Retry of an existing row (resume), not a new download:
     *  only then is a file at the row's own path that row's earlier file. */
    private volatile boolean mRestarted;

    /** Duration the strategy already probed from the finished OUTPUT file
     *  ({@link #onFileDurationProbed}); {@code 0} = none. Lets
     *  {@link #refreshMetadataFromFile()} skip re-probing the same file. */
    private long mProbedFileDuration;

    /** Bounds the post-download metadata probe: a local-file probe is normally
     *  sub-second, so a probe still running after this long is wedged (FUSE
     *  stall, odd partial file) and gets its native AVIO interrupt flag set
     *  via {@code reader.stop()} — the same non-blocking unwind a user Stop /
     *  tab-close uses on capture probes ({@code GeckoInspectTask}). */
    private static final long PROBE_WATCHDOG_SECONDS = 30;
    private static final ScheduledExecutorService PROBE_WATCHDOG =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "download-probe-watchdog");
                thread.setDaemon(true);
                return thread;
            });

    private DownloadRunnable runnable;
    private DownloadContext context;

    /** What the bottom bar counts for this download (DownloadProgressGroup):
     *  0..100, or {@link DownloadProgressGroup#UNKNOWN} when no total is
     *  known. Written by the download thread, read by the engine's. */
    private volatile int barProgress;

    /** Longest capture title kept in the row's file_title (the tags' cap). */
    static final int MAX_TITLE_CHARS = com.solarized.firedown.utils.MediaTags.MAX_TITLE_CHARS;

    public DownloadTask(DownloadEngine engine,
                        DownloadDataRepository repository,
                        OkHttpClient okHttpClient,
                        PoTokenGenerator poTokenGenerator) {
        this.engine = engine;
        this.repository = repository;
        this.okHttpClient = okHttpClient;
        this.poTokenGenerator = poTokenGenerator;
        this.entity = new DownloadEntity();
    }

    private final PoTokenGenerator poTokenGenerator;

    // ========================================================================
    // Initialization
    // ========================================================================

    public void initialize(int id, DownloadRequest request, String filePath) {
        synchronized (engine) {
            sealed.set(false);
            terminalMessageSent.set(false);
            resetProgressGate();
            mStatusBeforeFinishing = Integer.MIN_VALUE;
            mProbedFileDuration = 0;
            mRestarted = false;

            // A data: URL is the file itself; the row keeps its header only
            // (DataUris): a megabyte column does not fit a CursorWindow, and a
            // retry has no bytes to re-read anyway (it reports the file gone).
            String rowUrl = DataUris.stripPayload(request.getUrl());
            entity.setId(id);
            entity.setFileType(request.getFileType());
            entity.setFileUrl(rowUrl);
            // A SABR request has one too, but its tracks come from its session.
            entity.setFileAudioUrl(request.hasAudioUrl() && !request.hasSabrData()
                    ? request.getAudioUrl() : null);
            entity.setFileName(FilenameUtils.getName(filePath));
            entity.setFilePath(filePath);
            entity.setFileOriginUrl(!TextUtils.isEmpty(request.getOrigin())
                    ? DataUris.stripPayload(request.getOrigin()) : rowUrl);
            entity.setFileDescription(request.getDescription());
            entity.setFileMimeType(request.getMimeType() != null ? request.getMimeType() : "");

            // Merge the cookie into the persisted header string so a resume /
            // retry re-authenticates (see withCookie for the format trap).
            entity.setFileHeaders(withCookie(request.getHeaders(), request.getCookieHeader()));
            entity.setFileDate(System.currentTimeMillis());
            entity.setFileSize(request.getFileLength());
            entity.setFileProgress(0);
            entity.setFileErrorType(0);
            barProgress = 0;
            entity.setFilelive(false);
            entity.setFileStatus(Download.PROGRESS);
            entity.setFileSafe(request.isSaveToVault());
            entity.setFileDuration(request.getDurationTime());
            entity.setFileDurationFormatted(request.getDurationFormatted());
            entity.setFileLanguage(request.getLanguage());
            entity.setFileResolution(request.getResolution());
            // The full title a page or parser gave (the file name was cut to
            // fit, or the person typed another): none for a server or URL
            // name. Capped: an X long post runs to ~25k chars, and the row
            // rides in every list query and every parcelled entity.
            String title = request.getTitle();
            entity.setFileTitle(TextUtils.isEmpty(title) ? null
                    : FileUriHelper.shortenAtWord(title.trim(), MAX_TITLE_CHARS));

            // The engine chose the directory — the safe folder for a vault
            // download — and claimed this path there; the context hands the
            // same path to the strategy, which writes to it as given.
            context = buildContext(filePath, request.getHeaders(), request.getCookieHeader());

            DownloadStrategy strategy = selectStrategy(request);

            runnable = new DownloadRunnable(
                    request, context, this, strategy,
                    () -> engine.handleState(DownloadTask.this, DownloadEngine.MSG_STARTED),
                    this::onRunComplete
            );

            persist();
        }
    }

    public boolean isFileSafe() {
        return entity.isFileSafe();
    }

    public void resume(DownloadEntity existing) {
        sealed.set(false);
        terminalMessageSent.set(false);
        resetProgressGate();
        mStatusBeforeFinishing = Integer.MIN_VALUE;
        mProbedFileDuration = 0;
        mRestarted = true;
        entity.parseDownload(existing);
        // Said again by the strategy when this run records live: a stream that
        // has since become a VOD must not carry the old run's flag (its next
        // Retry would seal a partial FINISHED).
        entity.setFileRecording(false);
        // The last run's error is not this run's: a recording recovered
        // FINISHED after a later kill kept it, and the sheet read the row as
        // failed.
        entity.setFileErrorType(0);
        barProgress = entity.getFileIsLive() ? DownloadProgressGroup.UNKNOWN
                : clampPercent(entity.getFileProgress());

        // The cookie rides in the persisted header string (withCookie); hand it
        // back on the request too — DeezerStrategy reads request.getCookieHeader()
        // (the session cookie is its re-mint input), not the context's map, so
        // a resume without it failed every Deezer retry as "missing cookie".
        DownloadRequest request = new DownloadRequest.Builder(existing.getFileUrl())
                // What the first run was asked for: the sound of a two-track
                // download, the quality picked, the title its tags carry.
                .audioUrl(existing.getFileAudioUrl())
                .resolution(existing.getFileResolution())
                .title(existing.getFileTitle())
                .name(existing.getFileName())
                .description(existing.getFileDescription())
                .origin(existing.getOriginUrl())
                .mimeType(existing.getFileMimeType())
                .headers(existing.getFileHeaders())
                .cookieHeader(cookieFrom(existing.getFileHeaders()))
                .fileType(existing.getFileType())
                .fileLength(existing.getFileSize())
                // A resumed row already has its name and its file: a server's
                // Content-Disposition or a redirect must not rename the row
                // (the resume path keeps the file where it is).
                .fileNameForced(true)
                .build();

        context = buildContext(existing.getFilePath(), existing.getFileHeaders(), null);
        DownloadStrategy strategy = selectStrategy(request);

        runnable = new DownloadRunnable(
                request, context, this, strategy,
                () -> engine.handleState(DownloadTask.this, DownloadEngine.MSG_STARTED),
                this::onRunComplete
        );

        persist();
    }

    /**
     * Folds a Cookie header into the persisted {@code file_headers} string.
     *
     * <p>That string is {@link Utils#mapToString}'s {@code k=v&k=v} URL-encoded
     * form — {@link DownloadContext} and {@link Utils#stringToMap} split it on
     * {@code &} and {@code =} and URL-decode each half. It used to be appended
     * as {@code "\r\nCookie=" + rawCookie}: on the way back {@code split("=")}
     * then made the LAST pre-cookie header's value {@code "...\r\nCookie"} (a
     * CR/LF in a header value, which OkHttp rejects at request build) and
     * truncated the cookie itself at its first {@code =} ({@code "arl"} for a
     * Deezer session) — so every cookie-gated download lost its cookie on the
     * resume/retry it was persisted for, and could not even build the request.
     * The initial run never noticed: it takes the cookie separately through
     * {@link #buildContext}. Encode through the same map round-trip the reader
     * uses so the two can't disagree again.
     */
    static String withCookie(String headers, String cookie) {
        if (TextUtils.isEmpty(cookie)) {
            return headers;
        }
        Map<String, String> map = Utils.stringToMap(headers);
        map.put("Cookie", cookie);
        return Utils.mapToString(map);
    }

    /** The Cookie header {@link #withCookie} folded in, or null when none. */
    static String cookieFrom(String headers) {
        if (TextUtils.isEmpty(headers)) {
            return null;
        }
        String cookie = Utils.stringToMap(headers).get("Cookie");
        return TextUtils.isEmpty(cookie) ? null : cookie;
    }

    /** Central DownloadContext factory — keeps the OkHttpClient wiring in one place. */
    private DownloadContext buildContext(String path, String headers, String cookie) {
        return new DownloadContext(okHttpClient, engine.getContext(), path, headers, cookie, poTokenGenerator);
    }

    /** Called from DownloadRunnable.finally — runs on the download thread. */
    private void onRunComplete() {
        Log.d(TAG, "onRunComplete: id=" + entity.getId()
                + " status=" + entity.getFileStatus());
        DownloadContext ctx = context;
        if (ctx == null) {
            // Recycled before this thread got going (a queued download deleted
            // or finished at the instant the pool dequeued it): the terminal
            // write already happened on the engine thread — the batch delete,
            // or the queued-finish updateRepository. Writing the entity here
            // would RESURRECT a deleted row as a ghost ERROR entry.
            Log.d(TAG, "onRunComplete: id=" + entity.getId() + " recycled before run, no write");
            repository.liveProgress().remove(entity.getId());
        } else if (ctx.isDeleted()) {
            // Nothing: the ENGINE deletes the row and file when it recycles
            // this task (DownloadEngine.recycleTask, reached through the
            // MSG_FINISH sent below) and releases the path once that has
            // landed. Deleting here as well was a second, by-path file delete
            // that could take a successor download's file.
            Log.d(TAG, "onRunComplete: id=" + entity.getId() + " deleted, engine owns the delete");
            repository.liveProgress().remove(entity.getId());
        } else {
            // Restore a terminal status that onProcessing temporarily overrode
            // to PROGRESS for the transient "Finishing…" display (user-finish
            // seals to FINISHED before its partial-data mux runs).
            if (mStatusBeforeFinishing != Integer.MIN_VALUE) {
                entity.setFileStatus(mStatusBeforeFinishing);
                mStatusBeforeFinishing = Integer.MIN_VALUE;
            }
            // Always write — entity has the correct status (FINISHED from
            // sealWithStatus, or ERROR from onError). For SABR/FFmpeg finish,
            // onFileSizeKnown already updated the size before we get here.
            //
            // FINISHED requires a file. A user Finish that lands while the
            // thread is still in the HTTP connect stops it before the
            // strategy ever opened the output, and a FINISHED row pointing at
            // nothing is the row the missing-file sweep later flips to
            // ERROR/FILE_NOT_FOUND — worse, it frees its path for a successor
            // and reads as "done" meanwhile (DownloadEngineStressTest,
            // on-device: FINISHED row without a file, user-finished, path
            // later shared with a deleted row). Say it now; the row stays
            // retryable.
            if (entity.getFileStatus() == Download.FINISHED && !finishedFileExists()) {
                Log.w(TAG, "onRunComplete: id=" + entity.getId() + " FINISHED with no file → FILE_NOT_FOUND");
                entity.setFileStatus(Download.ERROR);
                entity.setFileErrorType(MessageHelper.FILE_NOT_FOUND);
            }
            if (entity.getFileStatus() == Download.FINISHED) {
                // A user-finished row otherwise keeps PROCESSING_PROGRESS (101)
                // forever: the stopped path never reports 100%, and the restore
                // above only fixes the STATUS. Normalize so a FINISHED row never
                // carries the transient "Finishing…" progress sentinel into the DB.
                if (entity.getFileProgress() == Download.PROCESSING_PROGRESS) {
                    entity.setFileProgress(100);
                }
                refreshMetadataFromFile();
                // The one place every finished download passes — a strategy's
                // own end, a user Finish, a data: URL written in one go — and
                // the file is on disk by now, so this is where the gallery
                // learns of it. It hung off onFinished(), which nothing ever
                // called: the switch did nothing for any download.
                publishToGalleryIfEnabled();
                if (!entity.isFileSafe()) {
                    DonationPrompt.noteDownloadFinished(engine.getContext());
                }
            } else if (entity.getFileStatus() == Download.ERROR && !entity.isFileSafe()) {
                DonationPrompt.noteDownloadFailed(engine.getContext());
            }
            // The live entry outlives this terminal row (LiveProgressStore.
            // removeLater): a reader still holding the PROGRESS row would
            // otherwise show its older stored percentage.
            int uid = entity.getId();
            progressGate.noteWrite();
            repository.add(entity, () -> repository.liveProgress().removeLater(uid));
        }
        Log.d(TAG, "onRunComplete: id=" + entity.getId() + " final write queued");
        if (!terminalMessageSent.getAndSet(true)) {
            engine.handleState(this, DownloadEngine.MSG_FINISH);
        }
    }

    // ========================================================================
    // Strategy selection
    // ========================================================================

    private DownloadStrategy selectStrategy(DownloadRequest request) {
        // SABR download: YouTube adaptive via SABR protocol (segments + mux)
        // Takes priority when SABR data is available on the request
        if (request.hasSabrData()) {
            return new SabrStrategy();
        }

        // Separate video + audio URLs: merged in Java (debug builds), else by FFmpeg
        if (request.hasAudioUrl()) {
            return MediaEngine.JAVA ? new JavaMergeStrategy() : new FFmpegMergeStrategy();
        }

        UrlType type = UrlType.getType(request.getFileType());

        // Mega.nz: resolve the temp download URL via Mega's API, then stream it
        // through AES-CTR decryption (the captured URL serves ciphertext).
        if (type == UrlType.MEGA) {
            return new MegaStrategy();
        }

        // Deezer: re-mint tokens from the session cookie, resolve the encrypted
        // CDN URL, then stream it through Blowfish-stripe decryption.
        if (type == UrlType.DEEZER) {
            return new DeezerStrategy();
        }

        // HLS, DASH, TS manifests. The experimental Java HLS path takes the
        // VOD HLS it can read and hands everything else to FFmpeg.
        if (type.usesFFmpeg()) {
            return MediaEngine.JAVA ? new JavaHlsStrategy() : new FFmpegMuxStrategy();
        }

        // GeckoView WebResponse body stream
        if (type == UrlType.GECKO) {
            return new GeckoStreamStrategy();
        }

        // YouTube timed text → SRT conversion
        if (type == UrlType.TIMEDTEXT) {
            return new TimedTextStrategy();
        }

        // An HLS subtitle playlist: its pieces joined into one .vtt
        if (type == UrlType.HLS_SUBTITLE) {
            return new HlsSubtitleStrategy();
        }

        // Default: direct HTTP byte copy with resume
        return new HttpDownloadStrategy();
    }

    /** The file a FINISHED row would point at exists and holds at least one byte. */
    private boolean finishedFileExists() {
        String path = entity.getFilePath();
        if (path == null) return false;
        File f = new File(path);
        return f.exists() && f.length() > 0;
    }

    // ========================================================================
    // DownloadCallback implementation
    // ========================================================================

    @Override
    public void onProgress(int percent, long downloaded, long total) {
        // THE one cadence owner of a download's progress. Strategies report
        // RAW (native at most every 50 ms — transport, and its stall detection
        // counts those ticks; Java loops per read buffer): everything below
        // the gate runs at most once per ProgressThrottle.INTERVAL_MS. The
        // gate's clock is monotonic (the strategies' old wall-clock copies
        // froze progress after a backward clock jump).
        if (sealed.get()) return;
        // 0..100 always: 101 is the "Finishing…" sentinel (ProgressGate.sanePercent).
        percent = ProgressGate.sanePercent(percent);
        // Before the gate: a state write in between carries the latest value.
        entity.setFileProgress(percent);
        // The whole cadence policy (ProgressGate: pacing, the first report,
        // the first 100 %, the live flip — no total, covers HLS live streams
        // where ICY headers aren't present but C reports AV_NOPTS_VALUE —
        // and the checkpoint) is one pure, unit-tested decision.
        ProgressGate.Decision decision = progressGate.onReport(percent, total, entity.getFileIsLive());
        if (decision == ProgressGate.Decision.DROP) return;
        if (decision == ProgressGate.Decision.PUBLISH_AND_MARK_LIVE) entity.setFilelive(true);
        setBarProgress(entity.getFileIsLive() ? DownloadProgressGroup.UNKNOWN : clampPercent(percent));
        // Update file size from disk so the UI can show current size during download.
        // For FFmpeg strategies, 'downloaded' is a timestamp not bytes, so use file length.
        String filePath = entity.getFilePath();
        if (filePath != null) {
            long fileLen = new File(filePath).length();
            if (fileLen > 0) {
                entity.setFileSize(fileLen);
            }
        }
        // A tick is NOT a row write (LiveProgressStore): the list reads it from
        // memory. The row is written when the live flag flips (a state) and as
        // a checkpoint on a long quiet stretch; every state write below also
        // carries the latest progress (repository.add snapshots the entity).
        repository.liveProgress().put(entity.getId(), new LiveProgressStore.Live(
                entity.getFileProgress(), entity.getFileSize(), entity.getFileIsLive()));
        if (decision == ProgressGate.Decision.PUBLISH_AND_MARK_LIVE) {
            // A state, but written as COLUMNS like the checkpoint (defence in
            // depth): the progress path is not synchronised with a seal, and a
            // whole-row snapshot from here could land after a user Finish /
            // timeout seal (transient — the terminal write corrects it). A
            // column update of a row still downloading cannot change a status
            // or re-create a row. onProgress never writes a whole row.
            repository.markLive(entity.getId(), entity.getFileProgress(), entity.getFileSize());
        } else if (decision == ProgressGate.Decision.PUBLISH_AND_CHECKPOINT) {
            // The checkpoint: progress and size only, and only while the row
            // is still downloading (defence in depth — see the live flip).
            repository.checkpointProgress(entity.getId(), entity.getFileProgress(), entity.getFileSize());
        }
    }

    /** The cadence policy of {@link #onProgress} (see ProgressGate). */
    private final ProgressGate progressGate = new ProgressGate();

    /** A run starts fresh (ProgressGate.reset). */
    private void resetProgressGate() {
        progressGate.reset();
    }

    /** Every row write of this task: a snapshot of the entity, queued on the
     *  repository's disk executor. */
    private void persist() {
        progressGate.noteWrite();
        repository.add(entity);
    }

    @Override
    public void onProcessing() {
        // Honoured even when sealed (unlike onProgress): a user-finished
        // download is sealed to FINISHED before its partial-data mux, but we
        // still want a transient "Finishing…" row while the mux runs. The
        // sealed terminal status is saved so onRunComplete can restore it once
        // the mux is done. Render state = PROGRESS + PROCESSING_PROGRESS, which
        // the adapter shows as an indeterminate "Finishing…".
        if (entity.getFileStatus() != Download.PROGRESS) {
            mStatusBeforeFinishing = entity.getFileStatus();
        }
        entity.setFileStatus(Download.PROGRESS);
        entity.setFileProgress(Download.PROCESSING_PROGRESS);
        persist();
        // The bytes are all here; the mux is the last step.
        setBarProgress(100);
    }

    @Override
    public synchronized void onStatusChanged(int status) {
        if (sealed.get()) return;
        entity.setFileStatus(status);
        persist();
    }

    @Override
    public synchronized void onError(int errorType) {
        if (sealed.get()) return;
        sealed.set(true);
        terminalMessageSent.set(true);
        entity.setFileStatus(Download.ERROR);
        entity.setFileErrorType(errorType);
        persist();
        engine.handleState(this, DownloadEngine.MSG_ERROR);
    }

    @Override
    public void onNameResolved(String name) {
        if (sealed.get()) return;
        entity.setFileName(name);
    }

    @Override
    public void onMimeResolved(String mimeType) {
        if (sealed.get()) return;
        entity.setFileMimeType(mimeType);
    }

    @Override
    public void onTypeResolved(int fileType) {
        if (sealed.get()) return;
        entity.setFileType(fileType);
    }

    @Override
    public void onFileSizeKnown(long size) {
        // Allow through even when sealed — file size and accumulated
        // metadata (img path) need to be persisted for thumbnail generation
        // after user-initiated stop.
        entity.setFileSize(size);
        persist();
    }

    @Override
    public String onFilePathResolved(String path) {
        if (sealed.get())
            return path;

        int selfId = entity.getId();
        File newFile = new File(path);
        synchronized (engine.mQueuedFileTasks) {
            engine.mQueuedFileTasks.remove(entity.getFilePath());
            // A Retry whose strategy starts over (it does not resume) asking
            // for the row's OWN path over the row's own earlier file: that
            // file is what this run replaces. Kept, it was left on disk with
            // no row when the run took the next free name (a Restart of a
            // recording killed before its first index). Only on a Retry (a
            // new download's file there is someone else's), when nobody
            // else holds the path, and never a live row's file that holds
            // media (a recording from before file_recording, which the
            // engine's seal does not see: it keeps the next free name).
            if (mRestarted && path.equals(entity.getFilePath()) && newFile.exists()
                    && !engine.mQueuedFileTasks.contains(path)
                    && !(entity.getFileIsLive() && RecordingFiles.holdsMedia(path))) {
                DownloadEntity owner = repository.findByFilePath(path);
                if (owner == null || owner.getId() == selfId) {
                    if (!newFile.delete() && BuildConfig.DEBUG) {
                        Log.w(TAG, "onFilePathResolved: could not delete the earlier file");
                    }
                }
            }
            int retries = 0;
            while (engine.filePathInTasks(path, selfId) || !Utils.isFileWriteable(newFile)) {
                if (++retries > MAX_FILENAME_RETRIES) {
                    String dir = newFile.getParent();
                    String ext = FilenameUtils.getExtension(path);
                    path = dir + File.separator + "download_" + System.currentTimeMillis()
                            + (ext.isEmpty() ? "" : "." + ext);
                    break;
                }
                path = UrlParser.parseFilePath(path);
                newFile = new File(path);
            }
            engine.mQueuedFileTasks.add(path);
        }
        entity.setFileName(FilenameUtils.getName(path));
        entity.setFilePath(path);
        entity.setFileImg(path);
        persist();
        return path;
    }

    @Override
    public void onImgResolved(String imgPath) {
        // Allow through even when sealed — thumbnail path is non-destructive
        // metadata needed for Glide to generate thumbnails after user-initiated stop.
        entity.setFileImg(imgPath);
    }

    @Override
    public void onLiveStream(boolean isLive) {
        liveRecording = isLive;
        if (sealed.get()) return;
        entity.setFilelive(isLive);
        // Persisted apart from file_live, which also marks a download of
        // unknown length: a Retry never writes over a recording.
        entity.setFileRecording(isLive);
        persist();
        setBarProgress(isLive ? DownloadProgressGroup.UNKNOWN : clampPercent(entity.getFileProgress()));
    }

    /** This download's share of the bottom bar's line; see {@link #barProgress}. */
    public int getBarProgress() {
        return barProgress;
    }

    private void setBarProgress(int value) {
        if (barProgress == value) {
            return;
        }
        barProgress = value;
        engine.onTaskProgress();
    }

    private static int clampPercent(int percent) {
        if (percent == Download.PROCESSING_PROGRESS) {
            return 100;
        }
        return Math.max(0, Math.min(100, percent));
    }

    @Override
    public void onDescriptionResolved(String description) {
        if (sealed.get()) return;
        entity.setFileDescription(description);
    }

    @Override
    public void onDurationResolved(long duration, String formatted) {
        if (sealed.get()) return;
        entity.setFileDuration(duration);
        entity.setFileDurationFormatted(formatted);
    }

    @Override
    public void onFileDurationProbed(long duration) {
        // Allow through even when sealed — this is ground truth read from the
        // finished file itself, and the user-finish path is sealed when the
        // strategy reports it. Only stored; refreshMetadataFromFile applies it.
        mProbedFileDuration = duration;
    }

    @Override
    public void onFinished() {
        // No strategy calls this: each ends with onStatusChanged(FINISHED), and
        // a user Finish seals the task. Anything that must run when a download
        // is DONE belongs in onRunComplete, which every ending reaches.
        if (sealed.get()) return;
        persist();
    }

    /**
     * Re-read metadata from the finished file on disk: <b>duration</b> for
     * audio/video (always), <b>resolution</b> for images (only when missing).
     *
     * <p><b>Duration is re-probed unconditionally and the probe result wins
     * over the capture-time value.</b> The stored duration comes from the
     * parser/capture probe and describes the <i>full</i> media — but the user
     * can hit Finish mid-download ({@code finishDownloadToExecutor} seals the
     * entity FINISHED and stops the runnable), leaving a file that is cut in
     * half while the entity still claims the full length. The local file is
     * the only ground truth, so probe it once here (cheap, no network, no
     * single-use keys — unlike a capture-time probe). When the probe can't
     * read a duration at all (e.g. a progressive MP4 truncated before its
     * moov atom), the capture-time value is unverified and almost certainly
     * wrong, so it's <i>cleared</i> rather than left to lie.
     *
     * <p>Resolution stays backfill-only: it covers an image saved straight
     * from the browser long-press menu ("save image", a bare
     * {@link DownloadRequest} that never went through the parser/
     * {@code VariantProcessor}), and an image can't be "shorter" than
     * captured — a truncated one just fails to decode. Reuses the reader's
     * stream formatter ("WxH", SVG-aware), matching what the parser path
     * emits.
     */
    private void refreshMetadataFromFile() {
        String mime = entity.getFileMimeType();
        boolean isAv = FileUriHelper.isAudio(mime) || FileUriHelper.isVideo(mime);
        boolean isImage = FileUriHelper.isImage(mime) || FileUriHelper.isSVG(mime);

        boolean needResolution = isImage && TextUtils.isEmpty(entity.getFileResolution());
        if (!isAv && !needResolution) {
            return;
        }

        String path = entity.getFilePath();
        if (TextUtils.isEmpty(path)) {
            return;
        }

        // The strategy may have ALREADY probed the finished file (SABR's
        // inline-mux validation) and handed the duration over — don't open
        // the same file a second time seconds later. Besides the waste, the
        // duplicate probe is where a user-finished SABR download was observed
        // wedging forever (row stuck on "Finishing…" with the final DB write
        // never reached).
        if (isAv && !needResolution && mProbedFileDuration > 0) {
            Log.d(TAG, "refreshMetadataFromFile: using strategy-probed duration "
                    + mProbedFileDuration);
            entity.setFileDuration(mProbedFileDuration);
            entity.setFileDurationFormatted(MediaUtils.getFileDuration(mProbedFileDuration));
            return;
        }

        Log.d(TAG, "refreshMetadataFromFile: probing " + path);
        long duration = 0;
        MetadataReader reader = MetadataReaders.create("refresh");
        // Watchdog: a local-file probe is normally sub-second; if it wedges
        // (FUSE stall, odd partial file) nothing else would ever unblock the
        // download thread — the row would sit on "Finishing…" forever and the
        // final FINISHED write would never land. After the deadline the
        // watchdog sets the reader's native AVIO interrupt flag (stop() is
        // non-blocking) so the probe unwinds; the fallback below (keep/clear
        // the stored duration) is correct output for an aborted probe. The
        // lock orders watchdog-stop before release so a late watchdog can
        // never stop() a freed reader (the GeckoInspectTask rule).
        final Object readerLock = new Object();
        final boolean[] readerReleased = {false};
        ScheduledFuture<?> watchdog = PROBE_WATCHDOG.schedule(() -> {
            synchronized (readerLock) {
                if (!readerReleased[0]) {
                    Log.w(TAG, "refreshMetadataFromFile: probe exceeded "
                            + PROBE_WATCHDOG_SECONDS + "s, interrupting: " + path);
                    reader.stop();
                }
            }
        }, PROBE_WATCHDOG_SECONDS, TimeUnit.SECONDS);
        try {
            MediaInfo meta = reader.getStreamInfo(path, null, false);
            if (meta != null) {
                duration = meta.getDuration();
                if (needResolution) {
                    String resolution = readVideoStreamInfo(reader);
                    if (!TextUtils.isEmpty(resolution)) {
                        entity.setFileResolution(resolution);
                    }
                }
            }
        } catch (Exception e) {
            // best-effort — duration stays 0 and is cleared below for A/V
        } finally {
            watchdog.cancel(false);
            synchronized (readerLock) {
                readerReleased[0] = true;
                reader.stop();
                reader.release();
            }
        }
        Log.d(TAG, "refreshMetadataFromFile: probe done, duration=" + duration);

        if (isAv) {
            if (duration > 0) {
                entity.setFileDuration(duration);
                entity.setFileDurationFormatted(MediaUtils.getFileDuration(duration));
            } else {
                // Unreadable file — don't keep a capture-time duration the
                // bytes on disk can't back up.
                entity.setFileDuration(0);
                entity.setFileDurationFormatted(null);
            }
        }
    }

    /**
     * Pull the formatted resolution ("WxH" for images) of the first video
     * stream from a reader whose {@code getStreamInfo} has already run. Reuses
     * {@link MetadataReader#getStreams()} so the image-vs-video and
     * SVG-encoded-size formatting stays in one place.
     */
    private static String readVideoStreamInfo(MetadataReader reader) {
        ArrayList<StreamEntity> streams = reader.getStreams();
        if (streams == null) {
            return null;
        }
        for (StreamEntity stream : streams) {
            if (stream == null) {
                continue;
            }
            if (stream.getCodecType() == StreamInfo.CodecType.VIDEO.getValue()
                    && !TextUtils.isEmpty(stream.getInfo())) {
                return stream.getInfo();
            }
        }
        return null;
    }

    /**
     * Surfaces the finished file to the system gallery when the user has
     * opted in via "Add to Media Gallery" (the switch is read in the
     * publisher). Skipped for vault / incognito downloads — the whole point
     * of those is that they stay out of every other app's index.
     */
    private void publishToGalleryIfEnabled() {
        if (entity.isFileSafe()) return;
        GalleryPublisher.publishIfEnabled(engine.getContext(), entity.getFilePath(), entity.getFileMimeType());
    }

    // ========================================================================
    // Task lifecycle — called by DownloadEngine on its handler thread
    // ========================================================================

    public DownloadRunnable getRunnable() {
        return runnable;
    }

    public int getFileId() {
        return entity.getId();
    }

    public String getName() {
        return entity.getFileName();
    }

    public String getFilePath() {
        return entity.getFilePath();
    }

    public int getFileStatus() {
        return entity.getFileStatus();
    }

    /**
     * Sets status AND seals the task so no strategy callback can overwrite it.
     * Called by finishDownloadToExecutor when the user explicitly stops a download.
     */
    public synchronized void sealWithStatus(int status) {
        sealed.set(true);
        entity.setFileStatus(status);
    }

    /**
     * QUEUED → PROGRESS when the thread starts (the engine's MSG_STARTED),
     * unless already sealed. Synchronized with the seal paths (onError,
     * sealWithStatus, sealWithError) because they race by construction: the
     * download thread's first breath sends MSG_STARTED, and a strategy that
     * fails at once (an immediate 404) calls onError a moment later — the
     * engine thread used to read QUEUED, lose the race, then set PROGRESS
     * over the fresh ERROR seal and write it LAST: a PROGRESS row that
     * never moved again. Found by scripts/engine-harness stress.
     *
     * @return true if the transition happened (and was written).
     */
    public synchronized boolean markRunningIfQueued() {
        if (sealed.get() || entity.getFileStatus() != Download.QUEUED) {
            return false;
        }
        entity.setFileStatus(Download.PROGRESS);
        persist();
        return true;
    }

    /**
     * Seals the task as {@link Download#ERROR} carrying an error code, for a
     * stop the download itself did not cause — today the Android 15 dataSync
     * foreground-service timeout ({@code RunnableManager.onTimeout}).
     *
     * <p>ERROR, never FINISHED: the bytes on disk are a partial file, so the
     * row has to read as retryable (the restart path resumes from what is
     * already there). Sealing here — rather than routing through
     * {@link #onError(int)} — is deliberate: the service is being torn down,
     * so there is nothing left to deliver a MSG_ERROR to.
     */
    public synchronized void sealWithError(int errorType) {
        sealed.set(true);
        entity.setFileStatus(Download.ERROR);
        entity.setFileErrorType(errorType);
    }

    /** @return true once a terminal status has been sealed onto this task. */
    public boolean isSealed() {
        return sealed.get();
    }

    public void setFileStatus(int status) {
        entity.setFileStatus(status);
    }

    public Thread getCurrentThread() {
        return context != null ? context.getCurrentThread() : null;
    }

    public void deleteRepository() {
        repository.deleteDownload(entity);
    }

    /** Row + file delete with a completion callback (runs on the disk executor). */
    public void deleteRepository(Runnable onComplete) {
        repository.deleteDownload(entity, onComplete);
    }

    public void updateRepository() {
        persist();
    }

    public void recycle() {
        sealed.set(true);
        // Do NOT reset terminalMessageSent here — the download thread may still
        // be winding down and onRunComplete needs to see it as true to skip the
        // duplicate MSG_FINISH. It gets reset in initialize()/resume() when the
        // task is reused for a new download.
        terminalMessageSent.set(true);
        if (runnable != null) {
            runnable.stop();
        }
        runnable = null;
        context = null;
    }

    /**
     * Generate a random 32-bit id.
     *
     * <p>Previously used {@code new Random()} seeded per call, which both wasted
     * entropy and returned the same value when called twice in the same
     * millisecond on some platforms. A single shared {@link SecureRandom} is
     * seeded once at class load and gives uniformly-distributed ids.
     */
    public static int generateId() {
        return ID_RANDOM.nextInt();
    }
}