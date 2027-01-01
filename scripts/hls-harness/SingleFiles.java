import com.solarized.firedown.hls.HlsDownloader;
import com.solarized.firedown.hls.HlsUnsupportedException;
import com.solarized.firedown.hls.MediaFileKind;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * One media file, not a playlist, on the Java path: what a URL serves is
 * classified from its head (MediaFileKind), HlsDownloader.load reads only
 * that head of a non-playlist, and a single MPEG-TS or fragmented MP4 file is
 * remuxed as a one-segment playlist (HlsDownloader.downloadFile), compared
 * with FFmpeg's own {@code -c copy} remux of the same file.
 */
final class SingleFiles {

    private SingleFiles() {
    }

    static final String AV = "-f lavfi -i testsrc2=size=320x240:rate=25 -f lavfi -i sine=frequency=440:sample_rate=44100";
    static final String H264 = "-c:v libx264 -g 25 -bf 2 -pix_fmt yuv420p -preset ultrafast";
    static final String AAC = "-c:a aac -b:a 96k";

    static void run() throws Exception {
        fixtures();
        routes();
        rawMimes();
        loads();
        remuxes();
    }

    static void fixtures() throws Exception {
        String f = "files";
        HlsHarness.ff(f, AV + " -t 20 " + H264 + " " + AAC + " -f mpegts files/plain.ts");
        HlsHarness.ff(f, AV + " -t 8 " + H264 + " " + AAC + " -movflags frag_keyframe+empty_moov+default_base_moof files/frag.mp4");
        HlsHarness.ff(f, AV + " -t 4 " + H264 + " " + AAC + " -movflags +faststart files/classic.mp4");
        HlsHarness.ff(f, AV + " -t 4 " + H264 + " " + AAC + " files/classic_end.mp4");
        HlsHarness.ff(f, AV + " -t 3 " + H264 + " " + AAC + " files/a.mkv");
        HlsHarness.ff(f, AV + " -t 2 -c:v libvpx -deadline realtime -cpu-used 8 -b:v 200k -c:a libopus files/a.webm");
        HlsHarness.ff(f, AV + " -t 3 " + H264 + " " + AAC + " -f flv files/a.flv");
        HlsHarness.ff(f, AV + " -t 3 -c:v mpeg2video -c:a mp2 -f mpeg files/a.mpg");
        HlsHarness.ff(f, "-f lavfi -i sine=frequency=440:sample_rate=48000 -t 3 -c:a libopus files/a.opus");
        HlsHarness.ff(f, "-f lavfi -i sine=frequency=440:sample_rate=44100 -t 3 -c:a flac files/a.flac");
        HlsHarness.ff(f, "-f lavfi -i sine=frequency=440:sample_rate=44100 -t 3 files/a.wav");
        HlsHarness.ff(f, AV + " -t 2 -c:v wmv2 -c:a wmav2 -f asf files/a.wmv");
        HlsHarness.ff(f, "-f lavfi -i sine=frequency=440:sample_rate=44100 -t 3 -c:a wmav2 -f asf files/a.wma");
        HlsHarness.ff(f, "-f lavfi -i sine=frequency=440:sample_rate=44100 -t 3 files/a.aiff");
        HlsHarness.ff(f, "-f lavfi -i sine=frequency=440:sample_rate=44100 -t 3 files/a.caf");
        HlsHarness.ff(f, "-f lavfi -i sine=frequency=440:sample_rate=44100 -t 3 " + AAC + " -f adts files/a.aac");
        HlsHarness.ff(f, "-f lavfi -i sine=frequency=440:sample_rate=44100 -t 5 -c:a libmp3lame files/a_raw.mp3");
        // An MP3 whose ID3 tag (its cover) is larger than the head read.
        HlsHarness.ff(f, "-f lavfi -i nullsrc=s=700x700,geq=random(1)*255:random(1)*255:random(1)*255 -frames:v 1 files/cover.png");
        HlsHarness.ff(f, "-i files/a_raw.mp3 -i files/cover.png -map 0 -map 1 -c copy -id3v2_version 3 files/cover.mp3");
        // Two programs: the first (320x240) is the one downloaded.
        HlsHarness.ff(f, AV + " -f lavfi -i testsrc=size=160x120:rate=25 -f lavfi -i sine=frequency=880:sample_rate=44100 -t 6"
                + " -map 0:v -map 1:a -map 2:v -map 3:a " + H264 + " " + AAC
                + " -program title=one:st=0:st=1 -program title=two:st=2:st=3 -f mpegts files/multi.ts");
        HlsHarness.ff("files/dash", AV + " -t 4 " + H264 + " " + AAC + " -f dash files/dash/m.mpd");
        // A PNG before the TS (the obfuscated-segment trick), and junk before it.
        HlsHarness.ff(f, "-f lavfi -i color=red:s=16x16 -frames:v 1 files/p.png");
        Path w = HlsHarness.work;
        byte[] ts = Files.readAllBytes(w.resolve("files/plain.ts"));
        Files.write(w.resolve("files/png.ts"), concat(Files.readAllBytes(w.resolve("files/p.png")), ts));
        byte[] junk = new byte[777];
        Arrays.fill(junk, (byte) 1);
        Files.write(w.resolve("files/junk.ts"), concat(junk, ts));
        Files.writeString(w.resolve("files/page.html"), "<!DOCTYPE html>\n<html><body>Sign in</body></html>\n");
        Files.writeString(w.resolve("files/error.json"), "{\"error\":\"forbidden\"}");
        // A DASH manifest whose root element comes after a long comment.
        String mpd = Files.readString(w.resolve("files/dash/m.mpd"));
        int root = mpd.indexOf("<MPD");
        Files.writeString(w.resolve("files/dash/comment.mpd"), "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<!-- "
                + "licence text ".repeat(200) + "-->\n" + mpd.substring(root));
        // An MP4 holding only audio, under the isom brand (no M4A brand to say so).
        HlsHarness.ff(f, "-f lavfi -i sine=frequency=440:sample_rate=44100 -t 3 " + AAC + " -f mp4 files/audio_isom.mp4");
        // ADTS AAC behind an ID3 tag larger than the head.
        byte[] cov = Files.readAllBytes(w.resolve("files/cover.mp3"));
        int tag = 10 + (((cov[6] & 0x7F) << 21) | ((cov[7] & 0x7F) << 14) | ((cov[8] & 0x7F) << 7) | (cov[9] & 0x7F));
        Files.write(w.resolve("files/cover.aac"), concat(Arrays.copyOf(cov, tag), Files.readAllBytes(w.resolve("files/a.aac"))));
        // A playlist with a BOM and blank lines first is still a playlist.
        String pl = Files.readString(w.resolve("basic/index.m3u8"));
        Files.writeString(w.resolve("basic/bom.m3u8"), "\uFEFF\n\n" + pl);
    }

    /** Sizes no file has must not send the reader round in circles, or past the head. */
    static void hostile() throws Exception {
        byte[] asf = new byte[4096];
        byte[] id = java.util.HexFormat.of().parseHex("3026b2758e66cf11a6d900aa0062ce6c");
        System.arraycopy(id, 0, asf, 0, 16);
        // The first object's size wraps the position round to 6, where a size of 2^32 is read for ever.
        java.nio.ByteBuffer.wrap(asf).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(46, Long.MAX_VALUE - 23);
        asf[26] = 1;
        byte[] caf = new byte[4096];
        System.arraycopy("caff".getBytes(StandardCharsets.US_ASCII), 0, caf, 0, 4);
        caf[5] = 1;
        java.nio.ByteBuffer.wrap(caf).putLong(12, Long.MAX_VALUE - 5);
        for (byte[] b : new byte[][] {asf, caf}) {
            MediaFileKind[] kind = new MediaFileKind[1];
            Thread t = new Thread(() -> kind[0] = MediaFileKind.of(b));
            t.setUncaughtExceptionHandler((x, e) -> { });
            t.setDaemon(true);
            t.start();
            t.join(2000);
            HlsHarness.check("hostile " + (b == asf ? "ASF" : "CAF") + ": a size that wraps round is the end of the head",
                    !t.isAlive() && kind[0] != null && kind[0].route == MediaFileKind.Route.RAW);
        }
    }

    /** Two recordings joined into one TS: the second part's own clock, behind the first's or far ahead. */
    /** Two TS files joined with the first one's last sound after the second one's first pictures. */
    private static byte[] soundBehind(byte[] first, byte[] second) {
        int cut = first.length;
        for (int pes = 0; pes < 3; ) {
            cut -= 188;
            if (pid(first, cut) == 0x101 && (first[cut + 1] & 0x40) != 0) pes++;
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(first, 0, cut);
        java.io.ByteArrayOutputStream sound = new java.io.ByteArrayOutputStream();
        for (int i = cut; i < first.length; i += 188) (pid(first, i) == 0x101 ? sound : out).write(first, i, 188);
        int head = Math.min(second.length, 150 * 188);
        for (int i = 0; i < head; i += 188) (pid(second, i) == 0x101 ? sound : out).write(second, i, 188);
        out.write(sound.toByteArray(), 0, sound.size());
        out.write(second, head, second.length - head);
        return out.toByteArray();
    }

    private static int pid(byte[] ts, int at) {
        return (ts[at + 1] & 0x1F) << 8 | ts[at + 2] & 0xFF;
    }

    static void joined() throws Exception {
        String src = AV + " -t 8 " + H264 + " " + AAC;
        HlsHarness.ff("files", src + " -output_ts_offset 100 -f mpegts files/j_mid.ts");
        HlsHarness.ff("files", src + " -output_ts_offset 2 -f mpegts files/j_low.ts");
        HlsHarness.ff("files", src + " -output_ts_offset 900 -f mpegts files/j_high.ts");
        Path w = HlsHarness.work.resolve("files");
        for (String second : new String[] {"low", "high"}) {
            for (int piece : new int[] {0, 30_000, 23_000, 17_000}) {
                byte[] mid = Files.readAllBytes(w.resolve("j_mid.ts"));
                byte[] other = Files.readAllBytes(w.resolve("j_" + second + ".ts"));
                Files.write(w.resolve("joined.ts"), concat(piece == 17_000 ? soundBehind(mid, other) : concat(mid, other), mid));
                java.lang.reflect.Field flush = Class.forName("com.solarized.firedown.hls.HlsRemuxer").getDeclaredField("streamFlushBytes");
                flush.setAccessible(true);
                long was = flush.getLong(null);
                // Written in small pieces, a jump falls anywhere in one, and between the two tracks.
                if (piece > 0) flush.setLong(null, piece);
                Path out = HlsHarness.work.resolve("joined_" + second + "_" + piece + ".mp4");
                try {
                    HlsHarness.downloader().downloadFile(HlsHarness.base + "files/joined.ts", 0, false, out.toFile(), null);
                } finally {
                    flush.setLong(null, was);
                }
                String n = "joined file, second part's clock " + (second.equals("low") ? "behind" : "far ahead")
                        + (piece > 0 ? ", in pieces of " + piece : "") + (piece == 17_000 ? ", sound behind" : "");
                int f = HlsHarness.frames(out, "v");
                HlsHarness.check(n + ": every frame (" + f + " / 600)", f == 600);
                HlsHarness.continuous(n, out, 24, 0.2);
            }
        }
    }

    /** One track that pauses while the other goes on keeps its time; one that is over does not hold the file's clock. */
    static void paused() throws Exception {
        String src = AV + " -t 60 ";
        // No picture from 3 s to 45 s; a still picture every 35 s; no sound from 3 s to 45 s.
        HlsHarness.ff("files", src + "-vf select=lt(t\\,3)+gt(t\\,45) -fps_mode passthrough " + H264 + " " + AAC + " -f mpegts files/pause_v.ts");
        HlsHarness.ff("files", "-f lavfi -i testsrc2=size=320x240:rate=1/35 -f lavfi -i sine=frequency=440:sample_rate=44100 -t 176 "
                + "-c:v libx264 -g 1 -bf 0 -pix_fmt yuv420p -preset ultrafast -fps_mode passthrough " + AAC + " -f mpegts files/stills.ts");
        for (String name : new String[] {"pause_v", "stills"}) {
            for (int piece : new int[] {0, 60_000, 20_000}) {
                Path in = HlsHarness.work.resolve("files/" + name + ".ts");
                Path out = streamed(name, piece);
                double worst = 0;
                int n = 0;
                double zero = Math.min(HlsHarness.sorted(in, "v").get(0), HlsHarness.sorted(in, "a").get(0));
                for (String t : new String[] {"v", "a"}) {
                    List<Double> want = HlsHarness.sorted(in, t);
                    List<Double> got = HlsHarness.sorted(out, t);
                    n += Math.abs(want.size() - got.size());
                    for (int i = 0; i < Math.min(want.size(), got.size()); i++) {
                        worst = Math.max(worst, Math.abs(want.get(i) - zero - got.get(i)));
                    }
                }
                HlsHarness.check(name + ", in pieces of " + piece + ": every frame at its own time (" + n
                        + " missing, off by " + worst + " s at most)", n == 0 && worst < 0.15);
            }
        }
        // The second recording has no sound, on a clock far ahead.
        HlsHarness.ff("files", AV + " -t 8 " + H264 + " " + AAC + " -output_ts_offset 100 -f mpegts files/part_av.ts");
        HlsHarness.ff("files", "-i files/part_av.ts -an -c copy -output_ts_offset 5000 -f mpegts files/part_v.ts");
        Path w = HlsHarness.work.resolve("files");
        Files.write(w.resolve("mute_end.ts"), concat(Files.readAllBytes(w.resolve("part_av.ts")), Files.readAllBytes(w.resolve("part_v.ts"))));
        for (int piece : new int[] {0, 30_000}) {
            Path out = streamed("mute_end", piece);
            int f = HlsHarness.frames(out, "v");
            HlsHarness.check("a second part with no sound, in pieces of " + piece + ": every frame (" + f + " / 400)", f == 400);
            HlsHarness.continuous("a second part with no sound, in pieces of " + piece, out, 16, 0.2);
        }
    }

    private static Path streamed(String name, int piece) throws Exception {
        java.lang.reflect.Field flush = Class.forName("com.solarized.firedown.hls.HlsRemuxer").getDeclaredField("streamFlushBytes");
        flush.setAccessible(true);
        long was = flush.getLong(null);
        if (piece > 0) flush.setLong(null, piece);
        Path out = HlsHarness.work.resolve("streamed_" + name + "_" + piece + ".mp4");
        try {
            HlsHarness.downloader().downloadFile(HlsHarness.base + "files/" + name + ".ts", 0, false, out.toFile(), null);
        } finally {
            flush.setLong(null, was);
        }
        return out;
    }

    static void routes() throws Exception {
        hostile();
        joined();
        paused();
        route("MPEG-TS file", "files/plain.ts", MediaFileKind.Route.REMUX, null);
        route("MPEG-TS behind a PNG", "files/png.ts", MediaFileKind.Route.REMUX, null);
        route("MPEG-TS behind junk", "files/junk.ts", MediaFileKind.Route.REMUX, null);
        route("two-program MPEG-TS", "files/multi.ts", MediaFileKind.Route.REMUX, null);
        route("fragmented MP4", "files/frag.mp4", MediaFileKind.Route.REMUX, null);
        route("classic MP4, moov first", "files/classic.mp4", MediaFileKind.Route.RAW, "video/mp4");
        route("classic MP4, moov at the end", "files/classic_end.mp4", MediaFileKind.Route.RAW, "video/mp4");
        route("Matroska", "files/a.mkv", MediaFileKind.Route.RAW, "video/x-matroska");
        route("WebM", "files/a.webm", MediaFileKind.Route.RAW, "video/webm");
        route("FLV", "files/a.flv", MediaFileKind.Route.RAW, "video/x-flv");
        route("MPEG program stream", "files/a.mpg", MediaFileKind.Route.RAW, "video/mpeg");
        route("Ogg Opus", "files/a.opus", MediaFileKind.Route.RAW, "audio/ogg");
        route("FLAC", "files/a.flac", MediaFileKind.Route.RAW, "audio/flac");
        route("WAV", "files/a.wav", MediaFileKind.Route.RAW, "audio/wav");
        route("Windows Media video", "files/a.wmv", MediaFileKind.Route.RAW, "video/x-ms-wmv");
        route("Windows Media audio", "files/a.wma", MediaFileKind.Route.RAW, "audio/x-ms-wma");
        route("AIFF", "files/a.aiff", MediaFileKind.Route.RAW, "audio/x-aiff");
        route("CAF", "files/a.caf", MediaFileKind.Route.RAW, "audio/x-caf");
        route("ADTS AAC", "files/a.aac", MediaFileKind.Route.RAW, "audio/aac");
        route("MP3", "files/a_raw.mp3", MediaFileKind.Route.RAW, "audio/mpeg");
        byte[] cover = Files.readAllBytes(HlsHarness.work.resolve("files/cover.mp3"));
        int id3 = 10 + (((cover[6] & 0x7F) << 21) | ((cover[7] & 0x7F) << 14) | ((cover[8] & 0x7F) << 7) | (cover[9] & 0x7F));
        HlsHarness.check("fixture: the cover MP3's ID3 tag (" + id3 + " bytes) is larger than the head read",
                id3 > HlsDownloaderHead.BYTES);
        route("MP3 with an ID3 tag larger than the head", "files/cover.mp3", MediaFileKind.Route.RAW, "audio/mpeg");
        route("DASH manifest", "files/dash/m.mpd", MediaFileKind.Route.DASH, null);
        route("DASH manifest after a 2.6 KB comment", "files/dash/comment.mpd", MediaFileKind.Route.DASH, null);
        route("an MP4 of audio only, isom brand", "files/audio_isom.mp4", MediaFileKind.Route.RAW, "video/mp4");
        route("ADTS behind an ID3 tag larger than the head", "files/cover.aac", MediaFileKind.Route.RAW, "audio/mpeg");
        // A box size the head cannot hold, 2^31 and more: no exception, not fragmented.
        byte[] crafted = new byte[64];
        System.arraycopy(new byte[]{0, 0, 0, 16, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm', 0, 0, 2, 0}, 0, crafted, 0, 16);
        System.arraycopy(new byte[]{(byte) 0xF0, 0, 0, 0, 'f', 'r', 'e', 'e'}, 0, crafted, 16, 8);
        try {
            MediaFileKind k = MediaFileKind.of(crafted);
            HlsHarness.check("route: a crafted box size (0xF0000000) is no fragmented MP4 and throws nothing -> " + k,
                    k.route == MediaFileKind.Route.RAW);
        } catch (RuntimeException e) {
            HlsHarness.bad("route: a crafted box size threw " + e);
        }
        route("an HTML page", "files/page.html", MediaFileKind.Route.NOT_MEDIA, null);
        route("a JSON error", "files/error.json", MediaFileKind.Route.NOT_MEDIA, null);
    }

    static void route(String label, String file, MediaFileKind.Route want, String mime) throws Exception {
        byte[] all = Files.readAllBytes(HlsHarness.work.resolve(file));
        MediaFileKind k = MediaFileKind.of(Arrays.copyOf(all, Math.min(all.length, HlsDownloaderHead.BYTES)));
        boolean ok = k.route == want && (mime == null || mime.equals(k.mime));
        HlsHarness.check("route: " + label + " -> " + k, ok);
    }

    static void rawMimes() {
        MediaFileKind mkv = MediaFileKind.of(bytes("files/a.mkv"));
        HlsHarness.check("raw mime: the container's wins over a playlist mime",
                mkv.rawMime("application/vnd.apple.mpegurl", "application/x-mpegurl").equals("video/x-matroska"));
        MediaFileKind unknown = MediaFileKind.of(new byte[]{9, 8, 7, 6, 5, 4, 3, 2, 1, 0, 11, 12});
        HlsHarness.check("raw mime: unknown bytes take the answer's Content-Type, cleaned",
                unknown.rawMime("Video/MP4; charset=binary", "application/x-mpegurl").equals("video/mp4"));
        HlsHarness.check("raw mime: a playlist Content-Type is skipped for the capture's mime",
                unknown.rawMime("application/vnd.apple.mpegurl", "video/x-flv").equals("video/x-flv"));
        HlsHarness.check("raw mime: no usable mime is octet-stream, never a playlist's",
                unknown.rawMime("text/html", "application/x-mpegURL").equals(MediaFileKind.OCTET));
        MediaFileKind isom = MediaFileKind.of(bytes("files/audio_isom.mp4"));
        HlsHarness.check("raw mime: an MP4 an audio capture names stays audio",
                isom.rawMime("video/mp4", "audio/mp4").equals("audio/mp4")
                        && isom.rawMime("video/mp4", "video/mp4").equals("video/mp4"));
        MediaFileKind coverAac = MediaFileKind.of(bytes("files/cover.aac"));
        HlsHarness.check("raw mime: an ID3 tag past the head takes the stated audio mime (AAC, not MP3)",
                coverAac.rawMime("audio/aac", null).equals("audio/aac")
                        && coverAac.rawMime(null, null).equals("audio/mpeg"));
        MediaFileKind mp3 = MediaFileKind.of(bytes("files/a_raw.mp3"));
        HlsHarness.check("raw mime: an MP3 the head reaches is MP3 whatever the answer says",
                mp3.rawMime("audio/aac", null).equals("audio/mpeg"));
    }

    static byte[] bytes(String file) {
        try {
            byte[] all = Files.readAllBytes(HlsHarness.work.resolve(file));
            return Arrays.copyOf(all, Math.min(all.length, HlsDownloaderHead.BYTES));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static void loads() throws Exception {
        for (String file : new String[]{"files/plain.ts", "files/classic_end.mp4", "files/dash/m.mpd"}) {
            String path = "/" + file;
            HlsHarness.hits.remove(path);
            long size = Files.size(HlsHarness.work.resolve(file));
            try {
                HlsHarness.downloader().load(HlsHarness.base + file);
                HlsHarness.bad("load: " + file + " should say it is no playlist");
            } catch (HlsDownloader.NotPlaylistException e) {
                int hits = HlsHarness.hits.get(path).get();
                long want = Math.min(size, HlsDownloaderHead.BYTES);
                HlsHarness.check("load: " + file + " is no playlist after one request (" + hits + "), its head kept ("
                        + e.head.length + " of " + size + " bytes), length " + e.contentLength,
                        hits == 1 && e.head.length == want && e.contentLength == size
                                && e.askedUrl.equals(HlsHarness.base + file));
            }
        }
        // A radio stream (ICY) is classified from its first KB, not after 256 KB.
        HlsHarness.icySlow.add("/files/a_raw.mp3");
        long t0 = System.nanoTime();
        try {
            HlsHarness.downloader().load(HlsHarness.base + "files/a_raw.mp3");
            HlsHarness.bad("load: an ICY stream should say it is no playlist");
        } catch (HlsDownloader.NotPlaylistException e) {
            long ms = (System.nanoTime() - t0) / 1_000_000;
            boolean icy = e.headers.get("icy-name") != null;
            HlsHarness.check("load: an ICY stream is no playlist after its first KB (" + e.head.length + " bytes, "
                    + ms + " ms), its headers kept", e.head.length == 1024 && ms < 4000 && icy);
        } finally {
            HlsHarness.icySlow.clear();
        }
        HlsHarness.hits.remove("/basic/bom.m3u8");
        HlsHarness.downloader().load(HlsHarness.base + "basic/bom.m3u8");
        HlsHarness.check("load: a playlist with a BOM and blank lines first is a playlist, one request",
                HlsHarness.hits.get("/basic/bom.m3u8").get() == 1);
    }

    static void remuxes() throws Exception {
        sameAsFfmpeg("MPEG-TS file", "files/plain.ts", "files/plain.ts", 0);
        sameAsFfmpeg("MPEG-TS behind a PNG", "files/png.ts", "files/plain.ts", 0);
        sameAsFfmpeg("MPEG-TS behind junk", "files/junk.ts", "files/plain.ts", 0);
        sameAsFfmpeg("fragmented MP4 file", "files/frag.mp4", "files/frag.mp4", 0);
        HlsHarness.chunked.add("/files/plain.ts");
        sameAsFfmpeg("MPEG-TS file served chunked (no length)", "files/plain.ts", "files/plain.ts", 0);
        HlsHarness.chunked.clear();
        HlsHarness.dropOnce.add("/files/plain.ts");
        Path dropped = sameAsFfmpeg("MPEG-TS file, connection dropped halfway", "files/plain.ts", "files/plain.ts", 0);
        HlsHarness.check("dropped: the drop happened and was read through", HlsHarness.dropOnce.isEmpty() && dropped != null);
        HlsHarness.ignoreRange = true;
        HlsHarness.dropOnce.add("/files/plain.ts");
        sameAsFfmpeg("MPEG-TS file, dropped, server ignores Range", "files/plain.ts", "files/plain.ts", 0);
        HlsHarness.ignoreRange = false;

        // Cut mid-packet with no length (a clean close): the partial packet is
        // dropped, not completed by the end-of-stream packets (a last frame
        // half stuffing bytes).
        // Cut (a clean close) or stalled-then-stopped 100 bytes into a packet,
        // at a dozen packets of each kind past the middle: whether the bytes
        // after a partial packet would complete a frame depends on where in
        // the frame the cut lands, so one position proves little.
        byte[] plain = Files.readAllBytes(HlsHarness.work.resolve("files/plain.ts"));
        for (String how : new String[]{"cut", "stop"}) {
            for (String kind : new String[]{"video", "audio"}) {
                int pid = kind.equals("video") ? 0x100 : 0x101;
                List<Integer> positions = new ArrayList<>();
                for (int p = (plain.length / 2) / 188 * 188; p + 188 <= plain.length && positions.size() < 12; p += 188) {
                    if ((((plain[p + 1] & 0x1F) << 8) | (plain[p + 2] & 0xFF)) == pid) {
                        positions.add(p + 100);
                    }
                }
                int bad = 0;
                String first = "";
                for (int at : positions) {
                    Path cut = HlsHarness.work.resolve("files_" + how + "_" + kind + ".mp4");
                    if (how.equals("cut")) {
                        HlsHarness.cutAt.put("/files/plain.ts", at);
                        try {
                            download("files/plain.ts", cut.getFileName().toString(), 0, null);
                        } finally {
                            HlsHarness.cutAt.clear();
                        }
                    } else {
                        HlsHarness.stallAt.put("/files/plain.ts", at);
                        HlsDownloader dl = HlsHarness.downloader();
                        Thread t = new Thread(() -> {
                            try {
                                Thread.sleep(1200);
                            } catch (InterruptedException ignored) {
                            }
                            dl.stop();
                        });
                        t.start();
                        try {
                            dl.downloadFile(HlsHarness.base + "files/plain.ts", 0, false, cut.toFile(), null);
                        } finally {
                            t.join();
                            HlsHarness.stallAt.clear();
                        }
                    }
                    List<String> errs = HlsHarness.decodeErrors(cut);
                    double cd = HlsHarness.duration(cut);
                    if (!errs.isEmpty() || cd < 5 || cd > 15) {
                        bad++;
                        if (first.isEmpty()) {
                            first = " first at " + at + ": " + HlsHarness.fmt(cd) + " s " + errs.subList(0, Math.min(2, errs.size()));
                        }
                    }
                }
                HlsHarness.check(how + " inside a " + kind + " packet, at " + positions.size()
                        + " positions: what came plays, every frame whole (" + bad + " bad" + first + ")",
                        positions.size() == 12 && bad == 0);
            }
        }

        // A streamed segment that ends inside a packet (junk after it), then
        // segments small enough to be held whole: the cut is the first
        // segment's, not the stream's, and the last frame is kept.
        Path w = HlsHarness.work;
        Files.createDirectories(w.resolve("padded"));
        // The playlist starts at the largest of the first two segments (streamed,
        // 50 bytes of junk after it), the smaller ones after it held whole.
        long[] sizes = new long[3];
        for (int k = 0; k < 3; k++) {
            sizes[k] = Files.size(w.resolve("basic/s" + k + ".ts"));
        }
        int first = sizes[0] >= sizes[1] ? 0 : 1;
        long others = 0;
        StringBuilder pl = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:5\n#EXT-X-PLAYLIST-TYPE:VOD\n");
        for (int k = first; k < 3; k++) {
            byte[] seg = Files.readAllBytes(w.resolve("basic/s" + k + ".ts"));
            if (k == first) {
                byte[] pad = new byte[50];
                Arrays.fill(pad, (byte) 0xFF);
                seg = concat(seg, pad);
            } else {
                others = Math.max(others, seg.length);
            }
            Files.write(w.resolve("padded/s" + k + ".ts"), seg);
            pl.append("#EXTINF:4.0,\ns").append(k).append(".ts\n");
        }
        pl.append("#EXT-X-ENDLIST\n");
        Files.writeString(w.resolve("padded/index.m3u8"), pl.toString());
        long streamedSize = sizes[first] + 50;
        HlsHarness.check("fixture: the padded segment is the largest, ending inside a packet ("
                + streamedSize + " > " + others + ")", streamedSize > others && streamedSize % 188 != 0);
        long capBefore = HlsHarness.setMaxSegment(others + 1);
        try {
            Path padded = HlsHarness.download("padded/index.m3u8", "padded.mp4");
            int want = 100 * (3 - first);
            int got = HlsHarness.frames(padded, "v");
            List<String> perr = HlsHarness.decodeErrors(padded);
            HlsHarness.check("a streamed segment cut inside a packet, then held ones: every frame, the last included ("
                    + got + " of " + want + ")", got == want && perr.isEmpty());
        } finally {
            HlsHarness.setMaxSegment(capBefore);
        }

        // Two programs: the first one's tracks.
        Path multi = download("files/multi.ts", "files_multi.mp4", 0, null);
        String size = HlsHarness.probe(multi, "v", "stream=width,height").trim();
        int frames = HlsHarness.frames(multi, "v");
        HlsHarness.check("two programs: the first program's video (" + size + ", " + frames + " frames)",
                size.startsWith("320,240") && frames == 150 && HlsHarness.frames(multi, "a") > 0);

        // Progress by bytes when the duration is unknown.
        List<long[]> reports = new ArrayList<>();
        HlsDownloader.Listener l = new HlsDownloader.Listener() {
            @Override
            public void onProgress(long doneUs, long totalUs, long bytes) {
                reports.add(new long[]{doneUs, totalUs, bytes});
            }

            @Override
            public void onFinishing() {
            }
        };
        Path out = download("files/plain.ts", "files_progress.mp4", 0, l);
        long size2 = Files.size(HlsHarness.work.resolve("files/plain.ts"));
        long mid = reports.stream().filter(r -> r[2] > 0 && r[2] < size2).count();
        long last = reports.isEmpty() ? 0 : reports.get(reports.size() - 1)[2];
        HlsHarness.check("progress: reported by bytes while reading (" + mid + " reports before the end), " + last
                + " of " + size2 + " at the end", mid >= 1 && last == size2 && out != null);

        // The capture's duration sizes the index's reserve: the moov goes first.
        Path sized = download("files/plain.ts", "files_sized.mp4", 20_000_000, null);
        byte[] sb = Files.readAllBytes(sized);
        int moov = HlsHarness.indexOf(sb, "moov", 0);
        int mdat = HlsHarness.indexOf(sb, "mdat", 0);
        HlsHarness.check("expected duration: the moov is before the mdat (" + moov + " < " + mdat + ")", moov > 0 && moov < mdat);

        // Stopped halfway: the partial file plays.
        HlsDownloader stopper = HlsHarness.downloader();
        File stopped = HlsHarness.work.resolve("files_stopped.mp4").toFile();
        HlsDownloader.Result r = stopper.downloadFile(HlsHarness.base + "files/plain.ts", 0, false, stopped,
                new HlsDownloader.Listener() {
                    @Override
                    public void onProgress(long doneUs, long totalUs, long bytes) {
                        if (bytes >= 1 << 20) {
                            stopper.stop();
                        }
                    }

                    @Override
                    public void onFinishing() {
                    }
                });
        double d = HlsHarness.duration(stopped.toPath());
        List<String> stopErrs = HlsHarness.decodeErrors(stopped.toPath());
        HlsHarness.check("stopped halfway: the partial file plays (" + HlsHarness.fmt(d) + " s, stopped=" + r.stopped
                        + (stopErrs.isEmpty() ? "" : ", " + stopErrs.subList(0, Math.min(3, stopErrs.size()))) + ")",
                r.stopped && d > 3 && d < 19 && stopErrs.isEmpty());

        // Not media: refused before anything is written.
        try {
            download("files/page.html", "files_page.mp4", 0, null);
            HlsHarness.bad("an HTML page must not be remuxed");
        } catch (HlsUnsupportedException e) {
            HlsHarness.check("an HTML page is refused, nothing on disk (" + e.getMessage() + ")",
                    !HlsHarness.work.resolve("files_page.mp4").toFile().exists());
        }
    }

    static Path download(String file, String name, long expectedUs, HlsDownloader.Listener l) throws Exception {
        Path out = HlsHarness.work.resolve(name);
        HlsHarness.downloader().downloadFile(HlsHarness.base + file, expectedUs, false, out.toFile(), l);
        return out;
    }

    /** Our remux of {@code file} against FFmpeg's {@code -c copy} of {@code refFile}. */
    static Path sameAsFfmpeg(String label, String file, String refFile, long expectedUs) throws Exception {
        String name = "files_" + label.replaceAll("[^A-Za-z0-9]", "_") + ".mp4";
        Path out;
        try {
            out = download(file, name, expectedUs, null);
        } catch (Exception e) {
            HlsHarness.bad(label + ": threw " + e);
            return null;
        }
        Path ref = HlsHarness.work.resolve("ref_" + name);
        HlsHarness.exec("ffmpeg", "-loglevel", "error", "-y", "-i", HlsHarness.work.resolve(refFile).toString(),
                "-map", "0:v:0", "-map", "0:a:0", "-c", "copy", ref.toString());
        for (String t : new String[]{"v", "a"}) {
            int want = HlsHarness.frames(ref, t);
            int got = HlsHarness.frames(out, t);
            HlsHarness.check(label + ": " + (t.equals("v") ? "video" : "audio") + " frames " + got + " = ffmpeg " + want, want == got);
        }
        double dr = HlsHarness.duration(ref);
        double dout = HlsHarness.duration(out);
        HlsHarness.check(label + ": duration " + HlsHarness.fmt(dout) + " vs ffmpeg " + HlsHarness.fmt(dr), Math.abs(dr - dout) < 0.1);
        List<String> errs = HlsHarness.decodeErrors(out);
        HlsHarness.check(label + ": decodes cleanly" + (errs.isEmpty() ? "" : " " + errs.subList(0, Math.min(3, errs.size()))), errs.isEmpty());
        double offRef = HlsHarness.firstPts(ref, "a") - HlsHarness.firstPts(ref, "v");
        double offOut = HlsHarness.firstPts(out, "a") - HlsHarness.firstPts(out, "v");
        HlsHarness.check(label + ": A/V start offset " + HlsHarness.fmt(offOut) + " vs ffmpeg " + HlsHarness.fmt(offRef),
                Math.abs(offRef - offOut) < 0.03);
        return out;
    }

    static byte[] concat(byte[] a, byte[] b) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(a, 0, a.length);
        o.write(b, 0, b.length);
        return o.toByteArray();
    }

    /** The head size HlsDownloader keeps of a non-playlist (its package-private constant). */
    static final class HlsDownloaderHead {
        static final int BYTES = 256 * 1024;
    }

    static String utf8(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }
}
