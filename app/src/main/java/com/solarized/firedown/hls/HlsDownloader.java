package com.solarized.firedown.hls;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.muxer.Mp4Muxer;
import androidx.media3.muxer.SeekableMuxerOutput;

import com.solarized.firedown.okhttp.SafeHeaders;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;

/**
 * Downloads a finished (VOD) HLS media playlist into one MP4 with no FFmpeg:
 * the playlist and every segment come over the app's OkHttp client with the
 * capture's headers, AES-128 segments are decrypted with javax.crypto, and
 * {@link HlsRemuxer} writes the MP4 through Media3's extractors and muxer.
 *
 * <p>What it refuses, before writing anything, with
 * {@link HlsUnsupportedException}: a master playlist, a live playlist, a key
 * method other than NONE or AES-128, a codec the MP4 writer does not take, a
 * segment that is neither MPEG-TS nor fragmented MP4. The caller then hands
 * the stream to FFmpeg. Once the first sample is written the download is
 * committed: a later failure is an {@link IOException}.
 *
 * <p>The AES key of each URI is fetched once and kept for the download (a
 * single-use key, as niconico serves, works because it is never asked for
 * twice). A segment is retried on a network error, a 5xx or a 429, three
 * times with backoff; another 4xx ends the download.
 *
 * <p>Not thread-safe except {@link #stop()}, which any thread may call.
 */
@OptIn(markerClass = UnstableApi.class)
public final class HlsDownloader {

    /** Progress: media time downloaded against the playlist's duration. */
    public interface Listener {
        void onProgress(long doneUs, long totalUs, long bytes);
    }

    /** How the download ended. */
    public static final class Result {
        public final boolean stopped;
        public final long durationUs;
        public final long samples;

        Result(boolean stopped, long durationUs, long samples) {
            this.stopped = stopped;
            this.durationUs = durationUs;
            this.samples = samples;
        }
    }

    static final int MAX_ATTEMPTS = 4;
    /** A segment larger than this is not an HLS segment worth holding in memory. */
    static final long MAX_SEGMENT_BYTES = 256L * 1024 * 1024;
    static final long MAX_PLAYLIST_BYTES = 16L * 1024 * 1024;
    /** Backoff before retry n (1-based), ms. Mutable for the harness. */
    static long backoffBaseMs = 1000;

    private final OkHttpClient client;
    private final Map<String, String> headers;
    private final Map<String, byte[]> keys = new HashMap<>();
    @Nullable private String lastInitKey;
    @Nullable private byte[] lastInit;

    private volatile boolean stopped;
    @Nullable private volatile Call currentCall;

    public HlsDownloader(OkHttpClient client, Map<String, String> headers) {
        this.client = client;
        this.headers = headers;
    }

    /** Stops the download: the current request is cancelled, and what was written is kept. */
    public void stop() {
        stopped = true;
        Call c = currentCall;
        if (c != null) {
            c.cancel();
        }
    }

    /**
     * Fetches and checks the playlist. Throws {@link HlsUnsupportedException}
     * for a shape this path does not take.
     */
    public HlsMediaPlaylist load(String playlistUrl) throws IOException, HlsUnsupportedException {
        HttpUrl url = HttpUrl.parse(playlistUrl);
        if (url == null) {
            throw new HlsUnsupportedException("not an http(s) URL");
        }
        Fetched f = fetch(url, -1, -1, MAX_PLAYLIST_BYTES);
        String text = new String(f.bytes, StandardCharsets.UTF_8);
        HlsMediaPlaylist playlist;
        try {
            playlist = HlsMediaPlaylist.parse(text, f.url);
        } catch (IllegalArgumentException e) {
            throw new HlsUnsupportedException("not an HLS playlist: " + e.getMessage());
        }
        if (playlist.master) {
            throw new HlsUnsupportedException("master playlist");
        }
        if (!playlist.isFinished()) {
            throw new HlsUnsupportedException("live playlist");
        }
        if (playlist.segments.isEmpty()) {
            throw new HlsUnsupportedException("no segments");
        }
        String method = playlist.unsupportedKeyMethod();
        if (method != null) {
            throw new HlsUnsupportedException("key method " + method);
        }
        return playlist;
    }

    /**
     * Downloads {@code playlist} into {@code output} (created or replaced).
     * On {@link HlsUnsupportedException} the output is deleted.
     */
    public Result download(HlsMediaPlaylist playlist, File output, @Nullable Listener listener)
            throws IOException, HlsUnsupportedException {
        Mp4Muxer muxer;
        try {
            muxer = new Mp4Muxer.Builder(SeekableMuxerOutput.of(output.getAbsolutePath()))
                    .setAttemptStreamableOutputEnabled(true)
                    .build();
        } catch (FileNotFoundException e) {
            throw new IOException("cannot open " + output, e);
        }
        HlsRemuxer remuxer = new HlsRemuxer(muxer);
        long bytes = 0;
        boolean ok = false;
        try {
            for (HlsMediaPlaylist.Segment seg : playlist.segments) {
                if (stopped) {
                    break;
                }
                byte[] init = null;
                if (seg.init != null) {
                    init = initSection(seg);
                }
                HttpUrl url = HttpUrl.parse(seg.uri);
                if (url == null) {
                    throw new IOException("bad segment URL");
                }
                Fetched f;
                try {
                    f = fetch(url, seg.byteOffset, seg.byteLength, MAX_SEGMENT_BYTES);
                } catch (IOException e) {
                    if (stopped) {
                        break;
                    }
                    throw e;
                }
                byte[] data = f.bytes;
                if (seg.isEncrypted()) {
                    data = decrypt(data, seg);
                }
                bytes += data.length;
                try {
                    remuxer.feed(data, init, seg.discontinuitySequence, seg.startUs);
                } catch (HlsUnsupportedException e) {
                    if (remuxer.samplesWritten() > 0) {
                        // Committed: half a file in Java and the rest in FFmpeg
                        // would be two different files.
                        throw new IOException("unsupported after start: " + e.getMessage(), e);
                    }
                    throw e;
                }
                if (listener != null) {
                    listener.onProgress(seg.startUs + seg.durationUs, playlist.durationUs, bytes);
                }
            }
            if (remuxer.samplesWritten() == 0 && !stopped) {
                throw new HlsUnsupportedException("no audio or video track");
            }
            remuxer.close();
            ok = true;
            return new Result(stopped, remuxer.writtenEndUs(), remuxer.samplesWritten());
        } catch (HlsUnsupportedException e) {
            closeQuietly(remuxer);
            ok = true;
            if (!output.delete() && output.exists()) {
                throw new IOException("cannot delete " + output, e);
            }
            throw e;
        } finally {
            if (!ok) {
                closeQuietly(remuxer);
            }
        }
    }

    private static void closeQuietly(HlsRemuxer remuxer) {
        try {
            remuxer.close();
        } catch (IOException | RuntimeException ignored) {
            // The output is being thrown away, or the error being thrown wins.
        }
    }

    private byte[] initSection(HlsMediaPlaylist.Segment seg) throws IOException {
        HlsMediaPlaylist.InitSection init = seg.init;
        String id = init.uri + "@" + init.offset + ":" + init.length
                + (seg.isEncrypted() ? "#" + seg.key.uri + "#" + seg.mediaSequence : "");
        if (id.equals(lastInitKey) && lastInit != null) {
            return lastInit;
        }
        HttpUrl url = HttpUrl.parse(init.uri);
        if (url == null) {
            throw new IOException("bad init URL");
        }
        long offset = init.length >= 0 ? init.offset : (init.offset > 0 ? init.offset : -1);
        byte[] data = fetch(url, offset, init.length, MAX_SEGMENT_BYTES).bytes;
        if (seg.isEncrypted()) {
            data = decrypt(data, seg);
        }
        lastInitKey = id;
        lastInit = data;
        return data;
    }

    private byte[] decrypt(byte[] data, HlsMediaPlaylist.Segment seg) throws IOException {
        HlsMediaPlaylist.Key key = seg.key;
        if (key == null || key.uri == null) {
            throw new IOException("AES-128 segment without a key URI");
        }
        byte[] k = keys.get(key.uri);
        if (k == null) {
            HttpUrl url = HttpUrl.parse(key.uri);
            if (url == null) {
                throw new IOException("bad key URL");
            }
            k = fetch(url, -1, -1, 1024).bytes;
            if (k.length != 16) {
                throw new IOException("AES key is " + k.length + " bytes, not 16");
            }
            keys.put(key.uri, k);
        }
        byte[] iv = key.iv != null ? key.iv : sequenceIv(seg.mediaSequence);
        try {
            Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(k, "AES"), new IvParameterSpec(iv));
            return c.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IOException("AES-128 decrypt failed", e);
        }
    }

    /** RFC 8216 5.2: the IV is the media sequence number as a 128-bit big-endian integer. */
    static byte[] sequenceIv(long sequence) {
        return ByteBuffer.allocate(16).putLong(0).putLong(sequence).array();
    }

    private static final class Fetched {
        final byte[] bytes;
        final HttpUrl url;

        Fetched(byte[] bytes, HttpUrl url) {
            this.bytes = bytes;
            this.url = url;
        }
    }

    /**
     * GET with the capture's headers, a Range for a byte range, retries for
     * transient failures. {@code offset} -1 = no Range; {@code length} -1 =
     * to the end.
     */
    private Fetched fetch(HttpUrl url, long offset, long length, long max) throws IOException {
        IOException last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            if (stopped) {
                throw new InterruptedIOException("stopped");
            }
            Request.Builder rb = new Request.Builder().url(url).headers(SafeHeaders.of(headers));
            if (offset >= 0) {
                String end = length >= 0 ? String.valueOf(offset + length - 1) : "";
                rb.header("Range", "bytes=" + offset + "-" + end);
            }
            Call call = client.newCall(rb.build());
            currentCall = call;
            try (Response r = call.execute()) {
                int code = r.code();
                if (code == 429 || code >= 500) {
                    last = new IOException("HTTP " + code + " for " + url);
                } else if (code < 200 || code >= 300) {
                    throw new HttpStatusException(code, url);
                } else {
                    ResponseBody body = r.body();
                    long declared = body.contentLength();
                    if (declared > max) {
                        throw new IOException("response too large: " + declared);
                    }
                    byte[] bytes = readCapped(body, max);
                    if (offset >= 0 && code == 200) {
                        // Range ignored: cut the slice out of the whole resource.
                        bytes = slice(bytes, offset, length);
                    } else if (offset >= 0 && code == 206 && rangeStart(r) != offset) {
                        throw new IOException("206 for another range: " + r.header("Content-Range"));
                    } else if (offset >= 0 && length >= 0 && bytes.length > length) {
                        bytes = Arrays.copyOf(bytes, (int) length);
                    }
                    return new Fetched(bytes, r.request().url());
                }
            } catch (HttpStatusException e) {
                throw e;
            } catch (IOException e) {
                if (stopped) {
                    throw new InterruptedIOException("stopped");
                }
                last = e;
            } finally {
                currentCall = null;
            }
            if (attempt < MAX_ATTEMPTS) {
                sleepBackoff(attempt);
            }
        }
        throw last != null ? last : new IOException("fetch failed");
    }

    private void sleepBackoff(int attempt) throws IOException {
        long until = System.currentTimeMillis() + backoffBaseMs * (1L << (attempt - 1));
        while (System.currentTimeMillis() < until) {
            if (stopped) {
                throw new InterruptedIOException("stopped");
            }
            try {
                Thread.sleep(Math.min(100, Math.max(1, until - System.currentTimeMillis())));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("interrupted");
            }
        }
    }

    private static byte[] readCapped(ResponseBody body, long max) throws IOException {
        BufferedSource src = body.source();
        Buffer buf = new Buffer();
        while (src.read(buf, 64 * 1024) != -1) {
            if (buf.size() > max) {
                throw new IOException("response over " + max + " bytes");
            }
        }
        return buf.readByteArray();
    }

    /** The first byte of a 206's Content-Range, or -1. */
    static long rangeStart(Response r) {
        String cr = r.header("Content-Range");
        if (cr == null) {
            return -1;
        }
        int sp = cr.indexOf(' ');
        int dash = cr.indexOf('-');
        if (sp < 0 || dash < sp) {
            return -1;
        }
        try {
            return Long.parseLong(cr.substring(sp + 1, dash).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static byte[] slice(byte[] all, long offset, long length) throws IOException {
        if (offset > all.length) {
            throw new IOException("byte range past the resource");
        }
        int from = (int) offset;
        int to = length >= 0 ? (int) Math.min(all.length, offset + length) : all.length;
        return Arrays.copyOfRange(all, from, to);
    }

    /** A refused request that a retry would not change. */
    public static final class HttpStatusException extends IOException {
        public final int code;

        HttpStatusException(int code, HttpUrl url) {
            super("HTTP " + code + " for " + url);
            this.code = code;
        }
    }
}
