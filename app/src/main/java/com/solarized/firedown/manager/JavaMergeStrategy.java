package com.solarized.firedown.manager;

import androidx.annotation.Nullable;
import android.text.TextUtils;
import android.util.Log;

import com.solarized.firedown.BuildConfig;
import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.di.NetworkModule;
import com.solarized.firedown.hls.HlsDownloader;
import com.solarized.firedown.hls.HlsMediaPlaylist;
import com.solarized.firedown.hls.HlsUnsupportedException;
import com.solarized.firedown.hls.TrackMerger;
import com.solarized.firedown.media.MediaEngine;
import com.solarized.firedown.utils.FileUriHelper;
import com.solarized.firedown.utils.MediaTags;
import com.solarized.firedown.utils.MessageHelper;

import org.apache.commons.io.FilenameUtils;

import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;

/**
 * EXPERIMENTAL: a separate video and audio track merged with no FFmpeg (see
 * {@link TrackMerger}): two whole-track files (MP4, fragmented MP4, WebM), or
 * two HLS media playlists ({@link HlsDownloader#downloadPair}: Vimeo, Pluto
 * TV), VOD or live; a pair named as HLS and served as files is merged as
 * files. Anything not read here is an error.
 *
 * <p>Used while {@link MediaEngine#JAVA}.
 */
public class JavaMergeStrategy implements DownloadStrategy {

    private static final String TAG = "JavaMerge";
    private static final long PROGRESS_EVERY_MS = 500;

    private volatile boolean stopped;
    private volatile TrackMerger merger;
    private volatile HlsDownloader hls;
    private long lastProgress;

    @Override
    public void execute(DownloadRequest request, DownloadContext context, DownloadCallback callback)
            throws IOException {
        String videoUrl = request.getUrl();
        String audioUrl = request.getAudioUrl();
        if (TextUtils.isEmpty(videoUrl) || TextUtils.isEmpty(audioUrl)) {
            callback.onError(MessageHelper.IOEXCEPTION);
            return;
        }
        if (isPlaylist(videoUrl) && isPlaylist(audioUrl)) {
            mergeHls(request, videoUrl, audioUrl, Collections.emptyMap(), context, callback);
            return;
        }
        mergeFiles(request, videoUrl, audioUrl, context, callback);
    }

    /** Two whole-track files. */
    private void mergeFiles(DownloadRequest request, String videoUrl, String audioUrl, DownloadContext context,
                            DownloadCallback callback) throws IOException {
        TrackMerger m = new TrackMerger(context.getOkHttpClient(), context.getHeaders());
        if (context.getContext() != null) {
            m.setScratchDir(context.getContext().getCacheDir());
        }
        merger = m;

        callback.onMimeResolved(FileUriHelper.MIMETYPE_MP4);
        File file = context.getOutputFile();
        file = new File(file.getParent(), FilenameUtils.getBaseName(file.getName()) + ".mp4");
        file = new File(callback.onFilePathResolved(file.getAbsolutePath()));
        // The capture's title and author as the file's tags (MediaTags), as
        // the FFmpeg strategies write them.
        m.setTags(MediaTags.of(request.getTitle(), request.getDescription(), file.getAbsolutePath()));
        if (userStopped(context)) {
            return;
        }

        TrackMerger.Result result;
        try {
            result = m.merge(videoUrl, audioUrl, file, new TrackMerger.Listener() {
                @Override
                public void onProgress(long bytes, long totalBytes) {
                    long now = System.currentTimeMillis();
                    if (now - lastProgress >= PROGRESS_EVERY_MS) {
                        lastProgress = now;
                        int percent = totalBytes > 0 ? (int) Math.min(99, bytes * 100 / totalBytes) : 0;
                        callback.onProgress(percent, bytes, totalBytes);
                    }
                }

                @Override
                public void onFinishing() {
                    if (!userStopped(context)) {
                        callback.onProcessing();
                    }
                }
            });
        } catch (HlsUnsupportedException e) {
            deleteQuietly(file);
            // Two files the merge would not make one of (TrackFileSource
            // reads every container a page serves).
            if (e.kind == HlsUnsupportedException.Kind.NOT_HLS) {
                if (BuildConfig.DEBUG) {
                    Log.d(TAG, "refused: files: " + e.getMessage());
                }
                if (!userStopped(context)) {
                    callback.onError(MessageHelper.STREAM_UNSUPPORTED);
                }
                return;
            }
            refuse("files: ", e, request, context, callback);
            return;
        } catch (IOException | RuntimeException e) {
            if (BuildConfig.DEBUG) {
                Log.w(TAG, "merge failed", e);
            }
            failed(e, m.indexWritten(), file, context, callback);
            return;
        } finally {
            if (userStopped(context)) {
                NetworkModule.evictIdleConnections();
            }
        }

        if (BuildConfig.DEBUG && !context.isDeleted()) {
            Log.d(TAG, "done: samples=" + result.samples + " durationUs=" + result.durationUs
                    + " stopped=" + result.stopped + " -> " + file);
        }
        finished(result.stopped, file, context, callback);
    }

    /**
     * Two HLS media playlists, named by a master {@link JavaHlsStrategy}
     * resolved: their URLs need not say ".m3u8" (content decides).
     */
    void executeHlsPair(DownloadRequest request, String videoUrl, String audioUrl,
                        Map<String, String> masterVariables, DownloadContext context,
                        DownloadCallback callback) throws IOException {
        mergeHls(request, videoUrl, audioUrl, masterVariables, context, callback);
    }

    private void mergeHls(DownloadRequest request, String videoUrl, String audioUrl,
                          Map<String, String> masterVariables, DownloadContext context,
                          DownloadCallback callback) throws IOException {
        HlsDownloader d = new HlsDownloader(context.getOkHttpClient(), context.getHeaders());
        d.setPageKeys(request.getPageClearKeys());
        d.setImportedVariables(masterVariables);
        if (context.getContext() != null) {
            d.setScratchDir(context.getContext().getCacheDir());
        }
        d.setRecordLive(true);
        hls = d;
        if (stopped) {
            d.stop();
        }
        HlsMediaPlaylist video;
        HlsMediaPlaylist audio;
        boolean live;
        try {
            video = d.load(videoUrl);
            String videoText = d.lastPlaylistText();
            audio = d.load(audioUrl);
            live = !video.isFinished() || !audio.isFinished();
            if (live && videoText != null && d.lastPlaylistText() != null) {
                // First: DownloadTask.isLive decides how the timeout seals the row.
                callback.onLiveStream(true);
                PrerollWait.Result waited = PrerollWait.awaitPair(
                        videoText, () -> d.fetchText(videoUrl),
                        d.lastPlaylistText(), () -> d.fetchText(audioUrl),
                        PrerollWait.WALL, () -> stopped || context.isInterrupted());
                if (BuildConfig.DEBUG && waited.outcome != PrerollWait.Outcome.NO_AD) {
                    Log.d(TAG, "preroll: " + waited);
                }
                if (stopped || context.isInterrupted()) {
                    return;
                }
                if (waited.outcome == PrerollWait.Outcome.CLEARED
                        || waited.outcome == PrerollWait.Outcome.TIMED_OUT) {
                    try {
                        HlsMediaPlaylist v = d.load(videoUrl);
                        HlsMediaPlaylist a = d.load(audioUrl);
                        video = v;
                        audio = a;
                        // It can have ended meanwhile.
                        live = !v.isFinished() || !a.isFinished();
                    } catch (HlsUnsupportedException | IOException e) {
                        // The first copies: the recording's reloads catch up.
                        if (BuildConfig.DEBUG) {
                            Log.d(TAG, "reload after preroll: " + e.getMessage());
                        }
                    }
                }
            }
        } catch (HlsUnsupportedException e) {
            if (e.kind == HlsUnsupportedException.Kind.NOT_HLS) {
                // Named (or listed by a master) as HLS, served as files: the
                // renditions are whole tracks.
                if (BuildConfig.DEBUG) {
                    Log.d(TAG, "playlist pair served as files: " + e.getMessage());
                }
                if (!userStopped(context)) {
                    mergeFiles(request, videoUrl, audioUrl, context, callback);
                }
                return;
            }
            refuse("playlist: ", e, request, context, callback);
            return;
        } catch (IOException | RuntimeException e) {
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "playlist failed: " + e);
            }
            if (!userStopped(context)) {
                callback.onError(errorCode(e));
            }
            return;
        }

        mergeLoaded(d, video, audio, videoUrl, audioUrl, null, live, request, context, callback);
    }

    /**
     * A DASH manifest's video and audio (DashLoader), as playlists built from
     * it: the HLS pair download, or, for a live manifest ({@code live}), the
     * live pair recording reloading from it.
     */
    void executeDashPair(DownloadRequest request, HlsDownloader d, HlsMediaPlaylist video,
                         HlsMediaPlaylist audio, @Nullable HlsDownloader.LivePlaylists live,
                         DownloadContext context, DownloadCallback callback) throws IOException {
        hls = d;
        if (stopped) {
            d.stop();
        }
        mergeLoaded(d, video, audio, null, null, live, live != null, request, context, callback);
    }

    private void mergeLoaded(HlsDownloader d, HlsMediaPlaylist video, HlsMediaPlaylist audio,
                             @Nullable String videoUrl, @Nullable String audioUrl,
                             @Nullable HlsDownloader.LivePlaylists playlists, boolean live,
                             DownloadRequest request, DownloadContext context, DownloadCallback callback)
            throws IOException {
        if (live) {
            // First: DownloadTask.isLive decides how the timeout seals the row.
            callback.onLiveStream(true);
        }
        callback.onMimeResolved(FileUriHelper.MIMETYPE_MP4);
        File file = context.getOutputFile();
        file = new File(file.getParent(), FilenameUtils.getBaseName(file.getName()) + ".mp4");
        file = new File(callback.onFilePathResolved(file.getAbsolutePath()));
        // The capture's title and author as the file's tags (MediaTags), as
        // the FFmpeg strategies write them.
        d.setTags(MediaTags.of(request.getTitle(), request.getDescription(), file.getAbsolutePath()));
        // The caption chosen with the video, inside the MP4 too (DownloadRequest.withMuxedCaption).
        d.setSubtitle(request.getSubtitleUrl(), request.getSubtitleLanguage());
        if (userStopped(context)) {
            return;
        }

        HlsDownloader.Listener listener = new HlsDownloader.Listener() {
            @Override
            public void onProgress(long doneUs, long totalUs, long bytes) {
                long now = System.currentTimeMillis();
                if (now - lastProgress >= PROGRESS_EVERY_MS) {
                    lastProgress = now;
                    int percent = totalUs > 0 ? (int) Math.min(99, doneUs * 100 / totalUs) : 0;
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
            if (!live) {
                result = d.downloadPair(video, audio, file, listener);
            } else if (playlists != null) {
                result = d.recordLive(playlists, video, audio, file, listener);
            } else {
                result = d.recordPair(videoUrl, video, audioUrl, audio, file, listener);
            }
        } catch (HlsUnsupportedException e) {
            deleteQuietly(file);
            refuse("segments: ", e, request, context, callback);
            return;
        } catch (IOException | RuntimeException e) {
            if (BuildConfig.DEBUG) {
                Log.w(TAG, "HLS merge failed", e);
            }
            failed(e, d.indexWritten(), file, context, callback);
            return;
        } finally {
            if (userStopped(context)) {
                NetworkModule.evictIdleConnections();
            }
        }
        if (BuildConfig.DEBUG && !context.isDeleted()) {
            Log.d(TAG, "done: HLS pair samples=" + result.samples + " durationUs=" + result.durationUs
                    + " droppedSequences=" + result.droppedSequences
                    + " pairJumps=" + result.pairJumps + " byTime=" + result.pairByTime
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
        finished(result.stopped, file, context, callback);
    }

    /** By name only: a pair of whole files is not worth a request to find out. */
    private static boolean isPlaylist(String url) {
        return url.toLowerCase(Locale.ROOT).contains(".m3u8");
    }

    /** Not merged here: an error, with the stream-format message or DRM's. */
    private void refuse(String where, HlsUnsupportedException e, DownloadRequest request,
                        DownloadContext context, DownloadCallback callback) throws IOException {
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "refused: " + where + e.getMessage());
        }
        if (!userStopped(context)) {
            callback.onError(e.kind == HlsUnsupportedException.Kind.DRM
                    ? MessageHelper.DRM_PROTECTED : MessageHelper.STREAM_UNSUPPORTED);
        }
    }

    /**
     * An error, or a stop that surfaced as one. A file with its index plays up
     * to there and is kept: after a stop as the download, after an error under
     * an ERROR row, which Retry starts over (as FFmpeg leaves it).
     */
    private void failed(Throwable e, boolean indexWritten, File file, DownloadContext context,
                        DownloadCallback callback) {
        if (!context.isDeleted() && indexWritten && file.length() > 0) {
            callback.onImgResolved(file.getAbsolutePath());
            callback.onFileSizeKnown(file.length());
        } else {
            deleteQuietly(file);
        }
        if (!userStopped(context)) {
            callback.onError(errorCode(e));
        }
    }

    private void finished(boolean wasStopped, File file, DownloadContext context,
                          DownloadCallback callback) {
        if (context.isDeleted()) {
            deleteQuietly(file);
            return;
        }
        if (!file.exists() || file.length() == 0) {
            return;
        }
        callback.onImgResolved(file.getAbsolutePath());
        callback.onFileSizeKnown(file.length());
        if (wasStopped || userStopped(context)) {
            return;
        }
        callback.onStatusChanged(Download.FINISHED);
    }

    @Override
    public void stop() {
        stopped = true;
        TrackMerger m = merger;
        if (m != null) {
            m.stop();
        }
        HlsDownloader d = hls;
        if (d != null) {
            d.stop();
        }
    }

    private boolean userStopped(DownloadContext context) {
        return stopped || context.isStopped() || context.isDeleted();
    }

    private static int errorCode(Throwable e) {
        return JavaHlsStrategy.errorCode(e);
    }

    private static void deleteQuietly(File f) {
        if (f.exists() && !f.delete() && BuildConfig.DEBUG) {
            Log.w(TAG, "could not delete " + f);
        }
    }
}
