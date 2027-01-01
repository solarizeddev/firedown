import com.solarized.firedown.hls.HlsDownloader;
import com.sun.net.httpserver.HttpExchange;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One MPEG-TS over HTTP with no length: a live stream is told from a file made
 * on the fly by how fast it comes, recorded as one, and ended as recorded by a
 * drop. The four servers run at the same time; each sends in real time.
 */
final class LiveFile {

    private LiveFile() {
    }

    private static final Map<String, AtomicInteger> ASKED = new ConcurrentHashMap<>();

    /** /livefile/speed/seconds/end: the first second at once, then that fast; then "cut" or "clean". */
    static void serve(HttpExchange ex, String path) throws IOException {
        ASKED.computeIfAbsent(path, k -> new AtomicInteger()).incrementAndGet();
        String[] p = path.split("/");
        double speed = Double.parseDouble(p[2]);
        double seconds = Double.parseDouble(p[3]);
        byte[] ts = Files.readAllBytes(HlsHarness.work.resolve(p[4].equals("reset") ? "livefile/reset.ts"
                : p[4].equals("frag") ? "livefile/frag.mp4" : "livefile/a.ts"));
        int from = 0;
        String range = ex.getRequestHeaders().getFirst("Range");
        if (range != null && p[4].equals("resume")) {
            from = Integer.parseInt(range.replaceAll("bytes=(\\d+)-.*", "$1"));
            ex.getResponseHeaders().add("Content-Range", "bytes " + from + "-" + (ts.length - 1) + "/" + ts.length);
            ex.sendResponseHeaders(206, ts.length - from);
            ex.getResponseBody().write(ts, from, ts.length - from);
            ex.close();
            return;
        }
        ex.sendResponseHeaders(200, 0);
        OutputStream out = ex.getResponseBody();
        double perSec = ts.length / 20.0;
        int end = (int) Math.min(ts.length, perSec * seconds);
        long t0 = System.nanoTime();
        try {
            while (from < end) {
                double at = 1 + (System.nanoTime() - t0) / 1e9 * speed;
                int to = (int) Math.min(end, perSec * at);
                if (to > from) {
                    out.write(ts, from, to - from);
                    out.flush();
                    from = to;
                }
                Thread.sleep(20);
            }
        } catch (IOException | InterruptedException ignored) {
            // The client stopped.
        }
        if (p[4].equals("clean")) {
            ex.close();
        } else {
            // No last chunk: the connection is gone.
            ((Closeable) ex.getRequestBody()).close();
            Field f;
            try {
                f = ex.getClass().getDeclaredField("impl");
                f.setAccessible(true);
                Object impl = f.get(ex);
                Field c = impl.getClass().getDeclaredField("connection");
                c.setAccessible(true);
                Object conn = c.get(impl);
                java.lang.reflect.Method m = conn.getClass().getDeclaredMethod("close");
                m.setAccessible(true);
                m.invoke(conn);
            } catch (ReflectiveOperationException e) {
                throw new IOException(e);
            }
        }
    }

    private static final class Run extends Thread {
        final String url;
        final Path out;
        final long stopAfterMs;
        final AtomicInteger lives = new AtomicInteger();
        final AtomicReference<HlsDownloader.Result> result = new AtomicReference<>();
        volatile Throwable error;
        volatile Path copy;

        Run(String url, String out, long stopAfterMs) {
            this.url = url;
            this.out = HlsHarness.work.resolve(out);
            this.stopAfterMs = stopAfterMs;
            start();
        }

        @Override
        public void run() {
            HlsDownloader dl = HlsHarness.downloader();
            if (stopAfterMs > 0) {
                Thread t = new Thread(() -> {
                    try {
                        Thread.sleep(stopAfterMs);
                        copy = HlsHarness.work.resolve("livefile_copy.mp4");
                        Files.copy(out, copy);
                    } catch (InterruptedException | IOException e) {
                        error = e;
                    }
                    dl.stop();
                });
                t.start();
            }
            try {
                result.set(dl.downloadFile(HlsHarness.base + url, 0, true, out.toFile(), new HlsDownloader.Listener() {
                    @Override
                    public void onProgress(long doneUs, long totalUs, long bytes) {
                    }

                    @Override
                    public void onLive() {
                        lives.incrementAndGet();
                    }
                }));
            } catch (Throwable t) {
                error = t;
            }
        }

        int asked() {
            return ASKED.get("/" + url).get();
        }
    }

    static void run() throws Exception {
        HlsHarness.ff("livefile", "-f lavfi -i testsrc2=size=320x240:rate=25 -f lavfi -i sine=frequency=440:sample_rate=44100"
                + " -t 20 -c:v libx264 -g 25 -bf 2 -b:v 400k -minrate 400k -maxrate 400k -bufsize 200k -nal-hrd cbr"
                + " -pix_fmt yuv420p -preset ultrafast -c:a aac -b:a 96k -f mpegts -muxrate 800k livefile/a.ts");
        // The encoder started over after 2 s: the clock goes back 20 s and more.
        byte[] all = Files.readAllBytes(HlsHarness.work.resolve("livefile/a.ts"));
        HlsHarness.ff("livefile", "-ss 0 -t 2 -i livefile/a.ts -c copy -output_ts_offset 60 -f mpegts livefile/high.ts");
        byte[] high = Files.readAllBytes(HlsHarness.work.resolve("livefile/high.ts"));
        byte[] reset = java.util.Arrays.copyOf(high, high.length + all.length);
        System.arraycopy(all, 0, reset, high.length, all.length);
        Files.write(HlsHarness.work.resolve("livefile/reset.ts"), reset);
        // Fragments of 6 s: each brings its picture, then the same stretch of sound.
        HlsHarness.ff("livefile", "-i livefile/a.ts -c copy -bsf:a aac_adtstoasc -movflags empty_moov+delay_moov+default_base_moof"
                + " -frag_duration 6000000 -f mp4 livefile/frag.mp4");
        Run frag = new Run("livefile/100/20/frag", "livefile_frag.mp4", 0);
        HlsHarness.setStatic("paceWindowMs", 3000);
        setLong("HlsRemuxer", "streamFlushUs", 1_000_000);
        long interval = setLong("Mp4FileWriter", "CHECKPOINT_MIN_US", 1_000_000);
        Run drop = new Run("livefile/1/8/cut", "livefile_drop.mp4", 0);
        Run clean = new Run("livefile/1/8/clean", "livefile_clean.mp4", 0);
        Run stop = new Run("livefile/1/20/stop", "livefile_stop.mp4", 7000);
        Run fast = new Run("livefile/3/15/resume", "livefile_fast.mp4", 0);
        Run over = new Run("livefile/1/9/reset", "livefile_reset.mp4", 0);
        for (Run r : new Run[] {over, frag, drop, clean, stop, fast}) {
            r.join(60_000);
            if (r.error != null || r.result.get() == null) {
                HlsHarness.bad("live file: " + r.url + " " + r.error);
                return;
            }
        }
        HlsHarness.setStatic("paceWindowMs", 60_000);
        setLong("HlsRemuxer", "streamFlushUs", 20_000_000);
        setLong("Mp4FileWriter", "CHECKPOINT_MIN_US", interval);

        HlsDownloader.Result r = drop.result.get();
        int f = HlsHarness.frames(drop.out, "v");
        HlsHarness.check("live file: one that comes as it happens is told live, a drop ends it as recorded (live "
                        + drop.lives + ", asked " + drop.asked() + ", " + r.liveEnd + ", " + f + " / ~200 frames)",
                drop.lives.get() == 1 && drop.asked() == 1 && r.liveError != null && f >= 185 && f <= 202
                        && HlsHarness.decodeErrors(drop.out).isEmpty());
        r = over.result.get();
        f = HlsHarness.frames(over.out, "v");
        HlsHarness.check("live file: its clock starting over does not hide that it is live (live " + over.lives + ", "
                        + r.liveEnd + ", " + f + " frames, " + r.durationUs / 1000 + " ms)",
                over.lives.get() == 1 && r.durationUs < 11_000_000 && HlsHarness.decodeErrors(over.out).isEmpty());
        Field streamed = HlsDownloader.Result.class.getDeclaredField("streamedUs");
        streamed.setAccessible(true);
        long fragUs = streamed.getLong(frag.result.get());
        HlsHarness.check("the pace counts an MP4 in fragments of 6 s once, not its picture and its sound (" + fragUs / 1000
                + " ms of 20 s)", Math.abs(fragUs - 20_000_000) < 500_000);
        r = clean.result.get();
        f = HlsHarness.frames(clean.out, "v");
        HlsHarness.check("live file: its clean end is its end, not asked for again (asked " + clean.asked() + ", "
                        + r.liveEnd + ", " + f + " frames)",
                clean.lives.get() == 1 && clean.asked() == 1 && r.liveError == null && "ended".equals(r.liveEnd)
                        && f >= 185 && f <= 202);
        r = stop.result.get();
        f = HlsHarness.frames(stop.out, "v");
        HlsHarness.check("live file: stopped, it plays (" + r.liveEnd + ", " + f + " frames)",
                r.stopped && "stopped".equals(r.liveEnd) && f > 100 && HlsHarness.decodeErrors(stop.out).isEmpty());
        int c = HlsHarness.frames(stop.copy, "v");
        HlsHarness.check("live file: a copy taken while recording plays (" + c + " frames)", c > 75);
        r = fast.result.get();
        f = HlsHarness.frames(fast.out, "v");
        HlsHarness.check("a file with no length that comes faster is a file: a drop is opened again where it was (live "
                        + fast.lives + ", asked " + fast.asked() + ", " + f + " / 500 frames)",
                fast.lives.get() == 0 && fast.asked() == 2 && r.liveEnd == null && f == 500);
    }

    private static long setLong(String cls, String name, long v) throws Exception {
        Field f = Class.forName("com.solarized.firedown.hls." + cls).getDeclaredField(name);
        f.setAccessible(true);
        long old = f.getLong(null);
        f.setLong(null, v);
        return old;
    }
}
