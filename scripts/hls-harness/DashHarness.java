import com.solarized.firedown.hls.DashLoader;
import com.solarized.firedown.hls.DashManifest;
import com.solarized.firedown.hls.DashResolver;
import com.solarized.firedown.hls.HlsDownloader;
import com.solarized.firedown.hls.HlsUnsupportedException;
import com.solarized.firedown.hls.TrackMerger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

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

        compare("template + number", "tmpl/m.mpd", "tmpl/m.mpd");
        compare("template + timeline", "tl/m.mpd", "tl/m.mpd");
        compare("segment list", "list/m.mpd", "list/m.mpd");
        compare("segment list of byte ranges", "ranges/m.mpd", "ranges/m.mpd");

        segmentBase(av);
        ladder();
        languages();
        twoPeriods();
        avOffset();
        lastSegmentMissing();
        refusals();
        baseUrls();
        trickPlay();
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
        int a0 = HlsHarness.framesQuiet(listed(dir.resolve("p0"), "1"), "a:0");
        int a1 = HlsHarness.framesQuiet(listed(dir.resolve("p1"), "1"), "a:0");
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
        check(HlsHarness.framesQuiet(outAd, "a:0") == a0 + a1, "periods: the sound on both sides of it");
        check(HlsHarness.decodeErrors(outAd).isEmpty(), "periods: the ad break decodes clean");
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
                + "<ContentProtection schemeIdUri=\"urn:mpeg:dash:mp4protection:2011\" value=\"cenc\"/></Representation>"
                + rep("c", "avc1.42c01e", 800000, 640, 360) + "</AdaptationSet></Period></MPD>";
        check(DashResolver.resolve(parse(mixed), null, null).video.get(0).id.equals("c"),
                "refusal: a clear Representation beside a protected one is chosen");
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

    // ---------------------------------------------------------------- helpers

    /**
     * The download against the frames of the files the manifest lists (an
     * init section and its segments joined, or the one file): FFmpeg 6.1's
     * own copy is no reference here, it drops a timeline's last audio frame,
     * a SegmentList's first segment, and hangs on byte ranges.
     */
    static void compare(String name, String manifest, String unused) throws Exception {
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

    /** The harness's download of a manifest: parse, choose, plan, download. */
    static Path download(String manifest, String name) throws Exception {
        HlsDownloader d = HlsHarness.downloader();
        HlsDownloader.Document doc = d.fetchDocument(HlsHarness.base + "dash/" + manifest);
        DashManifest m = DashManifest.parse(doc.bytes, doc.url);
        DashResolver.Choice c = DashResolver.resolve(m, null, "en");
        DashLoader.Plan plan = new DashLoader(d).plan(m, c);
        Path out = dir.resolve(name);
        if (plan.files()) {
            new TrackMerger(client(), headers()).merge(plan.videoFile, plan.audioFile, out.toFile(), null);
        } else if (plan.video != null && plan.audio != null) {
            d.downloadPair(plan.video, plan.audio, out.toFile(), null);
        } else {
            d.download(plan.video != null ? plan.video : plan.audio, out.toFile(), null);
        }
        return out;
    }

    static DashManifest manifest(String path) throws Exception {
        HlsDownloader.Document doc = HlsHarness.downloader().fetchDocument(HlsHarness.base + "dash/" + path);
        return DashManifest.parse(doc.bytes, doc.url);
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

    static void check(boolean c, String m) {
        HlsHarness.check(m, c);
    }
}
