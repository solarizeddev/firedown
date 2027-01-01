package com.solarized.firedown.manager;

import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.Nullable;

import com.solarized.firedown.BuildConfig;
import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.di.NetworkModule;
import com.solarized.firedown.hls.HlsDownloader;
import com.solarized.firedown.hls.DashLive;
import com.solarized.firedown.hls.DashLoader;
import com.solarized.firedown.hls.DashManifest;
import com.solarized.firedown.hls.DashResolver;
import com.solarized.firedown.hls.HlsMasterResolver;
import com.solarized.firedown.hls.HlsMediaPlaylist;
import com.solarized.firedown.hls.HlsUnsupportedException;
import com.solarized.firedown.hls.MediaFileKind;
import com.solarized.firedown.utils.BrowserHeaders;
import com.solarized.firedown.utils.FileUriHelper;
import com.solarized.firedown.utils.MediaTags;
import com.solarized.firedown.utils.MessageHelper;
import com.solarized.firedown.utils.WebUtils;

import org.apache.commons.io.FilenameUtils;

import java.io.File;
import java.io.IOException;
import java.util.Locale;

import okhttp3.HttpUrl;

/**
 * EXPERIMENTAL: an HLS download with no FFmpeg (see {@link HlsDownloader}).
 *
 * <p>Every HLS stream is downloaded here: a master (resolved in Java), a
 * media playlist of MPEG-TS, fragmented-MP4 or packed audio segments, clear,
 * AES-128, SAMPLE-AES or Common Encryption with the playlist's key, a live one
 * recorded from its edge ({@link HlsDownloader#record}) after a stitched
 * preroll is waited out ({@link PrerollWait}). A URL that serves no playlist
 * is routed by its first bytes ({@link MediaFileKind}): a single MPEG-TS or
 * fragmented MP4 file is remuxed here like a one-segment playlist, any other
 * media file is saved as served ({@link HttpDownloadStrategy}), and only a
 * DASH manifest goes to {@link FFmpegMuxStrategy}. An HLS stream nothing here
 * reads (DRM, an unknown codec) is an error, since FFmpeg could not read it
 * either.
 *
 * <p>Off in release builds ({@link #ENABLED}).
 */
public class JavaHlsStrategy implements DownloadStrategy {

    private static final String TAG = "JavaHls";
    private static final long PROGRESS_EVERY_MS = 500;

    /** Debug builds only while the experiment runs. */
    public static volatile boolean ENABLED = BuildConfig.DEBUG;

    private volatile boolean stopped;
    private volatile HlsDownloader downloader;
    private volatile DownloadStrategy fallback;
    private long lastProgress;

    @Override
    public void execute(DownloadRequest request, DownloadContext context, DownloadCallback callback)
            throws IOException {
        String requestUrl = WebUtils.deParameterize(request.getUrl());
        if (TextUtils.isEmpty(requestUrl)) {
            callback.onError(MessageHelper.IOEXCEPTION);
            return;
        }
        HlsDownloader d = new HlsDownloader(context.getOkHttpClient(), context.getHeaders());
        d.setPageKeys(request.getPageClearKeys());
        if (context.getContext() != null) {
            // The MP4 writer's sample index: scratch, never beside a public download.
            d.setScratchDir(context.getContext().getCacheDir());
        }
        d.setRecordLive(true);
        downloader = d;

        HlsMediaPlaylist playlist;
        String mediaUrl = requestUrl;
        // An audio capture, not a playlist mime (audio/mpegurl names HLS itself).
        String captured = request.getMimeType();
        boolean audioOnly = FileUriHelper.isAudio(captured) && !FileUriHelper.isFFmpeg(captured)
                && !captured.toLowerCase(Locale.ROOT).contains("mpegurl");
        try {
            playlist = d.load(requestUrl);
        } catch (HlsDownloader.MasterPlaylistException e) {
            // A master (the generic catcher's capture): the variant the user
            // picked, by its frame size, never FFmpeg's stream numbers.
            HlsMasterResolver.Choice choice;
            try {
                choice = HlsMasterResolver.resolve(d.lastPlaylistText(), d.lastPlaylistUrl(),
                        request.getResolution(), Locale.getDefault().getLanguage());
            } catch (HlsUnsupportedException m) {
                refuse("master: ", m, request, context, callback);
                return;
            }
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "master: " + choice.why + " -> " + choice.videoUrl
                        + (choice.audioUrl != null ? " + " + choice.audioUrl : ""));
            }
            d.setImportedVariables(choice.variables);
            if (choice.audioUrl != null) {
                // Its audio is a playlist of its own: the HLS pair path.
                DownloadRequest pair = request.toBuilder().url(choice.videoUrl)
                        .audioUrl(choice.audioUrl).build();
                JavaMergeStrategy m = new JavaMergeStrategy();
                fallback = m;
                if (stopped || context.isInterrupted()) {
                    return;
                }
                m.executeHlsPair(pair, choice.videoUrl, choice.audioUrl, choice.variables, context, callback);
                return;
            }
            mediaUrl = choice.videoUrl;
            audioOnly |= choice.audioOnly;
            try {
                playlist = d.load(mediaUrl);
            } catch (HlsUnsupportedException m) {
                refuse("variant playlist: ", m, request, context, callback);
                return;
            } catch (IOException m) {
                playlistFailed("variant playlist: ", m, context, callback);
                return;
            }
        } catch (HlsUnsupportedException e) {
            refuse("playlist: ", e, request, context, callback);
            return;
        } catch (IOException e) {
            playlistFailed("playlist: ", e, context, callback);
            return;
        }
        // The media playlist recorded and reloaded (a master's resolved variant).
        downloadLoaded(d, playlist, mediaUrl, audioOnly, null, false, request, context, callback);
    }

    /**
     * A loaded media playlist, or one built from a DASH manifest: downloaded,
     * or recorded when live (reloaded from {@code url}, or from
     * {@code playlists}, a live DASH manifest, on its audio lane when
     * {@code audioLane}).
     */
    private void downloadLoaded(HlsDownloader d, HlsMediaPlaylist playlist, final String url, boolean audioOnly,
                                @Nullable HlsDownloader.LivePlaylists playlists, boolean audioLane,
                                DownloadRequest request, DownloadContext context, DownloadCallback callback)
            throws IOException {

        boolean live = !playlist.isFinished();
        if (live) {
            // First: DownloadTask.isLive decides how the timeout seals the row.
            callback.onLiveStream(true);
            String text = playlists == null ? d.lastPlaylistText() : null;
            if (text != null) {
                PrerollWait.Result waited = PrerollWait.await(text, () -> d.fetchText(url),
                        FFmpegMuxStrategy.WALL, () -> stopped || context.isInterrupted());
                if (BuildConfig.DEBUG && waited.outcome != PrerollWait.Outcome.NO_AD) {
                    Log.d(TAG, "preroll: " + waited);
                }
                if (waited.outcome == PrerollWait.Outcome.CLEARED
                        || waited.outcome == PrerollWait.Outcome.TIMED_OUT) {
                    try {
                        playlist = d.load(url);
                    } catch (HlsUnsupportedException | IOException e) {
                        // The first copy: the recording's reloads catch up.
                        if (BuildConfig.DEBUG) {
                            Log.d(TAG, "reload after preroll: " + e.getMessage());
                        }
                    }
                }
            }
            if (stopped || context.isInterrupted()) {
                return;
            }
        }

        // Sound only: an .m4a, as FFmpeg names an audio capture's file. Known
        // before a byte from the capture's mime, the master's CODECS, or a
        // playlist of packed audio segments.
        audioOnly |= packedAudioPlaylist(playlist);
        String mime = audioOnly ? FileUriHelper.MIMETYPE_AUDIO_MP4 : FileUriHelper.MIMETYPE_MP4;
        callback.onMimeResolved(mime);
        if (TextUtils.isEmpty(request.getDescription())) {
            callback.onDescriptionResolved(WebUtils.getTitle(request.getOrigin()));
        }
        File file = context.getOutputFile();
        file = new File(file.getParent(), FilenameUtils.getBaseName(file.getName()) + (audioOnly ? ".m4a" : ".mp4"));
        file = new File(callback.onFilePathResolved(file.getAbsolutePath()));
        // The capture's title and author as the file's tags (MediaTags), as
        // the FFmpeg strategies write them.
        d.setTags(MediaTags.of(request.getTitle(), request.getDescription(), file.getAbsolutePath()));
        // Sound only: the capture's picture as its cover art (the Downloads list
        // shows an audio file's embedded picture only). Taken now: a capture
        // frame is in memory only.
        if (audioOnly) {
            d.setCover(CoverArt.load(request.getCoverUrl(), request.getOrigin(), context.getOkHttpClient()));
        }
        // The caption chosen with the video, inside the MP4 too (DownloadRequest.withMuxedCaption).
        d.setSubtitle(request.getSubtitleUrl(), request.getSubtitleLanguage());
        if (stopped || context.isInterrupted()) {
            return;
        }

        final File out = file;
        final HlsMediaPlaylist loaded = playlist;
        transfer(d, out, live, false, -1, listener -> {
            if (!live) {
                return d.download(loaded, out, listener);
            }
            if (playlists != null) {
                return d.recordLive(playlists, audioLane ? null : loaded, audioLane ? loaded : null, out, listener);
            }
            return d.record(url, loaded, out, listener);
        }, request, context, callback);
    }

    /**
     * The URL serves no playlist: routed by its first bytes
     * ({@link MediaFileKind}). TS and fragmented MP4 are remuxed here, a DASH
     * manifest goes to FFmpeg, an error page is an error, and any other media
     * file is saved as served, under its own container's name.
     */
    private void mediaFile(HlsDownloader.NotPlaylistException e, DownloadRequest request,
                           DownloadContext context, DownloadCallback callback) throws IOException {
        MediaFileKind kind = MediaFileKind.of(e.head);
        boolean icy = isIcy(e);
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "not a playlist: " + kind + (icy ? " (ICY)" : "") + " length=" + e.contentLength
                    + " url=" + e.url);
        }
        if (userStopped(context) || context.isInterrupted()) {
            return;
        }
        if (kind.route == MediaFileKind.Route.DASH) {
            dash(e.askedUrl, request, context, callback);
            return;
        }
        if (kind.route == MediaFileKind.Route.NOT_MEDIA) {
            callback.onError(MessageHelper.STREAM_UNSUPPORTED);
            return;
        }
        if (icy || kind.route == MediaFileKind.Route.RAW) {
            // An internet radio stream (ICY) is raw too: HttpDownloadStrategy
            // records it as live.
            // The request's own URL, unless the file is a master's variant.
            HttpUrl own = HttpUrl.parse(WebUtils.deParameterize(request.getUrl()));
            DownloadRequest file = own != null && e.askedUrl.equals(own.toString())
                    ? request : request.toBuilder().url(e.askedUrl).build();
            raw(file, kind.rawMime(e.headers.get("Content-Type"), request.getMimeType()), context, callback);
            return;
        }
        remuxFile(e, request, context, callback);
    }

    /** One MPEG-TS or fragmented MP4 file, remuxed to MP4 (an .m4a for an audio capture). */
    private void remuxFile(HlsDownloader.NotPlaylistException e, DownloadRequest request,
                           DownloadContext context, DownloadCallback callback) throws IOException {
        HlsDownloader d = downloader;
        if (d == null) {
            return;
        }
        resolveNames(e, request, callback);
        String captured = request.getMimeType();
        boolean audioOnly = FileUriHelper.isAudio(captured) && !FileUriHelper.isFFmpeg(captured)
                && !captured.toLowerCase(Locale.ROOT).contains("mpegurl");
        callback.onMimeResolved(audioOnly ? FileUriHelper.MIMETYPE_AUDIO_MP4 : FileUriHelper.MIMETYPE_MP4);
        if (TextUtils.isEmpty(request.getDescription())) {
            callback.onDescriptionResolved(WebUtils.getTitle(request.getOrigin()));
        }
        File file = context.getOutputFile();
        file = new File(file.getParent(), FilenameUtils.getBaseName(file.getName()) + (audioOnly ? ".m4a" : ".mp4"));
        final File out = new File(callback.onFilePathResolved(file.getAbsolutePath()));
        d.setTags(MediaTags.of(request.getTitle(), request.getDescription(), out.getAbsolutePath()));
        if (audioOnly) {
            d.setCover(CoverArt.load(request.getCoverUrl(), request.getOrigin(), context.getOkHttpClient()));
        }
        if (stopped || context.isInterrupted()) {
            return;
        }
        // The URL as asked for, with the capture's headers (a redirect is
        // followed again); the capture's duration sizes the index's reserve.
        final String url = e.askedUrl;
        long expectedUs = Math.max(0, request.getDurationTime());
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "file: remux " + url + " expectedUs=" + expectedUs);
        }
        transfer(d, out, false, true, e.contentLength,
                listener -> d.downloadFile(url, expectedUs, out, listener),
                request, context, callback);
    }

    /**
     * A media file saved as served, named for its container
     * ({@code mime}): {@link HttpDownloadStrategy}, which never hands it back
     * here (its manifest backstop is off for this call).
     */
    private void raw(DownloadRequest request, String mime, DownloadContext context,
                     DownloadCallback callback) throws IOException {
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "file: raw " + mime);
        }
        HttpDownloadStrategy h = new HttpDownloadStrategy(false);
        fallback = h;
        if (stopped || context.isInterrupted()) {
            return;
        }
        h.execute(request.toBuilder().mimeType(mime).build(), context, callback);
    }

    /** A file's own name, as the raw path names it: a redirect's Location, the Content-Disposition. */
    private static void resolveNames(HlsDownloader.NotPlaylistException e, DownloadRequest request,
                                     DownloadCallback callback) {
        if (request.isFileNameForced()) {
            return;
        }
        String location = e.headers.get(BrowserHeaders.LOCATION);
        if (!TextUtils.isEmpty(location)) {
            callback.onNameResolved(WebUtils.getFileNameFromURL(location));
        }
        String disposition = e.headers.get(BrowserHeaders.CONTENT_DISPOSITION);
        if (disposition != null) {
            String name = WebUtils.getFileNameFromDisposition(disposition);
            if (name != null) {
                callback.onNameResolved(FileUriHelper.sanitizeFileName(name));
            }
        }
    }

    private static boolean isIcy(HlsDownloader.NotPlaylistException e) {
        for (int i = 0; i < e.headers.size(); i++) {
            if (e.headers.name(i).toLowerCase(Locale.ROOT).startsWith("icy-")) {
                return true;
            }
        }
        return false;
    }

    /** A download of {@code d} into {@code file}, run by {@code run}. */
    private interface Run {
        HlsDownloader.Result run(HlsDownloader.Listener listener) throws IOException, HlsUnsupportedException;
    }

    /**
     * Runs {@code run} and settles the row: progress, Finishing, the kept file
     * on a stop or an error with an index, FINISHED. For a {@code singleFile}
     * of unknown duration its bytes are the progress: against
     * {@code fileLength} when the answer stated one, else with no total
     * (the row shows no percentage, as FFmpeg's path reported it).
     */
    private void transfer(HlsDownloader d, File file, boolean live, boolean singleFile, long fileLength, Run run,
                          DownloadRequest request, DownloadContext context, DownloadCallback callback)
            throws IOException {
        HlsDownloader.Listener listener = new HlsDownloader.Listener() {
            @Override
            public void onProgress(long doneUs, long totalUs, long bytes) {
                long now = System.currentTimeMillis();
                if (now - lastProgress >= PROGRESS_EVERY_MS || (totalUs > 0 && doneUs >= totalUs)) {
                    lastProgress = now;
                    if (singleFile && totalUs <= 0) {
                        // One media file of unknown duration: by its bytes.
                        if (fileLength > 0) {
                            callback.onProgress((int) Math.min(100, bytes * 100 / fileLength), bytes, fileLength);
                        } else {
                            callback.onProgress(0, bytes, -1);
                        }
                        return;
                    }
                    int percent = totalUs > 0 ? (int) Math.min(100, doneUs * 100 / totalUs) : 0;
                    callback.onProgress(percent, doneUs, totalUs);
                }
            }

            @Override
            public void onFinishing() {
                if (!userStopped(context)) {
                    callback.onProcessing();
                }
            }
        };
        HlsDownloader.Result result;
        try {
            result = run.run(listener);
        } catch (HlsUnsupportedException e) {
            // Nothing was written.
            deleteQuietly(file);
            refuse("segments: ", e, request, context, callback);
            return;
        } catch (IOException | RuntimeException e) {
            if (BuildConfig.DEBUG) {
                Log.w(TAG, "download failed", e);
            }
            if (!context.isDeleted() && d.indexWritten() && file.length() > 0) {
                // The file was closed with its index and plays up to here. A
                // Stop or Finish that surfaced as an error keeps it as the
                // download; a server or network end keeps it under the ERROR
                // row (as FFmpeg leaves it), and a Retry starts over.
                callback.onImgResolved(file.getAbsolutePath());
                callback.onFileSizeKnown(file.length());
            } else {
                deleteQuietly(file);
            }
            if (!userStopped(context)) {
                callback.onError(errorCode(e));
            }
            return;
        } finally {
            if (stopped || context.isInterrupted()) {
                NetworkModule.evictIdleConnections();
            }
        }

        if (context.isDeleted()) {
            deleteQuietly(file);
            return;
        }
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "done: samples=" + result.samples + " durationUs=" + result.durationUs
                    + " droppedSequences=" + result.droppedSequences
                    + " periodTrimmed=" + result.periodTrimmedSamples
                    + " leadingDropped=" + result.leadingFramesDropped + " leadSoundTrimmed=" + result.leadSoundTrimmed
                    + " videoStartUs=" + result.videoStartUs + " audioStartUs=" + result.audioStartUs
                    + " bytes=" + result.bytes + " waitMs=" + result.waitMs + " tookMs=" + result.tookMs + " slowed=" + result.slowed
                    + " subtitleCues=" + result.subtitleCues
                    + (result.subtitleError != null ? " (" + result.subtitleError + ")" : "")
                    + " stopped=" + result.stopped + " -> " + file);
            if (live) {
                Log.d(TAG, "live: end=" + result.liveEnd + " skipped=" + result.liveSkipped
                        + " missed=" + result.liveMissed + " restarts=" + result.liveRestarts,
                        result.liveError);
            }
        }
        callback.onImgResolved(file.getAbsolutePath());
        callback.onFileSizeKnown(file.length());
        if (result.stopped || context.isInterrupted()) {
            // A user Stop or Finish: the file is complete up to where it
            // stopped, and the task has sealed its own status.
            return;
        }
        callback.onStatusChanged(Download.FINISHED);
    }

    @Override
    public void stop() {
        stopped = true;
        HlsDownloader d = downloader;
        if (d != null) {
            d.stop();
        }
        DownloadStrategy f = fallback;
        if (f != null) {
            f.stop();
        }
    }

    /** A Stop, Finish or Delete the user asked for (not a stray thread interrupt). */
    private boolean userStopped(DownloadContext context) {
        return stopped || context.isStopped() || context.isDeleted();
    }

    static int errorCode(Throwable e) {
        if (e instanceof HlsDownloader.HttpStatusException) {
            return ((HlsDownloader.HttpStatusException) e).code;
        }
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof HlsDownloader.DecryptException) {
                // A single-use key already spent: the page has a fresh session.
                return MessageHelper.STREAM_REFUSED;
            }
            String m = t.getMessage();
            if (m != null && (m.contains("ENOSPC") || m.contains("No space left"))) {
                return MessageHelper.EXTERNAL_STORAGE;
            }
        }
        return MessageHelper.IOEXCEPTION;
    }

    /**
     * A stream this path does not download: FFmpeg takes what is not HLS at
     * all (a DASH manifest, a progressive file); an HLS stream nothing here
     * reads is an error, as it would be for FFmpeg.
     */
    private void refuse(String where, HlsUnsupportedException e, DownloadRequest request,
                        DownloadContext context, DownloadCallback callback) throws IOException {
        if (e instanceof HlsDownloader.NotPlaylistException) {
            mediaFile((HlsDownloader.NotPlaylistException) e, request, context, callback);
            return;
        }
        if (e.kind == HlsUnsupportedException.Kind.NOT_HLS) {
            runFallback(where + e.getMessage(), request, context, callback);
            return;
        }
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "refused: " + where + e.getMessage());
        }
        if (!userStopped(context)) {
            callback.onError(e.kind == HlsUnsupportedException.Kind.DRM
                    ? MessageHelper.DRM_PROTECTED : MessageHelper.STREAM_UNSUPPORTED);
        }
    }

    /** The playlist could not be fetched (past HlsDownloader's own retries). */
    private void playlistFailed(String where, IOException e, DownloadContext context,
                                DownloadCallback callback) {
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "playlist failed: " + where + e.getMessage());
        }
        if (!userStopped(context) && !context.isInterrupted()) {
            callback.onError(errorCode(e));
        }
    }

    private void runFallback(String why, DownloadRequest request, DownloadContext context,
                             DownloadCallback callback) throws IOException {
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "to FFmpeg: " + why);
        }
        FFmpegMuxStrategy f = new FFmpegMuxStrategy();
        fallback = f;
        if (stopped || context.isInterrupted()) {
            return;
        }
        f.execute(request, context, callback);
    }

    /**
     * A DASH manifest, read in Java: parsed (DashManifest), its renditions
     * chosen as for an HLS master (DashResolver, by the picked frame size),
     * then downloaded as files (the two-file merge) or as playlists built from
     * it (the HLS download, one track or a pair). A live manifest and xlink
     * Periods still go to FFmpeg.
     */
    private void dash(String url, DownloadRequest request, DownloadContext context, DownloadCallback callback)
            throws IOException {
        HlsDownloader d = downloader;
        DashManifest m;
        HlsDownloader.Document doc;
        try {
            doc = d.fetchDocument(url);
            m = DashManifest.parse(doc.bytes, doc.url).withPageKeys(d.pageKids());
        } catch (IOException e) {
            playlistFailed("DASH manifest: ", e, context, callback);
            return;
        }
        if (m.remotePeriods) {
            runFallback("DASH xlink periods", request, context, callback);
            return;
        }
        if (m.live()) {
            dashLive(d, doc, m, url, request, context, callback);
            return;
        }
        DashResolver.Choice choice;
        DashLoader.Plan plan;
        try {
            choice = DashResolver.resolve(m, request.getResolution(), Locale.getDefault().getLanguage());
            plan = new DashLoader(d).plan(m, choice);
        } catch (HlsUnsupportedException e) {
            refuse("DASH: ", e, request, context, callback);
            return;
        } catch (IOException e) {
            playlistFailed("DASH: ", e, context, callback);
            return;
        }
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "DASH: " + choice.why + (plan.files() ? " as files" : " as segments")
                    + " periods=" + m.periods.size());
        }
        if (stopped || context.isInterrupted()) {
            return;
        }
        if (plan.files()) {
            if (plan.videoFile != null && plan.audioFile != null) {
                JavaMergeStrategy merge = new JavaMergeStrategy();
                fallback = merge;
                merge.execute(request.toBuilder().url(plan.videoFile).audioUrl(plan.audioFile).build(),
                        context, callback);
            } else {
                // One file: read as any URL is (remuxed, or saved as served).
                JavaHlsStrategy one = new JavaHlsStrategy();
                fallback = one;
                one.execute(request.toBuilder().url(plan.videoFile != null ? plan.videoFile : plan.audioFile)
                        .build(), context, callback);
            }
            return;
        }
        if (plan.video != null && plan.audio != null) {
            JavaMergeStrategy merge = new JavaMergeStrategy();
            fallback = merge;
            merge.executeDashPair(request, d, plan.video, plan.audio, null, context, callback);
            return;
        }
        downloadLoaded(d, plan.video != null ? plan.video : plan.audio, url, choice.audioOnly(),
                null, false, request, context, callback);
    }

    /** A live DASH manifest, recorded from its edge ({@link DashLive}, {@link HlsDownloader#recordLive}). */
    private void dashLive(HlsDownloader d, HlsDownloader.Document doc, DashManifest m, String url,
                          DownloadRequest request, DownloadContext context, DownloadCallback callback)
            throws IOException {
        DashLive live = new DashLive(d, doc, m, request.getResolution(), Locale.getDefault().getLanguage());
        DashResolver.Choice choice;
        HlsMediaPlaylist[] lanes;
        try {
            choice = live.choice();
            lanes = live.start();
        } catch (HlsUnsupportedException e) {
            refuse("live DASH: ", e, request, context, callback);
            return;
        } catch (IOException e) {
            playlistFailed("live DASH: ", e, context, callback);
            return;
        }
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "DASH live: " + choice.why + " " + live.describe());
        }
        if (stopped || context.isInterrupted()) {
            return;
        }
        if (lanes[0] != null && lanes[1] != null) {
            JavaMergeStrategy merge = new JavaMergeStrategy();
            fallback = merge;
            merge.executeDashPair(request, d, lanes[0], lanes[1], live, context, callback);
            return;
        }
        boolean audioLane = lanes[0] == null;
        downloadLoaded(d, audioLane ? lanes[1] : lanes[0], url, audioLane, live, audioLane,
                request, context, callback);
    }

    /** Every segment a packed audio file by its name: only a hint for the file's name, never for reading. */
    static boolean packedAudioPlaylist(HlsMediaPlaylist playlist) {
        if (playlist.segments.isEmpty()) {
            return false;
        }
        for (HlsMediaPlaylist.Segment s : playlist.segments) {
            String path = s.uri;
            int cut = path.length();
            int q = path.indexOf('?');
            if (q >= 0) {
                cut = q;
            }
            int h = path.indexOf('#');
            if (h >= 0 && h < cut) {
                cut = h;
            }
            String ext = FilenameUtils.getExtension(path.substring(0, cut)).toLowerCase(Locale.ROOT);
            if (!ext.equals("aac") && !ext.equals("mp3") && !ext.equals("ac3") && !ext.equals("ec3")
                    && !ext.equals("eac3")) {
                return false;
            }
        }
        return true;
    }

    private static void deleteQuietly(File f) {
        if (f.exists() && !f.delete() && BuildConfig.DEBUG) {
            Log.w(TAG, "could not delete " + f);
        }
    }
}
