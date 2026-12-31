package com.solarized.firedown.hls;

import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * The AC-4 decoder specific information an MP4 sample entry carries
 * ({@code dac4}, ac4_dsi_v1, ETSI TS 103 190-2 V1.2.1 Annex E), built from an
 * AC-4 sync frame's table of contents (clause 6.2.1) the way Annex E's "On
 * encoding" rules say: every field the TOC holds is copied, every helper the
 * annex derives (presentation channel mode and mask, core mode, back and top
 * channel flags) is derived as its tables say. For AC-4 that arrives in MPEG-TS,
 * whose frames carry the TOC but no DSI; an fMP4 source keeps its own entry
 * ({@link SourceSampleEntry}).
 *
 * <p>What the TOC does not hold is written as unknown: the stream bit rate
 * (mode "not specified", rate 0, precision 0xFFFFFFFF), no per-presentation bit
 * rate, no alternative presentation name (it lives in the presentation
 * substream, not the TOC), a serialized language tag (spread over frames).
 *
 * <p>Refused (IllegalArgumentException): bitstream versions 0 and 1 (the
 * presentation info of TS 103 190-1) and presentation versions 0 and 2. CMAF
 * requires bitstream version 2 with presentation version 1, which is what this
 * builds. Checked against the dac4 of Media3's AC-4 level 4 test stream: equal
 * but the two fields no TOC holds (the bit rate mode; the trailing byte with
 * de_indicator, which is optional and left out).
 *
 * <p>Pure Java over bytes: the JDK harness runs the real class.
 */
public final class Ac4Dsi {

    private Ac4Dsi() {
    }

    /**
     * Where an AC-4 frame's raw_ac4_frame starts and how long it is, past its
     * sync header (0xAC40 or 0xAC41, the frame size, 0xFFFF then 24 bits for a
     * long one) and without the CRC of 0xAC41: an MP4 sample is the raw frame.
     * Media3's MP4 extractor hands a frame with such a header too (0xAC40 0xFFFF
     * and a 24-bit size). Returns {offset, length}; the input as it is when it
     * has no sync header.
     */
    public static int[] rawFrame(byte[] d, int offset, int length) {
        if (length >= 4 && (d[offset] & 0xFF) == 0xAC && ((d[offset + 1] & 0xFF) == 0x40
                || (d[offset + 1] & 0xFF) == 0x41)) {
            int size = ((d[offset + 2] & 0xFF) << 8) | (d[offset + 3] & 0xFF);
            int header = 4;
            if (size == 0xFFFF) {
                if (length < 7) {
                    return new int[]{offset, length};
                }
                size = ((d[offset + 4] & 0xFF) << 16) | ((d[offset + 5] & 0xFF) << 8) | (d[offset + 6] & 0xFF);
                header = 7;
            }
            if (header + size <= length) {
                return new int[]{offset + header, size};
            }
        }
        return new int[]{offset, length};
    }

    /** The dac4 box's body for this sync frame (or raw frame). */
    public static byte[] fromFrame(byte[] frame) {
        int[] raw = rawFrame(frame, 0, frame.length);
        Toc toc = Toc.parse(new Reader(frame, raw[0], raw[0] + raw[1]));
        return toc.dsi();
    }

    // ---- the TOC ------------------------------------------------------------------

    static final class Substream {
        boolean channelCoded;
        int chMode = -1;
        boolean b4Back;
        boolean centre = true;
        int topChannels;
        boolean hasFlags;
        int sfMultiplier; // dsi_sf_multiplier
        boolean bitrateInfo;
        int brateInd;
        boolean addChBase;
        // object coded
        boolean ajoc;
        boolean staticDmx;
        int nDmxMinus1;
        int nUmxMinus1;
        boolean bed;
        boolean dynamic;
        boolean isf;
        boolean ajocLfe;
    }

    static final class Group {
        boolean substreamsPresent;
        boolean hsfExt;
        boolean channelCoded;
        final List<Substream> substreams = new ArrayList<>();
        boolean contentType;
        int contentClassifier;
        @Nullable byte[] language;
    }

    static final class Presentation {
        boolean singleGroup;
        int config;
        int version;
        boolean addEmdf;
        int mdcompat;
        boolean hasId;
        int id;
        int frameRateMultiply; // dsi_frame_rate_multiply_info
        int frameRateFraction; // dsi_frame_rate_fractions_info
        int factor = 1;
        int emdfVersion;
        int keyId;
        boolean filter;
        boolean enable;
        boolean multiPid;
        final List<Integer> groups = new ArrayList<>();
        boolean preVirtualized;
        final List<int[]> addEmdfs = new ArrayList<>();
    }

    static final class Toc {
        int bitstreamVersion;
        int fsIndex;
        int frameRateIndex;
        boolean programId;
        int shortProgramId;
        @Nullable byte[] uuid;
        final List<Presentation> presentations = new ArrayList<>();
        final List<Group> groups = new ArrayList<>();

        static Toc parse(Reader r) {
            Toc t = new Toc();
            t.bitstreamVersion = r.read(2);
            if (t.bitstreamVersion == 3) {
                t.bitstreamVersion += r.variable(2);
            }
            if (t.bitstreamVersion < 2) {
                throw new IllegalArgumentException("AC-4 bitstream version " + t.bitstreamVersion);
            }
            r.read(10); // sequence_counter
            if (r.flag()) { // b_wait_frames
                if (r.read(3) > 0) {
                    r.read(2); // br_code
                }
            }
            t.fsIndex = r.read(1);
            t.frameRateIndex = r.read(4);
            r.read(1); // b_iframe_global
            int n;
            if (r.flag()) { // b_single_presentation
                n = 1;
            } else if (r.flag()) { // b_more_presentations
                n = r.variable(2) + 2;
            } else {
                n = 0;
            }
            if (r.flag()) { // b_payload_base
                int base = r.read(5) + 1;
                if (base == 0x20) {
                    r.variable(3);
                }
            }
            t.programId = r.flag();
            if (t.programId) {
                t.shortProgramId = r.read(16);
                if (r.flag()) {
                    t.uuid = r.bytes(16);
                }
            }
            int maxGroup = -1;
            for (int i = 0; i < n; i++) {
                Presentation p = t.presentation(r);
                t.presentations.add(p);
                for (int g : p.groups) {
                    maxGroup = Math.max(maxGroup, g);
                }
            }
            for (int j = 0; j <= maxGroup; j++) {
                t.groups.add(t.group(r, t.factorOfGroup(j)));
            }
            return t;
        }

        /** The frame rate factor of the first presentation that names the group. */
        int factorOfGroup(int g) {
            for (Presentation p : presentations) {
                if (p.groups.contains(g)) {
                    return p.factor;
                }
            }
            return 1;
        }

        Presentation presentation(Reader r) {
            Presentation p = new Presentation();
            p.singleGroup = r.flag();
            if (!p.singleGroup) {
                p.config = r.read(3);
                if (p.config == 7) {
                    p.config += r.variable(2);
                }
            }
            p.version = 0;
            while (r.flag()) {
                p.version++;
            }
            if (!p.singleGroup && p.config == 6) {
                p.addEmdf = true;
            } else {
                p.mdcompat = r.read(3);
                p.hasId = r.flag();
                if (p.hasId) {
                    p.id = r.variable(2);
                }
                frameRateMultiply(r, p);
                frameRateFractions(r, p);
                int[] emdf = emdfInfo(r);
                p.emdfVersion = emdf[0];
                p.keyId = emdf[1];
                p.filter = r.flag();
                if (p.filter) {
                    p.enable = r.flag();
                }
                if (p.singleGroup) {
                    p.groups.add(sgiSpecifier(r));
                } else {
                    p.multiPid = r.flag();
                    int specifiers;
                    switch (p.config) {
                        case 0:
                        case 1:
                        case 2:
                            specifiers = 2;
                            break;
                        case 3:
                        case 4:
                            specifiers = 3;
                            break;
                        case 5:
                            specifiers = r.read(2) + 2;
                            if (specifiers == 5) {
                                specifiers += r.variable(2);
                            }
                            break;
                        default:
                            specifiers = 0;
                            presentationConfigExtInfo(r);
                            break;
                    }
                    for (int i = 0; i < specifiers; i++) {
                        p.groups.add(sgiSpecifier(r));
                    }
                }
                p.preVirtualized = r.flag();
                p.addEmdf = r.flag();
                // ac4_presentation_substream_info
                r.read(1); // b_alternative: the name is in the substream, not the TOC
                r.read(1); // b_pres_ndot
                substreamIndex(r);
            }
            if (p.addEmdf) {
                int count = r.read(2);
                if (count == 0) {
                    count = r.variable(2) + 4;
                }
                for (int i = 0; i < count; i++) {
                    p.addEmdfs.add(emdfInfo(r));
                }
            }
            return p;
        }

        void frameRateMultiply(Reader r, Presentation p) {
            int fri = frameRateIndex;
            if (fri == 2 || fri == 3 || fri == 4) {
                if (r.flag()) {
                    boolean bit = r.flag();
                    p.factor = bit ? 4 : 2;
                    p.frameRateMultiply = bit ? 2 : 1;
                }
            } else if (fri == 0 || fri == 1 || fri == 7 || fri == 8 || fri == 9) {
                if (r.flag()) {
                    p.factor = 2;
                    p.frameRateMultiply = 1;
                }
            }
        }

        void frameRateFractions(Reader r, Presentation p) {
            int fri = frameRateIndex;
            if (fri >= 5 && fri <= 9) {
                if (p.factor == 1 && r.flag()) {
                    p.frameRateFraction = 1;
                }
            }
            if (fri >= 10 && fri <= 12) {
                if (r.flag()) {
                    p.frameRateFraction = r.flag() ? 2 : 1;
                }
            }
        }

        static int[] emdfInfo(Reader r) {
            int version = r.read(2);
            if (version == 3) {
                version += r.variable(2);
            }
            int key = r.read(3);
            if (key == 7) {
                key += r.variable(3);
            }
            if (r.flag()) { // b_emdf_payloads_substream_info
                substreamIndex(r);
            }
            // emdf_protection
            int primary = r.read(2);
            int secondary = r.read(2);
            r.skip(primary == 1 ? 8 : primary == 2 ? 32 : primary == 3 ? 128 : 0);
            r.skip(secondary == 1 ? 8 : secondary == 2 ? 32 : secondary == 3 ? 128 : 0);
            return new int[]{version, key};
        }

        static void presentationConfigExtInfo(Reader r) {
            int skip = r.read(5);
            if (r.flag()) {
                skip += r.variable(2) << 5;
            }
            r.skip(8 * skip);
        }

        static int sgiSpecifier(Reader r) {
            int index = r.read(3);
            if (index == 7) {
                index += r.variable(2);
            }
            return index;
        }

        static void substreamIndex(Reader r) {
            if (r.read(2) == 3) {
                r.variable(2);
            }
        }

        Group group(Reader r, int factor) {
            Group g = new Group();
            g.substreamsPresent = r.flag();
            g.hsfExt = r.flag();
            int n;
            if (r.flag()) { // b_single_substream
                n = 1;
            } else {
                n = r.read(2) + 2;
                if (n == 5) {
                    n += r.variable(2);
                }
            }
            g.channelCoded = r.flag();
            if (g.channelCoded) {
                for (int s = 0; s < n; s++) {
                    g.substreams.add(infoChan(r, g.substreamsPresent, factor));
                    if (g.hsfExt) {
                        hsfExt(r, g.substreamsPresent);
                    }
                }
            } else {
                if (r.flag()) { // b_oamd_substream
                    r.read(1); // b_oamd_ndot
                    if (g.substreamsPresent) {
                        substreamIndex(r);
                    }
                }
                for (int s = 0; s < n; s++) {
                    Substream sub = r.flag() ? infoAjoc(r, g.substreamsPresent, factor)
                            : infoObj(r, g.substreamsPresent, factor);
                    g.substreams.add(sub);
                    if (g.hsfExt) {
                        hsfExt(r, g.substreamsPresent);
                    }
                }
            }
            g.contentType = r.flag();
            if (g.contentType) {
                g.contentClassifier = r.read(3);
                if (r.flag()) { // b_language_indicator
                    if (r.flag()) { // b_serialized_language_tag: spread over frames
                        r.read(1);
                        r.read(16);
                    } else {
                        g.language = r.bytes(r.read(6));
                    }
                }
            }
            return g;
        }

        static void hsfExt(Reader r, boolean present) {
            if (present) {
                substreamIndex(r);
            }
        }

        Substream infoChan(Reader r, boolean present, int factor) {
            Substream s = new Substream();
            s.channelCoded = true;
            s.chMode = channelMode(r);
            if (s.chMode >= 11 && s.chMode <= 14) {
                s.hasFlags = true;
                s.b4Back = r.flag();
                s.centre = r.flag();
                s.topChannels = r.read(2);
            }
            tail(r, s, present, factor, s.chMode >= 7 && s.chMode <= 10);
            return s;
        }

        Substream infoAjoc(Reader r, boolean present, int factor) {
            Substream s = new Substream();
            s.ajoc = true;
            s.ajocLfe = r.flag();
            s.staticDmx = r.flag();
            if (!s.staticDmx) {
                s.nDmxMinus1 = r.read(4);
                bedDyn(r, s.nDmxMinus1 + 1, null);
            }
            if (r.flag()) { // b_oamd_common_data_present
                oamdCommonData(r);
            }
            int umxField = r.read(4);
            int umx = umxField + 1;
            if (umx == 16) {
                umx += r.variable(3);
            }
            // E.11.11: the field as read, not the count it extends to.
            s.nUmxMinus1 = umxField;
            bedDyn(r, umx, s);
            tail(r, s, present, factor, false);
            return s;
        }

        Substream infoObj(Reader r, boolean present, int factor) {
            Substream s = new Substream();
            r.read(3); // n_objects_code
            s.dynamic = r.flag();
            if (s.dynamic) {
                r.read(1); // b_lfe
            } else {
                s.bed = r.flag();
                if (s.bed) {
                    if (r.flag()) { // b_bed_start
                        if (r.flag()) {
                            r.read(3); // bed_chan_assign_code
                        } else if (r.flag()) {
                            r.read(17);
                        } else {
                            r.read(10);
                        }
                    }
                } else {
                    s.isf = r.flag();
                    if (s.isf) {
                        if (r.flag()) { // b_isf_start
                            r.read(3);
                        }
                    } else {
                        r.skip(8 * r.read(4)); // res_bytes, reserved_data
                    }
                }
            }
            tail(r, s, present, factor, false);
            return s;
        }

        /** The fields every substream info ends with. */
        void tail(Reader r, Substream s, boolean present, int factor, boolean addChBase) {
            if (fsIndex == 1) {
                if (r.flag()) { // b_sf_multiplier
                    s.sfMultiplier = r.flag() ? 2 : 1;
                }
            }
            s.bitrateInfo = r.flag();
            if (s.bitrateInfo) {
                s.brateInd = bitrateIndicator(r);
            }
            if (addChBase) {
                s.addChBase = r.flag();
            }
            for (int i = 0; i < factor; i++) {
                r.read(1); // b_audio_ndot
            }
            if (present) {
                substreamIndex(r);
            }
        }

        /**
         * bed_dyn_obj_assignment: for the upmix (s non-null), which kinds of
         * objects it holds (Annex E.11.12): only dynamic, ISF, or a bed, with
         * dynamic objects beside when there are more signals than assigned.
         */
        static void bedDyn(Reader r, int signals, @Nullable Substream s) {
            boolean dynOnly = r.flag();
            int assigned = 0;
            boolean isf = false;
            boolean bed = false;
            if (!dynOnly) {
                isf = r.flag();
                if (isf) {
                    assigned = ISF_OBJECTS[r.read(3)];
                } else {
                    bed = true;
                    if (r.flag()) { // b_ch_assign_code
                        assigned = BED_CODE_CHANNELS[r.read(3)];
                    } else if (r.flag()) { // b_chan_assign_mask
                        if (r.flag()) { // b_nonstd_bed_channel_assignment
                            assigned = Integer.bitCount(r.read(17));
                        } else {
                            int mask = r.read(10);
                            for (int i = 0; i < 10; i++) {
                                if ((mask & (1 << (9 - i))) != 0) {
                                    assigned += STD_MASK_CHANNELS[i];
                                }
                            }
                        }
                    } else {
                        int bedSignals = 1;
                        if (signals > 1) {
                            int bits = 32 - Integer.numberOfLeadingZeros(signals - 1);
                            bedSignals = r.read(bits) + 1;
                        }
                        r.skip(4 * bedSignals);
                        assigned = bedSignals;
                    }
                }
            }
            if (s != null) {
                s.dynamic = dynOnly || signals > assigned;
                s.isf = isf;
                s.bed = bed;
            }
        }

        static void oamdCommonData(Reader r) {
            if (!r.flag()) { // b_default_screen_size_ratio
                r.read(5);
            }
            r.read(1); // b_bed_object_chan_distribute
            if (r.flag()) { // b_additional_data
                int bytes = r.read(1) + 1;
                if (bytes == 2) {
                    bytes += r.variable(2);
                }
                r.skip(8 * bytes);
            }
        }

        /** channel_mode (Table 78), as ch_mode. */
        static int channelMode(Reader r) {
            if (!r.flag()) {
                return 0;
            }
            if (!r.flag()) {
                return 1;
            }
            int two = r.read(2);
            if (two != 3) {
                return 2 + two; // 1100, 1101, 1110
            }
            int three = r.read(3); // 1111xxx
            if (three < 6) {
                return 5 + three;
            }
            if (three == 6) { // 1111110x
                return 11 + r.read(1);
            }
            // 1111111xx
            int last = r.read(2);
            if (last < 3) {
                return 13 + last;
            }
            return 16 + r.variable(2);
        }

        /** bitrate_indicator (TS 103 190-1 Table 90), as brate_ind. */
        static int bitrateIndicator(Reader r) {
            int v = r.read(3);
            if ((v & 1) == 0) {
                return v >> 1;
            }
            v = (v << 2) | r.read(2);
            switch (v) {
                case 0b00100:
                    return 4;
                case 0b00101:
                    return 5;
                case 0b00110:
                    return 6;
                case 0b00111:
                    return 7;
                case 0b01100:
                    return 8;
                case 0b01101:
                    return 9;
                case 0b01110:
                    return 10;
                case 0b01111:
                    return 11;
                default:
                    // 1X1XX: unlimited, 12..19 in code order.
                    return 12 + (((v >> 3) & 1) << 2 | (v & 3));
            }
        }

        // ---- the DSI --------------------------------------------------------------

        byte[] dsi() {
            Writer w = new Writer();
            w.write(1, 3); // ac4_dsi_version
            w.write(bitstreamVersion, 7);
            w.write(fsIndex, 1);
            w.write(frameRateIndex, 4);
            w.write(presentations.size(), 9);
            w.write(programId ? 1 : 0, 1);
            if (programId) {
                w.write(shortProgramId, 16);
                w.write(uuid != null ? 1 : 0, 1);
                if (uuid != null) {
                    w.bytes(uuid);
                }
            }
            bitrateDsi(w);
            w.align();
            for (Presentation p : presentations) {
                if (p.version == 0 || p.version == 2) {
                    // Version 0 would need ac4_presentation_v0_dsi (TS 103 190-1).
                    // Version 2 (Immersive Stereo) is Dolby's: its DSI says what no
                    // published text derives from the TOC (Media3's test stream: a
                    // 7.0 substream described as pre-virtualized stereo, listed
                    // twice). Refused rather than guessed.
                    throw new IllegalArgumentException("AC-4 presentation version " + p.version);
                }
                // A version above 2 is skipped by readers: no body.
                entry(w, p.version, p.version == 1 ? presentationDsi(p) : new byte[0]);
            }
            return w.toByteArray();
        }

        static void entry(Writer w, int version, byte[] body) {
            w.write(version, 8);
            if (body.length >= 255) {
                w.write(255, 8);
                w.write(body.length - 255, 16);
            } else {
                w.write(body.length, 8);
            }
            w.bytes(body);
        }

        static void bitrateDsi(Writer w) {
            w.write(0, 2); // bit_rate_mode: not specified
            w.write(0, 32); // bit_rate: unknown
            w.write(0xFFFFFFFFL, 32); // bit_rate_precision: unknown
        }

        byte[] presentationDsi(Presentation p) {
            Writer w = new Writer();
            int config = p.singleGroup ? 0x1F : p.config;
            if (config == 0x06) {
                return presentationDsiEmdfOnly(p);
            }
            w.write(config, 5);
            {
                w.write(p.mdcompat, 3);
                boolean extended = p.hasId && p.id > 31;
                w.write(p.hasId ? 1 : 0, 1);
                if (p.hasId) {
                    w.write(extended ? 0 : p.id, 5);
                }
                w.write(p.frameRateMultiply, 2);
                w.write(p.frameRateFraction, 2);
                w.write(p.emdfVersion, 5);
                w.write(p.keyId, 10);
                List<Substream> subs = audioSubstreams(p);
                int presMode = presentationChannelMode(subs);
                w.write(presMode >= 0 ? 1 : 0, 1); // b_presentation_channel_coded
                if (presMode >= 0) {
                    w.write(presMode, 5);
                    if (presMode >= 11 && presMode <= 14) {
                        boolean back = false;
                        int top = 0;
                        for (Substream s : subs) {
                            if (s.hasFlags) {
                                back |= s.b4Back;
                                top = Math.max(top, s.topChannels == 3 ? 2 : s.topChannels > 0 ? 1 : 0);
                            }
                        }
                        w.write(back ? 1 : 0, 1);
                        w.write(top, 2);
                    }
                    int mask = 0;
                    for (Substream s : subs) {
                        if (s.channelCoded) {
                            mask |= channelMask(s);
                        }
                    }
                    w.write(mask, 24);
                }
                int core = presentationCoreMode(subs, presMode);
                w.write(core >= 0 ? 1 : 0, 1); // b_presentation_core_differs
                if (core >= 0) {
                    w.write(1, 1); // b_presentation_core_channel_coded
                    w.write(core - 3, 2); // Table E.7
                }
                w.write(p.filter ? 1 : 0, 1);
                if (p.filter) {
                    w.write(p.enable ? 1 : 0, 1);
                    w.write(0, 8); // n_filter_bytes
                }
                if (config == 0x1F) {
                    groupDsi(w, p.groups.get(0));
                } else {
                    w.write(p.multiPid ? 1 : 0, 1);
                    if (config <= 4) {
                        for (int g : p.groups) {
                            groupDsi(w, g);
                        }
                    } else if (config == 5) {
                        w.write(p.groups.size() - 2, 3);
                        for (int g : p.groups) {
                            groupDsi(w, g);
                        }
                    } else {
                        w.write(0, 7); // n_skip_bytes
                    }
                }
                w.write(p.preVirtualized ? 1 : 0, 1);
                w.write(p.addEmdf ? 1 : 0, 1);
                if (p.addEmdf) {
                    emdfs(w, p);
                }
                w.write(0, 1); // b_presentation_bitrate_info
                w.write(0, 1); // b_alternative
                w.align();
                if (extended || p.config == 1 || p.config == 4) {
                    // de_indicator (Main + DE), the extended id when it needs one.
                    w.write(!p.singleGroup && (p.config == 1 || p.config == 4) ? 1 : 0, 1);
                    w.write(0, 5);
                    w.write(extended ? 1 : 0, 1);
                    if (extended) {
                        w.write(p.id, 9);
                    } else {
                        w.write(0, 1);
                    }
                }
                return w.toByteArray();
            }
        }

        /** Config 6: only the EMDF list follows the config. */
        byte[] presentationDsiEmdfOnly(Presentation p) {
            Writer w = new Writer();
            w.write(0x06, 5);
            emdfs(w, p);
            w.write(0, 1); // b_presentation_bitrate_info
            w.write(0, 1); // b_alternative
            w.align();
            return w.toByteArray();
        }

        static void emdfs(Writer w, Presentation p) {
            w.write(p.addEmdfs.size(), 7);
            for (int[] e : p.addEmdfs) {
                w.write(e[0], 5);
                w.write(e[1], 10);
            }
        }

        void groupDsi(Writer w, int index) {
            Group g = groups.get(index);
            w.write(g.substreamsPresent ? 1 : 0, 1);
            w.write(g.hsfExt ? 1 : 0, 1);
            w.write(g.channelCoded ? 1 : 0, 1);
            w.write(g.substreams.size(), 8);
            for (Substream s : g.substreams) {
                w.write(s.sfMultiplier, 2);
                w.write(s.bitrateInfo ? 1 : 0, 1);
                if (s.bitrateInfo) {
                    w.write(s.brateInd, 5);
                }
                if (g.channelCoded) {
                    w.write(channelMask(s), 24);
                } else {
                    w.write(s.ajoc ? 1 : 0, 1);
                    if (s.ajoc) {
                        w.write(s.staticDmx ? 1 : 0, 1);
                        if (!s.staticDmx) {
                            w.write(s.nDmxMinus1, 4);
                        }
                        w.write(s.nUmxMinus1, 6);
                    }
                    w.write(s.bed ? 1 : 0, 1);
                    w.write(s.dynamic ? 1 : 0, 1);
                    w.write(s.isf ? 1 : 0, 1);
                    w.write(0, 1); // reserved
                }
            }
            w.write(g.contentType ? 1 : 0, 1);
            if (g.contentType) {
                w.write(g.contentClassifier, 3);
                w.write(g.language != null ? 1 : 0, 1);
                if (g.language != null) {
                    w.write(g.language.length, 6);
                    w.bytes(g.language);
                }
            }
        }

        /** The audio substreams of a presentation's substream groups. */
        List<Substream> audioSubstreams(Presentation p) {
            List<Substream> out = new ArrayList<>();
            for (int g : p.groups) {
                if (g < groups.size()) {
                    out.addAll(groups.get(g).substreams);
                }
            }
            return out;
        }

        // ---- channel modes (Table 78, Table A.27) ----------------------------------

        // Speakers of Table A.27 as bits.
        static final int L = 1;
        static final int R = 1 << 1;
        static final int C = 1 << 2;
        static final int LS = 1 << 3;
        static final int RS = 1 << 4;
        static final int LB = 1 << 5;
        static final int RB = 1 << 6;
        static final int TFL = 1 << 7;
        static final int TFR = 1 << 8;
        static final int TBL = 1 << 9;
        static final int TBR = 1 << 10;
        static final int LFE = 1 << 11;
        static final int TL = 1 << 12;
        static final int TR = 1 << 13;
        static final int TSL = 1 << 14;
        static final int TSR = 1 << 15;
        static final int TFC = 1 << 16;
        static final int TBC = 1 << 17;
        static final int TC = 1 << 18;
        static final int LFE2 = 1 << 19;
        static final int BFL = 1 << 20;
        static final int BFR = 1 << 21;
        static final int BFC = 1 << 22;
        static final int CB = 1 << 23;
        static final int LSCR = 1 << 24;
        static final int RSCR = 1 << 25;
        static final int LW = 1 << 26;
        static final int RW = 1 << 27;
        static final int VHL = 1 << 28;
        static final int VHR = 1 << 29;

        static final int[] MODE_SPEAKERS = {
                C,
                L | R,
                L | R | C,
                L | R | C | LS | RS,
                L | R | C | LS | RS | LFE,
                L | R | C | LS | RS | LB | RB,
                L | R | C | LS | RS | LB | RB | LFE,
                L | R | C | LW | RW | LS | RS,
                L | R | C | LW | RW | LS | RS | LFE,
                L | R | C | LS | RS | VHL | VHR,
                L | R | C | LS | RS | VHL | VHR | LFE,
                L | R | C | LS | RS | LB | RB | TFL | TFR | TBL | TBR,
                L | R | C | LS | RS | LB | RB | TFL | TFR | TBL | TBR | LFE,
                L | R | C | LSCR | RSCR | LS | RS | LB | RB | TFL | TFR | TBL | TBR,
                L | R | C | LSCR | RSCR | LS | RS | LB | RB | TFL | TFR | TBL | TBR | LFE,
                L | R | C | LS | RS | LB | RB | TFL | TFR | TBL | TBR | LFE | TSL | TSR | TFC | TBC
                        | TC | LFE2 | BFL | BFR | BFC | CB | LW | RW,
        };

        // Core modes 3..6 (Table 92): 5.0, 5.1, 5.0.2, 5.1.2.
        static final int[] CORE_SPEAKERS = {0, 0, 0,
                L | R | C | LS | RS,
                L | R | C | LS | RS | LFE,
                L | R | C | LS | RS | TL | TR,
                L | R | C | LS | RS | TL | TR | LFE};

        /** Table A.27 column 12: speaker groups (bit n = group n) for a speaker set. */
        static int groups(int speakers) {
            int m = 0;
            if ((speakers & (L | R)) != 0) m |= 1;
            if ((speakers & C) != 0) m |= 1 << 1;
            if ((speakers & (LS | RS)) != 0) m |= 1 << 2;
            if ((speakers & (LB | RB)) != 0) m |= 1 << 3;
            if ((speakers & (TFL | TFR)) != 0) m |= 1 << 4;
            if ((speakers & (TBL | TBR)) != 0) m |= 1 << 5;
            if ((speakers & LFE) != 0) m |= 1 << 6;
            if ((speakers & (TL | TR)) != 0) m |= 1 << 7;
            if ((speakers & (TSL | TSR)) != 0) m |= 1 << 8;
            if ((speakers & TFC) != 0) m |= 1 << 9;
            if ((speakers & TBC) != 0) m |= 1 << 10;
            if ((speakers & TC) != 0) m |= 1 << 11;
            if ((speakers & LFE2) != 0) m |= 1 << 12;
            if ((speakers & (BFL | BFR)) != 0) m |= 1 << 13;
            if ((speakers & BFC) != 0) m |= 1 << 14;
            if ((speakers & CB) != 0) m |= 1 << 15;
            if ((speakers & (LSCR | RSCR)) != 0) m |= 1 << 16;
            if ((speakers & (LW | RW)) != 0) m |= 1 << 17;
            if ((speakers & (VHL | VHR)) != 0) m |= 1 << 18;
            return m;
        }

        /**
         * The channel groups of a channel-coded substream's original content
         * (E.10.14, E.11.7): its mode's speakers, the centre, back pair and top
         * pairs of modes 11..14 as its flags say (Table 80, 81).
         */
        static int channelMask(Substream s) {
            if (s.chMode < 0 || s.chMode >= MODE_SPEAKERS.length) {
                return 0;
            }
            int speakers = MODE_SPEAKERS[s.chMode];
            if (s.hasFlags) {
                if (!s.centre) {
                    speakers &= ~C;
                }
                if (!s.b4Back) {
                    speakers &= ~(LB | RB);
                }
                speakers &= ~(TFL | TFR | TBL | TBR);
                if (s.topChannels == 1 || s.topChannels == 2) {
                    speakers |= TL | TR;
                } else if (s.topChannels == 3) {
                    speakers |= TFL | TFR | TBL | TBR;
                }
            }
            return groups(speakers);
        }

        /** Table 91: the superset of the channel-coded modes, -1 with any object substream. */
        static int presentationChannelMode(List<Substream> subs) {
            int mode = -1;
            for (Substream s : subs) {
                if (!s.channelCoded) {
                    return -1;
                }
                mode = superset(mode, s.chMode, MODE_SPEAKERS);
            }
            return mode;
        }

        /** Tables 92 and 93: the core mode, -1 when none or when it is the presentation's mode. */
        static int presentationCoreMode(List<Substream> subs, int presMode) {
            int core = -1;
            for (Substream s : subs) {
                int c;
                if (s.channelCoded) {
                    c = s.chMode == 11 || s.chMode == 13 ? 5 : s.chMode == 12 || s.chMode == 14 ? 6 : -1;
                } else if (s.ajoc && s.staticDmx) {
                    c = s.ajocLfe ? 4 : 3;
                } else {
                    return -1;
                }
                core = superset(core, c, CORE_SPEAKERS);
            }
            return core == presMode ? -1 : core;
        }

        /** The lowest mode holding both modes' speakers; superset(0, 1) is 1 (6.3.3.1.27). */
        static int superset(int a, int b, int[] speakers) {
            if (a < 0) {
                return b;
            }
            if (b < 0) {
                return a;
            }
            if ((a == 0 && b == 1) || (a == 1 && b == 0)) {
                return 1;
            }
            int need = speakers[a] | speakers[b];
            for (int m = 0; m < speakers.length; m++) {
                if (speakers[m] != 0 && (speakers[m] & need) == need) {
                    return m;
                }
            }
            return Math.max(a, b);
        }

        static final int[] ISF_OBJECTS = {4, 8, 10, 14, 15, 30, 0, 0};
        static final int[] BED_CODE_CHANNELS = {2, 3, 6, 8, 10, 8, 10, 12};
        static final int[] STD_MASK_CHANNELS = {2, 1, 1, 2, 2, 2, 2, 2, 2, 1};
    }

    // ---- bits --------------------------------------------------------------------

    static final class Reader {
        private final byte[] d;
        private int bit;
        private final int end;

        Reader(byte[] d, int from, int to) {
            this.d = d;
            this.bit = from * 8;
            this.end = to * 8;
        }

        int read(int n) {
            if (bit + n > end) {
                throw new IllegalArgumentException("AC-4 TOC past the frame");
            }
            int v = 0;
            for (int i = 0; i < n; i++) {
                v = (v << 1) | ((d[bit >> 3] >> (7 - (bit & 7))) & 1);
                bit++;
            }
            return v;
        }

        boolean flag() {
            return read(1) != 0;
        }

        void skip(int n) {
            if (bit + n > end) {
                throw new IllegalArgumentException("AC-4 TOC past the frame");
            }
            bit += n;
        }

        /** variable_bits (TS 103 190-1 4.2.2). */
        int variable(int n) {
            int value = 0;
            for (int guard = 0; guard < 16; guard++) {
                value += read(n);
                if (!flag()) {
                    return value;
                }
                value <<= n;
                value += 1 << n;
            }
            throw new IllegalArgumentException("AC-4 variable_bits too long");
        }

        byte[] bytes(int n) {
            byte[] b = new byte[n];
            for (int i = 0; i < n; i++) {
                b[i] = (byte) read(8);
            }
            return b;
        }
    }

    static final class Writer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private int cur;
        private int used;

        void write(long value, int n) {
            for (int i = n - 1; i >= 0; i--) {
                cur = (cur << 1) | (int) ((value >> i) & 1);
                used++;
                if (used == 8) {
                    out.write(cur);
                    cur = 0;
                    used = 0;
                }
            }
        }

        void bytes(byte[] b) {
            for (byte x : b) {
                write(x & 0xFF, 8);
            }
        }

        void align() {
            if (used > 0) {
                write(0, 8 - used);
            }
        }

        byte[] toByteArray() {
            align();
            return out.toByteArray();
        }
    }
}
