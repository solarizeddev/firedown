package com.solarized.firedown.manager;

import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.solarized.firedown.data.Download;
import com.solarized.firedown.okhttp.SafeHeaders;
import com.solarized.firedown.utils.CredentialHeaders;
import com.solarized.firedown.utils.FileUriHelper;
import com.solarized.firedown.utils.HlsSubtitlePlaylist;
import com.solarized.firedown.utils.MessageHelper;
import com.solarized.firedown.utils.WebVttJoiner;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * One language of a video's HLS subtitles: a playlist of WebVTT pieces (a
 * film has hundreds), saved as one .vtt whose times are the video's.
 */
public class HlsSubtitleStrategy implements DownloadStrategy {

    private static final String TAG = HlsSubtitleStrategy.class.getSimpleName();

    private static final int THREADS = 4;
    private static final int TRIES = 3;
    /** A piece is a few KB of text; a playlist of a day-long video under 2 MB. */
    private static final long MAX_BYTES = 8L * 1024 * 1024;

    private volatile boolean stopped;
    /** The server's answer to a piece it does not give. */
    private int refusal;
    @Nullable private volatile ExecutorService pool;

    /** A body with the address that answered; text is null when the server has no such file. */
    private static final class Answer {
        @Nullable final String text;
        final String url;
        final int code;

        Answer(@Nullable String text, String url, int code) {
            this.text = text;
            this.url = url;
            this.code = code;
        }
    }

    @Override
    public void execute(DownloadRequest request, DownloadContext context, DownloadCallback callback) throws IOException {
        String url = request.getUrl();
        if (TextUtils.isEmpty(url)) {
            callback.onError(MessageHelper.MALFORMED_URL);
            return;
        }
        Answer list = fetch(url, url, context);
        if (list.text == null) {
            callback.onError(list.code);
            return;
        }
        HlsSubtitlePlaylist playlist = HlsSubtitlePlaylist.parse(list.text, list.url);
        if (playlist.pieces.isEmpty() || playlist.unsupported) {
            Log.w(TAG, "not read: pieces=" + playlist.pieces.size() + " unsupported=" + playlist.unsupported);
            callback.onError(MessageHelper.STREAM_REFUSED);
            return;
        }

        WebVttJoiner joiner = new WebVttJoiner();
        int missing = join(playlist.pieces, url, context, callback, joiner);
        if (stopped || context.isInterrupted()) return;
        if (missing == playlist.pieces.size()) {
            callback.onError(refusal);
            return;
        }
        if (joiner.cueCount() == 0) {
            // A language the player offers with nothing in it: not an empty file.
            Log.w(TAG, "no captions in " + playlist.pieces.size() + " pieces, missing=" + missing);
            callback.onError(MessageHelper.NO_CAPTIONS);
            return;
        }
        if (missing > 0) Log.w(TAG, missing + " of " + playlist.pieces.size() + " pieces are missing");

        callback.onMimeResolved(FileUriHelper.MIMETYPE_VTT);
        File file = context.getOutputFile();
        file = new File(callback.onFilePathResolved(
                new File(file.getParent(), FileUriHelper.baseNameOf(file.getName()) + ".vtt").getAbsolutePath()));
        byte[] whole = joiner.build().getBytes(StandardCharsets.UTF_8);
        try (OutputStream output = new FileOutputStream(file, false)) {
            output.write(whole);
        }
        callback.onProgress(100, whole.length, whole.length);
        callback.onFileSizeKnown(whole.length);
        callback.onStatusChanged(Download.FINISHED);
    }

    /** Adds every piece in order; how many the server does not have. */
    private int join(List<HlsSubtitlePlaylist.Piece> pieces, String from, DownloadContext context,
                     DownloadCallback callback, WebVttJoiner joiner) throws IOException {
        ExecutorService threads = Executors.newFixedThreadPool(Math.min(THREADS, pieces.size()));
        pool = threads;
        int missing = 0;
        long bytes = 0;
        boolean discontinuity = false;
        try {
            Deque<Future<Answer>> ahead = new ArrayDeque<>();
            int next = 0;
            for (int i = 0; i < pieces.size(); i++) {
                while (next < pieces.size() && ahead.size() < 2 * THREADS) {
                    String piece = pieces.get(next++).url;
                    ahead.add(threads.submit(() -> fetch(piece, from, context)));
                }
                if (stopped || context.isInterrupted()) return missing;
                Answer answer = ahead.remove().get();
                HlsSubtitlePlaylist.Piece piece = pieces.get(i);
                // One a missing piece carried is the next one's.
                discontinuity |= piece.discontinuity;
                if (answer.text == null) {
                    missing++;
                    refusal = answer.code;
                } else {
                    bytes += answer.text.length();
                    joiner.add(answer.text, piece.startMs, piece.lengthMs, discontinuity);
                    discontinuity = false;
                }
                callback.onProgress((int) (99L * (i + 1) / pieces.size()), bytes, 0);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException();
        } catch (ExecutionException e) {
            if (stopped) return missing;
            Throwable cause = e.getCause();
            throw cause instanceof IOException ? (IOException) cause : new IOException(cause);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // stop() closed the pool.
            return missing;
        } finally {
            pool = null;
            threads.shutdownNow();
        }
        return missing;
    }

    @NonNull
    private Answer fetch(String url, String from, DownloadContext context) throws IOException {
        Map<String, String> headers = new HashMap<>(context.getHeaders());
        // The playlist's Authorization is for its own host.
        if (!CredentialHeaders.sameHost(from, url)) CredentialHeaders.dropAuthorization(headers);
        IOException failure = null;
        for (int i = 0; i < TRIES && !stopped; i++) {
            try {
                if (i > 0) Thread.sleep(500L * i);
                Request request = new Request.Builder().url(url).headers(SafeHeaders.ofWhole(headers)).build();
                try (Response response = context.getOkHttpClient().newCall(request).execute()) {
                    int code = response.code();
                    ResponseBody body = response.body();
                    if (response.isSuccessful() && body != null) {
                        if (body.source().request(MAX_BYTES + 1)) throw new IOException("too large");
                        return new Answer(body.string(), response.request().url().toString(), code);
                    }
                    if (code < HttpURLConnection.HTTP_INTERNAL_ERROR && code != 429) {
                        return new Answer(null, url, code);
                    }
                    failure = new IOException("HTTP " + code);
                }
            } catch (IllegalArgumentException e) {
                throw new IOException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException();
            } catch (IOException e) {
                failure = e;
            }
        }
        throw failure != null ? failure : new InterruptedIOException();
    }

    @Override
    public void stop() {
        stopped = true;
        ExecutorService threads = pool;
        if (threads != null) threads.shutdownNow();
    }
}
