package com.solarized.firedown.hls;

import androidx.annotation.Nullable;

import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParser;
import javax.xml.parsers.SAXParserFactory;

import okhttp3.HttpUrl;

/**
 * A DASH manifest (ISO/IEC 23009-1), read into what a download needs: each
 * Period's AdaptationSets and Representations, with the attributes and the
 * segment addressing an element inherits from the ones above it, and each
 * Representation's segments as a list of URLs and byte ranges.
 *
 * <p>Addressing, all three kinds: SegmentTemplate with {@code @duration} or a
 * SegmentTimeline, SegmentList, and SegmentBase (one file; its
 * {@code @indexRange} names a sidx, which {@link DashLoader} reads for the byte
 * ranges). Template identifiers: {@code $RepresentationID$}, {@code $Number$},
 * {@code $Time$}, {@code $Bandwidth$}, {@code $$}, with a {@code %0Nd} width.
 *
 * <p>Read with SAX, namespace-aware; a DOCTYPE is refused outright (no
 * manifest needs one, and it is the door to entity expansion).
 */
public final class DashManifest {

    /** The most segments one representation may list: a bad timescale can ask for millions. */
    static final int MAX_SEGMENTS = 200_000;
    /** Elements read at most: a manifest is a few thousand. */
    static final int MAX_NODES = 500_000;

    public static final int VIDEO = 1;
    public static final int AUDIO = 2;
    public static final int TEXT = 3;
    public static final int OTHER = 0;

    /** One segment to fetch: a URL and its byte range ({@code length} -1: the whole resource). */
    public static final class Seg {
        public final String url;
        public final long offset;
        public final long length;
        public final long startUs;
        public final long durationUs;
        /** The last of a {@code @duration} template: it may not exist. */
        public final boolean optional;

        Seg(String url, long offset, long length, long startUs, long durationUs, boolean optional) {
            this.url = url;
            this.offset = offset;
            this.length = length;
            this.startUs = startUs;
            this.durationUs = durationUs;
            this.optional = optional;
        }
    }

    /** What to fetch and how: a list of segments, or one file whose index says them. */
    public static final class Addressing {
        @Nullable public final String initUrl;
        public final long initOffset;
        public final long initLength;
        public final List<Seg> segments;
        /** SegmentBase: the file, and its index's byte range (-1 when none is stated). */
        @Nullable public final String fileUrl;
        public final long indexOffset;
        public final long indexLength;

        Addressing(@Nullable String initUrl, long initOffset, long initLength, List<Seg> segments,
                   @Nullable String fileUrl, long indexOffset, long indexLength) {
            this.initUrl = initUrl;
            this.initOffset = initOffset;
            this.initLength = initLength;
            this.segments = segments;
            this.fileUrl = fileUrl;
            this.indexOffset = indexOffset;
            this.indexLength = indexLength;
        }

        public boolean singleFile() {
            return fileUrl != null;
        }
    }

    public static final class Representation {
        public final String id;
        public final long bandwidth;
        public final int width;
        public final int height;
        @Nullable public final String codecs;
        @Nullable public final String mimeType;
        /** Content protection on this representation or its set. */
        public final boolean protectedContent;
        final Node node;
        final AdaptationSet set;
        final String baseUrl;

        Representation(AdaptationSet set, Node node, String baseUrl) {
            this.set = set;
            this.node = node;
            this.baseUrl = baseUrl;
            this.id = attr(node, "id", "");
            this.bandwidth = parseLong(node.attr("bandwidth"), 0);
            this.width = (int) parseLong(inherited("width"), 0);
            this.height = (int) parseLong(inherited("height"), 0);
            this.codecs = inherited("codecs");
            this.mimeType = inherited("mimeType");
            this.protectedContent = set.protectedContent || node.child("ContentProtection") != null;
        }

        @Nullable
        private String inherited(String name) {
            String v = node.attr(name);
            return v != null ? v : set.node.attr(name);
        }

        public AdaptationSet set() {
            return set;
        }

        /** This representation's kind: its own mime type, else its set's. */
        public int type() {
            int own = typeOf(mimeType, codecs, null);
            return own != OTHER ? own : set.type;
        }

        /** Video and audio in one representation. */
        public boolean muxed() {
            return codecs != null && codecs.contains(",");
        }
    }

    public static final class AdaptationSet {
        @Nullable public final String id;
        /** Its place in its Period, counted from 0. */
        public final int index;
        public final int type;
        @Nullable public final String lang;
        /** Role values (main, alternate, description, commentary, caption...). */
        public final List<String> roles;
        /** An audio description for the blind (Role or Accessibility). */
        public final boolean description;
        /** A trick-play set (fast forward) or a set of thumbnail images. */
        public final boolean trickOrImages;
        /** An EssentialProperty whose scheme this does not know: the set must be skipped. */
        public final boolean unknownEssential;
        public final boolean protectedContent;
        public final List<Representation> representations = new ArrayList<>();
        final Node node;
        final Period period;

        AdaptationSet(Period period, Node node, int index) {
            this.period = period;
            this.node = node;
            this.index = index;
            this.id = node.attr("id");
            this.lang = node.attr("lang");
            List<String> roles = new ArrayList<>();
            boolean description = false;
            for (Node r : node.children("Role")) {
                String v = r.attr("value");
                if (v != null) {
                    roles.add(v.toLowerCase(Locale.ROOT));
                    if (v.equalsIgnoreCase("description")) {
                        description = true;
                    }
                }
            }
            for (Node a : node.children("Accessibility")) {
                // TV-Anytime AudioPurposeCS 1: audio description for the visually impaired.
                if ("urn:tva:metadata:cs:AudioPurposeCS:2007".equals(a.attr("schemeIdUri"))
                        && "1".equals(a.attr("value"))) {
                    description = true;
                }
                if ("description".equalsIgnoreCase(a.attr("value"))) {
                    description = true;
                }
            }
            this.roles = roles;
            this.description = description;
            boolean trick = false;
            boolean unknown = false;
            for (Node e : node.children("EssentialProperty")) {
                String scheme = e.attr("schemeIdUri");
                if ("http://dashif.org/guidelines/trickmode".equals(scheme)) {
                    trick = true;
                } else if (!knownEssential(scheme)) {
                    unknown = true;
                }
            }
            String mime = node.attr("mimeType");
            if (mime != null && mime.startsWith("image/")) {
                trick = true;
            }
            this.trickOrImages = trick;
            this.unknownEssential = unknown;
            this.protectedContent = node.child("ContentProtection") != null;
            this.type = typeOf(node.attr("mimeType"), node.attr("codecs"), node.attr("contentType"));
        }
    }

    public static final class Period {
        @Nullable public final String id;
        public final int index;
        public final long startUs;
        /** -1 when neither the Period, the next one, nor the manifest says. */
        public final long durationUs;
        public final List<AdaptationSet> sets = new ArrayList<>();
        final Node node;
        final String baseUrl;

        Period(Node node, int index, long startUs, long durationUs, String baseUrl) {
            this.node = node;
            this.index = index;
            this.id = node.attr("id");
            this.startUs = startUs;
            this.durationUs = durationUs;
            this.baseUrl = baseUrl;
        }
    }

    public final boolean dynamic;
    /** mediaPresentationDuration, -1 when absent. */
    public final long durationUs;
    public final List<Period> periods;
    /** An xlink:href Period, which this does not fetch. */
    public final boolean remotePeriods;

    private DashManifest(boolean dynamic, long durationUs, List<Period> periods, boolean remotePeriods) {
        this.dynamic = dynamic;
        this.durationUs = durationUs;
        this.periods = Collections.unmodifiableList(periods);
        this.remotePeriods = remotePeriods;
    }

    // ------------------------------------------------------------------ parse

    /**
     * Reads the manifest in {@code xml}. Relative URLs resolve against
     * {@code base}, the URL that answered.
     */
    public static DashManifest parse(byte[] xml, HttpUrl base) throws IOException {
        if (containsDoctype(xml)) {
            throw new IOException("the manifest carries a DOCTYPE");
        }
        Node root = tree(xml);
        if (root == null || !root.name.equals("MPD")) {
            throw new IOException("not a DASH manifest");
        }
        boolean dynamic = "dynamic".equals(root.attr("type"));
        long total = parseDurationUs(root.attr("mediaPresentationDuration"));
        String mpdBase = resolve(base.toString(), root);
        List<Node> periodNodes = root.children("Period");
        List<Period> periods = new ArrayList<>();
        boolean remote = false;
        long nextStart = 0;
        for (int i = 0; i < periodNodes.size(); i++) {
            Node p = periodNodes.get(i);
            if (p.attr("href") != null) {
                remote = true;
                continue;
            }
            long start = p.attr("start") != null ? parseDurationUs(p.attr("start")) : nextStart;
            if (start < 0) {
                start = nextStart;
            }
            long duration = parseDurationUs(p.attr("duration"));
            if (duration < 0 && i + 1 < periodNodes.size()) {
                long nextAt = parseDurationUs(periodNodes.get(i + 1).attr("start"));
                if (nextAt > start) {
                    duration = nextAt - start;
                }
            }
            if (duration < 0 && total > start && i == periodNodes.size() - 1) {
                duration = total - start;
            }
            if (duration == 0) {
                continue; // an empty period is skipped
            }
            Period period = new Period(p, periods.size(), start, duration, resolve(mpdBase, p));
            List<Node> setNodes = p.children("AdaptationSet");
            for (int k = 0; k < setNodes.size(); k++) {
                Node s = setNodes.get(k);
                AdaptationSet set = new AdaptationSet(period, s, k);
                String setBase = resolve(period.baseUrl, s);
                for (Node r : s.children("Representation")) {
                    set.representations.add(new Representation(set, r, resolve(setBase, r)));
                }
                period.sets.add(set);
            }
            periods.add(period);
            nextStart = duration > 0 ? start + duration : start;
        }
        return new DashManifest(dynamic, total, periods, remote);
    }

    // ------------------------------------------------------------- addressing

    /**
     * The segments of {@code r}: from its SegmentList, its SegmentTemplate or
     * its SegmentBase, the nearest level that has one winning, its attributes
     * inherited field by field from the levels above.
     */
    public static Addressing addressing(Representation r) throws IOException {
        Node[] levels = {r.set.period.node, r.set.node, r.node};
        Period period = r.set.period;
        if (has(levels, "SegmentList")) {
            return segmentList(r, levels, period);
        }
        if (has(levels, "SegmentTemplate")) {
            return segmentTemplate(r, levels, period);
        }
        // SegmentBase, or nothing at all: the representation's BaseURL is the file.
        String init = merged(levels, "SegmentBase", "Initialization", "range");
        String index = merged(levels, "SegmentBase", null, "indexRange");
        long[] ir = range(init);
        long[] xr = range(index);
        return new Addressing(ir != null ? r.baseUrl : null, ir != null ? ir[0] : 0, ir != null ? ir[1] : -1,
                Collections.emptyList(), r.baseUrl, xr != null ? xr[0] : -1, xr != null ? xr[1] : -1);
    }

    private static Addressing segmentList(Representation r, Node[] levels, Period period) throws IOException {
        long timescale = parseLong(merged(levels, "SegmentList", null, "timescale"), 1);
        long duration = parseLong(merged(levels, "SegmentList", null, "duration"), 0);
        String initUrl = merged(levels, "SegmentList", "Initialization", "sourceURL");
        String initRange = merged(levels, "SegmentList", "Initialization", "range");
        boolean hasInit = initUrl != null || initRange != null;
        long[] ir = range(initRange);
        Node list = nearest(levels, "SegmentList");
        List<Node> urls = list != null ? list.children("SegmentURL") : Collections.emptyList();
        List<Long[]> timeline = timeline(levels, "SegmentList", timescale, period);
        List<Seg> segs = new ArrayList<>();
        long t = 0;
        for (int i = 0; i < urls.size(); i++) {
            Node u = urls.get(i);
            String media = u.attr("media");
            String url = media != null ? resolveUrl(r.baseUrl, media) : r.baseUrl;
            long[] mr = range(u.attr("mediaRange"));
            long d;
            long start;
            if (timeline != null && i < timeline.size()) {
                start = timeline.get(i)[0];
                d = timeline.get(i)[1];
            } else {
                start = t;
                d = duration;
            }
            segs.add(new Seg(url, mr != null ? mr[0] : 0, mr != null ? mr[1] : -1,
                    ticksToUs(start, timescale), ticksToUs(d, timescale), false));
            t = start + d;
            if (segs.size() > MAX_SEGMENTS) {
                throw new IOException("more than " + MAX_SEGMENTS + " segments");
            }
        }
        return new Addressing(hasInit ? (initUrl != null ? resolveUrl(r.baseUrl, initUrl) : r.baseUrl) : null,
                ir != null ? ir[0] : 0, ir != null ? ir[1] : -1, segs, null, -1, -1);
    }

    private static Addressing segmentTemplate(Representation r, Node[] levels, Period period)
            throws IOException {
        String media = merged(levels, "SegmentTemplate", null, "media");
        String init = merged(levels, "SegmentTemplate", null, "initialization");
        if (init == null) {
            init = merged(levels, "SegmentTemplate", "Initialization", "sourceURL");
        }
        if (media == null) {
            throw new IOException("a SegmentTemplate with no media");
        }
        long timescale = parseLong(merged(levels, "SegmentTemplate", null, "timescale"), 1);
        long duration = parseLong(merged(levels, "SegmentTemplate", null, "duration"), 0);
        long startNumber = parseLong(merged(levels, "SegmentTemplate", null, "startNumber"), 1);
        long pto = parseLong(merged(levels, "SegmentTemplate", null, "presentationTimeOffset"), 0);
        if (timescale <= 0) {
            throw new IOException("a SegmentTemplate with timescale " + timescale);
        }
        List<Long[]> timeline = timeline(levels, "SegmentTemplate", timescale, period);
        List<Seg> segs = new ArrayList<>();
        if (timeline != null) {
            for (int i = 0; i < timeline.size(); i++) {
                long t = timeline.get(i)[0];
                long d = timeline.get(i)[1];
                String url = resolveUrl(r.baseUrl, expand(media, r, startNumber + i, t));
                segs.add(new Seg(url, 0, -1, ticksToUs(t - pto, timescale), ticksToUs(d, timescale), false));
            }
        } else {
            if (duration <= 0) {
                throw new IOException("a SegmentTemplate with neither a duration nor a timeline");
            }
            if (period.durationUs < 0) {
                throw new IOException("a template period of unknown length");
            }
            double count = Math.ceil(period.durationUs * (double) timescale / 1_000_000.0 / duration - 1e-9);
            if (count > MAX_SEGMENTS) {
                throw new IOException(count + " segments");
            }
            int n = (int) count;
            for (int i = 0; i < n; i++) {
                long t = (long) i * duration;
                long d = Math.min(duration, Math.max(1,
                        period.durationUs * timescale / 1_000_000L - t));
                String url = resolveUrl(r.baseUrl, expand(media, r, startNumber + i, t + pto));
                // The last one is rounded up: it may not exist.
                segs.add(new Seg(url, 0, -1, ticksToUs(t, timescale), ticksToUs(d, timescale), i == n - 1 && n > 1));
            }
        }
        String initUrl = init != null ? resolveUrl(r.baseUrl, expand(init, r, startNumber, 0)) : null;
        return new Addressing(initUrl, 0, -1, segs, null, -1, -1);
    }

    /**
     * A SegmentTimeline as {start, duration} in the template's timescale, or
     * null when there is none. {@code r="-1"} repeats to the next S or the
     * period's end.
     */
    @Nullable
    private static List<Long[]> timeline(Node[] levels, String kind, long timescale, Period period)
            throws IOException {
        Node tl = null;
        for (int i = levels.length - 1; i >= 0 && tl == null; i--) {
            Node k = levels[i].child(kind);
            if (k != null) {
                tl = k.child("SegmentTimeline");
            }
        }
        if (tl == null) {
            return null;
        }
        long pto = parseLong(merged(levels, kind, null, "presentationTimeOffset"), 0);
        List<Node> ss = tl.children("S");
        List<Long[]> out = new ArrayList<>();
        long t = 0;
        for (int i = 0; i < ss.size(); i++) {
            Node s = ss.get(i);
            if (s.attr("t") != null) {
                t = parseLong(s.attr("t"), t);
            }
            long d = parseLong(s.attr("d"), 0);
            if (d <= 0) {
                throw new IOException("a timeline S with no duration");
            }
            long repeat = parseLong(s.attr("r"), 0);
            if (repeat < 0) {
                long end;
                if (i + 1 < ss.size() && ss.get(i + 1).attr("t") != null) {
                    end = parseLong(ss.get(i + 1).attr("t"), t);
                } else if (period.durationUs > 0) {
                    end = pto + period.durationUs * timescale / 1_000_000L;
                } else {
                    throw new IOException("an open-ended timeline in a period of unknown length");
                }
                repeat = Math.max(0, (end - t + d - 1) / d - 1);
            }
            for (long k = 0; k <= repeat; k++) {
                out.add(new Long[]{t, d});
                t += d;
                if (out.size() > MAX_SEGMENTS) {
                    throw new IOException("more than " + MAX_SEGMENTS + " segments");
                }
            }
        }
        return out;
    }

    private static final Pattern IDENTIFIER = Pattern.compile("\\$(RepresentationID|Number|Time|Bandwidth|SubNumber)?(%0(\\d{1,2})d)?\\$");

    /** The template with its identifiers filled in. */
    static String expand(String template, Representation r, long number, long time) throws IOException {
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < template.length()) {
            int d = template.indexOf('$', i);
            if (d < 0) {
                out.append(template, i, template.length());
                break;
            }
            out.append(template, i, d);
            int e = template.indexOf('$', d + 1);
            if (e < 0) {
                throw new IOException("an unclosed identifier in " + template);
            }
            String id = template.substring(d, e + 1);
            if (id.equals("$$")) {
                out.append('$');
                i = e + 1;
                continue;
            }
            Matcher m = IDENTIFIER.matcher(id);
            if (!m.matches() || m.group(1) == null) {
                throw new IOException("an identifier this does not read: " + id);
            }
            String value;
            switch (m.group(1)) {
                case "RepresentationID":
                    if (m.group(2) != null) {
                        throw new IOException("a width on $RepresentationID$");
                    }
                    value = r.id;
                    break;
                case "Number":
                    value = Long.toString(number);
                    break;
                case "Time":
                    value = Long.toString(time);
                    break;
                case "Bandwidth":
                    value = Long.toString(r.bandwidth);
                    break;
                default:
                    throw new IOException("an identifier this does not read: " + id);
            }
            if (m.group(3) != null) {
                int width = Integer.parseInt(m.group(3));
                StringBuilder padded = new StringBuilder();
                for (int k = value.length(); k < width; k++) {
                    padded.append('0');
                }
                value = padded.append(value).toString();
            }
            out.append(value);
            i = e + 1;
        }
        return out.toString();
    }

    // ----------------------------------------------------------------- helpers

    /** The kind of a set or representation from its mime type, codecs or contentType. */
    static int typeOf(@Nullable String mime, @Nullable String codecs, @Nullable String contentType) {
        if (contentType != null) {
            switch (contentType.toLowerCase(Locale.ROOT)) {
                case "video": return VIDEO;
                case "audio": return AUDIO;
                case "text": return TEXT;
                case "image": return OTHER;
                default: break;
            }
        }
        if (mime != null) {
            String m = mime.toLowerCase(Locale.ROOT);
            if (m.startsWith("video/")) return VIDEO;
            if (m.startsWith("audio/")) return AUDIO;
            if (m.startsWith("text/") || m.contains("ttml") || m.contains("vtt")) return TEXT;
            if (m.startsWith("image/")) return OTHER;
        }
        if (codecs != null) {
            String c = codecs.toLowerCase(Locale.ROOT);
            if (c.startsWith("stpp") || c.startsWith("wvtt")) return TEXT;
            if (c.startsWith("avc") || c.startsWith("hev") || c.startsWith("hvc") || c.startsWith("av01")
                    || c.startsWith("vp09") || c.startsWith("vp9") || c.startsWith("vp8") || c.startsWith("dvh")) {
                return VIDEO;
            }
            if (c.startsWith("mp4a") || c.startsWith("opus") || c.startsWith("ac-3") || c.startsWith("ec-3")
                    || c.startsWith("flac") || c.startsWith("vorbis")) {
                return AUDIO;
            }
        }
        return OTHER;
    }

    /** EssentialProperty schemes that change nothing this reads. */
    private static boolean knownEssential(@Nullable String scheme) {
        if (scheme == null) {
            return false;
        }
        switch (scheme) {
            case "urn:mpeg:mpegB:cicp:ColourPrimaries":
            case "urn:mpeg:mpegB:cicp:TransferCharacteristics":
            case "urn:mpeg:mpegB:cicp:MatrixCoefficients":
            case "urn:mpeg:dash:adaptation-set-switching:2016":
            case "http://dashif.org/guidelines/last-segment-number":
                return true;
            default:
                return false;
        }
    }

    private static boolean has(Node[] levels, String kind) {
        for (Node n : levels) {
            if (n.child(kind) != null) {
                return true;
            }
        }
        return false;
    }

    @Nullable
    private static Node nearest(Node[] levels, String kind) {
        for (int i = levels.length - 1; i >= 0; i--) {
            Node k = levels[i].child(kind);
            if (k != null) {
                return k;
            }
        }
        return null;
    }

    /**
     * An attribute of the segment element {@code kind} (or of its child
     * {@code sub}), from the nearest level that states it.
     */
    @Nullable
    private static String merged(Node[] levels, String kind, @Nullable String sub, String attr) {
        for (int i = levels.length - 1; i >= 0; i--) {
            Node k = levels[i].child(kind);
            if (k == null) {
                continue;
            }
            Node n = sub != null ? k.child(sub) : k;
            if (n != null && n.attr(attr) != null) {
                return n.attr(attr);
            }
        }
        return null;
    }

    /** "a-b" as {offset, length}, or null. */
    @Nullable
    static long[] range(@Nullable String s) {
        if (s == null) {
            return null;
        }
        int dash = s.indexOf('-');
        if (dash <= 0) {
            return null;
        }
        long a = parseLong(s.substring(0, dash).trim(), -1);
        long b = parseLong(s.substring(dash + 1).trim(), -1);
        if (a < 0 || b < a) {
            return null;
        }
        return new long[]{a, b - a + 1};
    }

    /** The element's first BaseURL resolved against {@code parent}, else {@code parent}. */
    private static String resolve(String parent, Node n) {
        Node b = n.child("BaseURL");
        if (b == null || b.text.toString().trim().isEmpty()) {
            return parent;
        }
        return resolveUrl(parent, b.text.toString().trim());
    }

    static String resolveUrl(String base, String ref) {
        HttpUrl b = HttpUrl.parse(base);
        HttpUrl u = b != null ? b.resolve(ref) : HttpUrl.parse(ref);
        return u != null ? u.toString() : ref;
    }

    static long ticksToUs(long ticks, long timescale) {
        return timescale <= 0 ? 0 : Math.round(ticks * 1_000_000.0 / timescale);
    }

    private static String attr(Node n, String name, String fallback) {
        String v = n.attr(name);
        return v != null ? v : fallback;
    }

    static long parseLong(@Nullable String s, long fallback) {
        if (s == null) {
            return fallback;
        }
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static final Pattern ISO_DURATION = Pattern.compile(
            "^(-)?P(?:(\\d+(?:\\.\\d+)?)Y)?(?:(\\d+(?:\\.\\d+)?)M)?(?:(\\d+(?:\\.\\d+)?)D)?"
                    + "(?:T(?:(\\d+(?:\\.\\d+)?)H)?(?:(\\d+(?:\\.\\d+)?)M)?(?:(\\d+(?:\\.\\d+)?)S)?)?$");

    /** An ISO 8601 duration (PT1H2M3.5S) in microseconds, or -1. Years and months are 365 and 30 days. */
    static long parseDurationUs(@Nullable String s) {
        if (s == null) {
            return -1;
        }
        Matcher m = ISO_DURATION.matcher(s.trim());
        if (!m.matches() || m.group(1) != null) {
            return -1;
        }
        double seconds = 0;
        double[] unit = {0, 365 * 86400.0, 30 * 86400.0, 86400.0, 3600.0, 60.0, 1.0};
        for (int g = 2; g <= 7; g++) {
            if (m.group(g) != null) {
                seconds += Double.parseDouble(m.group(g)) * unit[g - 1];
            }
        }
        return Math.round(seconds * 1_000_000.0);
    }

    private static boolean containsDoctype(byte[] xml) {
        byte[] needle = "<!doctype".getBytes(StandardCharsets.US_ASCII);
        outer:
        for (int i = 0; i + needle.length <= xml.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                int c = xml[i + j];
                if (c >= 'A' && c <= 'Z') {
                    c += 'a' - 'A';
                }
                if (c != needle[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    // -------------------------------------------------------------- the tree

    /** An element: its local name, attributes (by local name), children and text. */
    static final class Node {
        final String name;
        final Map<String, String> attrs = new HashMap<>();
        final List<Node> children = new ArrayList<>();
        final StringBuilder text = new StringBuilder();

        Node(String name) {
            this.name = name;
        }

        @Nullable
        String attr(String n) {
            return attrs.get(n);
        }

        @Nullable
        Node child(String n) {
            for (Node c : children) {
                if (c.name.equals(n)) {
                    return c;
                }
            }
            return null;
        }

        List<Node> children(String n) {
            List<Node> out = new ArrayList<>();
            for (Node c : children) {
                if (c.name.equals(n)) {
                    out.add(c);
                }
            }
            return out;
        }
    }

    @Nullable
    private static Node tree(byte[] xml) throws IOException {
        TreeHandler handler = new TreeHandler();
        try {
            SAXParserFactory factory = SAXParserFactory.newInstance();
            factory.setNamespaceAware(true);
            setFeatureQuietly(factory, "http://xml.org/sax/features/external-general-entities");
            setFeatureQuietly(factory, "http://xml.org/sax/features/external-parameter-entities");
            SAXParser parser = factory.newSAXParser();
            parser.getXMLReader().setEntityResolver((publicId, systemId) ->
                    new InputSource(new StringReader("")));
            parser.parse(new ByteArrayInputStream(xml), handler);
        } catch (SAXException | ParserConfigurationException e) {
            throw new IOException("unreadable DASH manifest: " + e.getMessage(), e);
        }
        return handler.root;
    }

    private static void setFeatureQuietly(SAXParserFactory factory, String feature) {
        try {
            factory.setFeature(feature, false);
        } catch (Exception ignored) {
            // A parser that does not know the feature does not resolve it either.
        }
    }

    private static final class TreeHandler extends DefaultHandler {
        @Nullable Node root;
        private final List<Node> stack = new ArrayList<>();
        private int nodes;

        @Override
        public void startElement(String uri, String localName, String qName, Attributes attributes)
                throws SAXException {
            if (++nodes > MAX_NODES) {
                throw new SAXException("more than " + MAX_NODES + " elements");
            }
            String name = localName != null && !localName.isEmpty() ? localName : qName;
            Node n = new Node(name);
            for (int i = 0; i < attributes.getLength(); i++) {
                String an = attributes.getLocalName(i);
                if (an == null || an.isEmpty()) {
                    an = attributes.getQName(i);
                    int colon = an.indexOf(':');
                    if (colon >= 0) {
                        an = an.substring(colon + 1);
                    }
                }
                n.attrs.put(an, attributes.getValue(i));
            }
            if (stack.isEmpty()) {
                root = n;
            } else {
                stack.get(stack.size() - 1).children.add(n);
            }
            stack.add(n);
        }

        @Override
        public void endElement(String uri, String localName, String qName) {
            if (!stack.isEmpty()) {
                stack.remove(stack.size() - 1);
            }
        }

        @Override
        public void characters(char[] ch, int start, int length) {
            if (!stack.isEmpty()) {
                Node n = stack.get(stack.size() - 1);
                if (n.text.length() < 8192) {
                    n.text.append(ch, start, length);
                }
            }
        }
    }
}
