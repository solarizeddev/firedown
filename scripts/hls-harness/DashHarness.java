import com.solarized.firedown.hls.DashLive;
import com.solarized.firedown.hls.DashLoader;
import com.solarized.firedown.hls.DashManifest;
import com.solarized.firedown.hls.DashResolver;
import com.solarized.firedown.hls.HlsDownloader;
import com.solarized.firedown.hls.HlsMediaPlaylist;
import com.solarized.firedown.hls.HlsRemuxer;
import com.solarized.firedown.hls.HlsUnsupportedException;
import com.solarized.firedown.hls.TrackMerger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import com.sun.net.httpserver.HttpExchange;

import androidx.media3.common.DrmInitData;

import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;

/**
 * The Java DASH reader (HLS_ONLY=dash): FFmpeg's dash muxer makes the
 * manifests (template with numbers, template with a timeline, a SegmentList of
 * files, a SegmentList of byte ranges in one file), the rest are written here
 * (SegmentBase with and without an index range, periods, languages, trick
 * play, protection), and each download is compared with FFmpeg's own copy of
 * the same manifest: every frame of both tracks, the A/V offset, a clean
 * decode.
 */
final class DashHarness {

    private DashHarness() {}

    static Path dir;

    static void run() throws Exception {
        dir = HlsHarness.work.resolve("dash");
        Files.createDirectories(dir);
        String av = "-f lavfi -i testsrc2=size=640x360:rate=25 -f lavfi -i sine=frequency=440:sample_rate=48000 -t 10"
                + " -c:v libx264 -preset ultrafast -pix_fmt yuv420p -g 50 -c:a aac -b:a 96k";
        ff(av + " -f dash -seg_duration 2 -use_template 1 -use_timeline 0 tmpl/m.mpd");
        ff(av + " -f dash -seg_duration 2 -use_template 1 -use_timeline 1 tl/m.mpd");
        ff(av + " -f dash -seg_duration 2 -use_template 0 list/m.mpd");
        ff(av + " -f dash -seg_duration 2 -single_file 1 ranges/m.mpd");

        compare("template + number", "tmpl/m.mpd", "");
        compare("template + timeline", "tl/m.mpd", "");
        // FFmpeg 9.1's dash demuxer misreads both: a SegmentList's first
        // segment is dropped, and of a list of byte ranges it reads one.
        compare("segment list", "list/m.mpd", "ffmpeg misreads");
        compare("segment list of byte ranges", "ranges/m.mpd", "ffmpeg misreads");

        segmentBase(av);
        ladder();
        languages();
        twoPeriods();
        xlink();
        periodOverrun();
        inbandParameterSets();
        avOffset();
        lastSegmentMissing();
        refusals();
        baseUrls();
        trickPlay();
        patterns();
        urlParams();
        if (!"0".equals(System.getenv("DASH_LIVE"))) {
            liveUnits();
            live();
        }
    }

    // ------------------------------------------------------------------ cases

    /** SegmentBase: one file per track, its sidx at a stated range, or found. */
    static void segmentBase(String av) throws Exception {
        Path d = dir.resolve("base");
        Files.createDirectories(d);
        HlsHarness.exec("ffmpeg", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=25",
                "-t", "10", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-g", "50",
                "-movflags", "frag_keyframe+empty_moov+default_base_moof+global_sidx", "-f", "mp4",
                d.resolve("v.mp4").toString());
        HlsHarness.exec("ffmpeg", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
                "-t", "10", "-c:a", "aac", "-b:a", "96k",
                "-movflags", "frag_keyframe+empty_moov+default_base_moof+global_sidx", "-frag_duration", "2000000",
                "-f", "mp4", d.resolve("a.mp4").toString());
        long[] vi = sidxRange(d.resolve("v.mp4"));
        long[] ai = sidxRange(d.resolve("a.mp4"));
        String mpd = header("PT10S")
                + "<Period id=\"p0\"><AdaptationSet id=\"0\" contentType=\"video\" mimeType=\"video/mp4\">"
                + "<Representation id=\"v\" codecs=\"avc1.42c01e\" bandwidth=\"900000\" width=\"640\" height=\"360\">"
                + "<BaseURL>v.mp4</BaseURL><SegmentBase indexRange=\"" + vi[0] + "-" + (vi[0] + vi[1] - 1) + "\">"
                + "<Initialization range=\"0-" + (vi[0] - 1) + "\"/></SegmentBase></Representation></AdaptationSet>"
                + "<AdaptationSet id=\"1\" contentType=\"audio\" mimeType=\"audio/mp4\">"
                + "<Representation id=\"a\" codecs=\"mp4a.40.2\" bandwidth=\"96000\"><BaseURL>a.mp4</BaseURL>"
                + "<SegmentBase indexRange=\"" + ai[0] + "-" + (ai[0] + ai[1] - 1) + "\"/></Representation>"
                + "</AdaptationSet></Period></MPD>";
        Files.writeString(d.resolve("m.mpd"), mpd);
        // One period of whole files: the two-file merge.
        DashManifest m = manifest("base/m.mpd");
        DashLoader.Plan plan = new DashLoader(HlsHarness.downloader()).plan(m, DashResolver.resolve(m, null, null));
        check(plan.files() && plan.videoFile.endsWith("v.mp4") && plan.audioFile.endsWith("a.mp4"),
                "base: one period of SegmentBase files goes to the two-file merge");
        Path out = dir.resolve("base.mp4");
        new TrackMerger(client(), headers()).merge(plan.videoFile, plan.audioFile, out.toFile(), null);
        sameAsFiles("base: SegmentBase files", out, d.resolve("v.mp4"), d.resolve("a.mp4"));

        // Two periods of the same files: split by their sidx (stated, then searched for).
        String two = header("PT20S")
                + period("p0", "PT0S", "PT10S", "<BaseURL>v.mp4</BaseURL><SegmentBase indexRange=\""
                + vi[0] + "-" + (vi[0] + vi[1] - 1) + "\"/>", "<BaseURL>a.mp4</BaseURL><SegmentBase/>")
                + period("p1", "PT10S", "PT10S", "<BaseURL>v.mp4</BaseURL><SegmentBase/>",
                "<BaseURL>a.mp4</BaseURL><SegmentBase indexRange=\"" + ai[0] + "-" + (ai[0] + ai[1] - 1) + "\"/>")
                + "</MPD>";
        Files.writeString(d.resolve("two.mpd"), two);
        DashManifest m2 = manifest("base/two.mpd");
        DashLoader.Plan p2 = new DashLoader(HlsHarness.downloader()).plan(m2, DashResolver.resolve(m2, null, null));
        check(!p2.files() && p2.video != null && p2.video.segments.size() >= 10,
                "base: two periods are split by the sidx (" + (p2.video != null ? p2.video.segments.size() : 0)
                        + " video segments)");
        Path out2 = dir.resolve("base-two.mp4");
        HlsHarness.downloader().downloadPair(p2.video, p2.audio, out2.toFile(), null);
        int vf = HlsHarness.framesQuiet(out2, "v:0");
        int vOne = HlsHarness.framesQuiet(d.resolve("v.mp4"), "v:0");
        check(vf == 2 * vOne, "base: two periods hold both copies' frames (" + vf + " of " + 2 * vOne + ")");
        check(HlsHarness.decodeErrors(out2).isEmpty(), "base: two periods decode clean");

        // One file split over two Periods at a keyframe (4 s) by presentationTimeOffset:
        // each Period reads only its part of the file, and the file's frames come once.
        // The second form states the PTO 11 µs short of the keyframe (a rounded value).
        for (String pto : new String[]{"timescale=\"1000\" presentationTimeOffset=\"4000\"",
                "timescale=\"90000\" presentationTimeOffset=\"359999\""}) {
            String split = header("PT10S")
                    + period("p0", "PT0S", "PT4S", "<BaseURL>v.mp4</BaseURL><SegmentBase indexRange=\""
                    + vi[0] + "-" + (vi[0] + vi[1] - 1) + "\"/>", "<BaseURL>a.mp4</BaseURL><SegmentBase/>")
                    + period("p1", "PT4S", "PT6S", "<BaseURL>v.mp4</BaseURL><SegmentBase " + pto + "/>",
                    "<BaseURL>a.mp4</BaseURL><SegmentBase " + pto + "/>")
                    + "</MPD>";
            String tag = pto.contains("90000") ? " (rounded PTO)" : "";
            Files.writeString(d.resolve("split.mpd"), split);
            DashManifest m3 = manifest("base/split.mpd");
            DashLoader.Plan p3 = new DashLoader(HlsHarness.downloader()).plan(m3, DashResolver.resolve(m3, null, null));
            // Video is cut at a keyframe; the audio's 2 s fragments straddle 4 s and are read by both.
            check(readOnce(p3.video), "base: a file split over two Periods reads each video part once" + tag);
            Path out3 = dir.resolve(tag.isEmpty() ? "base-split.mp4" : "base-split-rounded.mp4");
            HlsHarness.downloader().downloadPair(p3.video, p3.audio, out3.toFile(), null);
            int vf3 = HlsHarness.framesQuiet(out3, "v:0");
            check(vf3 == vOne, "base: a file split over two Periods holds its frames once (" + vf3 + " of "
                    + vOne + ")" + tag);
            double dur3 = HlsHarness.duration(out3);
            check(Math.abs(dur3 - 10.0) < 0.2, "base: a file split over two Periods lasts its length ("
                    + dur3 + " s)" + tag);
            check(HlsHarness.decodeErrors(out3).isEmpty(), "base: a file split over two Periods decodes clean" + tag);
        }

        // Fragments of two GOPs (1 s GOPs, 2 s fragments), cut at the keyframe at 3 s:
        // both Periods read the fragment [2, 4); its pictures are written once, the
        // first Period ending before the keyframe at 3 s, the second starting on it.
        HlsHarness.exec("ffmpeg", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=25",
                "-t", "10", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-g", "25",
                "-keyint_min", "25", "-sc_threshold", "0", "-frag_duration", "2000000",
                "-movflags", "empty_moov+default_base_moof+global_sidx", "-f", "mp4", d.resolve("g.mp4").toString());
        int gOne = HlsHarness.framesQuiet(d.resolve("g.mp4"), "v:0");
        String gops = header("PT10S")
                + period("p0", "PT0S", "PT3S", "<BaseURL>g.mp4</BaseURL><SegmentBase/>",
                "<BaseURL>a.mp4</BaseURL><SegmentBase/>")
                + period("p1", "PT3S", "PT7S", "<BaseURL>g.mp4</BaseURL><SegmentBase timescale=\"1000\""
                + " presentationTimeOffset=\"3000\"/>", "<BaseURL>a.mp4</BaseURL><SegmentBase timescale=\"1000\""
                + " presentationTimeOffset=\"3000\"/>")
                + "</MPD>";
        Files.writeString(d.resolve("gops.mpd"), gops);
        DashManifest m4 = manifest("base/gops.mpd");
        DashLoader.Plan p4 = new DashLoader(HlsHarness.downloader()).plan(m4, DashResolver.resolve(m4, null, null));
        Path out4 = dir.resolve("base-gops.mp4");
        HlsHarness.downloader().downloadPair(p4.video, p4.audio, out4.toFile(), null);
        int gf = HlsHarness.framesQuiet(out4, "v:0");
        check(gf == gOne, "base: a cut inside a fragment writes its pictures once (" + gf + " of " + gOne + ")");
        double gd = HlsHarness.duration(out4);
        check(Math.abs(gd - 10.0) < 0.2, "base: a cut inside a fragment keeps the length (" + gd + " s)");
        check(HlsHarness.decodeErrors(out4).isEmpty(), "base: a cut inside a fragment decodes clean");
    }

    /**
     * Every byte range of the playlist's file planned once, the ranges back to
     * back (what a file read once looks like).
     */
    static boolean readOnce(HlsMediaPlaylist pl) {
        long next = -1;
        for (HlsMediaPlaylist.Segment sg : pl.segments) {
            if (next >= 0 && sg.byteOffset != next) {
                return false;
            }
            next = sg.byteOffset + sg.byteLength;
        }
        return !pl.segments.isEmpty();
    }

    /** A size picked at each rung, H.264 before HEVC at the same size. */
    static void ladder() throws Exception {
        String sets = "<Period id=\"p\" duration=\"PT10S\"><AdaptationSet id=\"0\" contentType=\"video\" mimeType=\"video/mp4\">"
                + rep("1080", "avc1.640028", 5000000, 1920, 1080)
                + rep("1080h", "hvc1.1.6.L120.90", 4000000, 1920, 1080)
                + rep("720", "avc1.64001f", 2500000, 1280, 720)
                + rep("360", "avc1.42c01e", 800000, 640, 360)
                + rep("v360", "avc1.42c01e", 700000, 360, 640)
                + "</AdaptationSet></Period>";
        DashManifest m = DashManifest.parse((header("PT10S") + sets + "</MPD>").getBytes(StandardCharsets.UTF_8),
                HttpUrl.parse("http://x/m.mpd"));
        check(pick(m, "1280x720").equals("720"), "ladder: 1280x720 exact");
        check(pick(m, "1920x1080").equals("1080"), "ladder: H.264 before HEVC at 1080p");
        check(pick(m, "1280x704").equals("720"), "ladder: within 16 rows");
        check(pick(m, "854x480").equals("360"), "ladder: 480 not listed, the rung below");
        check(pick(m, "100x90").equals("360"), "ladder: below every rung, the smallest (" + pick(m, "100x90") + ")");
        check(pick(m, null).equals("1080"), "ladder: no size, the highest bandwidth");
    }

    /** The phone's language, else Role main; never the description. */
    static void languages() throws Exception {
        String sets = "<Period id=\"p\" duration=\"PT10S\">"
                + "<AdaptationSet id=\"v\" contentType=\"video\" mimeType=\"video/mp4\">" + rep("v", "avc1.42c01e", 800000, 640, 360) + "</AdaptationSet>"
                + audioSet("de", "de", "<Role schemeIdUri=\"urn:mpeg:dash:role:2011\" value=\"main\"/>")
                + audioSet("enad", "en", "<Role schemeIdUri=\"urn:mpeg:dash:role:2011\" value=\"description\"/>")
                + audioSet("en", "en", "<Role schemeIdUri=\"urn:mpeg:dash:role:2011\" value=\"alternate\"/>")
                + "</Period>";
        DashManifest m = DashManifest.parse((header("PT10S") + sets + "</MPD>").getBytes(StandardCharsets.UTF_8),
                HttpUrl.parse("http://x/m.mpd"));
        check(DashResolver.resolve(m, null, "en").audio.get(0).set().id.equals("en"),
                "languages: English, not its audio description");
        check(DashResolver.resolve(m, null, "fr").audio.get(0).set().id.equals("de"),
                "languages: no French, Role main");
    }

    /** Two periods of two different encodes: every frame of both, one after the other. */
    static void twoPeriods() throws Exception {
        String a = "-f lavfi -i testsrc2=size=640x360:rate=25 -f lavfi -i sine=frequency=440:sample_rate=48000 -t 6"
                + " -c:v libx264 -preset ultrafast -pix_fmt yuv420p -g 50 -c:a aac -b:a 96k";
        String b = "-f lavfi -i smptebars=size=640x360:rate=25 -f lavfi -i sine=frequency=880:sample_rate=48000 -t 4"
                + " -c:v libx264 -preset ultrafast -pix_fmt yuv420p -g 50 -c:a aac -b:a 96k";
        ff(a + " -f dash -seg_duration 2 -use_template 1 -use_timeline 1 p0/m.mpd");
        ff(b + " -f dash -seg_duration 2 -use_template 1 -use_timeline 1 p1/m.mpd");
        // The second period's ids moved: its video set comes second.
        String p0 = periodFrom("p0/m.mpd", "a", "PT0S", "PT6S", "p0/", false);
        String p1 = periodFrom("p1/m.mpd", "b", "PT6S", "PT4S", "p1/", true);
        Files.writeString(dir.resolve("periods.mpd"), header("PT10S") + p0 + p1 + "</MPD>");
        Path out = download("periods.mpd", "periods.mp4");
        int v0 = HlsHarness.framesQuiet(listed(dir.resolve("p0"), "0"), "v:0");
        int v1 = HlsHarness.framesQuiet(listed(dir.resolve("p1"), "0"), "v:0");
        int vOut = HlsHarness.framesQuiet(out, "v:0");
        check(vOut == v0 + v1, "periods: every video frame of both (" + vOut + " of " + (v0 + v1) + ")");
        // Each Period's sound up to its end: an AAC tail frame (mostly padding)
        // whose middle is past the Period's end is not played (MSE's
        // appendWindowEnd drops it too).
        int a0 = keptIn(dir.resolve("p0"), 6.0, 0, true);
        int a1 = keptIn(dir.resolve("p1"), 1e9, 0, false);
        int aOut = HlsHarness.framesQuiet(out, "a:0");
        check(aOut == a0 + a1, "periods: every audio frame of both (" + aOut + " of " + (a0 + a1) + ")");
        check(Math.abs(HlsHarness.duration(out) - 10.0) < 0.15, "periods: 10 s (" + HlsHarness.duration(out) + ")");
        check(HlsHarness.decodeErrors(out).isEmpty(), "periods: decodes clean");

        // An ad period with no sound between them.
        ff("-f lavfi -i testsrc=size=640x360:rate=25 -t 4 -c:v libx264 -preset ultrafast -pix_fmt yuv420p -g 50"
                + " -f dash -seg_duration 2 -use_template 1 -use_timeline 1 ad/m.mpd");
        String ad = periodFrom("ad/m.mpd", "ad", "PT6S", "PT4S", "ad/", false);
        String p1b = periodFrom("p1/m.mpd", "b", "PT10S", "PT4S", "p1/", true);
        Files.writeString(dir.resolve("adbreak.mpd"), header("PT14S") + p0 + ad + p1b + "</MPD>");
        Path outAd = download("adbreak.mpd", "adbreak.mp4");
        int vAd = HlsHarness.framesQuiet(listed(dir.resolve("ad"), "0"), "v:0");
        check(HlsHarness.framesQuiet(outAd, "v:0") == v0 + vAd + v1,
                "periods: an ad with no sound keeps every picture (" + HlsHarness.framesQuiet(outAd, "v:0") + ")");
        // The sound's Periods do not splice like the picture's (no sound in
        // the ad): paired by time, where a part's first frame (its AAC priming,
        // 21 ms before its picture) goes where its playlist says, so its end
        // can fall one frame earlier.
        int aAd = HlsHarness.framesQuiet(outAd, "a:0");
        check(aAd <= a0 + a1 && aAd >= a0 + a1 - 1, "periods: the sound on both sides of it ("
                + aAd + " of " + (a0 + a1) + ")");
        check(HlsHarness.decodeErrors(outAd).isEmpty(), "periods: the ad break decodes clean");
    }

    static final String XLINK_NS = " xmlns:xlink=\"http://www.w3.org/1999/xlink\"";

    /**
     * xlink Periods (ISO/IEC 23009-1 5.5): a remote ad Period spliced in
     * (its BaseURLs against the MPD, a nested link against the body's own
     * URL), resolve-to-zero, a failed link's default content, an undeclared
     * prefix, a DOCTYPE, two breaks sharing one href, credentials off-origin.
     * Each download must equal the same manifest written inline (the
     * twoPeriods ad break).
     */
    static void xlink() throws Exception {
        int v0 = HlsHarness.framesQuiet(listed(dir.resolve("p0"), "0"), "v:0");
        int v1 = HlsHarness.framesQuiet(listed(dir.resolve("p1"), "0"), "v:0");
        int vAd = HlsHarness.framesQuiet(listed(dir.resolve("ad"), "0"), "v:0");
        String p0 = periodFrom("p0/m.mpd", "a", "PT0S", "PT6S", "p0/", false);
        String ad = periodFrom("ad/m.mpd", "ad", "PT6S", "PT4S", "ad/", false);
        String p1b = periodFrom("p1/m.mpd", "b", "PT10S", "PT4S", "p1/", true);
        // The remote body: the ad Period with no start (the placeholder has one),
        // behind a BOM and a declaration, with an undeclared scte35: element.
        String body = ad.replaceFirst(" start=\"PT6S\"", "")
                .replaceFirst("(<Period[^>]*>)", "$1<scte35:SpliceInfoSection ptsAdjustment=\"0\"/>");
        Files.createDirectories(dir.resolve("xl/nest"));
        Files.write(dir.resolve("xl/ad.xml"), concat(new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF},
                ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + body).getBytes(StandardCharsets.UTF_8)));
        // A body whose own link is relative to ITS URL (xl/nest/ → ../ad.xml).
        Files.writeString(dir.resolve("xl/nest/n.xml"), "<Period" + XLINK_NS + " xlink:href=\"../ad.xml\"/>");
        Files.writeString(dir.resolve("xl/doctype.xml"), "<!DOCTYPE x [<!ENTITY a \"b\">]>" + body);
        Files.writeString(dir.resolve("xl/empty.xml"), "  ");
        // resolve-to-zero removes the Period, its own content included.
        String zero = ad.replaceFirst("<Period id=\"ad\" start=\"PT6S\"",
                "<Period id=\"z\"" + XLINK_NS + " xlink:href=\"urn:mpeg:dash:resolve-to-zero:2013\"");

        int inline = v0 + vAd + v1;
        String linked = "<Period id=\"brk\" start=\"PT6S\" duration=\"PT4S\"" + XLINK_NS
                + " xlink:href=\"xl/ad.xml\" xlink:actuate=\"onLoad\"/>";
        Files.writeString(dir.resolve("xlink.mpd"), header("PT14S") + p0 + linked + zero + p1b + "</MPD>");
        Path out = downloadLinked("xlink.mpd", "xlink.mp4", null);
        check(HlsHarness.framesQuiet(out, "v:0") == inline,
                "xlink: the remote ad spliced in (" + HlsHarness.framesQuiet(out, "v:0") + " of " + inline + ")");
        check(HlsHarness.decodeErrors(out).isEmpty(), "xlink: decodes clean");
        check(Math.abs(HlsHarness.duration(out) - 14.0) < 0.2, "xlink: 14 s (" + HlsHarness.duration(out) + ")");

        String nested = linked.replace("xl/ad.xml", "xl/nest/n.xml");
        Files.writeString(dir.resolve("xlink-nest.mpd"), header("PT14S") + p0 + nested + p1b + "</MPD>");
        Path outN = downloadLinked("xlink-nest.mpd", "xlink-nest.mp4", null);
        check(HlsHarness.framesQuiet(outN, "v:0") == inline, "xlink: a nested link against its body's URL ("
                + HlsHarness.framesQuiet(outN, "v:0") + ")");

        // A link that fails: the placeholder's own content (the ad inline) stands.
        String fallback = ad.replaceFirst("<Period ", "<Period" + XLINK_NS + " xlink:href=\"xl/missing.xml\" ");
        Files.writeString(dir.resolve("xlink-404.mpd"), header("PT14S") + p0 + fallback + p1b + "</MPD>");
        Path out404 = downloadLinked("xlink-404.mpd", "xlink-404.mp4", null);
        check(HlsHarness.framesQuiet(out404, "v:0") == inline, "xlink: a 404 keeps the default content ("
                + HlsHarness.framesQuiet(out404, "v:0") + ")");
        // A DOCTYPE or an empty body, no default content: the Period is gone.
        for (String f : new String[] {"doctype", "empty"}) {
            String l = linked.replace("xl/ad.xml", "xl/" + f + ".xml");
            Files.writeString(dir.resolve("xlink-" + f + ".mpd"), header("PT14S") + p0 + l + p1b + "</MPD>");
            Path o = downloadLinked("xlink-" + f + ".mpd", "xlink-" + f + ".mp4", null);
            check(HlsHarness.framesQuiet(o, "v:0") == v0 + v1, "xlink: " + f + " body, no default: removed ("
                    + HlsHarness.framesQuiet(o, "v:0") + " of " + (v0 + v1) + ")");
        }

        // Two breaks, one href: asked once per break, each its own Period.
        HlsHarness.hits.remove("/dash/xl/ad.xml");
        String brk2 = linked.replace("id=\"brk\"", "id=\"brk2\"").replace("PT6S", "PT14S");
        String p1c = periodFrom("p1/m.mpd", "b", "PT18S", "PT4S", "p1/", true);
        Files.writeString(dir.resolve("xlink-two.mpd"), header("PT22S") + p0 + linked + p1b + brk2 + p1c + "</MPD>");
        DashManifest two = linkedManifest("xlink-two.mpd", null);
        check(two.periods.size() == 5, "xlink: two breaks, five Periods (" + two.periods.size() + ")");
        check(HlsHarness.hits.get("/dash/xl/ad.xml").get() == 2, "xlink: one href asked once per break ("
                + HlsHarness.hits.get("/dash/xl/ad.xml") + ")");
        check(!two.periods.get(1).id.equals(two.periods.get(3).id), "xlink: each break's Period its own id ("
                + two.periods.get(1).id + ", " + two.periods.get(3).id + ")");

        // The capture's cookie to the manifest's origin only.
        String other = HlsHarness.base.replace("127.0.0.1", "localhost") + "dash/xl/ad.xml";
        String cross = linked.replace("xl/ad.xml", other);
        Files.writeString(dir.resolve("xlink-cross.mpd"), header("PT14S") + p0 + cross + p1b + "</MPD>");
        Path outX = downloadLinked("xlink-cross.mpd", "xlink-cross.mp4", "sid=secret");
        check(HlsHarness.framesQuiet(outX, "v:0") == inline, "xlink: another origin's ad spliced in");
        String port = HlsHarness.base.replaceAll(".*:(\\d+)/$", "$1");
        check("sid=secret".equals(HlsHarness.cookies.get("127.0.0.1:" + port + "/dash/xlink-cross.mpd")),
                "xlink: the manifest asked with the capture's cookie");
        check("".equals(HlsHarness.cookies.get("localhost:" + port + "/dash/xl/ad.xml")),
                "xlink: no cookie to another origin (" + HlsHarness.cookies.get("localhost:" + port + "/dash/xl/ad.xml") + ")");

        // A refusal is remembered: the same link is not asked for again.
        HlsDownloader once = linkedDownloader(null);
        HttpUrl base404 = HttpUrl.parse(HlsHarness.base + "dash/xlink-404.mpd");
        byte[] m404 = Files.readAllBytes(dir.resolve("xlink-404.mpd"));
        DashManifest.parse(m404, base404, once.remotePeriodLoader(base404));
        int asked = HlsHarness.hits.get("/dash/xl/missing.xml").get();
        DashManifest.parse(m404, base404, once.remotePeriodLoader(base404));
        check(HlsHarness.hits.get("/dash/xl/missing.xml").get() == asked, "xlink: a refused link is not asked again");

        // A body written standalone (start PT0S) goes where its slot is.
        Files.writeString(dir.resolve("xl/zero.xml"), ad.replaceFirst(" start=\"PT6S\"", " start=\"PT0S\""));
        DashManifest z = linkedManifest(writeManifest("xlink-zero.mpd", p0 + linked.replace("xl/ad.xml", "xl/zero.xml") + p1b), null);
        check(z.periods.size() == 3 && z.periods.get(1).startUs == 6_000_000L,
                "xlink: a body's own PT0S start gives way to its slot's (" + (z.periods.size() == 3 ? z.periods.get(1).startUs : -1) + ")");

        // A slot that goes keeps the timeline: the next Period, with no start, starts where the slot ended.
        DashManifest g = linkedManifest(writeManifest("xlink-gap.mpd", p0 + linked.replace("xl/ad.xml", "xl/empty.xml")
                + p1b.replaceFirst(" start=\"PT10S\"", "")), null);
        check(g.periods.size() == 2 && g.periods.get(1).startUs == 10_000_000L,
                "xlink: a removed slot keeps the next Period at its end (" + (g.periods.size() == 2 ? g.periods.get(1).startUs : -1) + ")");

        // Past 32 network fetches a static manifest fails; cached bodies do not count.
        StringBuilder many = new StringBuilder(p0);
        for (int k = 0; k < 40; k++) {
            many.append("<Period id=\"m").append(k).append("\" duration=\"PT4S\"").append(XLINK_NS)
                    .append(" xlink:href=\"xl/ad.xml\"/>");
        }
        HlsDownloader cap = linkedDownloader(null);
        HttpUrl capBase = HttpUrl.parse(HlsHarness.base + "dash/many.mpd");
        boolean failed = false;
        try {
            DashManifest.parse((header("PT170S") + many + "</MPD>").getBytes(StandardCharsets.UTF_8), capBase,
                    cap.remotePeriodLoader(capBase));
        } catch (IOException e) {
            failed = true;
        }
        check(failed, "xlink: past 32 fetches a static manifest fails, content is not dropped");
        StringBuilder reuse = new StringBuilder(p0);
        for (int k = 0; k < 40; k++) {
            reuse.append("<Period id=\"brk\" duration=\"PT4S\"").append(XLINK_NS).append(" xlink:href=\"xl/ad.xml\"/>");
        }
        HlsDownloader hot = linkedDownloader(null);
        DashManifest r = DashManifest.parse((header("PT170S") + reuse + "</MPD>").getBytes(StandardCharsets.UTF_8), capBase,
                hot.remotePeriodLoader(capBase));
        check(r.periods.size() == 41, "xlink: a cached body is not a fetch (" + r.periods.size() + " Periods)");

        // A cycle, and a live manifest's Period not yet placed: not fetched.
        Files.writeString(dir.resolve("xl/loop.xml"), "<Period" + XLINK_NS + " xlink:href=\"loop.xml\"/>");
        String loop = linked.replace("xl/ad.xml", "xl/loop.xml");
        DashManifest lm = DashManifest.parse((header("PT14S") + p0 + loop + p1b + "</MPD>").getBytes(StandardCharsets.UTF_8),
                HttpUrl.parse(HlsHarness.base + "dash/x.mpd"), HlsHarness.downloader().remotePeriodLoader(
                        HttpUrl.parse(HlsHarness.base + "dash/x.mpd")));
        check(lm.periods.size() == 2, "xlink: a cycle ends with no content (" + lm.periods.size() + " Periods)");
        HlsHarness.hits.remove("/dash/xl/ad.xml");
        String live = "<?xml version=\"1.0\"?><MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"dynamic\""
                + " availabilityStartTime=\"2026-01-01T00:00:00Z\" minimumUpdatePeriod=\"PT2S\">"
                + p0.replaceFirst(" duration=\"PT6S\"", "")
                + "<Period" + XLINK_NS + " xlink:href=\"xl/ad.xml\" xlink:actuate=\"onRequest\"/></MPD>";
        DashManifest.parse(live.getBytes(StandardCharsets.UTF_8), HttpUrl.parse(HlsHarness.base + "dash/l.mpd"),
                HlsHarness.downloader().remotePeriodLoader(HttpUrl.parse(HlsHarness.base + "dash/l.mpd")));
        check(HlsHarness.hits.get("/dash/xl/ad.xml") == null, "xlink: a live Period not yet placed is not fetched");
    }

    static String writeManifest(String name, String periods) throws IOException {
        Files.writeString(dir.resolve(name), header("PT14S") + periods + "</MPD>");
        return name;
    }

    static byte[] concat(byte[] a, byte[] b) {
        byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    static DashManifest linkedManifest(String manifest, String cookie) throws Exception {
        HlsDownloader d = linkedDownloader(cookie);
        HlsDownloader.Document doc = d.fetchDocument(HlsHarness.base + "dash/" + manifest);
        return DashManifest.parse(doc.bytes, doc.url, d.remotePeriodLoader(doc.url));
    }

    static HlsDownloader linkedDownloader(String cookie) {
        OkHttpClient c = new OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).callTimeout(60, TimeUnit.SECONDS).build();
        Map<String, String> h = new HashMap<>(Map.of("User-Agent", "harness"));
        if (cookie != null) {
            h.put("Cookie", cookie);
        }
        return new HlsDownloader(c, h);
    }

    /** {@link #download} with xlink Periods resolved (the app's path). */
    static Path downloadLinked(String manifest, String name, String cookie) throws Exception {
        HlsDownloader d = linkedDownloader(cookie);
        HlsDownloader.Document doc = d.fetchDocument(HlsHarness.base + "dash/" + manifest);
        DashManifest m = DashManifest.parse(doc.bytes, doc.url, d.remotePeriodLoader(doc.url));
        DashResolver.Choice c = DashResolver.resolve(m, null, "en");
        DashLoader.Plan plan = new DashLoader(d).plan(m, c);
        Path out = dir.resolve(name);
        if (plan.video != null && plan.audio != null) {
            lastResult = d.downloadPair(plan.video, plan.audio, out.toFile(), null);
        } else {
            lastResult = d.download(plan.video != null ? plan.video : plan.audio, out.toFile(), null);
        }
        return out;
    }

    /**
     * A Period whose sound runs past its end (a packager's audio segments
     * longer than the video's, the last one over the Period's @duration):
     * the sound is cut at the end, by the frame's middle, and the next
     * Period's picture follows with no hole.
     */
    static void periodOverrun() throws Exception {
        Path d = dir.resolve("over");
        Files.createDirectories(d);
        HlsHarness.exec("ffmpeg", "-loglevel", "error", "-y",
                "-f", "lavfi", "-t", "6", "-i", "testsrc2=size=640x360:rate=25",
                "-f", "lavfi", "-t", "7.5", "-i", "sine=frequency=440:sample_rate=48000",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-g", "50",
                "-c:a", "aac", "-b:a", "96k", "-f", "dash", "-seg_duration", "2",
                "-adaptation_sets", "id=0,streams=v id=1,seg_duration=3.5,streams=a",
                "-use_template", "1", "-use_timeline", "1", d.resolve("m.mpd").toString());
        String p0 = periodFrom("over/m.mpd", "a", "PT0S", "PT6S", "over/", false);
        String p1 = periodFrom("p1/m.mpd", "b", "PT6S", "PT4S", "p1/", true);
        Files.writeString(dir.resolve("overrun.mpd"), header("PT10S") + p0 + p1 + "</MPD>");
        Path out = download("overrun.mpd", "overrun.mp4");
        int v0 = HlsHarness.framesQuiet(listed(d, "0"), "v:0");
        int v1 = HlsHarness.framesQuiet(listed(dir.resolve("p1"), "0"), "v:0");
        check(HlsHarness.framesQuiet(out, "v:0") == v0 + v1, "overrun: every video frame ("
                + HlsHarness.framesQuiet(out, "v:0") + " of " + (v0 + v1) + ")");
        List<Double> vp = HlsHarness.sorted(out, "v:0");
        double gap = 0;
        for (int i = 1; i < vp.size(); i++) {
            gap = Math.max(gap, vp.get(i) - vp.get(i - 1));
        }
        // A frame and the next Period's AAC priming, as at any join; the bug was 2 s.
        check(gap < 0.07, "overrun: no hole in the picture at the Period's end (" + gap + " s)");
        // The source's sound: the frames whose middle is before the Period's
        // end, 6 s after the picture starts, are kept.
        List<Double> src = HlsHarness.sorted(listed(d, "1"), "a:0");
        int kept = keptIn(d, 6.0, 0, true);
        int a1 = keptIn(dir.resolve("p1"), 1e9, 0, false);
        int aOut = HlsHarness.framesQuiet(out, "a:0");
        check(aOut == kept + a1, "overrun: the sound cut at the Period's end, by the frame's middle ("
                + aOut + " of " + (kept + a1) + ")");
        long trimmed = lastResult != null ? lastResult.periodTrimmedSamples : -1;
        int trimmedRef = src.size() - kept
                + HlsHarness.framesQuiet(listed(dir.resolve("p1"), "1"), "a:0") - a1;
        check(trimmed == trimmedRef, "overrun: the frames past the end counted (" + trimmed + " of "
                + trimmedRef + ")");
        check(Math.abs(HlsHarness.duration(out) - 10.0) < 0.1, "overrun: 10 s (" + HlsHarness.duration(out) + ")");
        // Period 2's sound starts with its picture, as in its files.
        List<Double> ap = HlsHarness.sorted(out, "a:0");
        double p2Video = vp.get(v0);
        double p2Audio = ap.get(kept);
        double refOff = firstKept(dir.resolve("p1"), 0, false)
                - HlsHarness.firstPts(listed(dir.resolve("p1"), "0"), "v:0");
        check(Math.abs((p2Audio - p2Video) - refOff) < 0.005, "overrun: Period 2's sound starts with its picture ("
                + (p2Audio - p2Video) + " vs " + refOff + ")");
        check(HlsHarness.decodeErrors(out).isEmpty(), "overrun: decodes clean");

        // Period 2's first audio segment starts before the Period (its
        // presentationTimeOffset 0.5 s into it): that sound is not played,
        // and the picture follows Period 1's with no hole.
        String early = withPto(p1, "audio", 0.5);
        Files.writeString(dir.resolve("early.mpd"), header("PT10S")
                + periodFrom("p0/m.mpd", "a", "PT0S", "PT6S", "p0/", false) + early + "</MPD>");
        Path outE = download("early.mpd", "early.mp4");
        List<Double> ve = HlsHarness.sorted(outE, "v:0");
        double gapE = 0;
        for (int i = 1; i < ve.size(); i++) {
            gapE = Math.max(gapE, ve.get(i) - ve.get(i - 1));
        }
        int v0e = HlsHarness.framesQuiet(listed(dir.resolve("p0"), "0"), "v:0");
        check(gapE < 0.07 && ve.size() == v0e + v1, "early: no hole in the picture at the join (" + gapE
                + " s, " + ve.size() + " frames)");
        int e0 = keptIn(dir.resolve("p0"), 6.0, 0, true);
        int e1 = keptIn(dir.resolve("p1"), 1e9, 0.5, false);
        int aE = HlsHarness.framesQuiet(outE, "a:0");
        check(aE == e0 + e1, "early: the sound before Period 2's start dropped (" + aE + " of " + (e0 + e1) + ")");
        List<Double> ae = HlsHarness.sorted(outE, "a:0");
        double want = (firstKept(dir.resolve("p1"), 0.5, false) - 0.5)
                - HlsHarness.firstPts(listed(dir.resolve("p1"), "0"), "v:0");
        double got = ae.get(e0) - ve.get(v0e);
        check(Math.abs(got - want) < 0.005, "early: Period 2's sound placed by its Period time (" + got + " vs "
                + want + ")");
        check(HlsHarness.decodeErrors(outE).isEmpty(), "early: decodes clean");
    }

    /**
     * A Period's text with a presentationTimeOffset of {@code seconds} on
     * the SegmentTemplate of its set of {@code contentType}.
     */
    static String withPto(String period, String contentType, double seconds) {
        int set = period.indexOf("contentType=\"" + contentType + "\"");
        int tmpl = period.indexOf("<SegmentTemplate", set);
        int ts = period.indexOf("timescale=\"", tmpl) + "timescale=\"".length();
        long timescale = Long.parseLong(period.substring(ts, period.indexOf('"', ts)));
        long ticks = Math.round(seconds * timescale);
        return period.substring(0, tmpl) + "<SegmentTemplate presentationTimeOffset=\"" + ticks + "\""
                + period.substring(tmpl + "<SegmentTemplate".length());
    }

    /**
     * A DASH fixture's audio frames inside a Period of {@code periodS}
     * starting {@code ptoS} into the media: by the frame's middle at both
     * ends; the file's first Period keeps a frame wholly within a frame
     * before its start (the AAC priming).
     */
    static int keptIn(Path d, double periodS, double ptoS, boolean first) throws Exception {
        int kept = 0;
        for (double t : HlsHarness.sorted(listed(d, "1"), "a:0")) {
            if (inPeriod(t - ptoS, periodS, first)) {
                kept++;
            }
        }
        return kept;
    }

    /** The first such frame's media time. */
    static double firstKept(Path d, double ptoS, boolean first) throws Exception {
        for (double t : HlsHarness.sorted(listed(d, "1"), "a:0")) {
            if (inPeriod(t - ptoS, 1e9, first)) {
                return t;
            }
        }
        return Double.NaN;
    }

    static boolean inPeriod(double periodS, double durationS, boolean first) {
        double frame = 1024 / 48000.0;
        if (periodS + frame / 2 >= durationS) {
            return false;
        }
        return !(periodS + frame / 2 < 0 && !(first && periodS >= -frame - 1e-6));
    }

    /**
     * avc3 / hev1 with empty sample-entry configs (BBC's live channels): the
     * parameter sets are only in the stream. Written as avc1 / hvc1 with the
     * sets read from the samples, every frame, a clean decode.
     */
    static void inbandParameterSets() throws Exception {
        Path d = dir.resolve("avc3");
        Files.createDirectories(d);
        HlsHarness.exec("ffmpeg", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=25",
                "-t", "8", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-g", "50",
                "-x264-params", "repeat-headers=1", "-f", "dash", "-seg_duration", "2", "-use_template", "1",
                "-use_timeline", "1", d.resolve("m.mpd").toString());
        Path hd = dir.resolve("hev1");
        Files.createDirectories(hd);
        HlsHarness.exec("ffmpeg", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=25",
                "-t", "8", "-c:v", "libx265", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-x265-params", "keyint=50:min-keyint=50:repeat-headers=1:log-level=error",
                "-f", "dash", "-seg_duration", "2", "-use_template", "1", "-use_timeline", "1",
                hd.resolve("m.mpd").toString());
        int refAvc = HlsHarness.framesQuiet(listed(d, "0"), "v:0");
        int refHevc = HlsHarness.framesQuiet(listed(hd, "0"), "v:0");
        emptyConfig(d.resolve("init-stream0.m4s"), "avcC", "avc1", "avc3");
        emptyConfig(hd.resolve("init-stream0.m4s"), "hvcC", "hvc1", "hev1");
        Files.writeString(d.resolve("m.mpd"), Files.readString(d.resolve("m.mpd")).replace("avc1.", "avc3."));
        Files.writeString(hd.resolve("m.mpd"), Files.readString(hd.resolve("m.mpd")).replace("hvc1.", "hev1."));
        for (Object[] c : new Object[][]{{"avc3", d, refAvc, "avc1", "h264"}, {"hev1", hd, refHevc, "hvc1", "hevc"}}) {
            String name = (String) c[0];
            Path out;
            try {
                out = download(name + "/m.mpd", name + ".mp4");
            } catch (Exception e) {
                check(false, name + ": downloaded (" + e + ")");
                continue;
            }
            int frames = HlsHarness.framesQuiet(out, "v:0");
            check(frames == (int) c[2], name + ": every frame with sets only in the stream (" + frames + " of "
                    + c[2] + ")");
            String tag = HlsHarness.probe(out, "v:0", "stream=codec_tag_string,width,height").trim();
            check(tag.contains((String) c[3]) && tag.contains("640") && tag.contains("360"),
                    name + ": written as " + c[3] + " with the SPS's size (" + tag + ")");
            check(HlsHarness.decodeErrors(out).isEmpty(), name + ": decodes clean");
        }
    }

    /**
     * An init section's codec config emptied (no parameter sets) and its
     * sample entry renamed, every enclosing box's size fixed.
     */
    static void emptyConfig(Path init, String config, String from, String to) throws IOException {
        byte[] b = Files.readAllBytes(init);
        int at = indexOf(b, config, 0) - 4;
        int oldSize = (int) u32(b, at);
        byte[] payload;
        if (config.equals("avcC")) {
            // version, profile, compatibility, level, 0xff (4-byte lengths), 0xe0 (no SPS), 0 PPS.
            payload = new byte[]{1, b[at + 9], b[at + 10], b[at + 11], (byte) 0xff, (byte) 0xe0, 0};
        } else {
            // The 22 bytes of the HEVC decoder configuration, then no arrays.
            payload = new byte[23];
            System.arraycopy(b, at + 8, payload, 0, 22);
            payload[22] = 0;
        }
        // FFmpeg may already write the in-band name (hev1).
        if (indexOfOrMinus(b, from) < 0) {
            from = to;
        }
        int newSize = 8 + payload.length;
        int delta = newSize - oldSize;
        String[] parents = {"moov", "trak", "mdia", "minf", "stbl", "stsd", from};
        byte[] out = new byte[b.length + delta];
        System.arraycopy(b, 0, out, 0, at);
        out[at] = (byte) (newSize >>> 24);
        out[at + 1] = (byte) (newSize >>> 16);
        out[at + 2] = (byte) (newSize >>> 8);
        out[at + 3] = (byte) newSize;
        System.arraycopy(b, at + 4, out, at + 4, 4);
        System.arraycopy(payload, 0, out, at + 8, payload.length);
        System.arraycopy(b, at + oldSize, out, at + newSize, b.length - at - oldSize);
        for (String p : parents) {
            int q = indexOf(out, p, 0) - 4;
            long size = u32(out, q) + delta;
            out[q] = (byte) (size >>> 24);
            out[q + 1] = (byte) (size >>> 16);
            out[q + 2] = (byte) (size >>> 8);
            out[q + 3] = (byte) size;
        }
        int e = indexOf(out, from, 0);
        byte[] t = to.getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(t, 0, out, e, 4);
        Files.write(init, out);
    }

    static int indexOfOrMinus(byte[] b, String type) {
        try {
            return indexOf(b, type, 0);
        } catch (IllegalStateException e) {
            return -1;
        }
    }

    static int indexOf(byte[] b, String type, int from) {
        byte[] t = type.getBytes(StandardCharsets.ISO_8859_1);
        for (int i = from; i + 4 <= b.length; i++) {
            if (b[i] == t[0] && b[i + 1] == t[1] && b[i + 2] == t[2] && b[i + 3] == t[3]) {
                return i;
            }
        }
        throw new IllegalStateException("no " + type);
    }

    static long u32(byte[] b, int off) {
        return ((b[off] & 0xFFL) << 24) | ((b[off + 1] & 0xFFL) << 16) | ((b[off + 2] & 0xFFL) << 8) | (b[off + 3] & 0xFFL);
    }

    /** Audio starting 100 ms after video keeps that offset. */
    static void avOffset() throws Exception {
        ff("-f lavfi -i testsrc2=size=640x360:rate=25 -itsoffset 0.1 -f lavfi -i sine=frequency=440:sample_rate=48000 -t 8"
                + " -c:v libx264 -preset ultrafast -pix_fmt yuv420p -g 50 -c:a aac -b:a 96k"
                + " -f dash -seg_duration 2 -use_template 1 -use_timeline 1 offset/m.mpd");
        Path out = download("offset/m.mpd", "offset.mp4");
        Path d = dir.resolve("offset");
        double refOff = HlsHarness.firstPts(listed(d, "1"), "a:0") - HlsHarness.firstPts(listed(d, "0"), "v:0");
        double off = HlsHarness.firstPts(out, "a:0") - HlsHarness.firstPts(out, "v:0");
        check(refOff > 0.05 && Math.abs(off - refOff) < 0.03, "offset: the audio's 100 ms kept (" + off
                + " vs the files' " + refOff + ")");
        // A presentationTimeOffset on the video (nomor: two frames of
        // composition delay): the video placed by its Period time, 80 ms
        // earlier against the sound.
        String text = Files.readString(d.resolve("m.mpd"));
        int a = text.indexOf("<Period");
        int b = text.indexOf("</Period>") + "</Period>".length();
        String period = withPto(text.substring(a, b), "video", 0.08);
        Files.writeString(d.resolve("pto.mpd"), text.substring(0, a) + period + text.substring(b));
        Path outP = download("offset/pto.mpd", "offset-pto.mp4");
        double offP = HlsHarness.firstPts(outP, "a:0") - HlsHarness.firstPts(outP, "v:0");
        check(Math.abs(offP - (refOff + 0.08)) < 0.02, "offset: the video's presentationTimeOffset subtracted ("
                + offP + " vs " + (refOff + 0.08) + ")");
    }

    /** A @duration template whose length rounds up to a segment that does not exist. */
    static void lastSegmentMissing() throws Exception {
        String text = Files.readString(dir.resolve("tmpl/m.mpd"));
        String longer = text.replace("mediaPresentationDuration=\"PT10.0S\"", "mediaPresentationDuration=\"PT10.5S\"");
        Files.writeString(dir.resolve("tmpl/longer.mpd"), longer);
        Path out = download("tmpl/longer.mpd", "longer.mp4");
        int ref = HlsHarness.framesQuiet(listed(dir.resolve("tmpl"), "0"), "v:0");
        check(HlsHarness.framesQuiet(out, "v:0") == ref, "template: a last segment that is not there ends the period ("
                + HlsHarness.framesQuiet(out, "v:0") + " of " + ref + ")");
    }

    static void refusals() throws Exception {
        String base = header("PT10S") + "<Period duration=\"PT10S\"><AdaptationSet contentType=\"video\" mimeType=\"video/mp4\">";
        String drm = base + "<ContentProtection schemeIdUri=\"urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed\"/>"
                + rep("v", "avc1.42c01e", 800000, 640, 360) + "</AdaptationSet></Period></MPD>";
        boolean refused = false;
        try {
            DashResolver.resolve(parse(drm), null, null);
        } catch (HlsUnsupportedException e) {
            refused = e.kind == HlsUnsupportedException.Kind.DRM;
        }
        check(refused, "refusal: Widevine only is DRM");
        String mixed = base + "<Representation id=\"p\" codecs=\"avc1.640028\" bandwidth=\"5000000\" width=\"1920\" height=\"1080\">"
                + WIDEVINE + "</Representation>"
                + rep("c", "avc1.42c01e", 800000, 640, 360) + "</AdaptationSet></Period></MPD>";
        check(DashResolver.resolve(parse(mixed), null, null).video.get(0).id.equals("c"),
                "refusal: a clear Representation beside a protected one is chosen");
        // A marker alone, or ClearKey, says nothing: the init section decides.
        String marker = base + "<ContentProtection schemeIdUri=\"urn:mpeg:dash:mp4protection:2011\" value=\"cenc\"/>"
                + "<ContentProtection schemeIdUri=\"urn:uuid:e2719d58-a985-b3c9-781a-b030af78d30e\"/>"
                + rep("m", "avc1.42c01e", 800000, 640, 360) + "</AdaptationSet></Period></MPD>";
        check(DashResolver.resolve(parse(marker), null, null).video.get(0).id.equals("m"),
                "refusal: an mp4protection marker and ClearKey are not DRM");
        String upper = base + "<ContentProtection schemeIdUri=\"URN:UUID:9A04F079-9840-4286-AB92-E65BE0885F95\"/>"
                + rep("v", "avc1.42c01e", 800000, 640, 360) + "</AdaptationSet></Period></MPD>";
        check(isDrm(upper), "refusal: PlayReady named in capitals is DRM");
        String onMpd = header("PT10S") + WIDEVINE
                + "<Period duration=\"PT10S\"><AdaptationSet contentType=\"video\" mimeType=\"video/mp4\">"
                + rep("v", "avc1.42c01e", 800000, 640, 360) + "</AdaptationSet></Period></MPD>";
        check(isDrm(onMpd), "refusal: DRM named on the MPD protects every Period");
        // A protected programme between clear ads: never the ads alone.
        String clear = "<AdaptationSet contentType=\"video\" mimeType=\"video/mp4\">" + rep("v", "avc1.42c01e", 800000, 640, 360)
                + "</AdaptationSet>" + audioSet("a", "en", "");
        String locked = "<AdaptationSet contentType=\"video\" mimeType=\"video/mp4\">" + WIDEVINE
                + rep("v", "avc1.42c01e", 800000, 640, 360) + "</AdaptationSet>"
                + audioSet("a", "en", WIDEVINE);
        String ads = header("PT30S") + "<Period id=\"ad\" duration=\"PT5S\">" + clear + "</Period>"
                + "<Period id=\"show\" duration=\"PT20S\">" + locked + "</Period>"
                + "<Period id=\"ad2\" duration=\"PT5S\">" + clear + "</Period></MPD>";
        check(isDrm(ads), "refusal: a protected programme between clear ads is DRM, not the ads alone");
        String half = header("PT10S") + "<Period duration=\"PT10S\"><AdaptationSet contentType=\"video\" mimeType=\"video/mp4\">"
                + WIDEVINE + rep("v", "avc1.42c01e", 800000, 640, 360) + "</AdaptationSet>" + audioSet("a", "en", "")
                + "</Period></MPD>";
        check(isDrm(half), "refusal: protected video beside clear sound is DRM");
        String hidden = header("PT10S") + "<Period duration=\"PT10S\">" + "<AdaptationSet contentType=\"video\" mimeType=\"video/mp4\">"
                + rep("v", "avc1.42c01e", 800000, 640, 360) + "</AdaptationSet>"
                + audioSet("a", "en", "<EssentialProperty schemeIdUri=\"urn:example:unknown\"/>") + "</Period></MPD>";
        check(refusedKind(hidden) == HlsUnsupportedException.Kind.UNSUPPORTED,
                "refusal: sound only behind an unknown property is refused, not dropped");
        // A live manifest ends the recording at the protected Period instead of refusing it.
        DashResolver.Choice liveChoice = DashResolver.resolve(parse(ads), null, null, true);
        check(liveChoice.endPeriod == 1 && liveChoice.video.get(0) != null && liveChoice.video.get(1) == null
                        && liveChoice.video.get(2) == null,
                "refusal: live, the recording ends where the protected Period starts");
        // An ad Period that lists no sound at all is still downloaded.
        String silentAd = header("PT15S") + "<Period id=\"ad\" duration=\"PT5S\"><AdaptationSet contentType=\"video\" mimeType=\"video/mp4\">"
                + rep("v", "avc1.42c01e", 800000, 640, 360) + "</AdaptationSet></Period>"
                + "<Period id=\"show\" duration=\"PT10S\">" + clear + "</Period></MPD>";
        check(refusedKind(silentAd) == null, "refusal: an ad Period with no sound listed is downloaded");
        // An enhancement layer is never the picture; Role main wins among sets.
        String layered = header("PT10S") + "<Period duration=\"PT10S\"><AdaptationSet contentType=\"video\" mimeType=\"video/mp4\">"
                + rep("base", "avc1.42c01e", 800000, 1280, 720)
                + "<Representation id=\"lcevc\" dependencyId=\"base\" codecs=\"lvc1\" bandwidth=\"3000000\" width=\"1920\" height=\"1080\"/>"
                + "</AdaptationSet></Period></MPD>";
        check(DashResolver.resolve(parse(layered), null, null).video.get(0).id.equals("base")
                        && DashResolver.resolve(parse(layered), "1920x1080", null).video.get(0).id.equals("base"),
                "refusal: a @dependencyId Representation is never chosen");
        String roles = header("PT10S") + "<Period duration=\"PT10S\">"
                + "<AdaptationSet id=\"s\" contentType=\"video\" mimeType=\"video/mp4\"><Role schemeIdUri=\"urn:mpeg:dash:role:2011\" value=\"sign\"/>"
                + rep("sign", "avc1.42c01e", 5000000, 1920, 1080) + "</AdaptationSet>"
                + "<AdaptationSet id=\"m\" contentType=\"video\" mimeType=\"video/mp4\"><Role schemeIdUri=\"urn:mpeg:dash:role:2011\" value=\"main\"/>"
                + rep("main", "avc1.42c01e", 800000, 1280, 720) + "</AdaptationSet></Period></MPD>";
        check(DashResolver.resolve(parse(roles), null, null).video.get(0).id.equals("main"),
                "refusal: the Role main set is the picture, not a higher sign-language one");
        // Every system but ClearKey and the common id is DRM (Marlin here).
        check(isDrm(base + "<ContentProtection schemeIdUri=\"urn:uuid:5e629af5-38da-4063-8977-97ffbd9902d4\"/>"
                        + rep("v", "avc1.42c01e", 800000, 640, 360) + "</AdaptationSet></Period></MPD>"),
                "refusal: Marlin is DRM, not only the three big systems");
        check(!isDrm(base + "<ContentProtection schemeIdUri=\"urn:uuid:1077efec-c0b2-4d02-ace3-3c1e52e2fb4b\"/>"
                        + rep("v", "avc1.42c01e", 800000, 640, 360) + "</AdaptationSet></Period></MPD>"),
                "refusal: the common system id is not DRM");
        // An MPD definition (@refId) applies only where a set names it by @ref.
        String defined = header("PT20S") + "<ContentProtection refId=\"w\" schemeIdUri=\"urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed\"/>";
        String adPeriod = "<Period id=\"ad\" duration=\"PT5S\">" + clearSets() + "</Period>";
        check(refusedKind(defined + adPeriod + "</MPD>") == null,
                "refusal: an MPD @refId definition nothing names protects nothing");
        check(isDrm(defined + adPeriod + "<Period id=\"show\" duration=\"PT15S\"><AdaptationSet contentType=\"video\" mimeType=\"video/mp4\">"
                        + "<ContentProtection ref=\"w\"/>" + rep("v", "avc1.42c01e", 800000, 640, 360) + "</AdaptationSet>"
                        + audioSet("a", "en", "") + "</Period></MPD>"),
                "refusal: a set naming the MPD's Widevine by @ref is DRM");
        // The codecs say the kind: mp4a under video/mp4 is sound, stpp is never video.
        DashResolver.Choice kinds = DashResolver.resolve(parse(header("PT10S") + "<Period duration=\"PT10S\">"
                + "<AdaptationSet id=\"v\" mimeType=\"video/mp4\">" + rep("v", "avc1.42c01e", 800000, 640, 360) + "</AdaptationSet>"
                + "<AdaptationSet id=\"s\" mimeType=\"video/mp4\" lang=\"en\"><Representation id=\"snd\" codecs=\"mp4a.40.2\" bandwidth=\"96000\"/></AdaptationSet>"
                + "<AdaptationSet id=\"t\" mimeType=\"application/mp4\"><Representation id=\"sub\" codecs=\"stpp\" bandwidth=\"9000000\" width=\"1920\" height=\"1080\"/></AdaptationSet>"
                + "</Period></MPD>"), null, "en");
        check(kinds.video.get(0).id.equals("v") && kinds.audio != null && kinds.audio.get(0).id.equals("snd"),
                "refusal: mp4a under video/mp4 is the sound, stpp is never the picture");
        // A protected main set is never swapped for a clear alternate.
        check(isDrm(header("PT10S") + "<Period duration=\"PT10S\">"
                        + "<AdaptationSet id=\"m\" contentType=\"video\" mimeType=\"video/mp4\"><Role schemeIdUri=\"urn:mpeg:dash:role:2011\" value=\"main\"/>"
                        + WIDEVINE + rep("main", "avc1.42c01e", 800000, 1280, 720) + "</AdaptationSet>"
                        + "<AdaptationSet id=\"s\" contentType=\"video\" mimeType=\"video/mp4\"><Role schemeIdUri=\"urn:mpeg:dash:role:2011\" value=\"sign\"/>"
                        + rep("sign", "avc1.42c01e", 800000, 640, 360) + "</AdaptationSet></Period></MPD>"),
                "refusal: a protected main set is DRM, not the clear sign-language set");
        // A Role of another scheme is not the DASH role.
        check(DashResolver.resolve(parse(header("PT10S") + "<Period duration=\"PT10S\">"
                        + "<AdaptationSet id=\"x\" contentType=\"video\" mimeType=\"video/mp4\"><Role schemeIdUri=\"urn:example:roles\" value=\"main\"/>"
                        + rep("x", "avc1.42c01e", 500000, 640, 360) + "</AdaptationSet>"
                        + "<AdaptationSet id=\"y\" contentType=\"video\" mimeType=\"video/mp4\">"
                        + rep("y", "avc1.42c01e", 900000, 1280, 720) + "</AdaptationSet></Period></MPD>"), null, null)
                        .video.get(0).id.equals("y"),
                "refusal: a Role of another scheme does not make a set main");
        // The init section's pssh: Widevine is DRM, ClearKey is a missing key.
        check(HlsRemuxer.isDrmSystem(new DrmInitData(new DrmInitData.SchemeData(
                        UUID.fromString("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"), "video/mp4", new byte[]{1})))
                        && !HlsRemuxer.isDrmSystem(new DrmInitData(new DrmInitData.SchemeData(
                        UUID.fromString("e2719d58-a985-b3c9-781a-b030af78d30e"), "video/mp4", new byte[]{1})))
                        && !HlsRemuxer.isDrmSystem(null),
                "refusal: an init section's Widevine pssh is DRM, ClearKey's is not");
        boolean doctype = false;
        try {
            parse("<?xml version=\"1.0\"?><!DOCTYPE MPD [<!ENTITY x \"y\">]>" + header("PT1S") + "</MPD>");
        } catch (IOException e) {
            doctype = true;
        }
        check(doctype, "refusal: a DOCTYPE");
        check(parse(header("PT10S").replace("type=\"static\"", "type=\"dynamic\"") + "</MPD>").dynamic,
                "refusal: a live manifest is told apart");
    }

    /** BaseURL at every level, relative and absolute, a token query kept. */
    static void baseUrls() throws Exception {
        String mpd = header("PT4S") + "<BaseURL>http://cdn.example/root/</BaseURL>"
                + "<Period duration=\"PT4S\"><BaseURL>p/</BaseURL><AdaptationSet contentType=\"video\" mimeType=\"video/mp4\">"
                + "<BaseURL>video/?token=abc</BaseURL>"
                + "<SegmentTemplate media=\"s$Number$.m4s?token=abc\" initialization=\"init.mp4?token=abc\" duration=\"2\" startNumber=\"7\"/>"
                + rep("v", "avc1.42c01e", 800000, 640, 360) + "</AdaptationSet></Period></MPD>";
        DashManifest m = parse(mpd);
        DashManifest.Addressing a = DashManifest.addressing(m.periods.get(0).sets.get(0).representations.get(0));
        check(a.segments.get(0).url.equals("http://cdn.example/root/p/video/s7.m4s?token=abc"),
                "base URL: nested, resolved, the number from startNumber (" + a.segments.get(0).url + ")");
        check(a.segments.size() == 2 && a.initUrl.equals("http://cdn.example/root/p/video/init.mp4?token=abc"),
                "base URL: the init section and the segment count");
        String width = "<Representation id=\"r1\" bandwidth=\"1\"><SegmentTemplate media=\"$RepresentationID$/$Number%05d$-$Time$-$$.m4s\" duration=\"1\"/></Representation>";
        DashManifest w = parse(header("PT1S") + "<Period duration=\"PT1S\"><AdaptationSet contentType=\"video\">" + width
                + "</AdaptationSet></Period></MPD>");
        String u = DashManifest.addressing(w.periods.get(0).sets.get(0).representations.get(0)).segments.get(0).url;
        check(u.endsWith("/r1/00001-0-$.m4s"), "template: identifiers, a width and $$ (" + u + ")");
    }

    /** A trick-play set, and a set of thumbnail images, are never the video. */
    static void trickPlay() throws Exception {
        String mpd = header("PT10S") + "<Period duration=\"PT10S\">"
                + "<AdaptationSet id=\"t\" contentType=\"video\" mimeType=\"video/mp4\">"
                + "<EssentialProperty schemeIdUri=\"http://dashif.org/guidelines/trickmode\" value=\"1\"/>"
                + rep("trick", "avc1.42c01e", 9000000, 640, 360) + "</AdaptationSet>"
                + "<AdaptationSet id=\"i\" contentType=\"image\" mimeType=\"image/jpeg\">"
                + rep("thumbs", "jpeg", 9900000, 640, 360) + "</AdaptationSet>"
                + "<AdaptationSet id=\"u\" contentType=\"video\" mimeType=\"video/mp4\">"
                + "<EssentialProperty schemeIdUri=\"urn:example:unknown\"/>" + rep("unknown", "avc1.42c01e", 9500000, 640, 360)
                + "</AdaptationSet><AdaptationSet id=\"v\" contentType=\"video\" mimeType=\"video/mp4\">"
                + rep("main", "avc1.42c01e", 800000, 640, 360) + "</AdaptationSet></Period></MPD>";
        check(DashResolver.resolve(parse(mpd), null, null).video.get(0).id.equals("main"),
                "trick play: not chosen, nor images, nor an unknown essential property");
    }

    /**
     * SegmentTimeline duration patterns (urn:mpeg:dash:pattern:2024, the
     * livesim2 shape): AAC frames of 1024 at 48 kHz do not divide a 2 s
     * video segment, so the sound's segments follow a cycle.
     */
    static void patterns() throws Exception {
        long[] pat = {96256, 96256, 95232};
        String set = "<AdaptationSet contentType=\"audio\" mimeType=\"audio/mp4\" lang=\"en\">"
                + "<EssentialProperty schemeIdUri=\"urn:mpeg:dash:pattern:2024\"/>"
                + "<SegmentTemplate timescale=\"48000\" startNumber=\"1\" media=\"a$Number$_$Time$.m4s\" initialization=\"ai.mp4\">"
                + "<SegmentTimeline><Pattern id=\"1\"><P d=\"96256\" r=\"1\"/><P d=\"95232\"/></Pattern>";
        String mpd = header("PT16S") + "<Period duration=\"PT16S\"><AdaptationSet contentType=\"video\" mimeType=\"video/mp4\">"
                + "<SegmentTemplate timescale=\"1000\" duration=\"2000\" media=\"v$Number$.m4s\" initialization=\"vi.mp4\"/>"
                + rep("v", "avc1.42c01e", 800000, 640, 360) + "</AdaptationSet>"
                + set + "<S t=\"0\" r=\"7\" p=\"1\" pE=\"1\"/></SegmentTimeline></SegmentTemplate>"
                + "<Representation id=\"a\" codecs=\"mp4a.40.2\" bandwidth=\"96000\"/></AdaptationSet></Period></MPD>";
        DashResolver.Choice c = DashResolver.resolve(parse(mpd), null, "en");
        check(c.audio != null && c.audio.get(0) != null, "pattern: the set is read, not skipped as unknown");
        DashManifest.Addressing a = DashManifest.addressing(c.audio.get(0));
        boolean ok = a.segments.size() == 8;
        long t = 0;
        for (int k = 0; ok && k < 8; k++) {
            long d = pat[(1 + k) % 3];
            DashManifest.Seg g = a.segments.get(k);
            ok = g.url.endsWith("/a" + (k + 1) + "_" + t + ".m4s") && Math.abs(g.durationUs - d * 1_000_000 / 48000) <= 1;
            t += d;
        }
        check(ok, "pattern: each segment lasts its pattern entry from pE, numbered and timed (" + a.segments.size() + ")");
        // r = -1 to the Period's end: the segments that start before it.
        String open = mpd.replace("<S t=\"0\" r=\"7\" p=\"1\" pE=\"1\"/>", "<S t=\"0\" r=\"-1\" p=\"1\"/>");
        DashManifest.Addressing b = DashManifest.addressing(DashResolver.resolve(parse(open), null, "en").audio.get(0));
        long end = 0;
        for (DashManifest.Seg g : b.segments) {
            end = Math.max(end, g.startUs);
        }
        check(b.segments.size() == 8 && end < 16_000_000, "pattern: an open S repeats to the Period's end ("
                + b.segments.size() + ")");
        // Live, an hour in: only the newest segments, still in phase.
        String live = header("PT1S").replace("type=\"static\"", "type=\"dynamic\" availabilityStartTime=\"2020-01-01T00:00:00Z\"")
                .replace(" mediaPresentationDuration=\"PT1S\"", "")
                + "<Period id=\"p\" start=\"PT0S\">" + set + "<S t=\"0\" r=\"-1\" p=\"1\"/></SegmentTimeline></SegmentTemplate>"
                + "<Representation id=\"a\" codecs=\"mp4a.40.2\" bandwidth=\"96000\"/></AdaptationSet></Period></MPD>";
        DashManifest lm = parse(live);
        DashManifest.Addressing l = DashManifest.addressing(lm.periods.get(0).sets.get(0).representations.get(0),
                3601_000_000L, -1);
        boolean phase = !l.segments.isEmpty();
        long cycle = pat[0] + pat[1] + pat[2];
        for (int k = 1; phase && k < l.segments.size(); k++) {
            DashManifest.Seg prev = l.segments.get(k - 1);
            DashManifest.Seg g = l.segments.get(k);
            String u = g.url.substring(g.url.lastIndexOf("/a") + 2, g.url.length() - 4);
            long n = Long.parseLong(u.substring(0, u.indexOf('_'))) - 1;
            long time = Long.parseLong(u.substring(u.indexOf('_') + 1));
            long expect = (n / 3) * cycle + (n % 3 >= 1 ? pat[0] : 0) + (n % 3 >= 2 ? pat[1] : 0);
            phase = time == expect && Math.abs(g.startUs - prev.startUs - prev.durationUs) <= 1;
        }
        DashManifest.Seg last = l.segments.get(l.segments.size() - 1);
        check(phase && l.segments.size() <= 120 && last.startUs + last.durationUs <= 3600_000_000L
                        && last.startUs + last.durationUs > 3600_000_000L - 2_100_000,
                "pattern: live, the newest segments up to now, in phase (" + l.segments.size() + ", ends "
                        + (last.startUs + last.durationUs) + ")");
        boolean unknownPattern = false;
        try {
            DashManifest.addressing(DashResolver.resolve(parse(mpd.replace("p=\"1\" pE", "p=\"9\" pE")), null, "en").audio.get(0));
        } catch (IOException e) {
            unknownPattern = true;
        }
        check(unknownPattern, "pattern: an S naming a Pattern that is not there is an error");
    }

    /** Annex I URL parameters: the manifest URL's query passed on to every segment (livesim2's annexI). */
    static void urlParams() throws Exception {
        String prop = "<EssentialProperty schemeIdUri=\"urn:mpeg:dash:urlparam:2014\" xmlns:up=\"urn:mpeg:dash:schema:urlparam:2014\">"
                + "<up:UrlQueryInfo queryTemplate=\"$querypart$\" useMPDUrlQuery=\"true\"/></EssentialProperty>";
        String mpd = header("PT4S") + "<Period duration=\"PT4S\"><AdaptationSet contentType=\"video\" mimeType=\"video/mp4\">" + prop
                + "<SegmentTemplate timescale=\"1000\" duration=\"2000\" media=\"v$Number$.m4s?x=1\" initialization=\"vi.mp4\"/>"
                + rep("v", "avc1.42c01e", 800000, 640, 360) + "</AdaptationSet></Period></MPD>";
        DashManifest m = DashManifest.parse(mpd.getBytes(StandardCharsets.UTF_8),
                HttpUrl.parse("http://x/live/m.mpd?token=abc&id=7"));
        DashManifest.Addressing a = DashManifest.addressing(DashResolver.resolve(m, null, null).video.get(0));
        check(a.initUrl.equals("http://x/live/vi.mp4?token=abc&id=7")
                        && a.segments.get(0).url.equals("http://x/live/v1.m4s?x=1&token=abc&id=7"),
                "urlparam: the manifest's query goes on every segment URL (" + a.initUrl + ", " + a.segments.get(0).url + ")");
        String named = mpd.replace("queryTemplate=\"$querypart$\"", "queryTemplate=\"token=$query:token$\"");
        check(refusedKind(named) == HlsUnsupportedException.Kind.UNSUPPORTED,
                "urlparam: a template of named parameters stays unknown, refused");
    }

    // ---------------------------------------------------------------- helpers

    /**
     * The download against the frames of the files the manifest lists (an
     * init section and its segments joined, or the one file), and against
     * FFmpeg 9.1's own reading of the manifest.
     */
    static void compare(String name, String manifest, String ffmpeg) throws Exception {
        Path out = download(manifest, name.replace(' ', '_').replace('+', '_') + ".mp4");
        Path d = dir.resolve(manifest).getParent();
        Path v = listed(d, "0");
        Path a = listed(d, "1");
        int vRef = HlsHarness.framesQuiet(v, "v:0");
        int aRef = HlsHarness.framesQuiet(a, "a:0");
        int vOut = HlsHarness.framesQuiet(out, "v:0");
        int aOut = HlsHarness.framesQuiet(out, "a:0");
        check(vOut > 0 && vOut == vRef, name + ": every video frame (" + vOut + " of " + vRef + ")");
        check(aOut > 0 && aOut == aRef, name + ": every audio frame (" + aOut + " of " + aRef + ")");
        double off = HlsHarness.firstPts(out, "a:0") - HlsHarness.firstPts(out, "v:0");
        double refOff = HlsHarness.firstPts(a, "a:0") - HlsHarness.firstPts(v, "v:0");
        check(Math.abs(off - refOff) < 0.03, name + ": A/V offset " + off + " (the files' " + refOff + ")");
        check(HlsHarness.decodeErrors(out).isEmpty(), name + ": decodes clean");
        // FFmpeg 9.1's own reading of the same manifest (its dash demuxer).
        Path ff = dir.resolve("ff91-" + out.getFileName());
        int vFf = -1;
        int aFf = -1;
        try {
            // Bounded: FFmpeg 6.1 hung on a SegmentList of byte ranges.
            HlsHarness.exec("timeout", "120", "ffmpeg", "-loglevel", "error", "-y", "-i",
                    dir.resolve(manifest).toString(), "-map", "0:v:0", "-map", "0:a:0", "-c", "copy", ff.toString());
            vFf = HlsHarness.framesQuiet(ff, "v:0");
            aFf = HlsHarness.framesQuiet(ff, "a:0");
        } catch (IOException e) {
            System.out.println("     (FFmpeg 9.1 could not read " + manifest + ": " + e.getMessage().trim() + ")");
        }
        boolean misreads = "ffmpeg misreads".equals(ffmpeg);
        check(misreads ? vOut > vFf && aOut > aFf && vFf >= 0 : vOut == vFf && aOut == aFf,
                name + ": " + (misreads ? "more than FFmpeg 9.1 reads from the manifest, which misreads it"
                        : "the frames FFmpeg 9.1 reads from the manifest")
                        + " (video " + vOut + " of " + vFf + ", audio " + aOut + " of " + aFf + ")");
    }

    /**
     * One stream's listed media as one file: FFmpeg's single file, else its
     * init section and the chunks the manifest's stated length covers (the
     * dash muxer can write a last audio chunk past it).
     */
    static Path listed(Path d, String stream) throws IOException {
        Path single = d.resolve("m-stream" + stream + ".mp4");
        if (Files.exists(single)) {
            return single;
        }
        Path out = d.resolve("listed-" + stream + ".mp4");
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        all.write(Files.readAllBytes(d.resolve("init-stream" + stream + ".m4s")));
        String mpd = Files.readString(d.resolve("m.mpd"));
        int chunks = mpd.contains("<SegmentTimeline>") || mpd.contains("<SegmentURL") ? Integer.MAX_VALUE : 5;
        for (int i = 1; i <= chunks; i++) {
            Path c = d.resolve(String.format("chunk-stream%s-%05d.m4s", stream, i));
            if (!Files.exists(c)) {
                break;
            }
            all.write(Files.readAllBytes(c));
        }
        Files.write(out, all.toByteArray());
        return out;
    }

    static void sameAsFiles(String name, Path out, Path v, Path a) throws Exception {
        check(HlsHarness.framesQuiet(out, "v:0") == HlsHarness.framesQuiet(v, "v:0"), name + ": every video frame");
        check(HlsHarness.framesQuiet(out, "a:0") == HlsHarness.framesQuiet(a, "a:0"), name + ": every audio frame");
        check(HlsHarness.decodeErrors(out).isEmpty(), name + ": decodes clean");
    }

    /** The last segment download's result (null after a file merge). */
    static HlsDownloader.Result lastResult;

    /** The harness's download of a manifest: parse, choose, plan, download. */
    static Path download(String manifest, String name) throws Exception {
        lastResult = null;
        HlsDownloader d = HlsHarness.downloader();
        HlsDownloader.Document doc = d.fetchDocument(HlsHarness.base + "dash/" + manifest);
        DashManifest m = DashManifest.parse(doc.bytes, doc.url);
        DashResolver.Choice c = DashResolver.resolve(m, null, "en");
        DashLoader.Plan plan = new DashLoader(d).plan(m, c);
        Path out = dir.resolve(name);
        if (plan.files()) {
            new TrackMerger(client(), headers()).merge(plan.videoFile, plan.audioFile, out.toFile(), null);
        } else if (plan.video != null && plan.audio != null) {
            lastResult = d.downloadPair(plan.video, plan.audio, out.toFile(), null);
        } else {
            lastResult = d.download(plan.video != null ? plan.video : plan.audio, out.toFile(), null);
        }
        return out;
    }

    static DashManifest manifest(String path) throws Exception {
        HlsDownloader.Document doc = HlsHarness.downloader().fetchDocument(HlsHarness.base + "dash/" + path);
        return DashManifest.parse(doc.bytes, doc.url);
    }

    static String clearSets() {
        return "<AdaptationSet contentType=\"video\" mimeType=\"video/mp4\">" + rep("v", "avc1.42c01e", 800000, 640, 360)
                + "</AdaptationSet>" + audioSet("a", "en", "");
    }

    static final String WIDEVINE = "<ContentProtection schemeIdUri=\"urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed\"/>";

    static boolean isDrm(String mpd) throws IOException {
        return refusedKind(mpd) == HlsUnsupportedException.Kind.DRM;
    }

    /** The kind the resolver refuses a manifest with, or null when it resolves. */
    static HlsUnsupportedException.Kind refusedKind(String mpd) throws IOException {
        try {
            DashResolver.resolve(parse(mpd), null, null);
            return null;
        } catch (HlsUnsupportedException e) {
            return e.kind;
        }
    }

    static DashManifest parse(String text) throws IOException {
        return DashManifest.parse(text.getBytes(StandardCharsets.UTF_8), HttpUrl.parse("http://x/m.mpd"));
    }

    static String pick(DashManifest m, String size) throws Exception {
        return DashResolver.resolve(m, size, null).video.get(0).id;
    }

    static String header(String duration) {
        return "<?xml version=\"1.0\"?><MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"static\""
                + " mediaPresentationDuration=\"" + duration + "\">";
    }

    static String rep(String id, String codecs, long bw, int w, int h) {
        return "<Representation id=\"" + id + "\" codecs=\"" + codecs + "\" bandwidth=\"" + bw + "\" width=\"" + w
                + "\" height=\"" + h + "\"/>";
    }

    static String audioSet(String id, String lang, String role) {
        return "<AdaptationSet id=\"" + id + "\" contentType=\"audio\" mimeType=\"audio/mp4\" lang=\"" + lang + "\">" + role
                + "<Representation id=\"" + id + "a\" codecs=\"mp4a.40.2\" bandwidth=\"96000\"/></AdaptationSet>";
    }

    static String period(String id, String start, String duration, String video, String audio) {
        return "<Period id=\"" + id + "\" start=\"" + start + "\" duration=\"" + duration + "\">"
                + "<AdaptationSet id=\"0\" contentType=\"video\" mimeType=\"video/mp4\">"
                + "<Representation id=\"v\" codecs=\"avc1.42c01e\" bandwidth=\"900000\" width=\"640\" height=\"360\">"
                + video + "</Representation></AdaptationSet>"
                + "<AdaptationSet id=\"1\" contentType=\"audio\" mimeType=\"audio/mp4\">"
                + "<Representation id=\"a\" codecs=\"mp4a.40.2\" bandwidth=\"96000\">" + audio
                + "</Representation></AdaptationSet></Period>";
    }

    /**
     * The Period of one of FFmpeg's manifests, renamed, moved, its segment
     * URLs under {@code prefix}; {@code swap} puts the audio set first (ids
     * that move between periods).
     */
    static String periodFrom(String mpd, String id, String start, String duration, String prefix, boolean swap)
            throws IOException {
        String t = Files.readString(dir.resolve(mpd));
        int a = t.indexOf("<Period");
        int b = t.indexOf("</Period>") + "</Period>".length();
        String p = t.substring(a, b);
        p = p.replaceFirst("<Period[^>]*>", "<Period id=\"" + id + "\" start=\"" + start + "\" duration=\"" + duration + "\">");
        p = p.replace("initialization=\"", "initialization=\"" + prefix).replace("media=\"", "media=\"" + prefix);
        if (swap) {
            int v0 = p.indexOf("<AdaptationSet");
            int v1 = p.indexOf("</AdaptationSet>") + "</AdaptationSet>".length();
            String video = p.substring(v0, v1);
            int a1 = p.indexOf("</AdaptationSet>", v1) + "</AdaptationSet>".length();
            String audio = p.substring(v1, a1);
            p = p.substring(0, v0) + audio + video + p.substring(a1);
        }
        return p;
    }

    /** The first top-level sidx of a file: {offset, size}. */
    static long[] sidxRange(Path f) throws IOException {
        byte[] b = Files.readAllBytes(f);
        long p = 0;
        while (p + 8 <= b.length) {
            long size = ((b[(int) p] & 0xFFL) << 24) | ((b[(int) p + 1] & 0xFFL) << 16)
                    | ((b[(int) p + 2] & 0xFFL) << 8) | (b[(int) p + 3] & 0xFFL);
            String t = new String(b, (int) p + 4, 4, StandardCharsets.ISO_8859_1);
            if (t.equals("sidx")) {
                return new long[]{p, size};
            }
            if (size < 8) break;
            p += size;
        }
        throw new IOException("no sidx in " + f);
    }

    static void ff(String args) throws Exception {
        String[] parts = args.split(" ");
        String out = parts[parts.length - 1];
        Files.createDirectories(dir.resolve(out).getParent());
        parts[parts.length - 1] = dir.resolve(out).toString();
        String[] cmd = new String[parts.length + 4];
        cmd[0] = "ffmpeg";
        cmd[1] = "-loglevel";
        cmd[2] = "error";
        cmd[3] = "-y";
        System.arraycopy(parts, 0, cmd, 4, parts.length);
        HlsHarness.exec(cmd);
    }

    static OkHttpClient client() {
        return new OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).callTimeout(60, TimeUnit.SECONDS).build();
    }

    static Map<String, String> headers() {
        return new HashMap<>(Map.of("User-Agent", "harness"));
    }


    // ------------------------------------------------------------------ live

    /** The live reader's rules that need no server: numbering, window, identity. */
    static void liveUnits() throws Exception {
        String astIso = "2026-01-01T00:00:00Z";
        long ast = Instant.parse(astIso).toEpochMilli();
        String tmpl = "<SegmentTemplate timescale=\"1000\" duration=\"2000\" startNumber=\"1\""
                + " media=\"$RepresentationID$/$Number$.m4s?tok=%s\" initialization=\"$RepresentationID$/i.mp4?tok=%s\"/>";
        BiFunction<String, String, String> mpd = (periods, extra) ->
                "<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"dynamic\" availabilityStartTime=\"" + astIso
                        + "\" minimumUpdatePeriod=\"PT2S\"" + extra + ">" + periods + "</MPD>";
        BiFunction<String, String, String> period = (id, start) ->
                "<Period id=\"" + id + "\" start=\"" + start + "\"><AdaptationSet id=\"0\" contentType=\"video\""
                        + " mimeType=\"video/mp4\">" + tmpl + "<Representation id=\"v\" codecs=\"avc1.42c01e\""
                        + " bandwidth=\"900000\" width=\"640\" height=\"360\"/></AdaptationSet></Period>";
        // Ten days in, no timeShiftBufferDepth: only the newest, all ended.
        long nowUs = 10L * 86_400_000_000L;
        DashManifest open = parse(mpd.apply(period.apply("p0", "PT0S").replace("%s", "a"), ""));
        DashManifest.Addressing a = DashManifest.addressing(open.periods.get(0).sets.get(0).representations.get(0),
                nowUs, -1);
        DashManifest.Seg last = a.segments.get(a.segments.size() - 1);
        check(a.segments.size() == 120 && last.startUs + last.durationUs <= nowUs - 1_000_000
                        && last.startUs + last.durationUs > nowUs - 3_000_000,
                "live units: an infinite window lists the newest 120, the last one ended (" + a.segments.size() + ")");
        check(last.url.contains("/" + (1 + (last.startUs / 2_000_000)) + ".m4s"),
                "live units: numbers run from startNumber across ten days (" + last.url + ")");
        // timeShiftBufferDepth bounds it.
        DashManifest shifted = parse(mpd.apply(period.apply("p0", "PT0S").replace("%s", "a"),
                " timeShiftBufferDepth=\"PT10S\""));
        int shiftedCount = DashManifest.addressing(shifted.periods.get(0).sets.get(0).representations.get(0),
                nowUs, shifted.timeShiftBufferDepthUs).segments.size();
        check(shiftedCount == 5, "live units: a 10 s time shift lists 5 segments (" + shiftedCount + ")");
        // A period that has not begun lists nothing; one shortened lists nothing past its end.
        DashManifest future = parse(mpd.apply(period.apply("p0", "PT864000S").replace("%s", "a"), ""));
        check(DashManifest.addressing(future.periods.get(0).sets.get(0).representations.get(0), nowUs, -1)
                .segments.isEmpty(), "live units: a period not begun yet lists nothing");
        DashManifest shortened = parse(mpd.apply(period.apply("p0", "PT0S").replace("%s", "a")
                .replace("start=\"PT0S\"", "start=\"PT0S\" duration=\"PT863990S\""), ""));
        DashManifest.Addressing sa = DashManifest.addressing(shortened.periods.get(0).sets.get(0).representations.get(0),
                nowUs, -1);
        DashManifest.Seg sl = sa.segments.get(sa.segments.size() - 1);
        check(sl.startUs + sl.durationUs <= 863_990_000_000L,
                "live units: a shortened period lists nothing past its new end");
        // An open timeline (r=-1) repeats up to now.
        String tl = "<SegmentTemplate timescale=\"1000\" startNumber=\"7\" media=\"$Time$.m4s\"><SegmentTimeline>"
                + "<S t=\"0\" d=\"2000\" r=\"-1\"/></SegmentTimeline></SegmentTemplate>";
        DashManifest openTl = parse(mpd.apply("<Period id=\"p\" start=\"PT0S\"><AdaptationSet contentType=\"video\""
                + " mimeType=\"video/mp4\">" + tl + "<Representation id=\"v\" codecs=\"avc1.42c01e\" bandwidth=\"1\""
                + " width=\"640\" height=\"360\"/></AdaptationSet></Period>", ""));
        DashManifest.Addressing ta = DashManifest.addressing(openTl.periods.get(0).sets.get(0).representations.get(0),
                20_500_000, -1);
        check(ta.segments.size() == 9 && ta.segments.get(8).url.endsWith("/16000.m4s"),
                "live units: an open timeline repeats up to now (" + ta.segments.size() + ")");

        // An open timeline at 10 MHz, 57 years after an epoch start: no overflow.
        String tl10 = "<SegmentTemplate timescale=\"10000000\" media=\"$Time$.m4s\"><SegmentTimeline>"
                + "<S t=\"%d\" d=\"20000000\" r=\"-1\"/></SegmentTimeline></SegmentTemplate>";
        long epochNowUs = 1_798_000_000L * 1_000_000L;
        long t10 = (epochNowUs / 1_000_000 - 100) * 10_000_000L;
        DashManifest epochTl = parse(("<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"dynamic\""
                + " availabilityStartTime=\"1970-01-01T00:00:00Z\" minimumUpdatePeriod=\"PT2S\">"
                + "<Period id=\"p\" start=\"PT0S\"><AdaptationSet contentType=\"video\" mimeType=\"video/mp4\">"
                + String.format(tl10, t10) + "<Representation id=\"v\" codecs=\"avc1.42c01e\" bandwidth=\"1\""
                + " width=\"640\" height=\"360\"/></AdaptationSet></Period></MPD>"));
        DashManifest.Addressing ea = DashManifest.addressing(epochTl.periods.get(0).sets.get(0).representations.get(0),
                epochNowUs, -1);
        DashManifest.Seg eLast = ea.segments.isEmpty() ? null : ea.segments.get(ea.segments.size() - 1);
        check(ea.segments.size() == 49 && eLast != null && eLast.startUs + eLast.durationUs <= epochNowUs - 1_000_000
                        && eLast.startUs + eLast.durationUs > epochNowUs - 3_000_000,
                "live units: an epoch open timeline at 10 MHz repeats up to now (" + ea.segments.size() + ")");

        // Periods keep their number when the ones before slide out; URLs re-signed do not rename segments.
        HlsDownloader d = HlsHarness.downloader();
        DashLoader loader = new DashLoader(d);
        DashLoader.Live st = new DashLoader.Live();
        st.nowUs = 30_000_000;
        DashManifest m1 = parse(mpd.apply(period.apply("p0", "PT0S").replace("%s", "one")
                + period.apply("p1", "PT20S").replace("%s", "one"), ""));
        DashManifest m2 = parse(mpd.apply(period.apply("p1", "PT20S").replace("%s", "two")
                + period.apply("p2", "PT40S").replace("%s", "two"), ""));
        DashResolver.Choice c1 = DashResolver.resolve(m1, null, null);
        HlsMediaPlaylist l1 = loader.livePlaylist(m1, c1.video, st, 0);
        st.nowUs = 50_000_000;
        DashResolver.Choice c2 = DashResolver.resolve(m2, null, null);
        HlsMediaPlaylist l2 = loader.livePlaylist(m2, c2.video, st, 0);
        HlsMediaPlaylist.Segment p1a = null;
        HlsMediaPlaylist.Segment p1b = null;
        for (HlsMediaPlaylist.Segment g : l1.segments) {
            if (g.startUs == 22_000_000) p1a = g;
        }
        for (HlsMediaPlaylist.Segment g : l2.segments) {
            if (g.startUs == 22_000_000) p1b = g;
        }
        check(p1a != null && p1b != null && p1a.discontinuitySequence == p1b.discontinuitySequence
                        && p1a.discontinuitySequence == 1,
                "live units: a Period keeps its number when the one before slides out");
        check(p1a != null && p1b != null && !p1a.uri.equals(p1b.uri) && p1a.id.equals(p1b.id),
                "live units: a re-signed URL is the same segment (" + (p1a != null ? p1a.id : null) + ")");
        int lastSeq = l2.segments.get(l2.segments.size() - 1).discontinuitySequence;
        check(lastSeq == 2, "live units: the next Period takes the next number (" + lastSeq + ")");
        long ms0 = l2.segments.get(0).mediaSequence;
        boolean runs = true;
        for (int i = 1; i < l2.segments.size(); i++) {
            runs &= l2.segments.get(i).mediaSequence == ms0 + i;
        }
        check(runs, "live units: media sequence runs on across Periods");
        check(l2.segments.get(0).dateMs == ast + l2.segments.get(0).startUs / 1000,
                "live units: each segment's date is its availability start + its start");
        // A dynamic manifest that will not change and states its length: read from the start.
        DashManifest ended = parse(mpd.apply(period.apply("p0", "PT0S").replace("%s", "a"), "")
                .replace(" minimumUpdatePeriod=\"PT2S\"", " mediaPresentationDuration=\"PT12S\""));
        check(ended.finishedEvent() && !ended.live(), "live units: a finished event is not live");
    }

    static final Map<String, Sim> sims = new ConcurrentHashMap<>();
    static Path liveSrc;

    /** A simulated live DASH server: one content of 1 s segments, a clock, what a server can get wrong. */
    static final class Sim {
        final String name;
        /** SegmentTimeline (else @duration); $Time$ URLs; an open timeline (r=-1). */
        boolean timeline;
        boolean byTime;
        boolean openTimeline;
        /** Every manifest load signs its URLs anew. */
        boolean resign;
        /** The entry URL redirects; the manifest names a Location of its own. */
        boolean redirect;
        boolean location;
        /** Segments appear this much later than their availability. */
        long lateMs;
        /** startNumber slides with the window (the first listed segment's number). */
        boolean slideStartNumber;
        boolean audioOnly;
        /** The server's clock ahead of the phone's; told by Age, by UTCTiming, or not at all. */
        long clockOffsetMs;
        String clockVia = "date";
        /** availabilityStartTime 1970: numbers in the hundreds of millions. */
        boolean epoch;
        /** No timeShiftBufferDepth. */
        boolean infinite;
        int initial = 4;
        int window = 6;
        /** This manifest load is served older than the load before it (another edge's older copy). */
        int staleLoad = -1;
        /** Content chunks that are never made (an encoder stall): [stallFrom, stallFrom + stallCount). */
        int stallFrom = -1;
        int stallCount;
        /** A second Period starts at this content chunk (0: none). */
        int periodAt;
        /** minimumUpdatePeriod, seconds. */
        int mupSec = 1;
        /** The second Period is protected, and listed this many chunks before it starts. */
        boolean drmSecond;
        int announceAhead;
        /** The Representations are protected (and the manifest names a UTCTiming). */
        boolean drm;
        final AtomicInteger timeHits = new AtomicInteger();
        /** Content segments before the manifest turns static. */
        int total = 12;
        long astMs;
        long q0;
        final AtomicInteger manifests = new AtomicInteger();
        final AtomicInteger entries = new AtomicInteger();
        final AtomicInteger locations = new AtomicInteger();
        long recordMs;
        final Map<String, Integer> served = new ConcurrentHashMap<>();
        final Map<String, Integer> notYet = new ConcurrentHashMap<>();

        Sim(String name) {
            this.name = name;
        }

        long now() {
            return System.currentTimeMillis() + clockOffsetMs;
        }

        void begin() {
            long n = now();
            if (epoch) {
                astMs = 0;
            } else {
                astMs = n - initial * 1000L - 300;
            }
            q0 = (n - astMs) / 1000 - initial;
        }

        /** Segments of the presentation ended by now (presentation indexes below this). */
        long ended() {
            return (now() - astMs) / 1000;
        }

        boolean finished() {
            return ended() - q0 >= total;
        }
    }

    /** The server half: /dlive/<name>/... answered from the sim's clock. */
    static boolean serveLive(HttpExchange ex, String path) throws IOException {
        String[] p = path.split("/");
        if (p.length < 4) {
            return false;
        }
        Sim sim = sims.get(p[2]);
        if (sim == null) {
            return false;
        }
        String rest = path.substring(("/dlive/" + sim.name + "/").length());
        if (rest.equals("entry.mpd") && sim.redirect) {
            sim.entries.incrementAndGet();
            ex.getResponseHeaders().set("Location", HlsHarness.base + "dlive/" + sim.name + "/m.mpd");
            ex.sendResponseHeaders(302, -1);
            ex.close();
            return true;
        }
        if (rest.equals("entry.mpd") || rest.equals("m.mpd") || rest.equals("loc.mpd")) {
            if (rest.equals("entry.mpd")) {
                sim.entries.incrementAndGet();
            }
            if (rest.equals("loc.mpd")) {
                sim.locations.incrementAndGet();
            }
            int load = sim.manifests.incrementAndGet();
            // Older than the load before it: what another edge still serves.
            long older = load == sim.staleLoad ? sim.mupSec * 1000L + 2000 : 0;
            byte[] b = mpd(sim, load, older).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/dash+xml");
            if ("age".equals(sim.clockVia)) {
                ex.getResponseHeaders().set("Age", String.valueOf(sim.clockOffsetMs / 1000));
            }
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
            return true;
        }
        if (rest.equals("time")) {
            sim.timeHits.incrementAndGet();
            byte[] b = Instant.ofEpochMilli(sim.now()).toString().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
            return true;
        }
        // <lane>/init.m4s, <lane>/<number>.m4s, <lane>/t<time>.m4s
        String[] seg = rest.split("/");
        String lane = seg[0];
        String stream = lane.equals("v") ? "0" : "1";
        String prefix = "";
        if (sim.audioOnly) {
            stream = "0";
            prefix = "a";
        }
        String file = seg[1];
        Path f;
        if (file.startsWith("init")) {
            f = liveSrc.resolve(prefix + "init-stream" + stream + ".m4s");
        } else {
            long q;
            if (file.startsWith("p1-")) {
                q = sim.q0 + sim.periodAt - 1 + Long.parseLong(file.substring(3, file.indexOf('.'))) - 1;
            } else if (file.startsWith("t")) {
                q = Long.parseLong(file.substring(1, file.indexOf('.'))) / 1000;
            } else {
                q = Long.parseLong(file.substring(0, file.indexOf('.'))) - 1;
            }
            long availableAt = sim.astMs + (q + 1) * 1000 + sim.lateMs;
            if (sim.now() < availableAt) {
                sim.notYet.merge(lane + "/" + (q - sim.q0 + 1), 1, Integer::sum);
                ex.sendResponseHeaders(404, -1);
                ex.close();
                return true;
            }
            long chunk = q - sim.q0 + 1;
            if (sim.stallFrom > 0 && chunk >= sim.stallFrom && chunk < sim.stallFrom + sim.stallCount) {
                ex.sendResponseHeaders(404, -1);
                ex.close();
                return true;
            }
            f = liveSrc.resolve(String.format("%schunk-stream%s-%05d.m4s", prefix, stream, chunk));
            if (chunk < 1 || !Files.isRegularFile(f)) {
                ex.sendResponseHeaders(404, -1);
                ex.close();
                return true;
            }
            sim.served.merge(lane + "/" + chunk, 1, Integer::sum);
        }
        byte[] b = Files.readAllBytes(f);
        ex.sendResponseHeaders(200, b.length);
        ex.getResponseBody().write(b);
        ex.close();
        return true;
    }

    static String iso(long ms) {
        return Instant.ofEpochMilli(ms).toString();
    }

    /** The manifest now: dynamic with the window's segments, static once {@code total} have ended. */
    static String mpd(Sim s, int load, long olderMs) {
        boolean stat = s.finished() && olderMs == 0;
        String tok = s.resign ? "k" + load : "x";
        long nowMs = s.now() - olderMs;
        long endQ = stat ? s.q0 + s.total : (nowMs - s.astMs) / 1000;
        long firstQ = Math.max(s.q0, endQ - s.window);
        StringBuilder b = new StringBuilder("<?xml version=\"1.0\"?><MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\"");
        b.append(" type=\"").append(stat ? "static" : "dynamic").append("\"");
        b.append(" availabilityStartTime=\"").append(iso(s.astMs)).append("\"");
        b.append(" publishTime=\"").append(iso(nowMs)).append("\"");
        if (stat) {
            b.append(" mediaPresentationDuration=\"PT").append(endQ).append("S\"");
        } else {
            b.append(" minimumUpdatePeriod=\"PT").append(s.mupSec).append("S\"");
            if (!s.infinite) {
                b.append(" timeShiftBufferDepth=\"PT").append(s.window).append("S\"");
            }
        }
        b.append(">");
        if (s.location) {
            b.append("<Location>").append(HlsHarness.base).append("dlive/").append(s.name).append("/loc.mpd</Location>");
        }
        if ("utc".equals(s.clockVia) || s.drm) {
            b.append("<UTCTiming schemeIdUri=\"urn:mpeg:dash:utc:http-xsdate:2014\" value=\"")
                    .append(HlsHarness.base).append("dlive/").append(s.name).append("/time\"/>");
        }
        long boundary = s.q0 + s.periodAt - 1;
        boolean second = s.periodAt > 0 && endQ > boundary - s.announceAhead;
        b.append("<Period id=\"p0\" start=\"PT0S\"")
                .append(second ? " duration=\"PT" + boundary + "S\"" : "").append(">");
        sets(b, s, tok, firstQ, endQ, "");
        b.append("</Period>");
        if (second) {
            b.append("<Period id=\"p1\" start=\"PT").append(boundary).append("S\">");
            sets(b, s, tok, firstQ, endQ, "p1-");
            b.append("</Period>");
        }
        b.append("</MPD>");
        return b.toString();
    }

    static void sets(StringBuilder b, Sim s, String tok, long firstQ, long endQ, String prefix) {
        String protect = s.drm || (s.drmSecond && prefix.equals("p1-"))
                ? "<ContentProtection schemeIdUri=\"urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed\"/>" : "";
        if (!s.audioOnly) {
            b.append("<AdaptationSet id=\"0\" contentType=\"video\" mimeType=\"video/mp4\">").append(protect)
                    .append(template(s, "v", tok, firstQ, endQ).replace("$Number$", prefix + "$Number$"))
                    .append("<Representation id=\"v\" codecs=\"avc1.42c01e\" bandwidth=\"900000\" width=\"640\""
                            + " height=\"360\"/></AdaptationSet>");
        }
        b.append("<AdaptationSet id=\"1\" contentType=\"audio\" mimeType=\"audio/mp4\" lang=\"en\">").append(protect)
                .append(template(s, "a", tok, firstQ, endQ).replace("$Number$", prefix + "$Number$"))
                .append("<Representation id=\"a\" codecs=\"mp4a.40.2\" bandwidth=\"96000\"/></AdaptationSet>");
    }

    static String template(Sim s, String lane, String tok, long firstQ, long endQ) {
        String media = s.byTime ? "$RepresentationID$/t$Time$.m4s?tok=" + tok : "$RepresentationID$/$Number$.m4s?tok=" + tok;
        String init = "initialization=\"$RepresentationID$/init.m4s?tok=" + tok + "\"";
        if (!s.timeline) {
            return "<SegmentTemplate timescale=\"1000\" duration=\"1000\" startNumber=\"1\" media=\"" + media + "\" "
                    + init + "/>";
        }
        long startNumber = s.slideStartNumber ? 1 + firstQ : 1;
        long startIndex = s.slideStartNumber ? firstQ : 0;
        StringBuilder b = new StringBuilder("<SegmentTemplate timescale=\"1000\" startNumber=\"" + startNumber
                + "\" media=\"" + media + "\" " + init + "><SegmentTimeline>");
        if (s.openTimeline) {
            b.append("<S t=\"").append(firstQ * 1000).append("\" d=\"1000\" r=\"-1\"/>");
        } else if (s.slideStartNumber) {
            b.append("<S t=\"").append(firstQ * 1000).append("\" d=\"1000\" r=\"")
                    .append(endQ - firstQ - 1).append("\"/>");
        } else {
            // Numbers count from the first S of the whole presentation: list from 0.
            b.append("<S t=\"").append(startIndex * 1000).append("\" d=\"1000\" r=\"")
                    .append(endQ - startIndex - 1).append("\"/>");
        }
        return b.append("</SegmentTimeline></SegmentTemplate>").toString();
    }

    /** Records one sim from its entry manifest to its end, as the strategy does. */
    static HlsDownloader.Result record(Sim sim, Path out) throws Exception {
        sims.put(sim.name, sim);
        sim.begin();
        HlsDownloader d = HlsHarness.downloader();
        d.setRecordLive(true);
        HlsDownloader.Document doc = d.fetchDocument(HlsHarness.base + "dlive/" + sim.name + "/entry.mpd");
        DashManifest m = DashManifest.parse(doc.bytes, doc.url);
        DashLive live = new DashLive(d, doc, m, null, "en");
        HlsMediaPlaylist[] lanes = live.start();
        long t0 = System.currentTimeMillis();
        HlsDownloader.Result r = d.recordLive(live, lanes[0], lanes[1], out.toFile(), null);
        sim.recordMs = System.currentTimeMillis() - t0;
        return r;
    }

    /** The source's init + chunks [from, to] of one stream as a file, the reference. */
    static Path chunks(Sim s, String prefix, String stream, int from, int to, String name) throws IOException {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        all.write(Files.readAllBytes(liveSrc.resolve(prefix + "init-stream" + stream + ".m4s")));
        for (int i = from; i <= to; i++) {
            if (s.stallFrom > 0 && i >= s.stallFrom && i < s.stallFrom + s.stallCount) {
                continue;
            }
            all.write(Files.readAllBytes(liveSrc.resolve(String.format("%schunk-stream%s-%05d.m4s", prefix, stream, i))));
        }
        Path f = dir.resolve(name);
        Files.write(f, all.toByteArray());
        return f;
    }

    /** What a sim served of a lane: {first chunk, last chunk, served twice, holes}. */
    static int[] servedRange(Sim s, String lane) {
        TreeMap<Integer, Integer> got = new TreeMap<>();
        for (Map.Entry<String, Integer> e : s.served.entrySet()) {
            if (e.getKey().startsWith(lane + "/")) {
                got.put(Integer.parseInt(e.getKey().substring(lane.length() + 1)), e.getValue());
            }
        }
        if (got.isEmpty()) {
            return new int[] {0, -1, 0, 0};
        }
        int twice = 0;
        for (int v : got.values()) {
            if (v > 1) twice++;
        }
        int first = got.firstKey();
        int last = got.lastKey();
        return new int[] {first, last, twice, (last - first + 1) - got.size()};
    }

    /** One recorded sim, checked: from the edge to the end, each segment once, every frame, clean. */
    static void checkRecording(Sim s, HlsDownloader.Result r, Path out) throws Exception {
        String n = "live " + s.name + ": ";
        check("endlist".equals(r.liveEnd) && r.liveError == null,
                n + "ends when the manifest turns static (" + r.liveEnd + ", " + r.liveError + ")");
        String[] lanes = s.audioOnly ? new String[] {"a"} : new String[] {"v", "a"};
        for (String lane : lanes) {
            int[] g = servedRange(s, lane);
            int holes = s.stallFrom > 0 ? s.stallCount : 0;
            check(g[1] == s.total && g[0] >= 1 && g[0] <= s.initial && g[2] == 0 && g[3] == holes,
                    n + lane + " from the edge to the last, each once (" + g[0] + ".." + g[1] + ", twice " + g[2]
                            + ", holes " + g[3] + ")");
            String stream = s.audioOnly ? "0" : (lane.equals("v") ? "0" : "1");
            Path ref = chunks(s, s.audioOnly ? "a" : "", stream, Math.max(1, g[0]), Math.max(1, g[1]), "ref-" + s.name + "-" + lane + ".mp4");
            String t = lane.equals("v") ? "v:0" : "a:0";
            int want = HlsHarness.framesQuiet(ref, t);
            int got = HlsHarness.framesQuiet(out, t);
            // A pair's tracks end together: the audio's last frame past the picture's end is cut.
            boolean pairAudio = !s.audioOnly && lane.equals("a");
            check(got > 0 && (pairAudio ? got <= want && got >= want - 2 : got == want),
                    n + lane + " every frame (" + got + " of " + want + ")");
        }
        if (!s.audioOnly) {
            double off = HlsHarness.firstPts(out, "a:0") - HlsHarness.firstPts(out, "v:0");
            check(Math.abs(off) < 0.1, n + "picture and sound start together (" + off + ")");
        }
        long wantSkipped = s.stallFrom > 0 ? (long) s.stallCount * lanes.length : 0;
        check(r.liveSkipped == wantSkipped, n + "skipped only what was never made (" + r.liveSkipped + ")");
        // One sequence a Period, plus one after what was never made (a lane's own split).
        int wantSequences = (s.periodAt > 0 ? 2 : 1) + (s.stallFrom > 0 && s.audioOnly ? 1 : 0);
        check(r.liveSequences == wantSequences, n + "read as " + wantSequences + " sequence(s) ("
                + r.liveSequences + ")");
        check(HlsHarness.decodeErrors(out).isEmpty(), n + "decodes clean");
    }

    /** Live DASH against the simulated server. */
    static void live() throws Exception {
        // DRM is refused before the clock is asked for.
        Sim drm = new Sim("drm");
        drm.drm = true;
        boolean refused = false;
        try {
            record(drm, dir.resolve("live-drm.mp4"));
        } catch (HlsUnsupportedException e) {
            refused = e.getMessage() != null;
        }
        check(refused && drm.timeHits.get() == 0, "live drm: refused, the UTCTiming host never asked ("
                + drm.timeHits.get() + ")");
        liveSrc = dir.resolve("livesrc");
        Files.createDirectories(liveSrc);
        HlsHarness.exec("ffmpeg", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=25",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000", "-t", "40",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-g", "25", "-keyint_min", "25",
                "-sc_threshold", "0", "-c:a", "aac", "-b:a", "96k", "-f", "dash", "-seg_duration", "1",
                "-use_template", "1", "-use_timeline", "0", liveSrc.resolve("m.mpd").toString());
        HlsHarness.exec("ffmpeg", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
                "-t", "40", "-c:a", "aac", "-b:a", "96k", "-f", "dash", "-seg_duration", "1",
                "-use_template", "1", "-use_timeline", "0", "-init_seg_name", "ainit-stream$RepresentationID$.$ext$",
                "-media_seg_name", "achunk-stream$RepresentationID$-$Number%05d$.$ext$",
                liveSrc.resolve("a.mpd").toString());
        HlsHarness.setStatic("liveEndMs", 6000);
        HlsHarness.setStatic("liveSegmentOutageMs", 3000);

        List<Sim> cases = new ArrayList<>();
        cases.add(new Sim("duration"));
        Sim tl = new Sim("timeline");
        tl.timeline = true;
        tl.byTime = true;
        tl.resign = true;
        cases.add(tl);
        Sim slide = new Sim("slide");
        slide.timeline = true;
        slide.slideStartNumber = true;
        cases.add(slide);
        Sim open = new Sim("open");
        open.timeline = true;
        open.byTime = true;
        open.openTimeline = true;
        cases.add(open);
        Sim redirect = new Sim("redirect");
        redirect.redirect = true;
        redirect.location = true;
        redirect.resign = true;
        cases.add(redirect);
        Sim late = new Sim("late");
        late.lateMs = 1600;
        cases.add(late);
        Sim age = new Sim("age");
        age.clockOffsetMs = 7_200_000;
        age.clockVia = "age";
        cases.add(age);
        Sim utc = new Sim("utc");
        utc.clockOffsetMs = -7_200_000;
        utc.clockVia = "utc";
        cases.add(utc);
        Sim epoch = new Sim("epoch");
        epoch.epoch = true;
        epoch.infinite = true;
        cases.add(epoch);
        Sim audio = new Sim("audioonly");
        audio.audioOnly = true;
        audio.timeline = true;
        audio.byTime = true;
        audio.resign = true;
        cases.add(audio);
        Sim stale = new Sim("stale");
        stale.timeline = true;
        stale.staleLoad = 3;
        // Loaded every 4 s with 1 s segments: the stale copy would stand for four reloads.
        stale.mupSec = 4;
        cases.add(stale);
        Sim staleDuration = new Sim("staleduration");
        staleDuration.staleLoad = 4;
        cases.add(staleDuration);
        Sim stall = new Sim("stall");
        stall.stallFrom = 6;
        stall.stallCount = 3;
        stall.total = 14;
        cases.add(stall);
        Sim periods = new Sim("periods");
        periods.periodAt = 7;
        cases.add(periods);
        // A protected Period announced before it starts: the clear one is
        // recorded to its end, then the recording ends (not at the announcement,
        // and not 6 s later by the quiet-time rule).
        Sim locked = new Sim("lockedperiod");
        locked.periodAt = 7;
        locked.drmSecond = true;
        locked.announceAhead = 4;
        locked.total = 14;
        try {
            HlsDownloader.Result r = record(locked, dir.resolve("live-lockedperiod.mp4"));
            double v = HlsHarness.duration(dir.resolve("live-lockedperiod.mp4"));
            check(r.liveError == null && v > 3.5 && v < 7.5 && locked.recordMs < 7_000,
                    "live lockedperiod: recorded to the protected Period, then ended (" + v + " s in "
                            + locked.recordMs + " ms, " + r.liveError + ")");
        } catch (Exception e) {
            e.printStackTrace();
            check(false, "live lockedperiod: recorded (" + e + ")");
        }
        for (Sim s : cases) {
            Path out = dir.resolve("live-" + s.name + ".mp4");
            HlsDownloader.Result r;
            try {
                r = record(s, out);
            } catch (Exception e) {
                e.printStackTrace();
                check(false, "live " + s.name + ": recorded (" + e + ")");
                continue;
            }
            checkRecording(s, r, out);
            if (s == redirect) {
                check(s.entries.get() == 1 && s.locations.get() > 0,
                        "live redirect: the entry URL asked once, then the Location (" + s.entries.get() + ", "
                                + s.locations.get() + ")");
            }
            // One manifest load per reload for both lanes, about one a second (minimumUpdatePeriod PT1S).
            int loads = s.manifests.get();
            check(loads <= s.recordMs / 1000.0 / s.mupSec * 1.3 + 3,
                    "live " + s.name + ": one manifest load per reload (" + loads + " in " + s.recordMs + " ms)");
            if (s == late) {
                check(!s.notYet.isEmpty(), "live late: segments asked before they were there, then read ("
                        + s.notYet.size() + ")");
            }
        }
    }

    static void check(boolean c, String m) {
        HlsHarness.check(m, c);
    }
}
