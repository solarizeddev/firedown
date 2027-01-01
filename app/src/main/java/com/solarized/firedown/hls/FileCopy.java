package com.solarized.firedown.hls;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.util.Map;

import okhttp3.OkHttpClient;
import okhttp3.Response;

/**
 * The bytes of a file copied as served: the first answer's body, then, each
 * time it stops short, the rest from where it stopped ({@link HttpReader}: a
 * Range request whose answer must start there, an outage waited out as
 * {@link Patience} says). It ends with every byte written or an exception,
 * never short.
 *
 * <p>One use, one thread, except {@link #stop()}.
 */
@OptIn(markerClass = UnstableApi.class)
public final class FileCopy {

    /** Told after every write: bytes in the file, its length (-1 when unknown). */
    public interface Progress {
        void onProgress(long done, long total);
    }

    /** The server's file is another one than the one being copied (its length changed). */
    public static final class ChangedException extends IOException {
        ChangedException(long was, long is) {
            super("the file changed: " + was + " bytes, now " + is);
        }
    }

    private static final int BUFFER = 64 << 10;

    private final HttpReader rest;
    private final boolean mayReopen;
    private volatile boolean stopped;

    /** {@code mayReopen} false: a live stream, where a drop cannot be taken up again. */
    public FileCopy(OkHttpClient client, Map<String, String> headers, String url, boolean mayReopen) {
        rest = new HttpReader(client, headers, url);
        rest.waitOutages();
        this.mayReopen = mayReopen;
    }

    /**
     * Writes {@code first} (the file from byte {@code from} on) and whatever it
     * lacks. {@code total}: the whole file's length, or -1 when the server did
     * not say: the body's clean end is then the file's.
     *
     * @return the file's length
     * @throws HlsDownloader.HttpStatusException as an IOException with {@link #status}
     */
    public long copy(InputStream first, OutputStream out, long from, long total, Progress progress)
            throws IOException {
        byte[] buf = new byte[BUFFER];
        long done = from;
        IOException drop = null;
        while (true) {
            checkRunning();
            int n;
            try {
                n = first.read(buf);
            } catch (IOException e) {
                drop = e;
                break;
            }
            if (n < 0) {
                break;
            }
            // Outside the try: a full disk is no reason to ask the server again.
            out.write(buf, 0, n);
            done += n;
            progress.onProgress(done, total);
        }
        checkRunning();
        if (drop == null && total < 0 || total >= 0 && done >= total) {
            return done;
        }
        if (!mayReopen) {
            throw drop != null ? drop : new IOException("ended at " + done + " of " + total);
        }
        if (total < 0) {
            // No length was stated: only a server that can say where the rest
            // begins is asked; a 200 would be the stream from its start, or anew.
            rest.setMaxSkip(0);
        }
        try {
            rest.open(done);
        } catch (HttpReader.RangeIgnoredException e) {
            throw drop;
        } catch (HttpReader.ShorterException e) {
            throw total < 0 ? drop : new ChangedException(total, e.length);
        }
        while (true) {
            checkRunning();
            if (rest.length() != C.LENGTH_UNSET && total >= 0 && rest.length() != total) {
                throw new ChangedException(total, rest.length());
            }
            if (total < 0) {
                total = rest.length() != C.LENGTH_UNSET ? rest.length() : -1;
            }
            int n;
            try {
                n = rest.read(buf, 0, buf.length);
            } catch (HttpReader.ShorterException e) {
                throw total < 0 ? e : new ChangedException(total, e.length);
            }
            if (n < 0) {
                break;
            }
            // The read may have opened the file again: its length is checked before its bytes count.
            if (rest.length() != C.LENGTH_UNSET && total >= 0 && rest.length() != total) {
                throw new ChangedException(total, rest.length());
            }
            out.write(buf, 0, n);
            done += n;
            progress.onProgress(done, total);
        }
        checkRunning();
        if (total >= 0 && done < total) {
            throw new IOException("ended at " + done + " of " + total);
        }
        return done;
    }

    /** Ends the copy, a request in flight included, from any thread. */
    public void stop() {
        stopped = true;
        rest.stop();
    }

    public void close() {
        rest.close();
    }

    /** The HTTP status a failed copy's server answered, or 0. */
    public static int status(IOException e) {
        return e instanceof HlsDownloader.HttpStatusException ? ((HlsDownloader.HttpStatusException) e).code : 0;
    }

    /**
     * Whether an answer to "the rest from {@code offset}" is not that: another
     * range, or a 416 from a file shorter than what is on disk. What is there
     * is then not this file's beginning.
     */
    public static boolean isOfAnotherFile(Response r, long offset) {
        if (r.code() == 206) {
            long start = HlsDownloader.rangeStart(r);
            // One that does not say which bytes it holds is not taken for the rest.
            return start != offset;
        }
        long total = total(r);
        return r.code() == 416 && total >= 0 && total < offset;
    }

    /** Whether an answer to a request for the whole file is a later part of it. */
    public static boolean startsLater(Response r) {
        return r.code() == 206 && HlsDownloader.rangeStart(r) > 0;
    }

    /** The whole file's length as a 206 or 416 states it, or -1. */
    public static long total(Response r) {
        return total(r.header("Content-Range"));
    }

    private static long total(@Nullable String contentRange) {
        return HttpReader.rangeTotal(contentRange);
    }

    private void checkRunning() throws InterruptedIOException {
        if (stopped) {
            throw new InterruptedIOException("stopped");
        }
    }
}
