package com.solarized.firedown.manager;

import android.text.TextUtils;
import android.util.Log;

import com.solarized.firedown.BuildConfig;
import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.di.NetworkModule;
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
 * <p>It takes a media playlist of MPEG-TS or fragmented-MP4 segments, clear
 * or AES-128, H.264/H.265/AV1/VP9 video and AAC/Opus audio; a live one is
 * recorded from its edge ({@link HlsDownloader#record}) after a stitched
 * preroll is waited out, as on the FFmpeg path ({@link PrerollWait}).
 * Anything else (a master, SAMPLE-AES, MP3 or AC-3 audio, a
 * DASH manifest, a progressive file, a network error on the playlist) goes to
 * {@link FFmpegMuxStrategy}, exactly as before, so turning this on can only
 * change the downloads it takes.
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
                runFallback("master: " + m.getMessage(), request, context, callback);
                return;
            }
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "master: " + choice.why + " -> " + choice.videoUrl
                        + (choice.audioUrl != null ? " + " + choice.audioUrl : ""));
            }
            if (choice.audioUrl != null) {
                // Its audio is a playlist of its own: the HLS pair path.
                DownloadRequest pair = request.toBuilder().url(choice.videoUrl)
                        .audioUrl(choice.audioUrl).build();
                JavaMergeStrategy m = new JavaMergeStrategy();
                fallback = m;
                if (stopped || context.isInterrupted()) {
                    return;
                }
                m.executeHlsPair(pair, choice.videoUrl, choice.audioUrl, context, callback);
                return;
            }
            mediaUrl = choice.videoUrl;
            audioOnly |= choice.audioOnly;
            try {
                playlist = d.load(mediaUrl);
            } catch (HlsUnsupportedException m) {
                runFallback("variant playlist: " + m.getMessage(), request, context, callback);
                return;
            } catch (IOException m) {
                if (stopped || context.isInterrupted()) {
                    return;
                }
                runFallback("variant playlist fetch: " + m.getMessage(), request, context, callback);
                return;
            }
        } catch (HlsUnsupportedException e) {
            runFallback("playlist: " + e.getMessage(), request, context, callback);
            return;
        } catch (IOException e) {
            if (stopped || context.isInterrupted()) {
                return;
            }
            runFallback("playlist fetch: " + e.getMessage(), request, context, callback);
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
            // Nothing was written: FFmpeg takes it from the start.
            deleteQuietly(file);
            runFallback("segments: " + e.getMessage(), request, context, callback);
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
                    + " bytes=" + result.bytes + " waitMs=" + result.waitMs + " tookMs=" + result.tookMs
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

    private static int errorCode(Throwable e) {
        if (e instanceof HlsDownloader.HttpStatusException) {
            return ((HlsDownloader.HttpStatusException) e).code;
        }
        for (Throwable t = e; t != null; t = t.getCause()) {
            String m = t.getMessage();
            if (m != null && (m.contains("ENOSPC") || m.contains("No space left"))) {
                return MessageHelper.EXTERNAL_STORAGE;
            }
        }
        return MessageHelper.IOEXCEPTION;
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
