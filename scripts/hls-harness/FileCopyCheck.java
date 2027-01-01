import com.solarized.firedown.hls.FileCopy;
import com.solarized.firedown.hls.HlsDownloader;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;

/**
 * A plain file's copy (FileCopy, what HttpDownloadStrategy writes through)
 * against a server that drops, goes away, answers the wrong range, serves
 * pieces, ignores Range, or has another file by now: every byte, once, in
 * place, or an error; never a short file reported whole.
 */
final class FileCopyCheck {

    private FileCopyCheck() {}

    /** What the server does with its n-th request (0-based) for bytes from {@code start}. */
    interface Script {
        void answer(int n, int start, boolean ranged, Out out) throws IOException;
    }

    static final class Out {
        final OutputStream out;

        Out(OutputStream out) {
            this.out = out;
        }

        void head(int status, String... headers) throws IOException {
            StringBuilder b = new StringBuilder("HTTP/1.1 " + status + " X\r\nConnection: close\r\n");
            for (String h : headers) b.append(h).append("\r\n");
            out.write(b.append("\r\n").toString().getBytes(StandardCharsets.US_ASCII));
        }

        /** {@code [from, to)} of {@code f} of a promised {@code [from, end)}. */
        void range(byte[] f, int from, int end, int to) throws IOException {
            head(206, "Content-Length: " + (end - from),
                    "Content-Range: bytes " + from + "-" + (end - 1) + "/" + f.length);
            out.write(f, from, to - from);
        }

        void whole(byte[] f, int to) throws IOException {
            head(200, "Content-Length: " + f.length);
            out.write(f, 0, to);
        }
    }

    static final class Server implements AutoCloseable {
        final Script script;
        final List<Integer> starts = Collections.synchronizedList(new ArrayList<>());
        final int port;
        private volatile ServerSocket socket;

        Server(Script script) throws IOException {
            this.script = script;
            socket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            port = socket.getLocalPort();
            listen(socket);
        }

        private void listen(ServerSocket s) {
            Thread t = new Thread(() -> {
                while (!s.isClosed()) {
                    try (Socket c = s.accept()) {
                        serve(c);
                    } catch (IOException e) {
                        // The client or the test closed it.
                    }
                }
            });
            t.setDaemon(true);
            t.start();
        }

        /** Nobody listens for {@code ms}: what a phone with no network sees. */
        void away(long ms) throws IOException {
            socket.close();
            Thread t = new Thread(() -> {
                try {
                    Thread.sleep(ms);
                    ServerSocket s = new ServerSocket();
                    s.setReuseAddress(true);
                    s.bind(new InetSocketAddress("127.0.0.1", port));
                    socket = s;
                    listen(s);
                } catch (IOException | InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            });
            t.setDaemon(true);
            t.start();
        }

        private void serve(Socket c) throws IOException {
            InputStream in = c.getInputStream();
            StringBuilder b = new StringBuilder();
            int ch;
            while (b.indexOf("\r\n\r\n") < 0 && (ch = in.read()) >= 0) b.append((char) ch);
            int start = 0;
            boolean ranged = false;
            for (String line : b.toString().split("\r\n")) {
                if (line.toLowerCase().startsWith("range: bytes=")) {
                    ranged = true;
                    start = Integer.parseInt(line.substring(13, line.indexOf('-', 13)));
                }
            }
            int n;
            synchronized (starts) {
                n = starts.size();
                starts.add(ranged ? start : -1);
            }
            script.answer(n, start, ranged, new Out(c.getOutputStream()));
            c.getOutputStream().flush();
        }

        String url() {
            return "http://127.0.0.1:" + port + "/film.mp4";
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    static final class Got {
        byte[] bytes;
        long length = -1;
        IOException error;
        long ms;
        long lastDone;
        long lastTotal;
    }

    private static final OkHttpClient CLIENT = new OkHttpClient();
    private static final byte[] FILE = new byte[3_000_000];

    /** As the strategy does it: a plain GET (or the rest by Range), then the copy. */
    static Got get(Server s, byte[] onDisk, boolean mayReopen, FileCopy[] running) throws IOException {
        Got g = new Got();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(onDisk);
        long t0 = System.nanoTime();
        Request.Builder rb = new Request.Builder().url(s.url()).header("Accept-Encoding", "identity");
        if (onDisk.length > 0) rb.header("Range", "bytes=" + onDisk.length + "-");
        FileCopy copy = new FileCopy(CLIENT, new HashMap<>(), s.url(), mayReopen);
        if (running != null) running[0] = copy;
        try (Response r = CLIENT.newCall(rb.build()).execute()) {
            long total = r.code() == 206 && FileCopy.total(r) >= 0 ? FileCopy.total(r)
                    : r.body().contentLength() >= 0 ? r.body().contentLength() + onDisk.length : -1;
            g.length = copy.copy(r.body().byteStream(), out, onDisk.length, total, (done, all) -> {
                g.lastDone = done;
                g.lastTotal = all;
            });
        } catch (IOException e) {
            g.error = e;
        } finally {
            copy.close();
        }
        g.ms = (System.nanoTime() - t0) / 1_000_000;
        g.bytes = out.toByteArray();
        return g;
    }

    static boolean whole(Got g) {
        return g.error == null && g.length == FILE.length && Arrays.equals(g.bytes, FILE);
    }

    static boolean prefix(Got g) {
        return g.bytes.length < FILE.length && Arrays.equals(g.bytes, Arrays.copyOf(FILE, g.bytes.length));
    }

    static void run() throws Exception {
        HlsHarness.section("plain file: Content-Range and retries");
        new Random(7).nextBytes(FILE);
        int n = FILE.length;
        byte[] none = new byte[0];
        HlsHarness.setStatic("backoffBaseMs", 50);
        HlsHarness.patience(20_000);

        // Dropped four times, each time further on.
        try (Server s = new Server((i, start, ranged, o) -> {
            int to = i < 4 ? start + 500_003 : n;
            if (ranged) o.range(FILE, start, n, to);
            else o.whole(FILE, to);
        })) {
            Got g = get(s, none, true, null);
            HlsHarness.check("four drops: the same bytes, each time from where it stopped (" + s.starts + ", "
                    + g.error + ")", whole(g) && s.starts.size() == 5 && s.starts.get(1) > 0
                    && s.starts.get(1) <= 500_003 && g.lastDone == n && g.lastTotal == n);
        }

        // The network away for 3 s in the middle, then back.
        Server[] self = new Server[1];
        try (Server s = new Server((i, start, ranged, o) -> {
            if (i == 0) {
                o.whole(FILE, 1_000_000);
                o.out.flush();
                self[0].away(3000);
            } else {
                o.range(FILE, start, n, n);
            }
        })) {
            self[0] = s;
            Got g = get(s, none, true, null);
            HlsHarness.check("no network for 3 s: waited out, the same bytes (" + g.ms + " ms, " + g.error + ")",
                    whole(g) && g.ms >= 2900);
        }

        // Away for good: an error once the patience is over, the partial a true beginning.
        HlsHarness.patience(1500);
        try (Server s = new Server((i, start, ranged, o) -> {
            o.whole(FILE, 1_000_000);
            o.out.flush();
            self[0].away(600_000);
        })) {
            self[0] = s;
            Got g = get(s, none, true, null);
            HlsHarness.check("away for good: an error after the patience, what came is kept (" + g.ms + " ms, "
                    + g.bytes.length + " bytes, " + g.error + ")", g.error != null && g.ms >= 1400 && g.ms < 15_000
                    && prefix(g) && g.bytes.length > 0);
        }
        HlsHarness.patience(20_000);

        // A 206 for other bytes than asked, twice; and one that does not say which.
        try (Server s = new Server((i, start, ranged, o) -> {
            if (i == 0) o.whole(FILE, 900_000);
            else if (i == 1) o.range(FILE, 0, n, n);
            else if (i == 2) o.range(FILE, start + 10, n, n);
            else if (i == 3) {
                o.head(206, "Content-Length: " + n);
                o.out.write(FILE);
            } else o.range(FILE, start, n, n);
        })) {
            Got g = get(s, none, true, null);
            HlsHarness.check("a 206 for other bytes is never written (" + s.starts.size() + " requests, " + g.error
                    + ")", whole(g) && s.starts.size() == 5);
        }

        // Pieces: every answer a whole 206 of 100 KB. No waiting between them.
        HlsHarness.setStatic("backoffBaseMs", 1000);
        try (Server s = new Server((i, start, ranged, o) -> {
            int end = Math.min(n, start + 100_000);
            o.range(FILE, start, end, end);
        })) {
            byte[] first = Arrays.copyOf(FILE, 50);
            Got g = get(s, first, true, null);
            HlsHarness.check("a server that serves pieces: all of them, with no wait (" + s.starts.size()
                    + " requests in " + g.ms + " ms, " + g.error + ")", whole(g) && s.starts.size() == 30 && g.ms < 5000);
        }
        HlsHarness.setStatic("backoffBaseMs", 50);

        // Range ignored after a drop: read through to the place.
        try (Server s = new Server((i, start, ranged, o) -> o.whole(FILE, i == 0 ? 700_000 : n))) {
            Got g = get(s, none, true, null);
            HlsHarness.check("Range ignored: the bytes already there are not written twice (" + g.bytes.length
                    + ", " + g.error + ")", whole(g));
        }

        // A server that refuses every Range with a 416: asked without one.
        for (String said : new String[] {null, "Content-Range: bytes */" + n}) {
            try (Server s = new Server((i, start, ranged, o) -> {
                if (ranged) {
                    if (said == null) o.head(416, "Content-Length: 0");
                    else o.head(416, "Content-Length: 0", said);
                } else {
                    o.whole(FILE, i == 0 ? 700_000 : n);
                }
            })) {
                Got g = get(s, none, true, null);
                HlsHarness.check("Range refused (416" + (said != null ? ", " + said : "") + "): asked without it, "
                        + "read to the place (" + s.starts + ", " + g.error + ")", whole(g) && s.starts.size() == 3);
            }
        }
        // A 416 from a file that now ends before the place: no whole read for nothing.
        try (Server s = new Server((i, start, ranged, o) -> {
            if (ranged) o.head(416, "Content-Length: 0", "Content-Range: bytes */5000");
            else o.whole(FILE, 700_000);
        })) {
            Got g = get(s, none, true, null);
            HlsHarness.check("a 416 from a shorter file: said at once (" + s.starts + ")",
                    FileCopy.status(g.error) == 416 && s.starts.size() == 2);
        }

        // Another file behind the URL by now.
        byte[] other = Arrays.copyOf(FILE, n + 1000);
        try (Server s = new Server((i, start, ranged, o) -> {
            if (i == 0) o.whole(FILE, 700_000);
            else o.range(other, start, other.length, other.length);
        })) {
            Got g = get(s, none, true, null);
            HlsHarness.check("another length after a drop: said, not spliced (" + g.error + ")",
                    g.error instanceof FileCopy.ChangedException && prefix(g));
        }

        // Shorter by now, and the refusal does not say so: one whole answer tells, none is read again.
        try (Server s = new Server((i, start, ranged, o) -> {
            if (ranged) o.head(416, "Content-Length: 0");
            else if (i == 0) o.whole(FILE, 700_000);
            else o.whole(Arrays.copyOf(FILE, 5000), 5000);
        })) {
            Got g = get(s, none, true, null);
            HlsHarness.check("a shorter file after a 416: the file changed, said at once (" + s.starts.size()
                    + " requests, " + g.ms + " ms, " + g.error + ")", g.error instanceof FileCopy.ChangedException
                    && s.starts.size() == 3);
        }
        // The rest compressed although identity was asked for.
        try (Server s = new Server((i, start, ranged, o) -> {
            if (i == 0) {
                o.whole(FILE, 700_000);
            } else {
                o.head(206, "Content-Length: " + (n - start), "Content-Encoding: gzip",
                        "Content-Range: bytes " + start + "-" + (n - 1) + "/" + n);
                o.out.write(new byte[n - start]);
            }
        })) {
            Got g = get(s, none, true, null);
            HlsHarness.check("the rest compressed: not appended (" + g.error + ")", g.error != null && prefix(g)
                    && g.bytes.length == 700_000);
        }

        // No length stated (chunked), dropped.
        try (Server s = new Server((i, start, ranged, o) -> {
            if (i == 0) {
                o.head(200, "Transfer-Encoding: chunked");
                o.out.write((Integer.toHexString(n) + "\r\n").getBytes(StandardCharsets.US_ASCII));
                o.out.write(FILE, 0, 800_000);
            } else {
                o.range(FILE, start, n, n);
            }
        })) {
            Got g = get(s, none, true, null);
            HlsHarness.check("no length stated, dropped: the rest by Range (" + g.error + ")", whole(g));
        }
        try (Server s = new Server((i, start, ranged, o) -> {
            o.head(200, "Transfer-Encoding: chunked");
            o.out.write((Integer.toHexString(n) + "\r\n").getBytes(StandardCharsets.US_ASCII));
            o.out.write(FILE, 0, 800_000);
        })) {
            Got g = get(s, none, true, null);
            HlsHarness.check("no length stated, dropped, Range ignored: an error, never read anew ("
                    + s.starts.size() + " requests, " + g.error + ")", g.error != null && prefix(g)
                    && s.starts.size() == 2);
            Got live = get(s, none, false, null);
            HlsHarness.check("a radio stream: a drop is not opened again", live.error != null && s.starts.size() == 3);
        }

        // The link expired meanwhile.
        try (Server s = new Server((i, start, ranged, o) -> {
            if (i == 0) o.whole(FILE, 700_000);
            else o.head(403, "Content-Length: 0");
        })) {
            Got g = get(s, none, true, null);
            HlsHarness.check("the rest refused: its status at once (" + FileCopy.status(g.error) + ", "
                    + s.starts.size() + " requests)", g.error != null && FileCopy.status(g.error) == 403
                    && s.starts.size() == 2 && prefix(g));
        }

        // A full disk asks the server nothing.
        try (Server s = new Server((i, start, ranged, o) -> o.whole(FILE, n))) {
            FileCopy copy = new FileCopy(CLIENT, new HashMap<>(), s.url(), true);
            IOException e = null;
            try (Response r = CLIENT.newCall(new Request.Builder().url(s.url()).build()).execute()) {
                copy.copy(r.body().byteStream(), new OutputStream() {
                    @Override
                    public void write(int b) throws IOException {
                        throw new IOException("ENOSPC");
                    }
                }, 0, n, (d, t) -> {});
            } catch (IOException x) {
                e = x;
            }
            HlsHarness.check("a full disk: its own error, no request (" + e + ", " + s.starts.size() + ")",
                    e != null && "ENOSPC".equals(e.getMessage()) && s.starts.size() == 1);
        }

        // A stop while the outage is waited out.
        try (Server s = new Server((i, start, ranged, o) -> {
            o.whole(FILE, 700_000);
            o.out.flush();
            self[0].away(600_000);
        })) {
            self[0] = s;
            FileCopy[] running = new FileCopy[1];
            Thread t = new Thread(() -> {
                try {
                    Thread.sleep(1500);
                } catch (InterruptedException ignored) {
                }
                running[0].stop();
            });
            t.start();
            Got g = get(s, none, true, running);
            HlsHarness.check("a stop in an outage ends it at once (" + g.ms + " ms)", g.error != null && g.ms < 2500);
        }

        // A few bytes an answer: followed for a while, not for ever.
        try (Server s = new Server((i, start, ranged, o) -> o.range(FILE, start, n, start + 1000))) {
            Got g = get(s, Arrays.copyOf(FILE, 50), true, null);
            HlsHarness.check("a few bytes an answer: given up on, no endless loop (" + s.starts.size() + " requests, "
                    + g.error + ")", g.error != null && s.starts.size() > 60 && s.starts.size() < 70 && prefix(g));
        }
        // No Range and a drop each time: not read from the start for ever.
        try (Server s = new Server((i, start, ranged, o) -> {
            if (ranged) o.head(416, "Content-Length: 0");
            else o.whole(FILE, 700_000 + 100_000 * i);
        })) {
            Got g = get(s, none, true, null);
            HlsHarness.check("no Range, dropped each time: given up on after a few whole reads (" + s.starts + ", "
                    + g.error + ")", g.error != null && s.starts.size() == 12 && prefix(g)
                    && Collections.frequency(s.starts, -1) == 11);
        }
        segments();

        // A Retry's first answer.
        HlsHarness.check("a Retry: 206 from there, 416 at the whole length: this file",
                !FileCopy.isOfAnotherFile(answer(206, "bytes 500-999/1000"), 500)
                        && !FileCopy.isOfAnotherFile(answer(416, "bytes */1000"), 1000)
                        && !FileCopy.isOfAnotherFile(answer(416, null), 1000)
                        && !FileCopy.isOfAnotherFile(answer(200, null), 1000));
        HlsHarness.check("a Retry: 206 from elsewhere, 416 from a shorter file: another file",
                FileCopy.isOfAnotherFile(answer(206, "bytes 0-999/1000"), 500)
                        && FileCopy.isOfAnotherFile(answer(206, null), 500)
                        && FileCopy.isOfAnotherFile(answer(416, "bytes */400"), 1000));
    }

    /** The same questions asked by the HLS download, once per server and not per segment. */
    private static void segments() throws Exception {
        HlsHarness.section("segments: servers with their own idea of Range");
        String av = "-f lavfi -i testsrc2=size=320x240:rate=25 -f lavfi -i sine=frequency=440:sample_rate=44100 -t 12"
                + " -c:v libx264 -g 25 -bf 0 -pix_fmt yuv420p -preset ultrafast -c:a aac"
                + " -f hls -hls_time 1 -hls_playlist_type vod ";
        HlsHarness.ff("rr", av + "-hls_segment_filename rr/s%d.ts rr/index.m3u8");
        HlsHarness.ff("rb", av + "-hls_flags single_file -hls_segment_filename rb/all.ts rb/index.m3u8");
        moveOut(HlsHarness.work.resolve("rr/index.m3u8"), HlsHarness.work.resolve("rr.m3u8"), "rr/");
        moveOut(HlsHarness.work.resolve("rb/index.m3u8"), HlsHarness.work.resolve("rb.m3u8"), "rb/");
        for (int code : new int[] {403, 404, 416}) {
            HlsHarness.needsRangeStatus = code;
            HlsHarness.needsRangeDir = "/rr/s";
            HlsHarness.hits.clear();
            Path out = HlsHarness.download("rr.m3u8", "rr" + code + ".mp4");
            int asked = asked("/rr/s");
            // The segments fetched side by side at the start may each ask.
            HlsHarness.check("segments refused without a Range (" + code + "): asked with one, " + asked
                    + " requests for 12 segments, " + HlsHarness.frames(out, "v") + " frames",
                    HlsHarness.frames(out, "v") == 300 && asked <= 12 + 6);
        }
        HlsHarness.needsRangeStatus = 0;
        HlsHarness.noRangeDir = "/rb/";
        HlsHarness.hits.clear();
        Path rb = HlsHarness.download("rb.m3u8", "rb.mp4");
        HlsHarness.check("byte ranges of one file from a server with no Range: cut out of the whole file (" + asked("/rb/")
                + " requests, " + HlsHarness.frames(rb, "v") + " frames)", HlsHarness.frames(rb, "v") == 300
                && HlsHarness.decodeErrors(rb).isEmpty() && asked("/rb/") <= 12);
        HlsHarness.noRangeDir = "";

        // Media only by Range, its playlist only without: what the first taught must not cost the second.
        HlsHarness.needsRangeStatus = 403;
        HlsHarness.needsRangeDir = "/rr/s";
        HlsHarness.noRangeDir = "/rr2.m3u8";
        Files.copy(HlsHarness.work.resolve("rr.m3u8"), HlsHarness.work.resolve("rr2.m3u8"),
                StandardCopyOption.REPLACE_EXISTING);
        HlsDownloader one = HlsHarness.downloader();
        one.download(one.load(HlsHarness.base + "rr.m3u8"), HlsHarness.work.resolve("mixed1.mp4").toFile(), null);
        IOException mixed = null;
        try {
            one.load(HlsHarness.base + "rr2.m3u8");
        } catch (IOException x) {
            mixed = x;
        }
        HlsHarness.check("a playlist served only without Range, after segments served only with it (" + mixed + ")",
                mixed == null);
        HlsHarness.hits.clear();
        for (int i = 0; i < 4; i++) {
            try {
                one.load(HlsHarness.base + "none.m3u8");
            } catch (IOException x) {
                // Not there.
            }
        }
        HlsHarness.check("there, what neither way serves is asked both ways once, however often it is asked for ("
                + asked("/none") + " requests for 4)", asked("/none") == 5);
        HlsHarness.needsRangeStatus = 0;
        HlsHarness.noRangeDir = "";

        // Really gone: the other way round is asked once in the download.
        HlsHarness.hits.clear();
        Files.delete(HlsHarness.work.resolve("rr/s5.ts"));
        IOException e = null;
        try {
            HlsHarness.download("rr.m3u8", "gone.mp4");
        } catch (IOException x) {
            e = x;
        }
        HlsHarness.check("a segment really gone: two requests, its 404 (" + HlsHarness.hits.get("/rr/s5.ts") + ", " + e
                + ")", e != null && e.getMessage().contains("404") && HlsHarness.hits.get("/rr/s5.ts").get() == 2);

        // A page's own request was for a slice, and for what it had not cached.
        Map<String, String> slice = new HashMap<>();
        slice.put("range", "bytes=0-187");
        slice.put("IF-NONE-MATCH", "*");
        HlsDownloader sliced = new HlsDownloader(new OkHttpClient(), slice);
        Path sl = HlsHarness.work.resolve("sliced.mp4");
        sliced.download(sliced.load(HlsHarness.base + "rb.m3u8"), sl.toFile(), null);
        HlsHarness.check("a page's own \"range\" header, any case, never cuts a file (" + HlsHarness.frames(sl, "v")
                + " frames)", HlsHarness.frames(sl, "v") == 300);

        // 425 is "not yet".
        HlsHarness.tooEarly.put("/rb/all.ts", new AtomicInteger(2));
        Path early = HlsHarness.download("rb.m3u8", "early.mp4");
        HlsHarness.check("425 Too Early: asked again a little later (" + HlsHarness.frames(early, "v") + " frames)",
                HlsHarness.frames(early, "v") == 300);
    }

    private static int asked(String prefix) {
        int n = 0;
        for (Map.Entry<String, AtomicInteger> h : HlsHarness.hits.entrySet()) {
            if (h.getKey().startsWith(prefix)) n += h.getValue().get();
        }
        return n;
    }

    /** The playlist moved out of its directory, whose rules are then the segments' alone. */
    private static void moveOut(Path from, Path to, String dir) throws IOException {
        StringBuilder b = new StringBuilder();
        for (String l : Files.readAllLines(from)) {
            b.append(l.startsWith("#") || l.isBlank() ? l : dir + l).append('\n');
        }
        Files.writeString(to, b.toString());
    }

    private static Response answer(int code, String contentRange) {
        Response.Builder b = new Response.Builder().request(new Request.Builder().url("http://x/").build())
                .protocol(Protocol.HTTP_1_1).code(code).message("");
        if (contentRange != null) b.header("Content-Range", contentRange);
        return b.build();
    }
}
