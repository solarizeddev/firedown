package com.solarized.firedown.manager;

import android.text.TextUtils;
import android.util.Log;

import com.solarized.firedown.BuildConfig;
import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.di.NetworkModule;
import com.solarized.firedown.hls.FetchGovernor;
import com.solarized.firedown.hls.HlsDownloader;
import com.solarized.firedown.hls.HlsMasterResolver;
import com.solarized.firedown.hls.HlsMediaPlaylist;
import com.solarized.firedown.hls.HlsUnsupportedException;
import com.solarized.firedown.utils.FileUriHelper;
import com.solarized.firedown.utils.MediaTags;
import com.solarized.firedown.utils.MessageHelper;
import com.solarized.firedown.utils.WebUtils;

import org.apache.commons.io.FilenameUtils;

import java.io.File;
import java.io.IOException;
import java.util.Locale;

/**
 * EXPERIMENTAL: an HLS download with no FFmpeg (see {@link HlsDownloader}).
 *
 * <p>Every HLS stream is downloaded here: a master (resolved in Java), a
 * media playlist of MPEG-TS, fragmented-MP4 or packed audio segments, clear,
 * AES-128, SAMPLE-AES or Common Encryption with the playlist's key, a live one
 * recorded from its edge ({@link HlsDownloader#record}) after a stitched
 * preroll is waited out ({@link PrerollWait}). Only what is not HLS at all (a
 * DASH manifest, a progressive file) goes to {@link FFmpegMuxStrategy}; an
 * HLS stream nothing here reads (DRM, an unknown codec) is an error, since
 * FFmpeg could not read it either.
 *
 * <p>Off in release builds ({@link #ENABLED}).
 */
public class JavaHlsStrategy implements DownloadStrategy {

    private static final String TAG = "JavaHls";
    private static final long PROGRESS_EVERY_MS = 500;

    /** Debug builds only while the experiment runs. */
    public static volatile boolean ENABLED = BuildConfig.DEBUG;

    static {
        if (BuildConfig.DEBUG) {
            // One line per fetch-policy decision: adb logcat -s JavaHlsFetch:*
            FetchGovernor.trace = m -> Log.d("JavaHlsFetch", m);
        }
    }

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
        final String url = mediaUrl;

        boolean live = !playlist.isFinished();
        if (live) {
            // First: DownloadTask.isLive decides how the timeout seals the row.
            callback.onLiveStream(true);
            String text = d.lastPlaylistText();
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
        // The caption chosen with the video, inside the MP4 too (DownloadRequest.withMuxedCaption).
        d.setSubtitle(request.getSubtitleUrl(), request.getSubtitleLanguage());
        if (stopped || context.isInterrupted()) {
            return;
        }

        HlsDownloader.Listener listener = new HlsDownloader.Listener() {
            @Override
            public void onProgress(long doneUs, long totalUs, long bytes) {
                long now = System.currentTimeMillis();
                if (now - lastProgress >= PROGRESS_EVERY_MS || (totalUs > 0 && doneUs >= totalUs)) {
                    lastProgress = now;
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
            result = live ? d.record(url, playlist, file, listener) : d.download(playlist, file, listener);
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
                    + " bytes=" + result.bytes + " waitMs=" + result.waitMs + " tookMs=" + result.tookMs + " " + result.fetch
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
