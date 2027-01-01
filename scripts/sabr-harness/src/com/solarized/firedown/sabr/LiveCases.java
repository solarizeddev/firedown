package com.solarized.firedown.sabr;

import android.util.Log;
import okhttp3.*;
import java.io.File;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static com.solarized.firedown.sabr.Fmp4Fixtures.*;
import static com.solarized.firedown.sabr.SabrHarness.*;

/**
 * A live broadcast recorded by the REAL SabrDownloader (and, in L9/L10, the
 * REAL Fmp4Muxer in live mode) against a scripted live server shaped after a
 * device's log (2026-12, a 24/7 stream): a request from the edge
 * (MAX_SAFE_INTEGER) is answered with LIVE_METADATA, a SABR_SEEK and the head
 * segment; FORMAT_INITIALIZATION_METADATA comes in EVERY response; a request
 * from a position is answered with the segment starting there, or nothing
 * when it is not out yet; segments are self-initialising (ftyp+moov+emsg+
 * moof+mdat), 5 s, their headers naming a start time and no duration.
 */
final class LiveCases {

    static final long MAX_SAFE = 9007199254740991L;
    static final long BASE_MS = 10_380_000_000L; // the stream's clock at FIRST_SEQ
    static final int FIRST_SEQ = 2_000_000;
    static final long VTS = 90_000, ATS = 44_100;

    /** The stream's segment length (a case may change it, and puts it back). */
    static long segMs = SEG;
    static long startOf(int seq) { return BASE_MS + (long) (seq - FIRST_SEQ) * segMs; }

    /** The top-level playerTimeMs (field 4) of a request body; 0 when absent. */
    static long playerTime(Request req) {
        byte[] b = req.body == null ? new byte[0] : req.body.content;
        ProtobufWire.Reader r = new ProtobufWire.Reader(b);
        long t = 0;
        while (r.hasRemaining()) {
            int tag = r.readTag();
            if ((tag >>> 3) == 4 && (tag & 7) == 0) t = r.readVarint();
            else r.skipField(tag & 7);
        }
        return t;
    }

    /** True when the request carries a buffered range (field 3). */
    static boolean hasBufferedRange(Request req) {
        ProtobufWire.Reader r = new ProtobufWire.Reader(req.body.content);
        while (r.hasRemaining()) {
            int tag = r.readTag();
            if ((tag >>> 3) == 3) return true;
            r.skipField(tag & 7);
        }
        return false;
    }

    static byte[] liveMetadata(int headSeq) {
        ProtobufWire.Writer w = new ProtobufWire.Writer();
        w.writeVarint(3, headSeq);
        w.writeVarint(4, startOf(headSeq));
        return SabrTestServer.part(UmpReader.LIVE_METADATA, w.toByteArray());
    }

    static byte[] sabrSeek(int seq) {
        ProtobufWire.Writer w = new ProtobufWire.Writer();
        w.writeVarint(1, startOf(seq) * VTS / 1000);
        w.writeVarint(2, VTS);
        w.writeVarint(3, 10);
        return SabrTestServer.part(45, w.toByteArray());
    }

    static byte[] liveInits() {
        return SabrTestServer.concat(
                SabrTestServer.formatInit(VID, V_ITAG, V_LMT, "", "video/mp4", 0, 1000),
                SabrTestServer.formatInit(VID, A_ITAG, A_LMT, "", "audio/mp4", 0, 1000));
    }

    /** A self-initialising live segment, as the device received them. */
    static byte[] selfInit(boolean video, int seq) {
        long ts = video ? VTS : ATS;
        byte[] init = init(1, video, ts, ts);
        byte[] emsg = fullBox("emsg", 0, 0, str("urn:test\0"), str("1\0"), u32(1000), u32(0), u32(0), u32(seq));
        long tfdt = startOf(seq) * ts / 1000;
        return cat(init, emsg, moofMdat(1, seq, tfdt, segMs * ts / 1000, payload(seq * 7 + (video ? 1 : 2), video ? 900 : 300)));
    }

    /** One track's segment in UMP, with header id, start time and no duration. */
    static byte[] liveSeg(boolean video, int seq, String videoId, boolean real) {
        byte[] data = real ? selfInit(video, seq) : payload(seq * 3 + (video ? 1 : 2), video ? 1024 : 256);
        return SabrTestServer.segment(video ? 1 : 2, videoId, video ? V_ITAG : A_ITAG,
                video ? V_LMT : A_LMT, "", seq, startOf(seq), 0, data);
    }

    /** The scripted live server. */
    static final class Live {
        int head = FIRST_SEQ + 3;       // the newest segment out
        int stopsAtCall = Integer.MAX_VALUE; // the head stops advancing from this call
        boolean real;                   // self-initialising fragments
        int audioLagFirst = 0;          // the first audio segment comes one request later (L9)
        int gapFrom = -1, gapTo = -1;   // calls in [gapFrom, gapTo) carry no segment
        final List<Long> asked = new ArrayList<>();
        final List<Boolean> ranges = new ArrayList<>();
        /** Extra parts per call (null = none); may also abort, etc. */
        interface Extra { byte[] at(int call, long pos); }
        Extra extra;

        void install() {
            OkHttpClient.responder = (req, call) -> {
                long p = playerTime(req);
                asked.add(p);
                ranges.add(hasBufferedRange(req));
                if (call > 0 && call < stopsAtCall) head++;
                List<byte[]> parts = new ArrayList<>();
                parts.add(liveMetadata(head));
                parts.add(liveInits());
                byte[] x = extra == null ? null : extra.at(call, p);
                if (x != null) parts.add(x);
                int seq;
                if (p == MAX_SAFE) {
                    parts.add(sabrSeek(head));
                    seq = head;
                } else {
                    seq = (int) ((p - BASE_MS) / segMs) + FIRST_SEQ;
                }
                boolean gap = call >= gapFrom && call < gapTo;
                if (!gap && (p == MAX_SAFE || (p >= BASE_MS && seq <= head))) {
                    parts.add(liveSeg(true, seq, VID, real));
                    if (!(call == 0 && audioLagFirst > 0)) parts.add(liveSeg(false, seq, VID, real));
                }
                return Response.ok(SabrTestServer.concat(parts.toArray(new byte[0][])));
            };
        }
    }

    static SabrDownloader liveDownloader(SabrDownloader.PoTokenRefresher refresher) {
        SabrDownloader d = newDownloader(tok("TOKEN"), refresher);
        d.setDurationMs(0);
        d.setLive(true);
        d.setExpectedVideoId(VID);
        SabrDownloader.LIVE_END_MS = 400;
        SabrDownloader.LIVE_POLL_MS = 20;
        return d;
    }

    static void run() {
        try { runAll(); } finally { segMs = SEG; SabrDownloader.MAX_RETRIES = 10; }
    }

    static void runAll() {
        // ── L1/L2. the edge first, then each segment's end ───────────────
        sec("L1", () -> {
            SabrDownloader d = liveDownloader(null);
            Live s = new Live();
            s.stopsAtCall = 6;
            s.install();
            SabrDownloader.Result r = d.download();
            check("L1 a live recording asks from the live edge first (MAX_SAFE_INTEGER)",
                    !s.asked.isEmpty() && s.asked.get(0) == MAX_SAFE, "asked=" + s.asked);
            boolean next = s.asked.size() > 2 && s.asked.get(1) == startOf(FIRST_SEQ + 3) + SEG
                    && s.asked.get(2) == startOf(FIRST_SEQ + 4) + SEG;
            check("L2 then from the newest segment's end, on the stream's clock (never 0, the DVR's far end)",
                    next && !s.asked.contains(0L), "asked=" + s.asked.subList(0, Math.min(4, s.asked.size())));
            // head FIRST+3 at call 0, +1 per call through call 5 → FIRST+8
            check("L5 the broadcast ending (the head stops) ends the recording with every segment, no error",
                    r != null && r.videoSegments == 6 && r.audioSegments == 6,
                    r == null ? "null" : r.videoSegments + "v/" + r.audioSegments + "a");
            check("L2b every request after the first names what is held (a buffered range)",
                    s.ranges.size() > 1 && !s.ranges.get(0) && s.ranges.subList(1, s.ranges.size()).stream().allMatch(b -> b),
                    "ranges=" + s.ranges);
        });

        // ── L3. the repeated format metadata keeps what was recorded ────
        sec("L3", () -> {
            SabrDownloader d = liveDownloader(null);
            Live s = new Live();
            s.stopsAtCall = 4;
            // Every response also re-sends the first segment (a server that
            // repeats itself): it must count once.
            s.extra = (call, p) -> call == 0 ? null : SabrTestServer.concat(
                    liveSeg(true, FIRST_SEQ + 3, VID, false), liveSeg(false, FIRST_SEQ + 3, VID, false));
            s.install();
            SabrDownloader.Result r = d.download();
            check("L3 a segment sent again (after FORMAT_INIT came again) is not recorded twice",
                    r != null && r.videoSegments == 4 && r.audioSegments == 4,
                    r == null ? "null" : r.videoSegments + "v/" + r.audioSegments + "a");
        });

        // ── L4. a stitched ad is another video's segment ─────────────────
        sec("L4", () -> {
            SabrDownloader d = liveDownloader(null);
            Live s = new Live();
            s.stopsAtCall = 3;
            s.extra = (call, p) -> call == 1 ? SabrTestServer.concat(
                    liveSeg(true, FIRST_SEQ + 90, "adVideo0001", false)) : null;
            s.install();
            SabrDownloader.Result r = d.download();
            check("L4 a segment of another video (a stitched ad) is dropped",
                    r != null && r.videoSegments == 3 && Log.saw("segment of another video"),
                    r == null ? "null" : r.videoSegments + "v");
        });

        // ── L6. the server ending the session ends the recording ─────────
        sec("L6", () -> {
            SabrDownloader d = liveDownloader(null);
            Live s = new Live();
            s.extra = (call, p) -> call == 3 ? SabrTestServer.part(UmpReader.SABR_ERROR, new byte[0]) : null;
            s.install();
            SabrDownloader.Result r = null; Exception ex = null;
            try { r = d.download(); } catch (Exception e) { ex = e; }
            check("L6 a server error after media keeps the recording (it ends there, no exception)",
                    ex == null && r != null && r.videoSegments == 3, ex != null ? ex.toString() : r.videoSegments + "v");
        });
        sec("L6b", () -> {
            SabrDownloader d = liveDownloader(null);
            Live s = new Live();
            s.extra = (call, p) -> SabrTestServer.part(UmpReader.SABR_ERROR, new byte[0]);
            s.install();
            Exception ex = null;
            try { d.download(); } catch (Exception e) { ex = e; }
            check("L6b a server error before any media is an error", ex instanceof SabrDownloader.SabrException,
                    String.valueOf(ex));
        });

        // ── L7. a reload renews the session and goes on ──────────────────
        sec("L7", () -> {
            AtomicInteger renewals = new AtomicInteger();
            SabrDownloader d = liveDownloader(() -> tok("RENEWED" + renewals.incrementAndGet()));
            Live s = new Live();
            s.stopsAtCall = 7;
            s.extra = (call, p) -> call == 2 ? SabrTestServer.part(UmpReader.RELOAD_PLAYER_RESPONSE, new byte[0]) : null;
            s.install();
            SabrDownloader.Result r = d.download();
            check("L7 a player reload renews the session once and the recording goes on",
                    renewals.get() == 1 && r != null && r.videoSegments >= 6,
                    "renewals=" + renewals.get() + " " + (r == null ? "null" : r.videoSegments + "v"));
        });
        sec("L7b", () -> {
            AtomicInteger renewals = new AtomicInteger();
            SabrDownloader d = liveDownloader(() -> tok("RENEWED" + renewals.incrementAndGet()));
            Live s = new Live();
            s.extra = (call, p) -> call >= 1 ? SabrTestServer.part(UmpReader.RELOAD_PLAYER_RESPONSE, new byte[0]) : null;
            s.install();
            SabrDownloader.Result r = null; Exception ex = null;
            try { r = d.download(); } catch (Exception e) { ex = e; }
            check("L7b reloads are bounded; past the bound the recording ends with what it has",
                    renewals.get() == SabrDownloader.LIVE_MAX_RELOADS && ex == null && r != null && r.videoSegments == 1,
                    "renewals=" + renewals.get() + " ex=" + ex);
        });

        // ── L8. the user's Finish ────────────────────────────────────────
        sec("L8", () -> {
            SabrDownloader d = liveDownloader(null);
            Live s = new Live();
            List<long[]> progress = new ArrayList<>();
            d.setProgressListener((ms, total, v, a) -> progress.add(new long[]{ms, total}));
            s.extra = (call, p) -> { if (call == 4) d.abort(); return null; };
            s.install();
            SabrDownloader.Result r = d.download();
            boolean grows = progress.size() >= 3;
            for (int i = 1; i < progress.size(); i++) grows &= progress.get(i)[0] >= progress.get(i - 1)[0];
            boolean noTotal = progress.stream().allMatch(x -> x[1] == 0);
            check("L8 Finish (abort) mid-recording returns what was recorded",
                    r != null && r.videoSegments == 5, r == null ? "null" : r.videoSegments + "v");
            check("L11 progress is the media recorded (growing, 5 s a segment) with no total",
                    grows && noTotal && progress.get(progress.size() - 1)[0] == 5 * SEG,
                    "last=" + (progress.isEmpty() ? -1 : progress.get(progress.size() - 1)[0]) + " noTotal=" + noTotal);
        });

        // ── L12. the network giving out keeps the recording ─────────────
        sec("L12", () -> {
            SabrDownloader d = liveDownloader(null);
            SabrDownloader.MAX_RETRIES = 2;
            Live s = new Live();
            s.install();
            OkHttpClient.Responder inner = OkHttpClient.responder;
            OkHttpClient.responder = (req, call) -> {
                if (call >= 3) throw new java.io.IOException("Connection reset");
                return inner.respond(req, call);
            };
            SabrDownloader.Result r = null; Exception ex = null;
            try { r = d.download(); } catch (Exception e) { ex = e; }
            SabrDownloader.MAX_RETRIES = 10;
            check("L12 a network failure after media ends the recording with what it has (no exception)",
                    ex == null && r != null && r.videoSegments == 3, ex != null ? ex.toString() : r.videoSegments + "v");
        });

        // ── L13. attestation refused keeps the recording ────────────────
        sec("L13", () -> {
            SabrDownloader d = liveDownloader(() -> null);
            Live s = new Live();
            s.extra = (call, p) -> call >= 2 ? SabrTestServer.streamProtection(3) : null;
            s.install();
            SabrDownloader.Result r = null; Exception ex = null;
            try { r = d.download(); } catch (Exception e) { ex = e; }
            check("L13 no new session after a status-3 demand ends the recording with what it has",
                    ex == null && r != null && r.videoSegments >= 2, ex != null ? ex.toString() : r.videoSegments + "v");
        });

        // ── L14. Stop during a renewal is a stop, not an error ──────────
        sec("L14", () -> {
            final SabrDownloader[] dd = new SabrDownloader[1];
            SabrDownloader d = newDownloader(tok("T"), () -> { dd[0].abort(); return null; });
            dd[0] = d;
            serve(call -> call == 1 ? SabrTestServer.streamProtection(3) : null);
            SabrDownloader.Result r = null; Exception ex = null;
            try { r = d.download(); } catch (Exception e) { ex = e; }
            check("L14 a Stop/Finish while a new session is awaited returns the partial (VOD too), no exception",
                    ex == null && r != null && r.videoSegments > 0, String.valueOf(ex));
        });

        // ── L15. a stream whose segments are not 5 s ────────────────────
        sec("L15", () -> {
            segMs = 2000;
            SabrDownloader d = liveDownloader(null);
            Live s = new Live();
            s.real = true;
            s.stopsAtCall = 5;
            s.install();
            SabrDownloader.Result r = d.download();
            segMs = SEG;
            boolean next = s.asked.size() > 1 && s.asked.get(1) == BASE_MS + 4 * 2000L;
            check("L15 2 s segments: the next request asks from the first segment's end (its trun), none skipped",
                    next && r.videoSegments == 5, "asked1=" + (s.asked.size() > 1 ? s.asked.get(1) : -1)
                            + " want " + (BASE_MS + 4 * 2000L) + " segs=" + r.videoSegments);
        });

        // ── L16. a stretch with no segment while the head moves ─────────
        sec("L16", () -> {
            SabrDownloader d = liveDownloader(null);
            Live s = new Live();
            s.gapFrom = 2;
            s.gapTo = 40;          // ~40 polls x 20 ms, past LIVE_END_MS (400 ms)
            s.stopsAtCall = 60;
            s.install();
            long t0 = System.currentTimeMillis();
            SabrDownloader.Result r = d.download();
            check("L16 no segment for longer than LIVE_END_MS while the head moves is not the end",
                    r != null && r.videoSegments > 10, (r == null ? "null" : r.videoSegments + "v")
                            + " in " + (System.currentTimeMillis() - t0) + "ms");
        });

        // ── L17. Delete/Finish while the server holds the request at the head ──
        sec("L17", () -> {
            SabrDownloader d = liveDownloader(null);
            Live s = new Live();
            s.install();
            OkHttpClient.Responder inner = OkHttpClient.responder;
            java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            OkHttpClient.cancelLatch = latch;
            OkHttpClient.responder = (req, call) -> {
                if (call < 2) return inner.respond(req, call);
                // At the head: held until the next segment (here: 10 s) unless cancelled.
                try {
                    if (latch.await(10, java.util.concurrent.TimeUnit.SECONDS)) throw new java.io.IOException("Canceled");
                } catch (InterruptedException e) { throw new java.io.InterruptedIOException(); }
                return inner.respond(req, call);
            };
            new Thread(() -> {
                try { Thread.sleep(300); } catch (InterruptedException ignored) { }
                d.abort();
            }).start();
            long t0 = System.currentTimeMillis();
            SabrDownloader.Result r = null; Exception ex = null;
            try { r = d.download(); } catch (Exception e) { ex = e; }
            long dt = System.currentTimeMillis() - t0;
            OkHttpClient.cancelLatch = null;
            check("L17 an abort cancels the request the server is holding: the download returns at once with what it has",
                    ex == null && r != null && r.videoSegments == 2 && dt < 2000,
                    (ex != null ? ex.toString() : r.videoSegments + "v") + " in " + dt + "ms");
        });

        // ── L18. the disk runs low: the recording ends with what it has ─
        sec("L18", () -> {
            SabrDownloader d = liveDownloader(null);
            Live s = new Live();
            s.stopsAtCall = 9;
            s.install();
            int[] asked = {0};
            d.setLiveRoomLow(() -> ++asked[0] > 2);
            SabrDownloader.Result r = d.download();
            check("L18 storage low ends the recording, every segment so far kept",
                    asked[0] == 3 && r.videoSegments >= 2 && r.videoSegments < 9, asked[0] + " looks, " + r.videoSegments + "v");
        });
        // ── L9. end to end through the live muxer ───────────────────────
        sec("L9", () -> {
            File out = new File(Files.createTempDirectory("live").toFile(), "live.mp4");
            Fmp4Muxer m = new Fmp4Muxer(out, SabrDownloader.LIVE_MAX_MS, true);
            SabrDownloader d = liveDownloader(null);
            d.setMuxSink(m);
            Live s = new Live();
            s.real = true;
            s.stopsAtCall = 4;
            s.audioLagFirst = 1; // audio's first segment comes one later
            s.install();
            SabrDownloader.Result r = d.download();
            m.close();
            byte[] f = Files.readAllBytes(out.toPath());
            List<Box> top = topLevel(f);
            String t = types(top);
            check("L9 one ftyp and one moov; the segments' own ftyp/moov/emsg are dropped",
                    all(top, "ftyp").size() == 1 && all(top, "moov").size() == 1 && all(top, "emsg").isEmpty()
                            && m.isHeaderWritten(), t);
            List<Box> moofs = all(top, "moof");
            long vFirst = -1, aFirst = -1;
            for (Box mf : moofs) {
                long id = moofTrackId(f, mf);
                long tf = tfdt(f, mf);
                if (id == 1 && vFirst < 0) vFirst = tf;
                if (id == 2 && aFirst < 0) aFirst = tf;
            }
            check("L9b decode times count from the recording's start (video at 0)",
                    vFirst == 0, "video tfdt=" + vFirst);
            check("L9c ONE base for both tracks: audio that started a segment later starts 5 s in",
                    aFirst == SEG * ATS / 1000, "audio tfdt=" + aFirst + " want " + SEG * ATS / 1000);
            Box moov = first(top, "moov");
            List<Box> traks = all(children(f, moov), "trak");
            long vDur = mdhdDuration(f, traks.get(0)), aDur = mdhdDuration(f, traks.get(1));
            int vSegs = r.videoSegments, aSegs = r.audioSegments;
            check("L9d track durations come from each fragment's trun (5 s each)",
                    vDur == vSegs * SEG * VTS / 1000 && aDur == aSegs * SEG * ATS / 1000,
                    "v=" + vDur + "/" + vSegs + " a=" + aDur + "/" + aSegs);
            Sidx sx = sidx(f, first(top, "sidx"));
            check("L9e the sidx indexes every video fragment with its duration",
                    sx.count == vSegs && sx.count > 0 && sx.durations[0] == SEG * VTS / 1000 && sx.ept == 0,
                    "count=" + sx.count + " dur0=" + (sx.count > 0 ? sx.durations[0] : -1) + " ept=" + sx.ept);
        });

        // ── L10. a fragment older than the recording's start ────────────
        sec("L10", () -> {
            File out = new File(Files.createTempDirectory("live").toFile(), "live.mp4");
            Fmp4Muxer m = new Fmp4Muxer(out, SabrDownloader.LIVE_MAX_MS, true);
            m.onSegment(false, false, 0, selfInit(true, FIRST_SEQ + 5));
            m.onSegment(true, false, 0, selfInit(false, FIRST_SEQ + 5));
            m.onSegment(false, false, 0, selfInit(true, FIRST_SEQ + 2)); // older: dropped
            m.onSegment(false, false, 0, selfInit(true, FIRST_SEQ + 6));
            m.close();
            byte[] f = Files.readAllBytes(out.toPath());
            List<Box> moofs = all(topLevel(f), "moof");
            check("L10 a fragment older than the recording's start is dropped, the rest kept",
                    m.isHeaderWritten() && moofs.size() == 3, "moofs=" + moofs.size() + " failed=" + m.isFailed());
        });
    }

    /** tfdt of a moof's first traf. */
    static long tfdt(byte[] f, Box moof) {
        Box traf = first(children(f, moof), "traf");
        Box tf = first(children(f, traf), "tfdt");
        int v = f[tf.off + 8] & 0xFF;
        return v == 1 ? readU64(f, tf.off + 12) : readU32(f, tf.off + 12);
    }
}
