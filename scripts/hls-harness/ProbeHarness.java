import com.solarized.firedown.hls.DHash;
import com.solarized.firedown.hls.MediaProbe;
import com.solarized.firedown.hls.ProbeResult;

import org.json.JSONArray;
import org.json.JSONObject;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import javax.imageio.ImageIO;

import okhttp3.OkHttpClient;

/**
 * The Java probe ({@link MediaProbe}) against ffprobe, file by file: Media3's
 * own test media (several hundred real files) and fixtures made here. For
 * each file the facts the native metadata reader hands the capture code
 * (format name, duration, streams with codec, size and sample rate, the ftyp
 * brand, a picture's dHash) are compared, over HTTP and from a local file.
 *
 * <p>A difference is a FAIL unless it is listed in {@link #DEVIATIONS} with
 * the reason it is right (or the same for the capture code).
 */
final class ProbeHarness {

    /** file (relative to the probe root) -> what may differ and why. */
    static final Map<String, String> DEVIATIONS = new LinkedHashMap<>();

    static final class Facts {
        String formatName;
        double durationSec;
        String brand;
        long pHash;
        final List<String> video = new ArrayList<>();
        final List<String> audio = new ArrayList<>();
        final List<String> subs = new ArrayList<>();
        long totalBitrate;
        boolean media;
        String error;

        @Override
        public String toString() {
            if (!media) return "not media" + (error != null ? " (" + error + ")" : "");
            return formatName + " " + fmt(durationSec) + "s" + (brand != null ? " [" + brand + "]" : "")
                    + " v=" + video + " a=" + audio + (subs.isEmpty() ? "" : " s=" + subs);
        }
    }

    /** The reference ffprobe (FFmpeg 9.1, built by run.sh), never the system's. */
    static final String FFPROBE = env("FFPROBE_REF", "ffprobe");
    /** The reference ffmpeg for the dHash. */
    static final String FFMPEG = env("FFMPEG_REF", "ffmpeg");
    /** Set per file: the reference, else the system's where 9.1 has no decoder (AV1). */
    static String hashFfmpeg = FFMPEG;

    static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isEmpty() ? fallback : v;
    }

    static Path root;
    static int files;
    static final Map<String, Integer> diffKinds = new TreeMap<>();
    static final List<String> unexpected = new ArrayList<>();
    static final List<Integer> hashDistances = new ArrayList<>();

    static void run() throws Exception {
        String version = runCapture(FFPROBE, "-version");
        System.out.println("  reference: " + version.substring(0, Math.max(0, version.indexOf('\n'))));
        root = HlsHarness.work.resolve("probe");
        Files.createDirectories(root);
        Path media = Path.of(System.getenv("MEDIA3_MEDIA"));
        Path link = root.resolve("m3");
        if (!Files.exists(link)) {
            Files.createSymbolicLink(link, media);
        }
        fixtures();
        List<String> corpus = new ArrayList<>();
        String[] dirs = {"3gp", "aac", "amr", "avi", "avif", "bmp", "flac", "flv", "heif", "jpeg",
                "mka", "mkv", "mp3", "mp4", "ogg", "png", "ts", "vp9", "wav", "webp", "webvtt", "subrip"};
        for (String d : dirs) {
            Path dir = media.resolve(d);
            if (!Files.isDirectory(dir)) continue;
            try (Stream<Path> s = Files.walk(dir)) {
                for (Path p : s.filter(Files::isRegularFile).sorted().collect(Collectors.toList())) {
                    String name = p.getFileName().toString();
                    if (name.endsWith(".dump") || name.endsWith(".md") || name.endsWith(".json")) continue;
                    corpus.add("m3/" + media.relativize(p));
                }
            }
        }
        try (Stream<Path> s = Files.walk(root.resolve("gen"))) {
            for (Path p : s.filter(Files::isRegularFile).sorted().collect(Collectors.toList())) {
                corpus.add(root.relativize(p).toString());
            }
        }
        deviations();
        String only = System.getenv("PROBE_ONLY");
        OkHttpClient client = new OkHttpClient.Builder().build();
        for (String rel : corpus) {
            if (only != null && !rel.contains(only)) continue;
            compare(client, rel);
        }
        playlists(client);
        network(client);
        Keyframes.run(client, root);
        System.out.println();
        System.out.println("probe: " + files + " files compared");
        for (Map.Entry<String, Integer> e : diffKinds.entrySet()) {
            System.out.println("  differs in " + e.getKey() + ": " + e.getValue());
        }
        if (!hashDistances.isEmpty()) {
            Collections.sort(hashDistances);
            System.out.println("  dHash distance to FFmpeg's: median "
                    + hashDistances.get(hashDistances.size() / 2) + ", max "
                    + hashDistances.get(hashDistances.size() - 1) + " over " + hashDistances.size() + " pictures");
        }
    }

    // ------------------------------------------------------------------ compare

    static void compare(OkHttpClient client, String rel) throws Exception {
        files++;
        Path file = root.resolve(rel);
        Facts ref = ffprobe(file);
        Facts http = java(client, rel, true);
        Facts local = java(client, rel, false);
        List<String> d1 = diff(ref, http);
        List<String> d2 = diff(ref, local);
        String dev = DEVIATIONS.get(rel);
        if (d1.isEmpty() && d2.isEmpty()) {
            if (dev != null) {
                // The list says what differs; a file that no longer differs leaves it.
                HlsHarness.bad(rel + ": listed as a deviation (" + dev + ") but matches FFmpeg now");
                unexpected.add(rel);
                return;
            }
            HlsHarness.ok(rel + ": " + ref);
            return;
        }
        for (String d : d1) diffKinds.merge(d.split(":")[0], 1, Integer::sum);
        if (dev != null) {
            HlsHarness.ok(rel + ": allowed (" + dev + "): " + String.join("; ", d1.isEmpty() ? d2 : d1));
            return;
        }
        HlsHarness.bad(rel + ": http " + d1 + " local " + d2 + "\n     ffprobe " + ref
                + "\n     java    " + http);
        unexpected.add(rel);
    }

    static List<String> diff(Facts ref, Facts got) {
        List<String> d = new ArrayList<>();
        if (ref.media != got.media) {
            d.add("media: ffprobe " + ref.media + " java " + got.media + (got.error != null ? " (" + got.error + ")" : ""));
            return d;
        }
        if (!ref.media) return d;
        boolean image = isImageFormat(ref.formatName) || ref.formatName.equals("apng")
                || ref.formatName.equals("ico") || ref.formatName.equals("gif");
        if (!ref.formatName.equals(got.formatName) && !sameForCapture(ref.formatName, got.formatName)) {
            d.add("format: " + ref.formatName + " vs " + got.formatName);
        }
        double tol = Math.max(0.15, ref.durationSec * 0.02);
        // A picture's duration (FFmpeg's 0.04 s for one frame) is read by nothing.
        if (!image && Math.abs(ref.durationSec - got.durationSec) > tol) {
            d.add("duration: " + fmt(ref.durationSec) + " vs " + fmt(got.durationSec));
        }
        if (!sameStreams(ref.video, got.video)) d.add("video: " + ref.video + " vs " + got.video);
        if (!sameStreams(ref.audio, got.audio)) d.add("audio: " + ref.audio + " vs " + got.audio);
        if (!sameStreams(ref.subs, got.subs)) d.add("subtitle: " + ref.subs + " vs " + got.subs);
        if (ref.brand != null && !ref.brand.equals(got.brand)) d.add("brand: " + ref.brand + " vs " + got.brand);
        if (ref.pHash != 0 && got.pHash != 0) {
            int dist = DHash.distance(ref.pHash, got.pHash);
            hashDistances.add(dist);
            if (dist > 8) d.add("phash: distance " + dist);
        } else if (ref.pHash != 0) {
            d.add("phash: none");
        }
        return d;
    }

    /**
     * Names the capture code reads alike: FFmpeg's image2 (picked by a file's
     * extension) and the content probe's *_pipe; Matroska by its DocType
     * (a deliberate change: it gets its own mime type).
     */
    static boolean sameForCapture(String ref, String got) {
        if (ref.equals("image2") && (got.endsWith("_pipe") || got.equals("gif"))) return true;
        return ref.equals("matroska,webm") && got.equals("matroska");
    }

    /** Equal, except where the reference ffprobe has no name for a codec Java names ("none"). */
    static boolean sameStreams(List<String> ref, List<String> got) {
        if (same(ref, got)) return true;
        if (ref.size() != got.size()) return false;
        List<String> x = new ArrayList<>(ref);
        List<String> y = new ArrayList<>(got);
        Collections.sort(x);
        Collections.sort(y);
        for (int i = 0; i < x.size(); i++) {
            String a = x.get(i);
            String b = y.get(i);
            if (a.equals(b)) continue;
            String[] pa = a.split(" ");
            String[] pb = b.split(" ");
            if (!pa[0].equals("none") || pb[0].equals("none")) return false;
            if (pa.length > 1 && !pa[1].equals("0") && !pa[1].equals("0x0") && !pa[1].equals(pb[1])) return false;
        }
        return true;
    }

    static boolean same(List<String> a, List<String> b) {
        List<String> x = new ArrayList<>(a);
        List<String> y = new ArrayList<>(b);
        Collections.sort(x);
        Collections.sort(y);
        return x.equals(y);
    }

    // ------------------------------------------------------------------ the two sides

    /**
     * ffprobe's answer as the app's native reader passes it on: a cover
     * picture is an attachment (not a stream), data streams are not counted.
     */
    static Facts ffprobe(Path file) throws Exception {
        Facts f = new Facts();
        String out = runCapture(FFPROBE, "-v", "error", "-show_format", "-show_streams", "-of", "json", file.toString());
        JSONObject o;
        try {
            o = new JSONObject(out.substring(Math.max(0, out.indexOf('{'))));
        } catch (Exception e) {
            f.error = out.trim();
            return f;
        }
        JSONObject format = o.optJSONObject("format");
        JSONArray streams = o.optJSONArray("streams");
        if (format == null || streams == null || streams.length() == 0) {
            return f;
        }
        f.formatName = format.optString("format_name");
        f.durationSec = format.optDouble("duration", 0);
        if (Double.isNaN(f.durationSec)) f.durationSec = 0;
        JSONObject tags = format.optJSONObject("tags");
        if (tags != null && f.formatName.contains("mp4")) {
            String b = tags.optString("major_brand", null);
            if (b != null) f.brand = b.trim();
        }
        for (int i = 0; i < streams.length(); i++) {
            JSONObject s = streams.getJSONObject(i);
            JSONObject disp = s.optJSONObject("disposition");
            if (disp != null && disp.optInt("attached_pic") == 1) continue;
            String type = s.optString("codec_type");
            String codec = s.optString("codec_name", "none");
            switch (type) {
                case "video":
                    f.video.add(codec + " " + s.optInt("width") + "x" + s.optInt("height"));
                    break;
                case "audio":
                    f.audio.add(codec + " " + s.optInt("sample_rate"));
                    break;
                case "subtitle":
                    f.subs.add(codec);
                    break;
                default:
                    break;
            }
            f.totalBitrate += s.optLong("bit_rate", 0);
        }
        f.media = !(f.video.isEmpty() && f.audio.isEmpty() && f.subs.isEmpty());
        if (f.media && isImageFormat(f.formatName)) {
            f.pHash = ffmpegHash(file);
        }
        return f;
    }

    /** The native reader's rule: only an image input is hashed. */
    static boolean isImageFormat(String name) {
        return name.contains("image2") || name.contains("_pipe") || name.equals("gif") || name.equals("jpegxl_anim")
                || name.equals("webp") || name.equals("jpeg") || name.equals("mjpeg");
    }

    /** FFmpeg's dHash of the first frame, as metadatareader.c computes it. */
    static long ffmpegHash(Path file) throws Exception {
        hashFfmpeg = FFMPEG;
        long h = ffmpegHashWith(file);
        if (h == 0 && !FFMPEG.equals("ffmpeg")) {
            // The reference build has no software AV1 decoder (AVIF): the
            // system's computes the same scale, only the decode differs.
            hashFfmpeg = "ffmpeg";
            h = ffmpegHashWith(file);
        }
        return h;
    }

    static long ffmpegHashWith(Path file) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(hashFfmpeg, "-v", "error", "-i", file.toString(), "-frames:v", "1",
                "-vf", "scale=9:8:flags=area", "-pix_fmt", "gray", "-f", "rawvideo", "-");
        Process p = pb.start();
        byte[] g = p.getInputStream().readAllBytes();
        p.waitFor();
        if (g.length < 72) return 0;
        double[] grey = new double[72];
        for (int i = 0; i < 72; i++) grey[i] = g[i] & 0xFF;
        return DHash.fromGrey(grey);
    }

    static Facts java(OkHttpClient client, String rel, boolean http) {
        Facts f = new Facts();
        MediaProbe probe = new MediaProbe(client, new HashMap<>());
        probe.setPixelDecoder(ProbeHarness::decode);
        ProbeResult r;
        try {
            if (http) {
                r = probe.probeUrl(HlsHarness.base + "probe/" + rel);
            } else {
                try (FileChannel ch = FileChannel.open(root.resolve(rel), StandardOpenOption.READ)) {
                    r = probe.probeFile(ch);
                }
            }
        } catch (MediaProbe.DashException e) {
            f.error = "dash";
            return f;
        } catch (Exception e) {
            f.error = e.toString();
            return f;
        }
        if (r == null) {
            f.error = probe.stopReason();
            return f;
        }
        f.media = !r.streams.isEmpty();
        f.formatName = r.formatName;
        f.durationSec = r.durationUs / 1e6;
        f.brand = r.majorBrand;
        f.pHash = r.pHash;
        for (ProbeResult.Stream s : r.streams) {
            if (s.type == ProbeResult.VIDEO) f.video.add(s.codecName + " " + s.width + "x" + s.height);
            else if (s.type == ProbeResult.AUDIO) f.audio.add(s.codecName + " " + s.sampleRate);
            else if (s.type == ProbeResult.SUBTITLE) f.subs.add(s.codecName);
            f.totalBitrate += s.bitRate;
        }
        return f;
    }

    /** The harness's picture decoder (the phone's is BitmapFactory): ImageIO, else FFmpeg to PNG. */
    static MediaProbe.Pixels decode(byte[] data, int length, int width, int height, int minW, int minH) {
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(data, 0, length));
            if (img == null) {
                File in = File.createTempFile("probe", ".img");
                File out = File.createTempFile("probe", ".png");
                try {
                    Files.write(in.toPath(), Arrays.copyOf(data, length));
                    runCapture("ffmpeg", "-v", "error", "-y", "-i", in.getPath(), "-frames:v", "1", out.getPath());
                    img = ImageIO.read(out);
                } finally {
                    in.delete();
                    out.delete();
                }
            }
            if (img == null) return null;
            int w = img.getWidth();
            int h = img.getHeight();
            return new MediaProbe.Pixels(img.getRGB(0, 0, w, h, null, 0, w), w, h);
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ playlists and network shapes

    static void playlists(OkHttpClient client) throws Exception {
        HlsHarness.section("probe: playlists");
        MediaProbe probe = new MediaProbe(client, new HashMap<>());
        ProbeResult r = probe.probeUrl(HlsHarness.base + "probe/hls/ts/index.m3u8");
        Facts ref = ffprobe(root.resolve("hls/ts/index.m3u8"));
        HlsHarness.check("media playlist (TS): " + r + " / ffprobe " + ref,
                r != null && "hls".equals(r.formatName) && r.hasVideo() && r.hasAudio()
                        && Math.abs(r.durationUs / 1e6 - ref.durationSec) < 0.2
                        && videoSize(r).equals(ref.video.get(0).split(" ")[1]));
        r = probe.probeUrl(HlsHarness.base + "probe/hls/fmp4/index.m3u8");
        ref = ffprobe(root.resolve("hls/fmp4/index.m3u8"));
        HlsHarness.check("media playlist (fMP4, init only): " + r + " / ffprobe " + ref,
                r != null && "hls".equals(r.formatName) && r.hasVideo() && r.hasAudio()
                        && Math.abs(r.durationUs / 1e6 - ref.durationSec) < 0.2
                        && videoSize(r).equals(ref.video.get(0).split(" ")[1]));
        int keyHits = HlsHarness.hits.getOrDefault("/probe/hls/aes/key.bin", new AtomicInteger()).get();
        r = probe.probeUrl(HlsHarness.base + "probe/hls/aes/index.m3u8");
        HlsHarness.check("media playlist (AES-128): " + r,
                r != null && r.hasVideo() && r.hasAudio() && !videoSize(r).equals("0x0"));
        ProbeResult again = new MediaProbe(client, new HashMap<>()).probeUrl(HlsHarness.base + "probe/hls/aes/index.m3u8");
        int keyHitsAfter = HlsHarness.hits.get("/probe/hls/aes/key.bin").get();
        HlsHarness.check("AES key fetched once for two probes (KeyCache): " + (keyHitsAfter - keyHits),
                again != null && again.hasVideo() && keyHitsAfter - keyHits == 1);
        r = probe.probeUrl(HlsHarness.base + "probe/hls/audio/index.m3u8");
        HlsHarness.check("media playlist (packed AAC): " + r, r != null && !r.hasVideo() && r.hasAudio());
        r = probe.probeUrl(HlsHarness.base + "probe/hls/master.m3u8");
        HlsHarness.check("master playlist handed back as text", r != null && r.masterText != null
                && r.masterText.contains("EXT-X-STREAM-INF"));
        // A TS piece behind a whole picture is a piece, not a picture, whatever
        // the picture; a flat uncompressed one whose bytes line up is a picture.
        Path covered = HlsHarness.work.resolve("probe/covered");
        Files.createDirectories(covered);
        Path gen = root.resolve("gen");
        byte[] piece = Files.readAllBytes(gen.resolve("av/h264_aac.ts"));
        for (String cover : new String[] {"img/a.png", "img/pixel.png", "img/a.gif", "img/a.jpg"}) {
            if (!Files.exists(gen.resolve(cover))) continue;
            byte[] pic = Files.readAllBytes(gen.resolve(cover));
            if (pic.length > 48 * 1024) continue;
            byte[] both = Arrays.copyOf(pic, pic.length + piece.length);
            System.arraycopy(piece, 0, both, pic.length, piece.length);
            Files.write(covered.resolve("piece.png"), both);
            r = probe.probeUrl(HlsHarness.base + "probe/covered/piece.png");
            HlsHarness.check("TS behind " + cover + " is a piece: " + r, r != null && "mpegts".equals(r.formatName) && r.streams.isEmpty());
        }
        byte[] flat = new byte[54 + 64 * 64 * 4];
        flat[0] = 'B';
        flat[1] = 'M';
        flat[10] = 54;
        flat[14] = 40;
        flat[18] = 64;
        flat[22] = 64;
        flat[26] = 1;
        flat[28] = 32;
        for (int k = 54; k < flat.length; k += 4) {
            flat[k] = 0x47;
            flat[k + 1] = 0x40;
            flat[k + 2] = 0x11;
            flat[k + 3] = 0x10;
        }
        Files.write(covered.resolve("flat.bmp"), flat);
        r = probe.probeUrl(HlsHarness.base + "probe/covered/flat.bmp");
        HlsHarness.check("a flat BMP whose bytes look like TS syncs is a picture: " + r,
                r != null && "bmp_pipe".equals(r.formatName));
        // Its facts: the best rendition's, its audio a playlist of its own.
        Path hlsDir = HlsHarness.work.resolve("probe/hls");
        Files.writeString(hlsDir.resolve("pairmaster.m3u8"), "#EXTM3U\n"
                + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"en\",DEFAULT=YES,URI=\"audio/index.m3u8\"\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=100000,RESOLUTION=320x180\nts/index.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=640x360,AUDIO=\"a\"\nedge/index.m3u8\n");
        int lowBefore = hits("/probe/hls/ts/index.m3u8");
        int audioBefore = hits("/probe/hls/audio/index.m3u8");
        r = probe.probeMaster(probe.probeUrl(HlsHarness.base + "probe/hls/pairmaster.m3u8"), "en");
        HlsHarness.check("master: the best rendition's facts: " + r, r != null && r.masterText == null
                && r.hasVideo() && r.hasAudio() && Math.abs(r.durationUs - 24_000_000L) < 500_000L);
        HlsHarness.check("master: the other rendition not asked, its audio playlist read",
                hits("/probe/hls/ts/index.m3u8") == lowBefore && hits("/probe/hls/audio/index.m3u8") > audioBefore);
        Files.writeString(hlsDir.resolve("nested.m3u8"),
                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=900000\nmaster.m3u8\n");
        HlsHarness.check("master: a master inside it is no rendition",
                probe.probeMaster(probe.probeUrl(HlsHarness.base + "probe/hls/nested.m3u8"), "en") == null);
        r = probe.probeUrl(HlsHarness.base + "probe/hls/live.m3u8");
        HlsHarness.check("live playlist: live, no duration: " + r, r != null && r.live && r.durationUs == 0 && r.hasVideo());
        // DASH: the manifest's facts, read by Java. One row per frame size
        // (two 640x360 Representations are one: the download takes the same
        // file for both), each with its bandwidth.
        Path dashDir = root.resolve("dash");
        Files.writeString(dashDir.resolve("ladder.mpd"), "<?xml version=\"1.0\"?>\n"
                + "<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"static\" mediaPresentationDuration=\"PT10M34S\">"
                + "<Period><AdaptationSet mimeType=\"video/mp4\" codecs=\"avc1.64001e\">"
                + "<SegmentTemplate media=\"$RepresentationID$_$Number$.m4v\" initialization=\"$RepresentationID$_0.m4v\" duration=\"2\"/>"
                + "<Representation id=\"a\" bandwidth=\"4000000\" width=\"1280\" height=\"720\"/>"
                + "<Representation id=\"b\" bandwidth=\"800000\" width=\"640\" height=\"360\"/>"
                + "<Representation id=\"c\" bandwidth=\"1000000\" width=\"640\" height=\"360\"/>"
                + "<Representation id=\"d\" bandwidth=\"300000\" width=\"320\" height=\"180\" codecs=\"hvc1.1.6.L63.90\"/>"
                + "</AdaptationSet><AdaptationSet mimeType=\"audio/mp4\" lang=\"en\">"
                + "<SegmentTemplate media=\"a_$Number$.m4a\" initialization=\"a_0.m4a\" duration=\"2\"/>"
                + "<Representation id=\"aud\" bandwidth=\"64000\" codecs=\"mp4a.40.5\"/></AdaptationSet></Period></MPD>\n");
        r = probe.probeUrl(HlsHarness.base + "probe/dash/ladder.mpd");
        HlsHarness.check("DASH manifest read in Java: format, length, one row per size: " + r,
                r != null && "dash".equals(r.formatName) && !r.live && Math.abs(r.durationUs - 634_000_000L) < 1000
                        && r.streams.size() == 4 && r.hasAudio() && r.keyframeMiss == null
                        && videoSize(r).equals("1280x720"));
        int bw360 = 0;
        String hevc = "";
        if (r != null) {
            for (ProbeResult.Stream st : r.streams) {
                if (st.type == ProbeResult.VIDEO && st.height == 360) bw360 = st.bitRate;
                if (st.type == ProbeResult.VIDEO && st.height == 180) hevc = st.codecName;
            }
        }
        HlsHarness.check("DASH: the 360p row is the 1000k Representation the download takes (" + bw360 + "), HEVC named (" + hevc + ")",
                bw360 == 1_000_000 && "hevc".equals(hevc));
        Files.writeString(dashDir.resolve("live.mpd"), "<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"dynamic\" "
                + "minimumUpdatePeriod=\"PT2S\" availabilityStartTime=\"2026-01-01T00:00:00Z\"><Period start=\"PT0S\">"
                + "<AdaptationSet mimeType=\"video/mp4\" codecs=\"avc1.4d401f\"><SegmentTemplate media=\"v_$Number$.m4s\" duration=\"2\"/>"
                + "<Representation id=\"v\" bandwidth=\"500000\" width=\"854\" height=\"480\"/></AdaptationSet></Period></MPD>\n");
        r = probe.probeUrl(HlsHarness.base + "probe/dash/live.mpd");
        HlsHarness.check("DASH live manifest: live, no length: " + r, r != null && r.live && r.durationUs == 0 && r.hasVideo());
        Files.writeString(dashDir.resolve("drm.mpd"), "<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"static\" mediaPresentationDuration=\"PT10S\">"
                + "<Period><AdaptationSet mimeType=\"video/mp4\"><ContentProtection schemeIdUri=\"urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed\"/>"
                + "<Representation id=\"v\" bandwidth=\"1\" width=\"640\" height=\"360\"/></AdaptationSet></Period></MPD>\n");
        boolean dash;
        try {
            probe.probeUrl(HlsHarness.base + "probe/dash/drm.mpd");
            dash = false;
        } catch (MediaProbe.DashException e) {
            dash = true;
        }
        HlsHarness.check("DASH with protected Representations only is left to FFmpeg", dash);
        try {
            probe.probeUrl(HlsHarness.base + "probe/dash/manifest.mpd");
            dash = false;
        } catch (MediaProbe.DashException e) {
            dash = true;
        }
        HlsHarness.check("an empty DASH manifest is left to FFmpeg", dash);
        try {
            probe.probeUrl(HlsHarness.base + "probe/dash/commented.mpd");
            dash = false;
        } catch (MediaProbe.DashException e) {
            dash = true;
        }
        HlsHarness.check("a DASH manifest behind a long comment is still one", dash);
        r = probe.probeUrl(HlsHarness.base + "probe/hls/sa/index.m3u8");
        HlsHarness.check("SAMPLE-AES TS playlist: streams named (0xDB/0xCF read as H.264/AAC): " + r,
                r != null && r.hasVideo() && r.hasAudio() && videoSize(r).equals("640x360"));
        r = probe.probeUrl(HlsHarness.base + "probe/hls/sa/seg.ts");
        HlsHarness.check("SAMPLE-AES TS file: h264 + aac: " + r,
                r != null && streamCodecs(r).equals("h264,aac"));
        int first = HlsHarness.hits.getOrDefault("/probe/hls/edge/index0.ts", new AtomicInteger()).get();
        r = probe.probeUrl(HlsHarness.base + "probe/hls/edge/live.m3u8");
        int firstAfter = HlsHarness.hits.getOrDefault("/probe/hls/edge/index0.ts", new AtomicInteger()).get();
        int edgeHits = HlsHarness.hits.getOrDefault("/probe/hls/edge/index3.ts", new AtomicInteger()).get();
        HlsHarness.check("live playlist read at its edge (segment 3 of 6, not 0): " + r,
                r != null && r.live && r.hasVideo() && firstAfter == first && edgeHits >= 1);
        r = probe.probeUrl(HlsHarness.base + "probe/gen/av/h264_aac.mkv");
        HlsHarness.check("a Matroska file is named by its DocType: " + (r != null ? r.formatName : null),
                r != null && "matroska".equals(r.formatName));
        r = probe.probeUrl(HlsHarness.base + "probe/gen/av/vp9_opus.webm");
        HlsHarness.check("a WebM file keeps FFmpeg's name: " + (r != null ? r.formatName : null),
                r != null && "matroska,webm".equals(r.formatName));
        r = probe.probeUrl(HlsHarness.base + "probe/gen/av/h264_aac_faststart.mp4");
        HlsHarness.check("an MP4's ftyp brand: " + (r != null ? r.majorBrand : null),
                r != null && "isom".equals(r.majorBrand));
        // Refused as text at once, not by every extractor failing to sniff it.
        boolean html = probe.probeUrl(HlsHarness.base + "probe/text/page.html") == null;
        HlsHarness.check("an HTML page is not media (" + probe.stopReason() + ")",
                html && "text".equals(probe.stopReason()));
        boolean json = probe.probeUrl(HlsHarness.base + "probe/text/error.json") == null;
        HlsHarness.check("a JSON answer is not media (" + probe.stopReason() + ")",
                json && "text".equals(probe.stopReason()));
    }

    static String streamCodecs(ProbeResult r) {
        StringBuilder sb = new StringBuilder();
        for (ProbeResult.Stream s : r.streams) {
            if (sb.length() > 0) sb.append(',');
            sb.append(s.codecName);
        }
        return sb.toString();
    }

    static String videoSize(ProbeResult r) {
        for (ProbeResult.Stream s : r.streams) {
            if (s.type == ProbeResult.VIDEO) return s.width + "x" + s.height;
        }
        return "none";
    }

    /** Budgets: what a probe asks for, with Range honoured, ignored, and no length. */
    static void network(OkHttpClient client) throws Exception {
        HlsHarness.section("probe: requests and bytes");
        String[] files = {"gen/av/h264_aac_faststart.mp4", "gen/av/h264_aac_moov_end.mp4", "gen/av/long_moov_end.mp4",
                "gen/av/h264_aac.mkv", "gen/av/h264_aac.ts", "gen/audio/cbr.mp3", "gen/audio/vorbis.ogg",
                "gen/audio/opus.ogg", "gen/audio/a.flac", "gen/av/frag.mp4"};
        for (String rel : files) {
            String url = HlsHarness.base + "probe/" + rel;
            long size = Files.size(root.resolve(rel));
            MediaProbe probe = new MediaProbe(client, new HashMap<>());
            long t0 = System.nanoTime();
            ProbeResult r = probe.probeUrl(url);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            System.out.println("     " + rel + " size=" + size + " read=" + (r != null ? r.bytesRead : -1)
                    + " requests=" + (r != null ? r.requests : -1) + " " + ms + "ms stop=" + probe.stopReason());
            HlsHarness.check(rel + ": reads at most 6 MB beyond a moov",
                    r != null && r.bytesRead <= Math.max(6L << 20, size / 2));
        }
        // A blocker refuses the connection: no waiting for it, a page has dozens of these.
        int shut;
        try (java.net.ServerSocket ss = new java.net.ServerSocket(0)) {
            shut = ss.getLocalPort();
        }
        // The app's own pauses, not the harness's short ones.
        HlsHarness.setStatic("backoffBaseMs", 1000);
        long r0 = System.nanoTime();
        IOException refused = null;
        try {
            new MediaProbe(client, new HashMap<>()).probeUrl("http://127.0.0.1:" + shut + "/poster.jpg");
        } catch (IOException e) {
            refused = e;
        }
        HlsHarness.setStatic("backoffBaseMs", 50);
        long rms = (System.nanoTime() - r0) / 1_000_000;
        HlsHarness.check("a refused connection is the probe's answer at once (" + rms + " ms, " + refused + ")",
                refused != null && rms < 400);
        // A server that ignores Range: a moov at the end is reached by reading through.
        HlsHarness.ignoreRange = true;
        try {
            MediaProbe probe = new MediaProbe(client, new HashMap<>());
            ProbeResult r = probe.probeUrl(HlsHarness.base + "probe/gen/av/h264_aac_moov_end.mp4");
            HlsHarness.check("Range ignored: moov at the end still read: " + r, r != null && r.hasVideo() && r.durationUs > 0);
            r = probe.probeUrl(HlsHarness.base + "probe/gen/av/h264_aac.ts");
            HlsHarness.check("Range ignored: TS still probed: " + r, r != null && r.hasVideo());
            // A TS file's duration seek to its end is not made over and over:
            // one request for the head, one refused seek, then the probe settles.
            MediaProbe tsProbe = new MediaProbe(client, new HashMap<>());
            r = tsProbe.probeUrl(HlsHarness.base + "probe/gen/av/h264_aac.ts");
            HlsHarness.check("Range ignored: TS bounded (" + (r != null ? r.requests + " requests, "
                            + r.bytesRead + " bytes" : "null") + ", " + tsProbe.stopReason() + ")",
                    r != null && r.requests <= 3 && r.bytesRead <= (5L << 20) + (1L << 20));
            // Past the cap a seek is not read through: the probe settles.
            long cap = MediaProbe.maxRangeSkip;
            MediaProbe.maxRangeSkip = 1L << 20;
            try {
                MediaProbe capped = new MediaProbe(client, new HashMap<>());
                String path = "/probe/gen/av/long_moov_end.mp4";
                int before = HlsHarness.hits.getOrDefault(path, new AtomicInteger()).get();
                capped.probeUrl(HlsHarness.base + "probe/gen/av/long_moov_end.mp4");
                int asked = HlsHarness.hits.getOrDefault(path, new AtomicInteger()).get() - before;
                // The head, then one refused seek: never retried as an outage.
                HlsHarness.check("Range ignored: a far seek is not read through, nor asked again ("
                                + capped.stopReason() + ", " + asked + " requests)",
                        "range ignored".equals(capped.stopReason()) && asked <= 2);
            } finally {
                MediaProbe.maxRangeSkip = cap;
            }
        } finally {
            HlsHarness.ignoreRange = false;
        }
        // No Content-Length: what does not need the length still works.
        HlsHarness.chunked.add("/probe/gen/av/h264_aac_faststart.mp4");
        HlsHarness.chunked.add("/probe/gen/audio/cbr.mp3");
        try {
            MediaProbe probe = new MediaProbe(client, new HashMap<>());
            ProbeResult r = probe.probeUrl(HlsHarness.base + "probe/gen/av/h264_aac_faststart.mp4");
            HlsHarness.check("chunked MP4 (moov first): " + r, r != null && r.hasVideo() && r.durationUs > 0);
            r = probe.probeUrl(HlsHarness.base + "probe/gen/audio/cbr.mp3");
            HlsHarness.check("chunked MP3: streams known: " + r, r != null && r.hasAudio());
        } finally {
            HlsHarness.chunked.clear();
        }
        // A server that sends a byte every 100 ms: the deadline still ends the probe.
        HlsHarness.drip.add("/probe/gen/av/h264_aac_moov_end.mp4");
        long oldDeadline = MediaProbe.deadlineMs;
        MediaProbe.deadlineMs = 2000;
        try {
            MediaProbe probe = new MediaProbe(client, new HashMap<>());
            long t0 = System.nanoTime();
            try {
                probe.probeUrl(HlsHarness.base + "probe/gen/av/h264_aac_moov_end.mp4");
            } catch (IOException e) {
                // Thrown or settled, either is an end.
            }
            long ms = (System.nanoTime() - t0) / 1_000_000;
            HlsHarness.check("a dripping server: the deadline ends the probe (" + ms + " ms of 2000)", ms < 4000);
        } finally {
            MediaProbe.deadlineMs = oldDeadline;
            HlsHarness.drip.clear();
        }
        // stop() from another thread ends a probe held by a server.
        HlsHarness.stallAt.put("/probe/gen/av/h264_aac.ts", 1000);
        try {
            MediaProbe probe = new MediaProbe(client, new HashMap<>());
            Thread t = new Thread(() -> {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException ignored) {
                }
                probe.stop();
            });
            t.start();
            long t0 = System.nanoTime();
            boolean threw = false;
            try {
                probe.probeUrl(HlsHarness.base + "probe/gen/av/h264_aac.ts");
            } catch (IOException e) {
                threw = true;
            }
            long ms = (System.nanoTime() - t0) / 1_000_000;
            HlsHarness.check("stop() ends a held probe at once (" + ms + " ms)", threw && ms < 3000);
        } finally {
            HlsHarness.stallAt.clear();
        }
    }

    // ------------------------------------------------------------------ fixtures

    static void fixtures() throws Exception {
        fixturesBase();
        legacyFormats();
    }

    /** Files the harness's FFmpeg cannot make. */
    static void legacyFormats() throws Exception {
        Path gen = root.resolve("gen");
        // JPEG XL: FFmpeg here has no libjxl, so the files are kept in the
        // repository (fixtures/jxl/make.py made them with imagecodecs).
        Path jxl = Path.of(env("PROBE_FIXTURES", "fixtures")).resolve("jxl");
        if (Files.isDirectory(jxl)) {
            Files.createDirectories(gen.resolve("jxl"));
            try (Stream<Path> s = Files.list(jxl)) {
                for (Path p : s.filter(f -> f.toString().endsWith(".jxl")).collect(Collectors.toList())) {
                    Files.copy(p, gen.resolve("jxl").resolve(p.getFileName()), StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        if (Files.exists(gen.resolve(".done-ogg"))) return;
        // Theora: Media3's OggExtractor refuses the file whole, sound included.
        Files.createDirectories(gen.resolve("ogg"));
        String v = "-f lavfi -i testsrc2=size=640x360:rate=25";
        String a = "-f lavfi -i sine=frequency=440:sample_rate=44100";
        ff(gen, v + " " + a + " -t 6 -c:v libtheora -q:v 5 -c:a libvorbis ogg/theora_vorbis.ogv");
        ff(gen, v + " -t 6 -c:v libtheora -q:v 5 ogg/theora.ogv");
        ff(gen, "-f lavfi -i testsrc2=size=320x240:rate=30000/1001 -t 6 -c:v libtheora -q:v 5 ogg/theora_ntsc.ogv");
        ff(gen, "-f lavfi -i testsrc2=size=322x182:rate=25 -f lavfi -i sine=frequency=440:sample_rate=48000 -t 30 "
                + "-c:v libtheora -q:v 3 -g 250 -c:a libopus ogg/theora_opus_long.ogv");
        ff(gen, a + " -t 6 -c:a flac -f ogg ogg/flac.oga");
        Files.writeString(gen.resolve(".done-ogg"), "");
    }

    static void fixturesBase() throws Exception {
        Path gen = root.resolve("gen");
        if (Files.exists(gen.resolve(".done"))) return;
        Files.createDirectories(gen.resolve("av"));
        Files.createDirectories(gen.resolve("old"));
        Files.createDirectories(gen.resolve("audio"));
        Files.createDirectories(gen.resolve("img"));
        Files.createDirectories(gen.resolve("sub"));
        String v = "-f lavfi -i testsrc2=size=640x360:rate=25";
        String a = "-f lavfi -i sine=frequency=440:sample_rate=44100";
        String x264 = "-c:v libx264 -preset ultrafast -pix_fmt yuv420p";
        ff(gen, v + " " + a + " -t 6 " + x264 + " -c:a aac -movflags +faststart av/h264_aac_faststart.mp4");
        ff(gen, v + " " + a + " -t 6 " + x264 + " -c:a aac av/h264_aac_moov_end.mp4");
        ff(gen, "-f lavfi -i testsrc2=size=320x180:rate=30 " + a + " -t 600 " + x264 + " -g 30 -c:a aac -b:a 32k av/long_moov_end.mp4");
        ff(gen, v + " " + a + " -t 6 -c:v libx265 -preset ultrafast -pix_fmt yuv420p -tag:v hvc1 -c:a aac av/hevc_aac.mp4");
        ff(gen, "-f lavfi -i testsrc2=size=320x240:rate=25 -t 2 -c:v libsvtav1 -preset 12 av/av1.mp4");
        ff(gen, v + " " + a + " -t 4 -c:v libvpx-vp9 -deadline realtime -cpu-used 8 -b:v 300k -c:a libopus av/vp9_opus.webm");
        ff(gen, v + " " + a + " -t 4 -c:v libvpx -deadline realtime -cpu-used 8 -b:v 300k -c:a libvorbis av/vp8_vorbis.webm");
        ff(gen, v + " " + a + " -t 6 " + x264 + " -c:a aac av/h264_aac.mkv");
        ff(gen, v + " " + a + " -t 6 " + x264 + " -c:a flac av/h264_flac.mkv");
        ff(gen, v + " " + a + " -t 6 " + x264 + " -c:a aac -movflags frag_keyframe+empty_moov+default_base_moof av/frag.mp4");
        // Fragmented with the first fragment's samples in the moov itself.
        ff(gen, v + " " + a + " -t 6 " + x264 + " -g 50 -c:a aac -movflags frag_keyframe av/frag_moov_samples.mp4");
        ff(gen, v + " " + a + " -t 6 " + x264 + " -c:a aac -f mp4 -movflags frag_keyframe+empty_moov+default_base_moof+global_sidx av/frag_sidx.mp4");
        ff(gen, v + " " + a + " -t 6 " + x264 + " -c:a aac -f ismv av/frag.ismv");
        ff(gen, v + " " + a + " -t 6 -c:v libx264 -preset ultrafast -pix_fmt yuv420p -s 176x144 -c:a aac -ar 16000 -f 3gp av/a.3gp");
        ff(gen, v + " " + a + " -t 6 " + x264 + " -c:a aac -f mov av/a.mov");
        ff(gen, v + " " + a + " -t 20 " + x264 + " -c:a aac av/h264_aac.ts");
        ff(gen, v + " " + a + " -t 6 -c:v libx265 -preset ultrafast -pix_fmt yuv420p -c:a aac av/hevc_aac.ts");
        ff(gen, v + " " + a + " -t 6 " + x264 + " -c:a mp2 av/h264_mp2.ts");
        ff(gen, v + " " + a + " -t 6 -c:v mpeg2video -c:a mp2 -f vob av/mpeg2.mpg");
        ff(gen, v + " " + a + " -t 6 -c:v mpeg4 -c:a libmp3lame av/mpeg4_mp3.avi");
        ff(gen, v + " " + a + " -t 6 " + x264 + " -c:a aac av/h264_aac.flv");
        // No onMetaData duration: the last tag's time says how long.
        ff(gen, v + " " + a + " -t 6 " + x264 + " -c:a aac -flvflags no_duration_filesize av/no_duration.flv");
        ff(gen, v + " " + a + " -f srt -i sub/s.srt -t 6 " + x264 + " -c:a aac -c:s mov_text -map 0 -map 1 -map 2 av/with_tx3g.mp4", "sub/s.srt");
        ff(gen, v + " " + a + " -f srt -i sub/s.srt -t 6 " + x264 + " -c:a aac -c:s srt -map 0 -map 1 -map 2 av/with_srt.mkv", "sub/s.srt");
        ff(gen, a + " -t 6 -c:a aac -b:a 128k audio/a.m4a");
        ff(gen, a + " -t 6 -c:a alac audio/alac.m4a");
        ff(gen, a + " -t 20 -c:a libmp3lame -b:a 128k audio/cbr.mp3");
        ff(gen, a + " -t 20 -c:a libmp3lame -q:a 4 audio/vbr.mp3");
        ff(gen, a + " -t 20 -c:a libmp3lame -b:a 128k -write_xing 0 audio/cbr_noxing.mp3");
        ff(gen, a + " -f lavfi -i testsrc2=size=300x300:rate=1 -t 10 -map 0 -map 1 -frames:v 1 -c:a libmp3lame -c:v mjpeg -disposition:v attached_pic -id3v2_version 3 audio/cover.mp3");
        ff(gen, a + " -t 10 -c:a libvorbis audio/vorbis.ogg");
        ff(gen, "-f lavfi -i sine=frequency=440:sample_rate=48000 -t 10 -c:a libopus audio/opus.ogg");
        ff(gen, a + " -t 10 -c:a flac audio/a.flac");
        ff(gen, a + " -t 10 -c:a pcm_s16le audio/a.wav");
        ff(gen, a + " -t 10 -c:a pcm_s24le audio/a24.wav");
        ff(gen, a + " -t 10 -c:a aac -f adts audio/a.aac");
        ff(gen, "-f lavfi -i sine=frequency=440:sample_rate=48000 -t 10 -c:a ac3 audio/a.ac3");
        ff(gen, "-f lavfi -i sine=frequency=440:sample_rate=48000 -t 10 -c:a eac3 audio/a.eac3");
        ff(gen, a + " -t 10 -c:a libopus -b:a 64k audio/opus.webm");
        // Containers only OldContainers reads.
        ff(gen, v + " " + a + " -t 6 -c:v wmv2 -b:v 300k -c:a wmav2 -b:a 96k -f asf old/a.wmv");
        ff(gen, v + " -t 6 -c:v msmpeg4 -b:v 300k -f asf old/v.wmv");
        ff(gen, a + " -t 6 -c:a wmav2 -b:a 96k -f asf old/a.wma");
        ff(gen, a + " -t 6 -c:a pcm_s16be old/a.aiff");
        ff(gen, a + " -t 6 -ac 2 -c:a pcm_s24be old/a24.aif");
        ff(gen, a + " -t 6 -c:a pcm_mulaw -ar 8000 old/mulaw.aiff");
        ff(gen, a + " -t 6 -c:a pcm_s16le old/sowt.aiff");
        ff(gen, a + " -t 6 -c:a pcm_s16le old/a.caf");
        ff(gen, a + " -t 6 -c:a pcm_f32le old/f32.caf");
        ff(gen, a + " -t 6 -c:a alac old/alac.caf");
        ff(gen, "-f lavfi -i testsrc2=size=640x480:rate=1 -frames:v 1 img/a.png");
        ff(gen, "-f lavfi -i color=red:s=1x1:r=1 -frames:v 1 img/pixel.png");
        ff(gen, "-f lavfi -i testsrc2=size=320x200:rate=4 -t 1 -plays 0 -f apng img/anim.png");
        ff(gen, "-f lavfi -i testsrc2=size=800x600:rate=1 -frames:v 1 -q:v 3 img/a.jpg");
        ff(gen, "-f lavfi -i testsrc2=size=4000x3000:rate=1 -frames:v 1 -q:v 3 img/big.jpg");
        ff(gen, "-f lavfi -i testsrc2=size=320x240:rate=1 -frames:v 1 img/a.gif");
        ff(gen, "-f lavfi -i testsrc2=size=160x120:rate=5 -t 1 img/anim.gif");
        ff(gen, "-f lavfi -i testsrc2=size=640x360:rate=1 -frames:v 1 -c:v libwebp img/a.webp");
        ff(gen, "-f lavfi -i testsrc2=size=640x360:rate=1 -frames:v 1 -c:v libwebp -lossless 1 img/lossless.webp");
        ff(gen, "-f lavfi -i testsrc2=size=320x180:rate=5 -t 1 -c:v libwebp_anim -loop 0 img/anim.webp");
        ff(gen, "-f lavfi -i testsrc2=size=256x192:rate=1 -frames:v 1 img/a.bmp");
        ff(gen, "-f lavfi -i testsrc2=size=64x64:rate=1 -frames:v 1 -c:v png -f ico img/a.ico");
        ff(gen, "-f lavfi -i testsrc2=size=48x48:rate=1 -frames:v 1 -c:v bmp -pix_fmt bgra -f ico img/bmp.ico");
        ff(gen, "-f lavfi -i testsrc2=size=300x200:rate=1 -frames:v 1 img/a.tiff");
        ff(gen, "-f lavfi -i testsrc2=size=320x240:rate=1 -frames:v 1 -c:v libaom-av1 -still-picture 1 img/a.avif");
        Files.writeString(gen.resolve("sub/a.vtt"), "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHello\n");
        Files.writeString(gen.resolve("sub/b.srt"), "1\n00:00:01,000 --> 00:00:02,000\nHello\n\n2\n00:00:03,000 --> 00:00:04,000\nWorld\n");
        // Playlists.
        Path hls = root.resolve("hls");
        Files.createDirectories(hls.resolve("ts"));
        Files.createDirectories(hls.resolve("fmp4"));
        Files.createDirectories(hls.resolve("aes"));
        Files.createDirectories(hls.resolve("audio"));
        ff(hls, v + " " + a + " -t 12 " + x264 + " -g 50 -c:a aac -f hls -hls_time 4 -hls_playlist_type vod ts/index.m3u8");
        ff(hls, v + " " + a + " -t 12 " + x264 + " -g 50 -c:a aac -f hls -hls_time 4 -hls_segment_type fmp4 -hls_playlist_type vod fmp4/index.m3u8");
        Files.write(hls.resolve("aes/key.bin"), new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16});
        Files.writeString(hls.resolve("aes/key.info"), "key.bin\n" + hls.resolve("aes/key.bin") + "\n");
        ff(hls, v + " " + a + " -t 12 " + x264 + " -g 50 -c:a aac -f hls -hls_time 4 -hls_key_info_file aes/key.info -hls_playlist_type vod aes/index.m3u8");
        ff(hls, a + " -t 12 -c:a aac -f hls -hls_time 4 -hls_segment_type mpegts -hls_playlist_type vod audio/index.m3u8");
        // SAMPLE-AES: the stream types 0xDB / 0xCF, parameter sets and headers clear.
        Files.createDirectories(hls.resolve("sa"));
        byte[] saKey = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
        byte[] saIv = new byte[16];
        Files.write(hls.resolve("sa/key.bin"), saKey);
        Files.write(hls.resolve("sa/seg.ts"), HlsHarness.sampleAesTs(Files.readAllBytes(gen.resolve("av/h264_aac.ts")), saKey, saIv));
        Files.writeString(hls.resolve("sa/index.m3u8"), "#EXTM3U\n#EXT-X-TARGETDURATION:20\n#EXT-X-PLAYLIST-TYPE:VOD\n"
                + "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"key.bin\",IV=0x00000000000000000000000000000000\n"
                + "#EXTINF:20.0,\nseg.ts\n#EXT-X-ENDLIST\n");
        // A live window of six segments: the probe reads at the live edge.
        Files.createDirectories(hls.resolve("edge"));
        ff(hls, v + " " + a + " -t 24 " + x264 + " -g 50 -c:a aac -f hls -hls_time 4 -hls_playlist_type vod edge/index.m3u8");
        String edge = Files.readString(hls.resolve("edge/index.m3u8"));
        Files.writeString(hls.resolve("edge/live.m3u8"), edge.replace("#EXT-X-ENDLIST\n", "").replace("#EXT-X-PLAYLIST-TYPE:VOD\n", ""));
        Files.writeString(hls.resolve("master.m3u8"),
                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360\nts/index.m3u8\n");
        String ts = Files.readString(hls.resolve("ts/index.m3u8"));
        Files.writeString(hls.resolve("live.m3u8"), ts.replace("#EXT-X-ENDLIST\n", "").replace("#EXT-X-PLAYLIST-TYPE:VOD\n", "")
                .replace("index", "ts/index"));
        Files.writeString(hls.resolve("live.m3u8"), Files.readString(hls.resolve("live.m3u8")).replaceAll("(?m)^(index\\d+\\.ts)$", "ts/$1"));
        Path dash = root.resolve("dash");
        Files.createDirectories(dash);
        Files.writeString(dash.resolve("manifest.mpd"), "<?xml version=\"1.0\"?>\n<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"static\"></MPD>\n");
        Files.writeString(dash.resolve("commented.mpd"), "<?xml version=\"1.0\"?>\n<!-- " + "x".repeat(2000)
                + " -->\n<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"static\"></MPD>\n");
        Path text = root.resolve("text");
        Files.createDirectories(text);
        Files.writeString(text.resolve("page.html"), "<!DOCTYPE html><html><body>Not found</body></html>");
        Files.writeString(text.resolve("error.json"), "{\"error\":\"forbidden\"}");
        Files.writeString(gen.resolve(".done"), "");
    }

    static void ff(Path dir, String args, String... needs) throws Exception {
        for (String n : needs) {
            if (!Files.exists(dir.resolve(n))) {
                Files.writeString(dir.resolve(n), "1\n00:00:01,000 --> 00:00:02,000\nHello\n\n");
            }
        }
        List<String> cmd = new ArrayList<>();
        cmd.add("ffmpeg");
        cmd.add("-v");
        cmd.add("error");
        cmd.add("-y");
        for (String s : args.split(" ")) cmd.add(s);
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor();
        if (p.exitValue() != 0) {
            System.out.println("     fixture failed: " + args + "\n" + out);
        }
    }

    static String runCapture(String... cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor();
        return out;
    }

    static String fmt(double d) {
        return String.format(Locale.ROOT, "%.3f", d);
    }

    /** Filled once the first run shows what differs and why; see the class comment. */
    static void deviations() {
        DEVIATIONS.put("gen/old/alac.caf",
                "its packet table, which says how long it runs, comes after the sound: not read for");
        DEVIATIONS.put("m3/amr/sample_nb_with_silence_frames.amr",
                "AMR with silence frames: Media3's constant-bitrate estimate, FFmpeg counts frames; 7% off, AMR is not a web format");
        DEVIATIONS.put("m3/jpeg/ultraHDR.jpg",
                "FFmpeg 9.1 names an Ultra HDR JPEG jpeg_mpf and lists its gain map as a second picture; "
                        + "Java names the primary picture (the capture code reads both as a JPEG image)");
        DEVIATIONS.put("m3/mp4/video_dovi_3840x2160_30fps_dav1_10.mp4",
                "FFmpeg 9.1's AV1 parser refuses this Dolby Vision sequence header (trailing_one_bit) and "
                        + "the file opens with no streams; Java names it as Media3, which plays it, reads it");
        DEVIATIONS.put("m3/jpeg/non-motion-photo-shortened-no-exif.jpg",
                "a shortened JPEG: ffprobe's decoder gives no size, the SOF states it");
        DEVIATIONS.put("m3/jpeg/non-motion-photo-shortened.jpg",
                "a shortened JPEG: ffprobe's decoder gives no size, the SOF states it");
        DEVIATIONS.put("m3/jpeg/pixel-motion-photo-jfif-segment-shortened.jpg",
                "a shortened JPEG: ffprobe's decoder gives no size, the SOF states it");
        DEVIATIONS.put("m3/jpeg/ss-motion-photo-shortened.jpg",
                "a shortened JPEG: ffprobe's decoder gives no size, the SOF states it");
        DEVIATIONS.put("m3/mp3/100kB-garbage-prefix.mp3",
                "ffprobe takes the junk for 70 s of AMR; Java finds the MP3 after it");
        DEVIATIONS.put("m3/mp3/200kB-garbage-prefix.mp3",
                "an MP3 behind 200 KB of junk: past Media3's sync search (FFmpeg scans further); a page never serves this");
        DEVIATIONS.put("m3/mp3/play-trimmed.mp3",
                "one MP3 frame: ffprobe gives up, Java reads it");
        DEVIATIONS.put("m3/mp4/5p1_iamf_opus.mp4",
                "FFmpeg 9.1 lists an IAMF track's substreams by their codec (opus, pcm); Java names the track iamf");
        DEVIATIONS.put("m3/mp4/sample_iamf.mp4",
                "FFmpeg 9.1 lists an IAMF track's substreams by their codec (opus, pcm); Java names the track iamf");
        DEVIATIONS.put("m3/mp4/sample_fragmented_iamf.mp4",
                "FFmpeg 9.1 lists an IAMF track's substreams by their codec (opus, pcm); Java names the track iamf");
        DEVIATIONS.put("m3/mp4/bbb_800x640_768kbps_30fps_avc_2b_firstpts_10_sec.mp4",
                "media starting 10 s in: Media3's duration counts the empty edit, FFmpeg's does not");
        DEVIATIONS.put("m3/mp4/sample_android_slow_motion.mp4",
                "FFmpeg takes major_brand from a udta tag Lavf wrote; Java from the ftyp box");
        DEVIATIONS.put("m3/mp4/sample_empty_track.mp4",
                "a video track with no samples: Media3 drops it, FFmpeg lists it");
        DEVIATIONS.put("m3/mp4/sample_fragmented_seekable_multiple_sidx.mp4",
                "one sidx per segment: over HTTP the first is taken (the walk runs on the phone, where it matches)");
        DEVIATIONS.put("m3/mp4/sample_malformed_free_box.mp4",
                "a malformed free box: FFmpeg gives up, Media3 reads past it");
        DEVIATIONS.put("m3/mp4/sample_missing_stsd.mp4",
                "a track with no sample description: FFmpeg lists it with no codec, Media3 drops it");
        DEVIATIONS.put("m3/mp4/sample_mp2_audio.mp4",
                "MPEG-1 Layer II in MP4: FFmpeg names it mp3 by its object type, Media3 reads the layer");
        DEVIATIONS.put("m3/mp4/sample_opus.mp4",
                "Opus in MP4: Media3's duration includes the pre-skip, FFmpeg's edit list does not");
        DEVIATIONS.put("m3/mp4/sample_with_fake_auxiliary_tracks.mp4",
                "a 10x12 test track whose tkhd and SPS disagree");
        DEVIATIONS.put("m3/mp4/sample_with_fake_auxiliary_tracks_interleaved_with_primary_video_tracks.mp4",
                "a 10x12 test track whose tkhd and SPS disagree");
        DEVIATIONS.put("m3/ts/sample.ac4",
                "FFmpeg 9.1 has no AC-4 decoder, so no sample rate");
        DEVIATIONS.put("m3/ts/sample_ac4.ts",
                "FFmpeg 9.1 has no AC-4 decoder, so no sample rate");
        DEVIATIONS.put("m3/ts/sample_ait.ts",
                "a 0.6 s TS whose PCR Media3's duration reader does not find");
        DEVIATIONS.put("m3/ts/sample_scte35.ts",
                "a 0.8 s TS: Media3 measures its PCRs, FFmpeg its timestamps");
        DEVIATIONS.put("m3/ts/sample_dts_hd_across_pes.ts",
                "ffprobe calls this DTS-HD stream mp3");
        DEVIATIONS.put("m3/ts/sample_dts_uhd.ts",
                "FFmpeg 9.1 does not read DTS:X (UHD); Java names DTS");
        DEVIATIONS.put("m3/ts/sample_latm.ts",
                "LATM AAC: FFmpeg's codec name aac_latm, Media3's audio/mp4a-latm is AAC");
        DEVIATIONS.put("m3/ts/sample_with_junk",
                "a TS with junk first: ffprobe takes it for MPEG-PS");
        DEVIATIONS.put("m3/ts/sample_with_sdt.ts",
                "an MPEG-2 PID with no data: FFmpeg names it from its stream type, Media3 has no format");
        DEVIATIONS.put("m3/wav/sample_ima_adpcm.wav",
                "IMA ADPCM WAV: Media3 decodes it to PCM; FFmpeg names the codec");
        DEVIATIONS.put("gen/av/mpeg2.mpg",
                "MPEG-PS: Media3 measures SCRs, FFmpeg timestamps (7% apart)");
        DEVIATIONS.put("m3/ts/sample_mpegh_bl_cicp1_cont.ts",
                "FFmpeg 9.1 has no MPEG-H reader (it guesses mp3); Java names MPEG-H");
        DEVIATIONS.put("m3/ts/sample_mpegh_bl_cicp1_cont_setrai_unsetdai.ts",
                "FFmpeg 9.1 has no MPEG-H reader (it guesses mp3); Java names MPEG-H");
        DEVIATIONS.put("m3/ts/sample_mpegh_bl_cicp1_cont_splitheader.ts",
                "FFmpeg 9.1 has no MPEG-H reader (it guesses mp3); Java names MPEG-H");
        DEVIATIONS.put("m3/ts/sample_mpegh_bl_cicp1_multi.ts",
                "FFmpeg 9.1 has no MPEG-H reader (it guesses mp3); Java names MPEG-H");
        DEVIATIONS.put("m3/ts/sample_mpegh_bl_cicp1_single.ts",
                "FFmpeg 9.1 has no MPEG-H reader (it guesses mp3); Java names MPEG-H");
        DEVIATIONS.put("m3/ts/sample_mpegh_bl_configchange_cont.ts",
                "FFmpeg 9.1 has no MPEG-H reader (it guesses mp3); Java names MPEG-H");
        DEVIATIONS.put("m3/ts/sample_mpegh_bl_configchange_multi.ts",
                "FFmpeg 9.1 has no MPEG-H reader (it guesses mp3); Java names MPEG-H");
        DEVIATIONS.put("m3/ts/sample_mpegh_bl_configchange_single.ts",
                "FFmpeg 9.1 has no MPEG-H reader (it guesses mp3); Java names MPEG-H");
        DEVIATIONS.put("m3/ts/sample_mpegh_lcbl_cicp1_cont.ts",
                "FFmpeg 9.1 has no MPEG-H reader (it guesses mp3); Java names MPEG-H");
        DEVIATIONS.put("m3/ts/sample_mpegh_lcbl_cicp1_multi.ts",
                "FFmpeg 9.1 has no MPEG-H reader (it guesses mp3); Java names MPEG-H");
        DEVIATIONS.put("m3/ts/sample_mpegh_lcbl_cicp1_single.ts",
                "FFmpeg 9.1 has no MPEG-H reader (it guesses mp3); Java names MPEG-H");
        DEVIATIONS.put("m3/ts/sample_mpegh_lcbl_configchange_cont.ts",
                "FFmpeg 9.1 has no MPEG-H reader (it guesses mp3); Java names MPEG-H");
        DEVIATIONS.put("m3/ts/sample_mpegh_lcbl_configchange_multi.ts",
                "FFmpeg 9.1 has no MPEG-H reader (it guesses mp3); Java names MPEG-H");
        DEVIATIONS.put("m3/ts/sample_mpegh_lcbl_configchange_single.ts",
                "FFmpeg 9.1 has no MPEG-H reader (it guesses mp3); Java names MPEG-H");
    }

    private static int hits(String path) {
        AtomicInteger n = HlsHarness.hits.get(path);
        return n != null ? n.get() : 0;
    }
}
