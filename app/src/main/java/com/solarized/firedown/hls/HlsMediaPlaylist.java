package com.solarized.firedown.hls;

import androidx.annotation.Nullable;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import okhttp3.HttpUrl;

/**
 * An HLS media playlist (RFC 8216 section 4.3.3), as much of it as a VOD
 * download needs: the segments with their durations, discontinuity
 * sequences, byte ranges, keys and init sections.
 *
 * <p>Pure Java (OkHttp's {@link HttpUrl} resolves the URIs), so the JDK
 * harness runs the real parser. A tag it does not know is skipped, which is
 * what the RFC asks of a client; a key method it cannot decrypt is kept and
 * reported, so the caller can hand the stream to FFmpeg.
 */
public final class HlsMediaPlaylist {

    public static final String METHOD_NONE = "NONE";
    public static final String METHOD_AES_128 = "AES-128";
    /** Apple's sample encryption: only parts of the media samples ({@link SampleAes}). */
    public static final String METHOD_SAMPLE_AES = "SAMPLE-AES";
    /** fMP4 Common Encryption, cenc scheme (AES-CTR), with a key the playlist names. */
    public static final String METHOD_SAMPLE_AES_CTR = "SAMPLE-AES-CTR";
    /**
     * Internal, never read from a playlist: a DASH ClearKey track, whose
     * samples are decrypted with the keys its license URL ({@link Key#uri})
     * gives for their KIDs.
     */
    public static final String METHOD_CLEARKEY = "CLEARKEY";
    /** The HLS KEYFORMATs that name ClearKey (W3C EME, DASH-IF system id). */
    static final String[] CLEARKEY_FORMATS = {
            "org.w3.clearkey", "urn:uuid:e2719d58-a985-b3c9-781a-b030af78d30e",
    };
    /** A segment with no program date. */
    public static final long NO_DATE = Long.MIN_VALUE;

    /** One EXT-X-KEY in effect for a segment. */
    public static final class Key {
        public final String method;
        @Nullable public final String uri;
        /** The explicit IV, or null to derive it from the media sequence number. */
        @Nullable public final byte[] iv;
        /**
         * The key is ClearKey's: the URI gives a raw key, a JWK set, or is a
         * ClearKey license server asked for the KIDs. DASH's
         * {@link #METHOD_CLEARKEY}, or an HLS KEYFORMAT naming ClearKey.
         */
        public final boolean clearKey;
        /** KIDs the manifest or the KEYID attribute states (32 lowercase hex); may be empty. */
        public final List<String> kids;
        /** The manifest or playlist that named a ClearKey key: cookies go only to its origin. */
        @Nullable public final String source;

        Key(String method, @Nullable String uri, @Nullable byte[] iv) {
            this(method, uri, iv, false, Collections.emptyList(), null);
        }

        Key(String method, @Nullable String uri, @Nullable byte[] iv, boolean clearKey, List<String> kids,
            @Nullable String source) {
            this.method = method;
            this.uri = uri;
            this.iv = iv;
            this.clearKey = clearKey || METHOD_CLEARKEY.equals(method);
            this.kids = kids;
            this.source = source;
        }

        /** A DASH ClearKey track's key: its license URL and the KIDs the manifest states. */
        static Key dashClearKey(String licenseUrl, List<String> kids, String manifestUrl) {
            return new Key(METHOD_CLEARKEY, licenseUrl, null, true, kids, manifestUrl);
        }

        /** A DRM key format: the key is not ours to have. */
        boolean isDrm() {
            return method.startsWith("KEYFORMAT:");
        }

        boolean isNone() {
            return METHOD_NONE.equals(method);
        }
    }

    /** An EXT-X-MAP media initialization section. */
    public static final class InitSection {
        public final String uri;
        public final long offset;
        /** Bytes to read, or -1 for the whole resource. */
        public final long length;
        /**
         * The key in force at the EXT-X-MAP tag (RFC 8216 4.3.2.5), which
         * encrypts the section, or null. Not the key of the segment using it.
         */
        @Nullable public final Key key;
        /** The media sequence number of the first segment after the tag (an IV fallback). */
        public final long sequence;
        /** What the section IS when its URI is not enough: a live DASH Period and representation. */
        @Nullable public final String id;

        InitSection(String uri, long offset, long length, @Nullable Key key, long sequence) {
            this(uri, offset, length, key, sequence, null);
        }

        InitSection(String uri, long offset, long length, @Nullable Key key, long sequence, @Nullable String id) {
            this.id = id;
            this.uri = uri;
            this.offset = offset;
            this.length = length;
            this.key = key;
            this.sequence = sequence;
        }

        /** The section is AES-128 encrypted whole. */
        public boolean isEncrypted() {
            return key != null && METHOD_AES_128.equals(key.method);
        }

        boolean sameAs(@Nullable InitSection o) {
            return o != null && o.uri.equals(uri) && o.offset == offset && o.length == length;
        }
    }

    public static final class Segment {
        public final String uri;
        public final long durationUs;
        /** Start time on the playlist's timeline (the sum of the EXTINFs before it). */
        public final long startUs;
        public final long mediaSequence;
        public final int discontinuitySequence;
        public final long byteOffset;
        /** Bytes to read, or -1 for the whole resource. */
        public final long byteLength;
        @Nullable public final Key key;
        @Nullable public final InitSection init;
        /** EXT-X-GAP: the segment is missing; a client must not load it. */
        public final boolean gap;
        /**
         * Wall-clock time of its first sample (EXT-X-PROGRAM-DATE-TIME, stated
         * or carried forward by EXTINF), epoch ms, or {@link #NO_DATE}.
         */
        public final long dateMs;
        /**
         * A segment the manifest may only think exists: a DASH template's last
         * one, computed by rounding the period's length up, which packagers
         * disagree on. A 404 for it ends the period instead of the download.
         */
        public final boolean optional;
        /**
         * What the segment IS, when its URI is not enough to say so: a DASH
         * segment's period, representation and number or time (a live
         * manifest re-signs its URLs on every reload). Null: the URI and byte
         * offset.
         */
        @Nullable public final String id;
        /**
         * A live DASH segment the clock says should exist (a {@code @duration}
         * template), not one the manifest lists: a 404 or 403 for it is "not
         * yet", and missing ones end the recording on time, not on a count.
         */
        public final boolean computed;
        /**
         * A DASH segment's Period: where it starts on the segment's own media
         * clock (the Representation's presentationTimeOffset, µs), and how
         * long it lasts (-1 unknown). {@link #periodDurationUs} -1 and 0 for
         * HLS. A sample is placed by its time in the Period, and sound
         * outside the Period is not played (MSE's append window).
         */
        public final long periodPtoUs;
        public final long periodDurationUs;
        /** A DASH segment (it has a Period). */
        public final boolean dash;

        Segment(String uri, long durationUs, long startUs, long mediaSequence,
                int discontinuitySequence, long byteOffset, long byteLength,
                @Nullable Key key, @Nullable InitSection init, boolean gap, long dateMs) {
            this(uri, durationUs, startUs, mediaSequence, discontinuitySequence, byteOffset, byteLength,
                    key, init, gap, dateMs, false, null);
        }

        Segment(String uri, long durationUs, long startUs, long mediaSequence,
                int discontinuitySequence, long byteOffset, long byteLength,
                @Nullable Key key, @Nullable InitSection init, boolean gap, long dateMs, boolean optional) {
            this(uri, durationUs, startUs, mediaSequence, discontinuitySequence, byteOffset, byteLength,
                    key, init, gap, dateMs, optional, null);
        }

        Segment(String uri, long durationUs, long startUs, long mediaSequence,
                int discontinuitySequence, long byteOffset, long byteLength,
                @Nullable Key key, @Nullable InitSection init, boolean gap, long dateMs, boolean optional,
                @Nullable String id) {
            this(uri, durationUs, startUs, mediaSequence, discontinuitySequence, byteOffset, byteLength,
                    key, init, gap, dateMs, optional, id, false);
        }

        Segment(String uri, long durationUs, long startUs, long mediaSequence,
                int discontinuitySequence, long byteOffset, long byteLength,
                @Nullable Key key, @Nullable InitSection init, boolean gap, long dateMs, boolean optional,
                @Nullable String id, boolean computed) {
            this(uri, durationUs, startUs, mediaSequence, discontinuitySequence, byteOffset, byteLength,
                    key, init, gap, dateMs, optional, id, computed, false, 0, -1);
        }

        Segment(String uri, long durationUs, long startUs, long mediaSequence,
                int discontinuitySequence, long byteOffset, long byteLength,
                @Nullable Key key, @Nullable InitSection init, boolean gap, long dateMs, boolean optional,
                @Nullable String id, boolean computed, boolean dash, long periodPtoUs, long periodDurationUs) {
            this.dash = dash;
            this.periodPtoUs = periodPtoUs;
            this.periodDurationUs = periodDurationUs;
            this.computed = computed;
            this.id = id;
            this.optional = optional;
            this.dateMs = dateMs;
            this.uri = uri;
            this.durationUs = durationUs;
            this.startUs = startUs;
            this.mediaSequence = mediaSequence;
            this.discontinuitySequence = discontinuitySequence;
            this.byteOffset = byteOffset;
            this.byteLength = byteLength;
            this.key = key;
            this.init = init;
            this.gap = gap;
        }

        /** The segment is AES-128 encrypted whole. */
        public boolean isEncrypted() {
            return key != null && METHOD_AES_128.equals(key.method);
        }

        /** The segment's samples are SAMPLE-AES encrypted (decrypted after extraction). */
        public boolean isSampleAes() {
            return key != null && (METHOD_SAMPLE_AES.equals(key.method)
                    || METHOD_SAMPLE_AES_CTR.equals(key.method) || METHOD_CLEARKEY.equals(key.method));
        }

        /** This segment placed on another timeline: a live recording's own clock and splices. */
        Segment rebased(long startUs, int discontinuitySequence) {
            return new Segment(uri, durationUs, startUs, mediaSequence, discontinuitySequence,
                    byteOffset, byteLength, key, init, gap, dateMs, optional, id, computed, dash,
                    periodPtoUs, periodDurationUs);
        }
    }

    public final List<Segment> segments;
    public final boolean master;
    public final boolean endList;
    /** EXT-X-I-FRAMES-ONLY: each segment is one keyframe, not playable media. */
    public final boolean iFramesOnly;
    /** EXT-X-PLAYLIST-TYPE, or null. */
    @Nullable public final String playlistType;
    public final long durationUs;
    /** EXT-X-TARGETDURATION, or 0 when the playlist states none. */
    public final long targetDurationUs;

    private HlsMediaPlaylist(List<Segment> segments, boolean master, boolean endList,
                             boolean iFramesOnly, @Nullable String playlistType, long durationUs,
                             long targetDurationUs) {
        this.targetDurationUs = targetDurationUs;
        this.segments = Collections.unmodifiableList(segments);
        this.master = master;
        this.endList = endList;
        this.iFramesOnly = iFramesOnly;
        this.playlistType = playlistType;
        this.durationUs = durationUs;
    }

    /**
     * One media file as a finished one-segment playlist: a single MPEG-TS or
     * fragmented MP4 file is remuxed like a segment of HLS
     * ({@link HlsDownloader#downloadFile}). {@code durationUs} is what the
     * capture said, 0 when unknown.
     */
    static HlsMediaPlaylist singleFile(String url, long durationUs) {
        long d = Math.max(0, durationUs);
        List<Segment> one = new ArrayList<>();
        one.add(new Segment(url, d, 0, 0, 0, 0, -1, null, null, false, NO_DATE));
        return new HlsMediaPlaylist(one, false, true, false, "VOD", d, d);
    }

    /**
     * A finished playlist built from segments, not text: a DASH representation
     * ({@link DashManifest}). Never reloaded.
     */
    static HlsMediaPlaylist finished(List<Segment> segments, long durationUs, long targetDurationUs) {
        return new HlsMediaPlaylist(new ArrayList<>(segments), false, true, false, "VOD", durationUs,
                targetDurationUs);
    }

    /** A playlist made from a live DASH manifest: it changes, {@link HlsDownloader.LivePlaylists} says how. */
    static HlsMediaPlaylist live(List<Segment> segments, long durationUs, long targetDurationUs) {
        return new HlsMediaPlaylist(new ArrayList<>(segments), false, false, false, null, durationUs,
                targetDurationUs);
    }

    /** Whether the playlist will not change: ENDLIST, or PLAYLIST-TYPE:VOD. */
    public boolean isFinished() {
        return endList || "VOD".equals(playlistType);
    }

    /** The first key method other than NONE and AES-128, or null when every segment can be read. */
    @Nullable
    public String unsupportedKeyMethod() {
        for (Segment s : segments) {
            if (s.key != null && !s.key.isNone() && !METHOD_AES_128.equals(s.key.method)
                    && !METHOD_SAMPLE_AES.equals(s.key.method)
                    && !METHOD_SAMPLE_AES_CTR.equals(s.key.method)
                    && !METHOD_CLEARKEY.equals(s.key.method)) {
                return s.key.method;
            }
        }
        return null;
    }

    /**
     * Parses a playlist.
     *
     * @param text the playlist body
     * @param baseUrl the URL that answered (after redirects): relative URIs resolve against it
     * @throws IllegalArgumentException when the text is not an HLS playlist
     */
    public static HlsMediaPlaylist parse(String text, HttpUrl baseUrl) {
        return parse(text, baseUrl, Collections.emptyMap());
    }

    /**
     * {@link #parse(String, HttpUrl)} with the variables of the master that
     * named this playlist, for its EXT-X-DEFINE IMPORT.
     */
    public static HlsMediaPlaylist parse(String text, HttpUrl baseUrl, Map<String, String> imported) {
        if (text.startsWith("\uFEFF")) {
            // A BOM, then possibly blank lines before #EXTM3U.
            text = text.substring(1);
        }
        String[] lines = text.split("\r\n|\r|\n");
        int i = 0;
        while (i < lines.length && lines[i].trim().isEmpty()) {
            i++;
        }
        String first = i < lines.length ? lines[i].trim() : "";
        if (first.startsWith("\uFEFF")) {
            first = first.substring(1);
        }
        if (!first.startsWith("#EXTM3U")) {
            throw new IllegalArgumentException("not an HLS playlist");
        }

        List<Segment> segments = new ArrayList<>();
        boolean master = false;
        boolean endList = false;
        boolean iFramesOnly = false;
        String playlistType = null;
        long mediaSequence = 0;
        int discontinuitySequence = 0;
        long timeUs = 0;
        long targetUs = 0;
        long dateMs = NO_DATE;

        long pendingDurationUs = -1;
        long pendingOffset = -1;
        long pendingLength = -1;
        long nextImplicitOffset = 0;
        String lastRangeUri = null;
        Key key = null;
        boolean keyGroupOpen = false;
        InitSection init = null;
        long sequence = -1;
        boolean pendingGap = false;

        Map<String, String> vars = new HashMap<>();
        for (i = i + 1; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("#EXT-X-DEFINE:")) {
                define(line.substring(14), baseUrl, vars, imported);
                continue;
            }
            line = substitute(line, vars);
            if (line.startsWith("#")) {
                if (!line.startsWith("#EXT")) {
                    continue;
                }
                if (line.startsWith("#EXT-X-STREAM-INF") || line.startsWith("#EXT-X-I-FRAME-STREAM-INF")) {
                    master = true;
                } else if (line.startsWith("#EXTINF:")) {
                    pendingDurationUs = parseDurationUs(line.substring(8));
                } else if (line.startsWith("#EXT-X-PROGRAM-DATE-TIME:")) {
                    dateMs = parseDate(line.substring(25));
                } else if (line.startsWith("#EXT-X-TARGETDURATION:")) {
                    targetUs = Math.max(0, parseDurationUs(line.substring(22)));
                } else if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                    mediaSequence = parseLong(line.substring(22), 0);
                } else if (line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE:")) {
                    discontinuitySequence = (int) parseLong(line.substring(30), 0);
                } else if (line.equals("#EXT-X-DISCONTINUITY")) {
                    discontinuitySequence++;
                } else if (line.equals("#EXT-X-GAP")) {
                    pendingGap = true;
                } else if (line.equals("#EXT-X-I-FRAMES-ONLY")) {
                    iFramesOnly = true;
                } else if (line.equals("#EXT-X-ENDLIST")) {
                    endList = true;
                } else if (line.startsWith("#EXT-X-PLAYLIST-TYPE:")) {
                    playlistType = line.substring(21).trim().toUpperCase(Locale.ROOT);
                } else if (line.startsWith("#EXT-X-BYTERANGE:")) {
                    String v = line.substring(17).trim();
                    int at = v.indexOf('@');
                    pendingLength = parseLong(at >= 0 ? v.substring(0, at) : v, -1);
                    pendingOffset = at >= 0 ? parseLong(v.substring(at + 1), -1) : -2;
                } else if (line.startsWith("#EXT-X-KEY:")) {
                    Key k = parseKey(line.substring(11), baseUrl);
                    // Several EXT-X-KEY tags in a row are one key offered in
                    // several formats: one that can be had (identity,
                    // ClearKey) wins over a DRM system's, whatever the order.
                    if (!(keyGroupOpen && key != null && !key.isDrm() && k.isDrm())) {
                        key = k;
                    }
                    keyGroupOpen = true;
                } else if (line.startsWith("#EXT-X-MAP:")) {
                    init = parseMap(line.substring(11), baseUrl, key,
                            sequence < 0 ? mediaSequence : sequence);
                }
                continue;
            }
            // A URI line.
            keyGroupOpen = false;
            if (master) {
                continue;
            }
            HttpUrl resolved = baseUrl.resolve(line);
            if (resolved == null) {
                throw new IllegalArgumentException("unresolvable segment URI");
            }
            String uri = resolved.toString();
            if (sequence < 0) {
                sequence = mediaSequence;
            }
            long offset = -1;
            long length = -1;
            if (pendingLength >= 0) {
                length = pendingLength;
                if (pendingOffset == -2) {
                    // "If o is not present, the sub-range begins at the next byte
                    // following the sub-range of the previous Media Segment."
                    offset = uri.equals(lastRangeUri) ? nextImplicitOffset : 0;
                } else {
                    offset = Math.max(0, pendingOffset);
                }
                nextImplicitOffset = offset + length;
                lastRangeUri = uri;
            }
            long dur = Math.max(0, pendingDurationUs);
            segments.add(new Segment(uri, dur, timeUs, sequence, discontinuitySequence,
                    offset, length, key, init, pendingGap, dateMs));
            timeUs += dur;
            if (dateMs != NO_DATE) {
                // Carried forward: the next segment starts where this one ends.
                dateMs += dur / 1000;
            }
            sequence++;
            pendingDurationUs = -1;
            pendingOffset = -1;
            pendingLength = -1;
            pendingGap = false;
        }
        return new HlsMediaPlaylist(segments, master, endList, iFramesOnly, playlistType, timeUs,
                targetUs);
    }

    private static Key parseKey(String attrs, HttpUrl base) {
        String method = attr(attrs, "METHOD");
        if (method == null) {
            method = METHOD_NONE;
        }
        method = method.toUpperCase(Locale.ROOT);
        String uri = attr(attrs, "URI");
        String resolved = null;
        if (uri != null) {
            HttpUrl u = base.resolve(uri);
            // A data: or skd: key URI is not fetchable over HTTP; keep the raw
            // text so the caller sees a method/URI it cannot serve.
            resolved = u != null ? u.toString() : uri;
        }
        byte[] iv = null;
        String ivText = attr(attrs, "IV");
        if (ivText != null) {
            iv = parseIv(ivText);
        }
        String format = attr(attrs, "KEYFORMAT");
        if (format != null && isClearKeyFormat(format) && uri != null
                && !uri.regionMatches(true, 0, "skd:", 0, 4)) {
            // ClearKey: the key the site hands out openly (a raw key, a data:
            // URI, a JWK set or a ClearKey license server).
            List<String> kids = new ArrayList<>();
            String kid = attr(attrs, "KEYID");
            if (kid != null) {
                String hex = kid.trim().replaceFirst("^0[xX]", "").replace("-", "").toLowerCase(Locale.ROOT);
                if (hex.matches("[0-9a-f]{32}")) {
                    kids.add(hex);
                }
            }
            return new Key(method, resolved, iv, true, kids, base.toString());
        }
        if (format != null && !"identity".equalsIgnoreCase(format)) {
            // A DRM key format: the key is not a plain AES key.
            method = "KEYFORMAT:" + attr(attrs, "KEYFORMAT");
        } else if (uri != null && uri.regionMatches(true, 0, "skd:", 0, 4)) {
            // FairPlay names its keys skd:, with or without a KEYFORMAT.
            method = "KEYFORMAT:com.apple.streamingkeydelivery";
        }
        return new Key(method, resolved, iv);
    }

    static boolean isClearKeyFormat(String format) {
        String f = format.trim();
        for (String c : CLEARKEY_FORMATS) {
            if (c.equalsIgnoreCase(f)) {
                return true;
            }
        }
        return false;
    }

    private static InitSection parseMap(String attrs, HttpUrl base, @Nullable Key key,
                                        long sequence) {
        String uri = attr(attrs, "URI");
        if (uri == null) {
            throw new IllegalArgumentException("EXT-X-MAP without URI");
        }
        HttpUrl u = base.resolve(uri);
        if (u == null) {
            throw new IllegalArgumentException("unresolvable EXT-X-MAP URI");
        }
        long offset = 0;
        long length = -1;
        String range = attr(attrs, "BYTERANGE");
        if (range != null) {
            int at = range.indexOf('@');
            length = parseLong(at >= 0 ? range.substring(0, at) : range, -1);
            offset = at >= 0 ? parseLong(range.substring(at + 1), 0) : 0;
        }
        return new InitSection(u.toString(), offset, length, key, sequence);
    }

    /**
     * EXT-X-DEFINE (RFC 8216bis 4.4.2.3): NAME/VALUE, QUERYPARAM from the
     * playlist's own URL, or IMPORT from the master's ({@code imported}); an
     * IMPORT the master does not define is left undefined, so its references
     * stay as written.
     */
    static void define(String attrs, HttpUrl base, Map<String, String> vars, Map<String, String> imported) {
        String name = attr(attrs, "NAME");
        String value = attr(attrs, "VALUE");
        if (name != null && value != null) {
            vars.put(name, value);
            return;
        }
        String importName = attr(attrs, "IMPORT");
        if (importName != null) {
            String v = imported.get(importName);
            if (v != null) {
                vars.put(importName, v);
            }
            return;
        }
        String query = attr(attrs, "QUERYPARAM");
        if (query != null) {
            String q = base.queryParameter(query);
            if (q != null) {
                vars.put(query, q);
            }
        }
    }

    /** Replaces every {$name} defined; an undefined one is left as written. */
    static String substitute(String line, Map<String, String> vars) {
        if (vars.isEmpty() || line.indexOf("{$") < 0) {
            return line;
        }
        StringBuilder out = new StringBuilder(line.length());
        int i = 0;
        while (i < line.length()) {
            int open = line.indexOf("{$", i);
            if (open < 0) {
                out.append(line, i, line.length());
                break;
            }
            int close = line.indexOf('}', open + 2);
            if (close < 0) {
                out.append(line, i, line.length());
                break;
            }
            String v = vars.get(line.substring(open + 2, close));
            out.append(line, i, open);
            out.append(v != null ? v : line.substring(open, close + 1));
            i = close + 1;
        }
        return out.toString();
    }

    /** One attribute's value from an attribute list, quotes removed. */
    @Nullable
    static String attr(String attrs, String name) {
        int i = 0;
        int n = attrs.length();
        while (i < n) {
            int eq = attrs.indexOf('=', i);
            if (eq < 0) {
                return null;
            }
            String key = attrs.substring(i, eq).trim();
            int v = eq + 1;
            String value;
            int next;
            if (v < n && attrs.charAt(v) == '"') {
                int close = attrs.indexOf('"', v + 1);
                if (close < 0) {
                    close = n;
                }
                value = attrs.substring(v + 1, close);
                next = attrs.indexOf(',', close);
            } else {
                int comma = attrs.indexOf(',', v);
                value = attrs.substring(v, comma < 0 ? n : comma).trim();
                next = comma;
            }
            if (key.equalsIgnoreCase(name)) {
                return value;
            }
            if (next < 0) {
                return null;
            }
            i = next + 1;
        }
        return null;
    }

    private static long parseDurationUs(String extinf) {
        int comma = extinf.indexOf(',');
        String num = (comma >= 0 ? extinf.substring(0, comma) : extinf).trim();
        try {
            return Math.round(Double.parseDouble(num) * 1_000_000d);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** An ISO 8601 date-time, epoch ms, or {@link #NO_DATE}. */
    static long parseDate(String s) {
        String t = s.trim();
        try {
            return Instant.parse(t).toEpochMilli();
        } catch (DateTimeParseException e) {
            // An offset instead of Z ("+00:00"); "+0000" with no colon too.
            try {
                return OffsetDateTime.parse(t).toInstant().toEpochMilli();
            } catch (DateTimeParseException e2) {
                if (t.matches(".*[+-]\\d{4}$")) {
                    String fixed = t.substring(0, t.length() - 2) + ":" + t.substring(t.length() - 2);
                    try {
                        return OffsetDateTime.parse(fixed).toInstant().toEpochMilli();
                    } catch (DateTimeParseException ignored) {
                        // Falls through.
                    }
                }
                return NO_DATE;
            }
        }
    }

    private static long parseLong(String s, long fallback) {
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    @Nullable
    private static byte[] parseIv(String text) {
        String hex = text.trim();
        if (hex.startsWith("0x") || hex.startsWith("0X")) {
            hex = hex.substring(2);
        }
        if (hex.isEmpty() || hex.length() > 32) {
            return null;
        }
        while (hex.length() < 32) {
            hex = "0" + hex;
        }
        byte[] out = new byte[16];
        for (int k = 0; k < 16; k++) {
            int hi = Character.digit(hex.charAt(2 * k), 16);
            int lo = Character.digit(hex.charAt(2 * k + 1), 16);
            if (hi < 0 || lo < 0) {
                return null;
            }
            out[k] = (byte) ((hi << 4) | lo);
        }
        return out;
    }
}
