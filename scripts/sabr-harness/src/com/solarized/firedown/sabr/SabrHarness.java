package com.solarized.firedown.sabr;

import android.util.Log;
import okhttp3.*;
import java.io.File;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Drives the REAL SabrDownloader against a scripted SABR server, then the
 *  REAL Fmp4Muxer over real ISO-BMFF fixtures ({@link Fmp4MuxerCases}). */
public class SabrHarness {
    static int pass=0, fail=0;
    interface Sec { void run() throws Exception; }
    /** Runs one case; a throw is a FAILED case, never an aborted suite —
     *  otherwise the first regression hides every case after it. */
    static void sec(String id, Sec s){
        try { s.run(); }
        catch (Throwable t){ fail++; System.out.println("FAIL  "+id+"  threw "+t); }
    }

    static void check(String n, boolean ok, String d){
        if(ok){pass++;System.out.println("PASS  "+n+(d.isEmpty()?"":"  ["+d+"]"));}
        else  {fail++;System.out.println("FAIL  "+n+"  ["+d+"]");}
    }

    static final String VID = "testVideo01";
    static final int V_ITAG = 401, A_ITAG = 140;
    static final long V_LMT = 1786005459717620L, A_LMT = 1786001616122110L;
    static final long DUR = 60_000;          // 60s of media
    static final long SEG = 5_000;           // 5s per segment

    /** PO tokens are base64url on the wire — setPoToken decodes them. */
    static String tok(String s){
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes());
    }

    static File tmpDir() throws Exception {
        File d = Files.createTempDirectory("sabr").toFile(); d.deleteOnExit(); return d;
    }

    static SabrDownloader newDownloader(String token, SabrDownloader.PoTokenRefresher refresher) {
        OkHttpClient.reset(); Log.clear();
        SabrDownloader d = new SabrDownloader(new OkHttpClient());
        d.setStreamingUrl("https://rr1---test.googlevideo.com/videoplayback?x=1");
        d.setUstreamerConfig("");
        d.setVideoFormat(new SabrMessages.FormatId(V_ITAG, V_LMT, ""));
        d.setAudioFormat(new SabrMessages.FormatId(A_ITAG, A_LMT, ""));
        d.setDurationMs(DUR);
        d.setClientInfo(2, "2.20260812.00.00");
        if (token != null) d.setPoToken(token);
        if (refresher != null) d.setPoTokenRefresher(refresher);
        return d;
    }

    /** Both formats' init metadata. */
    static byte[] inits() {
        return SabrTestServer.concat(
            SabrTestServer.formatInit(VID, V_ITAG, V_LMT, "", "video/mp4", DUR, 1000),
            SabrTestServer.formatInit(VID, A_ITAG, A_LMT, "", "audio/mp4", DUR, 1000));
    }
    /** One video + one audio segment at sequence `seq`. */
    static byte[] segsAt(int seq) {
        return SabrTestServer.concat(
            SabrTestServer.segment(1, VID, V_ITAG, V_LMT, "", seq, seq*SEG, SEG, 1024),
            SabrTestServer.segment(2, VID, A_ITAG, A_LMT, "", seq, seq*SEG, SEG, 256));
    }

    /** A server that serves the whole video, optionally injecting parts per call. */
    interface Injector { byte[] extra(int call); }
    static void serve(Injector inj) {
        final int[] seq = {0};
        OkHttpClient.responder = (req, call) -> {
            List<byte[]> parts = new ArrayList<>();
            if (call == 0) parts.add(inits());
            byte[] extra = inj == null ? null : inj.extra(call);
            if (extra != null) parts.add(extra);
            // Serve two segments per response until the media runs out.
            for (int i = 0; i < 2 && seq[0] * SEG < DUR; i++) parts.add(segsAt(seq[0]++));
            return Response.ok(SabrTestServer.concat(parts.toArray(new byte[0][])));
        };
    }

    static byte[] tailInits() { return tailInits(12); }
    static byte[] tailInits(int lastSegment) {
        return SabrTestServer.concat(
            SabrTestServer.formatInit(VID, V_ITAG, V_LMT, "video/mp4", 58_000, lastSegment),
            SabrTestServer.formatInit(VID, A_ITAG, A_LMT, "audio/mp4", 58_000, lastSegment));
    }
    /** A 58 s video of twelve segments, one per response, `served` of them;
     *  then `after` to every request. */
    static SabrDownloader.Result tail(int served, Response after) throws Exception {
        return tail(served, after, 12, 3_000);
    }
    static SabrDownloader.Result tail(int served, Response after, int stated, long lastMs) throws Exception {
        SabrDownloader d = newDownloader(tok("TOKEN"), null);
        d.setDurationMs(58_000);
        OkHttpClient.responder = (req, call) -> {
            int seq = call + 1;
            if (seq > served) return after != null ? after : Response.ok(SabrTestServer.concat());
            long dur = seq == 12 ? lastMs : SEG;
            return Response.ok(SabrTestServer.concat(call == 0 ? tailInits(stated) : new byte[0],
                    SabrTestServer.segment(1, VID, V_ITAG, V_LMT, "", seq, (seq - 1) * SEG, dur, 1024),
                    SabrTestServer.segment(2, VID, A_ITAG, A_LMT, "", seq, (seq - 1) * SEG, dur, 256)));
        };
        return d.download();
    }

    public static void main(String[] a) throws Exception {
        // ── 0. the fake server's UMP framing must satisfy the REAL reader ──
        sec("0", () -> {
            List<Integer> seen = new ArrayList<>();
            byte[] wire = SabrTestServer.concat(
                    SabrTestServer.streamProtection(3),
                    SabrTestServer.part(999, new byte[5000]),      // 2-byte varint size
                    SabrTestServer.part(1000000, new byte[3]));    // 3-byte varint type
            UmpReader.readStream(new java.io.ByteArrayInputStream(wire),
                    (t, d, o, l) -> { seen.add(t); return false; });
            check("0  the harness's UMP encoder round-trips through the real UmpReader",
                    seen.equals(Arrays.asList(UmpReader.STREAM_PROTECTION_STATUS, 999, 1000000)),
                    "parts=" + seen);
        });

        // ── 1. happy path ─────────────────────────────────────────────────
        sec("1", () -> {
            SabrDownloader d = newDownloader(tok("TOKEN"), null);
            serve(null);
            SabrDownloader.Result r = d.download();
            check("1  a clean stream downloads to completion",
                    r != null && r.videoSegments > 0 && r.audioSegments > 0,
                    r == null ? "null" : r.videoSegments + "v/" + r.audioSegments + "a");
        });

        // ── 2. status=3 recovered by a fresh token ────────────────────────
        sec("2", () -> {
            AtomicInteger mints = new AtomicInteger();
            SabrDownloader d = newDownloader(tok("OLD"), () -> tok("FRESH" + mints.incrementAndGet()));
            serve(call -> call == 1 ? SabrTestServer.streamProtection(3) : null);
            SabrDownloader.Result r = d.download();
            check("2  status=3 recovers via one re-mint and finishes",
                    r != null && mints.get() == 1, "mints=" + mints.get());
        });

        // ── 3. the same token refused twice, no progress → honest failure ─
        sec("3", () -> {
            AtomicInteger mints = new AtomicInteger();
            SabrDownloader d = newDownloader(tok("OLD"), () -> tok("STILL-REFUSED" + mints.incrementAndGet()));
            // After the first response, every response is status=3 and NO segments.
            final int[] seq = {0};
            OkHttpClient.responder = (req, call) -> {
                if (call == 0) return Response.ok(SabrTestServer.concat(inits(), segsAt(seq[0]++)));
                return Response.ok(SabrTestServer.streamProtection(3));
            };
            String msg = null;
            try { d.download(); } catch (SabrDownloader.SabrException e) { msg = e.getMessage(); }
            check("3  a token refused again and again with no progress fails the download",
                    msg != null && msg.contains("rejected"), String.valueOf(msg));
            check("3b ...after exactly MAX_ATTESTATION_REFRESHES mints", mints.get() == 3, "mints=" + mints.get());
            check("3c ...and reports it as attestation-rejected to the strategy",
                    d.isAttestationRejected(), "");
        });

        // ── 4. a mint that CANNOT complete is a connection error, not a refusal
        sec("4", () -> {
            AtomicInteger mints = new AtomicInteger();
            SabrDownloader d = newDownloader(tok("OLD"), () -> { mints.incrementAndGet(); return null; });
            final int[] seq = {0};
            OkHttpClient.responder = (req, call) -> {
                if (call == 0) return Response.ok(SabrTestServer.concat(inits(), segsAt(seq[0]++)));
                return Response.ok(SabrTestServer.streamProtection(3));
            };
            String msg = null;
            try { d.download(); } catch (SabrDownloader.SabrException e) { msg = e.getMessage(); }
            check("4  no new session at all fails as a network error, not 'rejected'",
                    msg != null && msg.contains("Could not get a new player session") && !msg.contains("rejected"),
                    String.valueOf(msg));
            check("4b ...on the FIRST attempt, without burning the second",
                    mints.get() == 1, "mints=" + mints.get());
            check("4c ...and still reports attestation-wall death, so the stale token is dropped",
                    d.isAttestationRejected(), "");
        });

        // ── 5. repeated demands, each recovered → download still completes ─
        //     (the consecutive-vs-lifetime fix: >2 demands in one download)
        sec("5", () -> {
            AtomicInteger mints = new AtomicInteger();
            SabrDownloader d = newDownloader(tok("OLD"), () -> tok("FRESH" + mints.incrementAndGet()));
            serve(call -> (call >= 1 && call <= 5) ? SabrTestServer.streamProtection(3) : null);
            SabrDownloader.Result r = d.download();
            check("5  five separate demands, each recovered, still completes",
                    r != null && mints.get() == 5, "mints=" + mints.get()
                            + " result=" + (r != null));
            check("5b ...because progress resets the consecutive budget",
                    Log.count("attestation budget reset") >= 1,
                    "resets=" + Log.count("attestation budget reset"));
        });

        // ── 6. loop backstop: segments AND status=3 on every response ─────
        sec("6", () -> {
            AtomicInteger mints = new AtomicInteger();
            SabrDownloader d = newDownloader(tok("OLD"), () -> tok("FRESH" + mints.incrementAndGet()));
            d.setDurationMs(6L * 60 * 60 * 1000);      // 6h → budget = 72
            final int[] seq = {0};
            OkHttpClient.responder = (req, call) -> {
                List<byte[]> p = new ArrayList<>();
                if (call == 0) p.add(inits());
                p.add(SabrTestServer.segment(1, VID, V_ITAG, V_LMT, "", seq[0], seq[0]*SEG, SEG, 64));
                seq[0]++;
                p.add(SabrTestServer.streamProtection(3));   // …and demand every time
                return Response.ok(SabrTestServer.concat(p.toArray(new byte[0][])));
            };
            String msg = null;
            try { d.download(); } catch (SabrDownloader.SabrException e) { msg = e.getMessage(); }
            check("6  segments+status3 every pass terminates instead of looping",
                    msg != null, String.valueOf(msg));
            check("6b ...bounded by the scaled total budget (72 for 6h), not the media length",
                    mints.get() <= 72 && mints.get() >= 8, "mints=" + mints.get());
        });

        // ── 7. redirects ──────────────────────────────────────────────────
        sec("7", () -> {
            SabrDownloader d = newDownloader(tok("TOKEN"), null);
            final int[] seq = {0};
            OkHttpClient.responder = (req, call) -> {
                if (call == 0) return Response.ok(SabrTestServer.concat(inits(),
                        SabrTestServer.sabrRedirect("https://rr9---moved.googlevideo.com/videoplayback?x=2")));
                List<byte[]> p = new ArrayList<>();
                for (int i = 0; i < 2 && seq[0]*SEG < DUR; i++) p.add(segsAt(seq[0]++));
                return Response.ok(SabrTestServer.concat(p.toArray(new byte[0][])));
            };
            SabrDownloader.Result r = d.download();
            check("7  a SABR_REDIRECT is followed and the download completes",
                    r != null && Log.saw("SABR redirect to: https://rr9---moved"), "");
        });

        // ── 8. an endless redirect chain is capped ────────────────────────
        sec("8", () -> {
            SabrDownloader d = newDownloader(tok("TOKEN"), null);
            OkHttpClient.responder = (req, call) -> Response.ok(SabrTestServer.concat(
                    call == 0 ? inits() : new byte[0],
                    SabrTestServer.sabrRedirect("https://rr" + call + "---loop.googlevideo.com/v")));
            d.download();
            check("8  an endless redirect chain aborts instead of spinning",
                    Log.saw("Too many redirects"), "calls=" + OkHttpClient.calls.get());
        });

        // ── 9. progress is monotonic and never exceeds the total ──────────
        sec("9", () -> {
            SabrDownloader d = newDownloader(tok("TOKEN"), null);
            List<long[]> seen = new ArrayList<>();
            d.setProgressListener((done, total, v, au) -> seen.add(new long[]{done, total}));
            serve(null);
            d.download();
            boolean mono = true, bounded = true;
            long last = -1;
            for (long[] p : seen) { if (p[0] < last) mono = false; if (p[0] > p[1]) bounded = false; last = p[0]; }
            check("9  reported progress never goes backwards", mono, "ticks=" + seen.size());
            check("9b ...and never exceeds the total", bounded, "");
        });

        // ── 10. an HTTP error surfaces, it does not finalize a partial ────
        sec("10", () -> {
            SabrDownloader d = newDownloader(tok("TOKEN"), null);
            OkHttpClient.responder = (req, call) -> call == 0
                    ? Response.ok(SabrTestServer.concat(inits(), segsAt(0)))
                    : new Response(403, "Forbidden", new byte[0], null);
            Exception threw = null;
            SabrDownloader.Result r = null;
            Log.clear();
            long t0 = System.currentTimeMillis();
            try { r = d.download(); } catch (Exception e) { threw = e; }
            long ms = System.currentTimeMillis() - t0;
            // A refusal of the stream URL ends the download with an error
            // (no partial Result the strategy would mux and finish), after
            // one retry, not the network backoff's ten.
            check("10 a mid-stream 403 throws: an error row, never a finished partial",
                    threw instanceof SabrDownloader.SabrException && r == null && d.isStreamUrlRefused(),
                    "threw=" + threw + " segs=" + (r == null ? "-" : r.videoSegments));
            check("10c ...after one retry of the URL, not ten",
                    OkHttpClient.calls.get() == 3 && ms < 5000,
                    "requests=" + OkHttpClient.calls.get() + " ms=" + ms);
            // The refusal is described once per download (address family,
            // n, body), not once per retry.
            check("10b the 403 is described once: ip family, n and body",
                    Log.count("HTTP 403 on the stream URL:") == 1
                            && Log.saw("request went over unknown") && Log.saw("body=(empty)"),
                    "lines=" + Log.count("HTTP 403 on the stream URL:"));
        });

        // ── 10d. a refused FIRST request: two requests, then the error ────
        sec("10d", () -> {
            SabrDownloader d = newDownloader(tok("TOKEN"), null);
            OkHttpClient.responder = (req, call) -> new Response(403, "Forbidden", new byte[0], null);
            Exception threw = null;
            try { d.download(); } catch (Exception e) { threw = e; }
            check("10d a URL refused from the start fails after two requests",
                    threw instanceof SabrDownloader.SabrException && d.isStreamUrlRefused()
                            && OkHttpClient.calls.get() == 2,
                    "threw=" + threw + " requests=" + OkHttpClient.calls.get());
        });

        // ── 10e. one refusal then service (a single bad edge) finishes ────
        sec("10e", () -> {
            SabrDownloader d = newDownloader(tok("TOKEN"), null);
            serve(null);
            OkHttpClient.Responder ok = OkHttpClient.responder;
            OkHttpClient.responder = (req, call) -> call == 0
                    ? new Response(403, "Forbidden", new byte[0], null) : ok.respond(req, call - 1);
            SabrDownloader.Result r = d.download();
            check("10e a single 403 followed by service finishes the download",
                    r != null && r.videoSegments == 12 && !d.isStreamUrlRefused(),
                    r == null ? "null" : r.videoSegments + " segs");
        });

        // ── 10f. a 5xx stays transient: retried with backoff, recovered ──
        sec("10f", () -> {
            SabrDownloader d = newDownloader(tok("TOKEN"), null);
            serve(null);
            OkHttpClient.Responder ok = OkHttpClient.responder;
            OkHttpClient.responder = (req, call) -> call < 2
                    ? new Response(503, "Service Unavailable", new byte[0], null) : ok.respond(req, call - 2);
            SabrDownloader.Result r = d.download();
            check("10f two 503s are retried and the download finishes",
                    r != null && r.videoSegments == 12 && !d.isStreamUrlRefused(),
                    r == null ? "null" : r.videoSegments + " segs");
        });

        // ── 10h. a connection dropped mid-response leaves no hole ─────────
        sec("10h", () -> {
            SabrDownloader d = newDownloader(tok("TOKEN"), null);
            List<Integer> delivered = new ArrayList<>();
            d.setMuxSink((isAudio, isInit, dur, data) -> { if (!isAudio) delivered.add(data.length > 0 ? (data[0] & 0xFF) : -1); });
            final boolean[] broke = {false};
            OkHttpClient.responder = (req, call) -> {
                long p = LiveCases.playerTime(req);
                int seq = (int) (p / SEG);
                List<byte[]> parts = new ArrayList<>();
                if (call == 0) parts.add(inits());
                for (int i = 0; i < 2 && (seq + i) * SEG < DUR; i++) parts.add(segsAt(seq + i));
                byte[] body = SabrTestServer.concat(parts.toArray(new byte[0][]));
                if (seq == 2 && !broke[0]) {
                    // The connection drops inside the SECOND segment pair: the
                    // first (seq 2, video + audio) arrived whole.
                    broke[0] = true;
                    int cut = segsAt(2).length + 10;
                    return Response.okThenBreak(body, cut);
                }
                return Response.ok(body);
            };
            SabrDownloader.Result r = d.download();
            check("10h a connection dropped mid-response: its whole segments are asked for again, not skipped as held",
                    broke[0] && r != null && r.videoSegments == (int) (DUR / SEG) && delivered.size() == (int) (DUR / SEG),
                    (r == null ? "null" : r.videoSegments + "v") + " delivered=" + delivered.size() + " want " + (DUR / SEG));
        });

        // ── 10i. a Stop that lands before download() starts is kept ──────
        sec("10i", () -> {
            SabrDownloader d = newDownloader(tok("TOKEN"), null);
            serve(null);
            d.abort();                         // e.g. Finish while the session was being leased
            SabrDownloader.Result r = d.download();
            check("10i an abort before download() starts is not dropped: nothing is fetched",
                    r != null && r.videoSegments == 0 && OkHttpClient.calls.get() == 0,
                    "calls=" + OkHttpClient.calls.get() + " segs=" + (r == null ? -1 : r.videoSegments));
        });

        // ── 11. the last segment, under 5 s long, is part of the video ────
        // Eleven segments of 5 s and one of 3 s, one per response: at 55 of
        // 58 s the download used to call itself complete.
        sec("11", () -> {
            SabrDownloader.Result r = tail(12, null);
            check("11 a last segment under 5 s is fetched, picture and sound",
                    r != null && r.videoSegments == 12 && r.audioSegments == 12,
                    r == null ? "null" : r.videoSegments + "v/" + r.audioSegments + "a");
            check("11b ...with no request after it", OkHttpClient.calls.get() == 12, "requests=" + OkHttpClient.calls.get());
        });
        sec("11c", () -> {
            SabrDownloader.Result r = tail(11, Response.ok(SabrTestServer.concat()));
            check("11c a last segment never served: the download ends with what it has",
                    r != null && r.videoSegments == 11 && OkHttpClient.calls.get() <= 17,
                    (r == null ? "null" : r.videoSegments + "v") + " requests=" + OkHttpClient.calls.get());
        });
        sec("11d", () -> {
            SabrDownloader.Result r = tail(11, new Response(403, "Forbidden", new byte[0], null));
            check("11d a last segment REFUSED: the same, not a failed download",
                    r != null && r.videoSegments == 11, r == null ? "null" : r.videoSegments + "v");
        });
        sec("11e", () -> {
            SabrDownloader.Result r = tail(11, Response.ok(SabrTestServer.streamProtection(3)));
            check("11e attestation demanded for the last segment alone: the same",
                    r != null && r.videoSegments == 11, r == null ? "null" : r.videoSegments + "v");
        });
        sec("11f", () -> {
            SabrDownloader d = newDownloader(tok("TOKEN"), null);
            d.setDurationMs(58_000);
            OkHttpClient.responder = (req, call) -> call >= 8 ? new Response(403, "Forbidden", new byte[0], null)
                    : Response.ok(SabrTestServer.concat(call == 0 ? tailInits() : new byte[0], segsAt(call + 1)));
            Exception threw = null;
            try { d.download(); } catch (Exception e) { threw = e; }
            check("11f a refusal earlier than that still fails the download", threw != null, "threw=" + threw);
        });

        sec("11g", () -> {
            SabrDownloader.Result r = tail(11, Response.ok(SabrTestServer.concat()), 0, 3_000);
            check("11g the last segment's number not stated: complete within 5 s, as before",
                    r != null && r.videoSegments == 11 && OkHttpClient.calls.get() == 11, "requests=" + OkHttpClient.calls.get());
        });
        sec("11h", () -> {
            SabrDownloader.Result r = tail(12, null, 12, 2_900);
            check("11h every segment here, the times 100 ms short: complete, nothing more asked",
                    r != null && r.videoSegments == 12 && OkHttpClient.calls.get() == 12, "requests=" + OkHttpClient.calls.get());
        });

        sec("11i", () -> {
            SabrDownloader d = newDownloader(tok("TOKEN"), null);
            d.setDurationMs(58_000);
            OkHttpClient.responder = (req, call) -> Response.ok(call >= 12 ? SabrTestServer.concat() : SabrTestServer.concat(
                    call == 0 ? SabrTestServer.concat(tailInits(),
                            SabrTestServer.formatInit(VID, 999, 1L, "audio/mp4", 58_000, 50)) : new byte[0],
                    SabrTestServer.segment(1, VID, V_ITAG, V_LMT, "", call + 1, call * SEG, call == 11 ? 2_900 : SEG, 1024),
                    SabrTestServer.segment(2, VID, A_ITAG, A_LMT, "", call + 1, call * SEG, call == 11 ? 2_900 : SEG, 256)));
            SabrDownloader.Result r = d.download();
            check("11i another format's last segment is not waited for",
                    r != null && r.videoSegments == 12 && OkHttpClient.calls.get() == 12, "requests=" + OkHttpClient.calls.get());
        });

        // ── 10g. an IPv6 ip= is read decoded, not as IPv4 ──────────────────
        sec("10g", () -> {
            SabrDownloader d = newDownloader(tok("TOKEN"), null);
            d.setStreamingUrl("https://rr1---test.googlevideo.com/videoplayback?ip=2a02%3A6ea0%3Ac31f%3A8770%3A0%3A0%3A0%3A22&x=1");
            OkHttpClient.responder = (req, call) -> new Response(403, "Forbidden", new byte[0], null);
            try { d.download(); } catch (Exception ignored) {}
            check("10g an IPv6 ip= is described as IPv6",
                    Log.saw("bound to ip=2a02:6ea0:c31f:8770:0:0:0:22 (IPv6)"),
                    "ipv4 line=" + Log.saw("(IPv4)"));
        });

        // ── the inline fMP4 muxer: the ONLY copy of a SABR download ──────
        Fmp4MuxerCases.run();

        // ── live broadcasts: the recording loop and the live muxer ──────
        LiveCases.run();

        System.out.println("\n"+pass+" passed, "+fail+" failed");
        System.exit(fail==0?0:1);
    }
}
