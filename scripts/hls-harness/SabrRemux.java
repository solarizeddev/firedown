import com.solarized.firedown.hls.HlsUnsupportedException;
import com.solarized.firedown.hls.TrackMerger;
import com.solarized.firedown.hls.Uninterruptible;
import com.solarized.firedown.sabr.Fmp4Muxer;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * The SABR download's repair without FFmpeg: the real {@link Fmp4Muxer} is
 * fed DASH segments FFmpeg made (an init and fragments per track, the shape
 * YouTube's stream hands over), and {@link TrackMerger#remuxFile} rewrites its
 * output as a classic MP4. Checked with ffprobe: every frame of both tracks,
 * the duration, a clean decode, the tags, no fragments left; a file cut inside
 * a fragment keeps what came before it; a muxer that gave up on a torn
 * fragment is repaired up to it; a stop leaves nothing.
 */
final class SabrRemux {

    private SabrRemux() {}

    static void run() throws Exception {
        Path dir = HlsHarness.work.resolve("sabr");
        Files.createDirectories(dir);
        // Two seconds a fragment, as YouTube's; the last one shorter.
        HlsHarness.exec("ffmpeg", "-loglevel", "error", "-y",
                "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=30",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000", "-t", "11",
                "-map", "0:v", "-map", "1:a",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-g", "60", "-keyint_min", "60",
                "-sc_threshold", "0", "-c:a", "aac", "-b:a", "128k",
                "-f", "dash", "-seg_duration", "2", "-use_template", "1", "-use_timeline", "0",
                "-init_seg_name", "init-$RepresentationID$.m4s",
                "-media_seg_name", "chunk-$RepresentationID$-$Number%05d$.m4s",
                dir.resolve("manifest.mpd").toString());
        List<Path> video = chunks(dir, "0");
        List<Path> audio = chunks(dir, "1");
        check(video.size() >= 5 && audio.size() >= 5, "sabr: fixtures made ("
                + video.size() + " video, " + audio.size() + " audio fragments)");

        // 1. A whole download.
        Path inline = dir.resolve("inline.mp4");
        mux(inline, dir, video, audio, -1);
        int vIn = HlsHarness.frames(inline, "v:0");
        int aIn = HlsHarness.frames(inline, "a:0");
        Path out = dir.resolve("remux.mp4");
        TrackMerger m = merger();
        TrackMerger.Result r = m.remuxFile(inline.toFile(), out.toFile(), null);
        check(HlsHarness.frames(out, "v:0") == vIn, "sabr whole: every video frame ("
                + HlsHarness.frames(out, "v:0") + " of " + vIn + ")");
        check(HlsHarness.frames(out, "a:0") == aIn, "sabr whole: every audio frame ("
                + HlsHarness.frames(out, "a:0") + " of " + aIn + ")");
        double dIn = HlsHarness.duration(inline);
        double dOut = HlsHarness.duration(out);
        check(Math.abs(dIn - dOut) < 0.1, "sabr whole: duration " + dOut + " (inline " + dIn + ")");
        check(HlsHarness.decodeErrors(out).isEmpty(), "sabr whole: decodes clean");
        check(!contains(out, "moof"), "sabr whole: a classic MP4, no fragments left");
        check("A title".equals(tag(out, "title")), "sabr whole: the title tag kept");
        check(!r.stopped && r.samples == vIn + aIn, "sabr whole: result counts " + r.samples);
        double offIn = HlsHarness.firstPts(inline, "a:0") - HlsHarness.firstPts(inline, "v:0");
        double offOut = HlsHarness.firstPts(out, "a:0") - HlsHarness.firstPts(out, "v:0");
        check(Math.abs(offIn - offOut) < 0.005, "sabr whole: A/V offset kept, the priming edit included ("
                + offOut + " vs " + offIn + ")");
        // The source's 11 s at 48 kHz, priming and padding left out. Not the
        // inline file's decode: its audio edit says "to the end" (length 0),
        // so a decoder that honours an edit's length (FFmpeg 9.1) plays its
        // last frame's 384 padding samples there, and not in the remux.
        long want = 11L * 48_000 * 2;
        check(pcmBytes(out) == want, "sabr whole: the sound decodes to the source's 11 s, priming and padding"
                + " left out (" + pcmBytes(out) + " vs " + want + ", inline " + pcmBytes(inline) + ")");

        check(offset(out, "moov") < offset(out, "mdat"), "sabr whole: the index before the media");

        // 1b. Interrupted all along (a Finish, the system timeout): a read
        // through a FileChannel would be closed under it.
        Path intOut = dir.resolve("interrupted-remux.mp4");
        TrackMerger mi = merger();
        Thread worker = Thread.currentThread();
        Thread storm = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                worker.interrupt();
                try {
                    Thread.sleep(1);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        storm.start();
        String intError = null;
        try {
            // As SabrStrategy runs it: Media3's reads throw on an interrupted thread.
            intError = Uninterruptible.run("sabr-finish", () -> {
                mi.remuxFile(inline.toFile(), intOut.toFile(), null);
                return null;
            }, "the remux threw");
        } finally {
            storm.interrupt();
            storm.join();
            Thread.interrupted();
        }
        check(intError == null && HlsHarness.framesQuiet(intOut, "v:0") == vIn,
                "sabr interrupted: every frame written all the same ("
                        + (intError != null ? intError : HlsHarness.framesQuiet(intOut, "v:0") + " of " + vIn) + ")");

        // 1c. The download ended before the first audio fragment: the video alone.
        Path noAudio = dir.resolve("noaudio.mp4");
        muxVideoOnly(noAudio, dir, video);
        Path noAudioOut = dir.resolve("noaudio-remux.mp4");
        String naError = null;
        try {
            merger().remuxFile(noAudio.toFile(), noAudioOut.toFile(), null);
        } catch (Exception e) {
            naError = e.toString();
        }
        check(naError == null && HlsHarness.framesQuiet(noAudioOut, "v:0") == vIn
                        && HlsHarness.framesQuiet(noAudioOut, "a:0") == 0,
                "sabr no audio: the video written alone (" + (naError != null ? naError
                        : HlsHarness.framesQuiet(noAudioOut, "v:0") + " frames") + ")");

        // 2. The file ends inside a fragment: what came before is kept.
        Path cut = dir.resolve("cut.mp4");
        Files.copy(inline, cut, StandardCopyOption.REPLACE_EXISTING);
        try (RandomAccessFile f = new RandomAccessFile(cut.toFile(), "rw")) {
            f.setLength(f.length() * 6 / 10);
        }
        Path cutOut = dir.resolve("cut-remux.mp4");
        TrackMerger mc = merger();
        boolean threw = false;
        try {
            mc.remuxFile(cut.toFile(), cutOut.toFile(), null);
        } catch (IOException e) {
            threw = true;
        }
        int vCut = HlsHarness.framesQuiet(cutOut, "v:0");
        check(threw && mc.indexWritten(), "sabr cut: the break is reported, the index written");
        check(vCut > vIn / 3 && vCut < vIn, "sabr cut: the frames before the break ("
                + vCut + " of " + vIn + ")");
        check(HlsHarness.decodeErrors(cutOut).isEmpty(), "sabr cut: decodes clean");
        double cutV = streamDuration(cutOut, "v:0");
        double cutA = streamDuration(cutOut, "a:0");
        check(Math.abs(cutV - cutA) < 0.1, "sabr cut: the tracks end together (video " + cutV + ", audio " + cutA + ")");

        // 3. The muxer gave up on a torn fragment after its header.
        Path gaveUp = dir.resolve("gaveup.mp4");
        Fmp4Muxer mux = mux(gaveUp, dir, video, audio, 3);
        check(mux.hasHeader(), "sabr gave up: the header was written");
        Path gaveOut = dir.resolve("gaveup-remux.mp4");
        TrackMerger mg = merger();
        try {
            mg.remuxFile(gaveUp.toFile(), gaveOut.toFile(), null);
        } catch (IOException e) {
            // A torn tail is reported; what came before is kept.
        }
        int vGave = HlsHarness.framesQuiet(gaveOut, "v:0");
        check(vGave >= 3 * 60 && vGave < vIn, "sabr gave up: the fragments before the torn one ("
                + vGave + " video frames)");
        check(HlsHarness.framesQuiet(gaveOut, "a:0") > 0, "sabr gave up: its sound too");
        check(HlsHarness.decodeErrors(gaveOut).isEmpty(), "sabr gave up: decodes clean");

        // 4. A stop before it starts leaves nothing.
        Path stopOut = dir.resolve("stop-remux.mp4");
        TrackMerger ms = merger();
        ms.stop();
        boolean refused = false;
        try {
            ms.remuxFile(inline.toFile(), stopOut.toFile(), null);
        } catch (HlsUnsupportedException e) {
            refused = true;
        }
        check(refused && !Files.exists(stopOut), "sabr stop: nothing written");
    }

    private static void check(boolean c, String m) {
        HlsHarness.check(m, c);
    }

    private static TrackMerger merger() {
        TrackMerger m = new TrackMerger(null, Collections.emptyMap());
        m.setTags(Map.of("title", "A title", "artist", "An author"));
        return m;
    }

    /**
     * Feeds the fragments in time order, as the downloader does; with {@code tornAfter}
     * >= 0 the video fragment after that many is cut in half, and the muxer gives up.
     */
    private static Fmp4Muxer mux(Path output, Path dir, List<Path> video, List<Path> audio, int tornAfter)
            throws IOException {
        Files.deleteIfExists(output);
        Fmp4Muxer mux = new Fmp4Muxer(output.toFile(), 11_000);
        mux.setTags(Map.of("title", "A title", "artist", "An author"));
        mux.onSegment(false, true, 0, Files.readAllBytes(dir.resolve("init-0.m4s")));
        mux.onSegment(true, true, 0, Files.readAllBytes(dir.resolve("init-1.m4s")));
        int n = Math.max(video.size(), audio.size());
        for (int i = 0; i < n; i++) {
            if (i < video.size()) {
                byte[] b = Files.readAllBytes(video.get(i));
                if (tornAfter >= 0 && i == tornAfter) {
                    byte[] half = new byte[b.length / 2];
                    System.arraycopy(b, 0, half, 0, half.length);
                    b = half;
                }
                mux.onSegment(false, false, lengthMs(i), b);
            }
            if (i < audio.size()) {
                mux.onSegment(true, false, lengthMs(i), Files.readAllBytes(audio.get(i)));
            }
        }
        mux.close();
        return mux;
    }

    /** Two seconds a fragment, the last of the 11 s clip one. */
    private static long lengthMs(int i) {
        return Math.min(2000, 11_000 - i * 2000L);
    }

    /** The video alone: the audio's init given, no audio fragment. */
    private static void muxVideoOnly(Path output, Path dir, List<Path> video) throws IOException {
        Files.deleteIfExists(output);
        Fmp4Muxer mux = new Fmp4Muxer(output.toFile(), 11_000);
        mux.onSegment(false, true, 0, Files.readAllBytes(dir.resolve("init-0.m4s")));
        mux.onSegment(true, true, 0, Files.readAllBytes(dir.resolve("init-1.m4s")));
        for (int i = 0; i < video.size(); i++) {
            mux.onSegment(false, false, lengthMs(i), Files.readAllBytes(video.get(i)));
        }
        mux.close();
    }

    private static double streamDuration(Path f, String t) throws Exception {
        List<Double> p = HlsHarness.ptsList(f, t);
        if (p.isEmpty()) return 0;
        return Collections.max(p) - Collections.min(p);
    }

    /** The first top-level box of this type, or Long.MAX_VALUE. */
    private static long offset(Path f, String type) throws IOException {
        try (RandomAccessFile r = new RandomAccessFile(f.toFile(), "r")) {
            long pos = 0;
            byte[] h = new byte[16];
            while (pos + 8 <= r.length()) {
                r.seek(pos);
                r.readFully(h, 0, 8);
                long size = ((h[0] & 0xFFL) << 24) | ((h[1] & 0xFFL) << 16) | ((h[2] & 0xFFL) << 8) | (h[3] & 0xFFL);
                String t = new String(h, 4, 4, StandardCharsets.ISO_8859_1);
                if (size == 1) {
                    r.readFully(h, 8, 8);
                    size = 0;
                    for (int i = 8; i < 16; i++) size = (size << 8) | (h[i] & 0xFFL);
                } else if (size == 0) {
                    size = r.length() - pos;
                }
                if (t.equals(type)) return pos;
                if (size < 8) return Long.MAX_VALUE;
                pos += size;
            }
            return Long.MAX_VALUE;
        }
    }

    private static List<Path> chunks(Path dir, String id) throws IOException {
        List<Path> out = new ArrayList<>();
        for (int i = 1; ; i++) {
            Path p = dir.resolve(String.format("chunk-%s-%05d.m4s", id, i));
            if (!Files.exists(p)) {
                return out;
            }
            out.add(p);
        }
    }

    private static boolean contains(Path f, String box) throws IOException {
        byte[] b = Files.readAllBytes(f);
        byte[] k = box.getBytes(StandardCharsets.ISO_8859_1);
        outer:
        for (int i = 0; i + k.length <= b.length; i++) {
            for (int j = 0; j < k.length; j++) {
                if (b[i + j] != k[j]) continue outer;
            }
            return true;
        }
        return false;
    }

    /** Decoded mono 16-bit bytes: priming that plays adds 2 bytes a sample. */
    private static long pcmBytes(Path f) throws Exception {
        Path pcm = f.resolveSibling(f.getFileName() + ".pcm");
        HlsHarness.exec("ffmpeg", "-v", "error", "-y", "-i", f.toString(), "-map", "0:a", "-f", "s16le", "-ac", "1",
                pcm.toString());
        return Files.size(pcm);
    }

    private static String tag(Path f, String name) throws Exception {
        return HlsHarness.exec("ffprobe", "-v", "error", "-show_entries", "format_tags=" + name,
                "-of", "csv=p=0", f.toString()).trim();
    }
}
