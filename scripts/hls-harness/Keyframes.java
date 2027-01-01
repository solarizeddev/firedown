import com.solarized.firedown.hls.KeyCache;
import com.solarized.firedown.hls.Keyframe;
import com.solarized.firedown.hls.KeyframeClip;
import com.solarized.firedown.hls.MediaProbe;
import com.solarized.firedown.hls.ProbeResult;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import javax.crypto.spec.SecretKeySpec;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.Cipher;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.OkHttpClient;

/**
 * The thumbnail keyframe (MediaProbe's frame mode) and its one-frame clip
 * (KeyframeClip): the clip is one video frame of the right codec and size,
 * and that frame decodes to exactly one of the source's own frames (same
 * bitstream, so the same pixels); plus what a thumbnail may cost: no key of
 * its own, no extra request for a TS playlist, one for fMP4, the byte bound,
 * the segment 10 s into a VOD, and no picture from SAMPLE-AES.
 */
final class Keyframes {

    private Keyframes() {}

    static Path root;
    static Path out;

    static void run(OkHttpClient client, Path probeRoot) throws Exception {
        HlsHarness.section("probe: thumbnail keyframes");
        root = probeRoot;
        out = root.resolve("kf");
        Files.createDirectories(out);
        fixtures();
        String[] files = {
                "gen/av/h264_aac_faststart.mp4", "gen/av/h264_aac_moov_end.mp4", "gen/av/long_moov_end.mp4",
                "gen/av/hevc_aac.mp4", "gen/av/av1.mp4", "gen/av/vp9_opus.webm", "gen/av/h264_aac.mkv",
                "gen/av/frag.mp4", "gen/av/h264_aac.ts", "gen/av/hevc_aac.ts", "gen/av/mpeg2.mpg",
                "gen/av/mpeg4_mp3.avi", "gen/av/h264_aac.flv", "gen/av/a.mov", "kf/h264_gop60.mkv",
        };
        for (String rel : files) {
            for (boolean http : new boolean[]{false, true}) {
                ProbeResult r = probe(client, rel, http, 1 << 20, true);
                Keyframe k = r != null ? r.keyframe : null;
                String where = rel + (http ? " (http)" : "");
                if (k == null) {
                    HlsHarness.check(where + ": a keyframe", false);
                    continue;
                }
                checkClip(where, k, root.resolve(rel));
            }
        }
        // The MP4 with a keyframe every second: the one 3 s in (past a fade-in), by a seek.
        ProbeResult r = probe(client, "gen/av/long_moov_end.mp4", true, 1 << 20, true);
        HlsHarness.check("an MP4's keyframe 3 s in: " + (r != null ? r.keyframe : null),
                r != null && r.keyframe != null && r.keyframe.timeUs == 3_000_000L);
        r = probe(client, "kf/h264_gop60.mkv", false, 1 << 20, true);
        HlsHarness.check("a Matroska file read forward to its keyframe past 1 s (a tenth of 10 s): "
                        + (r != null ? r.keyframe : null),
                r != null && r.keyframe != null && r.keyframe.timeUs >= 1_000_000L);
        r = probe(client, "gen/audio/a.m4a", true, 1 << 20, true);
        HlsHarness.check("an audio file gives no keyframe", r != null && r.keyframe == null);
        // A high-bitrate MP4: the 3 s keyframe is megabytes in; a seek reaches it, reading on does not.
        long at3 = Files.size(out.resolve("hibit.mp4")) / 10;
        r = probe(client, "kf/hibit.mp4", true, 1 << 20, true);
        HlsHarness.check("a high-bitrate MP4's 3 s keyframe by a seek (" + (r != null ? r.bytesRead : -1)
                        + " bytes read, the 3 s point about " + at3 + " in)",
                r != null && r.keyframe != null && r.keyframe.timeUs == 3_000_000L && r.bytesRead < at3 / 2);
        if (r != null && r.keyframe != null) {
            checkClip("kf/hibit.mp4 (http)", r.keyframe, out.resolve("hibit.mp4"));
        }
        // A moov larger than the frame's budget: facts and frame from one read of it.
        for (boolean http : new boolean[]{false, true}) {
            r = probe(client, "kf/bigmoov.mp4", http, 64 << 10, true);
            HlsHarness.check("a " + (Files.size(out.resolve("bigmoov.mp4")) >> 10) + " KB MP4 with a big moov, "
                            + "a 64 KB frame budget" + (http ? " (http)" : "") + ": a keyframe ("
                            + (r != null ? r.keyframe : null) + ")",
                    r != null && r.keyframe != null && r.durationUs > 0);
        }
        // One frame in all: the last sample is whole at the input's end.
        for (String one : new String[]{"kf/one.mkv", "kf/one.mp4", "kf/one.ts"}) {
            r = probe(client, one, false, 1 << 20, true);
            HlsHarness.check("a one-frame file " + one + ": its keyframe (" + (r != null ? r.keyframe : null) + ")",
                    r != null && r.keyframe != null);
            if (r != null && r.keyframe != null) {
                checkClip(one, r.keyframe, out.resolve(one.substring(3)));
            }
        }

        playlists(client);
        dash(client);
        Stills.run(client, probeRoot);
    }

    /**
     * DASH: the init section and one segment head of the smallest clear
     * video Representation; a VOD's from min(10 s, a tenth) into its longest
     * Period, a live one's from the newest segment but one by the clock, a
     * SegmentBase file from its start.
     */
    static void dash(OkHttpClient client) throws Exception {
        String d = "/probe/kf/dash/";
        int facts = requests(client, "kf/dash/vod/m.mpd", 0);
        ProbeResult r = probeUrl(client, "kf/dash/vod/m.mpd", 1 << 20, false);
        HlsHarness.check("DASH VOD: a keyframe of the smallest Representation ("
                        + (r != null ? r.keyframe + ", " + r.keyframeMiss : null) + ")",
                r != null && r.keyframe != null && r.keyframe.format.height == 180 && r.keyframeExtra);
        HlsHarness.check("DASH VOD: from the segment holding 6 s, a tenth of 60 ("
                        + hits(d + "vod/chunk-stream1-00004.m4s") + " x segment 4, "
                        + hits(d + "vod/chunk-stream0-00004.m4s") + " x the larger one)",
                hits(d + "vod/chunk-stream1-00004.m4s") == 1 && hits(d + "vod/chunk-stream0-00004.m4s") == 0
                        && hits(d + "vod/chunk-stream1-00001.m4s") == 0);
        HlsHarness.check("DASH VOD: two requests more than the facts (" + facts + " vs "
                        + (r != null ? r.requests : -1) + ")", r != null && r.requests == facts + 2);
        if (r != null && r.keyframe != null) {
            checkClip("DASH VOD", r.keyframe, out.resolve("dash/vod/flat1.mp4"));
        }
        r = probeUrl(client, "kf/dash/vod/m.mpd", 1 << 20, false, false);
        HlsHarness.check("DASH, no extra reads: no keyframe, no segment asked for ("
                        + (r != null ? r.keyframeMiss + ", " + r.requests : null) + ")",
                r != null && r.keyframe == null && r.requests == facts && !r.keyframeExtra);
        r = probeUrl(client, "kf/dash/ad.mpd", 1 << 20, false);
        HlsHarness.check("DASH with a pre-roll Period: the programme's keyframe, not the ad's ("
                        + hits(d + "ad/chunk-stream0-00001.m4s") + " ad requests)",
                r != null && r.keyframe != null && hits(d + "ad/chunk-stream0-00001.m4s") == 0
                        && hits(d + "ad/init-stream0.m4s") == 0);
        if (r != null && r.keyframe != null) {
            checkClip("DASH pre-roll", r.keyframe, out.resolve("dash/vod/flat1.mp4"));
        }
        r = probeUrl(client, "kf/dash/base.mpd", 1 << 20, false);
        HlsHarness.check("DASH SegmentBase: a keyframe from the file's start ("
                        + (r != null ? r.keyframe + ", " + r.keyframeMiss : null) + ")",
                r != null && r.keyframe != null);
        if (r != null && r.keyframe != null) {
            checkClip("DASH SegmentBase", r.keyframe, out.resolve("dash/v.mp4"));
        }
        // Live: the newest segment but one, 40 s after the stream began.
        long start = System.currentTimeMillis() - 40_000;
        String ast = Instant.ofEpochMilli(start).toString();
        Files.writeString(out.resolve("dash/vod/live.mpd"), "<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\""
                + " type=\"dynamic\" availabilityStartTime=\"" + ast + "\" minimumUpdatePeriod=\"PT2S\""
                + " timeShiftBufferDepth=\"PT30S\"><Period id=\"p\" start=\"PT0S\">"
                + "<AdaptationSet contentType=\"video\" mimeType=\"video/mp4\">"
                + "<SegmentTemplate timescale=\"1\" duration=\"2\" startNumber=\"1\""
                + " initialization=\"init-stream1.m4s\" media=\"chunk-stream1-$Number%05d$.m4s\"/>"
                + "<Representation id=\"1\" codecs=\"avc1.42c00d\" bandwidth=\"200000\" width=\"320\""
                + " height=\"180\"/></AdaptationSet></Period></MPD>");
        int[] before = new int[31];
        for (int i = 1; i <= 30; i++) {
            before[i] = hits(String.format(d + "vod/chunk-stream1-%05d.m4s", i));
        }
        r = probeUrl(client, "kf/dash/vod/live.mpd", 1 << 20, false);
        int asked = -1;
        for (int i = 1; i <= 30; i++) {
            if (hits(String.format(d + "vod/chunk-stream1-%05d.m4s", i)) > before[i]) {
                asked = i;
            }
        }
        HlsHarness.check("DASH live: a keyframe from the newest segment but one (segment " + asked + ", "
                        + (r != null ? r.keyframe + ", " + r.keyframeMiss : null) + ")",
                r != null && r.live && r.keyframe != null && asked >= 17 && asked <= 20);
        r = probeUrl(client, "kf/dash/webm/m.mpd", 1 << 20, false);
        HlsHarness.check("DASH WebM: a keyframe of its init and segment (" + (r != null ? r.keyframe : null) + ")",
                r != null && r.keyframe != null && "video/x-vnd.on2.vp9".equals(r.keyframe.format.sampleMimeType));
    }

    static void playlists(OkHttpClient client) throws Exception {
        // TS playlist: the keyframe from the segment the facts read, no extra request.
        int plain = requests(client, "hls/ts/index.m3u8", 0);
        int framed = requests(client, "hls/ts/index.m3u8", 1 << 20);
        int framed0 = framed;
        ProbeResult r = probeUrl(client, "hls/ts/index.m3u8", 1 << 20, false);
        HlsHarness.check("TS playlist: a keyframe, no extra request (" + plain + " vs " + framed + ")",
                r != null && r.keyframe != null && framed == plain);
        if (r != null && r.keyframe != null) {
            checkClip("TS playlist", r.keyframe, root.resolve("hls/ts/index0.ts"));
        }
        // fMP4: the init section and one segment head.
        plain = requests(client, "hls/fmp4/index.m3u8", 0);
        int fmPlain = plain;
        framed = requests(client, "hls/fmp4/index.m3u8", 1 << 20);
        r = probeUrl(client, "hls/fmp4/index.m3u8", 1 << 20, false);
        HlsHarness.check("fMP4 playlist: a keyframe, one more request (" + plain + " vs " + framed + ")",
                r != null && r.keyframe != null && framed == plain + 1);
        if (r != null && r.keyframe != null) {
            checkClip("fMP4 playlist", r.keyframe, root.resolve("kf/fmp4_flat.mp4"));
        }
        // An MP4 remuxed into fMP4 HLS with -c copy, 90 s: the segment holding 9 s.
        r = probeUrl(client, "kf/remux/index.m3u8", 1 << 20, false);
        HlsHarness.check("an fMP4 playlist remuxed with -c copy: a keyframe (" + (r != null ? r.keyframe : null) + ")",
                r != null && r.keyframe != null);
        if (r != null && r.keyframe != null) {
            checkClip("fMP4 remux playlist", r.keyframe, out.resolve("remux/src.mp4"));
        }
        // A 120 s VOD: the segment holding 10 s (4 s segments: the third).
        String seg0 = "/probe/kf/long/index0.ts";
        String seg2 = "/probe/kf/long/index2.ts";
        int h0 = hits(seg0);
        int h2 = hits(seg2);
        r = probeUrl(client, "kf/long/index.m3u8", 1 << 20, false);
        HlsHarness.check("a 120 s VOD's keyframe from the segment holding 10 s ("
                        + (hits(seg0) - h0) + " x segment 0, " + (hits(seg2) - h2) + " x segment 2)",
                r != null && r.keyframe != null && hits(seg0) == h0 && hits(seg2) - h2 == 1);
        // The byte bound: a head smaller than the keyframe gives none.
        r = probeUrl(client, "hls/ts/index.m3u8", 8 << 10, false);
        HlsHarness.check("a head smaller than its keyframe: none (" + (r != null ? r.keyframe : null) + ")",
                r != null && r.keyframe == null);
        // AES-128: a thumbnail never fetches the key itself.
        String key = "/probe/kf/aes/key.bin";
        int k0 = hits(key);
        MediaProbe p = new MediaProbe(client, new HashMap<>());
        p.setWantKeyframe(1 << 20);
        p.setFetchKeys(false);
        r = p.probeUrl(HlsHarness.base + "probe/kf/aes/index.m3u8");
        HlsHarness.check("AES-128, key not cached: no key fetch, no segment fetch, no keyframe ("
                        + (hits(key) - k0) + " key requests)",
                r != null && r.keyframe == null && hits(key) == k0 && hits("/probe/kf/aes/index0.ts") == 0);
        // Once the capture's own reader fetched it (KeyCache), the thumbnail uses it.
        new MediaProbe(client, new HashMap<>()).probeUrl(HlsHarness.base + "probe/kf/aes/index.m3u8");
        int k1 = hits(key);
        p = new MediaProbe(client, new HashMap<>());
        p.setWantKeyframe(1 << 20);
        p.setFetchKeys(false);
        r = p.probeUrl(HlsHarness.base + "probe/kf/aes/index.m3u8");
        HlsHarness.check("AES-128 with the key cached: a keyframe, no key request",
                r != null && r.keyframe != null && hits(key) == k1);
        if (r != null && r.keyframe != null) {
            checkClip("AES-128 playlist", r.keyframe, root.resolve("kf/aes/index.m3u8"));
        }
        r = probeUrl(client, "hls/sa/index.m3u8", 1 << 20, false);
        HlsHarness.check("SAMPLE-AES, key not read: streams named, no picture, and it says it wants the key",
                r != null && r.hasVideo() && r.keyframe == null && r.keyframeNeedsKey);
        r = probeUrl(client, "hls/sa/index.m3u8", 1 << 20, true);
        HlsHarness.check("SAMPLE-AES, key allowed: a keyframe", r != null && r.keyframe != null);
        if (r != null && r.keyframe != null) {
            checkClip("SAMPLE-AES playlist", r.keyframe, root.resolve("hls/sa/index.m3u8"));
        }
        // The capture's own probe asks for no key the picture alone needs.
        KeyCache.clear();
        int sa0 = hits("/probe/hls/sa/key.bin");
        MediaProbe capture = new MediaProbe(client, new HashMap<>());
        capture.setWantKeyframe(1 << 20);
        r = capture.probeUrl(HlsHarness.base + "probe/hls/sa/index.m3u8");
        HlsHarness.check("SAMPLE-AES at capture: streams named, the key not asked for, none kept",
                r != null && r.hasVideo() && r.keyframe == null && r.keyframeNeedsKey && sa0 > 0
                        && hits("/probe/hls/sa/key.bin") == sa0
                        && KeyCache.get(HlsHarness.base + "probe/hls/sa/key.bin") == null);
        r = probeUrl(client, "hls/sa/index.m3u8", 1 << 20, true);
        r = probeUrl(client, "hls/sa/index.m3u8", 1 << 20, false);
        HlsHarness.check("SAMPLE-AES, its key fetched once for a tile: the next read needs no key request",
                r != null && r.keyframe != null && hits("/probe/hls/sa/key.bin") == sa0 + 1);
        KeyCache.clear();
        // A tile left bare may fetch the key; what it fetched is there for the download.
        KeyCache.clear();
        r = probeUrl(client, "kf/aes/index.m3u8", 1 << 20, true);
        HlsHarness.check("AES-128, key allowed: a keyframe, the key kept for the download",
                r != null && r.keyframe != null && KeyCache.get(HlsHarness.base + "probe/kf/aes/key.bin") != null);
        // The page spent the key: what answers now opens nothing, and is not kept.
        KeyCache.clear();
        byte[] right = Files.readAllBytes(root.resolve("kf/aes/key.bin"));
        Files.write(root.resolve("kf/aes/key.bin"), "0123456789abcdef".getBytes());
        r = probeUrl(client, "kf/aes/index.m3u8", 1 << 20, true);
        HlsHarness.check("AES-128, a decoy: no keyframe, not kept, another rendition is worth a try",
                r != null && r.keyframe == null && r.keyframeNeedsKey
                        && KeyCache.get(HlsHarness.base + "probe/kf/aes/key.bin") == null);
        // The copy the page's player fetched opens it all the same.
        KeyCache.record(HlsHarness.base + "probe/kf/aes/key.bin", right);
        r = probeUrl(client, "kf/aes/index.m3u8", 1 << 20, false);
        HlsHarness.check("AES-128, the page's own copy of a spent key: a keyframe", r != null && r.keyframe != null);
        Files.write(root.resolve("kf/aes/key.bin"), right);
        // The page's player was served a decoy itself: its copy opens nothing.
        KeyCache.clear();
        KeyCache.record(HlsHarness.base + "probe/kf/aes/key.bin", "fedcba9876543210".getBytes());
        int w0 = hits(key);
        r = probeUrl(client, "kf/aes/index.m3u8", 1 << 20, false);
        HlsHarness.check("AES-128, the page's copy is a decoy: no keyframe, no key request, and it says it wants the key",
                r != null && r.keyframe == null && r.keyframeNeedsKey && hits(key) == w0);
        r = probeUrl(client, "kf/aes/index.m3u8", 1 << 20, true);
        HlsHarness.check("AES-128, the page's copy is a decoy, key allowed: a keyframe, and the real key takes its place",
                r != null && r.keyframe != null
                        && Arrays.equals(right, KeyCache.get(HlsHarness.base + "probe/kf/aes/key.bin")));
        KeyCache.record(HlsHarness.base + "probe/kf/aes/key.bin", "fedcba9876543210".getBytes());
        HlsHarness.check("a key that opened a segment is not replaced by a later copy",
                Arrays.equals(right, KeyCache.get(HlsHarness.base + "probe/kf/aes/key.bin")));
        KeyCache.clear();
        // AES-128 segments behind a clear init section: the key that opens one is
        // proven by its first box, and kept for the download.
        Path enc = Files.createDirectories(root.resolve("kf/aesfmp4"));
        Files.copy(root.resolve("hls/fmp4/init.mp4"), enc.resolve("init.mp4"), StandardCopyOption.REPLACE_EXISTING);
        Files.write(enc.resolve("key.bin"), right);
        Cipher aes = Cipher.getInstance("AES/CBC/PKCS5Padding");
        aes.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(right, "AES"), new IvParameterSpec(new byte[16]));
        Files.write(enc.resolve("s0.m4s"), aes.doFinal(Files.readAllBytes(root.resolve("hls/fmp4/index0.m4s"))));
        Files.write(enc.resolve("index.m3u8"), ("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:10\n"
                + "#EXT-X-MAP:URI=\"init.mp4\"\n#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\",IV=0x" + "0".repeat(32)
                + "\n#EXTINF:4,\ns0.m4s\n#EXT-X-ENDLIST\n").getBytes());
        r = probeUrl(client, "kf/aesfmp4/index.m3u8", 1 << 20, true);
        HlsHarness.check("AES-128 fMP4: a keyframe, its key kept and no other wanted",
                r != null && r.keyframe != null && !r.keyframeNeedsKey
                        && Arrays.equals(right, KeyCache.get(HlsHarness.base + "probe/kf/aesfmp4/key.bin")));
        KeyCache.clear();
        r = probeUrl(client, "hls/audio/index.m3u8", 1 << 20, false);
        HlsHarness.check("a packed-audio playlist: no keyframe", r != null && r.keyframe == null);
        // No reads of its own for the frame (the page's share spent): a TS
        // playlist's keyframe still comes, free; an fMP4's and a file's do not.
        int tsFree = requests(client, "hls/ts/index.m3u8", 1 << 20, false);
        r = probeUrl(client, "hls/ts/index.m3u8", 1 << 20, false, false);
        HlsHarness.check("no extra reads: a TS playlist's keyframe, free (" + tsFree + " requests, as with them)",
                r != null && r.keyframe != null && !r.keyframeExtra && tsFree == framed0);
        int fmFree = requests(client, "hls/fmp4/index.m3u8", 1 << 20, false);
        r = probeUrl(client, "hls/fmp4/index.m3u8", 1 << 20, false, false);
        HlsHarness.check("no extra reads: an fMP4 playlist's keyframe not read (" + fmFree + " requests, "
                        + (r != null ? r.keyframeMiss : null) + ")",
                r != null && r.keyframe == null && !r.keyframeExtra && r.keyframeMiss != null && fmFree == fmPlain);
        MediaProbe spent = new MediaProbe(client, new HashMap<>());
        spent.setWantKeyframe(1 << 20);
        spent.setFetchKeys(false);
        r = spent.probeUrl(HlsHarness.base + "probe/hls/fmp4/index.m3u8");
        HlsHarness.check("with extra reads: an fMP4 playlist's keyframe marked as its own read",
                r != null && r.keyframe != null && r.keyframeExtra && spent.keyframeExtraSpent());
        MediaProbe free = new MediaProbe(client, new HashMap<>());
        free.setWantKeyframe(1 << 20);
        free.setFetchKeys(false);
        r = free.probeUrl(HlsHarness.base + "probe/hls/ts/index.m3u8");
        HlsHarness.check("a TS playlist's keyframe spends no read of its own",
                r != null && r.keyframe != null && !free.keyframeExtraSpent());
        MediaProbe fp = new MediaProbe(client, new HashMap<>());
        fp.setWantKeyframe(1 << 20);
        fp.setKeyframeExtraReads(false);
        r = fp.probeUrl(HlsHarness.base + "probe/kf/hibit.mp4");
        HlsHarness.check("no extra reads: an MP4's keyframe not read (" + (r != null ? r.keyframeMiss : null) + ")",
                r != null && r.hasVideo() && r.keyframe == null && !r.keyframeExtra && r.keyframeMiss != null);
        r = probe(client, "kf/hibit.mp4", true, 1 << 20, true);
        HlsHarness.check("with extra reads: an MP4's keyframe marked as its own read",
                r != null && r.keyframe != null && r.keyframeExtra);
        r = probeUrl(client, "hls/sa/index.m3u8", 1 << 20, false);
        HlsHarness.check("a missing keyframe says why (" + (r != null ? r.keyframeMiss : null) + ")",
                r != null && "SAMPLE-AES key not read yet".equals(r.keyframeMiss));
        // Byte-range segments of one frame each: a range read whole is a whole segment.
        r = probeUrl(client, "kf/br/index.m3u8", 1 << 20, false);
        HlsHarness.check("byte-range segments of one frame: a keyframe (" + (r != null ? r.keyframe : null) + ")",
                r != null && r.keyframe != null);
    }

    static ProbeResult probeUrl(OkHttpClient client, String rel, int bytes, boolean fetchKeys) throws Exception {
        return probeUrl(client, rel, bytes, fetchKeys, true);
    }

    static ProbeResult probeUrl(OkHttpClient client, String rel, int bytes, boolean fetchKeys, boolean extra)
            throws Exception {
        MediaProbe p = new MediaProbe(client, new HashMap<>());
        p.setWantKeyframe(bytes);
        p.setFetchKeys(fetchKeys);
        p.setKeyframeExtraReads(extra);
        return p.probeUrl(HlsHarness.base + "probe/" + rel);
    }

    static int requests(OkHttpClient client, String rel, int bytes) throws Exception {
        return requests(client, rel, bytes, true);
    }

    static int requests(OkHttpClient client, String rel, int bytes, boolean extra) throws Exception {
        MediaProbe p = new MediaProbe(client, new HashMap<>());
        p.setWantKeyframe(bytes);
        p.setKeyframeExtraReads(extra);
        ProbeResult r = p.probeUrl(HlsHarness.base + "probe/" + rel);
        return r != null ? r.requests : -1;
    }

    static int hits(String path) {
        return HlsHarness.hits.getOrDefault(path, new AtomicInteger()).get();
    }

    static ProbeResult probe(OkHttpClient client, String rel, boolean http, int bytes, boolean fetchKeys)
            throws Exception {
        MediaProbe p = new MediaProbe(client, new HashMap<>());
        p.setWantKeyframe(bytes);
        p.setFetchKeys(fetchKeys);
        if (http) {
            return p.probeUrl(HlsHarness.base + "probe/" + rel);
        }
        try (FileChannel ch = FileChannel.open(root.resolve(rel), StandardOpenOption.READ)) {
            return p.probeFile(ch);
        }
    }

    /** The clip: one frame of the codec and size, decoding to one of the source's own frames. */
    static void checkClip(String where, Keyframe k, Path source) throws Exception {
        File clip = out.resolve(source.getFileName() + "-" + Math.abs(where.hashCode()) + ".mp4").toFile();
        try {
            KeyframeClip.write(k, clip, out.toFile());
        } catch (Exception e) {
            HlsHarness.check(where + ": clip written (" + e + ")", false);
            return;
        }
        String info = ProbeHarness.runCapture("ffprobe", "-v", "error", "-count_frames", "-select_streams", "v",
                "-show_entries", "stream=codec_name,width,height,nb_read_frames", "-of", "csv=p=0",
                clip.getPath()).trim();
        String[] f = info.split(",");
        boolean shape = f.length >= 4 && Integer.parseInt(f[1]) == k.format.width
                && Integer.parseInt(f[2]) == k.format.height && f[3].trim().equals("1");
        Set<String> frames = frameMd5s(source.toString());
        List<String> clipFrame = new ArrayList<>(frameMd5s(clip.getPath()));
        boolean same = clipFrame.size() == 1 && frames.contains(clipFrame.get(0));
        HlsHarness.check(where + ": clip " + info + ", its frame one of the source's (" + k + ")", shape && same);
    }

    /** The MD5 of every decoded video frame (the system ffmpeg: it has AV1 and every decoder here). */
    static Set<String> frameMd5s(String file) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("ffmpeg", "-v", "error"));
        if (file.endsWith(".m3u8")) {
            // A local playlist's key file (key.bin) is not a media extension.
            cmd.addAll(List.of("-allowed_extensions", "ALL"));
        }
        cmd.addAll(List.of("-i", file, "-map", "0:v:0", "-pix_fmt", "yuv420p", "-f", "framemd5", "-"));
        String o = ProbeHarness.runCapture(cmd.toArray(new String[0]));
        Set<String> s = new HashSet<>();
        for (String line : o.split("\n")) {
            if (line.startsWith("#") || line.isBlank()) continue;
            String[] p = line.split(",");
            s.add(p[p.length - 1].trim());
        }
        return s;
    }

    static void fixtures() throws Exception {
        Path kf = out;
        if (!Files.exists(kf.resolve(".done-dash"))) {
            Path dd = kf.resolve("dash");
            Files.createDirectories(dd.resolve("vod"));
            Files.createDirectories(dd.resolve("ad"));
            Files.createDirectories(dd.resolve("webm"));
            String x = "-c:v libx264 -preset ultrafast -pix_fmt yuv420p -g 50";
            // A ladder of two, 60 s: 640x360 (0) and 320x180 (1), 2 s segments.
            ff(dd, "-f lavfi -i testsrc2=size=640x360:rate=25 -f lavfi -i sine=frequency=440:sample_rate=48000"
                    + " -t 60 -map 0:v -map 0:v -map 1:a " + x + " -s:v:1 320x180 -c:a aac -b:a 64k"
                    + " -f dash -seg_duration 2 -use_template 1 -use_timeline 1 vod/m.mpd");
            ByteArrayOutputStream flat = new ByteArrayOutputStream();
            flat.write(Files.readAllBytes(dd.resolve("vod/init-stream1.m4s")));
            for (int i = 1; i <= 30; i++) {
                flat.write(Files.readAllBytes(dd.resolve(String.format("vod/chunk-stream1-%05d.m4s", i))));
            }
            Files.write(dd.resolve("vod/flat1.mp4"), flat.toByteArray());
            // A 4 s pre-roll in red, then the ladder's small Representation.
            ff(dd, "-f lavfi -i color=c=red:size=320x180:rate=25 -t 4 " + x
                    + " -f dash -seg_duration 2 -use_template 1 -use_timeline 0 ad/m.mpd");
            String tmpl = "<AdaptationSet contentType=\"video\" mimeType=\"video/mp4\">"
                    + "<SegmentTemplate timescale=\"1\" duration=\"2\" startNumber=\"1\""
                    + " initialization=\"init-stream%s.m4s\" media=\"chunk-stream%s-$Number%%05d$.m4s\"/>"
                    + "<Representation id=\"%s\" codecs=\"avc1.42c00d\" bandwidth=\"200000\" width=\"320\""
                    + " height=\"180\"/></AdaptationSet>";
            Files.writeString(dd.resolve("ad.mpd"), "<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"static\""
                    + " mediaPresentationDuration=\"PT64S\">"
                    + "<Period id=\"ad\" start=\"PT0S\" duration=\"PT4S\"><BaseURL>ad/</BaseURL>"
                    + String.format(tmpl, "0", "0", "0") + "</Period>"
                    + "<Period id=\"prog\" start=\"PT4S\" duration=\"PT60S\"><BaseURL>vod/</BaseURL>"
                    + String.format(tmpl, "1", "1", "1") + "</Period></MPD>");
            // SegmentBase: one fragmented MP4 named by its BaseURL.
            ff(dd, "-f lavfi -i testsrc2=size=320x180:rate=25 -t 10 " + x
                    + " -movflags frag_keyframe+empty_moov+default_base_moof+global_sidx -f mp4 v.mp4");
            Files.writeString(dd.resolve("base.mpd"), "<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"static\""
                    + " mediaPresentationDuration=\"PT10S\"><Period duration=\"PT10S\">"
                    + "<AdaptationSet contentType=\"video\" mimeType=\"video/mp4\"><Representation id=\"v\""
                    + " codecs=\"avc1.42c00d\" bandwidth=\"200000\" width=\"320\" height=\"180\">"
                    + "<BaseURL>v.mp4</BaseURL><SegmentBase/></Representation></AdaptationSet></Period></MPD>");
            ff(dd, "-f lavfi -i testsrc2=size=160x90:rate=25 -t 4 -c:v libvpx-vp9 -deadline realtime -cpu-used 8"
                    + " -g 50 -f dash -dash_segment_type webm -seg_duration 2 webm/m.mpd");
            Files.writeString(kf.resolve(".done-dash"), "");
        }
        if (!Files.exists(kf.resolve(".done-remux"))) {
            // A file remuxed into fMP4 HLS with -c copy (a device report): 90 s, the
            // frame from the segment holding 9 s.
            Files.createDirectories(kf.resolve("remux"));
            ff(kf, "-f lavfi -i testsrc2=size=640x360:rate=25 -f lavfi -i sine=frequency=440:sample_rate=48000 "
                    + "-t 90 -c:v libx264 -preset ultrafast -pix_fmt yuv420p -g 50 -c:a aac -ac 1 remux/src.mp4");
            ff(kf, "-i remux/src.mp4 -c copy -bsf:a aac_adtstoasc -f hls -hls_time 4 -hls_playlist_type vod "
                    + "-hls_segment_type fmp4 -hls_fmp4_init_filename finit.mp4 "
                    + "-hls_segment_filename remux/fm%02d.m4s remux/index.m3u8");
            Files.writeString(kf.resolve(".done-remux"), "");
        }
        if (Files.exists(kf.resolve(".done"))) return;
        String v = "-f lavfi -i testsrc2=size=320x180:rate=25";
        String x264 = "-c:v libx264 -preset ultrafast -pix_fmt yuv420p";
        ff(kf, v + " -t 10 " + x264 + " -g 30 h264_gop60.mkv");
        // The fMP4 playlist's frames, whole (its init and first segment joined).
        byte[] init = Files.readAllBytes(root.resolve("hls/fmp4/init.mp4"));
        byte[] seg = Files.readAllBytes(root.resolve("hls/fmp4/index0.m4s"));
        byte[] both = new byte[init.length + seg.length];
        System.arraycopy(init, 0, both, 0, init.length);
        System.arraycopy(seg, 0, both, init.length, seg.length);
        Files.write(kf.resolve("fmp4_flat.mp4"), both);
        Files.createDirectories(kf.resolve("long"));
        ff(kf, v + " -t 120 " + x264 + " -g 50 -f hls -hls_time 4 -hls_playlist_type vod long/index.m3u8");
        // AES-128 with its own key URI (nothing cached for it yet).
        Files.createDirectories(kf.resolve("aes"));
        Files.write(kf.resolve("aes/key.bin"), new byte[]{9, 8, 7, 6, 5, 4, 3, 2, 1, 0, 1, 2, 3, 4, 5, 6});
        Files.writeString(kf.resolve("aes/key.info"), "key.bin\n" + kf.resolve("aes/key.bin") + "\n");
        ff(kf, v + " -t 12 " + x264 + " -g 50 -f hls -hls_time 4 -hls_key_info_file aes/key.info "
                + "-hls_playlist_type vod aes/index.m3u8");
        // High bitrate: lossless 640x360, a keyframe every second, 30 s.
        ff(kf, "-f lavfi -i testsrc2=size=640x360:rate=25 -t 30 -c:v libx264 -preset ultrafast -qp 0 "
                + "-pix_fmt yuv420p -g 25 -movflags +faststart hibit.mp4");
        // 90 000 tiny frames: a moov of several hundred KB before the media.
        ff(kf, "-f lavfi -i color=c=red:size=16x16:rate=100 -t 900 -c:v libx264 -preset ultrafast "
                + "-pix_fmt yuv420p -g 250 -bf 0 -movflags +faststart bigmoov.mp4");
        ff(kf, v + " -frames:v 1 " + x264 + " one.mkv");
        ff(kf, v + " -frames:v 1 " + x264 + " one.mp4");
        ff(kf, v + " -frames:v 1 " + x264 + " one.ts");
        Files.createDirectories(kf.resolve("br"));
        ff(kf, "-f lavfi -i testsrc2=size=320x180:rate=1 -t 6 " + x264 + " -g 1 -f hls -hls_time 1 "
                + "-hls_flags single_file -hls_playlist_type vod br/index.m3u8");
        Files.writeString(kf.resolve(".done"), "");
    }

    static void ff(Path dir, String args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("ffmpeg");
        cmd.add("-v");
        cmd.add("error");
        cmd.add("-y");
        for (String s : args.split(" ")) cmd.add(s);
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String o = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (p.waitFor() != 0) {
            throw new IllegalStateException("ffmpeg " + args + ": " + o);
        }
    }
}
