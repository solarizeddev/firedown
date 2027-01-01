package com.solarized.firedown.manager;

import android.text.TextUtils;
import android.util.Log;

import com.solarized.firedown.BuildConfig;
import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.di.NetworkModule;
import com.solarized.firedown.hls.FileCopy;
import com.solarized.firedown.media.MediaEngine;
import com.solarized.firedown.utils.BrowserHeaders;
import com.solarized.firedown.utils.DataUris;
import com.solarized.firedown.utils.FileUriHelper;
import com.solarized.firedown.utils.MessageHelper;
import com.solarized.firedown.utils.WebUtils;

import org.apache.commons.io.FilenameUtils;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import com.solarized.firedown.okhttp.SafeHeaders;
import okhttp3.Call;
import okhttp3.Headers;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Direct HTTP byte-copy download with resume support.
 * Handles regular MP4 and other direct file URLs.
 */
public class HttpDownloadStrategy implements DownloadStrategy {

    private static final String TAG = HttpDownloadStrategy.class.getSimpleName();
    // A literal tag: R8 renames this class in the diagnostic build, and the
    // exchange trace below is what a refused download is debugged from.
    private static final String TRACE_TAG = "DownloadTrace";
    private static final boolean TRACE = BuildConfig.DEBUG || BuildConfig.DIAGNOSTIC;
    private static final long TRACE_BODY_BYTES = 512;
    private volatile boolean stopped;
    private long downloadedLength;
    // Set when the response turns out to be an HLS/DASH manifest and we hand off
    // to ffmpeg mid-execute; stop() must forward cancellation to it.
    private volatile DownloadStrategy mDelegate;
    /** The bytes being copied, for stop(). */
    private volatile FileCopy mCopy;
    /** The request in flight, or the answer being read, for stop(). */
    private volatile Call mCall;
    /**
     * Off when the Java HLS path sent this file here: it already read the
     * body as no playlist, and handing it back on a Content-Type alone (an
     * mpegurl-typed TS file) would loop.
     */
    private final boolean mManifestHandoff;

    public HttpDownloadStrategy() {
        this(true);
    }

    public HttpDownloadStrategy(boolean manifestHandoff) {
        mManifestHandoff = manifestHandoff;
    }

    @Override
    public void execute(DownloadRequest request, DownloadContext context, DownloadCallback callback) throws IOException {

        Response httpResponse = null;
        ResponseBody body = null;
        BufferedInputStream input = null;
        BufferedOutputStream output = null;

        try {
            String downloadUrl = request.getUrl();

            if (TextUtils.isEmpty(downloadUrl)) {
                callback.onError(MessageHelper.IOEXCEPTION);
                return;
            }

            // Handle data: URLs
            if (UrlParser.isDataUrl(downloadUrl)) {
                handleDataUrl(context, downloadUrl, callback);
                return;
            }

            File file = context.getOutputFile();
            boolean isResume = file.exists() && file.length() > 0;

            if (isResume) {
                downloadedLength = file.length();
            }

            Log.d(TAG, "execute: url=" + downloadUrl
                    + " file=" + file.getAbsolutePath()
                    + " exists=" + file.exists()
                    + " existingLen=" + (file.exists() ? file.length() : -1)
                    + " isResume=" + isResume
                    + " downloadedLength=" + downloadedLength);

            httpResponse = makeRequest(context, downloadUrl, isResume, false);

            int status = httpResponse.code();
            Log.d(TAG, "execute: response status=" + status
                    + " contentLength=" + httpResponse.body().contentLength()
                    + " contentRange=" + httpResponse.header("Content-Range")
                    + " acceptRanges=" + httpResponse.header("Accept-Ranges")
                    + " transferEncoding=" + httpResponse.header("Transfer-Encoding")
                    + " contentEncoding=" + httpResponse.header("Content-Encoding"));

            if (isResume && (status == 416 || FileCopy.isOfAnotherFile(httpResponse, downloadedLength))) {
                // 416: the file is all there, or it is another one by now, or the
                // server refuses every Range. Another range than asked: nothing to
                // append. Only the length tells, so the whole file is asked for.
                long onDisk = downloadedLength;
                long total = FileCopy.total(httpResponse);
                closeQuietly(null, null, null, httpResponse);
                downloadedLength = 0;
                if (status != 416 || total != onDisk) {
                    httpResponse = makeRequest(context, downloadUrl, false, false);
                    status = httpResponse.code();
                    total = httpResponse.isSuccessful() ? httpResponse.body().contentLength() : -1;
                }
                if (total == onDisk) {
                    Log.d(TAG, "execute: nothing left to fetch, the file is complete at " + onDisk);
                    callback.onFileSizeKnown(onDisk);
                    callback.onStatusChanged(Download.FINISHED);
                    return;
                }
                Log.w(TAG, "execute: the rest from " + onDisk + " can't be had — starting the file over");
            }

            // Some streaming endpoints reject a plain GET and ONLY serve a ranged
            // request: the browser plays it with "Range: bytes=0-" and gets
            // 206, while a no-Range GET is refused (403/404/416). makeRequest
            // sends no Range on
            // a fresh request by design (some servers reject one), so retry ONCE
            // with a zero-offset Range before giving up. Reactive — it fires only
            // after the plain GET was rejected, so a range-HOSTILE server (which
            // answered the plain GET) is never sent a Range.
            if (downloadedLength == 0
                    && (status == 403 || status == 404 || status == 416 || FileCopy.startsLater(httpResponse))) {
                Log.w(TAG, "execute: plain GET rejected status=" + status
                        + " — retrying with Range: bytes=0-");
                closeQuietly(null, null, null, httpResponse);
                httpResponse = makeRequest(context, downloadUrl, false, true);
                status = httpResponse.code();
                Log.d(TAG, "execute: range-retry status=" + status
                        + " contentRange=" + httpResponse.header("Content-Range"));
            }

            if (status >= HttpURLConnection.HTTP_BAD_REQUEST
                    && status <= HttpURLConnection.HTTP_VERSION) {
                Log.w(TAG, "execute: HTTP error status=" + status + ", aborting");
                if (TRACE) {
                    traceRefusal(httpResponse);
                }
                callback.onError(status);
                return;
            }

            if (downloadedLength == 0 && FileCopy.startsLater(httpResponse)) {
                // A later part of the file both times: never saved as the file.
                callback.onError(416);
                return;
            }

            body = httpResponse.body();
            // A resume answered 200 is the whole resource from byte 0 (the
            // server ignored the Range): appended to the partial it would make
            // a corrupt file, so the file starts over. An ICY stream keeps
            // what it has: its frames continue (a gap in time, nothing lost).
            if (isResume && status == HttpURLConnection.HTTP_OK && !isIcyStream(httpResponse)) {
                Log.w(TAG, "execute: resume answered 200 (Range ignored) — starting the file over");
                downloadedLength = 0;
            }
            // The whole file's length: a 206 says it, and may itself be only a part.
            long totalLength = status == HttpURLConnection.HTTP_PARTIAL && FileCopy.total(httpResponse) >= 0
                    ? FileCopy.total(httpResponse)
                    : body.contentLength() >= 0 ? body.contentLength() + downloadedLength : -1;

            // Backstop: if the body is actually an HLS/DASH manifest, this URL is
            // not a progressive file — saving the playlist text as the "video"
            // would produce a tiny broken file. Hand off to ffmpeg instead. This
            // inspects ground truth (the bytes the server returned), so it catches
            // anything that reached this raw path misclassified — most importantly
            // the generic catcher's obfuscated/tokenized manifests that carry no
            // .m3u8/.mpd extension to classify by. Whenever the answer is the
            // whole document (a 200, also to a resume: a partial file that is
            // playlist text must not be appended to); a 206 is a byte range,
            // not the document head. The Java path reads HLS itself and sends
            // only DASH on to FFmpeg.
            if (mManifestHandoff && status == HttpURLConnection.HTTP_OK && looksLikeManifest(httpResponse)) {
                Log.w(TAG, "execute: body is an HLS/DASH manifest — handing off: " + downloadUrl);
                closeQuietly(null, null, body, httpResponse);
                body = null;
                httpResponse = null;
                mDelegate = MediaEngine.JAVA ? new JavaHlsStrategy() : new FFmpegMuxStrategy();
                if (stopped) {
                    return;
                }
                // A Retry of this row must reach the same strategy: a range
                // resume would append playlist bytes to its output (a 206) or
                // seal a partial remux as complete (a 416).
                callback.onTypeResolved(UrlType.MEDIA.getValue());
                mDelegate.execute(request, context, callback);
                return;
            }

            // ICY live stream detection
            if (isIcyStream(httpResponse)) {
                totalLength = -1;
                callback.onLiveStream(true);
            }

            // Content-Disposition name
            String location = httpResponse.header(BrowserHeaders.LOCATION);
            if (!TextUtils.isEmpty(location) && !request.isFileNameForced()) {
                callback.onNameResolved(WebUtils.getFileNameFromURL(location));
            }

            String contentDisposition = httpResponse.header(BrowserHeaders.CONTENT_DISPOSITION);
            if (contentDisposition != null && !request.isFileNameForced()) {
                String dispositionName = WebUtils.getFileNameFromDisposition(contentDisposition);
                if (dispositionName != null) {
                    callback.onNameResolved(FileUriHelper.sanitizeFileName(dispositionName));
                }
            }

            // Mime type
            String mimeType = request.getMimeType();
            if (TextUtils.isEmpty(mimeType)) {
                mimeType = WebUtils.getMimeType(body);
            }
            callback.onMimeResolved(mimeType);

            // Description
            if (TextUtils.isEmpty(request.getDescription())) {
                callback.onDescriptionResolved(WebUtils.getTitle(request.getOrigin()));
            }

            // File extension
            if (!isResume) {
                file = new File(file.getParent(), FileUriHelper.nameForMime(file.getName(), mimeType));
                String resolvedPath = callback.onFilePathResolved(file.getAbsolutePath());
                file = new File(resolvedPath);
            }

            // The body as it comes; when it stops short of its length (a dropped
            // connection, a CDN that truncates a plain GET), the rest by Range from
            // there, an outage waited out. Never FINISHED with bytes missing.
            Log.d(TAG, "execute: starting copy file=" + file.getAbsolutePath()
                    + " startAt=" + downloadedLength
                    + " totalLength=" + totalLength);

            output = new BufferedOutputStream(new FileOutputStream(file, downloadedLength > 0));
            input = new BufferedInputStream(body.byteStream());
            FileCopy copy = copyOf(context, downloadUrl, !isIcyStream(httpResponse));
            try {
                copy.copy(input, output, downloadedLength, totalLength, (done, total) -> {
                    downloadedLength = done;
                    reportProgress(callback, done, total);
                });
            } catch (FileCopy.ChangedException e) {
                // Another file behind the URL since the download began: this one, whole.
                Log.w(TAG, "execute: " + e.getMessage() + " — starting the file over");
                closeQuietly(input, output, body, httpResponse);
                input = null;
                output = null;
                body = null;
                copy.close();
                downloadedLength = 0;
                httpResponse = makeRequest(context, downloadUrl, false, false);
                int again = httpResponse.code();
                if (again == 403 || again == 404 || again == 416) {
                    // As at the start: a server that serves only ranged requests.
                    closeQuietly(null, null, null, httpResponse);
                    httpResponse = makeRequest(context, downloadUrl, false, true);
                }
                if (!httpResponse.isSuccessful()) {
                    callback.onError(httpResponse.code());
                    return;
                }
                body = httpResponse.body();
                totalLength = FileCopy.total(httpResponse) >= 0
                        ? FileCopy.total(httpResponse) : body.contentLength();
                input = new BufferedInputStream(body.byteStream());
                output = new BufferedOutputStream(new FileOutputStream(file, false));
                copy = copyOf(context, downloadUrl, true);
                copy.copy(input, output, 0, totalLength, (done, total) -> {
                    downloadedLength = done;
                    reportProgress(callback, done, total);
                });
            } finally {
                copy.close();
            }

            output.flush();
            output.close();
            output = null; // prevent double-close in finally

            long onDiskLen = file.length();
            Log.d(TAG, "execute: finished file=" + file.getAbsolutePath()
                    + " onDiskLen=" + onDiskLen
                    + " expected=" + totalLength
                    + " match=" + (totalLength <= 0 || onDiskLen == totalLength));

            String fileMime = request.getMimeType();
            if (FileUriHelper.isVideo(fileMime) || FileUriHelper.isImage(fileMime)) {
                callback.onImgResolved(file.getAbsolutePath());
            }

            callback.onFileSizeKnown(onDiskLen);
            callback.onStatusChanged(Download.FINISHED);

        } catch (IOException e) {
            if (stopped || context.isInterrupted()) {
                // A stop ends the request in flight with an exception: the
                // user's Finish or Delete, not a failure.
                Log.w(TAG, "execute: stopped at downloadedLength=" + downloadedLength);
                return;
            }
            int refused = FileCopy.status(e);
            if (refused > 0) {
                Log.w(TAG, "execute: the rest refused at " + downloadedLength + " status=" + refused);
                callback.onError(refused);
                return;
            }
            // Include the URL alongside the failure: "unexpected end of stream
            // at downloadedLength=1048576" is often a CDN truncating because
            // Referer is missing/wrong (see the makeRequest header log above).
            Log.e(TAG, "execute: IOException at downloadedLength=" + downloadedLength
                    + " url=" + (request != null ? request.getUrl() : null), e);
            throw e;
        } finally {
            closeQuietly(input, output, body, httpResponse);
            // User cancel (stop()/thread interrupt) mid-body: closeQuietly only
            // reset the HTTP/2 *stream*; the pooled *connection* survives, and a
            // server still pushing the rest of a large file traps OkHttp in a
            // DATA→RST_STREAM discard loop until the pool's 5-minute idle
            // eviction (see NetworkModule.evictIdleConnections()). The
            // connection went idle on the closes above, so evict it now.
            // Normal completion (neither flag set) never touches the pool.
            if (stopped || context.isInterrupted()) {
                NetworkModule.evictIdleConnections();
            }
        }
    }

    @Override
    public void stop() {
        Log.d(TAG, "stop: invoked at downloadedLength=" + downloadedLength
                + " by " + Thread.currentThread().getName(), new Throwable("stop trace"));
        stopped = true;
        FileCopy copy = mCopy;
        if (copy != null) {
            copy.stop();
        }
        Call call = mCall;
        if (call != null) {
            // A server that holds the answer back would hold the stop too.
            call.cancel();
        }
        // If we handed the download off to ffmpeg (manifest backstop), forward
        // the cancellation — DownloadRunnable only holds this strategy.
        DownloadStrategy delegate = mDelegate;
        if (delegate != null) {
            delegate.stop();
        }
    }

    private FileCopy copyOf(DownloadContext context, String url, boolean mayReopen) {
        Map<String, String> headers = new HashMap<>(context.getHeaders());
        headers.keySet().removeIf(SafeHeaders::isPartial);
        FileCopy copy = new FileCopy(context.getOkHttpClient(), headers, url, mayReopen);
        mCopy = copy;
        if (stopped) {
            copy.stop();
        }
        return copy;
    }

    /**
     * Whether the response body is actually an HLS/DASH manifest rather than a
     * progressive media file. Checks the Content-Type, then peeks the first bytes
     * (without consuming the body) for the unambiguous document signatures:
     * {@code #EXTM3U} (HLS master or media playlist) or an {@code <MPD>} XML root
     * (DASH). Ground-truth detection — independent of the URL's extension.
     */
    private static boolean looksLikeManifest(Response response) {
        String contentType = response.header("Content-Type", "");
        if (contentType != null) {
            String ct = contentType.toLowerCase(Locale.ROOT);
            if (ct.contains("mpegurl") || ct.contains("dash+xml")) {
                return true;
            }
        }
        String head;
        try {
            head = response.peekBody(2048).string();
        } catch (Exception e) {
            return false;
        }
        if (head == null) {
            return false;
        }
        String h = head.trim();
        if (h.startsWith("#EXTM3U")) {
            return true;
        }
        // DASH manifest: an XML document whose root element is <MPD …>.
        return h.startsWith("<") && h.contains("<MPD");
    }

    /**
     * Issue the request.
     *
     * <p>Previously this method mutated {@code context.getHeaders()} by
     * adding/removing the {@code Range} header in-place. That was a source
     * of bugs when the context was reused (e.g. on retry) — a stale Range
     * header could persist into a non-resume call. We now build a per-call
     * header map so the context stays untouched.
     *
     * <p>This method does NOT interpret status codes — it issues the request
     * and returns the response. All recovery lives in {@link #execute}:
     * <ul>
     *   <li>a fresh no-Range GET rejected 403/404/416 is retried ONCE with
     *       {@code Range: bytes=0-} ({@code forceRange}) — the range-REQUIRED
     *       endpoint;</li>
     *   <li>416 on a RESUME is asked again without the Range: the length then
     *       says whether the file is complete;</li>
     *   <li>200 on a resume means the server ignored the Range and is
     *       resending from byte 0, so the file is truncated and restarted.</li>
     * </ul>
     * A drop mid-body is {@link FileCopy}'s.
     */
    private Response makeRequest(DownloadContext context, String url, boolean isResume, boolean forceRange) throws IOException {
        OkHttpClient client = context.getOkHttpClient();

        // context.getHeaders() is the request GeckoView made, which for a player
        // is a part of the file (bytes=4068494-4358829, or "range" in a page's
        // own script): ofWhole drops that, or its slice would be saved as the file.
        Request.Builder builder = new Request.Builder()
                .url(url)
                .headers(SafeHeaders.ofWhole(context.getHeaders()));
        // Send a Range only when resuming — i.e. we already have bytes on disk,
        // or a previous pass in execute() came up short of Content-Length. A
        // FRESH download goes out with NO Range header: some servers require a
        // range, others reject or mis-handle one, so the safe, universal default
        // is a plain request, and execute() reacts to a short/aborted body by
        // re-requesting the remainder with a Range. (The inherited player Range
        // was already stripped above, so we never grab just the <video> slice.)
        if (downloadedLength > 0) {
            builder.header(BrowserHeaders.RANGES, "bytes=" + downloadedLength + "-");
            // The offsets are the file's, not those of a compressed copy.
            builder.header(BrowserHeaders.ACCEPT_ENCODING, "identity");
        } else if (forceRange) {
            // A fresh request the caller wants ranged: a server that rejected the
            // plain GET only serves ranged requests (see execute()'s range-retry).
            builder.header(BrowserHeaders.RANGES, "bytes=0-");
        }

        Call call = client.newCall(builder.build());
        mCall = call;
        if (stopped) {
            call.cancel();
        }
        Response response = call.execute();
        if (TRACE) {
            traceExchange(response, isResume, forceRange);
        }

        return response;
    }

    /**
     * Debug and diagnostic builds: one line per hop of the exchange, with the
     * headers as they LEFT the phone (the network request, after every
     * interceptor, so Host, a filled-in User-Agent and Accept-Encoding are in
     * it) and the answer. A redirect is its own hop. Cookie and authorization
     * values are never printed, only cookie names and a short hint of
     * tt_chain_token, enough to tell two tokens apart.
     */
    private static void traceExchange(Response response, boolean isResume, boolean forceRange) {
        ArrayList<Response> hops = new ArrayList<>();
        for (Response r = response; r != null; r = r.priorResponse()) {
            hops.add(0, r);
        }
        for (int i = 0; i < hops.size(); i++) {
            Response hop = hops.get(i);
            Response network = hop.networkResponse() != null ? hop.networkResponse() : hop;
            Log.d(TRACE_TAG, "hop " + (i + 1) + "/" + hops.size()
                    + " " + network.request().method() + " " + shortUrl(network.request().url().toString())
                    + " resume=" + isResume + " forceRange=" + forceRange
                    + " -> " + hop.code() + " " + hop.protocol()
                    + " sent=[" + describeHeaders(network.request().headers()) + "]"
                    + " got=[contentType=" + hop.header("Content-Type")
                    + " contentLength=" + hop.header("Content-Length")
                    + " contentRange=" + hop.header("Content-Range")
                    + " location=" + shortUrl(hop.header("Location"))
                    + " server=" + hop.header("Server") + "]");
        }
    }

    /** Every response header of a refused download, and the start of its body. */
    private static void traceRefusal(Response response) {
        StringBuilder headers = new StringBuilder();
        for (int i = 0; i < response.headers().size(); i++) {
            String name = response.headers().name(i);
            String value = name.equalsIgnoreCase("set-cookie")
                    ? "<" + response.headers().value(i).length() + " chars>"
                    : response.headers().value(i);
            headers.append(name).append('=').append(value).append("; ");
        }
        String bodyHead;
        try {
            bodyHead = response.peekBody(TRACE_BODY_BYTES).string().replace('\n', ' ');
        } catch (IOException | RuntimeException e) {
            bodyHead = "<unreadable: " + e.getMessage() + ">";
        }
        Log.w(TRACE_TAG, "refused " + response.code() + " " + shortUrl(response.request().url().toString())
                + " headers=[" + headers + "] body=" + bodyHead);
    }

    private static String describeHeaders(Headers headers) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < headers.size(); i++) {
            String name = headers.name(i);
            String value = headers.value(i);
            out.append(name).append('=');
            if (name.equalsIgnoreCase("cookie")) {
                out.append(cookieSummary(value));
            } else if (name.equalsIgnoreCase("authorization")) {
                out.append('<').append(value.length()).append(" chars>");
            } else {
                out.append(value);
            }
            out.append("; ");
        }
        return out.toString();
    }

    /** Cookie names, and tt_chain_token's length and first characters. */
    private static String cookieSummary(String cookie) {
        StringBuilder names = new StringBuilder("{");
        String chain = null;
        for (String part : cookie.split(";")) {
            int eq = part.indexOf('=');
            String name = (eq < 0 ? part : part.substring(0, eq)).trim();
            if (name.isEmpty()) {
                continue;
            }
            names.append(name).append(' ');
            if (eq >= 0 && name.equals("tt_chain_token")) {
                String value = part.substring(eq + 1).trim();
                chain = value.length() + " chars, " + value.substring(0, Math.min(6, value.length())) + "...";
            }
        }
        names.append('}');
        if (chain != null) {
            names.append(" tt_chain_token=").append(chain);
        }
        return names.toString();
    }

    /** The host, path and parameter names: the signature stays out of the log. */
    private static String shortUrl(String url) {
        if (url == null) {
            return null;
        }
        HttpUrl parsed = HttpUrl.parse(url);
        if (parsed == null) {
            return url.length() > 120 ? url.substring(0, 120) + "..." : url;
        }
        return parsed.host() + parsed.encodedPath() + " params=" + parsed.queryParameterNames()
                + (parsed.queryParameter("tk") != null ? " tk=" + parsed.queryParameter("tk") : "");
    }

    /**
     * A data: URL is its own bytes: decoded and written, no request made. The
     * row keeps only the URL's header (DownloadTask), so a retry arrives with
     * no payload and is told the file is gone rather than written empty.
     */
    private void handleDataUrl(DownloadContext downloadContext, String dataUrl, DownloadCallback callback) throws IOException {
        if (!DataUris.hasPayload(dataUrl)) {
            callback.onError(MessageHelper.FILE_NOT_FOUND);
            return;
        }
        byte[] data;
        try {
            data = DataUris.decode(dataUrl);
        } catch (IllegalArgumentException e) {
            Log.w(TAG, "handleDataUrl: payload is not the base64 it claims to be");
            callback.onError(MessageHelper.IOEXCEPTION);
            return;
        }

        // The engine named the file from the request; the URL's media type
        // decides the extension when the name carries another.
        File file = downloadContext.getOutputFile();
        String extension = FileUriHelper.getFileExtensionFromData(dataUrl);
        if (!TextUtils.isEmpty(extension)
                && !extension.equalsIgnoreCase(FilenameUtils.getExtension(file.getName()))) {
            file = new File(file.getParent(), FileUriHelper.baseNameOf(file.getName()) + "." + extension);
        }
        String resolvedPath = callback.onFilePathResolved(file.getAbsolutePath());
        file = new File(resolvedPath);

        try (FileOutputStream os = new FileOutputStream(file, false)) {
            os.write(data);
            os.flush();
        }

        callback.onFileSizeKnown(data.length);
        callback.onNameResolved(file.getName());
        callback.onMimeResolved(FileUriHelper.getMimeTypeFromFile(resolvedPath));
        callback.onStatusChanged(Download.FINISHED);
    }

    private void reportProgress(DownloadCallback callback, long downloaded, long total) {
        // Raw: DownloadTask.onProgress paces every report (one owner).
        int percent = total > 0 ? (int) ((downloaded * 100) / total) : 0;
        callback.onProgress(percent, downloaded, total);
    }

    private static boolean isIcyStream(Response response) {
        for (int i = 0; i < response.headers().size(); i++) {
            if (response.headers().name(i).toLowerCase(Locale.ROOT).startsWith("icy-")) return true;
        }
        return false;
    }

    private static void closeQuietly(InputStream in, OutputStream out, ResponseBody body, Response response) {
        try { if (in != null) in.close(); } catch (IOException ignored) {}
        // Separate try blocks: if flush() throws (disk full mid-write — exactly
        // when this finally matters), the previous single-try variant skipped
        // close() and leaked the underlying FileOutputStream's file descriptor
        // until GC finalised it.
        try { if (out != null) out.flush(); } catch (IOException ignored) {}
        try { if (out != null) out.close(); } catch (IOException ignored) {}
        if (body != null) body.close();
        if (response != null) response.close();
    }
}