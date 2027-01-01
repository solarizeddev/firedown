package com.solarized.firedown.hls;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.DataReader;
import androidx.media3.common.util.UnstableApi;

import com.solarized.firedown.okhttp.SafeHeaders;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.Map;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * A whole file over HTTP as a Media3 {@link DataReader}, streamed: the
 * extractor's seeks become Range requests at that offset, and a connection
 * that drops mid-body is opened again from the byte it stopped at (up to
 * what {@link Patience} allows without a byte of progress).
 *
 * <p>A server that answers a ranged request with a 200 is read from the start
 * and skipped up to the offset (a seek back then costs the bytes before it).
 *
 * <p>Single-threaded except {@link #stop()}.
 */
@OptIn(markerClass = UnstableApi.class)
final class HttpReader implements TrackBytes {

    private final OkHttpClient client;
    /** A drop ends the reading instead of being opened again. */
    private boolean endOnDrop;
    private final Map<String, String> headers;
    private final String url;

    @Nullable private Response response;
    @Nullable private InputStream body;
    @Nullable private volatile Call call;
    private long position;
    /** The file's length, from Content-Range or Content-Length; C.LENGTH_UNSET until known. */
    private long length = C.LENGTH_UNSET;
    private long bytesRead;
    /** Bytes a Range-ignoring server sent before the offset (read through, never handed out). */
    private long skipped;
    /** Requests made (the probe's budget checks). */
    private int requests;
    /** Where the last response came from, after redirects. */
    @Nullable private String finalUrl;
    private volatile boolean stopped;
    private volatile boolean waitOutages;
    /** The most a 200 to a ranged request may be read through to reach its offset. */
    private long maxSkip = Long.MAX_VALUE;
    /** {@link System#nanoTime()} past which every call throws (the probe's deadline); 0 for none. */
    private volatile long deadline;

    HttpReader(OkHttpClient client, Map<String, String> headers, String url) {
        this.client = client;
        this.headers = headers;
        this.url = url;
    }

    /** A sample has been written: giving up now costs the file (see {@link Patience}). */
    @Override
    public void waitOutages() {
        waitOutages = true;
    }

    /** A live stream: opened again it would go on elsewhere, so a drop is its end. */
    void endOnDrop() {
        endOnDrop = true;
    }

    /** Opens at {@code offset}, retrying a failed connect with backoff. */
    @Override
    public void open(long offset) throws IOException {
        closeBody();
        position = offset;
        Patience patience = new Patience(waitOutages, this::ended);
        while (true) {
            checkRunning();
            try {
                connect(offset);
                return;
            } catch (HlsDownloader.HttpStatusException | RangeIgnoredException e) {
                // An answer, not an outage: asking again gets the same one.
                throw e;
            } catch (IOException e) {
                if (stopped) {
                    throw new InterruptedIOException("stopped");
                }
                patience.failed(e);
            }
        }
    }

    /** Positions the reader at {@code offset} (the end of the file) with no request. */
    @Override
    public void parkAt(long offset) {
        closeBody();
        position = offset;
    }

    private void connect(long offset) throws IOException {
        try {
            connect(offset, offset > 0);
        } catch (HlsDownloader.HttpStatusException e) {
            if (offset == 0 && (e.code == 403 || e.code == 404 || e.code == 416)) {
                // Some streaming endpoints serve only ranged requests (the
                // browser sends Range: bytes=0-): asked once more with it, as
                // the app's other HTTP paths do.
                connect(0, true);
                return;
            }
            throw e;
        }
    }

    private void connect(long offset, boolean ranged) throws IOException {
        Request.Builder rb = new Request.Builder().url(url).headers(SafeHeaders.of(headers))
                .tag(EngineRequest.class, EngineRequest.INSTANCE);
        if (ranged) {
            rb.header("Range", "bytes=" + offset + "-");
        }
        rb.header("Accept-Encoding", "identity");
        Call c = client.newCall(rb.build());
        call = c;
        requests++;
        if (stopped) {
            c.cancel();
        }
        Response r = c.execute();
        boolean kept = false;
        try {
            accept(r, offset);
            kept = true;
        } finally {
            if (!kept) {
                r.close();
            }
        }
    }

    private void accept(Response r, long offset) throws IOException {
        int code = r.code();
        if (code == 429 || code >= 500) {
            throw new IOException("HTTP " + code + " for " + url);
        }
        if (code < 200 || code >= 300) {
            throw new HlsDownloader.HttpStatusException(code, r.request().url());
        }
        ResponseBody b = r.body();
        InputStream in = b.byteStream();
        if (code == 206) {
            long start = HlsDownloader.rangeStart(r);
            if (start != offset && (start >= 0 || offset > 0)) {
                // Another range, or (mid-file) no Content-Range to say which bytes these are.
                throw new IOException("206 for another range: " + r.header("Content-Range"));
            }
            long total = rangeTotal(r.header("Content-Range"));
            if (total > 0) {
                length = total;
            }
        } else {
            // A 200: the whole file. Skip to the offset (Range ignored).
            if (b.contentLength() > 0) {
                length = b.contentLength();
            }
            if (offset > maxSkip) {
                r.close();
                throw new RangeIgnoredException(offset);
            }
            long skip = offset;
            while (skip > 0) {
                if (ended()) {
                    r.close();
                    checkRunning();
                }
                long n = in.skip(Math.min(skip, 1 << 16));
                if (n <= 0) {
                    if (in.read() < 0) {
                        r.close();
                        throw new IOException("file shorter than offset " + offset);
                    }
                    n = 1;
                }
                skip -= n;
                skipped += n;
            }
        }
        response = r;
        body = in;
        finalUrl = r.request().url().toString();
    }

    /**
     * Thrown when a server ignores Range and reaching the offset would read
     * more than {@link #setMaxSkip} allows (the probe's budget).
     */
    static final class RangeIgnoredException extends IOException {
        RangeIgnoredException(long offset) {
            super("Range ignored, offset " + offset);
        }
    }

    /** Every call after {@code nanoTime} (a {@link System#nanoTime()} value) throws. */
    void setDeadline(long nanoTime) {
        deadline = nanoTime == 0 ? 1 : nanoTime;
    }

    private boolean ended() {
        long d = deadline;
        return stopped || (d != 0 && System.nanoTime() - d > 0);
    }

    private void checkRunning() throws InterruptedIOException {
        if (stopped) {
            throw new InterruptedIOException("stopped");
        }
        long d = deadline;
        if (d != 0 && System.nanoTime() - d > 0) {
            throw new InterruptedIOException("deadline");
        }
    }

    /** The URL asked for (before redirects). */
    String url() {
        return url;
    }

    /** Caps how far a Range-ignoring 200 is read through to reach an offset. */
    void setMaxSkip(long maxSkip) {
        this.maxSkip = maxSkip;
    }

    /** Bytes read through to reach offsets a server would not range to. */
    long skipped() {
        return skipped;
    }

    /** Requests made so far. */
    int requests() {
        return requests;
    }

    /** The URL the last response came from (after redirects), else the one asked. */
    String finalUrl() {
        return finalUrl != null ? finalUrl : url;
    }

    /** A header of the answer being read, or null. */
    @Nullable
    String header(String name) {
        Response r = response;
        return r != null ? r.header(name) : null;
    }

    @Override
    public long position() {
        return position;
    }

    @Override
    public long length() {
        return length;
    }

    @Override
    public long bytesRead() {
        return bytesRead;
    }

    @Override
    public TrackBytes another() {
        return new HttpReader(client, headers, url);
    }

    @Override
    public int read(byte[] buffer, int offset, int len) throws IOException {
        if (len == 0) {
            return 0;
        }
        if (length != C.LENGTH_UNSET && position >= length) {
            return C.RESULT_END_OF_INPUT;
        }
        Patience patience = new Patience(waitOutages, this::ended);
        while (true) {
            checkRunning();
            try {
                if (body == null) {
                    // One connect per attempt: this loop is the retry.
                    closeBody();
                    connect(position);
                }
                int n = body.read(buffer, offset, len);
                if (n < 0) {
                    if (length == C.LENGTH_UNSET || position >= length) {
                        return C.RESULT_END_OF_INPUT;
                    }
                    // Ended before the length it announced: open again here.
                    throw new IOException("body ended at " + position + " of " + length);
                }
                position += n;
                bytesRead += n;
                return n;
            } catch (HlsDownloader.HttpStatusException | RangeIgnoredException e) {
                // An answer, not an outage: asking again gets the same one.
                throw e;
            } catch (IOException e) {
                if (stopped) {
                    throw new InterruptedIOException("stopped");
                }
                closeBody();
                if (endOnDrop) {
                    throw new IOException("live stream dropped: " + e.getMessage(), e);
                }
                patience.failed(e);
            }
        }
    }

    @Override
    public void stop() {
        stopped = true;
        Call c = call;
        if (c != null) {
            c.cancel();
        }
    }

    private void closeBody() {
        Response r = response;
        response = null;
        body = null;
        if (r != null) {
            r.close();
        }
    }

    @Override
    public void close() {
        closeBody();
    }

    /** The total after the slash of a Content-Range, or -1. */
    static long rangeTotal(@Nullable String cr) {
        if (cr == null) {
            return -1;
        }
        int slash = cr.lastIndexOf('/');
        if (slash < 0) {
            return -1;
        }
        try {
            return Long.parseLong(cr.substring(slash + 1).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
