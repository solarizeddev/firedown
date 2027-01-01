package com.solarized.firedown.ffmpegutils;

import android.util.Log;

import androidx.annotation.Nullable;
import androidx.media3.common.ParserException;

import com.solarized.firedown.BuildConfig;
import com.solarized.firedown.hls.DHash;
import com.solarized.firedown.hls.ProbeResult;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Which metadata probe a caller gets: the Java one ({@link JavaMetadataReader},
 * debug builds while it proves itself) or FFmpeg's. In shadow mode (debug
 * only, switched on per run with ProbeEngineSwitch) FFmpeg's answers, as in a
 * release build, and the Java probe reads the same input after it: one line
 * per probe under the tag {@code ProbeShadow} says what differs.
 */
public final class MetadataReaders {

    /** The Java probe answers (debug builds by default). */
    public static volatile boolean JAVA = BuildConfig.DEBUG;
    /** Both run, FFmpeg answers, the differences are logged. Debug builds only. */
    public static volatile boolean SHADOW;

    private static final String TAG = "ProbeShadow";

    private MetadataReaders() {}

    /** @param site who asks (capture, variant, measure, refresh, sabr, regenerate, viewer), for the shadow log */
    public static MetadataReader create(String site) {
        if (SHADOW && BuildConfig.DEBUG) {
            return new Shadow(site);
        }
        return JAVA ? new JavaMetadataReader() : new FFmpegMetaDataReader();
    }

    // ------------------------------------------------------------------ shadow

    /** Verdict counts and the Java probe's bytes per probe, for {@link #summary()}. */
    private static final Map<String, Integer> VERDICTS = new TreeMap<>();
    private static final List<Long> BYTES = new ArrayList<>();

    /** Counts by site and verdict, with the Java probe's p50/p95 bytes read. */
    public static synchronized String summary() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Integer> e : VERDICTS.entrySet()) {
            sb.append(e.getKey()).append('=').append(e.getValue()).append(' ');
        }
        if (!BYTES.isEmpty()) {
            List<Long> b = new ArrayList<>(BYTES);
            Collections.sort(b);
            sb.append("bytes p50=").append(b.get(b.size() / 2))
                    .append(" p95=").append(b.get(Math.min(b.size() - 1, (int) (b.size() * 0.95))));
        }
        return sb.toString().trim();
    }

    private static synchronized void count(String site, String verdict, long bytes) {
        String key = site + ":" + verdict.split(":")[0];
        VERDICTS.merge(key, 1, Integer::sum);
        if (bytes >= 0) {
            BYTES.add(bytes);
        }
    }

    private static final class Shadow implements MetadataReader {
        private final String site;
        private final FFmpegMetaDataReader ffmpeg = new FFmpegMetaDataReader();
        @Nullable private volatile JavaMetadataReader java;
        /** The Java probe answered alone (a live DASH manifest). */
        private volatile boolean useJava;

        Shadow(String site) {
            this.site = site;
        }

        @Override
        public FFmpegMetaData getStreamInfo(String uri, Map<String, String> headers, boolean bitmap)
                throws IOException {
            if (isMpd(uri)) {
                // A live DASH manifest is never given to FFmpeg's probe: its
                // DASH reader asks for segments past the live edge without
                // waiting, dozens a second. Java first; a live answer is the
                // answer.
                JavaMetadataReader j = new JavaMetadataReader();
                java = j;
                long t = System.currentTimeMillis();
                FFmpegMetaData jf = null;
                try {
                    jf = j.getStreamInfo(uri, headers, bitmap);
                } catch (IOException | RuntimeException e) {
                    Log.w(TAG, "java threw", e);
                }
                ProbeResult r = j.result();
                if (jf != null && r != null && r.live && "dash".equals(r.formatName)) {
                    Log.i(TAG, site + " JAVA_ONLY live DASH, FFmpeg not asked | java " + facts(jf, j) + " "
                            + (System.currentTimeMillis() - t) + "ms | " + uri);
                    count(site, "JAVA_ONLY", r.bytesRead);
                    useJava = true;
                    return jf;
                }
                j.release();
                java = null;
            }
            long t0 = System.currentTimeMillis();
            FFmpegMetaData ff = ffmpeg.getStreamInfo(uri, headers, bitmap);
            long ffMs = System.currentTimeMillis() - t0;
            String ffFacts = facts(ff, ffmpeg);
            JavaMetadataReader j = new JavaMetadataReader();
            java = j;
            t0 = System.currentTimeMillis();
            FFmpegMetaData jf = null;
            try {
                jf = j.getStreamInfo(uri, headers, bitmap);
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "java threw", e);
            }
            report(uri, ff, ffFacts, ffMs, j, jf, System.currentTimeMillis() - t0);
            return ff;
        }

        @Override
        public FFmpegMetaData getStreamInfo(String[] urls, Map<String, String> sharedHeaders, boolean bitmap)
                throws IOException {
            long t0 = System.currentTimeMillis();
            FFmpegMetaData ff = ffmpeg.getStreamInfo(urls, sharedHeaders, bitmap);
            long ffMs = System.currentTimeMillis() - t0;
            String ffFacts = facts(ff, ffmpeg);
            JavaMetadataReader j = new JavaMetadataReader();
            java = j;
            t0 = System.currentTimeMillis();
            FFmpegMetaData jf = null;
            try {
                jf = j.getStreamInfo(urls, sharedHeaders, bitmap);
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "java threw", e);
            }
            report(urls[0] + " +" + (urls.length - 1), ff, ffFacts, ffMs, j, jf, System.currentTimeMillis() - t0);
            return ff;
        }

        @Override
        public FFmpegMetaData getStreamInfo(InputStream in, String name, long length, boolean bitmap)
                throws IOException {
            // A stream can be read once: FFmpeg's answer alone.
            return ffmpeg.getStreamInfo(in, name, length, bitmap);
        }

        @Override
        public ArrayList<FFmpegEntity> getStreams() {
            JavaMetadataReader j = java;
            return useJava && j != null ? j.getStreams() : ffmpeg.getStreams();
        }

        @Override
        public String getMimeType(String contentType) {
            JavaMetadataReader j = java;
            return useJava && j != null ? j.getMimeType(contentType) : ffmpeg.getMimeType(contentType);
        }

        @Override
        public void stop() {
            ffmpeg.stop();
            JavaMetadataReader j = java;
            if (j != null) {
                j.stop();
            }
        }

        @Override
        public void release() {
            ffmpeg.release();
            JavaMetadataReader j = java;
            if (j != null) {
                j.release();
            }
        }

        private void report(String what, @Nullable FFmpegMetaData ff, String ffFacts, long ffMs,
                            JavaMetadataReader j, @Nullable FFmpegMetaData jf, long javaMs) {
            String javaFacts = facts(jf, j);
            ProbeResult r = j.result();
            String verdict;
            if (j.failure() != null) {
                Throwable f = j.failure();
                // A file the parser refused (or crashed on) is not a network failure.
                verdict = (f instanceof ParserException || !(f instanceof IOException)
                        ? "JAVA_PARSE:" : "JAVA_HTTP:") + f.getClass().getSimpleName();
            } else if (ff == null && jf == null) {
                verdict = "SAME";
            } else if (jf == null) {
                verdict = "FF_ONLY";
            } else if (ff == null) {
                verdict = "JAVA_ONLY";
            } else {
                verdict = diff(ffFacts, javaFacts);
            }
            String hash = "";
            if (ff != null && jf != null && ff.getPHash() != 0 && jf.getPHash() != 0) {
                hash = " hamming=" + DHash.distance(ff.getPHash(), jf.getPHash());
            }
            String network = r != null ? " read=" + r.bytesRead + " requests=" + r.requests : "";
            count(site, verdict, r != null ? r.bytesRead : -1);
            Log.i(TAG, site + " " + verdict + hash + " | ff " + ffFacts + " " + ffMs + "ms | java "
                    + javaFacts + " " + javaMs + "ms" + network + (j.delegated() ? " delegated" : "")
                    + " | " + what);
        }
    }

    /** A DASH manifest by its name: the one shape tried in Java before FFmpeg in shadow mode. */
    static boolean isMpd(String uri) {
        int end = uri.length();
        int q = uri.indexOf('?');
        if (q >= 0) end = q;
        int h = uri.indexOf('#');
        if (h >= 0 && h < end) end = h;
        return uri.regionMatches(true, end - 4, ".mpd", 0, 4);
    }

    /** What the capture code makes of a probe, field by field ("valid=.. type=.. mime=.."). */
    static String facts(@Nullable FFmpegMetaData m, MetadataReader reader) {
        if (m == null) {
            return "none";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("valid=").append(m.isValidMedia());
        sb.append(" type=").append(m.getType());
        String mime;
        try {
            mime = reader.getMimeType("");
        } catch (RuntimeException e) {
            mime = "?";
        }
        sb.append(" mime=").append(mime);
        sb.append(" audio=").append(m.isAudio());
        sb.append(" image=").append(m.isImage());
        sb.append(" dur=").append(String.format(Locale.ROOT, "%.1f", m.getDuration() / 1e6));
        sb.append(" size=").append(m.getWidth()).append('x').append(m.getHeight());
        StringBuilder codecs = new StringBuilder();
        int n = 0;
        FFmpegStreamInfo[] infos = m.getFFmpegStreamInfo();
        if (infos != null) {
            for (FFmpegStreamInfo i : infos) {
                if (i == null || i.getMediaType() == FFmpegStreamInfo.CodecType.ATTACHMENT) continue;
                n++;
                if (codecs.length() > 0) codecs.append(',');
                codecs.append(i.getCodecName());
            }
        }
        sb.append(" codecs=").append(codecs);
        sb.append(" streams=").append(n);
        return sb.toString();
    }

    /** SAME, or DIFF: and the fields that differ (a duration within 2% or 0.2 s is the same). */
    static String diff(String ff, String java) {
        String[] a = ff.split(" ");
        String[] b = java.split(" ");
        List<String> fields = new ArrayList<>();
        for (int i = 0; i < Math.min(a.length, b.length); i++) {
            if (a[i].equals(b[i])) continue;
            String name = a[i].split("=")[0];
            if (name.equals("dur")) {
                double x = Double.parseDouble(a[i].substring(4));
                double y = Double.parseDouble(b[i].substring(4));
                if (Math.abs(x - y) <= Math.max(0.2, x * 0.02)) continue;
            }
            fields.add(name);
        }
        return fields.isEmpty() ? "SAME" : "DIFF:" + String.join(",", fields);
    }
}
