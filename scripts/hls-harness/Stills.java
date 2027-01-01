import com.solarized.firedown.hls.IntraPicture;
import com.solarized.firedown.hls.Keyframe;
import com.solarized.firedown.hls.KeyframeStill;
import com.solarized.firedown.hls.MediaProbe;
import com.solarized.firedown.hls.ProbeResult;
import com.solarized.firedown.hls.YuvFrame;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import okhttp3.OkHttpClient;

/**
 * Thumbnails without the phone's video decoders: MPEG-1, MPEG-2 and MPEG-4
 * Part 2 pictures decoded in Java (against FFmpeg's decode of the same
 * frame), VP8, Motion JPEG and AV1 keyframes as picture files (FFmpeg reads
 * them as such, and the same frame comes out), and the files no extractor
 * reads (MPEG-1 system streams, a MOV's unknown codecs).
 */
final class Stills {

    private Stills() {}

    private static Path dir;

    static void run(OkHttpClient client, Path root) throws Exception {
        HlsHarness.section("probe: pictures without the phone's video decoders");
        dir = root.resolve("stills");
        Files.createDirectories(dir);
        fixtures();

        for (String f : new String[] {"m2.ts", "m2_options.ts", "m2_fields_dct.ts", "m2_422.ts", "m2_422_fields.ts",
                "m2_hd.ts", "m1.mpg", "m1_cif.mpg", "m2_in_m1.mpg", "m2.vob", "m4.avi", "m4_aic.avi", "m4_mpegquant.avi",
                "m4_interlaced.avi", "m4_interlaced_noaic.avi", "m4_packets.avi", "m4_coarse.mp4", "m4_rate.mkv",
                "m4_adaptive.mkv",                 "xvid.avi"}) {
            Keyframe k = keyframe(f, 0, 0);
            IntraPicture p = k != null ? IntraPicture.decode(k) : null;
            double db = p != null ? psnr(p, dir.resolve(f)) : 0;
            // Only the rounding of the colours apart.
            HlsHarness.check(String.format("%s in Java: FFmpeg's picture (%.1f dB, %s)", f, db, k), db > 46);
        }
        damaged("m2_options.ts");
        damaged("m4_packets.avi");
        damaged("m4_mpegquant.avi");

        for (String f : new String[] {"vp8.webm:webp", "mjpeg.avi:jpg", "mjpeg.mov:jpg", "av1.mp4:avif",
                "av1_444_10.mkv:avif"}) {
            String name = f.substring(0, f.indexOf(':'));
            Keyframe k = keyframe(name, 0, 0);
            byte[] still = k != null ? KeyframeStill.of(k) : null;
            boolean same = false;
            if (still != null) {
                Path out = dir.resolve(name + "." + f.substring(f.indexOf(':') + 1));
                Files.write(out, still);
                Set<String> frames = Keyframes.frameMd5s(dir.resolve(name).toString());
                List<String> one = new ArrayList<>(Keyframes.frameMd5s(out.toString()));
                same = one.size() == 1 && frames.contains(one.get(0));
            }
            HlsHarness.check(name + ": its keyframe as a " + f.substring(f.indexOf(':') + 1) + " ("
                    + (still != null ? still.length : 0) + " bytes), one of the video's frames", same);
        }
        // AVI1 Motion JPEG: no Huffman tables of its own.
        Keyframe k = keyframe("mjpeg.avi", 0, 0);
        byte[] bare = without(k.data, 0xC4);
        byte[] whole = KeyframeStill.of(with(k, bare));
        Files.write(dir.resolve("bare.jpg"), bare);
        Files.write(dir.resolve("whole.jpg"), whole);
        HlsHarness.check("Motion JPEG without Huffman tables gets the standard ones (" + bare.length + " -> "
                        + whole.length + ")", huffman(whole).size() == 4
                && huffman(whole).equals(huffman(Files.readAllBytes(dir.resolve("mjpeg.avi.jpg"))))
                && Keyframes.frameMd5s(dir.resolve("whole.jpg").toString())
                .equals(Keyframes.frameMd5s(dir.resolve("mjpeg.avi.jpg").toString())));

        // Facts of what no extractor reads, against ffprobe.
        for (String f : new String[] {"m1.mpg", "m2_in_m1.mpg", "mjpeg.mov", "prores.mov"}) {
            ProbeResult r = probe(f, 0, 0);
            String want = ProbeHarness.runCapture("ffprobe", "-v", "error", "-show_entries",
                    "stream=codec_name,width,height,sample_rate:format=duration", "-of", "csv=p=0",
                    dir.resolve(f).toString()).trim().replace('\n', ' ');
            StringBuilder got = new StringBuilder();
            if (r != null) {
                for (ProbeResult.Stream s : r.streams) {
                    got.append(s.type == ProbeResult.VIDEO ? s.codecName + "," + s.width + "," + s.height
                            : s.codecName + "," + s.sampleRate).append(' ');
                }
            }
            double seconds = Double.parseDouble(want.substring(want.lastIndexOf(' ') + 1));
            boolean all = r != null && Math.abs(r.durationUs / 1e6 - seconds) < 0.1;
            for (String s : got.toString().trim().split(" ")) {
                all &= want.contains(s);
            }
            HlsHarness.check(f + ": listed as FFmpeg lists it (" + got + (r != null ? r.durationUs / 1e6 : 0) + " s; "
                    + want + ")", all && r.streams.size() == want.split(" ").length - 1);
        }

        planes("yuv420p", "bt601", false);
        planes("yuv420p", "bt709", false);
        planes("nv12", "bt709", false);
        planes("p010le", "bt2020", false);
        planes("p010le", "bt2020", true);

        // A broadcast stream's piece: its I pictures are no IDR.
        k = keyframe("recovery.ts", 0, 0);
        HlsHarness.check("a TS whose I pictures are no IDR: one of them (" + k + ")", k != null);
        if (k != null) {
            Keyframes.checkClip("recovery.ts", k, dir.resolve("open.ts"));
        }
        HlsHarness.check("a TS refreshed a part at a time: no picture half of an earlier one",
                keyframe("refresh.ts", 0, 0) == null);
        k = keyframe("open.ts", 0, 0);
        HlsHarness.check("a TS with an IDR as well: the IDR (" + k + ")", k != null && hasIdr(k.data));

        // Less than the frame: none, and told apart from a file with none.
        for (String f : new String[] {"big.mkv", "big.ts", "big.m3u8", "silent.mp3", "fade.ts"}) {
            MediaProbe p = new MediaProbe(client, new HashMap<>());
            p.setWantKeyframe(f.startsWith("big") ? 32 << 10 : 1 << 20);
            ProbeResult r = p.probeUrl(HlsHarness.base + "probe/stills/" + f);
            boolean big = f.startsWith("big");
            HlsHarness.check(f + (big ? ": a frame larger than the bytes allowed is said to be cut (" : ": not called cut (")
                    + (r != null ? r.keyframe + ", " + r.keyframeCut : "nothing") + ")",
                    r != null && r.keyframeCut == big && (!big || r.keyframe == null));
        }

        // Black at the start: the next read is further in.
        for (String f : new String[] {"fade.mp4", "fade.mkv", "fade.ts"}) {
            Keyframe first = keyframe(f, 0, 0);
            Keyframe later = keyframe(f, 1, 0);
            HlsHarness.check(f + ": a later frame when asked (" + first + " / " + later + ")",
                    first != null && later != null && later.timeUs > first.timeUs + 5_000_000);
        }
        // Dark for most of a minute, keyframes far apart: each step further than
        // the one before, never the same keyframe again.
        for (String f : new String[] {"dark.mp4", "dark.mkv", "dark.ts"}) {
            long[] at = new long[MediaProbe.LAST_KEYFRAME_STEP + 1];
            for (int s = 0; s < at.length; s++) {
                Keyframe d = keyframe(f, s, 0);
                at[s] = d != null ? d.timeUs : -1;
            }
            HlsHarness.check(f + ": three places, the last a minute in (" + Arrays.toString(at) + ")",
                    at[0] >= 0 && at[1] > at[0] && at[1] >= 11_900_000 && at[2] >= 59_900_000 && at[2] <= 95_000_000);
        }
    }

    private static boolean hasIdr(byte[] d) {
        for (int i = 0; i + 3 < d.length; i++) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1 && (d[i + 3] & 0x1F) == 5) return true;
        }
        return false;
    }

    private static ProbeResult probe(String f, int step, long atUs) throws Exception {
        MediaProbe p = new MediaProbe(new OkHttpClient(), new HashMap<>());
        p.setWantKeyframe(4 << 20);
        p.setKeyframeStep(step);
        p.setKeyframeAt(atUs);
        try (FileChannel c = FileChannel.open(dir.resolve(f), StandardOpenOption.READ)) {
            return p.probeFile(c);
        }
    }

    private static Keyframe keyframe(String f, int step, long atUs) throws Exception {
        ProbeResult r = probe(f, step, atUs);
        return r != null ? r.keyframe : null;
    }

    private static Keyframe with(Keyframe k, byte[] data) throws Exception {
        java.lang.reflect.Constructor<Keyframe> c = Keyframe.class.getDeclaredConstructor(
                androidx.media3.common.Format.class, byte[].class, long.class);
        c.setAccessible(true);
        return c.newInstance(k.format, data, k.timeUs);
    }

    /** A JPEG's Huffman tables by class and number. */
    private static java.util.Map<Integer, String> huffman(byte[] d) {
        java.util.Map<Integer, String> out = new HashMap<>();
        for (int p = 2; (d[p + 1] & 0xFF) != 0xDA; p += 2 + ((d[p + 2] & 0xFF) << 8 | d[p + 3] & 0xFF)) {
            int end = p + 2 + ((d[p + 2] & 0xFF) << 8 | d[p + 3] & 0xFF);
            for (int t = p + 4; (d[p + 1] & 0xFF) == 0xC4 && t < end; ) {
                int n = 17;
                for (int i = 1; i <= 16; i++) n += d[t + i] & 0xFF;
                out.put(d[t] & 0xFF, Arrays.toString(Arrays.copyOfRange(d, t + 1, t + n)));
                t += n;
            }
        }
        return out;
    }

    /** The JPEG without its segments of one marker. */
    private static byte[] without(byte[] d, int marker) {
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        o.write(d, 0, 2);
        int p = 2;
        while ((d[p + 1] & 0xFF) != 0xDA) {
            int n = 2 + ((d[p + 2] & 0xFF) << 8 | d[p + 3] & 0xFF);
            if ((d[p + 1] & 0xFF) != marker) o.write(d, p, n);
            p += n;
        }
        o.write(d, p, d.length - p);
        return o.toByteArray();
    }

    /** Broken bytes: a picture or none, never an exception, never for long. */
    private static void damaged(String f) throws Exception {
        Keyframe k = keyframe(f, 0, 0);
        Random random = new Random(3);
        ExecutorService one = Executors.newSingleThreadExecutor();
        String bad = null;
        int pictures = 0;
        try {
            for (int i = 0; i < 300 && bad == null; i++) {
                byte[] d = k.data.clone();
                for (int n = 1 + random.nextInt(20); n > 0; n--) {
                    d[random.nextInt(d.length)] = (byte) random.nextInt(256);
                }
                if (i % 10 == 0) d = Arrays.copyOf(d, random.nextInt(d.length));
                Keyframe broken = with(k, d);
                Future<IntraPicture> p = one.submit(() -> IntraPicture.decode(broken));
                try {
                    pictures += p.get(5, java.util.concurrent.TimeUnit.SECONDS) != null ? 1 : 0;
                } catch (Exception e) {
                    bad = "round " + i + ": " + e;
                }
            }
        } finally {
            one.shutdownNow();
        }
        HlsHarness.check(f + " damaged 300 ways: a picture or none (" + pictures + " pictures" + (bad != null ? ", "
                + bad : "") + ")", bad == null && pictures > 100);
    }

    /** A decoder's planes ({@link YuvFrame}) against FFmpeg's own conversion, or for PQ its tone mapping's light. */
    private static void planes(String layout, String matrix, boolean pq) throws Exception {
        int w = 352;
        int h = 288;
        String tag = layout + "_" + matrix + (pq ? "_pq" : "");
        // Smooth colours: chroma taken by its nearest sample is then the picture's.
        String in = "-f lavfi -i gradients=s=352x288:c0=red:c1=blue:c2=white:c3=green:n=4:seed=5:duration=1:rate=1,format=rgb48le ";
        String to = "scale=out_color_matrix=" + (matrix.equals("bt2020") ? "bt2020nc" : matrix) + ":out_range=tv,format=" + layout;
        Keyframes.ff(dir, in + "-frames:v 1 -vf " + to + " -f rawvideo " + tag + ".yuv");
        ByteBuffer d = ByteBuffer.wrap(Files.readAllBytes(dir.resolve(tag + ".yuv")));
        YuvFrame f = new YuvFrame();
        int b = layout.equals("p010le") ? 2 : 1;
        boolean planar = layout.equals("yuv420p");
        f.wide = b == 2;
        f.y = d;
        f.yRow = w * b;
        f.yPixel = b;
        f.uRow = f.vRow = planar ? w / 2 : w * b;
        f.uPixel = f.vPixel = planar ? 1 : 2 * b;
        f.u = ByteBuffer.wrap(d.array(), w * h * b, d.capacity() - w * h * b).slice();
        int v = w * h * b + (planar ? w * h / 4 : b);
        f.v = ByteBuffer.wrap(d.array(), v, d.capacity() - v).slice();
        f.left = 16;
        f.top = 8;
        f.width = w - 32;
        f.height = h - 16;
        f.matrix = matrix.equals("bt601") ? YuvFrame.BT601 : matrix.equals("bt709") ? YuvFrame.BT709 : YuvFrame.BT2020;
        f.pq = pq;
        int[] px = f.argb(3);
        Keyframes.ff(dir, in + "-frames:v 1 -vf format=rgb24 -f rawvideo " + tag + ".rgb");
        byte[] want = Files.readAllBytes(dir.resolve(tag + ".rgb"));
        long off = 0;
        int darker = 0;
        int n = 0;
        int cols = IntraPicture.sampled(f.width, 3);
        for (int i = 0; i < px.length; i++) {
            int at = ((8 + i / cols * 3) * w + 16 + i % cols * 3) * 3;
            for (int c = 0; c < 3; c++, n++) {
                int got = px[i] >> 16 - 8 * c & 0xFF;
                off += Math.abs(got - (want[at + c] & 0xFF));
                darker += got < (want[at + c] & 0xFF) - 2 ? 1 : 0;
            }
        }
        double mean = off / (double) n;
        // The same signal read as PQ is a far brighter scene: brought to the screen's range, never as it was.
        HlsHarness.check(String.format("%s planes, %s%s: %.2f off FFmpeg's pixels", layout, matrix, pq ? " PQ" : "", mean),
                pq ? mean > 8 : mean < 1.5);
        if (pq) {
            int grey = pqGrey(0.58);
            HlsHarness.check("PQ: white at 203 nits is a light grey, 10 000 nits white (" + grey + ", " + pqGrey(1) + ")",
                    grey > 170 && grey < 215 && pqGrey(1) > 250 && pqGrey(0) == 0);
        }
    }

    /** What one grey of this PQ signal becomes. */
    private static int pqGrey(double signal) {
        YuvFrame f = new YuvFrame();
        f.y = ByteBuffer.wrap(new byte[] {(byte) Math.round(16 + 219 * signal)});
        f.u = f.v = ByteBuffer.wrap(new byte[] {(byte) 128});
        f.yPixel = f.uPixel = f.vPixel = 1;
        f.width = f.height = 1;
        f.matrix = YuvFrame.BT2020;
        f.pq = true;
        return f.argb(1)[0] & 0xFF;
    }

    /** Against the nearest of FFmpeg's first frames, in RGB. */
    private static double psnr(IntraPicture p, Path file) throws Exception {
        int[] px = p.argb(1);
        byte[] mine = new byte[px.length * 3];
        for (int i = 0; i < px.length; i++) {
            mine[i * 3] = (byte) (px[i] >> 16);
            mine[i * 3 + 1] = (byte) (px[i] >> 8);
            mine[i * 3 + 2] = (byte) px[i];
        }
        Process q = new ProcessBuilder("ffmpeg", "-v", "error", "-i", file.toString(), "-frames:v", "30", "-vf",
                "scale=in_color_matrix=" + (p.height >= 720 ? "bt709" : "bt601") + ":flags=neighbor,format=rgb24",
                "-fps_mode", "passthrough", "-f", "rawvideo", "-")
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        double best = 0;
        byte[] frame;
        while ((frame = q.getInputStream().readNBytes(mine.length)).length == mine.length) {
            double e = 0;
            for (int i = 0; i < mine.length; i++) {
                int d = (mine[i] & 0xFF) - (frame[i] & 0xFF);
                e += d * d;
            }
            best = Math.max(best, e == 0 ? 99 : 10 * Math.log10(255.0 * 255 * mine.length / e));
        }
        q.waitFor();
        return best;
    }

    private static void fixtures() throws Exception {
        if (Files.exists(dir.resolve(".done"))) return;
        String sd = "-f lavfi -i testsrc2=size=720x576:rate=25:duration=0.5,noise=alls=12:allf=t ";
        // Two moments in the two fields: only a field DCT codes that cheaply.
        String laced = "-f lavfi -i testsrc2=size=720x576:rate=50:duration=1,scroll=h=0.03,tinterlace=interleave_top ";
        String small = "-f lavfi -i testsrc2=size=640x360:rate=25:duration=1 ";
        String tone = "-f lavfi -i sine=frequency=440:sample_rate=44100:duration=3 ";
        String clip = "-f lavfi -i testsrc2=size=352x288:rate=25:duration=3 ";
        String fade = "-f lavfi -i color=c=black:size=320x180:rate=25:duration=5 "
                + "-f lavfi -i testsrc2=size=320x180:rate=25:duration=55 -filter_complex concat=n=2:v=1 "
                + "-c:v libx264 -preset ultrafast -g 25 -pix_fmt yuv420p ";
        // Keyframes far apart, the second still in the dark (a film's opening).
        String dark = "-f lavfi -i color=c=black:size=160x90:rate=10:duration=50 "
                + "-f lavfi -i testsrc2=size=160x90:rate=10:duration=190 -filter_complex concat=n=2:v=1 "
                + "-c:v libx264 -preset ultrafast -g 10000 -sc_threshold 0 -force_key_frames 0,3.1,20,70,120,200"
                + " -pix_fmt yuv420p ";
        List<String> all = List.of(
                sd + "-c:v mpeg2video -q:v 4 m2.ts",
                sd + "-c:v mpeg2video -q:v 4 -qmax 28 -intra_vlc 1 -alternate_scan 1 -non_linear_quant 1 -dc 10 m2_options.ts",
                laced + "-c:v mpeg2video -q:v 5 -flags +ildct+ilme m2_fields_dct.ts",
                sd + "-c:v mpeg2video -pix_fmt yuv422p -q:v 6 m2_422.ts",
                laced + "-c:v mpeg2video -pix_fmt yuv422p -q:v 4 -flags +ildct -dc 9 m2_422_fields.ts",
                sd + "-c:v mpeg2video -s 1920x1080 -q:v 3 m2_hd.ts",
                clip + tone + "-c:v mpeg1video -q:v 4 -c:a mp2 m1.mpg",
                clip + "-c:v mpeg1video -q:v 2 m1_cif.mpg",
                clip + tone + "-c:v mpeg2video -q:v 3 -c:a mp2 m2_in_m1.mpg",
                clip + tone + "-c:v mpeg2video -q:v 3 -c:a mp2 -f vob -preload 0 m2.vob",
                sd + "-c:v mpeg4 -q:v 4 m4.avi",
                sd + "-c:v mpeg4 -q:v 12 -lumi_mask 0.4 -flags +aic m4_aic.avi",
                sd + "-c:v mpeg4 -mpeg_quant 1 -q:v 3 m4_mpegquant.avi",
                laced + "-c:v mpeg4 -flags +ildct+aic -q:v 5 m4_interlaced.avi",
                laced + "-c:v mpeg4 -flags +ildct -alternate_scan 1 -q:v 7 m4_interlaced_noaic.avi",
                sd + "-c:v mpeg4 -ps 900 -q:v 6 m4_packets.avi",
                sd + "-c:v mpeg4 -q:v 25 -s 1280x720 m4_coarse.mp4",
                sd + "-c:v mpeg4 -b:v 700k -s 640x480 m4_rate.mkv",
                "-f lavfi -i mandelbrot=size=640x480:rate=25 -t 0.5 -c:v mpeg4 -b:v 3M -lumi_mask 0.9 -scplx_mask 0.6"
                        + " -tcplx_mask 0.5 -flags +aic m4_adaptive.mkv",
                small + "-c:v libvpx -b:v 800k vp8.webm",
                small + "-c:v mjpeg -huffman default -q:v 4 mjpeg.avi",
                small + "-c:v mjpeg -q:v 4 mjpeg.mov",
                small + "-c:v prores prores.mov",
                small + "-c:v libaom-av1 -cpu-used 8 -frames:v 5 av1.mp4",
                small + "-c:v libaom-av1 -cpu-used 8 -pix_fmt yuv444p10le -frames:v 3 av1_444_10.mkv",
                "-f lavfi -i testsrc2=size=320x180:rate=25:duration=4 -c:v libx264 -x264-params keyint=25:open-gop=1"
                        + " -bf 2 -pix_fmt yuv420p open.ts",
                "-f lavfi -i testsrc2=size=1280x720:rate=25:duration=1,noise=alls=60:allf=t -c:v libx264 -crf 4"
                        + " -pix_fmt yuv420p big.mkv",
                tone + "-c:a libmp3lame silent.mp3",
                fade + "fade.mp4", fade + "fade.mkv", fade + "-f hls -hls_time 60 fade.m3u8",
                dark + "dark.mp4", dark + "dark.mkv", dark + "dark.ts");
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<?>> jobs = new ArrayList<>();
        for (String a : all) {
            jobs.add(pool.submit(() -> {
                Keyframes.ff(dir, a);
                return null;
            }));
        }
        for (Future<?> j : jobs) j.get();
        pool.shutdown();
        Files.move(dir.resolve("fade0.ts"), dir.resolve("fade.ts"));
        Keyframes.ff(dir, "-i big.mkv -c copy big.ts");
        Files.writeString(dir.resolve("big.m3u8"), "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\nbig.ts\n#EXT-X-ENDLIST\n");
        // The second second on: it opens with an I picture that is no IDR.
        Keyframes.ff(dir, "-i open.ts -c copy -f segment -segment_time 1 -segment_list_type flat piece%d.ts");
        Files.move(dir.resolve("piece1.ts"), dir.resolve("recovery.ts"));
        // Each I picture's second slice said to be a P slice (slice_type 7 -> 5).
        Keyframes.ff(dir, "-f lavfi -i testsrc2=size=320x180:rate=25:duration=4 -c:v libx264"
                + " -x264-params keyint=25:open-gop=1:slices=2 -bf 2 -pix_fmt yuv420p two.ts");
        Keyframes.ff(dir, "-i two.ts -c copy -f segment -segment_time 1 -segment_list_type flat half%d.ts");
        byte[] d = Files.readAllBytes(dir.resolve("half1.ts"));
        int patched = 0;
        for (int i = 0; i + 8 < d.length; i++) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1 && (d[i + 3] & 0x1F) == 1 && (d[i + 4] & 0x80) == 0) {
                StringBuilder b = new StringBuilder();
                for (int n = 4; n < 8; n++) b.append(String.format("%8s", Integer.toBinaryString(d[i + n] & 0xFF)).replace(' ', '0'));
                int zeros = b.indexOf("1");
                int at = zeros * 2 + 1;
                if (b.substring(at, at + 7).equals("0001000")) {
                    b.replace(at, at + 7, "0011000");
                    for (int n = 4; n < 8; n++) d[i + n] = (byte) Integer.parseInt(b.substring((n - 4) * 8, (n - 3) * 8), 2);
                    patched++;
                }
            }
        }
        HlsHarness.check("the fixture's I pictures found (" + patched + ")", patched > 0);
        Files.write(dir.resolve("refresh.ts"), d);
        // Xvid's own stream: the harness's FFmpeg has no encoder for it.
        Files.copy(Path.of(System.getenv("PROBE_FIXTURES"), "xvid.avi"), dir.resolve("xvid.avi"));
        Files.writeString(dir.resolve(".done"), "");
    }
}
