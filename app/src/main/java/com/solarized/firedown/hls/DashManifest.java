package com.solarized.firedown.hls;

import androidx.annotation.Nullable;

import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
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

    /** Segments a live representation lists at most: the newest, a recording reads on from its edge. */
    static final int MAX_LIVE_WINDOW = 120;
    /** How long after its end a computed live segment is asked for (its availability, less a margin). */
    static final long LIVE_MARGIN_US = 1_000_000;
    /** No live clock: the manifest is read as a finished one. */
    public static final long NOT_LIVE = Long.MIN_VALUE;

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
            this(url, offset, length, startUs, durationUs, optional, false);
        }

        /** A live template's segment computed from the clock, not listed by the manifest. */
        public final boolean computed;

        Seg(String url, long offset, long length, long startUs, long durationUs, boolean optional,
            boolean computed) {
            this.computed = computed;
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
        /**
         * A DRM system (Widevine, PlayReady, FairPlay) names this
         * representation, its set, Period or the MPD, and no ClearKey
         * license URL opens it. A marker alone (mp4protection), ClearKey or
         * segment AES does not: whether such a stream is encrypted is for its
         * init section to say.
         */
        public boolean protectedContent;
        /** The page gave its player ClearKey keys that open this track ({@link #withPageKeys}). */
        public boolean pageKeyed;
        /** An enhancement layer (@dependencyId): not a picture of its own. */
        public final boolean dependent;
        /**
         * ClearKey: the license URL of a ClearKey ContentProtection (the
         * dashif:Laurl in the urn:uuid:e2719d58 element) on this
         * representation, its set, or an MPD definition they name; null when
         * there is none. Never read from any other system's element.
         */
        @Nullable public final String clearKeyUrl;
        /** The cenc:default_KID values stated at those levels (32 lowercase hex). */
        public final List<String> defaultKids;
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
            this.dependent = node.attr("dependencyId") != null;
            Node[] levels = {node, set.node};
            this.clearKeyUrl = clearKeyUrl(levels, set.period.protectionDefs, baseUrl);
            this.defaultKids = defaultKids(levels, set.period.protectionDefs);
            // A DRM system beside ClearKey: the ClearKey key opens the track
            // (the user's call), so only a track with no ClearKey license URL
            // is DRM's. The DRM system's own server is never asked.
            this.protectedContent = (set.protectedContent || drmSystem(node, set.period.protectionRefs, false))
                    && clearKeyUrl == null;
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
        /** The first such scheme, for a refusal to name. */
        @Nullable public final String unknownScheme;
        /** Annex I URL parameters: the query every segment URL takes, null when none. */
        @Nullable final String urlQuery;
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
                String scheme = r.attr("schemeIdUri");
                // Only the DASH role scheme's values mean main, description...
                if (v != null && (scheme == null || "urn:mpeg:dash:role:2011".equals(scheme))) {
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
            String unknownScheme = null;
            String urlQuery = null;
            for (Node e : node.children("EssentialProperty")) {
                String scheme = e.attr("schemeIdUri");
                if ("http://dashif.org/guidelines/trickmode".equals(scheme)) {
                    trick = true;
                } else if ("urn:mpeg:dash:urlparam:2014".equals(scheme) && mpdQuery(e, period) != null) {
                    urlQuery = mpdQuery(e, period);
                } else if (!knownEssential(scheme)) {
                    unknown = true;
                    if (unknownScheme == null) {
                        unknownScheme = scheme;
                    }
                }
            }
            String mime = node.attr("mimeType");
            if (mime != null && mime.startsWith("image/")) {
                trick = true;
            }
            this.trickOrImages = trick;
            this.unknownEssential = unknown;
            this.unknownScheme = unknownScheme;
            this.urlQuery = urlQuery;
            this.protectedContent = period.drm || drmSystem(node, period.protectionRefs, false);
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
        /** A DRM system named on the Period or the MPD. */
        final boolean drm;
        /** The MPD's ContentProtection definitions by @refId: their scheme, for an @ref to name. */
        final Map<String, String> protectionRefs;
        /** The same definitions, whole (a ClearKey license URL or KID in one), plus "" for the MPD's own elements. */
        final Map<String, List<Node>> protectionDefs;
        /** The manifest URL's query, "" when it has none. */
        final String manifestQuery;
        /** The manifest's own URL (what answered): a ClearKey license URL on another origin gets no cookies. */
        public final String manifestUrl;

        Period(Node node, int index, long startUs, long durationUs, String baseUrl, boolean mpdDrm,
               Map<String, String> protectionRefs, Map<String, List<Node>> protectionDefs,
               String manifestQuery, String manifestUrl) {
            this.node = node;
            this.manifestUrl = manifestUrl;
            this.protectionDefs = protectionDefs;
            this.manifestQuery = manifestQuery;
            this.protectionRefs = protectionRefs;
            this.drm = mpdDrm || drmSystem(node, protectionRefs, false);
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

    /** availabilityStartTime, epoch ms, or {@link #NOT_LIVE}. */
    public long availabilityStartMs = NOT_LIVE;
    /** minimumUpdatePeriod, -1 when absent (a dynamic manifest that will not change). */
    public long minimumUpdatePeriodUs = -1;
    /** timeShiftBufferDepth, -1 when absent. */
    public long timeShiftBufferDepthUs = -1;
    /** publishTime as written, or null. */
    @Nullable public String publishTime;
    /** The first MPD Location, resolved: where to reload from. */
    @Nullable public String location;
    /** UTCTiming elements, in the manifest's order: {scheme, value}. */
    public final List<String[]> utcTimings = new ArrayList<>();

    private DashManifest(boolean dynamic, long durationUs, List<Period> periods, boolean remotePeriods) {
        this.dynamic = dynamic;
        this.durationUs = durationUs;
        this.periods = Collections.unmodifiableList(periods);
        this.remotePeriods = remotePeriods;
    }

    /**
     * A dynamic manifest that will not change any more (no minimumUpdatePeriod)
     * and states its length: an event that has ended, read from its start.
     */
    public boolean finishedEvent() {
        return dynamic && minimumUpdatePeriodUs < 0 && durationUs > 0;
    }

    /** A live manifest this reads as live: dynamic, not a finished event. */
    public boolean live() {
        return dynamic && !finishedEvent();
    }

    /** A Period's identity across reloads: its id, else its start. */
    public static String periodKey(Period p) {
        return p.id != null ? "i" + p.id : "s" + p.startUs;
    }

    /** An xs:dateTime as epoch ms ({@code Z}, an offset, or none: UTC), or {@link #NOT_LIVE}. */
    static long parseDateTimeMs(@Nullable String s) {
        if (s == null || s.trim().isEmpty()) {
            return NOT_LIVE;
        }
        String v = s.trim();
        try {
            return OffsetDateTime.parse(v).toInstant().toEpochMilli();
        } catch (DateTimeParseException e) {
            try {
                return LocalDateTime.parse(v).toInstant(ZoneOffset.UTC).toEpochMilli();
            } catch (DateTimeParseException e2) {
                return NOT_LIVE;
            }
        }
    }

    // ------------------------------------------------------------------ parse

    /**
     * Reads the manifest in {@code xml}. Relative URLs resolve against
     * {@code base}, the URL that answered.
     */
    public static DashManifest parse(byte[] xml, HttpUrl base) throws IOException {
        return parse(xml, base, null);
    }

    /**
     * Fetches an xlink Period's remote content. A definitive answer that
     * there is none (a 4xx, a body that is not XML) is {@link RemoteRefused},
     * after which the placeholder's own content is used; any other
     * IOException (a timeout, a 5xx after the retries) fails the manifest.
     */
    public interface RemoteLoader {
        /** The body at {@code url} and the URL that answered. {@code slot} names the placeholder (a cache key). */
        HlsDownloader.Document fetch(HttpUrl url, String slot) throws IOException;

        /**
         * What {@link #fetch} answered before for this slot and URL, with no
         * request: the body, {@link RemoteRefused} again, or null.
         */
        @Nullable
        default HlsDownloader.Document cached(HttpUrl url, String slot) throws IOException {
            return null;
        }
    }

    /** The remote content of an xlink Period does not exist (4xx, not XML). */
    public static final class RemoteRefused extends IOException {
        public RemoteRefused(String message) {
            super(message);
        }
    }

    static final String RESOLVE_TO_ZERO = "urn:mpeg:dash:resolve-to-zero:2013";
    /** How deep remote Periods may link to further remote Periods. */
    static final int MAX_REMOTE_DEPTH = 3;
    /** At most this many remote fetches for one manifest. */
    static final int MAX_REMOTE_FETCHES = 32;
    /** A remote Period's body, at most. */
    static final int MAX_REMOTE_BYTES = 4 * 1024 * 1024;

    /**
     * {@link #parse(byte[], HttpUrl)} with xlink Periods resolved through
     * {@code loader} (ISO/IEC 23009-1 5.5): each Period with an
     * {@code xlink:href} is replaced by the Periods its remote body holds
     * (none = removed), {@code resolve-to-zero} removes it, and a remote body
     * that does not exist leaves the placeholder's own content (the spec's
     * default content) with its link stripped. A remote body's own links
     * resolve against the URL that answered it; its BaseURLs against the
     * MPD, as if it had been written there. With no loader an xlink Period
     * marks the manifest {@link #remotePeriods}. In a dynamic manifest a
     * Period not yet placed in time (no start, the one before it with no
     * duration) is not fetched: every fetch is an ad decision on the server.
     */
    public static DashManifest parse(byte[] xml, HttpUrl base, @Nullable RemoteLoader loader) throws IOException {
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
        // ContentProtection on the MPD with @refId is only a definition (5th
        // edition): it applies to the sets whose ContentProtection names it by
        // @ref. One with no @refId applies to everything.
        Map<String, String> protectionRefs = new HashMap<>();
        Map<String, List<Node>> protectionDefs = new HashMap<>();
        for (Node c : root.children("ContentProtection")) {
            String refId = c.attr("refId");
            String scheme = c.attr("schemeIdUri");
            if (refId != null && scheme != null) {
                protectionRefs.put(refId, scheme);
            }
            String key = refId != null ? refId : "";
            List<Node> l = protectionDefs.get(key);
            if (l == null) {
                l = new ArrayList<>();
                protectionDefs.put(key, l);
            }
            l.add(c);
        }
        boolean mpdDrm = drmSystem(root, protectionRefs, true);
        List<Node> periodNodes = root.children("Period");
        boolean remote = false;
        if (loader != null) {
            periodNodes = expandRemote(periodNodes, base, loader, dynamic, 0, new HashSet<>(), new int[] {0});
        }
        List<Period> periods = new ArrayList<>();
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
            Period period = new Period(p, periods.size(), start, duration, resolve(mpdBase, p), mpdDrm, protectionRefs, protectionDefs,
                    base.encodedQuery() != null ? base.encodedQuery() : "", base.toString());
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
        DashManifest m = new DashManifest(dynamic, total, periods, remote);
        m.availabilityStartMs = parseDateTimeMs(root.attr("availabilityStartTime"));
        m.minimumUpdatePeriodUs = parseDurationUs(root.attr("minimumUpdatePeriod"));
        m.timeShiftBufferDepthUs = parseDurationUs(root.attr("timeShiftBufferDepth"));
        m.publishTime = root.attr("publishTime");
        Node location = root.child("Location");
        if (location != null && !location.text.toString().trim().isEmpty()) {
            m.location = resolveUrl(base.toString(), location.text.toString().trim());
        }
        for (Node u : root.children("UTCTiming")) {
            String scheme = u.attr("schemeIdUri");
            String value = u.attr("value");
            if (scheme != null && value != null) {
                m.utcTimings.add(new String[] {scheme.trim(), value.trim()});
            }
        }
        return m;
    }

    // ------------------------------------------------------------------ xlink

    /**
     * {@code periods} with every xlink Period replaced by its remote content.
     * {@code linkBase} resolves the links at this level: the MPD's URL, or the
     * URL that answered a remote body. {@code chain} holds the links being
     * resolved above this level (a cycle is refused); {@code fetches} counts
     * the network fetches of the manifest (a cached body is not one).
     */
    private static List<Node> expandRemote(List<Node> periods, HttpUrl linkBase, RemoteLoader loader,
                                           boolean dynamic, int depth, Set<String> chain, int[] fetches)
            throws IOException {
        List<Node> out = new ArrayList<>();
        // Where the next Period starts when it does not say (the previous
        // one's end), for a placeholder's name and to keep the timeline when
        // a placeholder goes.
        long runStart = depth == 0 ? 0 : -1;
        for (int i = 0; i < periods.size(); i++) {
            Node p = periods.get(i);
            long pStart = p.attr("start") != null ? parseDurationUs(p.attr("start")) : runStart;
            long pDur = parseDurationUs(p.attr("duration"));
            String href = p.attr("href");
            if (href == null) {
                out.add(p);
                runStart = pStart >= 0 && pDur > 0 ? pStart + pDur : -1;
                continue;
            }
            href = href.trim();
            Node prev = out.isEmpty() ? null : out.get(out.size() - 1);
            if (depth == 0 && dynamic && p.attr("start") == null && prev != null && prev.attr("duration") == null) {
                runStart = -1;
                continue; // announced, not yet placed: fetched once it has a start
            }
            List<Node> fetched = null;
            if (!RESOLVE_TO_ZERO.equals(href)) {
                HttpUrl url = linkBase.resolve(href);
                String slot = p.attr("id") != null ? "x" + p.attr("id")
                        : pStart >= 0 ? "s" + pStart : "h" + href + "#" + i;
                fetched = fetchRemote(p, url, slot, loader, dynamic, depth, chain, fetches);
                if (fetched != null) {
                    place(fetched, slot, pStart, pDur);
                    out.addAll(fetched);
                } else {
                    // No remote content: the placeholder's own is the default.
                    p.attrs.remove("href");
                    p.attrs.remove("actuate");
                    if (!p.children("AdaptationSet").isEmpty()) {
                        out.add(p);
                    }
                }
            }
            // Whatever took the slot (remote Periods, its default, nothing):
            // the next Period, with no start of its own, starts where the slot ends.
            runStart = pStart >= 0 && pDur > 0 ? pStart + pDur : fetched != null ? endOf(fetched) : -1;
            if (runStart >= 0 && i + 1 < periods.size() && periods.get(i + 1).attr("start") == null) {
                periods.get(i + 1).attrs.put("start", durationText(runStart));
            }
        }
        return out;
    }

    /**
     * The remote Periods of placeholder {@code p}, expanded in turn, or null
     * when there are none to use (refused, a cycle, too deep). Past
     * {@link #MAX_REMOTE_FETCHES} a static manifest fails (content would be
     * missing); a live one keeps the placeholder until a later reload.
     */
    @Nullable
    private static List<Node> fetchRemote(Node p, @Nullable HttpUrl url, String slot, RemoteLoader loader,
                                          boolean dynamic, int depth, Set<String> chain, int[] fetches)
            throws IOException {
        if (url == null || depth >= MAX_REMOTE_DEPTH || chain.contains(url.toString())) {
            return null;
        }
        HlsDownloader.Document doc;
        try {
            doc = loader.cached(url, slot);
            if (doc == null) {
                if (fetches[0] >= MAX_REMOTE_FETCHES) {
                    if (dynamic) {
                        return null;
                    }
                    throw new IOException("more than " + MAX_REMOTE_FETCHES + " xlink Periods");
                }
                fetches[0]++;
                doc = loader.fetch(url, slot);
            }
            List<Node> fetched = remotePeriods(doc.bytes);
            chain.add(url.toString());
            try {
                return expandRemote(fetched, doc.url, loader, dynamic, depth + 1, chain, fetches);
            } finally {
                chain.remove(url.toString());
            }
        } catch (RemoteRefused e) {
            return null;
        }
    }

    /**
     * Fetched Periods put in their slot: ids of their own under the slot (an
     * ad server can answer every break with one id, or none), the slot's
     * start on the first (a body written standalone says PT0S) and none on
     * the rest, and the slot's length on the last when it states none.
     */
    private static void place(List<Node> fetched, String slot, long slotStart, long slotDur) {
        long known = 0;
        for (int k = 0; k < fetched.size(); k++) {
            Node f = fetched.get(k);
            String id = f.attr("id");
            f.attrs.put("id", slot + "/" + (id != null ? id : String.valueOf(k)));
            if (slotStart >= 0) {
                if (k == 0) {
                    f.attrs.put("start", durationText(slotStart));
                } else {
                    f.attrs.remove("start");
                }
            }
            long d = parseDurationUs(f.attr("duration"));
            if (k < fetched.size() - 1) {
                known = d > 0 && known >= 0 ? known + d : -1;
            } else if (d <= 0 && slotDur > 0 && known >= 0 && slotDur > known) {
                f.attrs.put("duration", durationText(slotDur - known));
            }
        }
    }

    /** The end of the last of {@code periods} when its start and duration are known, else -1. */
    private static long endOf(List<Node> periods) {
        if (periods.isEmpty()) {
            return -1;
        }
        Node last = periods.get(periods.size() - 1);
        long s = parseDurationUs(last.attr("start"));
        long d = parseDurationUs(last.attr("duration"));
        return s >= 0 && d > 0 ? s + d : -1;
    }

    /** {@code us} as an xs:duration ("PT12.5S"). */
    static String durationText(long us) {
        return "PT" + (us / 1_000_000) + "." + String.format(Locale.ROOT, "%06d", us % 1_000_000) + "S";
    }

    /** Namespaces a fragment written to be spliced into an MPD may use without declaring them. */
    private static final String REMOTE_WRAPPER_OPEN = "<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\""
            + " xmlns:xlink=\"http://www.w3.org/1999/xlink\""
            + " xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\""
            + " xmlns:cenc=\"urn:mpeg:cenc:2013\""
            + " xmlns:mspr=\"urn:microsoft:playready\""
            + " xmlns:scte35=\"http://www.scte.org/schemas/35/2016\""
            + " xmlns:scte214=\"urn:scte:dash:scte214-extensions\""
            + " xmlns:dolby=\"http://www.dolby.com/ns/online/DASH\""
            + " xmlns:dvb=\"urn:dvb:dash-extensions:2014-1\">";

    /**
     * The Periods of a remote body: one or more Period elements (or a whole
     * MPD, whose Periods are taken). Empty = none. Not XML, a DOCTYPE, or
     * too large: {@link RemoteRefused}.
     */
    static List<Node> remotePeriods(byte[] body) throws IOException {
        if (body.length > MAX_REMOTE_BYTES) {
            throw new RemoteRefused("remote Period over " + MAX_REMOTE_BYTES + " bytes");
        }
        String decoded = decodeXml(body);
        if (decoded.toLowerCase(Locale.ROOT).contains("<!doctype")) {
            throw new RemoteRefused("remote Period with a DOCTYPE");
        }
        String text = stripXmlDeclaration(decoded).trim();
        if (text.isEmpty()) {
            return new ArrayList<>();
        }
        Node root;
        try {
            if (text.startsWith("<MPD") || text.matches("(?s)^<[A-Za-z0-9_.-]+:MPD[\\s>].*")) {
                root = tree(text.getBytes(StandardCharsets.UTF_8));
            } else {
                root = tree((REMOTE_WRAPPER_OPEN + text + "</MPD>").getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            throw new RemoteRefused("remote Period unreadable: " + e.getMessage());
        }
        if (root == null) {
            return new ArrayList<>();
        }
        List<Node> periods = root.children("Period");
        Node mpd = root.child("MPD");
        if (periods.isEmpty() && mpd != null) {
            // A whole MPD after a comment: wrapped, its Periods one level down.
            periods = mpd.children("Period");
        }
        return periods;
    }

    /** The body as text: a BOM, else the XML declaration's encoding, else UTF-8. */
    private static String decodeXml(byte[] b) {
        if (b.length >= 3 && (b[0] & 0xFF) == 0xEF && (b[1] & 0xFF) == 0xBB && (b[2] & 0xFF) == 0xBF) {
            return new String(b, 3, b.length - 3, StandardCharsets.UTF_8);
        }
        if (b.length >= 2 && (b[0] & 0xFF) == 0xFE && (b[1] & 0xFF) == 0xFF) {
            return new String(b, 2, b.length - 2, StandardCharsets.UTF_16BE);
        }
        if (b.length >= 2 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xFE) {
            return new String(b, 2, b.length - 2, StandardCharsets.UTF_16LE);
        }
        String head = new String(b, 0, Math.min(b.length, 200), StandardCharsets.ISO_8859_1);
        Matcher m = Pattern.compile("^\\s*<\\?xml[^>]*encoding\\s*=\\s*[\"']([A-Za-z0-9._-]+)[\"']").matcher(head);
        if (m.find()) {
            try {
                return new String(b, Charset.forName(m.group(1)));
            } catch (RuntimeException ignored) {
                // an encoding this runtime does not know: read as UTF-8
            }
        }
        return new String(b, StandardCharsets.UTF_8);
    }

    private static String stripXmlDeclaration(String text) {
        String t = text;
        int start = 0;
        while (start < t.length() && Character.isWhitespace(t.charAt(start))) {
            start++;
        }
        if (t.startsWith("<?xml", start)) {
            int end = t.indexOf("?>", start);
            if (end >= 0) {
                return t.substring(end + 2);
            }
        }
        return t;
    }

    // ------------------------------------------------------------- addressing

    /**
     * The segments of {@code r}: from its SegmentList, its SegmentTemplate or
     * its SegmentBase, the nearest level that has one winning, its attributes
     * inherited field by field from the levels above.
     */
    public static Addressing addressing(Representation r) throws IOException {
        return addressing(r, NOT_LIVE, -1);
    }

    /**
     * The systems a ContentProtection may name that are NOT a DRM: ClearKey,
     * and the W3C common system id (the pssh that goes with it). Every other
     * urn:uuid scheme is a DRM system (Widevine, PlayReady, FairPlay, Marlin,
     * WisePlay, Nagra, Primetime...).
     */
    static final String[] NOT_DRM_SYSTEMS = {
            "e2719d58-a985-b3c9-781a-b030af78d30e",
            "1077efec-c0b2-4d02-ace3-3c1e52e2fb4b",
    };

    /** A ContentProtection scheme that names a DRM system. */
    static boolean isDrmScheme(@Nullable String scheme) {
        if (scheme == null) {
            return false;
        }
        String s = scheme.trim().toLowerCase(Locale.ROOT);
        if (!s.startsWith("urn:uuid:")) {
            return false; // urn:mpeg:dash:mp4protection:2011 says only "encrypted"
        }
        String uuid = s.substring("urn:uuid:".length());
        for (String n : NOT_DRM_SYSTEMS) {
            if (n.equals(uuid)) {
                return false;
            }
        }
        return true;
    }

    /**
     * A ContentProtection of a DRM system directly under {@code node}; an
     * @ref names its scheme through the MPD's definitions. On the MPD itself
     * ({@code definitions}) an element with @refId is only a definition.
     */
    static boolean drmSystem(@Nullable Node node, Map<String, String> refs, boolean definitions) {
        if (node == null) {
            return false;
        }
        for (Node c : node.children("ContentProtection")) {
            if (definitions && c.attr("refId") != null) {
                continue;
            }
            String scheme = c.attr("schemeIdUri");
            if (scheme == null && c.attr("ref") != null) {
                scheme = refs.get(c.attr("ref"));
            }
            if (isDrmScheme(scheme)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The page gave its player ClearKey keys for {@code kids}: a track named
     * DRM-protected with no ClearKey license URL is opened by them when they
     * cover every KID it states, or when it states none (the init's tenc then
     * decides, and a KID with no key is "no key").
     */
    public DashManifest withPageKeys(Set<String> kids) {
        if (kids == null || kids.isEmpty()) {
            return this;
        }
        for (Period p : periods) {
            for (AdaptationSet set : p.sets) {
                for (Representation r : set.representations) {
                    // Only a track that says it is encrypted (a DRM system or a
                    // stated KID): a clear WebM file keeps the two-file merge.
                    boolean encrypted = r.protectedContent || !r.defaultKids.isEmpty();
                    if (encrypted && (r.defaultKids.isEmpty() || kids.containsAll(r.defaultKids))) {
                        r.pageKeyed = true;
                        r.protectedContent = false;
                    }
                }
            }
        }
        return this;
    }

    /** The ClearKey system id (DASH-IF, W3C EME). */
    static final String CLEARKEY_SCHEME = "urn:uuid:e2719d58-a985-b3c9-781a-b030af78d30e";

    /**
     * The ContentProtection elements in force at {@code levels} (nearest
     * first): each level's own, an @ref resolved through the MPD's
     * definitions, then the MPD's elements with no @refId.
     */
    private static List<Node> protections(Node[] levels, Map<String, List<Node>> defs) {
        List<Node> out = new ArrayList<>();
        for (Node level : levels) {
            for (Node c : level.children("ContentProtection")) {
                out.add(c);
                String ref = c.attr("ref");
                if (ref != null && defs.containsKey(ref)) {
                    out.addAll(defs.get(ref));
                }
            }
        }
        List<Node> mpd = defs.get("");
        if (mpd != null) {
            out.addAll(mpd);
        }
        return out;
    }

    /**
     * The license URL of the first ClearKey ContentProtection in force:
     * the text of its Laurl child (dashif CPS namespace, or the DASH-IF
     * clearKey one; either casing), resolved against {@code base}. A Laurl
     * in any other system's element is never read.
     */
    @Nullable
    static String clearKeyUrl(Node[] levels, Map<String, List<Node>> defs, String base) {
        for (Node c : protections(levels, defs)) {
            String scheme = c.attr("schemeIdUri");
            if (scheme == null || !CLEARKEY_SCHEME.equalsIgnoreCase(scheme.trim())) {
                continue;
            }
            for (Node l : c.children) {
                String name = l.name;
                int colon = name.indexOf(':');
                if (colon >= 0) {
                    name = name.substring(colon + 1);
                }
                if (!name.equalsIgnoreCase("Laurl")) {
                    continue;
                }
                String url = l.text.toString().trim();
                if (url.isEmpty()) {
                    continue;
                }
                if (url.regionMatches(true, 0, "data:", 0, 5)) {
                    return url;
                }
                String resolved = resolveUrl(base, url);
                if (resolved != null && (resolved.startsWith("https://") || resolved.startsWith("http://"))) {
                    return resolved;
                }
            }
        }
        return null;
    }

    /** Every cenc:default_KID in force, as 32 lowercase hex digits, once each. */
    static List<String> defaultKids(Node[] levels, Map<String, List<Node>> defs) {
        List<String> out = new ArrayList<>();
        for (Node c : protections(levels, defs)) {
            String kid = c.attr("default_KID");
            if (kid == null) {
                continue;
            }
            for (String one : kid.trim().split("\\s+")) {
                String hex = one.replace("-", "").toLowerCase(Locale.ROOT);
                if (hex.matches("[0-9a-f]{32}") && !out.contains(hex)) {
                    out.add(hex);
                }
            }
        }
        return out;
    }

    /**
     * The Representation's presentationTimeOffset in microseconds: where its
     * Period starts on its media's own clock (0 when none is stated).
     */
    public static long ptoUs(Representation r) {
        Node[] levels = {r.set.period.node, r.set.node, r.node};
        String kind = has(levels, "SegmentList") ? "SegmentList"
                : has(levels, "SegmentTemplate") ? "SegmentTemplate" : "SegmentBase";
        long timescale = parseLong(merged(levels, kind, null, "timescale"), 1);
        long pto = parseLong(merged(levels, kind, null, "presentationTimeOffset"), 0);
        return timescale > 0 && pto > 0 ? ticksToUs(pto, timescale) : 0;
    }

    /**
     * {@link #addressing(Representation)} of a live manifest at presentation
     * time {@code nowUs} (microseconds since availabilityStartTime, the
     * server's clock): a template with a {@code @duration} lists the segments
     * that have ended by then (less {@link #LIVE_MARGIN_US}, plus its
     * availabilityTimeOffset), an open-ended timeline repeats up to then, and
     * only the newest {@link #MAX_LIVE_WINDOW} are listed, within
     * {@code timeShiftUs} when it is known.
     */
    public static Addressing addressing(Representation r, long nowUs, long timeShiftUs) throws IOException {
        Addressing a = addressingOf(r, nowUs, timeShiftUs);
        return r.set.urlQuery != null ? withQuery(a, r.set.urlQuery) : a;
    }

    /**
     * Every URL of an addressing with {@code query} appended (Annex I URL
     * parameters: the manifest URL's query passed on to the segments).
     */
    private static Addressing withQuery(Addressing a, String query) {
        List<Seg> segs = new ArrayList<>(a.segments.size());
        for (Seg g : a.segments) {
            segs.add(new Seg(appendQuery(g.url, query), g.offset, g.length, g.startUs, g.durationUs, g.optional,
                    g.computed));
        }
        return new Addressing(a.initUrl != null ? appendQuery(a.initUrl, query) : null, a.initOffset, a.initLength,
                segs, a.fileUrl != null ? appendQuery(a.fileUrl, query) : null, a.indexOffset, a.indexLength);
    }

    static String appendQuery(String url, String query) {
        if (query.isEmpty()) {
            return url;
        }
        int hash = url.indexOf('#');
        String head = hash < 0 ? url : url.substring(0, hash);
        String tail = hash < 0 ? "" : url.substring(hash);
        return head + (head.indexOf('?') < 0 ? "?" : "&") + query + tail;
    }

    private static Addressing addressingOf(Representation r, long nowUs, long timeShiftUs) throws IOException {
        Node[] levels = {r.set.period.node, r.set.node, r.node};
        Period period = r.set.period;
        if (has(levels, "SegmentList")) {
            return live(segmentList(r, levels, period), nowUs);
        }
        if (has(levels, "SegmentTemplate")) {
            return live(segmentTemplate(r, levels, period, nowUs, timeShiftUs), nowUs);
        }
        // SegmentBase, or nothing at all: the representation's BaseURL is the file.
        String init = merged(levels, "SegmentBase", "Initialization", "range");
        String index = merged(levels, "SegmentBase", null, "indexRange");
        long[] ir = range(init);
        long[] xr = range(index);
        return new Addressing(ir != null ? r.baseUrl : null, ir != null ? ir[0] : 0, ir != null ? ir[1] : -1,
                Collections.emptyList(), r.baseUrl, xr != null ? xr[0] : -1, xr != null ? xr[1] : -1);
    }

    /** A live representation's newest {@link #MAX_LIVE_WINDOW} segments; a finished one as it is. */
    private static Addressing live(Addressing a, long nowUs) {
        if (nowUs == NOT_LIVE || a.segments.size() <= MAX_LIVE_WINDOW) {
            return a;
        }
        List<Seg> last = new ArrayList<>(a.segments.subList(a.segments.size() - MAX_LIVE_WINDOW, a.segments.size()));
        return new Addressing(a.initUrl, a.initOffset, a.initLength, last, a.fileUrl, a.indexOffset, a.indexLength);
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
        List<Long[]> timeline = timeline(levels, "SegmentList", timescale, period, NOT_LIVE);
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

    private static Addressing segmentTemplate(Representation r, Node[] levels, Period period, long nowUs,
                                              long timeShiftUs) throws IOException {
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
        List<Long[]> timeline = timeline(levels, "SegmentTemplate", timescale, period, nowUs);
        List<Seg> segs = new ArrayList<>();
        if (timeline == null && nowUs != NOT_LIVE) {
            if (duration <= 0) {
                throw new IOException("a SegmentTemplate with neither a duration nor a timeline");
            }
            // The segments that have ended by now, less a margin, plus the
            // template's availabilityTimeOffset (a low-latency server's head start).
            double ato = parseDouble(merged(levels, "SegmentTemplate", null, "availabilityTimeOffset"), 0);
            long atoUs = Double.isInfinite(ato) || ato < 0 ? 0
                    : Math.min(ticksToUs(duration, timescale), (long) (ato * 1_000_000));
            long sincePeriodUs = nowUs - period.startUs - LIVE_MARGIN_US + atoUs;
            long ended = sincePeriodUs <= 0 ? 0 : (long) Math.floor(sincePeriodUs * (double) timescale
                    / 1_000_000.0 / duration);
            if (period.durationUs >= 0) {
                long all = (long) Math.ceil(period.durationUs * (double) timescale / 1_000_000.0 / duration - 1e-9);
                ended = Math.min(ended, all);
            }
            long first = Math.max(0, ended - MAX_LIVE_WINDOW);
            if (timeShiftUs > 0) {
                long depth = (long) Math.ceil(timeShiftUs * (double) timescale / 1_000_000.0 / duration);
                first = Math.max(first, ended - depth);
            }
            for (long i = first; i < ended; i++) {
                long t = i * duration;
                long d = duration;
                if (period.durationUs >= 0) {
                    d = Math.min(duration, Math.max(1, usToTicks(period.durationUs, timescale) - t));
                }
                String url = resolveUrl(r.baseUrl, expand(media, r, startNumber + i, t + pto));
                segs.add(new Seg(url, 0, -1, ticksToUs(t, timescale), ticksToUs(d, timescale), false, true));
            }
        } else if (timeline != null) {
            for (int i = 0; i < timeline.size(); i++) {
                long t = timeline.get(i)[0];
                long d = timeline.get(i)[1];
                String url = resolveUrl(r.baseUrl, expand(media, r, startNumber + timeline.get(i)[2], t));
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
                        usToTicks(period.durationUs, timescale) - t));
                String url = resolveUrl(r.baseUrl, expand(media, r, startNumber + i, t + pto));
                // The last one is rounded up: it may not exist.
                segs.add(new Seg(url, 0, -1, ticksToUs(t, timescale), ticksToUs(d, timescale), i == n - 1 && n > 1));
            }
        }
        String initUrl = init != null ? resolveUrl(r.baseUrl, expand(init, r, startNumber, 0)) : null;
        return new Addressing(initUrl, 0, -1, segs, null, -1, -1);
    }

    /**
     * A SegmentTimeline as {start, duration, number from 0} in the template's timescale, or
     * null when there is none. {@code r="-1"} repeats to the next S or the
     * period's end.
     */
    @Nullable
    private static List<Long[]> timeline(Node[] levels, String kind, long timescale, Period period, long nowUs)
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
        Map<String, long[]> patterns = patterns(tl);
        List<Node> ss = tl.children("S");
        List<Long[]> out = new ArrayList<>();
        long t = 0;
        long index = 0;
        for (int i = 0; i < ss.size(); i++) {
            Node s = ss.get(i);
            if (s.attr("t") != null) {
                t = parseLong(s.attr("t"), t);
            }
            // A duration pattern (urn:mpeg:dash:pattern:2024): the S names a
            // Pattern by @p, and its k-th segment lasts the pattern's entry
            // (pE + k) mod its length, @d left out (sound whose frames do not
            // divide the video's segment duration).
            long[] pat = null;
            int pe = 0;
            long d;
            if (s.attr("p") != null) {
                pat = patterns.get(s.attr("p"));
                if (pat == null) {
                    throw new IOException("a timeline S naming an unknown Pattern " + s.attr("p"));
                }
                pe = (int) Math.floorMod(parseLong(s.attr("pE"), 0), (long) pat.length);
                d = pat[pe];
            } else {
                d = parseLong(s.attr("d"), 0);
                if (d <= 0) {
                    throw new IOException("a timeline S with no duration");
                }
            }
            Durations durs = new Durations(d, pat, pe);
            long repeat = parseLong(s.attr("r"), 0);
            if (repeat < 0) {
                long end;
                if (i + 1 < ss.size() && ss.get(i + 1).attr("t") != null) {
                    end = parseLong(ss.get(i + 1).attr("t"), t);
                } else if (nowUs != NOT_LIVE) {
                    // Live: repeated up to now, within the period.
                    long upTo = nowUs - period.startUs - LIVE_MARGIN_US;
                    if (period.durationUs > 0) {
                        upTo = Math.min(upTo, period.durationUs);
                    }
                    end = pto + usToTicks(Math.max(0, upTo), timescale);
                    long count = durs.countEndingBy(t, end);
                    if (count > MAX_LIVE_WINDOW) {
                        // Hours of repeats before the window: only the newest are read.
                        long skip = count - MAX_LIVE_WINDOW;
                        t = durs.skip(t, skip);
                        index += skip;
                        count -= skip;
                    }
                    for (long k = 0; k < count; k++) {
                        long dk = durs.next();
                        out.add(new Long[]{t, dk, index++});
                        t += dk;
                        if (out.size() > MAX_SEGMENTS) {
                            throw new IOException("more than " + MAX_SEGMENTS + " segments");
                        }
                    }
                    continue;
                } else if (period.durationUs > 0) {
                    end = pto + usToTicks(period.durationUs, timescale);
                } else {
                    throw new IOException("an open-ended timeline in a period of unknown length");
                }
                repeat = Math.max(0, durs.countStartingBefore(t, end) - 1);
            }
            for (long k = 0; k <= repeat; k++) {
                long dk = durs.next();
                out.add(new Long[]{t, dk, index++});
                t += dk;
                if (out.size() > MAX_SEGMENTS) {
                    throw new IOException("more than " + MAX_SEGMENTS + " segments");
                }
            }
        }
        return out;
    }

    /** The longest pattern read (expanded): a pattern is a few segments; this bounds a hostile one. */
    private static final int MAX_PATTERN = 10_000;

    /** A SegmentTimeline's Patterns, by @id: each P's @d repeated 1 + @r times. */
    private static Map<String, long[]> patterns(Node tl) throws IOException {
        Map<String, long[]> out = new HashMap<>();
        for (Node pn : tl.children("Pattern")) {
            String id = pn.attr("id");
            if (id == null) {
                continue;
            }
            List<Long> durs = new ArrayList<>();
            for (Node p : pn.children("P")) {
                long d = parseLong(p.attr("d"), 0);
                long r = parseLong(p.attr("r"), 0);
                if (d <= 0 || r < 0) {
                    throw new IOException("a Pattern entry with no duration");
                }
                for (long k = 0; k <= r; k++) {
                    if (durs.size() >= MAX_PATTERN) {
                        throw new IOException("a Pattern longer than " + MAX_PATTERN);
                    }
                    durs.add(d);
                }
            }
            if (durs.isEmpty()) {
                throw new IOException("an empty Pattern " + id);
            }
            long[] a = new long[durs.size()];
            for (int k = 0; k < a.length; k++) {
                a[k] = durs.get(k);
            }
            out.put(id, a);
        }
        return out;
    }

    /** The durations of one S: a constant, or a pattern walked from pE. */
    private static final class Durations {
        final long d;
        @Nullable final long[] pat;
        int at;
        final long cycle;

        Durations(long d, @Nullable long[] pat, int pe) {
            this.d = d;
            this.pat = pat;
            this.at = pe;
            long sum = 0;
            if (pat != null) {
                for (long v : pat) {
                    sum += v;
                }
            }
            this.cycle = pat != null ? sum : d;
        }

        long next() {
            if (pat == null) {
                return d;
            }
            long v = pat[at];
            at = (at + 1) % pat.length;
            return v;
        }

        /** How many segments from {@code t} have ended by {@code end}; does not move. */
        long countEndingBy(long t, long end) {
            return count(t, end, false);
        }

        /** How many segments from {@code t} start before {@code end}; does not move. */
        long countStartingBefore(long t, long end) {
            return count(t, end, true);
        }

        private long count(long t, long end, boolean starting) {
            if (end <= t) {
                return 0;
            }
            if (pat == null) {
                return starting ? (end - t + d - 1) / d : (end - t) / d;
            }
            long full = (end - t) / cycle;
            long n = full * pat.length;
            long at2 = at;
            long u = t + full * cycle;
            for (int k = 0; k < pat.length; k++) {
                long v = pat[(int) ((at2 + k) % pat.length)];
                if (starting ? u < end : u + v <= end) {
                    n++;
                    u += v;
                } else {
                    break;
                }
            }
            return n;
        }

        /** Moves past {@code n} segments from {@code t}: the new start time. */
        long skip(long t, long n) {
            if (pat == null) {
                return t + n * d;
            }
            long cycles = n / pat.length;
            t += cycles * cycle;
            for (long k = 0; k < n % pat.length; k++) {
                t += next();
            }
            return t;
        }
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
        // The codecs first: mp4a under video/mp4 is sound, stpp under
        // application/mp4 is text. Then the mime type.
        if (codecs != null) {
            // Muxed ("mp4a.40.2,avc1...") is video whatever the order.
            int kind = OTHER;
            for (String part : codecs.toLowerCase(Locale.ROOT).split(",")) {
                int k = codecKind(part.trim());
                if (k == VIDEO) {
                    return VIDEO;
                }
                if (kind == OTHER) {
                    kind = k;
                }
            }
            if (kind != OTHER) {
                return kind;
            }
        }
        if (mime != null) {
            String m = mime.toLowerCase(Locale.ROOT);
            if (m.startsWith("video/")) return VIDEO;
            if (m.startsWith("audio/")) return AUDIO;
            if (m.startsWith("text/") || m.contains("ttml") || m.contains("vtt")) return TEXT;
            if (m.startsWith("image/")) return OTHER;
        }
        return OTHER;
    }

    private static int codecKind(String c) {
        if (c.startsWith("stpp") || c.startsWith("wvtt")) {
            return TEXT;
        }
        if (c.startsWith("avc") || c.startsWith("hev") || c.startsWith("hvc") || c.startsWith("av01")
                || c.startsWith("vp09") || c.startsWith("vp9") || c.startsWith("vp8") || c.startsWith("dvh")
                || c.startsWith("dva") || c.startsWith("dav1") || c.startsWith("vvc") || c.startsWith("vvi")
                || c.startsWith("lvc1")) {
            return VIDEO;
        }
        if (c.startsWith("mp4a") || c.startsWith("opus") || c.startsWith("ac-3") || c.startsWith("ec-3")
                || c.startsWith("ac-4") || c.startsWith("flac") || c.startsWith("vorbis") || c.startsWith("alac")
                || c.startsWith("mha") || c.startsWith("mhm") || c.startsWith("dts")) {
            return AUDIO;
        }
        return OTHER;
    }

    /**
     * The query an Annex I urlparam property passes on, when it is the form
     * read here: UrlQueryInfo with useMPDUrlQuery and a queryTemplate of
     * "$querypart$" (the whole manifest query), plus its own queryString.
     * Null for any other form (a template of named parameters, xlink, an
     * ExtUrlQueryInfo), which leaves the set unknown.
     */
    @Nullable
    private static String mpdQuery(Node property, Period period) {
        if (property.children.size() != 1) {
            return null;
        }
        Node info = property.children.get(0);
        if (!"UrlQueryInfo".equals(info.name) || info.attr("http://www.w3.org/1999/xlink:href") != null
                || info.attr("href") != null) {
            return null;
        }
        String template = info.attr("queryTemplate");
        boolean useMpd = "true".equals(info.attr("useMPDUrlQuery"));
        String own = info.attr("queryString") != null ? info.attr("queryString") : "";
        if (template == null || !(template.equals("$querypart$") || template.isEmpty())) {
            return null;
        }
        String q = useMpd && template.equals("$querypart$") ? period.manifestQuery : "";
        if (!own.isEmpty()) {
            q = q.isEmpty() ? own : q + "&" + own;
        }
        return q;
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
            // SegmentTimeline duration patterns, read by timeline().
            case "urn:mpeg:dash:pattern:2024":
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

    /**
     * Microseconds as ticks of {@code timescale}, exactly and without
     * overflow: whole seconds and the rest apart (days since an epoch
     * availabilityStartTime at a 10 MHz timescale overflow a plain product).
     */
    static long usToTicks(long us, long timescale) {
        return us / 1_000_000 * timescale + (us % 1_000_000) * timescale / 1_000_000;
    }

    static long ticksToUs(long ticks, long timescale) {
        return timescale <= 0 ? 0 : Math.round(ticks * 1_000_000.0 / timescale);
    }

    private static String attr(Node n, String name, String fallback) {
        String v = n.attr(name);
        return v != null ? v : fallback;
    }

    static double parseDouble(@Nullable String s, double fallback) {
        if (s == null) {
            return fallback;
        }
        String v = s.trim();
        if (v.equals("INF")) {
            return Double.POSITIVE_INFINITY;
        }
        try {
            return Double.parseDouble(v);
        } catch (NumberFormatException e) {
            return fallback;
        }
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
