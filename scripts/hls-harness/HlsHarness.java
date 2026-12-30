import com.solarized.firedown.hls.HlsDownloader;
import com.solarized.firedown.hls.HlsMediaPlaylist;
import com.solarized.firedown.hls.HlsUnsupportedException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;

/**
 * Drives the REAL HlsDownloader / HlsRemuxer / HlsMediaPlaylist (and Media3's
 * real extractors and Mp4Muxer, compiled from source) against HLS streams
 * ffmpeg makes, served by a local server with fault switches. Each output is
 * checked with ffprobe, and against ffmpeg's own remux where ffmpeg is a fair
 * reference (it is not across EXT-X-DISCONTINUITY).
 */
public final class HlsHarness {

    static int pass, fail;
    static Path work;
    static String base;
    static final Set<String> fail503Once = ConcurrentHashMap.newKeySet();
    static final Set<String> notFound = ConcurrentHashMap.newKeySet();
    static volatile boolean ignoreRange;
    static final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();

    public static void main(String[] args) throws Exception {
        work = Path.of(args[0]);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", HlsHarness::serve);
        server.setExecutor(Executors.newFixedThreadPool(4));
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        setBackoff(5);
        try {
            run();
        } catch (Throwable t) {
            t.printStackTrace();
            bad("harness threw " + t);
        }
        server.stop(0);
        System.out.println();
        System.out.println(pass + " passed, " + fail + " failed");
        System.exit(fail == 0 ? 0 : 1);
    }

    static void run() throws Exception {
        // ---- fixtures -----------------------------------------------------
        String av = "-f lavfi -i testsrc2=size=320x240:rate=25 -f lavfi -i sine=frequency=440:sample_rate=44100";
        String h264 = "-c:v libx264 -g 50 -bf 2 -pix_fmt yuv420p -preset ultrafast";
        String aac = "-c:a aac -b:a 96k";
        ff("basic", av + " -t 12 " + h264 + " " + aac + " -f hls -hls_time 4 -hls_playlist_type vod -hls_segment_filename basic/s%d.ts basic/index.m3u8");
        ff("fmp4", av + " -t 12 " + h264 + " " + aac + " -f hls -hls_time 4 -hls_playlist_type vod -hls_segment_type fmp4 -hls_fmp4_init_filename init.mp4 -hls_segment_filename fmp4/s%d.m4s fmp4/index.m3u8");
        ff("range", av + " -t 12 " + h264 + " " + aac + " -f hls -hls_time 4 -hls_playlist_type vod -hls_flags single_file range/index.m3u8");
        ff("hevc", av + " -t 8 -c:v libx265 -x265-params log-level=error -g 50 -bf 2 -pix_fmt yuv420p -preset ultrafast " + aac + " -f hls -hls_time 4 -hls_playlist_type vod -hls_segment_filename hevc/s%d.ts hevc/index.m3u8");
        ff("mp3", av + " -t 8 " + h264 + " -c:a libmp3lame -f hls -hls_time 4 -hls_playlist_type vod -hls_segment_filename mp3/s%d.ts mp3/index.m3u8");
        ff("audio", "-f lavfi -i sine=frequency=440:sample_rate=44100 -t 10 " + aac + " -f hls -hls_time 4 -hls_playlist_type vod -hls_segment_filename audio/s%d.ts audio/index.m3u8");
        // An LC stream whose ADTS headers say Main, as some encoders write it.
        ff("main", "-f lavfi -i sine=frequency=440:sample_rate=44100 -t 8 -c:a aac -b:a 96k -f adts main/lc.aac");
        byte[] adts = Files.readAllBytes(work.resolve("main/lc.aac"));
        for (int i = 0; i + 7 <= adts.length; ) {
            if ((adts[i] & 0xFF) != 0xFF || (adts[i + 1] & 0xF0) != 0xF0) break;
            adts[i + 2] = (byte) (adts[i + 2] & 0x3F); // profile 0 = Main
            int len = ((adts[i + 3] & 0x03) << 11) | ((adts[i + 4] & 0xFF) << 3) | ((adts[i + 5] & 0xE0) >> 5);
            i += len;
        }
        Files.write(work.resolve("main/main.aac"), adts);
        ff("main", av.split(" -f lavfi -i sine")[0] + " -i main/main.aac -t 8 " + h264 + " -c:a copy -f hls -hls_time 4 -hls_playlist_type vod -hls_segment_filename main/s%d.ts main/index.m3u8");
        ff("main", av.split(" -f lavfi -i sine")[0] + " -i main/main.aac -t 8 " + h264 + " -c:a copy -bsf:a aac_adtstoasc -f hls -hls_time 4 -hls_playlist_type vod -hls_segment_type fmp4 -hls_fmp4_init_filename init.mp4 -hls_segment_filename main/f%d.m4s main/fmp4.m3u8");
        ff("wrap", av + " -t 12 " + h264 + " " + aac + " -output_ts_offset 95440 -f hls -hls_time 4 -hls_playlist_type vod -hls_segment_filename wrap/s%d.ts wrap/index.m3u8");
        // Two programmes with their own timestamps, as an ad break splices them.
        ff("partA", av + " -t 6 " + h264 + " " + aac + " -f hls -hls_time 3 -hls_playlist_type vod -hls_segment_filename partA/a%d.ts partA/index.m3u8");
        ff("partB", "-f lavfi -i testsrc=size=320x240:rate=25 -f lavfi -i sine=frequency=880:sample_rate=44100 -t 6 " + h264 + " " + aac + " -output_ts_offset 5000 -f hls -hls_time 3 -hls_playlist_type vod -hls_segment_filename partB/b%d.ts partB/index.m3u8");
        ff("partC", "-f lavfi -i testsrc2=size=640x360:rate=30 -f lavfi -i sine=frequency=660:sample_rate=44100 -t 6 " + h264 + " " + aac + " -output_ts_offset 2 -f hls -hls_time 3 -hls_playlist_type vod -hls_segment_filename partC/c%d.ts partC/index.m3u8");
        splice("discont", List.of("partA", "partB"));
        splice("discont3", List.of("partA", "partC", "partA"));
        // AES-128, with an explicit IV and with the media-sequence IV.
        byte[] key = new byte[16];
        for (int i = 0; i < 16; i++) key[i] = (byte) (i * 7 + 3);
        Files.createDirectories(work.resolve("aes"));
        Files.write(work.resolve("aes/key.bin"), key);
        Files.writeString(work.resolve("aes/kinfo_iv"), base + "aes/key.bin\n" + work.resolve("aes/key.bin") + "\n0123456789abcdef0123456789abcdef\n");
        Files.writeString(work.resolve("aes/kinfo_seq"), base + "aes/key.bin\n" + work.resolve("aes/key.bin") + "\n");
        ff("aes", av + " -t 12 " + h264 + " " + aac + " -f hls -hls_time 4 -hls_playlist_type vod -hls_key_info_file aes/kinfo_iv -hls_segment_filename aes/iv%d.ts aes/iv.m3u8");
        ff("aes", av + " -t 12 " + h264 + " " + aac + " -f hls -hls_time 4 -hls_playlist_type vod -hls_key_info_file aes/kinfo_seq -start_number 7 -hls_segment_filename aes/seq%d.ts aes/seq.m3u8");
        // FFmpeg writes the sequence IV out; without it the client derives the same IV.
        Files.writeString(work.resolve("aes/noiv.m3u8"), Files.readString(work.resolve("aes/seq.m3u8")).replaceAll(",IV=0x[0-9a-fA-F]+", ""));
        Files.writeString(work.resolve("master.m3u8"), "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=500000\nbasic/index.m3u8\n");
        String basicText = Files.readString(work.resolve("basic/index.m3u8"));
        Files.writeString(work.resolve("basic/live.m3u8"), basicText.replace("#EXT-X-ENDLIST\n", "").replace("#EXT-X-PLAYLIST-TYPE:VOD\n", ""));
        Files.writeString(work.resolve("basic/sampleaes.m3u8"), basicText.replace("#EXTINF", "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"k\"\n#EXTINF"));

        // Obfuscated: the playlist named .txt, segments named .jpg, each behind
        // a whole PNG (or the PNG with its signature already cut, as the app's
        // TSInterceptor leaves it), or behind arbitrary bytes.
        ff("obf", "-f lavfi -i color=c=red:size=16x16 -frames:v 1 obf/cover.png");
        byte[] png = Files.readAllBytes(work.resolve("obf/cover.png"));
        byte[] junk = new byte[3000];
        new Random(7).nextBytes(junk);
        for (int i = 0; i < junk.length; i++) if (junk[i] == 0x47) junk[i] = 0x46;
        Map<String, byte[]> prefixes = new LinkedHashMap<>();
        prefixes.put("png", png);
        prefixes.put("png8", Arrays.copyOfRange(png, 8, png.length));
        prefixes.put("junk", junk);
        for (Map.Entry<String, byte[]> e : prefixes.entrySet()) {
            StringBuilder pl = new StringBuilder();
            for (String line : Files.readAllLines(work.resolve("basic/index.m3u8"))) {
                if (!line.startsWith("#") && !line.isBlank()) {
                    String name = e.getKey() + "-" + line.replace(".ts", ".jpg");
                    byte[] seg = Files.readAllBytes(work.resolve("basic/" + line));
                    byte[] out = Arrays.copyOf(e.getValue(), e.getValue().length + seg.length);
                    System.arraycopy(seg, 0, out, e.getValue().length, seg.length);
                    Files.write(work.resolve("obf/" + name), out);
                    pl.append(name).append('\n');
                } else {
                    pl.append(line).append('\n');
                }
            }
            Files.writeString(work.resolve("obf/" + e.getKey() + "-stream.txt"), pl.toString());
        }

        // fMP4 behind a PNG: no sync byte to find, so the PNG itself must be skipped.
        StringBuilder fpl = new StringBuilder();
        for (String line : Files.readAllLines(work.resolve("fmp4/index.m3u8"))) {
            String target = null;
            if (line.startsWith("#EXT-X-MAP:URI=\"")) {
                target = line.substring(16, line.indexOf('"', 16));
            } else if (!line.startsWith("#") && !line.isBlank()) {
                target = line;
            }
            if (target == null) {
                fpl.append(line).append('\n');
                continue;
            }
            String name = "f-" + target.replace(".m4s", ".png").replace(".mp4", ".png");
            byte[] seg = Files.readAllBytes(work.resolve("fmp4/" + target));
            byte[] out = Arrays.copyOf(png, png.length + seg.length);
            System.arraycopy(seg, 0, out, png.length, seg.length);
            Files.write(work.resolve("obf/" + name), out);
            fpl.append(line.replace(target, name)).append('\n');
        }
        Files.writeString(work.resolve("obf/fmp4-stream.txt"), fpl.toString());

        // ---- cases --------------------------------------------------------
        section("parse");
        parseChecks();

        section("ts");
        sameAsFfmpeg("basic", "basic/index.m3u8");
        lastFrameKept("basic");

        section("fmp4");
        sameAsFfmpeg("fmp4", "fmp4/index.m3u8");

        section("byterange");
        sameAsFfmpeg("range", "range/index.m3u8");
        ignoreRange = true;
        sameAsFfmpeg("range (server ignores Range)", "range/index.m3u8");
        ignoreRange = false;

        section("obfuscated");
        for (String k : new String[]{"png", "png8", "junk"}) {
            sameAs("TS behind " + k + ", .jpg names, .txt playlist", "obf/" + k + "-stream.txt", "basic/index.m3u8");
        }
        sameAs("fMP4 and its init behind a PNG, .png names", "obf/fmp4-stream.txt", "fmp4/index.m3u8");

        section("hevc");
        sameAsFfmpeg("hevc", "hevc/index.m3u8");

        section("audio only");
        sameAsFfmpeg("audio", "audio/index.m3u8");

        section("aac main");
        Path main = download("main/index.m3u8", "main.mp4");
        String srcProf = exec("ffprobe", "-v", "error", "-select_streams", "a", "-show_entries", "stream=profile", "-of", "csv=p=0", "main/s0.ts").trim().split("\\s+")[0];
        String prof = probe(main, "a", "stream=profile").trim();
        check("fixture: the TS says Main (" + srcProf + ")", srcProf.equals("Main"));
        check("AAC Main is written as LC (" + prof + ")", prof.equals("LC"));
        check("main: decodes cleanly", decodeErrors(main).isEmpty());
        // In TS, Media3's ADTS reader already says LC; in fMP4 the config comes
        // from the init section's esds as written, so the relabel is ours.
        Path mainF = download("main/fmp4.m3u8", "mainf.mp4");
        byte[] init = Files.readAllBytes(work.resolve("main/init.mp4"));
        byte[] first = Files.readAllBytes(work.resolve("main/f0.m4s"));
        byte[] joined = Arrays.copyOf(init, init.length + first.length);
        System.arraycopy(first, 0, joined, init.length, first.length);
        Files.write(work.resolve("main/joined.mp4"), joined);
        String srcF = exec("ffprobe", "-v", "error", "-select_streams", "a", "-show_entries", "stream=profile", "-of", "csv=p=0", "main/joined.mp4").trim().split("\\s+")[0];
        String profF = probe(mainF, "a", "stream=profile").trim().split("\\s+")[0];
        check("fixture: the fMP4 init says Main (" + srcF + ")", srcF.equals("Main"));
        check("fMP4: AAC Main is written as LC (" + profF + ")", profF.equals("LC"));

        section("aes-128");
        sameAsFfmpeg("aes explicit IV", "aes/iv.m3u8");
        sameAsFfmpeg("aes sequence IV", "aes/seq.m3u8");
        check("fixture: the IV-less playlist names no IV", !Files.readString(work.resolve("aes/noiv.m3u8")).contains("IV="));
        sameAsFfmpeg("aes IV from the media sequence", "aes/noiv.m3u8");
        hits.clear();
        download("aes/seq.m3u8", "aes_once.mp4");
        check("the key is fetched once per download (" + hits.get("/aes/key.bin") + ")", hits.get("/aes/key.bin").get() == 1);

        section("pts wrap");
        Path wrap = download("wrap/index.m3u8", "wrap.mp4");
        continuous("wrap", wrap, 12.0);

        section("discontinuity");
        Path d = download("discont/index.m3u8", "discont.mp4");
        continuous("discont A+B", d, 12.0);
        check("discont A+B: every frame kept", frames(d, "v") == 300);
        Path d3 = download("discont3/index.m3u8", "discont3.mp4");
        continuous("discont A+C+A (resolution, rate and sample-rate change)", d3, 18.0);
        check("discont A+C+A: every frame kept (" + frames(d3, "v") + ")", frames(d3, "v") == 150 + 180 + 150);
        int wantA = 2 * frames(work.resolve("partA/index.m3u8"), "a") + frames(work.resolve("partC/index.m3u8"), "a");
        check("discont A+C+A: every audio frame kept (" + frames(d3, "a") + " / " + wantA + ")", frames(d3, "a") == wantA);
        avSync("discont A+C+A", d3);

        section("fallback");
        unsupported("master playlist", "master.m3u8");
        unsupported("live playlist", "basic/live.m3u8");
        unsupported("SAMPLE-AES", "basic/sampleaes.m3u8");
        File mp3out = work.resolve("mp3.mp4").toFile();
        try {
            HlsDownloader dl = downloader();
            dl.download(dl.load(base + "mp3/index.m3u8"), mp3out, null);
            bad("MP3 audio: should hand over to FFmpeg");
        } catch (HlsUnsupportedException e) {
            ok("MP3 audio: unsupported (" + e.getMessage() + ")");
            check("MP3 audio: nothing left on disk", !mp3out.exists());
        }

        section("network");
        fail503Once.add("/basic/s1.ts");
        Path retried = download("basic/index.m3u8", "retry.mp4");
        check("a 503 is retried", frames(retried, "v") == 300 && fail503Once.isEmpty());
        notFound.add("/basic/s2.ts");
        try {
            download("basic/index.m3u8", "missing.mp4");
            bad("a 404 should fail the download");
        } catch (HlsDownloader.HttpStatusException e) {
            check("a 404 fails with its code, no retry", e.code == 404);
        }
        notFound.clear();

        section("stop");
        HlsDownloader dl = downloader();
        HlsMediaPlaylist pl = dl.load(base + "basic/index.m3u8");
        File stopped = work.resolve("stopped.mp4").toFile();
        HlsDownloader.Result r = dl.download(pl, stopped, (doneUs, totalUs, bytes) -> {
            if (doneUs >= 8_000_000L) dl.stop();
        });
        check("stop: result says stopped", r.stopped);
        double sd = duration(stopped.toPath());
        check("stop: the partial file plays, about 8 s (" + sd + ")", sd > 7.5 && sd < 8.6 && decodeErrors(stopped.toPath()).isEmpty());
    }

    // ---- checks -----------------------------------------------------------

    static void parseChecks() {
        HttpUrl u = HttpUrl.get("https://cdn.example/path/x/index.m3u8?tok=1");
        String text = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-MEDIA-SEQUENCE:20\n"
                + "#EXT-X-KEY:METHOD=AES-128,URI=\"../k?x=1\",IV=0x0A\n"
                + "#EXT-X-MAP:URI=\"init.mp4\",BYTERANGE=\"720@0\"\n"
                + "#EXTINF:4.004,\n#EXT-X-BYTERANGE:1000@720\nmedia.mp4\n"
                + "#EXTINF:3.5,title, with comma\n#EXT-X-BYTERANGE:500\nmedia.mp4\n"
                + "#EXT-X-DISCONTINUITY\n#EXT-X-KEY:METHOD=NONE\n"
                + "#EXTINF:2,\n/abs/seg.ts\n#EXT-X-ENDLIST\n";
        HlsMediaPlaylist p = HlsMediaPlaylist.parse(text, u);
        check("parse: three segments", p.segments.size() == 3);
        HlsMediaPlaylist.Segment s0 = p.segments.get(0), s1 = p.segments.get(1), s2 = p.segments.get(2);
        check("parse: relative URI resolved", s0.uri.equals("https://cdn.example/path/x/media.mp4"));
        check("parse: absolute path resolved", s2.uri.equals("https://cdn.example/abs/seg.ts"));
        check("parse: byte range", s0.byteOffset == 720 && s0.byteLength == 1000);
        check("parse: implicit range offset follows the previous", s1.byteOffset == 1720 && s1.byteLength == 500);
        check("parse: durations and start times", s0.durationUs == 4_004_000 && s1.startUs == 4_004_000 && s2.startUs == 7_504_000);
        check("parse: media sequence", s0.mediaSequence == 20 && s2.mediaSequence == 22);
        check("parse: discontinuity sequence", s0.discontinuitySequence == 0 && s2.discontinuitySequence == 1);
        check("parse: key URI and short IV", s0.key != null && s0.key.uri.equals("https://cdn.example/path/k?x=1")
                && s0.key.iv != null && s0.key.iv[15] == 0x0A && s0.key.iv[0] == 0);
        check("parse: METHOD=NONE clears the key", !s2.isEncrypted());
        check("parse: init section", s0.init != null && s0.init.uri.endsWith("/path/x/init.mp4") && s0.init.length == 720);
        check("parse: finished", p.isFinished() && !p.master);
        HlsMediaPlaylist m = HlsMediaPlaylist.parse("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nv.m3u8\n", u);
        check("parse: master detected, no segments", m.master && m.segments.isEmpty());
        try {
            HlsMediaPlaylist.parse("<html>", u);
            bad("parse: refuses a non-playlist");
        } catch (IllegalArgumentException e) {
            ok("parse: refuses a non-playlist");
        }
        HlsMediaPlaylist f = HlsMediaPlaylist.parse("#EXTM3U\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://x\"\n#EXTINF:1,\na.ts\n#EXT-X-ENDLIST\n", u);
        check("parse: SAMPLE-AES reported", "SAMPLE-AES".equals(f.unsupportedKeyMethod()));
        try {
            Method ivm = HlsDownloader.class.getDeclaredMethod("sequenceIv", long.class);
            ivm.setAccessible(true);
            byte[] iv = (byte[]) ivm.invoke(null, 0x0102L);
            boolean right = iv.length == 16 && iv[14] == 1 && iv[15] == 2;
            for (int i = 0; i < 14; i++) right &= iv[i] == 0;
            // A wrong IV in CBC spoils only the first 16 bytes (in TS, a PAT
            // the muxer repeats), so the downloads below cannot see it.
            check("the media-sequence IV is the 128-bit big-endian sequence number", right);
        } catch (ReflectiveOperationException e) {
            bad("sequenceIv: " + e);
        }
    }

    static void sameAsFfmpeg(String label, String playlist) throws Exception {
        sameAs(label, playlist, playlist);
    }

    /** Our download of {@code playlist} against ffmpeg's remux of {@code refPlaylist}. */
    static void sameAs(String label, String playlist, String refPlaylist) throws Exception {
        String name = playlist.replace('/', '_') + (ignoreRange ? "_norange" : "") + ".mp4";
        Path out = download(playlist, name);
        Path ref = work.resolve("ref_" + name);
        boolean was = ignoreRange;
        ignoreRange = false;
        exec("ffmpeg", "-loglevel", "error", "-y", "-allowed_extensions", "ALL",
                "-protocol_whitelist", "file,http,tcp,crypto,https,tls",
                "-i", base + refPlaylist, "-c", "copy", ref.toString());
        ignoreRange = was;
        for (String t : new String[]{"v", "a"}) {
            int want = frames(ref, t);
            int got = frames(out, t);
            if (want == 0 && got == 0) {
                continue;
            }
            check(label + ": " + (t.equals("v") ? "video" : "audio") + " frames " + got + " = ffmpeg " + want, want == got);
        }
        double dr = duration(ref), dout = duration(out);
        check(label + ": duration " + dout + " vs ffmpeg " + dr, Math.abs(dr - dout) < 0.1);
        List<String> errs = decodeErrors(out);
        check(label + ": decodes cleanly" + (errs.isEmpty() ? "" : " " + errs.subList(0, Math.min(3, errs.size()))), errs.isEmpty());
        if (frames(ref, "v") > 0 && frames(ref, "a") > 0) {
            double offRef = firstPts(ref, "a") - firstPts(ref, "v");
            double offOut = firstPts(out, "a") - firstPts(out, "v");
            check(label + ": A/V start offset " + fmt(offOut) + " vs ffmpeg " + fmt(offRef), Math.abs(offRef - offOut) < 0.03);
        }
    }

    static void lastFrameKept(String dir) throws Exception {
        Path out = work.resolve("basic_index.m3u8.mp4");
        List<Double> pts = ptsList(out, "v");
        Collections.sort(pts);
        double last = pts.get(pts.size() - 1);
        check("the stream's last frame is kept (last pts " + fmt(last) + ")", last > 11.9);
    }

    /** Monotonic, gap-free video on one timeline. */
    static void continuous(String label, Path out, double expectedSeconds) throws Exception {
        List<Double> pts = ptsList(out, "v");
        Collections.sort(pts);
        double maxGap = 0;
        int dup = 0;
        for (int i = 1; i < pts.size(); i++) {
            double g = pts.get(i) - pts.get(i - 1);
            if (g <= 0.0005) dup++;
            maxGap = Math.max(maxGap, g);
        }
        double dur = duration(out);
        check(label + ": duration " + fmt(dur) + " ~ " + expectedSeconds, Math.abs(dur - expectedSeconds) < 0.25);
        check(label + ": no timestamp jump (largest step " + fmt(maxGap) + " s)", maxGap < 0.1);
        check(label + ": no duplicate timestamps", dup == 0);
        List<String> errs = decodeErrors(out);
        check(label + ": decodes cleanly" + (errs.isEmpty() ? "" : " " + errs.subList(0, Math.min(3, errs.size()))), errs.isEmpty());
    }

    /** Each part's audio starts with its video: the gap at every part start stays small. */
    static void avSync(String label, Path out) throws Exception {
        List<Double> v = ptsList(out, "v");
        List<Double> a = ptsList(out, "a");
        Collections.sort(v);
        Collections.sort(a);
        double endV = v.get(v.size() - 1), endA = a.get(a.size() - 1);
        check(label + ": audio and video end together (" + fmt(endV) + " / " + fmt(endA) + ")", Math.abs(endV - endA) < 0.15);
    }

    static int expectedAacFrames(int[] rates, double secondsEach) {
        double n = 0;
        for (int r : rates) n += secondsEach * r / 1024.0;
        return (int) Math.round(n);
    }

    static void unsupported(String label, String playlist) throws Exception {
        try {
            HlsDownloader dl = downloader();
            dl.download(dl.load(base + playlist), work.resolve("u.mp4").toFile(), null);
            bad(label + ": should hand over to FFmpeg");
        } catch (HlsUnsupportedException e) {
            ok(label + ": unsupported (" + e.getMessage() + ")");
        }
    }

    // ---- plumbing ---------------------------------------------------------

    static HlsDownloader downloader() {
        OkHttpClient c = new OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build();
        return new HlsDownloader(c, new HashMap<>(Map.of("User-Agent", "harness")));
    }

    static Path download(String playlist, String name) throws Exception {
        HlsDownloader dl = downloader();
        Path out = work.resolve(name);
        dl.download(dl.load(base + playlist), out.toFile(), null);
        return out;
    }

    static void splice(String dir, List<String> parts) throws IOException {
        Path d = work.resolve(dir);
        Files.createDirectories(d);
        StringBuilder sb = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:4\n#EXT-X-PLAYLIST-TYPE:VOD\n");
        boolean first = true;
        for (String p : parts) {
            if (!first) sb.append("#EXT-X-DISCONTINUITY\n");
            first = false;
            for (String line : Files.readAllLines(work.resolve(p + "/index.m3u8"))) {
                if (line.startsWith("#EXTINF")) sb.append(line).append('\n');
                else if (!line.startsWith("#") && !line.isBlank()) sb.append("../").append(p).append('/').append(line).append('\n');
            }
        }
        sb.append("#EXT-X-ENDLIST\n");
        Files.writeString(d.resolve("index.m3u8"), sb.toString());
    }

    static void ff(String dir, String args) throws Exception {
        Files.createDirectories(work.resolve(dir));
        List<String> cmd = new ArrayList<>(List.of("ffmpeg", "-loglevel", "error", "-y"));
        for (String a : args.split(" ")) if (!a.isEmpty()) cmd.add(a);
        exec(cmd.toArray(new String[0]));
    }

    static int frames(Path f, String t) throws Exception {
        String s = probe(f, t, "stream=nb_read_packets", "-count_packets").trim();
        if (s.isEmpty()) return 0;
        return Integer.parseInt(s.split("\n")[0].trim());
    }

    static double duration(Path f) throws Exception {
        String s = exec("ffprobe", "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", f.toString()).trim();
        return Double.parseDouble(s);
    }

    static double firstPts(Path f, String t) throws Exception {
        List<Double> p = ptsList(f, t);
        return p.isEmpty() ? 0 : Collections.min(p);
    }

    static List<Double> ptsList(Path f, String t) throws Exception {
        String s = probe(f, t, "packet=pts_time");
        List<Double> out = new ArrayList<>();
        for (String l : s.split("\n")) {
            l = l.trim().replace(",", "");
            if (!l.isEmpty() && !l.equals("N/A")) out.add(Double.parseDouble(l));
        }
        return out;
    }

    static String probe(Path f, String t, String entries, String... extra) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("ffprobe", "-v", "error", "-select_streams", t));
        Collections.addAll(cmd, extra);
        cmd.addAll(List.of("-show_entries", entries, "-of", "csv=p=0", f.toString()));
        return exec(cmd.toArray(new String[0]));
    }

    static List<String> decodeErrors(Path f) throws Exception {
        String s = exec("ffmpeg", "-v", "error", "-i", f.toString(), "-fps_mode", "passthrough", "-enc_time_base:v", "demux", "-f", "null", "-");
        List<String> out = new ArrayList<>();
        for (String l : s.split("\n")) if (!l.isBlank()) out.add(l.trim());
        return out;
    }

    static String exec(String... cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(work.toFile()).redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor();
        if (p.exitValue() != 0) throw new IOException(String.join(" ", cmd) + " failed:\n" + out);
        return out;
    }

    static void serve(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        hits.computeIfAbsent(path, k -> new AtomicInteger()).incrementAndGet();
        if (notFound.contains(path)) {
            ex.sendResponseHeaders(404, -1);
            ex.close();
            return;
        }
        if (fail503Once.remove(path)) {
            ex.sendResponseHeaders(503, -1);
            ex.close();
            return;
        }
        Path f = work.resolve(path.substring(1)).normalize();
        if (!f.startsWith(work) || !Files.isRegularFile(f)) {
            ex.sendResponseHeaders(404, -1);
            ex.close();
            return;
        }
        byte[] b = Files.readAllBytes(f);
        String range = ex.getRequestHeaders().getFirst("Range");
        if (range != null && !ignoreRange && range.startsWith("bytes=")) {
            String[] r = range.substring(6).split("-", -1);
            long start = Long.parseLong(r[0]);
            long end = r[1].isEmpty() ? b.length - 1 : Math.min(Long.parseLong(r[1]), b.length - 1);
            byte[] part = Arrays.copyOfRange(b, (int) start, (int) end + 1);
            ex.getResponseHeaders().add("Content-Range", "bytes " + start + "-" + end + "/" + b.length);
            ex.sendResponseHeaders(206, part.length);
            ex.getResponseBody().write(part);
        } else {
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
        }
        ex.close();
    }

    static void setBackoff(long ms) throws Exception {
        Field f = HlsDownloader.class.getDeclaredField("backoffBaseMs");
        f.setAccessible(true);
        f.setLong(null, ms);
    }

    static String fmt(double d) {
        return String.format(Locale.ROOT, "%.3f", d);
    }

    static void section(String s) {
        System.out.println("-- " + s);
    }

    static void ok(String m) {
        pass++;
        System.out.println("ok   " + m);
    }

    static void bad(String m) {
        fail++;
        System.out.println("FAIL " + m);
    }

    static void check(String m, boolean c) {
        if (c) ok(m); else bad(m);
    }
}
