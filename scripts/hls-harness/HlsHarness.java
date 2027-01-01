import androidx.media3.extractor.mp4.Mp4Extractor;
import androidx.media3.common.C;
import androidx.media3.extractor.text.SubtitleParser;
import com.solarized.firedown.hls.HlsDownloader;
import com.solarized.firedown.hls.HlsMasterResolver;
import com.solarized.firedown.hls.HlsMediaPlaylist;
import com.solarized.firedown.hls.HlsUnsupportedException;
import com.solarized.firedown.hls.Mp4Recovery;
import com.solarized.firedown.hls.KeyCache;
import com.solarized.firedown.hls.SampleAes;
import com.solarized.firedown.hls.TrackMerger;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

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
    /** Send half the body under the full Content-Length, then close: a dropped connection. */
    static final Set<String> dropOnce = ConcurrentHashMap.newKeySet();
    static final Set<String> dropAlways = ConcurrentHashMap.newKeySet();
    /** Chunked answer cut mid-packet, closed cleanly: a truncation nothing flags. */
    static final Set<String> truncOnce = ConcurrentHashMap.newKeySet();
    /** Headers, then nothing for 30 s. */
    static final Set<String> stall = ConcurrentHashMap.newKeySet();
    /** Answers 416 to a GET with no Range (a range-only streaming endpoint). */
    static final Set<String> rangeOnly = ConcurrentHashMap.newKeySet();
    /** Under this directory a GET without a Range is refused with this status (0: no such directory). */
    static volatile String needsRangeDir = "";
    static volatile int needsRangeStatus;
    /** Under this directory every Range is refused with a 416. */
    static volatile String noRangeDir = "";
    /** Paths answered 425 this many times more. */
    static final Map<String, AtomicInteger> tooEarly = new ConcurrentHashMap<>();
    /** Sends the first half with no length and closes cleanly, on every request. */
    static final Set<String> cutClean = ConcurrentHashMap.newKeySet();
    /** Paths answered as a slow internet radio stream: icy-* headers, 2 KB, then a long wait. */
    static final Set<String> icySlow = ConcurrentHashMap.newKeySet();
    /** Paths answered chunked up to this offset, then held open (a stall a stop ends). */
    static final Map<String, Integer> stallAt = new ConcurrentHashMap<>();
    /** Paths served one byte per 100 ms (a server that never stalls outright). */
    static final Set<String> drip = ConcurrentHashMap.newKeySet();
    /** Paths answered chunked and closed cleanly at this offset (mid TS packet). */
    static final Map<String, Integer> cutAt = new ConcurrentHashMap<>();
    /** Paths answered whole with no Content-Length (chunked), when no Range is asked for. */
    static final Set<String> chunked = ConcurrentHashMap.newKeySet();
    static final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();
    /** The Cookie each request carried, by Host + path ("" for none). */
    static final Map<String, String> cookies = new ConcurrentHashMap<>();

    public static void main(String[] args) throws Exception {
        if (args.length > 1 && args[1].equals("child")) {
            // One download in a JVM with a small heap: work, "child", playlist URL, output.
            HlsDownloader dl = downloader();
            HlsDownloader.Result r = dl.download(dl.load(args[2]), new File(args[3]), null);
            System.out.println("samples=" + r.samples + " heapMax=" + Runtime.getRuntime().maxMemory());
            System.exit(0);
        }
        work = Path.of(args[0]);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", HlsHarness::serve);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        setBackoff(5);
        patience(1000);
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

    static void boundsFixtures(String av, String gop1, String aac) throws Exception {
        ff("lv", av + " -t 20 " + gop1 + " " + aac + " -f hls -hls_time 1 -hls_playlist_type vod -hls_segment_filename lv/s%d.ts lv/index.m3u8");
        for (String d : new String[]{"lf", "lg"}) {
            ff(d, (d.equals("lf") ? av : av.replace("testsrc2", "testsrc")) + " -t 8 " + gop1 + " " + aac
                    + " -f hls -hls_time 1 -hls_playlist_type vod -hls_segment_type fmp4 -hls_fmp4_init_filename init.mp4 -hls_segment_filename "
                    + d + "/s%d.m4s " + d + "/index.m3u8");
        }
    }

    static void run() throws Exception {
        if ("bounds".equals(System.getenv("HLS_ONLY"))) {
            // What ends a recording and what does not, with its own few fixtures.
            section("live bounds");
            if (!"0".equals(System.getenv("HLS_LONG"))) over4Gb();
            if ("only".equals(System.getenv("HLS_LONG"))) return;
            boundsFixtures("-f lavfi -i testsrc2=size=320x240:rate=25 -f lavfi -i sine=frequency=440:sample_rate=44100",
                    "-c:v libx264 -g 25 -keyint_min 25 -sc_threshold 0 -bf 2 -pix_fmt yuv420p -preset ultrafast", "-c:a aac -b:a 96k");
            setStatic("liveEndMs", 1000);
            setStatic("liveSegmentOutageMs", 500);
            liveBounds();
            return;
        }
        if ("fetch".equals(System.getenv("HLS_ONLY"))) {
            section("fetch policy");
            fetchPolicy();
            return;
        }
        if ("copy".equals(System.getenv("HLS_ONLY"))) {
            FileCopyCheck.run();
            return;
        }
        if ("exotic".equals(System.getenv("HLS_ONLY"))) {
            // Its own fixtures (Media3's test streams, a few FFmpeg ones).
            section("exotic");
            ExoticCodecs.run();
            return;
        }
        if ("probe".equals(System.getenv("HLS_ONLY"))) {
            // The Java metadata probe against ffprobe.
            section("probe");
            ProbeHarness.run();
            return;
        }
        if ("stills".equals(System.getenv("HLS_ONLY"))) {
            Path stills = work.resolve("probe");
            Files.createDirectories(stills);
            Keyframes.out = stills;
            Stills.run(new OkHttpClient(), stills);
            return;
        }
        if ("dash".equals(System.getenv("HLS_ONLY"))) {
            // The Java DASH reader, against FFmpeg's copy of the same manifests.
            section("dash");
            DashHarness.run();
            return;
        }
        if ("sabr".equals(System.getenv("HLS_ONLY"))) {
            // The SABR download's repair: the real inline muxer's output rewritten in Java.
            section("sabr remux");
            SabrRemux.run();
            return;
        }
        if ("interlaced".equals(System.getenv("HLS_ONLY"))) {
            section("interlaced");
            Interlaced.run();
            return;
        }
        if ("extract".equals(System.getenv("HLS_ONLY"))) {
            // The audio extraction: its own fixtures, compared with FFmpeg's copy.
            section("extract audio");
            ExtractAudio.run();
            return;
        }
        // ---- fixtures -----------------------------------------------------
        String av = "-f lavfi -i testsrc2=size=320x240:rate=25 -f lavfi -i sine=frequency=440:sample_rate=44100";
        String h264 = "-c:v libx264 -g 50 -bf 2 -pix_fmt yuv420p -preset ultrafast";
        String aac = "-c:a aac -b:a 96k";
        ff("basic", av + " -t 12 " + h264 + " " + aac + " -f hls -hls_time 4 -hls_playlist_type vod -hls_segment_filename basic/s%d.ts basic/index.m3u8");
        ff("fmp4", av + " -t 12 " + h264 + " " + aac + " -f hls -hls_time 4 -hls_playlist_type vod -hls_segment_type fmp4 -hls_fmp4_init_filename init.mp4 -hls_segment_filename fmp4/s%d.m4s fmp4/index.m3u8");
        ff("range", av + " -t 12 " + h264 + " " + aac + " -f hls -hls_time 4 -hls_playlist_type vod -hls_flags single_file range/index.m3u8");
        ff("hevc", av + " -t 8 -c:v libx265 -x265-params log-level=error -g 50 -bf 2 -pix_fmt yuv420p -preset ultrafast " + aac + " -f hls -hls_time 4 -hls_playlist_type vod -hls_segment_filename hevc/s%d.ts hevc/index.m3u8");
        ff("mp3", av + " -t 8 " + h264 + " -c:a libmp3lame -f hls -hls_time 4 -hls_playlist_type vod -hls_segment_filename mp3/s%d.ts mp3/index.m3u8");
        // Broadcast and radio codecs the MP4 writer gets from ExtraSampleEntries.
        ff("ac3", av + " -t 8 " + h264 + " -c:a ac3 -b:a 192k -ac 2 -f hls -hls_time 4 -hls_playlist_type vod -hls_segment_filename ac3/s%d.ts ac3/index.m3u8");
        ff("ac351", "-f lavfi -i testsrc2=size=320x240:rate=25 -f lavfi -i sine=frequency=440:sample_rate=48000 -t 8 " + h264 + " -c:a ac3 -b:a 384k -ac 6 -f hls -hls_time 4 -hls_playlist_type vod -hls_segment_filename ac351/s%d.ts ac351/index.m3u8");
        ff("eac3", av + " -t 8 " + h264 + " -c:a eac3 -b:a 192k -f hls -hls_time 4 -hls_playlist_type vod -hls_segment_filename eac3/s%d.ts eac3/index.m3u8");
        ff("mp2", av + " -t 8 " + h264 + " -c:a mp2 -b:a 192k -f hls -hls_time 4 -hls_playlist_type vod -hls_segment_filename mp2/s%d.ts mp2/index.m3u8");
        // Lossless audio in fMP4 (FLAC 48 kHz 24-bit, FLAC 96 kHz, ALAC).
        String fm = " -f hls -hls_time 4 -hls_playlist_type vod -hls_segment_type fmp4 -hls_fmp4_init_filename init.mp4 -hls_segment_filename ";
        ff("flac", "-f lavfi -i testsrc2=size=320x240:rate=25 -f lavfi -i sine=frequency=440:sample_rate=48000 -t 8 " + h264 + " -c:a flac -sample_fmt s32 -bits_per_raw_sample 24" + fm + "flac/s%d.m4s flac/index.m3u8");
        ff("flac96", "-f lavfi -i testsrc2=size=320x240:rate=25 -f lavfi -i sine=frequency=440:sample_rate=96000 -t 8 " + h264 + " -c:a flac" + fm + "flac96/s%d.m4s flac96/index.m3u8");
        ff("alac", av + " -t 8 " + h264 + " -c:a alac" + fm + "alac/s%d.m4s alac/index.m3u8");
        ff("mpeg2", av + " -t 8 -c:v mpeg2video -g 25 -bf 2 -b:v 2M " + aac + " -f hls -hls_time 4 -hls_playlist_type vod -hls_segment_filename mpeg2/s%d.ts mpeg2/index.m3u8");
        // MPEG program stream segments (FFmpeg's HLS reads any container it knows).
        // preload=0: with the VOB muxer's default 0.5 s preload, the segment
        // muxer starts every file after the first 0.5 s early (overlapping).
        // -threads 1: the packet layout depends on the encoder's threads; one
        // thread gives packets that start two pictures (Mpeg2Times) on every machine.
        String ps = " -threads 1 -f segment -segment_format vob -segment_format_options preload=0 -segment_time 4"
                + " -segment_list_type m3u8 -segment_list ";
        ff("ps", av + " -t 8 -c:v mpeg2video -g 25 -bf 2 -b:v 2M -c:a mp2 -b:a 192k" + ps + "ps/index.m3u8 ps/s%d.mpg");
        ff("psac3", av + " -t 8 -c:v mpeg2video -g 25 -bf 2 -b:v 2M -c:a ac3 -b:a 192k" + ps + "psac3/index.m3u8 psac3/s%d.mpg");
        // Two AC-3 languages in private stream 1 (substreams 0x80 and 0x81); and an MPEG-1 system stream.
        ff("psac3x2", av + " -t 8 -map 0:v -map 1:a -map 1:a -c:v mpeg2video -g 25 -bf 2 -b:v 2M -c:a ac3 -b:a 192k"
                + ps + "psac3x2/index.m3u8 psac3x2/s%d.mpg");
        ff("psmpeg1", av + " -t 8 -c:v mpeg1video -g 25 -c:a mp2" + ps.replace("vob", "mpeg") + "psmpeg1/index.m3u8 psmpeg1/s%d.mpg");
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
        // Live sources: 1 s segments, a keyframe at each, two programmes for a splice.
        String gop1 = "-c:v libx264 -g 25 -keyint_min 25 -sc_threshold 0 -bf 2 -pix_fmt yuv420p -preset ultrafast";
        boundsFixtures(av, gop1, aac);
        ff("lp", "-f lavfi -i testsrc2=size=320x240:rate=25 -t 20 " + gop1 + " -an -muxdelay 0 -muxpreload 0 -output_ts_offset 10 -f hls -hls_time 1 -hls_playlist_type vod -hls_segment_filename lp/v%d.ts lp/v.m3u8");
        ff("lp", "-f lavfi -i sine=frequency=440:sample_rate=44100 -t 20 " + aac + " -muxdelay 0 -muxpreload 0 -output_ts_offset 10 -f hls -hls_time 2 -hls_playlist_type vod -hls_segment_filename lp/a%d.ts lp/a.m3u8");
        // A programme 12 s later on the clock: a jump the remuxer does not take for a splice by itself.
        ff("lw2", "-f lavfi -i testsrc=size=320x240:rate=25 -f lavfi -i sine=frequency=880:sample_rate=44100 -t 16 " + gop1 + " " + aac + " -output_ts_offset 20 -f hls -hls_time 1 -hls_playlist_type vod -hls_segment_filename lw2/s%d.ts lw2/index.m3u8");
        ff("lw", "-f lavfi -i testsrc=size=320x240:rate=25 -f lavfi -i sine=frequency=880:sample_rate=44100 -t 10 " + gop1 + " " + aac + " -output_ts_offset 5000 -f hls -hls_time 1 -hls_playlist_type vod -hls_segment_filename lw/s%d.ts lw/index.m3u8");
        String basicText = Files.readString(work.resolve("basic/index.m3u8"));
        Files.writeString(work.resolve("basic/live.m3u8"), basicText.replace("#EXT-X-ENDLIST\n", "").replace("#EXT-X-PLAYLIST-TYPE:VOD\n", ""));
        Files.writeString(work.resolve("basic/fairplay.m3u8"), basicText.replace("#EXTINF",
                "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://k\",KEYFORMAT=\"com.apple.streamingkeydelivery\"\n#EXTINF"));
        sampleAesFixtures(key);
        ff("cn", av + " -t 6 " + h264 + " " + aac + " -f hls -hls_time 2 -hls_segment_type fmp4 -hls_fmp4_init_filename init.mp4"
                + " -hls_playlist_type vod -hls_segment_filename cn/s%d.m4s cn/index.m3u8");
        commonEncryptionFixtures();
        packedFixtures();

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

        // Twitch-style ad breaks: content, an ad at another resolution, frame
        // rate AND sample rate, content, an ad with no audio at all, content.
        ff("content", av + " -t 6 " + h264.replace("320x240", "") + " " + aac + " -f hls -hls_time 3 -hls_playlist_type vod -hls_segment_filename content/c%d.ts content/index.m3u8");
        ff("ad48", "-f lavfi -i testsrc=size=1280x720:rate=30 -f lavfi -i sine=frequency=1000:sample_rate=48000 -t 4 " + h264 + " " + aac + " -output_ts_offset 7000 -f hls -hls_time 2 -hls_playlist_type vod -hls_segment_filename ad48/a%d.ts ad48/index.m3u8");
        ff("admute", "-f lavfi -i testsrc=size=640x360:rate=30 -t 4 " + h264 + " -output_ts_offset 300 -f hls -hls_time 2 -hls_playlist_type vod -hls_segment_filename admute/m%d.ts admute/index.m3u8");
        splice("ads", List.of("content", "ad48", "content", "admute", "content"));
        String adsText = Files.readString(work.resolve("ads/index.m3u8"));
        Files.writeString(work.resolve("ads/twitch.m3u8"), adsText
                .replace("#EXT-X-PLAYLIST-TYPE:VOD\n", "#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-TWITCH-ELAPSED-SECS:0.000\n#EXT-X-PROGRAM-DATE-TIME:2026-12-30T10:00:00.000Z\n")
                .replace("#EXT-X-DISCONTINUITY\n", "#EXT-X-DISCONTINUITY\n#EXT-X-DATERANGE:ID=\"stitched-ad-1\",CLASS=\"twitch-stitched-ad\",START-DATE=\"2026-12-30T10:00:06.000Z\",DURATION=4.000\n#EXT-X-CUE-OUT:4.000\n")
                .replace("#EXT-X-ENDLIST", "#EXT-X-TWITCH-PREFETCH:https://example.invalid/next.ts\n#EXT-X-ENDLIST"));

        // Key rotation: a different key per segment, explicit and implicit IVs mixed.
        Files.createDirectories(work.resolve("rot"));
        StringBuilder rot = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:4\n#EXT-X-MEDIA-SEQUENCE:40\n#EXT-X-PLAYLIST-TYPE:VOD\n");
        int segNo = 0;
        for (String line : Files.readAllLines(work.resolve("basic/index.m3u8"))) {
            if (line.startsWith("#EXTINF")) {
                rot.append(line).append('\n');
            } else if (!line.startsWith("#") && !line.isBlank()) {
                byte[] k = new byte[16];
                Arrays.fill(k, (byte) (17 + segNo));
                Files.write(work.resolve("rot/k" + segNo + ".bin"), k);
                byte[] iv = new byte[16];
                String ivAttr = "";
                if (segNo % 2 == 0) {
                    iv[15] = (byte) (40 + segNo);
                } else {
                    Arrays.fill(iv, (byte) (0x5A + segNo));
                    ivAttr = ",IV=0x" + HexFormat.of().formatHex(iv);
                }
                Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
                c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(k, "AES"), new IvParameterSpec(iv));
                Files.write(work.resolve("rot/s" + segNo + ".ts"), c.doFinal(Files.readAllBytes(work.resolve("basic/" + line))));
                rot.append("#EXT-X-KEY:METHOD=AES-128,URI=\"k").append(segNo).append(".bin\"").append(ivAttr).append('\n');
                rot.append("s").append(segNo).append(".ts\n");
                segNo++;
            }
        }
        rot.append("#EXT-X-ENDLIST\n");
        // EXTINF must come right before its URI: move each KEY line above its EXTINF.
        Files.writeString(work.resolve("rot/index.m3u8"), rot.toString().replaceAll("(#EXTINF:[^\n]*\n)(#EXT-X-KEY:[^\n]*\n)", "$2$1"));

        // fMP4 with a new init section at each discontinuity.
        ff("fmpB", "-f lavfi -i testsrc=size=640x360:rate=25 -f lavfi -i sine=frequency=880:sample_rate=44100 -t 6 " + h264 + " " + aac + " -f hls -hls_time 3 -hls_playlist_type vod -hls_segment_type fmp4 -hls_fmp4_init_filename init.mp4 -hls_segment_filename fmpB/s%d.m4s fmpB/index.m3u8");
        StringBuilder fsp = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:4\n#EXT-X-PLAYLIST-TYPE:VOD\n");
        boolean firstPart = true;
        for (String part : new String[]{"fmp4", "fmpB", "fmp4"}) {
            if (!firstPart) fsp.append("#EXT-X-DISCONTINUITY\n");
            firstPart = false;
            for (String line : Files.readAllLines(work.resolve(part + "/index.m3u8"))) {
                if (line.startsWith("#EXT-X-MAP:URI=\"")) {
                    fsp.append("#EXT-X-MAP:URI=\"../").append(part).append('/').append(line.substring(16)).append('\n');
                } else if (line.startsWith("#EXTINF")) {
                    fsp.append(line).append('\n');
                } else if (!line.startsWith("#") && !line.isBlank()) {
                    fsp.append("../").append(part).append('/').append(line).append('\n');
                }
            }
        }
        fsp.append("#EXT-X-ENDLIST\n");
        Files.createDirectories(work.resolve("fsplice"));
        Files.writeString(work.resolve("fsplice/index.m3u8"), fsp.toString());

        // EXT-X-GAP: the marked segment does not exist and must not be asked for.
        Files.writeString(work.resolve("basic/gap.m3u8"), basicText.replace("#EXTINF:4.000000,\ns1.ts", "#EXT-X-GAP\n#EXTINF:4.000000,\nmissing.ts"));

        // A long GOP cut by time: the later segments start between keyframes.
        ff("gop", av + " -t 8 -c:v libx264 -flags:v +global_header -bsf:v dump_extra=freq=all -g 75 -keyint_min 75 -sc_threshold 0 -bf 2 -pix_fmt yuv420p -preset ultrafast " + aac + " -f hls -hls_time 2 -hls_flags split_by_time -hls_playlist_type vod -hls_segment_filename gop/g%d.ts gop/index.m3u8");
        // One keyframe at the start; the later segments carry the parameter
        // sets before every frame (dump_extra: x264's repeat-headers repeats
        // them only at keyframes) but no keyframe, or (nosps) neither.
        ff("nokey", av + " -t 8 -c:v libx264 -flags:v +global_header -bsf:v dump_extra=freq=all -g 1000 -keyint_min 1000 -sc_threshold 0 -bf 2 -pix_fmt yuv420p -preset ultrafast " + aac + " -f hls -hls_time 2 -hls_flags split_by_time -hls_playlist_type vod -hls_segment_filename nokey/n%d.ts nokey/index.m3u8");
        ff("nosps", av + " -t 8 -c:v libx264 -g 1000 -keyint_min 1000 -sc_threshold 0 -bf 2 -pix_fmt yuv420p -preset ultrafast " + aac + " -f hls -hls_time 2 -hls_flags split_by_time -hls_playlist_type vod -hls_segment_filename nosps/n%d.ts nosps/index.m3u8");
        List<String> gopSegs = segmentLines("gop/index.m3u8");
        StringBuilder midGop = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:4\n#EXT-X-PLAYLIST-TYPE:VOD\n");
        for (String l : segmentLines("partA/index.m3u8")) midGop.append("#EXTINF:3.0,\n../partA/").append(l).append('\n');
        midGop.append("#EXT-X-DISCONTINUITY\n");
        for (String l : gopSegs.subList(1, gopSegs.size())) midGop.append("#EXTINF:2.0,\n../gop/").append(l).append('\n');
        midGop.append("#EXT-X-ENDLIST\n");
        Files.createDirectories(work.resolve("midgop"));
        Files.writeString(work.resolve("midgop/index.m3u8"), midGop.toString());
        List<String> nokeySegs = segmentLines("nokey/index.m3u8");
        StringBuilder nk = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:4\n#EXT-X-PLAYLIST-TYPE:VOD\n");
        for (String l : nokeySegs.subList(1, nokeySegs.size())) nk.append("#EXTINF:2.0,\n").append(l).append('\n');
        nk.append("#EXT-X-ENDLIST\n");
        Files.writeString(work.resolve("nokey/late.m3u8"), nk.toString());
        Files.writeString(work.resolve("nosps/late.m3u8"), nk.toString());
        // Keyframes every 2 s in 1 s segments, the first segment left out: the
        // stream starts a second before a keyframe (a live window's edge).
        ff("keylate", av + " -t 8 -c:v libx264 -g 50 -keyint_min 50 -sc_threshold 0 -bf 2 -pix_fmt yuv420p -preset ultrafast " + aac
                + " -f hls -hls_time 1 -hls_flags split_by_time -hls_playlist_type vod -hls_segment_filename keylate/k%d.ts keylate/index.m3u8");
        List<String> keySegs = segmentLines("keylate/index.m3u8");
        StringBuilder kl = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-PLAYLIST-TYPE:VOD\n");
        for (String l : keySegs.subList(1, keySegs.size())) kl.append("#EXTINF:1.0,\n").append(l).append('\n');
        Files.writeString(work.resolve("keylate/late.m3u8"), kl.append("#EXT-X-ENDLIST\n").toString());

        // Splices with no EXT-X-DISCONTINUITY: the timestamps leap forward
        // (A then B, B starts 5000 s later) or back (B then A).
        Files.writeString(work.resolve("discont/untagged.m3u8"), Files.readString(work.resolve("discont/index.m3u8")).replace("#EXT-X-DISCONTINUITY\n", ""));
        splice("discontBA", List.of("partB", "partA"));
        Files.writeString(work.resolve("discontBA/untagged.m3u8"), Files.readString(work.resolve("discontBA/index.m3u8")).replace("#EXT-X-DISCONTINUITY\n", ""));

        // AES-128 fMP4 (ffmpeg cannot write it): the init section encrypted with
        // the key in force at EXT-X-MAP, the segments with another; and a clear
        // init followed by encrypted segments.
        Files.createDirectories(work.resolve("fenc"));
        byte[] k0 = new byte[16];
        byte[] k1 = new byte[16];
        Arrays.fill(k0, (byte) 0x31);
        Arrays.fill(k1, (byte) 0x72);
        byte[] iv0 = new byte[16];
        iv0[15] = 9;
        byte[] iv1 = new byte[16];
        Arrays.fill(iv1, (byte) 0x44);
        Files.write(work.resolve("fenc/k0.bin"), k0);
        Files.write(work.resolve("fenc/k1.bin"), k1);
        Files.write(work.resolve("fenc/init.enc"), aes(k0, iv0, Files.readAllBytes(work.resolve("fmp4/init.mp4"))));
        StringBuilder fencA = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:4\n#EXT-X-PLAYLIST-TYPE:VOD\n");
        StringBuilder fencB = new StringBuilder(fencA);
        fencA.append("#EXT-X-KEY:METHOD=AES-128,URI=\"k0.bin\",IV=0x").append(HexFormat.of().formatHex(iv0)).append("\n#EXT-X-MAP:URI=\"init.enc\"\n");
        fencB.append("#EXT-X-MAP:URI=\"../fmp4/init.mp4\"\n");
        String segKey = "#EXT-X-KEY:METHOD=AES-128,URI=\"k1.bin\",IV=0x" + HexFormat.of().formatHex(iv1) + "\n";
        fencA.append(segKey);
        fencB.append(segKey);
        for (String l : segmentLines("fmp4/index.m3u8")) {
            Files.write(work.resolve("fenc/" + l), aes(k1, iv1, Files.readAllBytes(work.resolve("fmp4/" + l))));
            fencA.append("#EXTINF:4.0,\n").append(l).append('\n');
            fencB.append("#EXTINF:4.0,\n").append(l).append('\n');
        }
        fencA.append("#EXT-X-ENDLIST\n");
        fencB.append("#EXT-X-ENDLIST\n");
        Files.writeString(work.resolve("fenc/encinit.m3u8"), fencA.toString());
        Files.writeString(work.resolve("fenc/clearinit.m3u8"), fencB.toString());

        // A segment whose length is not whole packets, the same on every fetch.
        Files.createDirectories(work.resolve("odd"));
        StringBuilder odd = new StringBuilder();
        for (String line : Files.readAllLines(work.resolve("basic/index.m3u8"))) {
            if (line.equals("s1.ts") || line.equals("s2.ts")) {
                byte[] b = Files.readAllBytes(work.resolve("basic/" + line));
                Files.write(work.resolve("odd/" + line), Arrays.copyOf(b, b.length + 100));
                odd.append(line).append('\n');
            } else if (!line.startsWith("#") && !line.isBlank()) {
                odd.append("../basic/").append(line).append('\n');
            } else {
                odd.append(line).append('\n');
            }
        }
        Files.writeString(work.resolve("odd/index.m3u8"), odd.toString());
        Files.writeString(work.resolve("basic/iframes.m3u8"), basicText.replace("#EXT-X-PLAYLIST-TYPE:VOD\n", "#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-I-FRAMES-ONLY\n"));

        // A 3-hour VOD: one 4 s segment, 2700 times, no discontinuity tags
        // (each repeat steps its timestamps back: an undeclared splice).
        ff("long", "-f lavfi -i testsrc2=size=64x64:rate=25 -f lavfi -i sine=frequency=440:sample_rate=44100 -t 4 -c:v libx264 -g 50 -bf 2 -pix_fmt yuv420p -preset ultrafast -b:v 40k -c:a aac -b:a 32k -f mpegts long/s.ts");
        StringBuilder lp = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:4\n#EXT-X-PLAYLIST-TYPE:VOD\n");
        for (int i = 0; i < LONG_REPEATS; i++) lp.append("#EXTINF:4.0,\ns.ts\n");
        lp.append("#EXT-X-ENDLIST\n");
        Files.writeString(work.resolve("long/index.m3u8"), lp.toString());

        // Separate track files, as the merge path gets them.
        // DASH SegmentBase: one fragmented MP4 per track, with a sidx.
        ff("mg", av + " -t 8 " + h264 + " " + aac + " -f dash -single_file 1 -seg_duration 2 -adaptation_sets ADAPT mg/dash.mpd");
        // Classic MP4 tracks, the video's moov at the end (the reader must seek).
        ff("mg", av.split(" -f lavfi -i sine")[0] + " -t 8 " + h264 + " -an mg/v_end.mp4");
        ff("mg", "-f lavfi -i sine=frequency=440:sample_rate=44100 -t 8 " + aac + " -movflags +faststart mg/a.m4a");
        // WebM: VP9 and Opus.
        ff("mg", av.split(" -f lavfi -i sine")[0] + " -t 6 -c:v libvpx-vp9 -deadline realtime -cpu-used 8 -b:v 300k -g 50 mg/v.webm");
        ff("mg", "-f lavfi -i sine=frequency=440:sample_rate=48000 -t 6 -c:a libopus -b:a 64k mg/a.webm");
        // Opus in MP4: Media3's MP4 parser hands the dOps body on big-endian.
        ff("mg", "-f lavfi -i sine=frequency=440:sample_rate=48000 -t 6 -c:a libopus -b:a 64k mg/a_opus.mp4");
        // Cut from a live stream: both tracks start 10 h in; the audio 0.5 s after the video.
        // (ffmpeg's fragmented MP4 ignores -output_ts_offset: the tfdt base times are patched.)
        ff("mg", av.split(" -f lavfi -i sine")[0] + " -t 8 " + h264 + " -an -movflags frag_keyframe+empty_moov+default_base_moof mg/v_live.mp4");
        ff("mg", "-f lavfi -i sine=frequency=440:sample_rate=44100 -t 7.5 " + aac + " -movflags frag_keyframe+empty_moov+default_base_moof mg/a_live.m4a");
        shiftTfdt(work.resolve("mg/v_live.mp4"), 36000.0);
        shiftTfdt(work.resolve("mg/a_live.m4a"), 36000.5);

        // ---- cases --------------------------------------------------------
        String only = System.getenv("HLS_ONLY");
        if (only != null) {
            // A quicker loop on one section: live, master.
            section(only);
            if (only.equals("live")) live();
            if (only.equals("subs")) subtitles();
            if (only.equals("master")) masters();
            if (only.equals("pairs")) pairs();
            if (only.equals("sampleaes")) sampleAes();
            if (only.equals("packed")) packed();
            if (only.equals("cenc")) commonEncryption();
            if (only.equals("exotic")) ExoticCodecs.run();
            if (only.equals("files")) SingleFiles.run();
            if (only.equals("merge")) mergeFiles();
            if (only.equals("stream")) {
                streamed();
                hugeSegment();
            }
            if (only.equals("codecs")) {
                codec("MP3 audio", "mp3/index.m3u8", "a", "mp3");
                codec("MP2 audio", "mp2/index.m3u8", "a", "mp2");
                codec("AC-3 audio", "ac3/index.m3u8", "a", "ac3");
                codec("AC-3 5.1 audio", "ac351/index.m3u8", "a", "ac3");
                codec("E-AC-3 audio", "eac3/index.m3u8", "a", "eac3");
                lossless("FLAC 24-bit in fMP4", "flac", "flac", "dfLa");
                lossless("FLAC 96 kHz in fMP4", "flac96", "flac", "dfLa");
                lossless("ALAC in fMP4", "alac", "alac", "alac");
                codec("MPEG-2 video", "mpeg2/index.m3u8", "v", "mpeg2video");
                codec("MPEG-PS segments (MPEG-2 + MP2)", "ps/index.m3u8", "v", "mpeg2video");
                codec("MPEG-PS segments (MPEG-2 + AC-3)", "psac3/index.m3u8", "a", "ac3");
                codec("MPEG-PS segments (two AC-3 languages: the first kept)", "psac3x2/index.m3u8", "a", "ac3");
                psMpeg1Refused();
            }
            return;
        }
        section("parse");
        parseChecks();

        section("ts");
        sameAsFfmpeg("basic", "basic/index.m3u8");
        lastFrameKept("basic");
        seekable("basic", work.resolve("basic_index.m3u8.mp4"), 6.5);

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

        section("common encryption");
        commonEncryption();

        section("packed audio");
        packed();

        section("sample-aes");
        sampleAes();

        section("broadcast codecs");
        codec("MP3 audio", "mp3/index.m3u8", "a", "mp3");
        codec("MP2 audio", "mp2/index.m3u8", "a", "mp2");
        codec("AC-3 audio", "ac3/index.m3u8", "a", "ac3");
        codec("AC-3 5.1 audio", "ac351/index.m3u8", "a", "ac3");
        codec("E-AC-3 audio", "eac3/index.m3u8", "a", "eac3");
        lossless("FLAC 24-bit in fMP4", "flac", "flac", "dfLa");
        lossless("FLAC 96 kHz in fMP4", "flac96", "flac", "dfLa");
        lossless("ALAC in fMP4", "alac", "alac", "alac");
        codec("MPEG-2 video", "mpeg2/index.m3u8", "v", "mpeg2video");
        codec("MPEG-PS segments (MPEG-2 + MP2)", "ps/index.m3u8", "v", "mpeg2video");
        codec("MPEG-PS segments (MPEG-2 + AC-3)", "psac3/index.m3u8", "a", "ac3");
        codec("MPEG-PS segments (two AC-3 languages: the first kept)", "psac3x2/index.m3u8", "a", "ac3");
        psMpeg1Refused();
        String layout = probe(work.resolve("ac351_index.m3u8.mp4"), "a", "stream=channels").trim();
        check("AC-3 5.1: six channels from dac3 (" + layout + ")", layout.startsWith("6"));

        section("exotic codecs");
        ExoticCodecs.run();

        section("extract audio");
        ExtractAudio.run();

        section("audio only");
        sameAsFfmpeg("audio", "audio/index.m3u8");
        // Cover art: the capture's picture as covr beside the title; the
        // sound is the same, players read it as the attached picture.
        ff("cover", "-f lavfi -i color=c=red:s=64x48 -frames:v 1 cover/c.jpg");
        byte[] jpeg = Files.readAllBytes(work.resolve("cover/c.jpg"));
        HlsDownloader dc = downloader();
        dc.setTags(Map.of("title", "A Space's title"));
        dc.setCover(jpeg);
        Path covered = work.resolve("covered.m4a");
        dc.download(dc.load(base + "audio/index.m3u8"), covered.toFile(), null);
        Path plainAudio = download("audio/index.m3u8", "plain-audio.m4a");
        String pic = exec("ffprobe", "-v", "error", "-select_streams", "v", "-show_entries",
                "stream=codec_name:stream_disposition=attached_pic", "-of", "csv=p=0", covered.toString()).trim();
        exec("ffmpeg", "-loglevel", "error", "-y", "-i", covered.toString(), "-map", "0:v", "-c", "copy", "-f", "image2",
                work.resolve("cover/out.jpg").toString());
        byte[] back = Files.exists(work.resolve("cover/out.jpg")) ? Files.readAllBytes(work.resolve("cover/out.jpg")) : new byte[0];
        check("cover: an audio file carries the picture as its attached picture (" + pic + ")",
                pic.startsWith("mjpeg") && pic.contains("1") && Arrays.equals(back, jpeg));
        check("cover: the title still there and the sound unchanged",
                exec("ffprobe", "-v", "error", "-show_entries", "format_tags=title", "-of", "csv=p=0", covered.toString())
                        .trim().equals("A Space's title")
                        && frames(covered, "a") == frames(plainAudio, "a") && decodeErrors(covered).isEmpty());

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

        // A single-use key: the server's second answer is a decoy.
        byte[] decoy = new byte[16];
        Arrays.fill(decoy, (byte) 0x5C);
        Files.write(work.resolve("aes/decoy.bin"), decoy);
        Files.writeString(work.resolve("aes/decoy.m3u8"), Files.readString(work.resolve("aes/iv.m3u8")).replace("key.bin", "decoy.bin"));
        failsWithError("a key that decrypts nothing (single-use, spent)", "aes/decoy.m3u8");
        check("a key that decrypts nothing: nothing left on disk", !Files.exists(work.resolve("u.mp4")));
        // The capture's FFmpeg probe got the real key first (FFmpegOkhttp records it).
        KeyCache.record(base + "aes/decoy.bin", Files.readAllBytes(work.resolve("aes/key.bin")));
        sameAs("single-use key spent by the probe: its copy is used", "aes/decoy.m3u8", "aes/iv.m3u8");
        KeyCache.clear();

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

        section("ad breaks (Twitch-style)");
        Path ads = download("ads/twitch.m3u8", "ads.mp4");
        int contentV = frames(work.resolve("content/index.m3u8"), "v");
        int contentA = frames(work.resolve("content/index.m3u8"), "a");
        int adV = frames(work.resolve("ad48/index.m3u8"), "v") + frames(work.resolve("admute/index.m3u8"), "v");
        check("ads: every video frame kept, ads included (" + frames(ads, "v") + " / " + (3 * contentV + adV) + ")", frames(ads, "v") == 3 * contentV + adV);
        check("ads: content audio kept, the 48 kHz ad's audio dropped (" + frames(ads, "a") + " / " + (3 * contentA) + ")", frames(ads, "a") == 3 * contentA);
        continuous("ads", ads, 3 * 6 + 4 + 4);
        avSync("ads", ads);
        String rate = probe(ads, "a", "stream=sample_rate").trim();
        check("ads: the audio track stays 44.1 kHz (" + rate + ")", rate.startsWith("44100"));
        check("ads: the Twitch tags are ignored, the prefetch not fetched", !hits.containsKey("/next.ts"));

        section("key rotation");
        sameAs("a key per segment, IVs explicit and implicit", "rot/index.m3u8", "basic/index.m3u8");

        section("fMP4 init change at a discontinuity");
        Path fs = download("fsplice/index.m3u8", "fsplice.mp4");
        int fv = 2 * frames(work.resolve("fmp4/index.m3u8"), "v") + frames(work.resolve("fmpB/index.m3u8"), "v");
        check("fMP4 splice: every video frame kept (" + frames(fs, "v") + " / " + fv + ")", frames(fs, "v") == fv);
        continuous("fMP4 splice", fs, 30.0);
        avSync("fMP4 splice", fs);

        section("gap");
        hits.clear();
        Path gap = download("basic/gap.m3u8", "gap.mp4");
        check("EXT-X-GAP: the gap segment is not asked for", !hits.containsKey("/basic/missing.ts"));
        check("EXT-X-GAP: the other segments are kept (" + frames(gap, "v") + ")", frames(gap, "v") == 200);
        check("EXT-X-GAP: decodes cleanly", decodeErrors(gap).isEmpty());

        section("connection drops");
        dropOnce.add("/basic/s1.ts");
        Path drop = download("basic/index.m3u8", "drop.mp4");
        check("a connection dropped mid-segment is retried, nothing lost (" + frames(drop, "v") + ")", frames(drop, "v") == 300 && dropOnce.isEmpty());
        truncOnce.add("/basic/s2.ts");
        Path trunc = download("basic/index.m3u8", "trunc.mp4");
        check("a segment cut mid-packet with no error is fetched again (" + frames(trunc, "v") + ")", frames(trunc, "v") == 300 && truncOnce.isEmpty());
        dropAlways.add("/basic/s1.ts");
        Path always = work.resolve("always.mp4");
        try {
            download("basic/index.m3u8", "always.mp4");
            bad("a segment that always drops must fail the download");
        } catch (HlsUnsupportedException e) {
            bad("a segment that always drops is an error, not a fallback: " + e.getMessage());
        } catch (IOException e) {
            ok("a segment that always drops fails the download (" + e.getClass().getSimpleName() + ")");
        }
        dropAlways.clear();

        section("stop while stalled");
        stall.add("/basic/s1.ts");
        HlsDownloader stallDl = downloader();
        HlsMediaPlaylist spl = stallDl.load(base + "basic/index.m3u8");
        File stalled = work.resolve("stalled.mp4").toFile();
        Thread stopper = new Thread(() -> {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException ignored) {
            }
            stallDl.stop();
        });
        long t0 = System.nanoTime();
        stopper.start();
        HlsDownloader.Result sr;
        try {
            sr = stallDl.download(spl, stalled, null);
        } catch (IOException e) {
            sr = null;
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        stall.clear();
        check("stop during a stalled read returns at once (" + ms + " ms)", ms < 4000);
        check("stop during a stalled read keeps what was written (" + (sr != null ? sr.samples : -1) + " samples)", sr != null && sr.stopped && sr.samples > 0 && decodeErrors(stalled.toPath()).isEmpty());

        section("finish (stop + thread interrupt)");
        stall.add("/basic/s1.ts");
        HlsDownloader finDl = downloader();
        HlsMediaPlaylist fpl2 = finDl.load(base + "basic/index.m3u8");
        File finished = work.resolve("finished.mp4").toFile();
        Thread worker = Thread.currentThread();
        Thread finisher = new Thread(() -> {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException ignored) {
            }
            // The engine's Finish: the stop flag, then an interrupt to unblock the read.
            finDl.stop();
            worker.interrupt();
        });
        finisher.start();
        HlsDownloader.Result fr;
        try {
            fr = finDl.download(fpl2, finished, null);
        } catch (IOException e) {
            fr = null;
            System.out.println("     finish threw " + e);
        }
        Thread.interrupted();
        finisher.join();
        stall.clear();
        check("finish: the download returns stopped (" + (fr != null ? fr.samples : -1) + " samples)", fr != null && fr.stopped && fr.samples > 0);
        double fd = finished.length() > 0 ? safeDuration(finished.toPath()) : -1;
        check("finish: the file has its index and plays (" + fd + " s)", fd > 3 && decodeErrorsOrNull(finished.toPath()) != null && decodeErrorsOrNull(finished.toPath()).isEmpty());

        section("keyframes");
        Path mg = download("midgop/index.m3u8", "midgop.mp4");
        int wantMg = 150 + (frames(work.resolve("gop/index.m3u8"), "v") - 75);
        check("a sequence starting mid-GOP: frames before its keyframe left out (" + frames(mg, "v") + " / " + wantMg + ")", frames(mg, "v") == wantMg);
        check("a sequence starting mid-GOP: decodes cleanly " + decodeErrors(mg), decodeErrors(mg).isEmpty());
        Path klOut = download("keylate/late.m3u8", "keylate.mp4");
        List<Double> klv = ptsList(klOut, "v");
        List<Double> kla = ptsList(klOut, "a");
        Collections.sort(klv);
        Collections.sort(kla);
        int wantKl = frames(work.resolve("keylate/index.m3u8"), "v") - 50;
        check("a stream starting a second before a keyframe waits for it (" + klv.size() + " / " + wantKl + " frames)",
                klv.size() == wantKl);
        check("... and starts at the picture: sound and picture begin together (video " + fmt(klv.get(0)) + ", audio "
                + fmt(kla.get(0)) + ")", Math.abs(klv.get(0)) < 0.001 && Math.abs(kla.get(0) - klv.get(0)) < 0.03);
        check("... decodes cleanly " + decodeErrors(klOut), decodeErrors(klOut).isEmpty());
        Path nkOut = download("nokey/late.m3u8", "nokey.mp4");
        // Frames with no keyframe before them: ffprobe warns as it counts, so quietly.
        int wantNk = framesQuiet(work.resolve("nokey/late.m3u8"), "v");
        int gotNk = framesQuiet(nkOut, "v");
        check("no keyframe anywhere: written from the first frame, as FFmpeg does (" + gotNk + " / " + wantNk + ")",
                gotNk == wantNk && framesQuiet(nkOut, "a") > 0);
        Path ns = download("nosps/late.m3u8", "nosps.mp4");
        check("video with no parameter sets anywhere: the sound is kept (" + frames(ns, "a") + " audio, "
                + frames(ns, "v") + " video)", frames(ns, "a") > 0 && frames(ns, "v") == 0);

        section("undeclared splice");
        Path ua = download("discont/untagged.m3u8", "untaggedAB.mp4");
        continuous("timestamps leap forward, no tag", ua, 12.0);
        check("leap forward: every frame kept (" + frames(ua, "v") + ")", frames(ua, "v") == 300);
        avSync("leap forward", ua);
        Path ub = download("discontBA/untagged.m3u8", "untaggedBA.mp4");
        continuous("timestamps go back, no tag", ub, 12.0);
        check("go back: every frame kept (" + frames(ub, "v") + ")", frames(ub, "v") == 300);
        avSync("go back", ub);

        section("aes-128 fMP4");
        sameAs("init encrypted with the key at EXT-X-MAP, segments with another", "fenc/encinit.m3u8", "fmp4/index.m3u8");
        sameAs("clear init, encrypted segments", "fenc/clearinit.m3u8", "fmp4/index.m3u8");

        section("cut segments");
        truncOnce.add("/fmp4/s1.m4s");
        Path tf = download("fmp4/index.m3u8", "truncf.mp4");
        check("an fMP4 segment cut mid-box is fetched again (" + frames(tf, "v") + ")", frames(tf, "v") == 300 && truncOnce.isEmpty());
        hits.clear();
        parallel(1); // the next one is asked for when this one's length is known
        Path oddOut = download("odd/index.m3u8", "odd.mp4");
        parallel(3);
        int oddHits = hits.get("/odd/s1.ts").get();
        check("a segment that is not whole packets on every fetch is taken after one refetch (" + oddHits + " fetches)", oddHits == 2 && frames(oddOut, "v") == 300);
        int oddNext = hits.get("/odd/s2.ts").get();
        check("the stream's next odd segment is taken at once (" + oddNext + " fetch)", oddNext == 1);

        section("segments too large to hold: read in pieces");
        streamed();

        section("merge: separate video and audio files");
        mergeFiles();

        ff("audio", "-f lavfi -i sine=frequency=440:sample_rate=44100 -t 40 -c:a aac -b:a 96k -f hls -hls_time 4 -hls_playlist_type vod -hls_segment_filename audio/l%d.ts audio/long.m3u8");
        pairs();

        section("single media files (not a playlist)");
        SingleFiles.run();
        Interlaced.run();

        section("muxed subtitles");
        subtitles();

        section("live");
        live();

        section("master");
        masters();

        section("read-ahead");
        readAhead();
        nalUnits();

        section("fetch policy");
        fetchPolicy();

        section("outages");
        outages();

        section("long VOD, small heap");
        if ("0".equals(System.getenv("HLS_LONG"))) {
            System.out.println("     skipped (HLS_LONG=0)");
        } else {
            longVod();
        }
        if (!"0".equals(System.getenv("HLS_LONG")) || "1".equals(System.getenv("HLS_HUGE"))) {
            hugeSegment();
        }

        section("refused or handed over");
        Path iframes = download("basic/iframes.m3u8", "iframes.mp4");
        check("an I-frame playlist is downloaded, not handed over (" + frames(iframes, "v") + " frames)",
                frames(iframes, "v") > 0 && decodeErrors(iframes).isEmpty());
        unsupported("master playlist", "master.m3u8");
        unsupported("live playlist", "basic/live.m3u8");
        refusedAs("DRM (a FairPlay key format)", "basic/fairplay.m3u8", HlsUnsupportedException.Kind.DRM);
        refusedAs("not a playlist (an HTML page)", "basic/s1.ts", HlsUnsupportedException.Kind.NOT_HLS);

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
        check("parse: an skd: key is FairPlay (" + f.unsupportedKeyMethod() + ")", "KEYFORMAT:com.apple.streamingkeydelivery".equals(f.unsupportedKeyMethod()));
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
    /** A stream in a codec ExtraSampleEntries writes: the same as FFmpeg's remux, and read back as that codec. */
    static void codec(String label, String playlist, String type, String name) throws Exception {
        sameAsFfmpeg(label, playlist);
        Path out = work.resolve(playlist.replace('/', '_') + ".mp4");
        String got = probe(out, type, "stream=codec_name").trim().split(",")[0];
        String ref = probe(work.resolve("ref_" + playlist.replace('/', '_') + ".mp4"), type, "stream=codec_name").trim().split(",")[0];
        // FFmpeg reads MPEG-1 layer II in MP4 with its mp3 decoder too (one object type).
        check(label + ": read back as " + ref + ", as FFmpeg's remux is (" + got + ")", got.equals(ref) && !got.isEmpty());
        // The codec box itself, byte for byte against FFmpeg's (its size is the box header's).
        byte[] ob = Files.readAllBytes(out);
        byte[] rb = Files.readAllBytes(work.resolve("ref_" + playlist.replace('/', '_') + ".mp4"));
        for (String box : new String[]{"dac3", "dec3"}) {
            int at = indexOf(ob, box, 0);
            int rat = indexOf(rb, box, 0);
            if (rat < 0) {
                continue;
            }
            int size = ((rb[rat - 4] & 0xFF) << 24 | (rb[rat - 3] & 0xFF) << 16 | (rb[rat - 2] & 0xFF) << 8 | (rb[rat - 1] & 0xFF)) - 8;
            String theirs = HexFormat.of().formatHex(rb, rat + 4, rat + 4 + size);
            String ours = at > 0 ? HexFormat.of().formatHex(ob, at + 4, Math.min(ob.length, at + 4 + size)) : "none";
            check(label + ": " + box + " " + ours + " = ffmpeg " + theirs, ours.equals(theirs));
        }
    }

    /**
     * A lossless fMP4 rendition against its own segments (init + media
     * concatenated, which is a valid fragmented MP4): every frame, the codec,
     * and the codec box byte for byte. FFmpeg's remux of the playlist is not
     * the reference here: it drops the last FLAC frame.
     */
    static void lossless(String label, String dir, String codecName, String box) throws Exception {
        Path out = download(dir + "/index.m3u8", dir + "_lossless.mp4");
        Path src = work.resolve(dir + "_source.mp4");
        try (OutputStream o = Files.newOutputStream(src)) {
            o.write(Files.readAllBytes(work.resolve(dir + "/init.mp4")));
            for (String seg : segmentLines(dir + "/index.m3u8")) {
                o.write(Files.readAllBytes(work.resolve(dir + "/" + seg)));
            }
        }
        for (String t : new String[]{"v", "a"}) {
            int want = frames(src, t);
            int got = frames(out, t);
            check(label + ": " + (t.equals("v") ? "video" : "audio") + " frames " + got + " = source " + want, want == got);
        }
        String got = probe(out, "a", "stream=codec_name").trim().split(",")[0];
        check(label + ": read back as " + got, got.equals(codecName));
        double offSrc = firstPts(src, "a") - firstPts(src, "v");
        double offOut = firstPts(out, "a") - firstPts(out, "v");
        check(label + ": A/V start offset " + fmt(offOut) + " vs source " + fmt(offSrc), Math.abs(offSrc - offOut) < 0.03);
        List<String> errs = decodeErrors(out);
        check(label + ": decodes cleanly" + (errs.isEmpty() ? "" : " " + errs.subList(0, Math.min(3, errs.size()))), errs.isEmpty());
        // The codec box, inside the sample entry of the same name for ALAC.
        byte[] ob = Files.readAllBytes(out);
        byte[] sb = Files.readAllBytes(src);
        int at = indexOf(ob, box, indexOf(ob, box, 0) + (box.equals("alac") ? 4 : 0));
        int sat = indexOf(sb, box, indexOf(sb, box, 0) + (box.equals("alac") ? 4 : 0));
        int size = ((sb[sat - 4] & 0xFF) << 24 | (sb[sat - 3] & 0xFF) << 16 | (sb[sat - 2] & 0xFF) << 8 | (sb[sat - 1] & 0xFF));
        String theirs = HexFormat.of().formatHex(sb, sat - 4, sat - 4 + size);
        String ours = at > 0 ? HexFormat.of().formatHex(ob, at - 4, Math.min(ob.length, at - 4 + size)) : "none";
        check(label + ": " + box + " as in the source", ours.equals(theirs));
        // The sample entry's fixed fields (channels, sample size, rate), its size left out.
        String entry = box.equals("dfLa") ? "fLaC" : "alac";
        int e = indexOf(ob, entry, 0);
        int se = indexOf(sb, entry, 0);
        String oe = HexFormat.of().formatHex(ob, e, e + 32);
        String se2 = HexFormat.of().formatHex(sb, se, se + 32);
        check(label + ": " + entry + " entry fields " + oe + " = source " + se2, oe.equals(se2));
    }

    static void sameAs(String label, String playlist, String refPlaylist) throws Exception {
        String name = playlist.replace('/', '_') + (ignoreRange ? "_norange" : "") + ".mp4";
        Path out = download(playlist, name);
        Path ref = work.resolve("ref_" + name);
        boolean was = ignoreRange;
        ignoreRange = false;
        exec("ffmpeg", "-loglevel", "error", "-y", "-allowed_extensions", "ALL", "-extension_picky", "0",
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
        continuous(label, out, expectedSeconds, 0.1);
    }

    /**
     * {@code maxStep}: the largest frame step allowed. A splice mid-stream
     * places the next sequence after the longer track's end, which leaves
     * the video up to an audio packet's overhang (~0.1 s) behind.
     */
    static void continuous(String label, Path out, double expectedSeconds, double maxStep) throws Exception {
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
        check(label + ": duration " + fmt(dur) + " ~ " + expectedSeconds, Math.abs(dur - expectedSeconds) < 0.25 + 4 * (maxStep - 0.1));
        check(label + ": no timestamp jump (largest step " + fmt(maxGap) + " s)", maxGap < maxStep);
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

    /** Refused before anything is written, with this kind (only NOT_HLS goes to FFmpeg). */
    static void refusedAs(String label, String playlist, HlsUnsupportedException.Kind kind) throws Exception {
        try {
            HlsDownloader dl = downloader();
            dl.download(dl.load(base + playlist), work.resolve("u.mp4").toFile(), null);
            bad(label + ": should be refused as " + kind);
        } catch (HlsUnsupportedException e) {
            check(label + ": refused as " + e.kind + " (" + e.getMessage() + ")", e.kind == kind);
        }
    }

    /** Refused with an error, not handed over: an IOException, and nothing left on disk. */
    static void failsWithError(String label, String playlist) throws Exception {
        Path out = work.resolve("u.mp4");
        try {
            HlsDownloader dl = downloader();
            dl.download(dl.load(base + playlist), out.toFile(), null);
            bad(label + ": should fail");
        } catch (HlsUnsupportedException e) {
            bad(label + ": handed over to FFmpeg (" + e.getMessage() + ")");
        } catch (IOException e) {
            ok(label + ": fails (" + e.getMessage() + ")");
        }
    }

    // ---- plumbing ---------------------------------------------------------

    static HlsDownloader downloader() {
        OkHttpClient c = new OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).callTimeout(60, TimeUnit.SECONDS).build();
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
        for (String a : args.split(" ")) if (!a.isEmpty()) cmd.add(a.equals("ADAPT") ? "id=0,streams=v id=1,streams=a" : a);
        exec(cmd.toArray(new String[0]));
    }

    static int frames(Path f, String t) throws Exception {
        String s = probe(f, t, "stream=nb_read_packets", "-count_packets").trim();
        if (s.isEmpty()) return 0;
        // Side data can add fields after the count ("230,").
        return Integer.parseInt(s.split("\n")[0].trim().split(",")[0].trim());
    }

    static int framesQuiet(Path f, String t) throws Exception {
        String s = exec("ffprobe", "-v", "quiet", "-select_streams", t, "-count_packets",
                "-show_entries", "stream=nb_read_packets", "-of", "csv=p=0", f.toString()).trim();
        return s.isEmpty() ? 0 : Integer.parseInt(s.split("\n")[0].trim().split(",")[0].trim());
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

    /** Every answer takes this long, to see how many are asked for at once. */
    static volatile long slowMs;
    static final AtomicInteger inFlight = new AtomicInteger();
    static final AtomicInteger mostInFlight = new AtomicInteger();
    static final List<String> asked = Collections.synchronizedList(new ArrayList<>());
    static final Set<String> busy429Once = ConcurrentHashMap.newKeySet();

    static void serve(HttpExchange ex) throws IOException {
        long slow = slowMs;
        if (slow == 0 && busyAbove == 0 && capBytesPerSec == 0) {
            serveNow(ex);
            return;
        }
        String path = ex.getRequestURI().getPath();
        int now = inFlight.incrementAndGet();
        mostInFlight.accumulateAndGet(now, Math::max);
        asked.add(path + " " + now);
        askedAt.add(new Object[]{path, System.nanoTime()});
        try {
            if (slow > 0) {
                Thread.sleep(slow);
            }
            if (path.equals(holdPath)) {
                Thread.sleep(holdMs);
            }
            Path file = work.resolve(path.substring(1)).normalize();
            if (busyAbove > 0 && now > busyAbove) {
                busyAnswered.incrementAndGet();
                ex.sendResponseHeaders(429, -1);
                ex.close();
                return;
            }
            if (file.startsWith(work) && Files.isRegularFile(file)) {
                paceLink(Files.size(file));
            }
            if (busy429Once.remove(path)) {
                if (retryAfterSec > 0) {
                    ex.getResponseHeaders().add("Retry-After", String.valueOf(retryAfterSec));
                }
                ex.sendResponseHeaders(429, -1);
                ex.close();
            } else {
                serveNow(ex);
            }
        } catch (InterruptedException e) {
            ex.close();
        } finally {
            inFlight.decrementAndGet();
        }
    }

    static void serveNow(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        hits.computeIfAbsent(path, k -> new AtomicInteger()).incrementAndGet();
        String cookie = ex.getRequestHeaders().getFirst("Cookie");
        cookies.put(ex.getRequestHeaders().getFirst("Host") + path, cookie != null ? cookie : "");
        if (ClearKeyHarness.serve(ex, path)) {
            return;
        }
        if (path.startsWith("/livefile/")) {
            LiveFile.serve(ex, path);
            return;
        }
        if (path.startsWith("/dlive/") && DashHarness.serveLive(ex, path)) {
            return;
        }
        if (path.startsWith("/live/") || path.startsWith("/lsseg/")) {
            if (serveLive(ex, path)) {
                return;
            }
        }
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
        boolean bare = ex.getRequestHeaders().getFirst("Range") == null;
        boolean needs = needsRangeStatus != 0 && path.startsWith(needsRangeDir) && bare;
        if (needs || !noRangeDir.isEmpty() && path.startsWith(noRangeDir) && !bare) {
            ex.sendResponseHeaders(needs ? needsRangeStatus : 416, -1);
            ex.close();
            return;
        }
        AtomicInteger early = tooEarly.get(path);
        if (early != null && early.getAndDecrement() > 0) {
            ex.sendResponseHeaders(425, -1);
            ex.close();
            return;
        }
        if (rangeOnly.contains(path) && ex.getRequestHeaders().getFirst("Range") == null) {
            ex.sendResponseHeaders(416, -1);
            ex.close();
            return;
        }
        if (cutClean.contains(path)) {
            ex.sendResponseHeaders(200, 0);
            ex.getResponseBody().write(b, 0, b.length / 2);
            ex.close();
            return;
        }
        if (dropAlways.contains(path) || dropOnce.remove(path)) {
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b, 0, b.length / 2);
            ex.getResponseBody().flush();
            ex.getHttpContext().getServer(); // keep the exchange referenced
            ((java.io.Closeable) ex.getResponseBody()).close();
            return;
        }
        if (truncOnce.remove(path)) {
            ex.sendResponseHeaders(200, 0);
            ex.getResponseBody().write(b, 0, (b.length / 2 / 188) * 188 + 100);
            ex.close();
            return;
        }
        if (stall.contains(path)) {
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().flush();
            try {
                Thread.sleep(30_000);
            } catch (InterruptedException ignored) {
            }
            ex.close();
            return;
        }
        String range = ex.getRequestHeaders().getFirst("Range");
        if (stallAt.containsKey(path)) {
            ex.sendResponseHeaders(200, 0);
            ex.getResponseBody().write(b, 0, Math.min(b.length, stallAt.get(path)));
            ex.getResponseBody().flush();
            try {
                Thread.sleep(20_000);
            } catch (InterruptedException ignored) {
            }
            ex.close();
            return;
        }
        if (drip.contains(path)) {
            ex.sendResponseHeaders(200, b.length);
            try {
                for (int i = 0; i < b.length && i < 600; i++) {
                    ex.getResponseBody().write(b[i]);
                    ex.getResponseBody().flush();
                    Thread.sleep(100);
                }
            } catch (IOException | InterruptedException ignored) {
                // The client went away.
            }
            ex.close();
            return;
        }
        if (cutAt.containsKey(path)) {
            ex.sendResponseHeaders(200, 0);
            ex.getResponseBody().write(b, 0, Math.min(b.length, cutAt.get(path)));
            ex.close();
            return;
        }
        if (icySlow.contains(path)) {
            ex.getResponseHeaders().add("icy-name", "harness radio");
            ex.getResponseHeaders().add("icy-metaint", "0");
            ex.sendResponseHeaders(200, 0);
            ex.getResponseBody().write(b, 0, Math.min(b.length, 2048));
            ex.getResponseBody().flush();
            try {
                Thread.sleep(8000);
            } catch (InterruptedException ignored) {
            }
            ex.close();
            return;
        }
        if (chunked.contains(path) && range == null) {
            ex.sendResponseHeaders(200, 0);
            ex.getResponseBody().write(b);
            ex.close();
            return;
        }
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

    // ---- live -------------------------------------------------------------

    /**
     * A live playlist whose window slides as time passes: {@code initial}
     * segments at the first request, then {@code rate} more per second,
     * {@code window} listed at a time. Segment URIs are virtual
     * (/lsseg/name/id.ts) so a restart can reuse names.
     */
    static final class LiveSim {
        final String name;
        final List<String> files = new ArrayList<>();
        final Set<Integer> discBefore = new HashSet<>();
        int initial = 4;
        int window = 8;
        double rate = 4;
        /** Each segment's length. */
        double segSec = 1;
        /** EXT-X-PROGRAM-DATE-TIME of segment 0, epoch ms, or -1 for none. */
        long dateBase = -1;
        boolean endList = true;
        boolean discSeqTag = true;
        /** MEDIA-SEQUENCE stays 0 while the window slides. */
        boolean seqFrozen;
        /** Segments ever produced; past it the playlist stops growing (no ENDLIST). */
        int produce = Integer.MAX_VALUE;
        /** From this content index on, the media sequence and URIs start over at 0. */
        int restartAt = -1;
        /** Serve the previous text once, at this request number. */
        int staleAt = -1;
        /** From this request number on, the playlist answers this status. */
        int failFrom = -1;
        int failStatus = 500;
        /** Segment ids answered with a byte every 50 ms, never at all, or (from this id on) 429. */
        final Set<Integer> dripIds = new HashSet<>();
        final Set<Integer> hangIds = new HashSet<>();
        int busyFrom = Integer.MAX_VALUE;
        /** Init sections by the content index they start at (fMP4), and how often the one of an index answers 404. */
        final TreeMap<Integer, String> inits = new TreeMap<>();
        final Map<Integer, Integer> initGone = new ConcurrentHashMap<>();
        long t0 = -1;
        int requests;
        final List<String> history = new ArrayList<>();

        LiveSim(String name) {
            this.name = name;
        }

        LiveSim add(String dir, int count) {
            return add(dir, "s", count);
        }

        LiveSim add(String dir, String prefix, int count) {
            for (int i = 0; i < count; i++) files.add(dir + "/" + prefix + i + ".ts");
            return this;
        }

        /** fMP4 segments with their init section, a splice when others came before. */
        LiveSim addFmp4(String dir, int count) {
            if (!files.isEmpty()) discBefore.add(files.size());
            inits.put(files.size(), dir + "/init.mp4");
            for (int i = 0; i < count; i++) files.add(dir + "/s" + i + ".m4s");
            return this;
        }

        int total() {
            return Math.min(produce, files.size());
        }

        int available() {
            if (t0 < 0) t0 = System.currentTimeMillis();
            long ms = System.currentTimeMillis() - t0;
            return (int) Math.min(total(), initial + ms * rate / 1000);
        }

        boolean restarted(int avail) {
            return restartAt >= 0 && avail > restartAt;
        }

        long seq(int i, int avail) {
            return restarted(avail) && i >= restartAt ? i - restartAt : i;
        }

        /** Content index of a URI id now. */
        int content(int id) {
            int avail = available();
            if (restarted(avail) && restartAt + id < avail) return restartAt + id;
            return id;
        }

        synchronized String text() {
            requests++;
            int avail = available();
            int first = Math.max(0, avail - window);
            if (restarted(avail) && first < restartAt) first = restartAt;
            StringBuilder sb = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:1\n");
            sb.append("#EXT-X-MEDIA-SEQUENCE:").append(seqFrozen ? 0 : seq(first, avail)).append('\n');
            if (discSeqTag) {
                int d = 0;
                for (int i = restarted(avail) ? restartAt + 1 : 1; i <= first; i++) if (discBefore.contains(i)) d++;
                sb.append("#EXT-X-DISCONTINUITY-SEQUENCE:").append(d).append('\n');
            }
            for (int i = first; i < avail; i++) {
                if (i > first && discBefore.contains(i)) sb.append("#EXT-X-DISCONTINUITY\n");
                Map.Entry<Integer, String> init = inits.floorEntry(i);
                if (init != null && (i == first || init.getKey() == i)) {
                    sb.append("#EXT-X-MAP:URI=\"/lsseg/").append(name).append("/init").append(init.getKey()).append("\"\n");
                }
                if (dateBase >= 0 && i == first) {
                    sb.append("#EXT-X-PROGRAM-DATE-TIME:")
                            .append(java.time.Instant.ofEpochMilli(dateBase + (long) (i * segSec * 1000))).append('\n');
                }
                sb.append("#EXTINF:").append(String.format(Locale.ROOT, "%.3f", segSec)).append(",\n");
                long id = restartAt >= 0 ? seq(i, avail) : i;
                sb.append("/lsseg/").append(name).append('/').append(id).append(".ts\n");
            }
            if (endList && avail >= files.size()) sb.append("#EXT-X-ENDLIST\n");
            String t = sb.toString();
            if (requests == staleAt && history.size() >= 3) {
                // An older copy, from another CDN edge.
                return history.get(history.size() - 3);
            }
            history.add(t);
            return t;
        }
    }

    static final Map<String, LiveSim> liveSims = new ConcurrentHashMap<>();

    /** Serves /live/name.m3u8 and /lsseg/name/id.ts; false when not one of ours. */
    static boolean serveLive(HttpExchange ex, String path) throws IOException {
        if (notFound.contains(path)) return false;
        if (path.startsWith("/live/")) {
            LiveSim sim = liveSims.get(path.substring(6).replace(".m3u8", ""));
            if (sim == null) return false;
            String text;
            int status = 200;
            synchronized (sim) {
                text = sim.text();
                if (sim.failFrom >= 0 && sim.requests >= sim.failFrom) status = sim.failStatus;
            }
            if (status != 200) {
                ex.sendResponseHeaders(status, -1);
                ex.close();
                return true;
            }
            byte[] b = text.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
            return true;
        }
        String[] parts = path.split("/");
        LiveSim sim = liveSims.get(parts[2]);
        if (sim == null) return false;
        if (parts[3].startsWith("init")) {
            int at = Integer.parseInt(parts[3].substring(4));
            if (sim.initGone.merge(at, -1, Integer::sum) >= 0) {
                ex.sendResponseHeaders(404, -1);
            } else {
                byte[] b = Files.readAllBytes(work.resolve(sim.inits.get(at)));
                ex.sendResponseHeaders(200, b.length);
                ex.getResponseBody().write(b);
            }
            ex.close();
            return true;
        }
        int id = Integer.parseInt(parts[3].replace(".ts", ""));
        if (id >= sim.busyFrom) {
            ex.sendResponseHeaders(429, -1);
            ex.close();
            return true;
        }
        if (sim.dripIds.contains(id) || sim.hangIds.contains(id)) {
            try {
                if (sim.hangIds.contains(id)) {
                    Thread.sleep(8_000);
                } else {
                    ex.sendResponseHeaders(200, 100_000);
                    for (int i = 0; i < 400; i++) {
                        ex.getResponseBody().write(0x47);
                        ex.getResponseBody().flush();
                        Thread.sleep(50);
                    }
                }
            } catch (IOException | InterruptedException ignored) {
                // The client went away.
            }
            ex.close();
            return true;
        }
        int c;
        synchronized (sim) {
            c = sim.content(id);
        }
        if (c >= sim.files.size()) return false;
        byte[] b = Files.readAllBytes(work.resolve(sim.files.get(c)));
        ex.sendResponseHeaders(200, b.length);
        ex.getResponseBody().write(b);
        ex.close();
        return true;
    }

    static HlsDownloader.Result record(LiveSim sim, String out, HlsDownloader dl) throws Exception {
        liveSims.put(sim.name, sim);
        dl.setRecordLive(true);
        String url = base + "live/" + sim.name + ".m3u8";
        // A recording that never ends on its own (a planted bug) must not
        // hang the harness: stopped after a minute, it fails its check.
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(60_000);
                dl.stop();
            } catch (InterruptedException ignored) {
            }
        });
        watchdog.setDaemon(true);
        watchdog.start();
        try {
            return dl.record(url, dl.load(url), work.resolve(out).toFile(), null);
        } finally {
            watchdog.interrupt();
        }
    }

    static HlsDownloader.Result recordPair(LiveSim v, LiveSim a, String out, HlsDownloader dl) throws Exception {
        liveSims.put(v.name, v);
        liveSims.put(a.name, a);
        dl.setRecordLive(true);
        String vu = base + "live/" + v.name + ".m3u8";
        String au = base + "live/" + a.name + ".m3u8";
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(60_000);
                dl.stop();
            } catch (InterruptedException ignored) {
            }
        });
        watchdog.setDaemon(true);
        watchdog.start();
        try {
            return dl.recordPair(vu, dl.load(vu), au, dl.load(au), work.resolve(out).toFile(), null);
        } finally {
            watchdog.interrupt();
        }
    }

    /** A live pair: video in 1 s segments, audio in 2 s ones, on one clock. */
    static LiveSim[] livePair(String name, boolean dates) {
        LiveSim v = new LiveSim(name + "v").add("lp", "v", 20);
        LiveSim a = new LiveSim(name + "a").add("lp", "a", 10);
        // Video lists 8 s (8 segments), audio the same 8 s (4): the edge's
        // moment is the audio's third segment, not its sixth.
        v.initial = 8;
        v.rate = 4;
        a.initial = 4;
        a.rate = 2;
        a.segSec = 2;
        // A window that reaches back past the edge: a wrong start is visible.
        a.window = 8;
        if (dates) {
            v.dateBase = 1_700_000_000_000L;
            a.dateBase = 1_700_000_000_000L;
        }
        return new LiveSim[] {v, a};
    }

    static void livePairs() throws Exception {
        for (boolean dates : new boolean[]{true, false}) {
            LiveSim[] p = livePair(dates ? "pd" : "pn", dates);
            HlsDownloader.Result r = recordPair(p[0], p[1], "live_pair_" + dates + ".mp4", downloader());
            Path f = work.resolve("live_pair_" + dates + ".mp4");
            List<Double> v = sorted(f, "v");
            List<Double> a = sorted(f, "a");
            String label = "live pair (" + (dates ? "PROGRAM-DATE-TIME" : "no dates, by time from the end") + ")";
            check(label + ": video from the edge to ENDLIST (" + v.size() + " / 375, " + r.liveEnd + ")", v.size() == 375 && "endlist".equals(r.liveEnd));
            // The audio segment holding the edge's moment starts 1 s before
            // the picture: that sound is dropped, the recording starts on a picture.
            check(label + ": audio starts with the picture, its lead dropped (lead " + fmt(v.get(0) - a.get(0))
                            + " s, " + r.leadSoundTrimmed + " frames dropped)",
                    Math.abs(v.get(0) - a.get(0)) < 0.03 && r.leadSoundTrimmed > 0);
            check(label + ": they end together (" + fmt(v.get(v.size() - 1)) + " / " + fmt(a.get(a.size() - 1)) + ")",
                    Math.abs(v.get(v.size() - 1) - a.get(a.size() - 1)) < 0.1);
            check(label + ": decodes cleanly", decodeErrors(f).isEmpty());
        }
        // An audio segment the server dropped: a gap on that lane, sync kept.
        LiveSim[] g = livePair("pg", true);
        notFound.add("/lsseg/pga/5.ts");
        HlsDownloader.Result gr = recordPair(g[0], g[1], "live_pair_gap.mp4", downloader());
        notFound.remove("/lsseg/pga/5.ts");
        Path gf = work.resolve("live_pair_gap.mp4");
        List<Double> gv = sorted(gf, "v");
        List<Double> ga = sorted(gf, "a");
        check("live pair, an audio segment gone: skipped, the video whole (" + gr.liveSkipped + ", " + gv.size() + ")",
                gr.liveSkipped == 1 && gv.size() == 375);
        check("live pair, an audio segment gone: still together at the end (" + fmt(gv.get(gv.size() - 1)) + " / " + fmt(ga.get(ga.size() - 1)) + ")",
                Math.abs(gv.get(gv.size() - 1) - ga.get(ga.size() - 1)) < 0.1);
        // The audio stops while the video goes on: the video is cut where it stopped.
        LiveSim[] q = livePair("pq", true);
        q[1].produce = 6;
        q[1].endList = false;
        q[0].endList = false;
        HlsDownloader.Result qr = recordPair(q[0], q[1], "live_pair_quiet.mp4", downloader());
        Path qf = work.resolve("live_pair_quiet.mp4");
        List<Double> qv = sorted(qf, "v");
        List<Double> qa = sorted(qf, "a");
        check("live pair, the audio stops: the video cut where it stopped (" + fmt(qv.get(qv.size() - 1)) + " / "
                        + fmt(qa.get(qa.size() - 1)) + ", " + qr.liveEnd + ")",
                // At most one of the audio's segments (2 s) past it: the stop is unannounced.
                qv.get(qv.size() - 1) - qa.get(qa.size() - 1) < 2.1 && "quiet".equals(qr.liveEnd));
        // Finish mid-recording.
        LiveSim[] s2 = livePair("ps", true);
        s2[0].endList = false;
        s2[1].endList = false;
        HlsDownloader sd = downloader();
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(2000);
            } catch (InterruptedException ignored) {
            }
            sd.stop();
        });
        t.start();
        HlsDownloader.Result sr = recordPair(s2[0], s2[1], "live_pair_stop.mp4", sd);
        t.join();
        Path sf = work.resolve("live_pair_stop.mp4");
        check("live pair: stopped mid-recording, the file plays (" + frames(sf, "v") + ", " + frames(sf, "a") + ")",
                sr.stopped && frames(sf, "v") > 0 && frames(sf, "a") > 0 && decodeErrors(sf).isEmpty());
    }

    /**
     * A live recording's index is checkpointed: a copy of the file taken at
     * any moment (what a kill leaves) holds at most one moov, and one taken
     * after the first checkpoint plays, decodes cleanly and holds the media
     * up to it; a checkpoint the kill left unnamed (free) is named by
     * Mp4Recovery. The finished file has one moov and every frame.
     */
    static void liveCheckpoints() throws Exception {
        Class<?> w = Class.forName("com.solarized.firedown.hls.Mp4FileWriter");
        Field min = w.getDeclaredField("CHECKPOINT_MIN_US");
        min.setAccessible(true);
        long was = min.getLong(null);
        min.setLong(null, 3_000_000L);
        try {
            LiveSim sim = new LiveSim("ckpt").add("lv", 20);
            sim.rate = 2;
            Path out = work.resolve("live_ckpt.mp4");
            Files.deleteIfExists(out);
            List<byte[]> snaps = Collections.synchronizedList(new ArrayList<>());
            boolean[] done = {false};
            Thread copier = new Thread(() -> {
                while (!done[0]) {
                    try {
                        if (Files.exists(out)) {
                            snaps.add(Files.readAllBytes(out));
                        }
                        Thread.sleep(150);
                    } catch (Exception ignored) {
                    }
                }
            });
            copier.start();
            try {
                record(sim, "live_ckpt.mp4", downloader());
            } finally {
                done[0] = true;
                copier.join();
            }
            byte[] fin = Files.readAllBytes(out);
            check("checkpoint: the finished recording has one moov and every frame ("
                    + countTop(fin, "moov") + ", " + frames(out, "v") + " / 475)",
                    countTop(fin, "moov") == 1 && frames(out, "v") == 475);
            int most = 0;
            int playable = 0;
            int bestFrames = 0;
            byte[] withMoov = null;
            for (byte[] b : snaps) {
                if (b.length == fin.length && Arrays.equals(b, fin)) {
                    continue;
                }
                most = Math.max(most, countTop(b, "moov"));
                if (countTop(b, "moov") == 1) {
                    Path f = work.resolve("live_ckpt_snap.mp4");
                    Files.write(f, b);
                    int n = framesQuiet(f, "v");
                    if (n > 0 && decodesClean(f)) {
                        playable++;
                        if (n > bestFrames) {
                            bestFrames = n;
                            withMoov = b;
                        }
                    }
                }
            }
            check("checkpoint: no copy of the running file holds two moovs (" + snaps.size() + " copies, most "
                    + most + ")", most <= 1 && snaps.size() > 5);
            check("checkpoint: a copy taken mid-recording plays and decodes cleanly (" + playable
                    + " copies, the longest " + bestFrames + " frames)", playable > 0 && bestFrames >= 75);
            if (withMoov != null) {
                // The kill fell between durable and named: the moov is still free.
                byte[] b = withMoov.clone();
                int at = topOffset(b, "moov");
                b[at + 4] = 'f';
                b[at + 5] = 'r';
                b[at + 6] = 'e';
                b[at + 7] = 'e';
                Path f = work.resolve("live_ckpt_unnamed.mp4");
                Files.write(f, b);
                boolean named = Mp4Recovery.inspect(f.toFile());
                check("checkpoint: an unnamed checkpoint is named by Mp4Recovery and plays ("
                        + named + ", " + framesQuiet(f, "v") + " frames)", named && framesQuiet(f, "v") == bestFrames);
            }
            // The app's player reads a mid-recording copy.
            if (withMoov != null) {
                Map<Integer, ExoticCodecs.Track> got = ExoticCodecs.read(
                        new Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED), withMoov);
                check("checkpoint: Media3 reads the mid-recording copy (" + got.size() + " tracks)", got.size() == 2);
            }
        } finally {
            min.setLong(null, was);
        }
    }

    // ---- muxed subtitles ----------------------------------------------------

    /** The first video timestamp (90 kHz) of a TS segment. */
    static long firstPts90k(String seg) throws Exception {
        String s = probe(work.resolve(seg), "v:0", "packet=pts", "-read_intervals", "%+#1").trim().split("\n")[0].trim();
        // ffprobe shows a timestamp just under 2^33 as negative: the 33-bit value.
        long v = Long.parseLong(s.replace(",", ""));
        return ((v % (1L << 33)) + (1L << 33)) % (1L << 33);
    }

    static String vttTime(double s) {
        int ms = (int) Math.round(s * 1000);
        return String.format(Locale.ROOT, "%02d:%02d:%02d.%03d", ms / 3600000, ms / 60000 % 60, ms / 1000 % 60, ms % 1000);
    }

    /** A WebVTT piece; map null for none. cues: start, end (s, cue time), text. */
    static String vttPiece(String map, Object... cues) {
        StringBuilder sb = new StringBuilder("WEBVTT\n");
        if (map != null) sb.append("X-TIMESTAMP-MAP=").append(map).append('\n');
        sb.append('\n');
        for (int i = 0; i + 2 < cues.length; i += 3) {
            sb.append(vttTime((Double) cues[i])).append(" --> ").append(vttTime((Double) cues[i + 1]))
                    .append(" line:90%\n").append(cues[i + 2]).append("\n\n");
        }
        return sb.toString();
    }

    /** The cues of the output's subtitle track: {start, end} by text, as FFmpeg reads them. */
    static Map<String, double[]> srtCues(Path f) throws Exception {
        String srt = exec("ffmpeg", "-v", "error", "-i", f.toString(), "-map", "0:s:0", "-f", "srt", "-");
        Map<String, double[]> out = new LinkedHashMap<>();
        String[] blocks = srt.replace("\r", "").split("\n\n");
        for (String b : blocks) {
            String[] l = b.trim().split("\n");
            if (l.length < 3 || !l[1].contains("-->")) continue;
            String[] t = l[1].split(" --> ");
            // FFmpeg writes tx3g's style record as a font tag.
            String text = String.join("\n", Arrays.copyOfRange(l, 2, l.length)).replaceAll("<[^>]*>", "");
            for (String one : text.split("\n")) {
                double[] prev = out.get(one);
                double a = srtSeconds(t[0]);
                double e = srtSeconds(t[1]);
                // One cue may span several samples (a stretch per overlap): join them.
                out.put(one, prev == null ? new double[]{a, e} : new double[]{Math.min(prev[0], a), Math.max(prev[1], e)});
            }
        }
        return out;
    }

    static double srtSeconds(String t) {
        String[] p = t.trim().replace(',', '.').split(":");
        return Integer.parseInt(p[0]) * 3600 + Integer.parseInt(p[1]) * 60 + Double.parseDouble(p[2]);
    }

    static boolean near(double[] got, double a, double b) {
        return got != null && Math.abs(got[0] - a) < 0.002 && Math.abs(got[1] - b) < 0.002;
    }

    static String show(double[] got) {
        return got == null ? "missing" : String.format(Locale.ROOT, "%.3f-%.3f", got[0], got[1]);
    }

    static HlsDownloader.Result downloadWithSubs(String playlist, String subs, String lang, String name) throws Exception {
        HlsDownloader dl = downloader();
        dl.setSubtitle(subs == null ? null : base + subs, lang);
        return dl.download(dl.load(base + playlist), work.resolve(name).toFile(), null);
    }

    static void subtitles() throws Exception {
        Path d = work.resolve("subs");
        Files.createDirectories(d);
        // 1. Three pieces beside basic's three segments, each mapped to the
        //    video's first timestamp; one cue straddles a piece boundary and
        //    is listed in both pieces (written once).
        long start = firstPts90k("basic/s0.ts");
        String map = "MPEGTS:" + start + ",LOCAL:00:00:00.000";
        Files.writeString(d.resolve("p0.vtt"), vttPiece(map, 0.5, 1.5, "first <b>cue</b>", 3.5, 4.5, "straddles"));
        Files.writeString(d.resolve("p1.vtt"), vttPiece(map, 3.5, 4.5, "straddles", 6.0, 7.0, "middle &amp; more"));
        Files.writeString(d.resolve("p2.vtt"), vttPiece(map, 10.0, 11.0, "last"));
        Files.writeString(d.resolve("en.m3u8"), "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-PLAYLIST-TYPE:VOD\n"
                + "#EXTINF:4.0,\np0.vtt\n#EXTINF:4.0,\np1.vtt\n#EXTINF:4.0,\np2.vtt\n#EXT-X-ENDLIST\n");
        HlsDownloader.Result r = downloadWithSubs("basic/index.m3u8", "subs/en.m3u8", "en", "subs_basic.mp4");
        Path f = work.resolve("subs_basic.mp4");
        String codec = probe(f, "s:0", "stream=codec_name").trim();
        String lang = probe(f, "s:0", "stream_tags=language").trim();
        check("subtitles: a mov_text track, language eng (" + codec + ", " + lang + ", " + r.subtitleCues + " cues)",
                codec.equals("mov_text") && lang.equals("eng") && r.subtitleCues == 4);
        // The file starts at its earliest sample (the audio's): the video's
        // first frame, where cue time 0 is mapped, is a little after it.
        double v0 = firstVideoTime(f);
        Map<String, double[]> cues = srtCues(f);
        check("subtitles: cues at their video time, tags and entities resolved (" + cues.keySet() + ", "
                + show(cues.get("first cue")) + ", video from " + v0 + ")",
                near(cues.get("first cue"), v0 + 0.5, v0 + 1.5) && near(cues.get("middle & more"), v0 + 6.0, v0 + 7.0)
                        && near(cues.get("last"), v0 + 10.0, v0 + 11.0));
        check("subtitles: a cue listed in two pieces is written once (" + show(cues.get("straddles")) + ")",
                near(cues.get("straddles"), v0 + 3.5, v0 + 4.5) && cues.size() == 4);
        check("subtitles: the video is untouched (" + frames(f, "v") + " frames)",
                frames(f, "v") == frames(work.resolve("basic/index.m3u8"), "v") && decodesClean(f));
        Map<Integer, ExoticCodecs.Track> got = ExoticCodecs.read(
                new Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED), Files.readAllBytes(f));
        ExoticCodecs.Track text = got.get(C.TRACK_TYPE_TEXT);
        check("subtitles: Media3 reads a tx3g track (" + (text == null ? "none" : text.mime) + ")",
                text != null && "application/x-quicktime-tx3g".equals(text.mime));

        // 2. No X-TIMESTAMP-MAP: cue time 0 is timestamp 0 (RFC 8216 3.5),
        //    so a cue 1 s after the video's first frame is at its cue time +1.
        double startS = start / 90000.0;
        Files.writeString(d.resolve("nomap.vtt"), vttPiece(null, startS + 1.0, startS + 2.0, "unmapped"));
        Files.writeString(d.resolve("nomap.m3u8"), "#EXTM3U\n#EXT-X-TARGETDURATION:12\n#EXT-X-PLAYLIST-TYPE:VOD\n"
                + "#EXTINF:12.0,\nnomap.vtt\n#EXT-X-ENDLIST\n");
        downloadWithSubs("basic/index.m3u8", "subs/nomap.m3u8", null, "subs_nomap.mp4");
        Path nm = work.resolve("subs_nomap.mp4");
        double[] u = srtCues(nm).get("unmapped");
        check("subtitles: no timestamp map = cue time on the media clock (" + show(u) + ", "
                + probe(nm, "s:0", "stream_tags=language").trim() + ")",
                near(u, firstVideoTime(nm) + 1.0, firstVideoTime(nm) + 2.0));

        // 3. An ad splice: partA, then partB on a clock 5000 s later. Each
        //    sequence's piece maps to its own clock; partB's cues move to
        //    where partB's frames went (6 s on). Its map has a LOCAL time.
        long startA = firstPts90k("partA/a0.ts");
        long startB = firstPts90k("partB/b0.ts");
        Files.writeString(d.resolve("a.vtt"), vttPiece("MPEGTS:" + startA + ",LOCAL:00:00:00.000",
                1.0, 2.0, "before the break"));
        Files.writeString(d.resolve("b.vtt"), vttPiece("MPEGTS:" + startB + ",LOCAL:00:00:10.000",
                11.0, 12.0, "after the break"));
        Files.writeString(d.resolve("splice.m3u8"), "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXT-X-PLAYLIST-TYPE:VOD\n"
                + "#EXTINF:6.0,\na.vtt\n#EXT-X-DISCONTINUITY\n#EXTINF:6.0,\nb.vtt\n#EXT-X-ENDLIST\n");
        downloadWithSubs("discont/index.m3u8", "subs/splice.m3u8", "es", "subs_splice.mp4");
        Path sp = work.resolve("subs_splice.mp4");
        Map<String, double[]> sc = srtCues(sp);
        double bStart = srtStartOfSecondPart(sp);
        check("subtitles: across an ad splice each part's cues follow its frames (before "
                + show(sc.get("before the break")) + ", after " + show(sc.get("after the break"))
                + ", part B at " + String.format(Locale.ROOT, "%.3f", bStart) + ")",
                near(sc.get("before the break"), firstVideoTime(sp) + 1.0, firstVideoTime(sp) + 2.0)
                        && near(sc.get("after the break"), bStart + 1.0, bStart + 2.0));

        // 4. A PTS wrap: the stream crosses 2^33 in its second segment; that
        //    piece maps to its small post-wrap timestamp.
        long w0 = firstPts90k("wrap/s0.ts");
        long w2 = firstPts90k("wrap/s2.ts");
        Files.writeString(d.resolve("w0.vtt"), vttPiece("MPEGTS:" + w0 + ",LOCAL:00:00:00.000", 0.5, 1.0, "pre-wrap"));
        Files.writeString(d.resolve("w2.vtt"), vttPiece("MPEGTS:" + w2 + ",LOCAL:00:00:00.000", 0.5, 1.0, "post-wrap"));
        Files.writeString(d.resolve("wrap.m3u8"), "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-PLAYLIST-TYPE:VOD\n"
                + "#EXTINF:4.0,\nw0.vtt\n#EXTINF:4.0,\nnomap.vtt\n#EXTINF:4.0,\nw2.vtt\n#EXT-X-ENDLIST\n");
        downloadWithSubs("wrap/index.m3u8", "subs/wrap.m3u8", "en", "subs_wrap.mp4");
        Path wf = work.resolve("subs_wrap.mp4");
        double wv0 = firstVideoTime(wf);
        double seg2 = wv0 + (((w2 - w0) % (1L << 33) + (1L << 33)) % (1L << 33)) / 90000.0;
        Map<String, double[]> wc = srtCues(wf);
        check("subtitles: across a PTS wrap (pre " + show(wc.get("pre-wrap")) + ", post " + show(wc.get("post-wrap"))
                + ", segment 2 at " + String.format(Locale.ROOT, "%.3f", seg2) + ", wrapped: " + (w2 < w0) + ")",
                w2 < w0 && near(wc.get("pre-wrap"), wv0 + 0.5, wv0 + 1.0) && near(wc.get("post-wrap"), seg2 + 0.5, seg2 + 1.0));

        // 5. A subtitle URL that fails: the video is downloaded, without it.
        HlsDownloader.Result bad = downloadWithSubs("basic/index.m3u8", "subs/missing.m3u8", "en", "subs_bad.mp4");
        Path bf = work.resolve("subs_bad.mp4");
        String streams = probe(bf, "s", "stream=index").trim();
        check("subtitles: a failed subtitle playlist leaves the video whole and no text track ("
                + bad.subtitleCues + ", " + bad.subtitleError + ")",
                bad.subtitleCues == -1 && bad.subtitleError != null && streams.isEmpty()
                        && frames(bf, "v") == frames(work.resolve("basic/index.m3u8"), "v"));
    }

    static double firstVideoTime(Path f) throws Exception {
        double best = Double.MAX_VALUE;
        for (String l : probe(f, "v:0", "packet=pts_time").split("\n")) {
            l = l.trim().replace(",", "");
            if (!l.isEmpty()) best = Math.min(best, Double.parseDouble(l));
        }
        return best;
    }

    /** Where the second part of the spliced fixture starts in the file: the first video frame after a 1 s jump. */
    static double srtStartOfSecondPart(Path f) throws Exception {
        String s = probe(f, "v:0", "packet=pts_time");
        double prev = -1;
        List<Double> t = new ArrayList<>();
        for (String l : s.split("\n")) {
            l = l.trim().replace(",", "");
            if (!l.isEmpty()) t.add(Double.parseDouble(l));
        }
        Collections.sort(t);
        // partA is 6 s of 25 fps: the part B frames start at the 151st.
        return t.size() > 150 ? t.get(150) : prev;
    }

    static void psMpeg1Refused() throws Exception {
        try {
            download("psmpeg1/index.m3u8", "psmpeg1.mp4");
            bad("MPEG-1 system stream segments: refused");
        } catch (HlsUnsupportedException e) {
            check("MPEG-1 system stream segments: refused by name (" + e.getMessage() + ")",
                    e.getMessage().contains("MPEG-1"));
        }
    }

    static boolean decodesClean(Path f) throws Exception {
        String err = exec("ffmpeg", "-v", "error", "-i", f.toString(), "-f", "null", "-").trim();
        return err.isEmpty();
    }

    /** Top-level boxes of this type, read until one does not fit. */
    static int countTop(byte[] d, String type) {
        int n = 0;
        long p = 0;
        while (p + 8 <= d.length) {
            long size = ((d[(int) p] & 0xFFL) << 24) | ((d[(int) p + 1] & 0xFFL) << 16)
                    | ((d[(int) p + 2] & 0xFFL) << 8) | (d[(int) p + 3] & 0xFFL);
            if (size == 1 && p + 16 <= d.length) {
                size = 0;
                for (int i = 8; i < 16; i++) size = (size << 8) | (d[(int) p + i] & 0xFFL);
            }
            if (size < 8 || p + size > d.length) break;
            if (new String(d, (int) p + 4, 4, StandardCharsets.ISO_8859_1).equals(type)) n++;
            p += size;
        }
        return n;
    }

    static int topOffset(byte[] d, String type) {
        long p = 0;
        while (p + 8 <= d.length) {
            long size = ((d[(int) p] & 0xFFL) << 24) | ((d[(int) p + 1] & 0xFFL) << 16)
                    | ((d[(int) p + 2] & 0xFFL) << 8) | (d[(int) p + 3] & 0xFFL);
            if (size == 1 && p + 16 <= d.length) {
                size = 0;
                for (int i = 8; i < 16; i++) size = (size << 8) | (d[(int) p + i] & 0xFFL);
            }
            if (size < 8 || p + size > d.length) break;
            if (new String(d, (int) p + 4, 4, StandardCharsets.ISO_8859_1).equals(type)) return (int) p;
            p += size;
        }
        return -1;
    }

    static void setStatic(String name, long v) throws Exception {
        Field f = HlsDownloader.class.getDeclaredField(name);
        f.setAccessible(true);
        f.setLong(null, v);
    }

    static void live() throws Exception {
        int seg = frames(work.resolve("lv/s1.ts"), "v");
        check("fixture: 1 s live segments (" + seg + " frames)", seg == 25);
        setStatic("liveEndMs", 1000);
        setStatic("liveSegmentOutageMs", 500);
        patience(1000);
        liveCheckpoints();

        // From the edge (the last 3 of 4) to ENDLIST.
        HlsDownloader.Result r = record(new LiveSim("plain").add("lv", 20), "live_plain.mp4", downloader());
        Path p = work.resolve("live_plain.mp4");
        check("live: from the edge to ENDLIST, every segment once (" + frames(p, "v") + " / 475, end " + r.liveEnd + ")",
                frames(p, "v") == 475 && "endlist".equals(r.liveEnd));
        continuous("live", p, 19);

        // A splice: another programme, its own clock, with and without DISCONTINUITY-SEQUENCE.
        for (boolean tag : new boolean[]{true, false}) {
            LiveSim sim = new LiveSim(tag ? "splice" : "splicenoseq").add("lv", 10).add("lw", 10);
            sim.discBefore.add(10);
            sim.discSeqTag = tag;
            sim.window = 4;
            record(sim, "live_" + sim.name + ".mp4", downloader());
            Path sp = work.resolve("live_" + sim.name + ".mp4");
            check("live splice (DISCONTINUITY-SEQUENCE " + (tag ? "kept" : "dropped") + "): every frame (" + frames(sp, "v") + " / 475)",
                    frames(sp, "v") == 475);
            continuous("live splice " + (tag ? "kept" : "dropped"), sp, 19, 0.2);
        }

        // A discontinuity exactly at the first reload's first new segment.
        LiveSim bnd = new LiveSim("splicebnd").add("lv", 4).add("lw2", 16);
        bnd.discBefore.add(4);
        record(bnd, "live_splicebnd.mp4", downloader());
        Path bp0 = work.resolve("live_splicebnd.mp4");
        check("live: a discontinuity at a reload's boundary is a new sequence (" + frames(bp0, "v") + " / 475)", frames(bp0, "v") == 475);
        continuous("live splice at a reload boundary", bp0, 19, 0.2);

        // A stale copy from another edge: nothing twice.
        LiveSim stale = new LiveSim("stale").add("lv", 20);
        stale.staleAt = 4;
        stale.rate = 1.5;
        record(stale, "live_stale.mp4", downloader());
        Path st = work.resolve("live_stale.mp4");
        check("live: a stale reload adds nothing twice (" + frames(st, "v") + " / 475)", frames(st, "v") == 475);

        // MEDIA-SEQUENCE never advances: segments found by URI.
        LiveSim frozen = new LiveSim("frozen").add("lv", 20);
        frozen.seqFrozen = true;
        record(frozen, "live_frozen.mp4", downloader());
        check("live: a MEDIA-SEQUENCE that never advances (" + frames(work.resolve("live_frozen.mp4"), "v") + " / 475)",
                frames(work.resolve("live_frozen.mp4"), "v") == 475);

        // A segment the server dropped: skipped, the next one placed right after.
        LiveSim gone = new LiveSim("gone").add("lv", 20);
        notFound.add("/lsseg/gone/7.ts");
        HlsDownloader.Result gr = record(gone, "live_gone.mp4", downloader());
        notFound.remove("/lsseg/gone/7.ts");
        Path gp = work.resolve("live_gone.mp4");
        check("live: a 404 segment is skipped (" + gr.liveSkipped + ", " + frames(gp, "v") + " / 450)",
                gr.liveSkipped == 1 && frames(gp, "v") == 450);
        continuous("live with a skipped segment", gp, 18, 0.2);

        // The window slides past us: what is missed leaves no hole.
        LiveSim fast = new LiveSim("fast").add("lv", 20);
        fast.window = 2;
        fast.rate = 6;
        HlsDownloader.Result fr = record(fast, "live_fast.mp4", downloader());
        Path fp = work.resolve("live_fast.mp4");
        int ff = frames(fp, "v");
        check("live: segments that slid out are counted (missed " + fr.liveMissed + ", " + ff + " frames)", fr.liveMissed > 0 && ff < 475 && ff > 0);
        continuous("live with missed segments", fp, ff / 25.0, 0.2);

        // No ENDLIST, the playlist stops growing: ends after the quiet time.
        LiveSim quiet = new LiveSim("quiet").add("lv", 20);
        quiet.produce = 12;
        quiet.endList = false;
        long q0 = System.currentTimeMillis();
        HlsDownloader.Result qr = record(quiet, "live_quiet.mp4", downloader());
        long qms = System.currentTimeMillis() - q0;
        check("live: no new segment for the quiet time ends it (" + qr.liveEnd + ", " + qms + " ms, "
                + frames(work.resolve("live_quiet.mp4"), "v") + " / 275)",
                "quiet".equals(qr.liveEnd) && frames(work.resolve("live_quiet.mp4"), "v") == 275 && qms < 15_000);

        // The playlist fails after media: the recording is what was recorded.
        LiveSim broken = new LiveSim("broken").add("lv", 20);
        broken.failFrom = 3;
        HlsDownloader.Result br = record(broken, "live_broken.mp4", downloader());
        Path bp = work.resolve("live_broken.mp4");
        check("live: a playlist that fails after media ends the recording, the file kept (" + br.liveEnd + ")",
                br.liveError != null && frames(bp, "v") > 0 && decodeErrors(bp).isEmpty());

        LiveSim ended = new LiveSim("ended").add("lv", 20);
        ended.failFrom = 3;
        ended.failStatus = 404;
        HlsDownloader.Result er = record(ended, "live_ended.mp4", downloader());
        check("live: a playlist answering 404 twice ends it (" + er.liveEnd + ")",
                er.liveEnd != null && er.liveEnd.contains("404") && er.liveError == null
                        && frames(work.resolve("live_ended.mp4"), "v") > 0);

        // An encoder restart: the sequence and the URIs start over.
        LiveSim restart = new LiveSim("restart").add("lv", 10).add("lw", 10);
        restart.restartAt = 10;
        restart.rate = 2;
        restart.window = 6;
        HlsDownloader.Result rr = record(restart, "live_restart.mp4", downloader());
        Path rp = work.resolve("live_restart.mp4");
        int rf = frames(rp, "v");
        check("live: a restart at sequence 0 is followed (restarts " + rr.liveRestarts + ", " + rf + " frames)",
                rr.liveRestarts == 1 && rf > 9 * 25 + 4 * 25 && decodeErrors(rp).isEmpty());

        // Finish mid-recording: the file plays.
        LiveSim open = new LiveSim("open").add("lv", 20);
        open.endList = false;
        HlsDownloader sd = downloader();
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException ignored) {
            }
            sd.stop();
        });
        t.start();
        HlsDownloader.Result or = record(open, "live_stop.mp4", sd);
        t.join();
        Path op = work.resolve("live_stop.mp4");
        check("live: stopped mid-recording, the file plays (" + or.liveEnd + ", " + frames(op, "v") + " frames)",
                or.stopped && frames(op, "v") > 0 && decodeErrors(op).isEmpty());

        livePairs();
        liveBounds();

        // A finished playlist through record(): a VOD.
        HlsDownloader vd = downloader();
        vd.setRecordLive(true);
        HlsDownloader.Result vr = vd.record(base + "basic/index.m3u8", vd.load(base + "basic/index.m3u8"),
                work.resolve("live_vod.mp4").toFile(), null);
        check("record() of a finished playlist downloads it (" + vr.samples + ")",
                vr.liveEnd == null && frames(work.resolve("live_vod.mp4"), "v") == 300);
        setStatic("liveEndMs", 90_000);
        setStatic("liveSegmentOutageMs", 30_000);
    }

    /** What a server can do to a recording without ending it, and what must. */
    static void liveBounds() throws Exception {
        setStatic("liveStallMs", 400);
        LiveSim drip = new LiveSim("drip").add("lv", 20);
        drip.window = 20;
        drip.dripIds.add(7);
        long d0 = System.nanoTime();
        HlsDownloader.Result dr = record(drip, "live_drip.mp4", downloader());
        long dms = (System.nanoTime() - d0) / 1_000_000;
        int df = frames(work.resolve("live_drip.mp4"), "v");
        check("live: a segment that drips is left out, the rest recorded (" + dr.liveSkipped + ", " + df + " / 450, " + dr.liveEnd + ", " + dms + " ms)",
                dms < 12_000 && dr.liveSkipped == 1 && df == 450 && "endlist".equals(dr.liveEnd));
        setStatic("liveStallMs", 30_000);

        // No answer at all: a timeout is not a stop, and two are enough.
        LiveSim hang = new LiveSim("hang").add("lv", 20);
        hang.window = 20;
        hang.hangIds.add(7);
        HlsDownloader.Result hr = record(hang, "live_hang.mp4", new HlsDownloader(
                new OkHttpClient.Builder().readTimeout(1, TimeUnit.SECONDS).build(), new HashMap<>()));
        int hf = frames(work.resolve("live_hang.mp4"), "v");
        int hh = hits.get("/lsseg/hang/7.ts").get();
        check("live: a segment never answered is left out after two tries (" + hr.liveSkipped + ", " + hf + " / 450, "
                + hh + " tries, " + hr.liveEnd + ")", hr.liveSkipped == 1 && hf == 450 && hh == 2);

        // The init section of what comes after an ad missing once: one segment, not the recording.
        LiveSim init = new LiveSim("initgone").addFmp4("lf", 8).addFmp4("lg", 8);
        init.window = 16;
        // Twice: a 404 is asked about once more, with a Range.
        init.initGone.put(8, 2);
        HlsDownloader.Result ir = record(init, "live_init.mp4", downloader());
        Path ip = work.resolve("live_init.mp4");
        check("live: an init section missing once costs a segment (" + ir.liveSkipped + ", " + frames(ip, "v") + " / 350, "
                + ir.liveEnd + ")", ir.liveSkipped == 1 && frames(ip, "v") == 350 && decodeErrors(ip).isEmpty());
        LiveSim noInit = new LiveSim("initnever").addFmp4("lf", 8).addFmp4("lg", 8);
        noInit.window = 16;
        noInit.endList = false;
        noInit.initGone.put(8, 1000);
        HlsDownloader.Result nr = record(noInit, "live_noinit.mp4", downloader());
        check("live: an init section never there ends it as recorded (" + nr.liveError + ", "
                + frames(work.resolve("live_noinit.mp4"), "v") + " / 175)",
                nr.liveError != null && !nr.stopped && frames(work.resolve("live_noinit.mp4"), "v") == 175);

        // Every segment refused with 429: bounded, and the file is kept.
        LiveSim busy = new LiveSim("busy").add("lv", 20);
        busy.window = 20;
        busy.endList = false;
        busy.busyFrom = 6;
        long b0 = System.nanoTime();
        HlsDownloader.Result br = record(busy, "live_busy.mp4", downloader());
        check("live: 429 on every segment ends it as recorded (" + br.liveError + ", "
                + frames(work.resolve("live_busy.mp4"), "v") + " / 125, " + (System.nanoTime() - b0) / 1_000_000_000 + " s)",
                br.liveError != null && !br.stopped && frames(work.resolve("live_busy.mp4"), "v") == 125);
        Field hosts = Class.forName("com.solarized.firedown.hls.HostGate").getDeclaredField("HOSTS");
        hosts.setAccessible(true);
        ((Map<?, ?>) hosts.get(null)).clear();

        // The disk filling up: finished while the index still fits.
        Field fs = HlsDownloader.class.getDeclaredField("freeSpace");
        fs.setAccessible(true);
        Object real = fs.get(null);
        AtomicInteger asks = new AtomicInteger();
        java.util.function.ToLongFunction<File> filling = f -> (100L << 20) - asks.getAndIncrement() * (8L << 20);
        fs.set(null, filling);
        HlsDownloader.Result sr = record(new LiveSim("full").add("lv", 20), "live_full.mp4", downloader());
        fs.set(null, real);
        Path sp = work.resolve("live_full.mp4");
        check("live: ends before the disk is full (" + sr.liveEnd + ", " + frames(sp, "v") + " frames)",
                "storage low".equals(sr.liveEnd) && sr.liveError == null && frames(sp, "v") > 25
                        && frames(sp, "v") < 475 && decodeErrors(sp).isEmpty());
        LiveFile.run();
    }

    // ---- master ------------------------------------------------------------

    static final String MASTER = String.join("\n",
            "#EXTM3U",
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\",NAME=\"English\",LANGUAGE=\"en\",AUTOSELECT=YES,URI=\"a/en.m3u8\"",
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\",NAME=\"Español\",LANGUAGE=\"es-ES\",AUTOSELECT=YES,URI=\"a/es.m3u8\"",
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\",NAME=\"AD\",LANGUAGE=\"es\",AUTOSELECT=YES,CHARACTERISTICS=\"public.accessibility.describes-video\",URI=\"a/ad.m3u8\"",
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"def\",NAME=\"Main\",DEFAULT=YES,URI=\"a/main.m3u8\"",
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"def\",NAME=\"Dub\",LANGUAGE=\"en\",AUTOSELECT=YES,URI=\"a/dub.m3u8\"",
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"muxed\",NAME=\"In the video\",DEFAULT=YES",
            "#EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS=\"avc1.640028,mp4a.40.2\",AUDIO=\"def\"",
            "v/1080.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=2600000,RESOLUTION=1280x720,CODECS=\"hvc1.1.6.L93.B0,mp4a.40.2\",AUDIO=\"aud\"",
            "v/720h.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=3000000,AVERAGE-BANDWIDTH=2800000,RESOLUTION=1280x720,CODECS=\"avc1.64001f,mp4a.40.2\",AUDIO=\"aud\"",
            "v/720.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,CODECS=\"avc1.4d401e,mp4a.40.2\",AUDIO=\"muxed\"",
            "v/360.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=64000,CODECS=\"mp4a.40.2\"",
            "a/only.m3u8", "");

    static void masters() throws Exception {
        HttpUrl db = HttpUrl.parse("https://cdn.example/live/media.m3u8?tok=abc123");
        HlsMediaPlaylist defined = HlsMediaPlaylist.parse("#EXTM3U\n#EXT-X-DEFINE:NAME=\"host\",VALUE=\"https://edge.example\"\n"
                + "#EXT-X-DEFINE:QUERYPARAM=\"tok\"\n#EXT-X-KEY:METHOD=AES-128,URI=\"{$host}/k?t={$tok}\"\n"
                + "#EXTINF:4,\n{$host}/s0.ts?t={$tok}\n#EXTINF:4,\nseg{$undefined}.ts\n#EXT-X-ENDLIST\n", db);
        check("EXT-X-DEFINE: VALUE and QUERYPARAM substituted in URIs and attributes ("
                        + defined.segments.get(0).uri + ", " + defined.segments.get(0).key.uri + ")",
                defined.segments.get(0).uri.equals("https://edge.example/s0.ts?t=abc123")
                        && "https://edge.example/k?t=abc123".equals(defined.segments.get(0).key.uri));
        check("EXT-X-DEFINE: an undefined name is left as written (" + defined.segments.get(1).uri + ")",
                defined.segments.get(1).uri.contains("%7B$undefined%7D") || defined.segments.get(1).uri.contains("{$undefined}"));
        // EXT-X-DEFINE IMPORT: a media playlist takes the variable its master defines.
        HttpUrl mb = HttpUrl.parse("https://cdn.example/m/master.m3u8?sig=xyz");
        HlsMasterResolver.Choice imp = HlsMasterResolver.resolve("#EXTM3U\n#EXT-X-DEFINE:NAME=\"edge\",VALUE=\"https://e7.example\"\n"
                + "#EXT-X-DEFINE:QUERYPARAM=\"sig\"\n#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360\nv.m3u8\n", mb, null, "en");
        HlsMediaPlaylist imported = HlsMediaPlaylist.parse("#EXTM3U\n#EXT-X-DEFINE:IMPORT=\"edge\"\n#EXT-X-DEFINE:IMPORT=\"sig\"\n"
                + "#EXT-X-DEFINE:IMPORT=\"absent\"\n#EXTINF:4,\n{$edge}/s0.ts?sig={$sig}\n#EXTINF:4,\ns{$absent}.ts\n#EXT-X-ENDLIST\n",
                HttpUrl.parse("https://cdn.example/m/v.m3u8"), imp.variables);
        check("EXT-X-DEFINE IMPORT: the master's VALUE and QUERYPARAM reach the media playlist ("
                + imported.segments.get(0).uri + ")", imported.segments.get(0).uri.equals("https://e7.example/s0.ts?sig=xyz"));
        check("EXT-X-DEFINE IMPORT: a name the master does not define is left as written (" + imported.segments.get(1).uri + ")",
                imported.segments.get(1).uri.contains("absent"));
        HttpUrl b = HttpUrl.parse("https://cdn.example/show/master.m3u8");
        HlsMasterResolver.Choice c = HlsMasterResolver.resolve(MASTER, b, "1280x720", "es");
        check("master: 720p picks the H.264 rung over the HEVC one (" + c.videoUrl + ")",
                c.videoUrl.equals("https://cdn.example/show/v/720.m3u8"));
        check("master: its AUDIO group, the phone's language (" + c.audioUrl + ")",
                "https://cdn.example/show/a/es.m3u8".equals(c.audioUrl));
        c = HlsMasterResolver.resolve(MASTER, b, "1280x720", "fr");
        check("master: no language match: the group's first, never the audio description (" + c.audioUrl + ")",
                "https://cdn.example/show/a/en.m3u8".equals(c.audioUrl));
        c = HlsMasterResolver.resolve(MASTER, b, "1920x1080", "en");
        check("master: DEFAULT=YES wins over a language match (" + c.audioUrl + ")",
                "https://cdn.example/show/a/main.m3u8".equals(c.audioUrl) && c.videoUrl.endsWith("v/1080.m3u8"));
        c = HlsMasterResolver.resolve(MASTER, b, "640x360", "en");
        check("master: a group with no URI is audio in the variant (" + c.audioUrl + ")",
                c.audioUrl == null && c.videoUrl.endsWith("v/360.m3u8"));
        c = HlsMasterResolver.resolve(MASTER, b, "1280x718", "en");
        check("master: a frame size a few rows off is the same rung (" + c.videoUrl + ")", c.videoUrl.endsWith("v/720.m3u8"));
        c = HlsMasterResolver.resolve(MASTER, b, "720x1280", "en");
        check("master: a portrait size matches its rung (" + c.videoUrl + ")", c.videoUrl.endsWith("v/720.m3u8"));
        String adFirst = "#EXTM3U\n"
                + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"g\",NAME=\"AD\",LANGUAGE=\"en\",AUTOSELECT=YES,CHARACTERISTICS=\"public.accessibility.describes-video\",URI=\"ad.m3u8\"\n"
                + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"g\",NAME=\"Main\",LANGUAGE=\"en\",AUTOSELECT=YES,URI=\"main.m3u8\"\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=1000000,RESOLUTION=1280x720,CODECS=\"avc1.64001f,mp4a.40.2\",AUDIO=\"g\"\nv.m3u8\n";
        c = HlsMasterResolver.resolve(adFirst, b, "1280x720", "en");
        check("master: an audio description listed first is passed over (" + c.audioUrl + ")",
                "https://cdn.example/show/main.m3u8".equals(c.audioUrl));
        c = HlsMasterResolver.resolve(MASTER, b, "854x480", "en");
        check("master: a size not listed takes the nearest rung at or below it (" + c.why + ")", c.videoUrl.endsWith("v/360.m3u8"));
        c = HlsMasterResolver.resolve(MASTER, b, "320x180", "en");
        check("master: a size below every rung takes the smallest (" + c.why + ")", c.videoUrl.endsWith("v/360.m3u8"));
        c = HlsMasterResolver.resolve(MASTER, b, "3840x2160", "en");
        check("master: a size above every rung takes the largest (" + c.why + ")", c.videoUrl.endsWith("v/1080.m3u8"));
        c = HlsMasterResolver.resolve(MASTER, b, null, "en");
        check("master: no frame size asked for: the highest bit rate with video (" + c.why + ")",
                c.videoUrl.endsWith("v/1080.m3u8") && !c.audioOnly);
        String unsized = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000\nlow.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=4000000\nhigh.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=2000000\nmid.m3u8\n";
        c = HlsMasterResolver.resolve(unsized, b, "1280x720", "en");
        check("master: no RESOLUTION anywhere: the highest bit rate (" + c.why + ")", c.videoUrl.endsWith("high.m3u8"));
        String audioOnly = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=64000,CODECS=\"mp4a.40.5\"\nlo.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=320000,CODECS=\"mp4a.40.2\"\nhi.m3u8\n";
        c = HlsMasterResolver.resolve(audioOnly, b, null, "en");
        check("master: sound only, several bit rates: the highest, marked sound only (" + c.why + ")",
                c.videoUrl.endsWith("hi.m3u8") && c.audioOnly);
        String one = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=500000\nbasic/index.m3u8\n";
        c = HlsMasterResolver.resolve(one, HttpUrl.parse(base + "master.m3u8"), null, "en");
        check("master: one variant with no RESOLUTION is taken", c.videoUrl.equals(base + "basic/index.m3u8"));

        // End to end: the downloader says master, the resolver names the variant.
        HlsDownloader dl = downloader();
        try {
            dl.load(base + "master.m3u8");
            bad("master: load must say master");
        } catch (HlsDownloader.MasterPlaylistException e) {
            HlsMasterResolver.Choice mc = HlsMasterResolver.resolve(dl.lastPlaylistText(), dl.lastPlaylistUrl(), null, "en");
            Path mo = work.resolve("master_resolved.mp4");
            dl.download(dl.load(mc.videoUrl), mo.toFile(), null);
            check("master: resolved and downloaded (" + frames(mo, "v") + ")", frames(mo, "v") == 300);
        }
    }

    // ---- Common Encryption (fMP4) -------------------------------------------

    static final byte[] CENC_KEY = HexFormat.of().parseHex("2b7e151628aed2a6abf7158809cf4f3c");
    static final byte[] CENC_KID = HexFormat.of().parseHex("0123456789abcdef0123456789abcdef");
    static final byte[] CBCS_IV = HexFormat.of().parseHex("f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff");

    /** An ISO-BMFF box: a leaf's body, or a container's fixed prefix and children. */
    static final class Bx {
        String type;
        byte[] prefix = new byte[0];
        byte[] leaf;
        List<Bx> kids;

        Bx(String type, byte[] leaf) {
            this.type = type;
            this.leaf = leaf;
        }
    }

    static final Set<String> CONTAINERS = Set.of("moov", "trak", "mdia", "minf", "stbl", "moof", "traf",
            "sinf", "schi", "edts", "dinf", "mvex");

    /** The fixed bytes before a box's children: stsd's count, a sample entry's fields. */
    static int prefixLength(String t) {
        switch (t) {
            case "stsd":
                return 8;
            case "avc1": case "hvc1": case "hev1": case "encv":
                return 78;
            case "mp4a": case "enca": case "ac-3": case "ec-3":
                return 28;
            default:
                return -1;
        }
    }

    static List<Bx> parseBoxes(byte[] d, int off, int end) {
        List<Bx> out = new ArrayList<>();
        while (off + 8 <= end) {
            int size = ByteBuffer.wrap(d, off, 4).getInt();
            String t = new String(d, off + 4, 4, StandardCharsets.ISO_8859_1);
            if (size < 8 || off + size > end) {
                throw new IllegalStateException("box " + t + " of " + size + " at " + off);
            }
            int body = off + 8;
            int pl = prefixLength(t);
            if (CONTAINERS.contains(t) || pl >= 0) {
                Bx b = new Bx(t, null);
                b.prefix = Arrays.copyOfRange(d, body, body + Math.max(pl, 0));
                b.kids = parseBoxes(d, body + Math.max(pl, 0), off + size);
                out.add(b);
            } else {
                out.add(new Bx(t, Arrays.copyOfRange(d, body, off + size)));
            }
            off += size;
        }
        return out;
    }

    static byte[] serialize(List<Bx> boxes) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (Bx b : boxes) {
            byte[] body;
            if (b.kids != null) {
                byte[] kids = serialize(b.kids);
                body = concat(b.prefix, kids);
            } else {
                body = b.leaf;
            }
            o.writeBytes(ByteBuffer.allocate(8).putInt(8 + body.length).put(b.type.getBytes(StandardCharsets.ISO_8859_1)).array());
            o.writeBytes(body);
        }
        return o.toByteArray();
    }

    /** The first child of a type, or null. */
    static Bx child(Bx b, String type) {
        for (Bx k : b.kids) {
            if (k.type.equals(type)) return k;
        }
        return null;
    }

    /**
     * cn/ (a clear fMP4 HLS stream) encrypted with Common Encryption, by
     * ISO/IEC 23001-7: cenc (AES-CTR, 8-byte per-sample IVs) and cbcs (AES-CBC
     * from a constant IV, video 1:9 pattern per subsample, audio whole
     * blocks). Video samples get one subsample per NAL: its length prefix and
     * 32 bytes clear, the rest protected. The init's sample entries become
     * encv/enca with a sinf (frma, schm, schi/tenc); each fragment gets a senc
     * and its trun data offsets move by it; sidx boxes are left out.
     */
    static void commonEncryptionFixtures() throws Exception {
        byte[] init = Files.readAllBytes(work.resolve("cn/init.mp4"));
        Map<Integer, Boolean> videoTrack = new HashMap<>();
        for (Bx top : parseBoxes(init, 0, init.length)) {
            if (!top.type.equals("moov")) continue;
            for (Bx trak : top.kids) {
                if (!trak.type.equals("trak")) continue;
                int id = ByteBuffer.wrap(child(trak, "tkhd").leaf, 12, 4).getInt();
                String handler = new String(child(child(trak, "mdia"), "hdlr").leaf, 8, 4, StandardCharsets.ISO_8859_1);
                videoTrack.put(id, handler.equals("vide"));
            }
        }
        for (String scheme : new String[]{"cenc", "cbcs", "cens", "cbc1"}) {
            Path dir = work.resolve("cn_" + scheme);
            Files.createDirectories(dir);
            Files.write(dir.resolve("key.bin"), CENC_KEY);
            List<Bx> boxes = parseBoxes(init, 0, init.length);
            for (Bx top : boxes) {
                if (!top.type.equals("moov")) continue;
                for (Bx trak : top.kids) {
                    if (!trak.type.equals("trak")) continue;
                    boolean video = new String(child(child(trak, "mdia"), "hdlr").leaf, 8, 4, StandardCharsets.ISO_8859_1).equals("vide");
                    Bx stsd = child(child(child(child(trak, "mdia"), "minf"), "stbl"), "stsd");
                    Bx entry = stsd.kids.get(0);
                    String original = entry.type;
                    entry.type = video ? "encv" : "enca";
                    Bx sinf = new Bx("sinf", null);
                    sinf.kids = new ArrayList<>();
                    sinf.kids.add(new Bx("frma", original.getBytes(StandardCharsets.ISO_8859_1)));
                    sinf.kids.add(new Bx("schm", ByteBuffer.allocate(12).putInt(0)
                            .put(scheme.getBytes(StandardCharsets.ISO_8859_1)).putInt(0x10000).array()));
                    Bx schi = new Bx("schi", null);
                    schi.kids = new ArrayList<>();
                    ByteBuffer tenc;
                    if (scheme.equals("cenc")) {
                        tenc = ByteBuffer.allocate(4 + 4 + 16).putInt(0).put(new byte[]{0, 0, 1, 8}).put(CENC_KID);
                    } else if (scheme.equals("cens")) {
                        byte pattern = (byte) (video ? 0x19 : 0x00);
                        tenc = ByteBuffer.allocate(4 + 4 + 16).putInt(0x01000000).put(new byte[]{0, pattern, 1, 8}).put(CENC_KID);
                    } else if (scheme.equals("cbc1")) {
                        tenc = ByteBuffer.allocate(4 + 4 + 16).putInt(0).put(new byte[]{0, 0, 1, 16}).put(CENC_KID);
                    } else {
                        byte pattern = (byte) (video ? 0x19 : 0x00);
                        tenc = ByteBuffer.allocate(4 + 4 + 16 + 1 + 16).putInt(0x01000000)
                                .put(new byte[]{0, pattern, 1, 0}).put(CENC_KID).put((byte) 16).put(CBCS_IV);
                    }
                    schi.kids.add(new Bx("tenc", tenc.array()));
                    sinf.kids.add(schi);
                    entry.kids.add(sinf);
                }
            }
            Files.write(dir.resolve("init.mp4"), serialize(boxes));
            String method = scheme.equals("cenc") || scheme.equals("cens") ? "SAMPLE-AES-CTR" : "SAMPLE-AES";
            StringBuilder pl = new StringBuilder();
            for (String line : Files.readAllLines(work.resolve("cn/index.m3u8"))) {
                if (line.startsWith("#EXT-X-MAP")) {
                    pl.append("#EXT-X-KEY:METHOD=").append(method).append(",URI=\"key.bin\",KEYFORMAT=\"identity\"\n");
                }
                pl.append(line).append('\n');
                if (!line.startsWith("#") && !line.isBlank()) {
                    byte[] seg = Files.readAllBytes(work.resolve("cn/" + line.trim()));
                    Files.write(dir.resolve(line.trim()), encryptFragments(seg, scheme, videoTrack));
                }
            }
            Files.writeString(dir.resolve("index.m3u8"), pl.toString());
        }
    }

    static byte[] encryptFragments(byte[] seg, String scheme, Map<Integer, Boolean> videoTrack) throws Exception {
        byte[] data = seg.clone();
        boolean cenc = scheme.equals("cenc");
        boolean cens = scheme.equals("cens");
        boolean cbc1 = scheme.equals("cbc1");
        Random rnd = new Random(seg.length);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int off = 0;
        while (off + 8 <= seg.length) {
            int size = ByteBuffer.wrap(seg, off, 4).getInt();
            String t = new String(seg, off + 4, 4, StandardCharsets.ISO_8859_1);
            if (t.equals("sidx")) {
                off += size;
                continue;
            }
            if (!t.equals("moof")) {
                out.writeBytes(Arrays.copyOfRange(data, off, off + size));
                off += size;
                continue;
            }
            Bx moof = parseBoxes(seg, off, off + size).get(0);
            int added = 0;
            List<Bx[]> runs = new ArrayList<>();
            for (Bx traf : moof.kids) {
                if (!traf.type.equals("traf")) continue;
                ByteBuffer tfhd = ByteBuffer.wrap(child(traf, "tfhd").leaf);
                int tfFlags = tfhd.getInt() & 0xFFFFFF;
                int track = tfhd.getInt();
                if ((tfFlags & 0x1) != 0) tfhd.getLong();
                if ((tfFlags & 0x2) != 0) tfhd.getInt();
                if ((tfFlags & 0x8) != 0) tfhd.getInt();
                int defaultSize = (tfFlags & 0x10) != 0 ? tfhd.getInt() : 0;
                boolean video = videoTrack.getOrDefault(track, false);
                Bx trun = child(traf, "trun");
                ByteBuffer tr = ByteBuffer.wrap(trun.leaf);
                int trFlags = tr.getInt() & 0xFFFFFF;
                int count = tr.getInt();
                int dataOffset = (trFlags & 0x1) != 0 ? tr.getInt() : 0;
                if ((trFlags & 0x4) != 0) tr.getInt();
                int[] sizes = new int[count];
                for (int i = 0; i < count; i++) {
                    if ((trFlags & 0x100) != 0) tr.getInt();
                    sizes[i] = (trFlags & 0x200) != 0 ? tr.getInt() : defaultSize;
                    if ((trFlags & 0x400) != 0) tr.getInt();
                    if ((trFlags & 0x800) != 0) tr.getInt();
                }
                ByteArrayOutputStream senc = new ByteArrayOutputStream();
                senc.writeBytes(ByteBuffer.allocate(8).putInt(video ? 2 : 0).putInt(count).array());
                int p = off + dataOffset;
                for (int i = 0; i < count; i++) {
                    byte[] iv = new byte[16];
                    if (cenc || cens) {
                        byte[] iv8 = new byte[8];
                        rnd.nextBytes(iv8);
                        System.arraycopy(iv8, 0, iv, 0, 8);
                        senc.writeBytes(iv8);
                    } else if (cbc1) {
                        rnd.nextBytes(iv);
                        senc.writeBytes(iv);
                    } else {
                        iv = CBCS_IV.clone();
                    }
                    List<int[]> subs = new ArrayList<>();
                    if (video) {
                        int q = p;
                        while (q + 4 <= p + sizes[i]) {
                            int len = ByteBuffer.wrap(data, q, 4).getInt();
                            int clear = 4 + Math.min(len, 32);
                            if (cbc1) {
                                // cbc1: whole blocks only in a protected range.
                                clear += (4 + len - clear) % 16;
                            }
                            subs.add(new int[]{clear, 4 + len - clear});
                            q += 4 + len;
                        }
                        senc.writeBytes(ByteBuffer.allocate(2).putShort((short) subs.size()).array());
                        for (int[] s2 : subs) {
                            senc.writeBytes(ByteBuffer.allocate(6).putShort((short) s2[0]).putInt(s2[1]).array());
                        }
                    } else {
                        subs.add(new int[]{0, sizes[i]});
                    }
                    Cipher ctr = null;
                    if (cenc || cens) {
                        ctr = Cipher.getInstance("AES/CTR/NoPadding");
                        ctr.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(CENC_KEY, "AES"), new IvParameterSpec(iv));
                    }
                    byte[] chain1 = iv.clone();
                    int q = p;
                    for (int[] s2 : subs) {
                        q += s2[0];
                        if (cenc || (cens && !video)) {
                            byte[] enc = ctr.update(data, q, s2[1]);
                            if (enc != null) System.arraycopy(enc, 0, data, q, enc.length);
                        } else if (cens) {
                            // 1:9 pattern, the keystream over the encrypted blocks only.
                            int r = q;
                            int end = q + s2[1];
                            while (end - r >= 16) {
                                byte[] enc = ctr.update(data, r, 16);
                                System.arraycopy(enc, 0, data, r, 16);
                                r += 16;
                                r += Math.min(9 * 16, end - r);
                            }
                        } else if (cbc1) {
                            // The chain runs on across the sample's subsamples.
                            int r = q;
                            int end = q + s2[1];
                            while (end - r >= 16) {
                                byte[] c = cbcEncrypt(CENC_KEY, chain1, Arrays.copyOfRange(data, r, r + 16));
                                System.arraycopy(c, 0, data, r, 16);
                                chain1 = c;
                                r += 16;
                            }
                        } else {
                            byte[] chain = CBCS_IV.clone();
                            int r = q;
                            int end = q + s2[1];
                            while (end - r >= 16) {
                                byte[] c = cbcEncrypt(CENC_KEY, chain, Arrays.copyOfRange(data, r, r + 16));
                                System.arraycopy(c, 0, data, r, 16);
                                chain = c;
                                r += 16;
                                if (video) {
                                    r += Math.min(9 * 16, end - r);
                                }
                            }
                        }
                        q += s2[1];
                    }
                    p += sizes[i];
                }
                Bx sencBox = new Bx("senc", senc.toByteArray());
                traf.kids.add(sencBox);
                added += 8 + sencBox.leaf.length;
                runs.add(new Bx[]{trun});
            }
            for (Bx[] r : runs) {
                ByteBuffer tr = ByteBuffer.wrap(r[0].leaf);
                int trFlags = tr.getInt(0) & 0xFFFFFF;
                if ((trFlags & 0x1) != 0) {
                    tr.putInt(8, tr.getInt(8) + added);
                }
            }
            out.writeBytes(serialize(List.of(moof)));
            off += size;
        }
        return out.toByteArray();
    }

    static void commonEncryption() throws Exception {
        Path clear = download("cn/index.m3u8", "cn_clear.mp4");
        String want = exec("ffmpeg", "-v", "error", "-i", clear.toString(), "-map", "0", "-c", "copy", "-f", "streamhash", "-hash", "md5", "-");
        for (String scheme : new String[]{"cenc", "cbcs", "cens", "cbc1"}) {
            String label = "fMP4 " + scheme + " (" + (scheme.equals("cenc") || scheme.equals("cens") ? "SAMPLE-AES-CTR" : "SAMPLE-AES") + ")";
            Path out = download("cn_" + scheme + "/index.m3u8", "cn_" + scheme + ".mp4");
            String got = exec("ffmpeg", "-v", "error", "-i", out.toString(), "-map", "0", "-c", "copy", "-f", "streamhash", "-hash", "md5", "-");
            check(label + ": every packet as in the clear stream (" + got.trim().replace('\n', ' ') + ")", !want.isBlank() && want.equals(got));
            check(label + ": decodes cleanly", decodeErrors(out).isEmpty());
            check(label + ": the fixture is encrypted",
                    !Arrays.equals(Files.readAllBytes(work.resolve("cn/s1.m4s")), Files.readAllBytes(work.resolve("cn_" + scheme + "/s1.m4s"))));
        }
        // Both fixtures checked by another decryptor: FFmpeg's mp4 demuxer.
        String clearFrames = exec("ffmpeg", "-v", "error", "-i", clear.toString(), "-map", "0", "-f", "framemd5", "-");
        for (String scheme : new String[]{"cenc", "cbcs", "cens", "cbc1"}) {
            Path joined = work.resolve("cn_" + scheme + "_joined.mp4");
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            all.writeBytes(Files.readAllBytes(work.resolve("cn_" + scheme + "/init.mp4")));
            for (String line : Files.readAllLines(work.resolve("cn_" + scheme + "/index.m3u8"))) {
                if (!line.startsWith("#") && !line.isBlank()) {
                    all.writeBytes(Files.readAllBytes(work.resolve("cn_" + scheme + "/" + line.trim())));
                }
            }
            Files.write(joined, all.toByteArray());
            String byFfmpeg = exec("ffmpeg", "-v", "error", "-decryption_key", HexFormat.of().formatHex(CENC_KEY),
                    "-i", joined.toString(), "-map", "0", "-f", "framemd5", "-");
            check("fixture: FFmpeg decrypts the " + scheme + " fixture to the clear frames",
                    frameHashes(byFfmpeg).equals(frameHashes(clearFrames)));
        }
        // Encrypted samples with no key AFTER clear ones (a clear sequence,
        // then an encrypted init and segments with no EXT-X-KEY: the shape of
        // a ClearKey stream): refused, and no partial file left behind.
        List<String> lines = Files.readAllLines(work.resolve("cn/index.m3u8"));
        StringBuilder mix = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-PLAYLIST-TYPE:VOD\n");
        for (String line : lines) {
            if (line.startsWith("#EXT-X-TARGETDURATION")) mix.append(line).append('\n');
        }
        mix.append("#EXT-X-MAP:URI=\"../cn/init.mp4\"\n");
        boolean firstSeg = true;
        String extinf = null;
        for (String line : lines) {
            if (line.startsWith("#EXTINF")) {
                extinf = line;
            } else if (!line.startsWith("#") && !line.isBlank()) {
                if (firstSeg) {
                    mix.append(extinf).append("\n../cn/").append(line.trim()).append('\n');
                    mix.append("#EXT-X-DISCONTINUITY\n#EXT-X-MAP:URI=\"../cn_cenc/init.mp4\"\n");
                    firstSeg = false;
                } else {
                    mix.append(extinf).append("\n../cn_cenc/").append(line.trim()).append('\n');
                }
            }
        }
        mix.append("#EXT-X-ENDLIST\n");
        Files.createDirectories(work.resolve("cn_nokey"));
        Files.writeString(work.resolve("cn_nokey/index.m3u8"), mix.toString());
        Path nokey = work.resolve("cn_nokey.mp4");
        HlsDownloader dk = downloader();
        String refused = "none";
        try {
            dk.download(dk.load(base + "cn_nokey/index.m3u8"), nokey.toFile(), null);
        } catch (HlsUnsupportedException e) {
            refused = e.encrypted ? "encrypted" : e.getMessage();
        } catch (IOException e) {
            refused = "io: " + e.getMessage();
        }
        check("encrypted samples with no key after clear ones: refused, no partial file (" + refused + ", "
                + (Files.exists(nokey) ? Files.size(nokey) + " bytes left" : "no file") + ")",
                refused.equals("encrypted") && !Files.exists(nokey));
        section("clearkey");
        ClearKeyHarness.run(want);
    }

    // ---- packed audio -------------------------------------------------------

    static final String[][] PACKED = {
            // dir, encoder, segment format, extension
            {"pk_aac", "aac -b:a 96k", "adts", "aac"},
            {"pk_mp3", "libmp3lame -b:a 128k", "mp3", "mp3"},
            {"pk_ac3", "ac3 -b:a 192k", "ac3", "ac3"},
            {"pk_eac3", "eac3 -b:a 192k", "eac3", "ec3"},
    };

    /**
     * Packed audio (RFC 8216 3.4): 12 s of sound cut into raw frame files by
     * FFmpeg's segment muxer, each given an ID3 tag with Apple's
     * transportStreamTimestamp PRIV frame (from 10 s, and across the 33-bit
     * wrap), a playlist with no tags at all, and one whose third segment's
     * timestamp says it starts 1 s late.
     */
    static void packedFixtures() throws Exception {
        for (String[] k : PACKED) {
            String dir = k[0];
            String opts = k[2].equals("mp3") ? " -segment_format_options write_xing=0:id3v2_version=0" : "";
            ff(dir, "-f lavfi -i sine=frequency=440:sample_rate=48000 -t 12 -ac 2 -c:a " + k[1]
                    + " -f segment -segment_time 3 -segment_format " + k[2] + opts
                    + " -segment_list " + dir + "/list.csv " + dir + "/s%d." + k[3]);
            List<String[]> segs = new ArrayList<>();
            for (String line : Files.readAllLines(work.resolve(dir + "/list.csv"))) {
                // The segment muxer can leave a one-frame last piece, which ffprobe cannot open.
                if (!line.isBlank() && Files.size(work.resolve(dir + "/" + line.split(",")[0])) > 1024) {
                    segs.add(line.split(","));
                }
            }
            // The list the checks count frames over: the pieces kept.
            StringBuilder kept = new StringBuilder();
            for (String[] seg : segs) kept.append(String.join(",", seg)).append('\n');
            Files.writeString(work.resolve(dir + "/list.csv"), kept.toString());
            // 10 s in; 6 s before the 33-bit wrap (the third segment, the first after
            // it, 1 s late: only an unwrapped timestamp keeps that gap, a wrong
            // one reads as a splice and is placed right after); 1 s late; SAMPLE-AES.
            long[] bases = {900_000L, (1L << 33) - 6 * 90_000L, 900_000L, 900_000L};
            String[] names = {"id3", "wrap", "late", "sa"};
            byte[] saKey = HexFormat.of().parseHex("8899aabbccddeeff0011223344556677");
            byte[] saIv = HexFormat.of().parseHex("a0a1a2a3a4a5a6a7a8a9aaabacadaeaf");
            Files.write(work.resolve(dir + "/key.bin"), saKey);
            for (int n = 0; n < names.length; n++) {
                StringBuilder pl = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:4\n#EXT-X-PLAYLIST-TYPE:VOD\n");
                if (names[n].equals("sa")) {
                    if (k[2].equals("mp3")) {
                        continue; // SAMPLE-AES has no MP3.
                    }
                    pl.append("#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"key.bin\",IV=0xa0a1a2a3a4a5a6a7a8a9aaabacadaeaf\n");
                }
                for (int i = 0; i < segs.size(); i++) {
                    double start = Double.parseDouble(segs.get(i)[1]);
                    double end = Double.parseDouble(segs.get(i)[2]);
                    long ts = bases[n] + Math.round(start * 90_000) + ((names[n].equals("late") || names[n].equals("wrap")) && i >= 2 ? 90_000 : 0);
                    byte[] body = Files.readAllBytes(work.resolve(dir + "/" + segs.get(i)[0]));
                    if (names[n].equals("sa")) {
                        body = encryptFrames(body, saKey, saIv, k[2].equals("adts"));
                    }
                    String seg = names[n] + "_" + segs.get(i)[0];
                    Files.write(work.resolve(dir + "/" + seg), concat(id3Timestamp(ts & 0x1FFFFFFFFL), body));
                    pl.append(String.format(Locale.ROOT, "#EXTINF:%.6f,\n", end - start)).append(seg).append('\n');
                }
                Files.writeString(work.resolve(dir + "/" + names[n] + ".m3u8"), pl.append("#EXT-X-ENDLIST\n").toString());
            }
            StringBuilder plain = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:4\n#EXT-X-PLAYLIST-TYPE:VOD\n");
            for (String[] seg : segs) {
                plain.append(String.format(Locale.ROOT, "#EXTINF:%.6f,\n",
                        Double.parseDouble(seg[2]) - Double.parseDouble(seg[1]))).append(seg[0]).append('\n');
            }
            Files.writeString(work.resolve(dir + "/plain.m3u8"), plain.append("#EXT-X-ENDLIST\n").toString());
        }
    }

    /** An ID3v2.4 tag holding one PRIV frame: Apple's transportStreamTimestamp. */
    static byte[] id3Timestamp(long ts90k) {
        byte[] owner = "com.apple.streaming.transportStreamTimestamp".getBytes(StandardCharsets.ISO_8859_1);
        int body = owner.length + 1 + 8;
        ByteBuffer b = ByteBuffer.allocate(10 + 10 + body);
        b.put(new byte[]{'I', 'D', '3', 4, 0, 0});
        b.put(syncsafe(10 + body));
        b.put(new byte[]{'P', 'R', 'I', 'V'});
        b.put(syncsafe(body));
        b.put(new byte[]{0, 0});
        b.put(owner).put((byte) 0).putLong(ts90k);
        return b.array();
    }

    static byte[] syncsafe(int v) {
        return new byte[]{(byte) ((v >> 21) & 0x7F), (byte) ((v >> 14) & 0x7F), (byte) ((v >> 7) & 0x7F), (byte) (v & 0x7F)};
    }

    static byte[] concat(byte[] a, byte[] b) {
        byte[] r = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    /** Segments over the size cap: read in pieces, the same file as FFmpeg's remux. */
    static void streamed() throws Exception {
        long capBefore = setMaxSegment(100_000);
        long flushBefore = setStreamFlush(50_000);
        try {
            sameAsFfmpeg("streamed TS", "basic/index.m3u8");
            sameAsFfmpeg("streamed fMP4 (its mdat over the cap)", "fmp4/index.m3u8");
            sameAsFfmpeg("streamed AES-128 (decrypted on the way)", "aes/iv.m3u8");
            sameAsFfmpeg("streamed byte ranges", "range/index.m3u8");
            ignoreRange = true;
            sameAsFfmpeg("streamed byte ranges, server ignores Range", "range/index.m3u8");
            ignoreRange = false;
            sameAs("streamed TS behind a PNG", "obf/png-stream.txt", "basic/index.m3u8");
            sameAs("streamed fMP4 behind a PNG", "obf/fmp4-stream.txt", "fmp4/index.m3u8");
            dropOnce.add("/basic/s1.ts");
            Path sdrop = download("basic/index.m3u8", "stream_drop.mp4");
            check("streamed: a connection dropped mid-segment resumes where it stopped (" + frames(sdrop, "v") + ")",
                    frames(sdrop, "v") == 300 && dropOnce.isEmpty() && decodeErrors(sdrop).isEmpty());
        } finally {
            setMaxSegment(capBefore);
            setStreamFlush(flushBefore);
        }
        streamedPacked();
    }

    /** Packed audio segments over the cap: read in pieces, every frame kept, one continuous stream. */
    static void streamedPacked() throws Exception {
        long capBefore = setMaxSegment(20_000);
        long flushBefore = setStreamFlush(5_000);
        try {
            for (String[] k : PACKED) {
                String dir = k[0];
                if (!Files.exists(work.resolve(dir + "/list.csv"))) {
                    continue;
                }
                int total = 0;
                long largest = 0;
                for (String line : Files.readAllLines(work.resolve(dir + "/list.csv"))) {
                    if (!line.isBlank()) {
                        Path seg = work.resolve(dir + "/" + line.split(",")[0]);
                        total += frames(seg, "a");
                        largest = Math.max(largest, Files.size(seg));
                    }
                }
                String label = "streamed packed " + k[3] + " (segments up to " + largest + " bytes, cap 20000)";
                Path out = download(dir + "/id3.m3u8", dir + "_streamed.mp4");
                List<Double> pts = ptsList(out, "a");
                Collections.sort(pts);
                double maxGap = 0;
                for (int i = 1; i < pts.size(); i++) {
                    maxGap = Math.max(maxGap, pts.get(i) - pts.get(i - 1));
                }
                check(label + ": every frame kept (" + pts.size() + " / " + total + "), largest step " + fmt(maxGap),
                        pts.size() == total && maxGap < 0.04);
                check(label + ": decodes cleanly", decodeErrors(out).isEmpty());
            }
        } finally {
            setMaxSegment(capBefore);
            setStreamFlush(flushBefore);
        }
    }

    static void packed() throws Exception {
        for (String[] k : PACKED) {
            String dir = k[0];
            int total = 0;
            for (String line : Files.readAllLines(work.resolve(dir + "/list.csv"))) {
                if (!line.isBlank()) total += frames(work.resolve(dir + "/" + line.split(",")[0]), "a");
            }
            String codec = probe(work.resolve(dir + "/s0." + k[3]), "a", "stream=codec_name").trim().split(",")[0];
            for (String name : new String[]{"id3", "wrap", "plain", "late"}) {
                String label = "packed " + codec + " (" + name + ")";
                Path out = download(dir + "/" + name + ".m3u8", dir + "_" + name + ".mp4");
                List<Double> pts = ptsList(out, "a");
                Collections.sort(pts);
                double maxGap = 0;
                int gapAt = -1;
                for (int i = 1; i < pts.size(); i++) {
                    double g = pts.get(i) - pts.get(i - 1);
                    if (g > maxGap) {
                        maxGap = g;
                        gapAt = i;
                    }
                }
                double first = pts.isEmpty() ? -1 : pts.get(0);
                double span = pts.isEmpty() ? 0 : pts.get(pts.size() - 1) - first;
                String got = probe(out, "a", "stream=codec_name").trim().split(",")[0];
                check(label + ": every frame kept (" + pts.size() + " / " + total + "), read back as " + got,
                        pts.size() == total && got.equals(codec));
                check(label + ": starts at 0 (" + fmt(first) + ")", Math.abs(first) < 0.001);
                if (name.equals("late") || name.equals("wrap")) {
                    // The ID3 timestamp is what places the segment: a 1 s gap where it says so.
                    check(label + ": the late segment starts 1 s late (gap " + fmt(maxGap) + ", span " + fmt(span) + ")",
                            maxGap > 0.95 && maxGap < 1.1 && span > 12.8 && span < 13.1);
                } else {
                    check(label + ": one continuous stream (largest step " + fmt(maxGap) + ", span " + fmt(span) + ")",
                            maxGap < 0.04 && span > 11.8 && span < 12.1);
                }
                check(label + ": decodes cleanly", decodeErrors(out).isEmpty());
                if (name.equals("id3")) {
                    long media = 0;
                    for (String line : Files.readAllLines(work.resolve(dir + "/list.csv"))) {
                        if (!line.isBlank()) media += Files.size(work.resolve(dir + "/" + line.split(",")[0]));
                    }
                    // The index reserve is sized for sound, not for video (1000 bytes a second).
                    check(label + ": no video-sized index reserve (" + Files.size(out) + " bytes for " + media + ")",
                            Files.size(out) < media + 64 * 1024 + 12 * 400);
                }
            }
            if (!k[2].equals("mp3")) {
                Path clear = work.resolve(dir + "_id3.mp4");
                Path enc = download(dir + "/sa.m3u8", dir + "_sa.mp4");
                String a = exec("ffmpeg", "-v", "error", "-i", clear.toString(), "-map", "0", "-c", "copy", "-f", "streamhash", "-hash", "md5", "-");
                String b = exec("ffmpeg", "-v", "error", "-i", enc.toString(), "-map", "0", "-c", "copy", "-f", "streamhash", "-hash", "md5", "-");
                check("packed " + codec + ", SAMPLE-AES: every packet as in the clear stream", !a.isBlank() && a.equals(b));
                check("packed " + codec + ", SAMPLE-AES: the segments are encrypted",
                        !Arrays.equals(Files.readAllBytes(work.resolve(dir + "/sa_s1." + k[3])),
                                Files.readAllBytes(work.resolve(dir + "/id3_s1." + k[3]))));
            }
        }
    }

    // ---- SAMPLE-AES ---------------------------------------------------------

    /**
     * basic/ and ac3/ re-encrypted with Apple's SAMPLE-AES, by the mirror of
     * the decryptor: each PES demuxed, its NALs (types 1 and 5 over 48 bytes:
     * unescaped, 32 clear, 1 block in 10 CBC-encrypted, escaped again) and
     * audio frames (16 clear, whole blocks) encrypted, re-packetized, and the
     * PMT's stream types set to 0xDB / 0xCF / 0xC1 with its CRC redone.
     */
    static void sampleAesFixtures(byte[] key) throws Exception {
        byte[] iv = HexFormat.of().parseHex("00112233445566778899aabbccddeeff");
        for (String dir : new String[]{"basic", "ac3", "eac3"}) {
            Path out = work.resolve("sa_" + dir);
            Files.createDirectories(out);
            Files.write(out.resolve("key.bin"), key);
            StringBuilder ex = new StringBuilder();
            StringBuilder sq = new StringBuilder();
            long seq = 0;
            for (String line : Files.readAllLines(work.resolve(dir + "/index.m3u8"))) {
                if (!line.startsWith("#") && !line.isBlank()) {
                    byte[] clear = Files.readAllBytes(work.resolve(dir + "/" + line));
                    Files.write(out.resolve("iv_" + line), sampleAesTs(clear, key, iv));
                    Files.write(out.resolve("sq_" + line), sampleAesTs(clear, key, HlsDownloaderIv.of(seq)));
                    ex.append("iv_").append(line).append('\n');
                    sq.append("sq_").append(line).append('\n');
                    seq++;
                } else if (line.startsWith("#EXTINF")) {
                    ex.append(line).append('\n');
                    sq.append(line).append('\n');
                } else if (line.startsWith("#EXT-X-TARGETDURATION") || line.startsWith("#EXTM3U")
                        || line.startsWith("#EXT-X-VERSION") || line.startsWith("#EXT-X-PLAYLIST-TYPE")) {
                    ex.append(line).append('\n');
                    sq.append(line).append('\n');
                    if (line.startsWith("#EXT-X-PLAYLIST-TYPE")) {
                        ex.append("#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"key.bin\",IV=0x00112233445566778899aabbccddeeff\n");
                        sq.append("#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"key.bin\"\n");
                    }
                }
            }
            ex.append("#EXT-X-ENDLIST\n");
            sq.append("#EXT-X-ENDLIST\n");
            Files.writeString(out.resolve("iv.m3u8"), ex.toString());
            Files.writeString(out.resolve("seq.m3u8"), sq.toString());
        }
    }

    /** RFC 8216 5.2's IV for a media sequence number. */
    static final class HlsDownloaderIv {
        static byte[] of(long seq) {
            return ByteBuffer.allocate(16).putLong(0).putLong(seq).array();
        }
    }

    static byte[] sampleAesTs(byte[] ts, byte[] key, byte[] iv) throws Exception {
        int pmtPid = -1;
        Map<Integer, Integer> types = new HashMap<>();
        // Pass 1: the PMT and each PES, by its first packet.
        Map<Integer, List<Integer>> pesStarts = new HashMap<>();
        Map<Integer, byte[]> pesByStart = new HashMap<>();
        Map<Integer, ByteArrayOutputStream> open = new HashMap<>();
        Map<Integer, Integer> openStart = new HashMap<>();
        for (int p = 0; p + 188 <= ts.length; p += 188) {
            int pid = ((ts[p + 1] & 0x1F) << 8) | (ts[p + 2] & 0xFF);
            boolean pusi = (ts[p + 1] & 0x40) != 0;
            int afc = (ts[p + 3] >> 4) & 3;
            int start = p + 4 + (afc >= 2 ? 1 + (ts[p + 4] & 0xFF) : 0);
            if (pid == 0 && pusi) {
                int t = start + 1 + (ts[start] & 0xFF);
                pmtPid = ((ts[t + 10] & 0x1F) << 8) | (ts[t + 11] & 0xFF);
            } else if (pid == pmtPid && pusi) {
                int t = start + 1 + (ts[start] & 0xFF);
                int sl = ((ts[t + 1] & 0x0F) << 8) | (ts[t + 2] & 0xFF);
                int end = t + 3 + sl - 4;
                int e = t + 12 + (((ts[t + 10] & 0x0F) << 8) | (ts[t + 11] & 0xFF));
                while (e + 5 <= end) {
                    types.put(((ts[e + 1] & 0x1F) << 8) | (ts[e + 2] & 0xFF), ts[e] & 0xFF);
                    e += 5 + (((ts[e + 3] & 0x0F) << 8) | (ts[e + 4] & 0xFF));
                }
            } else if (types.containsKey(pid) && (afc & 1) != 0) {
                if (pusi) {
                    close(pid, open, openStart, pesByStart);
                    open.put(pid, new ByteArrayOutputStream());
                    openStart.put(pid, p);
                }
                if (open.containsKey(pid)) {
                    open.get(pid).write(ts, start, p + 188 - start);
                }
            }
        }
        for (Integer pid : new ArrayList<>(open.keySet())) {
            close(pid, open, openStart, pesByStart);
        }
        // Pass 2: everything in order, each PES encrypted at its first packet.
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Map<Integer, Integer> cc = new HashMap<>();
        for (int p = 0; p + 188 <= ts.length; p += 188) {
            int pid = ((ts[p + 1] & 0x1F) << 8) | (ts[p + 2] & 0xFF);
            if (pesByStart.containsKey(p)) {
                byte[] pes = encryptPes(pesByStart.get(p), types.get(pid), key, iv);
                packetize(out, pid, pes, cc);
            } else if (types.containsKey(pid)) {
                continue;
            } else if (pid == pmtPid && (ts[p + 1] & 0x40) != 0) {
                byte[] pk = Arrays.copyOfRange(ts, p, p + 188);
                patchPmt(pk);
                out.write(pk, 0, 188);
            } else {
                out.write(ts, p, 188);
            }
        }
        return out.toByteArray();
    }

    private static void close(int pid, Map<Integer, ByteArrayOutputStream> open,
                              Map<Integer, Integer> openStart, Map<Integer, byte[]> pesByStart) {
        ByteArrayOutputStream b = open.remove(pid);
        if (b != null) {
            pesByStart.put(openStart.remove(pid), b.toByteArray());
        }
    }

    static void patchPmt(byte[] pk) {
        int afc = (pk[3] >> 4) & 3;
        int start = 4 + (afc >= 2 ? 1 + (pk[4] & 0xFF) : 0);
        int t = start + 1 + (pk[start] & 0xFF);
        int sl = ((pk[t + 1] & 0x0F) << 8) | (pk[t + 2] & 0xFF);
        int end = t + 3 + sl - 4;
        int e = t + 12 + (((pk[t + 10] & 0x0F) << 8) | (pk[t + 11] & 0xFF));
        while (e + 5 <= end) {
            int type = pk[e] & 0xFF;
            pk[e] = (byte) (type == 0x1B ? 0xDB : type == 0x0F ? 0xCF : type == 0x81 ? 0xC1 : type == 0x87 ? 0xC2 : type);
            e += 5 + (((pk[e + 3] & 0x0F) << 8) | (pk[e + 4] & 0xFF));
        }
        int crc = crc32Mpeg(pk, t, end);
        pk[end] = (byte) (crc >>> 24);
        pk[end + 1] = (byte) (crc >>> 16);
        pk[end + 2] = (byte) (crc >>> 8);
        pk[end + 3] = (byte) crc;
    }

    static int crc32Mpeg(byte[] d, int from, int to) {
        int crc = 0xFFFFFFFF;
        for (int i = from; i < to; i++) {
            crc ^= (d[i] & 0xFF) << 24;
            for (int k = 0; k < 8; k++) {
                crc = (crc & 0x80000000) != 0 ? (crc << 1) ^ 0x04C11DB7 : crc << 1;
            }
        }
        return crc;
    }

    static byte[] encryptPes(byte[] pes, int type, byte[] key, byte[] iv) throws Exception {
        int headerLen = 9 + (pes[8] & 0xFF);
        byte[] es = Arrays.copyOfRange(pes, headerLen, pes.length);
        byte[] enc;
        if (type == 0x1B) {
            enc = encryptH264(es, key, iv);
        } else if (type == 0x0F) {
            enc = encryptFrames(es, key, iv, true);
        } else if (type == 0x81 || type == 0x87) {
            enc = encryptFrames(es, key, iv, false);
        } else {
            enc = es;
        }
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(pes, 0, headerLen);
        o.write(enc, 0, enc.length);
        byte[] r = o.toByteArray();
        int len = ((pes[4] & 0xFF) << 8) | (pes[5] & 0xFF);
        int newLen = len == 0 || r.length - 6 > 0xFFFF ? 0 : r.length - 6;
        r[4] = (byte) (newLen >> 8);
        r[5] = (byte) newLen;
        return r;
    }

    static byte[] cbcEncrypt(byte[] key, byte[] iv, byte[] data) throws Exception {
        Cipher c = Cipher.getInstance("AES/CBC/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return c.doFinal(data);
    }

    /** Encrypted NALs that needed emulation prevention afterwards (the fixture must have some). */
    static int escapedNals;

    static byte[] encryptH264(byte[] es, byte[] key, byte[] iv) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int i = 0;
        List<int[]> nals = new ArrayList<>();
        for (int k = 0; k + 2 < es.length; k++) {
            if (es[k] == 0 && es[k + 1] == 0 && es[k + 2] == 1) {
                nals.add(new int[]{k, k + 3});
                k += 2;
            }
        }
        if (nals.isEmpty()) return es;
        o.write(es, 0, nals.get(0)[0]);
        for (int n = 0; n < nals.size(); n++) {
            int sc = nals.get(n)[0];
            int body = nals.get(n)[1];
            int end = n + 1 < nals.size() ? nals.get(n + 1)[0] : es.length;
            // A 4-byte start code's leading zero belongs to the next NAL's start code.
            int trimmed = end;
            while (n + 1 < nals.size() && trimmed > body && es[trimmed - 1] == 0) trimmed--;
            o.write(es, sc, body - sc);
            int type = es[body] & 0x1F;
            if ((type == 1 || type == 5) && trimmed - body > 48) {
                // Apple: encrypt the stream as it is (escaped), then escape again.
                byte[] raw = Arrays.copyOfRange(es, body, trimmed);
                byte[] chain = iv.clone();
                int p2 = 32;
                int rem = raw.length - 32;
                while (rem > 0) {
                    if (rem > 16) {
                        byte[] blk = cbcEncrypt(key, chain, Arrays.copyOfRange(raw, p2, p2 + 16));
                        System.arraycopy(blk, 0, raw, p2, 16);
                        chain = blk;
                        p2 += 16;
                        rem -= 16;
                    }
                    int skip = Math.min(144, rem);
                    p2 += skip;
                    rem -= skip;
                }
                byte[] esc = escapeNal(raw);
                if (esc.length != raw.length) {
                    escapedNals++;
                }
                o.write(esc, 0, esc.length);
            } else {
                o.write(es, body, trimmed - body);
            }
            o.write(es, trimmed, end - trimmed);
        }
        return o.toByteArray();
    }

    static byte[] unescapeNal(byte[] d, int from, int to) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int zeros = 0;
        for (int i = from; i < to; i++) {
            int b = d[i] & 0xFF;
            if (zeros >= 2 && b == 3) { zeros = 0; continue; }
            o.write(b);
            zeros = b == 0 ? zeros + 1 : 0;
        }
        return o.toByteArray();
    }

    static byte[] escapeNal(byte[] d) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int zeros = 0;
        for (byte v : d) {
            int b = v & 0xFF;
            if (zeros >= 2 && b <= 3) { o.write(3); zeros = 0; }
            o.write(b);
            zeros = b == 0 ? zeros + 1 : 0;
        }
        return o.toByteArray();
    }

    /** ADTS (header + 16 clear) or AC-3 (16 clear from the sync word) frames: whole blocks after. */
    static byte[] encryptFrames(byte[] es, byte[] key, byte[] iv, boolean adts) throws Exception {
        byte[] out = es.clone();
        int i = 0;
        while (i + 7 < out.length) {
            int len;
            int skip;
            if (adts) {
                if ((out[i] & 0xFF) != 0xFF || (out[i + 1] & 0xF0) != 0xF0) break;
                len = ((out[i + 3] & 0x03) << 11) | ((out[i + 4] & 0xFF) << 3) | ((out[i + 5] & 0xE0) >> 5);
                skip = ((out[i + 1] & 1) == 1 ? 7 : 9) + 16;
            } else {
                if ((out[i] & 0xFF) != 0x0B || (out[i + 1] & 0xFF) != 0x77) break;
                int bsid = (out[i + 5] & 0xF8) >> 3;
                if (bsid > 10) {
                    // E-AC-3: frmsiz in words minus one (six blocks per sync frame here, so each is a frame).
                    len = ((((out[i + 2] & 0x07) << 8) | (out[i + 3] & 0xFF)) + 1) * 2;
                } else {
                    len = ac3FrameBytes((out[i + 4] & 0xC0) >> 6, out[i + 4] & 0x3F);
                }
                skip = 16;
            }
            if (len <= 0 || i + len > out.length) break;
            int blocks = (len - skip) / 16;
            if (blocks > 0) {
                byte[] enc = cbcEncrypt(key, iv, Arrays.copyOfRange(out, i + skip, i + skip + blocks * 16));
                System.arraycopy(enc, 0, out, i + skip, enc.length);
            }
            i += len;
        }
        return out;
    }

    /** ATSC A/52 table 5.18: AC-3 frame size in bytes. */
    static int ac3FrameBytes(int fscod, int frmsizecod) {
        int[] kbps = {32, 32, 40, 40, 48, 48, 56, 56, 64, 64, 80, 80, 96, 96, 112, 112, 128, 128, 160, 160,
                192, 192, 224, 224, 256, 256, 320, 320, 384, 384, 448, 448, 512, 512, 576, 576, 640, 640};
        if (frmsizecod >= kbps.length) return -1;
        int br = kbps[frmsizecod];
        if (fscod == 0) return br * 2 * 2;            // 48 kHz: 2 words per kbps
        if (fscod == 1) return 2 * (br * 320 / 147 + (frmsizecod & 1)); // 44.1 kHz
        if (fscod == 2) return br * 3 * 2;            // 32 kHz
        return -1;
    }

    static void packetize(ByteArrayOutputStream out, int pid, byte[] pes, Map<Integer, Integer> cc) {
        int pos = 0;
        boolean first = true;
        while (pos < pes.length) {
            int n = Math.min(184, pes.length - pos);
            int c = cc.merge(pid, 1, Integer::sum) & 0x0F;
            byte[] pk = new byte[188];
            pk[0] = 0x47;
            pk[1] = (byte) ((first ? 0x40 : 0) | (pid >> 8));
            pk[2] = (byte) pid;
            if (n == 184) {
                pk[3] = (byte) (0x10 | c);
                System.arraycopy(pes, pos, pk, 4, 184);
            } else {
                pk[3] = (byte) (0x30 | c);
                int af = 183 - n;
                pk[4] = (byte) af;
                if (af > 0) {
                    pk[5] = 0;
                    for (int k = 6; k < 5 + af; k++) pk[k] = (byte) 0xFF;
                }
                System.arraycopy(pes, pos, pk, 5 + af, n);
            }
            out.write(pk, 0, 188);
            pos += n;
            first = false;
        }
    }

    /** SAMPLE-AES streams: the decrypted download is the clear one, packet for packet. */
    static void sampleAes() throws Exception {
        for (String dir : new String[]{"basic", "ac3", "eac3"}) {
            Path clear = download(dir + "/index.m3u8", "sa_clear_" + dir + ".mp4");
            for (String kind : new String[]{"iv", "seq"}) {
                String label = "SAMPLE-AES " + (dir.equals("ac3") ? "H.264 + AC-3" : dir.equals("eac3") ? "H.264 + E-AC-3" : "H.264 + AAC")
                        + (kind.equals("iv") ? ", explicit IV" : ", IV from the sequence");
                Path out = download("sa_" + dir + "/" + kind + ".m3u8", "sa_" + dir + "_" + kind + ".mp4");
                String a = exec("ffmpeg", "-v", "error", "-i", clear.toString(), "-map", "0", "-c", "copy", "-f", "streamhash", "-hash", "md5", "-");
                String b = exec("ffmpeg", "-v", "error", "-i", out.toString(), "-map", "0", "-c", "copy", "-f", "streamhash", "-hash", "md5", "-");
                check(label + ": every packet as in the clear stream (" + b.trim().replace('\n', ' ') + ")",
                        !a.isBlank() && a.equals(b));
                check(label + ": decodes cleanly", decodeErrors(out).isEmpty());
            }
        }
        // The fixture checked by another decryptor, FFmpeg's hls demuxer: its AAC decodes to the
        // clear frames and its video packets come out as the clear ones. Its known slips are left
        // out: the explicit IV (with the sequence IV it decrypts each segment's last frame, which
        // the TS reader hands over once the next segment has begun, with the next one's IV), the
        // stream's last two frames (left encrypted), and AC-3 (it keeps the IV running through
        // the frames of a packet, where Apple resets it per frame).
        for (String dir : new String[]{"basic", "ac3"}) {
            if (dir.equals("basic")) {
                String clearA = exec("ffmpeg", "-v", "error", "-i", dir + "/index.m3u8", "-map", "0:a", "-f", "framemd5", "-");
                String encA = exec("ffmpeg", "-v", "error", "-allowed_extensions", "ALL", "-extension_picky", "0", "-i", "sa_" + dir + "/seq.m3u8",
                        "-map", "0:a", "-f", "framemd5", "-");
                check("fixture: FFmpeg decrypts sa_basic's AAC to the clear frames", stripComments(clearA).equals(stripComments(encA)));
            }
            exec("ffmpeg", "-v", "error", "-y", "-i", dir + "/index.m3u8", "-map", "0:v", "-c", "copy", "-f", "h264", "sa_clear_" + dir + ".h264");
            String sizes = exec("ffprobe", "-v", "error", "-i", dir + "/index.m3u8", "-select_streams", "v",
                    "-show_entries", "packet=size", "-of", "csv=p=0");
            byte[] all = Files.readAllBytes(work.resolve("sa_clear_" + dir + ".h264"));
            List<String> expected = new ArrayList<>();
            int at = 0;
            for (String line : sizes.split("\n")) {
                if (line.isBlank()) continue;
                int n = Integer.parseInt(line.trim().replace(",", ""));
                expected.add(HexFormat.of().formatHex(MessageDigest.getInstance("MD5")
                        .digest(Arrays.copyOfRange(all, at, at + n))));
                at += n;
            }
            List<String> got = new ArrayList<>();
            for (String line : exec("ffmpeg", "-v", "error", "-allowed_extensions", "ALL", "-extension_picky", "0", "-i", "sa_" + dir + "/iv.m3u8",
                    "-map", "0:v", "-c", "copy", "-f", "framemd5", "-").split("\n")) {
                if (!line.startsWith("#") && !line.isBlank()) {
                    // dts, pts, duration, size, then the packet's hash (side data after it).
                    got.add(line.split(",")[5].trim());
                }
            }
            int bad = 0;
            int lastBad = -1;
            for (int k = 0; k < Math.min(expected.size(), got.size()); k++) {
                if (!expected.get(k).equals(got.get(k))) {
                    bad++;
                    lastBad = k;
                }
            }
            // FFmpeg leaves the stream's last two frames encrypted (no segment left to name a key).
            check("fixture: FFmpeg decrypts sa_" + dir + "'s video packets to the clear ones, all but the last two ("
                    + bad + " of " + expected.size() + " differ)", at == all.length && expected.size() == got.size()
                    && bad <= 2 && (bad == 0 || lastBad >= expected.size() - 2));
        }
        eac3Chain();
        check("fixture: " + escapedNals + " encrypted NALs got emulation prevention bytes", escapedNals > 0);
        // Not decrypted (the stream types left clear): what SAMPLE-AES encrypts is noise to a decoder.
        check("fixture: the SAMPLE-AES segments are not the clear ones",
                !Arrays.equals(Files.readAllBytes(work.resolve("sa_basic/iv_s0.ts")), Files.readAllBytes(work.resolve("basic/s0.ts"))));
    }

    /**
     * E-AC-3 with two audio blocks per sync frame: three sync frames (and a
     * dependent substream after the third) make one audio frame, over which
     * the CBC chain runs on; the next frame starts from the IV again.
     */
    static void eac3Chain() throws Exception {
        byte[] key = HexFormat.of().parseHex("000102030405060708090a0b0c0d0e0f");
        byte[] iv = HexFormat.of().parseHex("0f0e0d0c0b0a09080706050403020100");
        Random rnd = new Random(7);
        List<byte[]> clear = new ArrayList<>();
        for (int f = 0; f < 8; f++) {
            byte[] sf = new byte[100 + f * 7];
            rnd.nextBytes(sf);
            sf[0] = 0x0B;
            sf[1] = 0x77;
            boolean dependent = f == 3 || f == 7;
            sf[2] = (byte) ((dependent ? 0x40 : 0x00) | (sf[2] & 0x07));
            sf[4] = (byte) (0x00 | 0x10 | (sf[4] & 0x0F)); // fscod 0, numblkscod 1: two blocks
            sf[5] = (byte) (16 << 3);
            clear.add(sf);
        }
        // Encrypt: frame 1 = sync frames 0..3 (3 independents of 2 blocks + a dependent), frame 2 = 4..7.
        List<byte[]> enc = new ArrayList<>();
        byte[] chain = iv;
        for (int f = 0; f < 8; f++) {
            if (f == 0 || f == 4) chain = iv;
            byte[] sf = clear.get(f).clone();
            int blocks = (sf.length - 16) / 16;
            byte[] c = cbcEncrypt(key, chain, Arrays.copyOfRange(sf, 16, 16 + blocks * 16));
            System.arraycopy(c, 0, sf, 16, c.length);
            chain = Arrays.copyOfRange(c, c.length - 16, c.length);
            enc.add(sf);
        }
        SampleAes sa = new SampleAes(key, iv);
        boolean ok = true;
        for (int f = 0; f < 8; f++) {
            byte[] d = enc.get(f).clone();
            sa.decryptEac3(d, 0, d.length);
            ok &= Arrays.equals(d, clear.get(f));
        }
        check("SAMPLE-AES E-AC-3: the chain runs through an audio frame's sync frames", ok);
    }

    /** framemd5's stream index and frame hash per line, timestamps left out. */
    static List<String> frameHashes(String framemd5) {
        List<String> out = new ArrayList<>();
        for (String l : framemd5.split("\n")) {
            if (l.startsWith("#") || l.isBlank()) continue;
            String[] f = l.split(",");
            out.add(f[0].trim() + "," + f[5].trim());
        }
        return out;
    }

    static String stripComments(String framemd5) {
        StringBuilder b = new StringBuilder();
        for (String l : framemd5.split("\n")) {
            if (!l.startsWith("#")) b.append(l).append('\n');
        }
        return b.toString();
    }

    static final int LONG_REPEATS = 2700;

    /** 3 h of media in a JVM whose heap a per-sample table in memory would not fit. */
    static void longVod() throws Exception {
        Path out = work.resolve("long.mp4");
        int segV = frames(work.resolve("long/s.ts"), "v");
        int segA = frames(work.resolve("long/s.ts"), "a");
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder pb = new ProcessBuilder(java, "-Xmx40m", "-cp", System.getProperty("java.class.path"),
                "HlsHarness", work.toString(), "child", base + "long/index.m3u8", out.toString())
                .redirectErrorStream(true);
        long t0 = System.nanoTime();
        Process p = pb.start();
        String log = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        long secs = (System.nanoTime() - t0) / 1_000_000_000L;
        check("3 h VOD in a 40 MB heap completes (" + secs + " s)" + childLog(code, log), code == 0);
        if (code != 0) return;
        double dur = duration(out);
        // Each repeat starts where the longer track of the one before ends.
        // Audio is contiguous across repeats: 1024 samples a frame at 44.1 kHz.
        double want = LONG_REPEATS * Math.max(segV / 25.0, segA * 1024 / 44100.0);
        check("3 h VOD: duration " + fmt(dur) + " ~ " + fmt(want), Math.abs(dur - want) < 5);
        int v = frames(out, "v");
        int a = frames(out, "a");
        check("3 h VOD: every video frame (" + v + " / " + (segV * LONG_REPEATS) + ")", v == segV * LONG_REPEATS);
        check("3 h VOD: every audio frame (" + a + " / " + (segA * LONG_REPEATS) + ")", a == segA * LONG_REPEATS);
        byte[] head = new byte[64];
        try (RandomAccessFile f = new RandomAccessFile(out.toFile(), "r")) {
            f.readFully(head);
        }
        String second = new String(head, 36, 4, StandardCharsets.ISO_8859_1);
        check("3 h VOD: the index is at the front (" + second + ")", second.equals("moov"));
        seekable("3 h VOD", out, 7200.5);
        List<String> errs = decodeErrors(out);
        check("3 h VOD: decodes cleanly" + (errs.isEmpty() ? "" : " " + errs.subList(0, Math.min(3, errs.size()))), errs.isEmpty());
    }

    /**
     * One 15-minute TS segment (~40 MB) in a 40 MB heap: over the size cap, so
     * it is read as a stream and its samples written as they pass.
     */
    /** A child JVM's output for a failed check (the JVM's own notices left out). */
    static String childLog(int code, String log) {
        if (code == 0) {
            return "";
        }
        String t = log.replaceAll("(?m)^Picked up.*$", "").trim().replaceAll("\\s+", " ");
        return ": " + t.substring(0, Math.min(300, t.length()));
    }

    static void hugeSegment() throws Exception {
        Path seg = work.resolve("huge/one.ts");
        if (!Files.exists(seg)) {
            ff("huge", "-f lavfi -i testsrc2=size=320x180:rate=25 -f lavfi -i sine=frequency=440:sample_rate=48000 -t 900 -c:v libx264 -g 50 -bf 2 -pix_fmt yuv420p -preset ultrafast -b:v 300k -c:a aac -b:a 64k -f mpegts huge/one.ts");
        }
        Files.writeString(work.resolve("huge/index.m3u8"), "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:900\n"
                + "#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:900.0,\none.ts\n#EXT-X-ENDLIST\n");
        Path out = work.resolve("huge.mp4");
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder pb = new ProcessBuilder(java, "-Xmx40m", "-cp", System.getProperty("java.class.path"),
                "HlsHarness", work.toString(), "child", base + "huge/index.m3u8", out.toString())
                .redirectErrorStream(true);
        long t0 = System.nanoTime();
        Process p = pb.start();
        String log = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        long secs = (System.nanoTime() - t0) / 1_000_000_000L;
        check("one " + (Files.size(seg) >> 20) + " MB segment in a 40 MB heap completes (" + secs + " s)"
                + childLog(code, log), code == 0);
        if (code != 0) return;
        for (String t : new String[]{"v", "a"}) {
            int want = frames(seg, t);
            int got = frames(out, t);
            check("huge segment: every " + (t.equals("v") ? "video" : "audio") + " frame (" + got + " / " + want + ")", got == want);
        }
        double dur = duration(out);
        check("huge segment: duration " + fmt(dur) + " ~ 900", Math.abs(dur - 900) < 0.5);
        seekable("huge segment", out, 600.5);
        List<String> errs = decodeErrors(out);
        check("huge segment: decodes cleanly" + (errs.isEmpty() ? "" : " " + errs.subList(0, Math.min(3, errs.size()))), errs.isEmpty());
    }

    /**
     * The MP4 seeks: a read from {@code at} s starts at the keyframe before it
     * (the sync-sample table), not at the start, and decodes from there.
     */
    static void seekable(String label, Path f, double at) throws Exception {
        String s = exec("ffprobe", "-v", "error", "-select_streams", "v", "-read_intervals", at + "%+#1",
                "-show_entries", "packet=pts_time,flags", "-of", "csv=p=0", f.toString()).trim();
        String first = s.isEmpty() ? "" : s.split("\n")[0];
        double pts = first.isEmpty() ? -1 : Double.parseDouble(first.split(",")[0]);
        check(label + ": seeks to " + at + " s, lands on a keyframe at " + fmt(pts) + " (" + first + ")",
                pts > at - 3 && pts <= at + 0.05 && first.contains("K"));
        String errs = exec("ffmpeg", "-v", "error", "-ss", String.valueOf(at), "-i", f.toString(),
                "-t", "1", "-f", "null", "-").trim();
        check(label + ": decodes from the seek point cleanly" + (errs.isEmpty() ? "" : " " + errs), errs.isEmpty());
    }

    /** How often a streamed segment's held samples are written out. */
    static long setStreamFlush(long bytes) throws Exception {
        Field f = Class.forName("com.solarized.firedown.hls.HlsRemuxer").getDeclaredField("streamFlushBytes");
        f.setAccessible(true);
        long before = f.getLong(null);
        f.setLong(null, bytes);
        return before;
    }

    static long setMaxSegment(long bytes) throws Exception {
        Field f = HlsDownloader.class.getDeclaredField("maxSegmentBytes");
        f.setAccessible(true);
        long before = f.getLong(null);
        f.setLong(null, bytes);
        return before;
    }

    static byte[] aes(byte[] key, byte[] iv, byte[] data) throws Exception {
        Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return c.doFinal(data);
    }

    static List<String> segmentLines(String playlist) throws IOException {
        List<String> out = new ArrayList<>();
        for (String l : Files.readAllLines(work.resolve(playlist))) {
            if (!l.startsWith("#") && !l.isBlank()) out.add(l.trim());
        }
        return out;
    }

    static double safeDuration(Path f) {
        try {
            return duration(f);
        } catch (Exception e) {
            return -1;
        }
    }

    static List<String> decodeErrorsOrNull(Path f) {
        try {
            return decodeErrors(f);
        } catch (Exception e) {
            return null;
        }
    }

    /** Adds {@code seconds} to every tfdt of a fragmented MP4 (version-1 tfdt, as ffmpeg writes). */
    static void shiftTfdt(Path f, double seconds) throws IOException {
        byte[] b = Files.readAllBytes(f);
        ByteBuffer bb = ByteBuffer.wrap(b);
        long timescale = 0;
        int mdhd = indexOf(b, "mdhd", 0);
        if (mdhd > 0) {
            int version = b[mdhd + 4] & 0xFF;
            timescale = bb.getInt(mdhd + 4 + 4 + (version == 1 ? 16 : 8)) & 0xFFFFFFFFL;
        }
        if (timescale <= 0) throw new IOException("no mdhd timescale in " + f);
        long add = Math.round(seconds * timescale);
        int n = 0;
        for (int p = indexOf(b, "tfdt", 0); p > 0; p = indexOf(b, "tfdt", p + 4)) {
            if ((b[p + 4] & 0xFF) != 1) throw new IOException("tfdt version 0 in " + f);
            bb.putLong(p + 8, bb.getLong(p + 8) + add);
            n++;
        }
        if (n == 0) throw new IOException("no tfdt in " + f);
        Files.write(f, b);
    }

    static int indexOf(byte[] b, String type, int from) {
        byte[] t = type.getBytes(StandardCharsets.ISO_8859_1);
        outer:
        for (int i = Math.max(from, 4); i + 4 <= b.length; i++) {
            for (int k = 0; k < 4; k++) if (b[i + k] != t[k]) continue outer;
            return i;
        }
        return -1;
    }

    static void mergeFiles() throws Exception {
        setStatic("stallMs", 300);
        drip.add("/mg/a.m4a");
        long dripped = System.nanoTime();
        String gaveUp = null;
        try {
            merge("mg/v_end.mp4", "mg/a.m4a", "mg_drip.mp4");
        } catch (Exception e) {
            gaveUp = e.toString();
        }
        drip.remove("/mg/a.m4a");
        setStatic("stallMs", 120_000);
        dripped = (System.nanoTime() - dripped) / 1_000_000;
        check("a track file that drips is given up (" + dripped + " ms, " + gaveUp + ")", gaveUp != null && dripped < 20_000);
        mergeSameAsFfmpeg("DASH SegmentBase pair (fMP4 + sidx)", "mg/dash-stream0.mp4", "mg/dash-stream1.mp4");
        mergeSameAsFfmpeg("classic MP4 video with its moov at the end", "mg/v_end.mp4", "mg/a.m4a");
        mergeSameAsFfmpeg("WebM VP9 + Opus", "mg/v.webm", "mg/a.webm");
        mergeSameAsFfmpeg("MP4 video + Opus in MP4", "mg/v_end.mp4", "mg/a_opus.mp4");
        double srcV = firstPts(work.resolve("mg/v_live.mp4"), "v");
        double srcA = firstPts(work.resolve("mg/a_live.m4a"), "a");
        check("fixture: the live-cut tracks start 10 h in (" + fmt(srcV) + " / " + fmt(srcA) + ")", srcV > 35999 && srcA > 35999);
        Path live = merge("mg/v_live.mp4", "mg/a_live.m4a", "mg_live.mp4");
        double lv = firstPts(live, "v");
        double la = firstPts(live, "a");
        check("live-cut pair: starts near 0, not 10 h (" + fmt(Math.min(lv, la)) + ")", Math.min(lv, la) < 0.2);
        check("live-cut pair: audio keeps its offset to the video (" + fmt(la - lv) + " vs " + fmt(srcA - srcV) + ")", Math.abs((la - lv) - (srcA - srcV)) < 0.03);
        check("live-cut pair: decodes cleanly", decodeErrors(live).isEmpty());
        dropOnce.add("/mg/dash-stream0.mp4");
        Path dropped = merge("mg/dash-stream0.mp4", "mg/dash-stream1.mp4", "mg_drop.mp4");
        check("merge: a connection dropped mid-file resumes, nothing lost (" + frames(dropped, "v") + ")", frames(dropped, "v") == 200 && dropOnce.isEmpty());
        rangeOnly.add("/mg/v_end.mp4");
        Path ro = merge("mg/v_end.mp4", "mg/a.m4a", "mg_rangeonly.mp4");
        rangeOnly.clear();
        check("merge: a server that refuses a plain GET is asked with Range: bytes=0- (" + frames(ro, "v") + ")", frames(ro, "v") == 200);
        cutClean.add("/mg/dash-stream0.mp4");
        try {
            merge("mg/dash-stream0.mp4", "mg/dash-stream1.mp4", "mg_cut.mp4");
            bad("merge: a track file closed cleanly mid-file must not finish as complete");
        } catch (HlsUnsupportedException e) {
            bad("merge: a cut file after samples were written is an error, not a fallback: " + e.getMessage());
        } catch (IOException e) {
            ok("merge: a track file closed cleanly mid-file is an error (" + e.getMessage() + ")");
        }
        cutClean.clear();
        ignoreRange = true;
        Path noRange = merge("mg/v_end.mp4", "mg/a.m4a", "mg_norange.mp4");
        ignoreRange = false;
        check("merge: a server that ignores Range still merges (" + frames(noRange, "v") + ")", frames(noRange, "v") == 200 && decodeErrors(noRange).isEmpty());
        TrackMerger mStopper = merger();
        File stoppedMerge = work.resolve("mg_stopped.mp4").toFile();
        TrackMerger.Result mr = mStopper.merge(base + "mg/dash-stream0.mp4", base + "mg/dash-stream1.mp4", stoppedMerge,
                (bytes, total) -> {
                    if (bytes > total / 2) mStopper.stop();
                });
        double msd = duration(stoppedMerge.toPath());
        check("merge: stopped halfway, the partial file plays (" + fmt(msd) + " s)", mr.stopped && msd > 2 && msd < 7 && decodeErrors(stoppedMerge.toPath()).isEmpty());
        stall.add("/mg/dash-stream1.mp4");
        TrackMerger staller = merger();
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException ignored) {
            }
            staller.stop();
        });
        t.start();
        long mt0 = System.nanoTime();
        TrackMerger.Result st = null;
        try {
            st = staller.merge(base + "mg/dash-stream0.mp4", base + "mg/dash-stream1.mp4", work.resolve("mg_stall.mp4").toFile(), null);
        } catch (HlsUnsupportedException | IOException e) {
            System.out.println("     stalled merge threw " + e);
        }
        t.join();
        stall.clear();
        long mms = (System.nanoTime() - mt0) / 1_000_000;
        check("merge: a stop during a stalled read returns at once, stopped (" + mms + " ms)", st != null && st.stopped && mms < 4000);
        mergeUnsupported("an HLS playlist is not a track file", "basic/index.m3u8", "mg/a.m4a");
        // Track files in every container a page serves (no FFmpeg merge).
        String tone = "-f lavfi -i sine=frequency=440:sample_rate=44100 -t 6";
        ff("mg", tone + " -c:a libmp3lame mg/a.mp3");
        ff("mg", tone + " -c:a aac -b:a 96k -f adts mg/a.aac");
        ff("mg", "-f lavfi -i sine=frequency=440:sample_rate=48000 -t 6 -c:a libopus mg/a.opus");
        ff("mg", tone + " -c:a aac -b:a 96k -muxdelay 0 -muxpreload 0 -f mpegts mg/a_ts.ts");
        ff("mg", "-f lavfi -i testsrc2=size=320x240:rate=25 -t 8 -c:v libx264 -g 25 -bf 2 -pix_fmt yuv420p -preset ultrafast -f flv mg/v.flv");
        mergeSameAsFfmpeg("MP4 video + MP3 audio file", "mg/v_end.mp4", "mg/a.mp3");
        mergeSameAsFfmpeg("MP4 video + ADTS AAC file", "mg/v_end.mp4", "mg/a.aac");
        mergeSameAsFfmpeg("MP4 video + Ogg Opus file", "mg/v_end.mp4", "mg/a.opus");
        mergeSameAsFfmpeg("MP4 video + MPEG-TS audio file", "mg/v_end.mp4", "mg/a_ts.ts");
        mergeSameAsFfmpeg("FLV video + MP4 audio", "mg/v.flv", "mg/a.m4a", true);
    }

    static TrackMerger merger() {
        OkHttpClient c = new OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).callTimeout(60, TimeUnit.SECONDS).build();
        return new TrackMerger(c, new HashMap<>(Map.of("User-Agent", "harness")));
    }

    static Path merge(String v, String a, String name) throws Exception {
        Path out = work.resolve(name);
        merger().merge(base + v, base + a, out.toFile(), null);
        return out;
    }

    /** Our merge against ffmpeg's own copy-merge of the same two files. */
    static void mergeSameAsFfmpeg(String label, String v, String a) throws Exception {
        mergeSameAsFfmpeg(label, v, a, false);
    }

    /**
     * {@code offsetFromSources}: the A/V start offset is checked against the
     * two source files' own first times, not FFmpeg's output (an FLV's
     * composition delay, which FFmpeg's MP4 writer hides behind an edit list).
     */
    static void mergeSameAsFfmpeg(String label, String v, String a, boolean offsetFromSources) throws Exception {
        String name = "mg_" + v.replaceAll("[^A-Za-z0-9]", "_") + ".mp4";
        Path out = merge(v, a, name);
        Path ref = work.resolve("ref_" + name);
        exec("ffmpeg", "-v", "error", "-y", "-i", v, "-i", a, "-map", "0:v", "-map", "1:a", "-c", "copy", ref.toString());
        int fv = frames(out, "v");
        int rv = frames(ref, "v");
        int fa = frames(out, "a");
        int ra = frames(ref, "a");
        check(label + ": video frames " + fv + " = ffmpeg " + rv, fv == rv);
        check(label + ": audio frames " + fa + " = ffmpeg " + ra, fa == ra);
        double d = duration(out);
        double rd = duration(ref);
        check(label + ": duration " + fmt(d) + " vs ffmpeg " + fmt(rd), Math.abs(d - rd) < 0.1);
        double off = firstPts(out, "a") - firstPts(out, "v");
        double roff = offsetFromSources
                ? firstPts(work.resolve(a), "a") - firstPts(work.resolve(v), "v")
                : firstPts(ref, "a") - firstPts(ref, "v");
        check(label + ": A/V start offset " + fmt(off) + " vs " + (offsetFromSources ? "the sources " : "ffmpeg ") + fmt(roff),
                Math.abs(off - roff) < 0.03);
        List<String> errs = decodeErrors(out);
        check(label + ": decodes cleanly" + (errs.isEmpty() ? "" : " " + errs.subList(0, Math.min(3, errs.size()))), errs.isEmpty());
        seekable(label, out, 4.3);
        byte[] ob = Files.readAllBytes(out);
        byte[] rb = Files.readAllBytes(ref);
        int ourDops = indexOf(ob, "dOps", 0);
        int refDops = indexOf(rb, "dOps", 0);
        if (refDops > 0) {
            String ours = ourDops > 0 ? HexFormat.of().formatHex(ob, ourDops + 4, ourDops + 15) : "none";
            String theirs = HexFormat.of().formatHex(rb, refDops + 4, refDops + 15);
            check(label + ": dOps (version, channels, pre-skip, rate, gain, family) " + ours + " = ffmpeg " + theirs, ours.equals(theirs));
        }
    }

    static void mergeUnsupported(String label, String v, String a) throws Exception {
        File out = work.resolve("mg_unsup.mp4").toFile();
        try {
            merger().merge(base + v, base + a, out, null);
            bad(label + ": should hand over to FFmpeg");
        } catch (HlsUnsupportedException e) {
            ok(label + " (" + e.getMessage() + ")");
            check(label + ": nothing left on disk", !out.exists());
        }
    }

    // ---- a video playlist and an audio playlist -----------------------------

    /** One programme as a video-only and an audio-only playlist, on one clock; the sound may start early. */
    static void rendition(String dir, String video, String audio, int seconds, double at, double early, boolean fmp4) throws Exception {
        String type = fmp4 ? " -hls_segment_type fmp4 -hls_fmp4_init_filename %1$sinit.mp4" : " -muxdelay 0 -muxpreload 0";
        String ext = fmp4 ? "m4s" : "ts";
        ff(dir, "-f lavfi -i " + video + " -t " + seconds + " -c:v libx264 -g 25 -bf 2 -pix_fmt yuv420p -preset ultrafast -output_ts_offset " + at
                + " -f hls -hls_time 3 -hls_playlist_type vod" + String.format(type, "v") + " -hls_segment_filename " + dir + "/v%d." + ext + " " + dir + "/v.m3u8");
        ff(dir, "-f lavfi -i " + audio + " -t " + (seconds + early) + " -c:a aac -b:a 96k -output_ts_offset " + (at - early)
                + " -f hls -hls_time 2 -hls_playlist_type vod" + String.format(type, "a") + " -hls_segment_filename " + dir + "/a%d." + ext + " " + dir + "/a.m3u8");
    }

    /** The parts' v.m3u8 or a.m3u8 one after the other, EXT-X-MAP included; a null part is one gap segment. */
    static void spliceRendition(String out, String which, String... parts) throws IOException {
        StringBuilder sb = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:4\n#EXT-X-PLAYLIST-TYPE:VOD\n");
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append("#EXT-X-DISCONTINUITY\n");
            if (parts[i] == null) {
                sb.append("#EXT-X-GAP\n#EXTINF:4.0,\nmissing.ts\n");
                continue;
            }
            for (String line : Files.readAllLines(work.resolve(parts[i] + "/" + which + ".m3u8"))) {
                if (line.startsWith("#EXT-X-MAP:URI=\"")) sb.append("#EXT-X-MAP:URI=\"../").append(parts[i]).append('/').append(line.substring(16)).append('\n');
                else if (line.startsWith("#EXTINF")) sb.append(line).append('\n');
                else if (!line.startsWith("#") && !line.isBlank()) sb.append("../").append(parts[i]).append('/').append(line).append('\n');
            }
        }
        sb.append("#EXT-X-ENDLIST\n");
        Files.createDirectories(work.resolve(out).getParent());
        Files.writeString(work.resolve(out), sb.toString());
    }

    static Path pair(String v, String a, String name) throws Exception {
        Path out = work.resolve(name);
        HlsDownloader d = downloader();
        d.downloadPair(d.load(base + v), d.load(base + a), out.toFile(), null);
        return out;
    }

    static void pairRefused(String label, String v, String a, String why) throws Exception {
        Path out = work.resolve("refused.mp4");
        try {
            pair(v, a, "refused.mp4");
            bad(label + ": expected HlsUnsupportedException");
        } catch (HlsUnsupportedException e) {
            check(label + ": " + e.getMessage(), e.getMessage().contains(why));
        }
        check(label + ": nothing left on disk", !Files.exists(out));
    }

    /** How much later the audio frame at one index is presented than the video frame at another. */
    static double offset(List<Double> v, int vi, List<Double> a, int ai) {
        return a.get(ai) - v.get(vi);
    }

    static void pairs() throws Exception {
        String red = "testsrc2=size=320x240:rate=25";
        String blue = "testsrc=size=320x240:rate=25";
        rendition("pA", red, "sine=frequency=440:sample_rate=44100", 6, 10, 0, false);
        rendition("pAd", blue, "sine=frequency=880:sample_rate=44100", 6, 5000, 0.2, false);
        rendition("pAd48", blue, "sine=frequency=880:sample_rate=48000", 6, 700, 0, false);
        rendition("pC", red, "sine=frequency=660:sample_rate=44100", 6, 2, 0, false);
        rendition("pF", red, "sine=frequency=440:sample_rate=44100", 9, 10, 0, true);
        rendition("pLate", red, "sine=frequency=440:sample_rate=44100", 6, 400, 0, false);
        // 1 s video segments beside 6 s audio ones: stopped, the lanes are up to a segment apart.
        ff("pS", "-f lavfi -i " + red + " -t 24 -c:v libx264 -g 25 -bf 2 -pix_fmt yuv420p -preset ultrafast -muxdelay 0 -muxpreload 0"
                + " -f hls -hls_time 1 -hls_playlist_type vod -hls_segment_filename pS/v%d.ts pS/v.m3u8");
        ff("pS", "-f lavfi -i sine=frequency=440:sample_rate=44100 -t 24 -c:a aac -b:a 96k -muxdelay 0 -muxpreload 0"
                + " -f hls -hls_time 6 -hls_playlist_type vod -hls_segment_filename pS/a%d.ts pS/a.m3u8");

        section("HLS pair");
        Path one = pair("pA/v.m3u8", "pA/a.m3u8", "pair-one.mp4");
        int nA = frames(work.resolve("pA/a.m3u8"), "a");
        List<Double> v = sorted(one, "v");
        List<Double> a = sorted(one, "a");
        check("TS pair: every frame kept (" + v.size() + ", " + a.size() + " / " + nA + ")", v.size() == 150 && a.size() == nA);
        check("TS pair: one clock (" + fmt(offset(v, 0, a, 0)) + ")", Math.abs(offset(v, 0, a, 0)) < 0.03);
        check("TS pair: decodes cleanly", decodeErrors(one).isEmpty());

        for (double stopAt : new double[]{7.5, 10.2, 15.0}) {
            Path cut = work.resolve("pair-stopped.mp4");
            HlsDownloader sd = downloader();
            HlsDownloader.Result sr = sd.downloadPair(sd.load(base + "pS/v.m3u8"), sd.load(base + "pS/a.m3u8"), cut.toFile(),
                    (doneUs, totalUs, bytes) -> {
                        if (doneUs >= (long) (stopAt * 1_000_000)) sd.stop();
                    });
            List<Double> sv = sorted(cut, "v");
            List<Double> sa = sorted(cut, "a");
            double ve = sv.get(sv.size() - 1);
            double ae = sa.get(sa.size() - 1);
            check("pair stopped near " + stopAt + " s: both tracks end together (video " + fmt(ve) + ", audio " + fmt(ae) + ")",
                    sr.stopped && ve > 3 && Math.abs(ve - ae) < 0.1);
            check("pair stopped near " + stopAt + " s: decodes cleanly", decodeErrors(cut).isEmpty());
        }

        Path frag = pair("pF/v.m3u8", "pF/a.m3u8", "pair-fmp4.mp4");
        v = sorted(frag, "v");
        a = sorted(frag, "a");
        check("fMP4 pair: every frame kept (" + v.size() + ", " + a.size() + ")", v.size() == 225 && a.size() == frames(work.resolve("pF/a.m3u8"), "a"));
        check("fMP4 pair: one clock (" + fmt(offset(v, 0, a, 0)) + ")", Math.abs(offset(v, 0, a, 0)) < 0.03);
        check("fMP4 pair: decodes cleanly", decodeErrors(frag).isEmpty());

        spliceRendition("pAds/v.m3u8", "v", "pA", "pAd", "pC");
        spliceRendition("pAds/a.m3u8", "a", "pA", "pAd", "pC");
        Path ads = pair("pAds/v.m3u8", "pAds/a.m3u8", "pair-ads.mp4");
        int nAd = frames(work.resolve("pAd/a.m3u8"), "a");
        int nC = frames(work.resolve("pC/a.m3u8"), "a");
        v = sorted(ads, "v");
        a = sorted(ads, "a");
        check("pair with an ad: every frame kept (" + v.size() + ", " + a.size() + " / " + (nA + nAd + nC) + ")", v.size() == 450 && a.size() == nA + nAd + nC);
        check("pair with an ad: in the ad the sound leads by 0.2 s (" + fmt(offset(v, 150, a, nA)) + ")", Math.abs(offset(v, 150, a, nA) + 0.2) < 0.03);
        check("pair with an ad: after it the two are together (" + fmt(offset(v, 300, a, nA + nAd)) + ")", Math.abs(offset(v, 300, a, nA + nAd)) < 0.03);
        check("pair with an ad: the ad's sound does not run into the programme's (" + fmt(a.get(nA) - a.get(nA - 1)) + ")", a.get(nA) - a.get(nA - 1) > 0.02);
        check("pair with an ad: decodes cleanly", decodeErrors(ads).isEmpty());

        spliceRendition("pAds48/v.m3u8", "v", "pA", "pAd48", "pC");
        spliceRendition("pAds48/a.m3u8", "a", "pA", "pAd48", "pC");
        Path mute = pair("pAds48/v.m3u8", "pAds48/a.m3u8", "pair-ads48.mp4");
        v = sorted(mute, "v");
        a = sorted(mute, "a");
        check("an ad at another sample rate is silent (" + a.size() + " / " + (nA + nC) + ")", v.size() == 450 && a.size() == nA + nC);
        check("after a silent ad the two are together (" + fmt(offset(v, 300, a, nA)) + ")", Math.abs(offset(v, 300, a, nA)) < 0.03);

        spliceRendition("pGap/a.m3u8", "a", "pA", null, "pC");
        Path gap = pair("pAds/v.m3u8", "pGap/a.m3u8", "pair-gap.mp4");
        v = sorted(gap, "v");
        a = sorted(gap, "a");
        check("a sequence the audio has no segment of: the picture goes on (" + v.size() + ", " + a.size() + ")", v.size() == 450 && a.size() == nA + nC);
        check("a sequence the audio has no segment of: together after it (" + fmt(offset(v, 300, a, nA)) + ")", Math.abs(offset(v, 300, a, nA)) < 0.03);

        spliceRendition("pTwo/a.m3u8", "a", "pA", "pC");
        // Pairs that do not splice alike are paired by time, not refused.
        // The realistic case: one timeline, one rendition without the tag.
        spliceRendition("pTwoV/v.m3u8", "v", "pA", "pC");
        Files.writeString(work.resolve("pTwo/untagged.m3u8"),
                Files.readString(work.resolve("pTwo/a.m3u8")).replace("#EXT-X-DISCONTINUITY\n", ""));
        Path tag = pair("pTwoV/v.m3u8", "pTwo/untagged.m3u8", "pair-untagged.mp4");
        v = sorted(tag, "v");
        a = sorted(tag, "a");
        check("pair, audio without the tag: every frame kept (" + v.size() + ", " + a.size() + " / " + (nA + nC) + ")",
                v.size() == 300 && a.size() == nA + nC);
        check("pair, audio without the tag: together at the start (" + fmt(offset(v, 0, a, 0)) + ")", Math.abs(offset(v, 0, a, 0)) < 0.03);
        check("pair, audio without the tag: together after the splice (" + fmt(offset(v, 150, a, nA)) + ")",
                Math.abs(offset(v, 150, a, nA)) < 0.05);
        check("pair, audio without the tag: decodes cleanly", decodeErrors(tag).isEmpty());

        // Both with a 4 s hole (EXT-X-GAP) before the programme, the audio again
        // untagged: only the playlists' time says the programme starts at 10 s.
        spliceRendition("pHoleV/v.m3u8", "v", "pA", null, "pC");
        spliceRendition("pHoleA/a.m3u8", "a", "pA", null, "pC");
        Files.writeString(work.resolve("pHoleA/untagged.m3u8"),
                Files.readString(work.resolve("pHoleA/a.m3u8")).replace("#EXT-X-DISCONTINUITY\n", ""));
        Path hole = pair("pHoleV/v.m3u8", "pHoleA/untagged.m3u8", "pair-hole.mp4");
        v = sorted(hole, "v");
        a = sorted(hole, "a");
        check("pair by time across a hole: the programme where the playlists put it (video " + fmt(v.get(150))
                        + ", audio " + fmt(a.get(nA)) + ")",
                v.size() == 300 && a.size() == nA + nC && Math.abs(v.get(150) - 10.0) < 0.1 && Math.abs(a.get(nA) - 10.0) < 0.1);

        // Six parts; the audio declares only every second splice. Each AAC part
        // runs a little past its EXTINF: the overhang must not add up.
        spliceRendition("pSixV/v.m3u8", "v", "pA", "pA", "pA", "pA", "pA", "pA");
        spliceRendition("pSixA/a.m3u8", "a", "pA", "pA", "pA", "pA", "pA", "pA");
        String six = Files.readString(work.resolve("pSixA/a.m3u8"));
        // FFmpeg's audio playlist counts the priming frame in its EXTINFs (6.037 s
        // for a 6 s part); the shape here is the one players see from packagers:
        // EXTINFs summing to the part's 6 s, its frames running 37 ms past them.
        six = scaleParts(six, 6.0);
        StringBuilder half = new StringBuilder();
        int tags = 0;
        for (String line : six.split("\n", -1)) {
            if (line.equals("#EXT-X-DISCONTINUITY") && (tags++ % 2 == 0)) continue;
            half.append(line).append('\n');
        }
        Files.writeString(work.resolve("pSixA/half.m3u8"), half.toString().replaceAll("\n+$", "\n"));
        Path drift = pair("pSixV/v.m3u8", "pSixA/half.m3u8", "pair-six.mp4");
        v = sorted(drift, "v");
        a = sorted(drift, "a");
        double lastPartV = v.get(5 * 150);
        double lastPartA = a.get(0);
        for (double t : a) {
            if (Math.abs(t - lastPartV) < Math.abs(lastPartA - lastPartV)) lastPartA = t;
        }
        double aEnd = a.get(a.size() - 1);
        double vEnd = v.get(v.size() - 1);
        check("pair by time, sound parts longer than their EXTINF: no drift over five splices (sound ends "
                        + fmt(aEnd - vEnd) + " s after the picture, nearest frame to the last part " + fmt(lastPartA - lastPartV) + ")",
                v.size() == 900 && Math.abs(aEnd - vEnd) < 0.06 && Math.abs(lastPartA - lastPartV) < 0.03);
        check("pair by time, sound parts longer than their EXTINF: decodes cleanly", decodeErrors(drift).isEmpty());
        // Whole frames at every join: played back to back (as a player that
        // follows the decoded sound does), the sound stays where its times say.
        double frame = a.get(1) - a.get(0);
        double worstStep = 0;
        for (int i = 1; i < a.size(); i++) {
            worstStep = Math.max(worstStep, Math.abs(a.get(i) - a.get(i - 1) - frame));
        }
        double backToBack = a.get(0) + (a.size() - 1) * frame;
        check("pair by time, sound parts longer than their EXTINF: every step a whole frame (worst "
                        + fmt(worstStep) + " s off; played back to back the last frame lands " + fmt(backToBack - aEnd) + " s off)",
                worstStep < 0.001 && Math.abs(backToBack - aEnd) < 0.002);

        Path other = pair("pAds/v.m3u8", "pTwo/a.m3u8", "pair-other-splices.mp4");
        v = sorted(other, "v");
        a = sorted(other, "a");
        check("pair, the audio without the video's ad: every frame kept, each where its playlist puts it ("
                        + v.size() + ", " + a.size() + "; programme sound at " + fmt(a.get(nA)) + ")",
                v.size() == 450 && a.size() == nA + nC && Math.abs(a.get(nA) - 6.0) < 0.1);
        check("pair, the audio without the video's ad: decodes cleanly", decodeErrors(other).isEmpty());

        Path clocks = pair("pA/v.m3u8", "pLate/a.m3u8", "pair-two-clocks.mp4");
        v = sorted(clocks, "v");
        a = sorted(clocks, "a");
        check("pair on two clocks: each starts at zero (video " + fmt(v.get(0)) + ", audio " + fmt(a.get(0)) + ")",
                v.size() == 150 && Math.abs(v.get(0)) < 0.03 && Math.abs(a.get(0)) < 0.03);

        if (!Files.exists(work.resolve("audio/long.m3u8"))) { // this section run alone
            ff("audio", "-f lavfi -i sine=frequency=440:sample_rate=44100 -t 40 -c:a aac -b:a 96k -f hls -hls_time 4 -hls_playlist_type vod -hls_segment_filename audio/l%d.ts audio/long.m3u8");
        }
        Path lengths = pair("basic/index.m3u8", "audio/long.m3u8", "pair-lengths.mp4");
        v = sorted(lengths, "v");
        a = sorted(lengths, "a");
        check("pair of other lengths: both whole (video to " + fmt(v.get(v.size() - 1)) + ", audio to "
                + fmt(a.get(a.size() - 1)) + ")", v.size() == 300 && a.get(a.size() - 1) > 39 && Math.abs(a.get(0)) < 0.03);
        pairRefused("no audio in the audio playlist", "pA/v.m3u8", "pA/v.m3u8", "no audio");
    }

    /** Each part (between discontinuities) gets EXTINFs summing to {@code seconds}, its first one taking the difference. */
    static String scaleParts(String playlist, double seconds) {
        List<String> lines = new ArrayList<>(Arrays.asList(playlist.split("\n", -1)));
        List<Integer> part = new ArrayList<>();
        for (int i = 0; i <= lines.size(); i++) {
            boolean boundary = i == lines.size() || lines.get(i).equals("#EXT-X-DISCONTINUITY");
            if (!boundary && lines.get(i).startsWith("#EXTINF:")) {
                part.add(i);
            }
            if (boundary && !part.isEmpty()) {
                double sum = 0;
                for (int j : part) sum += Double.parseDouble(lines.get(j).substring(8).replace(",", ""));
                int first = part.get(0);
                double v = Double.parseDouble(lines.get(first).substring(8).replace(",", "")) - (sum - seconds);
                lines.set(first, String.format(Locale.ROOT, "#EXTINF:%.6f,", v));
                part.clear();
            }
        }
        return String.join("\n", lines);
    }

    static List<Double> sorted(Path f, String t) throws Exception {
        List<Double> l = new ArrayList<>(ptsList(f, t));
        Collections.sort(l);
        return l;
    }

    // ---- read-ahead -----------------------------------------------------------

    /** n fetches at once; 0 for the app's own number. */
    static void parallel(int n) throws Exception {
        Field par = HlsDownloader.class.getDeclaredField("fetches");
        par.setAccessible(true);
        if (appFetches == 0) {
            appFetches = par.getInt(null);
        }
        par.setInt(null, n > 0 ? n : appFetches);
    }

    /** What the app sets, read before the first change. */
    private static int appFetches;

    /** A static long the engine keeps mutable for this harness. */
    static void tune(String cls, String field, long value) throws Exception {
        Field f = Class.forName("com.solarized.firedown.hls." + cls).getDeclaredField(field);
        f.setAccessible(true);
        f.setLong(null, value);
    }

    /** The most in flight at any arrival from index {@code from} of {@link #asked} on. */
    static int mostAsked(int from) {
        int most = 0;
        List<String> l = new ArrayList<>(asked);
        for (String a : l.subList(Math.min(from, l.size()), l.size())) {
            most = Math.max(most, Integer.parseInt(a.substring(a.lastIndexOf(' ') + 1)));
        }
        return most;
    }

    static void slowly(Path name, String playlist, long ms) throws Exception {
        asked.clear();
        mostInFlight.set(0);
        slowMs = ms;
        try {
            HlsDownloader d = downloader();
            d.download(d.load(base + playlist), name.toFile(), null);
        } finally {
            slowMs = 0;
        }
    }

    static String digest(Path f) throws Exception {
        return exec("ffmpeg", "-loglevel", "error", "-i", f.toString(), "-map", "0", "-c", "copy", "-f", "streamhash", "-hash", "md5", "-");
    }

    static void readAhead() throws Exception {
        ff("many", "-f lavfi -i testsrc2=size=320x240:rate=25 -f lavfi -i sine=frequency=440:sample_rate=44100 -t 24 -c:v libx264 -g 25 -bf 2 -pix_fmt yuv420p -preset ultrafast -c:a aac -b:a 96k -f hls -hls_time 1 -hls_playlist_type vod -hls_segment_filename many/m%d.ts many/index.m3u8");
        parallel(1);
        Path one = download("many/index.m3u8", "ahead-1.mp4");
        parallel(3);
        Path three = work.resolve("ahead-3.mp4");
        slowly(three, "many/index.m3u8", 60);
        check("three at once make the same file (" + frames(three, "v") + ", " + frames(three, "a") + ")",
                frames(three, "v") == 600 && digest(one).equals(digest(three)));
        check("three segments at a time, no more (" + mostInFlight.get() + ")", mostInFlight.get() == 3);
        check("nothing beside the first segment (" + asked.subList(0, 3) + ")", asked.get(1).equals("/many/m0.ts 1"));
        // A server that is busy: three at once instead of six for a while.
        parallel(0);
        busy429Once.add("/many/m2.ts");
        Path busy = work.resolve("ahead-busy.mp4");
        slowly(busy, "many/index.m3u8", 20);
        int late = mostAsked(asked.size() - 8);
        check("a server that is busy (429) is asked for half as many (" + late + ")",
                frames(busy, "v") == 600 && late <= 3);
        gatesOpen();
        ignoreRange = true;
        slowly(work.resolve("ahead-whole.mp4"), "range/index.m3u8", 20);
        ignoreRange = false;
        int whole = 0;
        for (String l : new ArrayList<>(asked)) if (l.startsWith("/range/index.ts")) whole++;
        check("a server that ignores Range sends the whole file once (" + whole + ")", whole == 1);
        HlsDownloader tagged = downloader();
        tagged.setTags(Map.of("title", "Ein T\u00eftel", "artist", "Somebody"));
        Path named = work.resolve("tagged.mp4");
        tagged.download(tagged.load(base + "many/index.m3u8"), named.toFile(), null);
        String tags = exec("ffprobe", "-v", "error", "-show_entries", "format_tags=title,artist", "-of", "csv=p=0", named.toString()).trim();
        check("title and author are in the file (" + tags + ")", tags.contains("Ein T\u00eftel") && tags.contains("Somebody"));
        // An error waits for its turn: what comes before it is in the file.
        patience(300);
        dropAlways.add("/many/m10.ts");
        HlsDownloader d = downloader();
        Path part = work.resolve("ahead-error.mp4");
        try {
            d.download(d.load(base + "many/index.m3u8"), part.toFile(), null);
            bad("a dead segment must fail the download");
        } catch (IOException e) {
            check("an error ahead waits for its turn: ten seconds are kept (" + frames(part, "v") + ")",
                    d.indexWritten() && frames(part, "v") >= 249 && frames(part, "v") <= 250);
        }
        dropAlways.clear();
        patience(1000);
        Field held = HlsDownloader.class.getDeclaredField("AHEAD_BYTES");
        held.setAccessible(true);
        check("nothing is still counted as held (" + held.get(null) + ")", ((AtomicLong) held.get(null)).get() == 0);
    }

    // ---- fetch policy ---------------------------------------------------------

    /** Answer 429 to a request that arrives while more than this many are in flight; 0 = off. */
    static volatile int busyAbove;
    /** One path answered {@link #holdMs} late. */
    static volatile String holdPath;
    static volatile long holdMs;
    /** The Retry-After sent with a busy429Once answer, seconds; 0 = none. */
    static volatile int retryAfterSec;
    /** Each request's path and arrival (nanoTime), while the slow server runs. */
    static final List<Object[]> askedAt = Collections.synchronizedList(new ArrayList<>());
    static final AtomicInteger busyAnswered = new AtomicInteger();
    /** A shared link of this many bytes per second for every answer; 0 = off. */
    static volatile long capBytesPerSec;
    private static long linkFreeNs;

    /** Holds an answer of {@code len} bytes for its share of the capped link. */
    static void paceLink(long len) throws InterruptedException {
        long cap = capBytesPerSec;
        if (cap <= 0 || len <= 0) {
            return;
        }
        long done;
        synchronized (HlsHarness.class) {
            long now = System.nanoTime();
            long start = Math.max(now, linkFreeNs);
            done = start + len * 1_000_000_000L / cap;
            linkFreeNs = done;
        }
        long left = done - System.nanoTime();
        if (left > 0) {
            Thread.sleep(left / 1_000_000, (int) (left % 1_000_000));
        }
    }

    /** Forgets every server's refusals. */
    static void gatesOpen() throws Exception {
        Field f = Class.forName("com.solarized.firedown.hls.HostGate").getDeclaredField("HOSTS");
        f.setAccessible(true);
        ((Map<?, ?>) f.get(null)).clear();
    }

    static HlsDownloader.Result timed(String playlist, Path out) throws Exception {
        asked.clear();
        mostInFlight.set(0);
        HlsDownloader d = downloader();
        return d.download(d.load(base + playlist), out.toFile(), null);
    }

    static void fetchPolicy() throws Exception {
        ff("tiny", "-f lavfi -i testsrc2=size=160x120:rate=25 -f lavfi -i sine=frequency=440:sample_rate=44100 -t 60"
                + " -c:v libx264 -g 12 -bf 0 -pix_fmt yuv420p -preset ultrafast -c:a aac -b:a 64k"
                + " -f hls -hls_time 0.5 -hls_playlist_type vod -hls_segment_filename tiny/t%d.ts tiny/index.m3u8");
        int segs = 0;
        for (String l : Files.readAllLines(work.resolve("tiny/index.m3u8"))) if (l.endsWith(".ts")) segs++;
        gate();
        if (fail > 0) {
            // A gate that never opens would hang the downloads below.
            return;
        }
        try {
            // A slow round trip, small segments: six at once, faster than three.
            slowMs = 80;
            parallel(3);
            long t0 = System.nanoTime();
            Path three = work.resolve("fetch-three.mp4");
            timed("tiny/index.m3u8", three);
            long threeMs = (System.nanoTime() - t0) / 1_000_000;
            parallel(0);
            t0 = System.nanoTime();
            Path six = work.resolve("fetch-six.mp4");
            timed("tiny/index.m3u8", six);
            long sixMs = (System.nanoTime() - t0) / 1_000_000;
            check("small segments (" + segs + "): six at once (" + mostInFlight.get() + "), faster than three ("
                    + sixMs + " ms against " + threeMs + ")", mostInFlight.get() == 6 && sixMs * 10 < threeMs * 8);
            check("small segments: the same file (" + frames(six, "v") + " frames)", digest(six).equals(digest(three)));
            // A segment that is slow to come lets the next ones pile up behind it.
            int ahead = piledUp();
            check("read ahead: eight segments (" + ahead + ")", ahead == 8);
            tune("HostGate", "raiseMs", 100);
            busy429Once.add("/tiny/t30.ts");
            timed("tiny/index.m3u8", work.resolve("fetch-raised.mp4"));
            tune("HostGate", "raiseMs", 30_000);
            int after = mostAsked(asked.size() - 40);
            check("without another refusal more are asked for again (" + after + ")", after > 3);
            gatesOpen();
            // A 429 with Retry-After: 2 tells the whole download to wait.
            slowMs = 20;
            retryAfterSec = 2;
            busy429Once.add("/tiny/t30.ts");
            askedAt.clear();
            Path paused = work.resolve("fetch-retry-after.mp4");
            long began = System.nanoTime();
            timed("tiny/index.m3u8", paused);
            long tookMs = (System.nanoTime() - began) / 1_000_000;
            retryAfterSec = 0;
            long refusedAt = -1;
            int during = 0;
            List<Object[]> seen = new ArrayList<>(askedAt);
            for (Object[] e : seen) {
                if (refusedAt < 0 && "/tiny/t30.ts".equals(e[0])) {
                    refusedAt = (long) e[1];
                }
            }
            for (Object[] e : seen) {
                long at = (long) e[1];
                // Arrivals well inside the pause (the 20 ms answer delay aside).
                if (refusedAt > 0 && at > refusedAt + 100_000_000L && at < refusedAt + 1_900_000_000L) {
                    during++;
                }
            }
            // A second download started during the pause waits for it too,
            // its playlist included.
            retryAfterSec = 2;
            busy429Once.add("/tiny/t40.ts");
            askedAt.clear();
            long[] secondFirst = {-1};
            Thread watcher = new Thread(() -> {
                try {
                    long deadline = System.nanoTime() + 30_000_000_000L;
                    while (System.nanoTime() < deadline) {
                        long refused = -1;
                        for (Object[] e : new ArrayList<>(askedAt)) {
                            if ("/tiny/t40.ts".equals(e[0])) {
                                refused = (long) e[1];
                                break;
                            }
                        }
                        if (refused > 0) {
                            Thread.sleep(300);
                            long startAt = System.nanoTime();
                            HlsDownloader second = downloader();
                            second.load(base + "tiny/index.m3u8");
                            secondFirst[0] = (startAt - refused) / 1_000_000;
                            for (Object[] e : new ArrayList<>(askedAt)) {
                                if ("/tiny/index.m3u8".equals(e[0])) {
                                    secondFirst[0] = ((long) e[1] - refused) / 1_000_000;
                                }
                            }
                            return;
                        }
                        Thread.sleep(20);
                    }
                } catch (Exception e) {
                    bad("second download in the pause: " + e);
                }
            });
            watcher.start();
            timed("tiny/index.m3u8", work.resolve("fetch-retry-after-2.mp4"));
            watcher.join();
            retryAfterSec = 0;
            check("429 with Retry-After 2: another download's playlist waits for the pause (asked "
                    + secondFirst[0] + " ms after the 429)", secondFirst[0] >= 1_900);
            check("429 with Retry-After 2: nothing asked of the host for 2 s (" + during + " asked, took " + tookMs
                    + " ms)", refusedAt > 0 && during == 0 && frames(paused, "v") == 1500);
            // A live recording: the playlist reloads (made in turn, by the
            // download thread) wait out the pause too.
            if (!Files.exists(work.resolve("lv/s1.ts"))) {
                // HLS_ONLY=fetch: the live fixture of the full run.
                ff("lv", "-f lavfi -i testsrc2=size=320x240:rate=25 -f lavfi -i sine=frequency=440:sample_rate=44100"
                        + " -t 20 -c:v libx264 -g 25 -keyint_min 25 -sc_threshold 0 -bf 2 -pix_fmt yuv420p -preset ultrafast -c:a aac -b:a 96k"
                        + " -f hls -hls_time 1 -hls_playlist_type vod -hls_segment_filename lv/s%d.ts lv/index.m3u8");
            }
            LiveSim ls = new LiveSim("pause").add("lv", 20);
            // Slow answers keep several segments in flight: the refused one is
            // not the one the writer waits for, so it goes on and reloads.
            slowMs = 300;
            retryAfterSec = 2;
            busy429Once.add("/lsseg/pause/8.ts");
            askedAt.clear();
            HlsDownloader.Result lr = record(ls, "fetch-live-pause.mp4", downloader());
            retryAfterSec = 0;
            seen = new ArrayList<>(askedAt);
            refusedAt = -1;
            for (Object[] e : seen) {
                if (refusedAt < 0 && "/lsseg/pause/8.ts".equals(e[0])) {
                    refusedAt = (long) e[1];
                }
            }
            int reloads = 0;
            for (Object[] e : seen) {
                long at = (long) e[1];
                // Refused 300 ms after it arrived; a live pause is one target duration, 1 s here.
                if (refusedAt > 0 && ((String) e[0]).startsWith("/live/")
                        && at > refusedAt + 350_000_000L && at < refusedAt + 1_250_000_000L) {
                    reloads++;
                }
            }
            check("429 with Retry-After 2 on a live segment: no playlist reload in the pause (" + reloads
                    + ", end " + lr.liveEnd + ")", refusedAt > 0 && reloads == 0 && "endlist".equals(lr.liveEnd));
            gatesOpen();
            // A server that refuses more than 5 at once.
            slowMs = 60;
            busyAbove = 5;
            busyAnswered.set(0);
            Path busy = work.resolve("fetch-busy.mp4");
            HlsDownloader.Result r = timed("tiny/index.m3u8", busy);
            check("429 above 5 at once: settles below (" + busyAnswered.get() + " refused, " + r.slowed + " seen)",
                    busyAnswered.get() > 0 && busyAnswered.get() <= 12 && r.slowed == busyAnswered.get() && frames(busy, "v") == 1500);
            busyAnswered.set(0);
            busyAbove = 0;
            // Two downloads from one host share its cap.
            gatesOpen();
            slowMs = 80;
            asked.clear();
            mostInFlight.set(0);
            Path a = work.resolve("fetch-two-a.mp4");
            Path b = work.resolve("fetch-two-b.mp4");
            Thread other = new Thread(() -> {
                try {
                    HlsDownloader d = downloader();
                    d.download(d.load(base + "tiny/index.m3u8"), b.toFile(), null);
                } catch (Exception e) {
                    bad("second download: " + e);
                }
            });
            other.start();
            HlsDownloader d = downloader();
            d.download(d.load(base + "tiny/index.m3u8"), a.toFile(), null);
            other.join();
            check("two downloads from one host: at most its cap of 6 together (" + mostInFlight.get() + ")",
                    mostInFlight.get() <= 6 && mostInFlight.get() >= 5);
            check("two downloads from one host: both complete (" + frames(a, "v") + ", " + frames(b, "v") + ")",
                    frames(a, "v") == 1500 && frames(b, "v") == 1500);
        } finally {
            slowMs = 0;
            capBytesPerSec = 0;
            busyAbove = 0;
            gatesOpen();
        }
    }

    /** How many of the tiny segments are asked for while the third one is held back. */
    static int piledUp() throws Exception {
        holdPath = "/tiny/t2.ts";
        holdMs = 1_500;
        slowMs = 5;
        asked.clear();
        try {
            HlsDownloader d = downloader();
            int[] n = {0};
            Thread look = new Thread(() -> {
                try {
                    Thread.sleep(1_100);
                } catch (InterruptedException e) {
                    return;
                }
                for (String a : new ArrayList<>(asked)) {
                    if (a.startsWith("/tiny/t") && Integer.parseInt(a.substring(7, a.indexOf('.'))) >= 2) {
                        n[0]++;
                    }
                }
            });
            look.start();
            d.download(d.load(base + "tiny/index.m3u8"), work.resolve("fetch-pile.mp4").toFile(), null);
            look.join();
            return n[0];
        } finally {
            holdPath = null;
            slowMs = 80;
        }
    }

    /** One server's gate alone: six segments, a playlist past them, a pause for both. */
    static void gate() throws Exception {
        Class<?> c = Class.forName("com.solarized.firedown.hls.HostGate");
        Method of = c.getDeclaredMethod("of", String.class);
        Method enter = c.getDeclaredMethod("enter", boolean.class, BooleanSupplier.class);
        Method slow = c.getDeclaredMethod("slowDown", long.class);
        for (Method m : List.of(of, enter, slow)) m.setAccessible(true);
        Object g = of.invoke(null, "gate.test");
        List<Closeable> in = new ArrayList<>();
        for (int i = 0; i < 6; i++) in.add((Closeable) enter.invoke(g, true, (BooleanSupplier) () -> false));
        boolean seventh = enters(enter, g, true, within(300));
        boolean playlist = enters(enter, g, false, within(2_000));
        in.get(0).close();
        boolean freed = enters(enter, g, true, within(2_000));
        slow.invoke(g, 400L);
        long t = System.nanoTime();
        enters(enter, g, false, within(2_000));
        long ms = (System.nanoTime() - t) / 1_000_000;
        check("a server's gate: no seventh segment (" + seventh + "), a playlist passes (" + playlist
                + "), a slot freed (" + freed + "), a pause holds a playlist too (" + ms + " ms)",
                !seventh && playlist && freed && ms >= 390);
        // A second refusal while it is paused answers a request already on its way.
        Object burst = of.invoke(null, "burst.test");
        slow.invoke(burst, 100L);
        slow.invoke(burst, 100L);
        int three = 0;
        BooleanSupplier end = within(500);
        try {
            while (three < 9) {
                enter.invoke(burst, true, end);
                three++;
            }
        } catch (java.lang.reflect.InvocationTargetException e) {
            // Halted: no more get in.
        }
        check("a server's gate: two refusals of one burst halve once (" + three + ")", three == 3);
        Method after = HlsDownloader.class.getDeclaredMethod("retryAfterMs", String.class, long.class);
        after.setAccessible(true);
        long nowMs = 1_767_225_600_000L; // 2026-01-01T00:00:00Z
        check("Retry-After: seconds, an HTTP date, the cap, junk ("
                + after.invoke(null, "5", nowMs) + ", " + after.invoke(null, "Thu, 01 Jan 2026 00:00:07 GMT", nowMs)
                + ", " + after.invoke(null, "3600", nowMs) + ", " + after.invoke(null, "soon", nowMs) + ")",
                (long) after.invoke(null, "5", nowMs) == 5_000
                && (long) after.invoke(null, "Thu, 01 Jan 2026 00:00:07 GMT", nowMs) == 7_000
                && (long) after.invoke(null, "3600", nowMs) == 30_000
                && (long) after.invoke(null, "soon", nowMs) == 0
                && (long) after.invoke(null, "Wed, 31 Dec 2025 23:00:00 GMT", nowMs) == 0);
    }

    /** True once {@code ms} have passed. */
    private static BooleanSupplier within(long ms) {
        long end = System.nanoTime() + ms * 1_000_000;
        return () -> System.nanoTime() > end;
    }

    private static boolean enters(Method enter, Object gate, boolean segment, BooleanSupplier halted) throws Exception {
        try {
            ((Closeable) enter.invoke(gate, segment, halted)).close();
            return true;
        } catch (java.lang.reflect.InvocationTargetException e) {
            return false;
        }
    }

    /** NalUnits against Media3's converter, on streams of units and start codes of both lengths. */
    static void nalUnits() throws Exception {
        Class<?> n = Class.forName("com.solarized.firedown.hls.NalUnits");
        var make = n.getDeclaredConstructor();
        make.setAccessible(true);
        Object nals = make.newInstance();
        Method find = n.getDeclaredMethod("find", byte[].class, int.class, int.class);
        Method count = n.getDeclaredMethod("count");
        Method start = n.getDeclaredMethod("start", int.class);
        Method length = n.getDeclaredMethod("length", int.class);
        Method size = n.getDeclaredMethod("avccSize");
        for (Method m : new Method[]{find, count, start, length, size}) m.setAccessible(true);
        Random rnd = new Random(11);
        int same = 0;
        int runs = 4000;
        for (int run = 0; run < runs; run++) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            int units = 1 + rnd.nextInt(5);
            for (int u = 0; u < units; u++) {
                for (int z = rnd.nextInt(3); z > 0; z--) b.write(0);
                b.write(new byte[]{0, 0, 1});
                int len = 1 + rnd.nextInt(40);
                int zeros = 0;
                for (int i = 0; i < len; i++) {
                    // Mostly small values, so near-start-codes are common; 00 00 00..02 never inside a unit.
                    int v = rnd.nextInt(3) == 0 ? rnd.nextInt(256) : rnd.nextInt(4);
                    if (zeros >= 2 && v < 3) v = 3;
                    if (i == len - 1 && v == 0) v = 0x80;
                    zeros = v == 0 ? zeros + 1 : 0;
                    b.write(v);
                }
            }
            byte[] d = b.toByteArray();
            int pad = rnd.nextInt(5);
            byte[] at = new byte[pad + d.length + 3];
            System.arraycopy(d, 0, at, pad, d.length);
            java.nio.ByteBuffer want = androidx.media3.muxer.FiredownBoxes.toAvcc(java.nio.ByteBuffer.wrap(d));
            byte[] w = new byte[want.remaining()];
            want.get(w);
            find.invoke(nals, at, pad, pad + d.length);
            java.nio.ByteBuffer got = java.nio.ByteBuffer.allocate((Integer) size.invoke(nals));
            for (int i = 0; i < (Integer) count.invoke(nals); i++) {
                int l = (Integer) length.invoke(nals, i);
                got.putInt(l).put(at, (Integer) start.invoke(nals, i), l);
            }
            if (Arrays.equals(w, got.array())) same++;
        }
        check("NAL units split as Media3 does (" + same + " of " + runs + ")", same == runs);
    }

    // ---- outages ------------------------------------------------------------

    static void patience(long outageMs) throws Exception {
        Field f = Class.forName("com.solarized.firedown.hls.Patience").getDeclaredField("outageMs");
        f.setAccessible(true);
        f.setLong(null, outageMs);
    }

    /** The path is dead for {@code ms} from now on. */
    static void deadFor(String path, long ms) {
        dropAlways.add(path);
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException ignored) {
            }
            dropAlways.remove(path);
        });
        t.setDaemon(true);
        t.start();
    }

    /** A close that cannot write its index (a full disk) must not pass for a file that plays. */
    static void indexFailure() throws Exception {
        Class<?> w = Class.forName("com.solarized.firedown.hls.Mp4FileWriter");
        for (boolean broken : new boolean[]{false, true}) {
            var make = w.getDeclaredConstructor(File.class, File.class, long.class);
            make.setAccessible(true);
            File out = work.resolve("index-" + broken + ".mp4").toFile();
            Object writer = make.newInstance(out, work.toFile(), 1_000_000L);
            Method add = w.getDeclaredMethod("addTrack", androidx.media3.common.Format.class);
            add.setAccessible(true);
            Object track = add.invoke(writer, new androidx.media3.common.Format.Builder().setSampleMimeType("audio/mp4a-latm")
                    .setChannelCount(2).setSampleRate(44100).setInitializationData(List.of(new byte[]{0x12, 0x10})).build());
            Method sample = w.getDeclaredMethod("writeSample", int.class, byte[].class, int.class, int.class, long.class, boolean.class);
            sample.setAccessible(true);
            for (int i = 0; i < 50; i++) sample.invoke(writer, track, new byte[100], 0, 100, i * 23220L, true);
            if (broken) {
                Field f = w.getDeclaredField("file");
                f.setAccessible(true);
                ((RandomAccessFile) f.get(writer)).close();
            }
            Method close = w.getDeclaredMethod("close");
            close.setAccessible(true);
            boolean threw = false;
            try {
                close.invoke(writer);
            } catch (java.lang.reflect.InvocationTargetException e) {
                threw = true;
            }
            close.invoke(writer); // a second close says nothing new
            Method written = w.getDeclaredMethod("indexWritten");
            written.setAccessible(true);
            boolean says = (Boolean) written.invoke(writer);
            check(broken ? "an index that could not be written is not reported as written"
                    : "a written index is reported", threw == broken && says == !broken);
        }
    }

    /** Past 4 GB chunk offsets take 64 bits: every sample is where the index says, checkpointed or not. */
    static void over4Gb() throws Exception {
        Class<?> w = Class.forName("com.solarized.firedown.hls.Mp4FileWriter");
        Field min = w.getDeclaredField("CHECKPOINT_MIN_US");
        min.setAccessible(true);
        long was = min.getLong(null);
        // A chunk starts after each checkpoint: some start past 4 GB.
        min.setLong(null, 50_000_000L);
        var make = w.getDeclaredConstructor(File.class, File.class, long.class);
        make.setAccessible(true);
        File out = work.resolve("over4gb.mp4").toFile();
        try {
            Object writer = make.newInstance(out, work.toFile(), 0L);
            Method checkpoints = w.getDeclaredMethod("enableCheckpoints");
            checkpoints.setAccessible(true);
            checkpoints.invoke(writer);
            Method add = w.getDeclaredMethod("addTrack", androidx.media3.common.Format.class);
            add.setAccessible(true);
            Object track = add.invoke(writer, new androidx.media3.common.Format.Builder().setSampleMimeType("audio/mp4a-latm")
                    .setChannelCount(2).setSampleRate(44100).setInitializationData(List.of(new byte[]{0x12, 0x10})).build());
            Method sample = w.getDeclaredMethod("writeSample", int.class, byte[].class, int.class, int.class, long.class, boolean.class);
            sample.setAccessible(true);
            Method segment = w.getDeclaredMethod("segmentWritten");
            segment.setAccessible(true);
            byte[] big = new byte[4 << 20];
            int count = 1100;
            for (int i = 0; i < count; i++) {
                ByteBuffer.wrap(big).putInt(0, 0xF1DE0000 + i);
                sample.invoke(writer, track, big, 0, big.length, i * 1_000_000L, true);
                segment.invoke(writer);
            }
            Method close = w.getDeclaredMethod("close");
            close.setAccessible(true);
            close.invoke(writer);
            String[] at = exec("ffprobe", "-v", "quiet", "-show_entries", "packet=pos,size", "-of", "csv=p=0",
                    out.getPath()).trim().split("\\s+");
            int right = 0;
            try (RandomAccessFile f = new RandomAccessFile(out, "r")) {
                for (int i = 0; i < at.length; i++) {
                    String[] c = at[i].split(",");
                    f.seek(Long.parseLong(c[1]));
                    if (Integer.parseInt(c[0]) == big.length && f.readInt() == 0xF1DE0000 + i) right++;
                }
            }
            check("a file of " + (out.length() >> 20) + " MB: every sample where its index says (" + right + " / " + count + ")",
                    out.length() > 1L << 32 && at.length == count && right == count);
        } finally {
            min.setLong(null, was);
            out.delete();
        }
    }

    static void outages() throws Exception {
        indexFailure();
        if (!"0".equals(System.getenv("HLS_LONG"))) over4Gb();
        patience(4000);
        deadFor("/basic/s1.ts", 1500);
        Path out = download("basic/index.m3u8", "outage.mp4");
        check("an outage of 1.5 s mid-download is waited out (" + frames(out, "v") + ")", frames(out, "v") == 300);
        dropAlways.add("/basic/s0.ts");
        long t0 = System.currentTimeMillis();
        try {
            download("basic/index.m3u8", "outage0.mp4");
            bad("a dead first segment must fail");
        } catch (IOException e) {
            long ms = System.currentTimeMillis() - t0;
            check("a dead first segment fails at once, nothing is lost yet (" + ms + " ms)", ms < 1500);
        }
        dropAlways.clear();
        patience(600);
        dropAlways.add("/basic/s1.ts");
        t0 = System.currentTimeMillis();
        HlsDownloader lost = downloader();
        Path part = work.resolve("outage2.mp4");
        try {
            lost.download(lost.load(base + "basic/index.m3u8"), part.toFile(), null);
            bad("an endless outage must fail");
        } catch (IOException e) {
            long ms = System.currentTimeMillis() - t0;
            check("an endless outage ends the download when its time is up (" + ms + " ms)", ms >= 600 && ms < 4000);
            check("what came before the outage plays (" + duration(part) + " s)",
                    lost.indexWritten() && duration(part) > 3.5 && decodeErrors(part).isEmpty());
        }
        // A stop during the wait returns at once and keeps the file.
        patience(60_000);
        HlsDownloader d = downloader();
        HlsMediaPlaylist p = d.load(base + "basic/index.m3u8");
        File kept = work.resolve("outage-stop.mp4").toFile();
        HlsDownloader.Result[] res = new HlsDownloader.Result[1];
        Thread th = new Thread(() -> {
            try {
                res[0] = d.download(p, kept, null);
            } catch (Exception e) {
                e.printStackTrace();
            }
        });
        th.start();
        Thread.sleep(700);
        t0 = System.currentTimeMillis();
        d.stop();
        th.join(5000);
        long ms = System.currentTimeMillis() - t0;
        check("Finish during an outage returns at once (" + ms + " ms) and keeps the file",
                !th.isAlive() && ms < 1500 && res[0] != null && res[0].stopped && duration(kept.toPath()) > 3);
        dropAlways.clear();
        patience(1000);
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
