import com.solarized.firedown.hls.ClearKeys;
import com.solarized.firedown.hls.DashLoader;
import com.solarized.firedown.hls.DashManifest;
import com.solarized.firedown.hls.DashResolver;
import com.solarized.firedown.hls.HlsDownloader;
import com.solarized.firedown.hls.HlsUnsupportedException;
import com.solarized.firedown.hls.KeyframeClip;
import com.solarized.firedown.hls.MediaProbe;
import com.solarized.firedown.hls.PageClearKeys;
import com.solarized.firedown.hls.ProbeResult;
import com.solarized.firedown.hls.SampleAes;
import com.solarized.firedown.hls.TrackMerger;
import com.sun.net.httpserver.HttpExchange;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import okhttp3.Dns;
import okhttp3.OkHttpClient;

/**
 * ClearKey, DASH and HLS, on the Common Encryption fixtures (cn_cenc,
 * cn_cbcs: CENC_KID, CENC_KEY). A local license server answers the EME
 * request; every case is checked against the clear stream, and every refusal
 * for leaving no file and making no license request.
 */
final class ClearKeyHarness {

    /** License requests by path, the last body and headers. */
    static final Map<String, AtomicInteger> licenseHits = new HashMap<>();
    static volatile String lastBody = "";
    static volatile String lastCookie;
    static volatile String lastOrigin;

    private ClearKeyHarness() {
    }

    static String kidB64(byte[] kid) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(kid);
    }

    static int hitsOf(String path) {
        synchronized (licenseHits) {
            AtomicInteger n = licenseHits.get(path);
            return n == null ? 0 : n.get();
        }
    }

    /** The license server under /ck/: ok, other (a key for another KID), redirect, fail. */
    static boolean serve(HttpExchange ex, String path) throws IOException {
        if (!path.startsWith("/ck/")) {
            return false;
        }
        synchronized (licenseHits) {
            licenseHits.computeIfAbsent(path, k -> new AtomicInteger()).incrementAndGet();
        }
        lastBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        lastCookie = ex.getRequestHeaders().getFirst("Cookie");
        lastOrigin = ex.getRequestHeaders().getFirst("Origin");
        byte[] out;
        switch (path) {
            case "/ck/ok":
                if (!lastBody.contains(kidB64(HlsHarness.CENC_KID))) {
                    out = "{\"keys\":[]}".getBytes(StandardCharsets.UTF_8);
                    break;
                }
                out = ("{\"keys\":[{\"kty\":\"oct\",\"kid\":\"" + kidB64(HlsHarness.CENC_KID)
                        + "\",\"k\":\"" + kidB64(HlsHarness.CENC_KEY) + "\"}],\"type\":\"temporary\"}")
                        .getBytes(StandardCharsets.UTF_8);
                break;
            case "/ck/other":
                out = ("{\"keys\":[{\"kty\":\"oct\",\"kid\":\"" + kidB64(new byte[16])
                        + "\",\"k\":\"" + kidB64(HlsHarness.CENC_KEY) + "\"}]}").getBytes(StandardCharsets.UTF_8);
                break;
            case "/ck/redirect":
                ex.getResponseHeaders().add("Location", "/ck/ok");
                ex.sendResponseHeaders(302, -1);
                ex.close();
                return true;
            default:
                ex.sendResponseHeaders(500, -1);
                ex.close();
                return true;
        }
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(200, out.length);
        ex.getResponseBody().write(out);
        ex.close();
        return true;
    }

    static String uuid(byte[] kid) {
        String h = HexFormat.of().formatHex(kid);
        return h.substring(0, 8) + "-" + h.substring(8, 12) + "-" + h.substring(12, 16) + "-"
                + h.substring(16, 20) + "-" + h.substring(20);
    }

    /** The cn_<scheme> segments as a DASH SegmentList, with {@code protection} on the set. */
    static String mpd(String scheme, String protection, String initName) throws IOException {
        StringBuilder segs = new StringBuilder();
        double total = 0;
        for (String line : Files.readAllLines(HlsHarness.work.resolve("cn_" + scheme + "/index.m3u8"))) {
            if (line.startsWith("#EXTINF:")) {
                total += Double.parseDouble(line.substring(8, line.indexOf(',')));
            } else if (!line.startsWith("#") && !line.isBlank()) {
                segs.append("<SegmentURL media=\"").append(line.trim()).append("\"/>");
            }
        }
        return "<?xml version=\"1.0\"?><MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\""
                + " xmlns:cenc=\"urn:mpeg:cenc:2013\" xmlns:dashif=\"https://dashif.org/CPS\""
                + " type=\"static\" mediaPresentationDuration=\"PT" + total + "S\""
                + " profiles=\"urn:mpeg:dash:profile:isoff-live:2011\"><Period>"
                + "<AdaptationSet contentType=\"video\" mimeType=\"video/mp4\">" + protection
                + "<Representation id=\"v\" bandwidth=\"900000\" width=\"640\" height=\"360\""
                + " codecs=\"avc1.42c01e,mp4a.40.2\">"
                + "<SegmentList timescale=\"1000\" duration=\"2000\"><Initialization sourceURL=\"" + initName + "\"/>"
                + segs + "</SegmentList></Representation></AdaptationSet></Period></MPD>";
    }

    static String clearKeyElements(String laurl) {
        return "<ContentProtection schemeIdUri=\"urn:mpeg:dash:mp4protection:2011\" value=\"cenc\""
                + " cenc:default_KID=\"" + uuid(HlsHarness.CENC_KID) + "\"/>"
                + "<ContentProtection schemeIdUri=\"urn:uuid:e2719d58-a985-b3c9-781a-b030af78d30e\" value=\"ClearKey1.0\">"
                + (laurl != null ? "<dashif:Laurl licenseType=\"EME-1.0\">" + laurl + "</dashif:Laurl>" : "")
                + "</ContentProtection>";
    }

    static HlsDownloader downloader(Map<String, String> headers) {
        OkHttpClient c = new OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).callTimeout(60, TimeUnit.SECONDS).build();
        return new HlsDownloader(c, new HashMap<>(headers));
    }

    /** Downloads a manifest; "ok", "drm", "encrypted", "unsupported: ..." or "io: ...". */
    static String dash(String manifest, Path out, HlsDownloader d) throws Exception {
        Files.deleteIfExists(out);
        try {
            HlsDownloader.Document doc = d.fetchDocument(HlsHarness.base + manifest);
            DashManifest m = DashManifest.parse(doc.bytes, doc.url).withPageKeys(d.pageKids());
            DashResolver.Choice c = DashResolver.resolve(m, null, "en");
            DashLoader.Plan plan = new DashLoader(d).plan(m, c);
            if (plan.files()) {
                OkHttpClient client = new OkHttpClient();
                new TrackMerger(client, Map.of()).merge(plan.videoFile, plan.audioFile, out.toFile(), null);
            } else if (plan.video != null && plan.audio != null) {
                d.downloadPair(plan.video, plan.audio, out.toFile(), null);
            } else {
                d.download(plan.video != null ? plan.video : plan.audio, out.toFile(), null);
            }
            return "ok";
        } catch (HlsUnsupportedException e) {
            return outcome(e);
        } catch (IOException e) {
            return "io: " + e.getMessage();
        }
    }

    static String hls(String playlist, Path out, HlsDownloader d) throws Exception {
        Files.deleteIfExists(out);
        try {
            d.download(d.load(HlsHarness.base + playlist), out.toFile(), null);
            return "ok";
        } catch (HlsUnsupportedException e) {
            return outcome(e);
        } catch (IOException e) {
            return "io: " + e.getMessage();
        }
    }

    static String outcome(HlsUnsupportedException e) {
        if (e.kind == HlsUnsupportedException.Kind.DRM) {
            return "drm";
        }
        return e.encrypted ? "encrypted" : "unsupported: " + e.getMessage();
    }

    static String hash(Path f) throws Exception {
        return HlsHarness.exec("ffmpeg", "-v", "error", "-i", f.toString(), "-map", "0", "-c", "copy",
                "-f", "streamhash", "-hash", "md5", "-");
    }

    /** An init section with a Widevine pssh added to its moov. */
    static byte[] withWidevinePssh(byte[] init) {
        byte[] system = HexFormat.of().parseHex("edef8ba979d64acea3c827dcd51d21ed");
        ByteBuffer pssh = ByteBuffer.allocate(32);
        pssh.putInt(32).put("pssh".getBytes(StandardCharsets.ISO_8859_1)).putInt(0).put(system).putInt(0);
        int p = 0;
        while (p + 8 <= init.length) {
            int size = ByteBuffer.wrap(init, p, 4).getInt();
            String type = new String(init, p + 4, 4, StandardCharsets.ISO_8859_1);
            if (type.equals("moov")) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                out.write(init, 0, p);
                byte[] head = ByteBuffer.allocate(4).putInt(size + 32).array();
                out.writeBytes(head);
                out.write(init, p + 4, size - 4);
                out.writeBytes(pssh.array());
                out.write(init, p + size, init.length - p - size);
                return out.toByteArray();
            }
            p += size;
        }
        throw new IllegalStateException("no moov");
    }

    static void check(String m, boolean c) {
        HlsHarness.check(m, c);
    }

    static void run(String want) throws Exception {
        Path w = HlsHarness.work;
        String base = HlsHarness.base;
        int port = Integer.parseInt(base.replaceAll(".*:(\\d+)/$", "$1"));
        Map<String, String> headers = Map.of("User-Agent", "harness", "Cookie", "sess=1",
                "Referer", base + "page.html");

        // ---- DASH ----
        for (String scheme : new String[]{"cenc", "cbcs"}) {
            String dir = "cn_" + scheme + "/";
            Files.writeString(w.resolve(dir + "ck.mpd"), mpd(scheme, clearKeyElements(base + "ck/ok"), "init.mp4"));
            int before = hitsOf("/ck/ok");
            Path out = w.resolve("ck_dash_" + scheme + ".mp4");
            String r = dash(dir + "ck.mpd", out, downloader(headers));
            check("clearkey DASH " + scheme + ": downloaded (" + r + ")", r.equals("ok"));
            check("clearkey DASH " + scheme + ": every packet as in the clear stream",
                    r.equals("ok") && want.equals(hash(out)));
            check("clearkey DASH " + scheme + ": one license request for the download (" + (hitsOf("/ck/ok") - before) + ")",
                    hitsOf("/ck/ok") - before == 1);
            check("clearkey DASH " + scheme + ": the request names the KID (" + lastBody + ")",
                    lastBody.contains("\"kids\":[\"" + kidB64(HlsHarness.CENC_KID) + "\"]") && lastBody.contains("\"temporary\""));
            check("clearkey DASH " + scheme + ": the same origin gets the capture's cookie (" + lastCookie + ")",
                    "sess=1".equals(lastCookie));
        }
        String cenc = "cn_cenc/";

        // Another origin: no cookie, the page's origin as Origin.
        Files.writeString(w.resolve(cenc + "ck_off.mpd"), mpd("cenc", clearKeyElements("http://localhost:" + port + "/ck/ok"), "init.mp4"));
        Path off = w.resolve("ck_off.mp4");
        String r = dash(cenc + "ck_off.mpd", off, downloader(headers));
        check("clearkey DASH, license on another origin: downloaded (" + r + ")", r.equals("ok") && want.equals(hash(off)));
        check("clearkey DASH, license on another origin: no cookie (" + lastCookie + "), Origin " + lastOrigin,
                lastCookie == null && ("http://127.0.0.1:" + port).equals(lastOrigin));

        // A key for another KID: no file.
        Files.writeString(w.resolve(cenc + "ck_other.mpd"), mpd("cenc", clearKeyElements(base + "ck/other"), "init.mp4"));
        Path other = w.resolve("ck_other.mp4");
        r = dash(cenc + "ck_other.mpd", other, downloader(headers));
        check("clearkey DASH, a key only for another KID: encrypted, no file (" + r + ")", r.equals("encrypted") && !Files.exists(other));

        // No Laurl: no request anywhere, encrypted, no file.
        int all = hitsOf("/ck/ok") + hitsOf("/ck/other");
        Files.writeString(w.resolve(cenc + "ck_nourl.mpd"), mpd("cenc", clearKeyElements(null), "init.mp4"));
        Path nourl = w.resolve("ck_nourl.mp4");
        r = dash(cenc + "ck_nourl.mpd", nourl, downloader(headers));
        check("clearkey DASH, no license URL: encrypted, no file, no request (" + r + ")",
                r.equals("encrypted") && !Files.exists(nourl) && hitsOf("/ck/ok") + hitsOf("/ck/other") == all);

        // A DRM system beside ClearKey: the ClearKey key opens it; the DRM
        // system's own server is never asked.
        int okBefore = hitsOf("/ck/ok");
        String widevine = "<ContentProtection schemeIdUri=\"urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed\">"
                + "<dashif:Laurl>" + base + "ck/drm</dashif:Laurl></ContentProtection>";
        Files.writeString(w.resolve(cenc + "ck_wv.mpd"), mpd("cenc", clearKeyElements(base + "ck/ok") + widevine, "init.mp4"));
        Path wv = w.resolve("ck_wv.mp4");
        r = dash(cenc + "ck_wv.mpd", wv, downloader(headers));
        check("clearkey DASH, Widevine beside it: decrypted with ClearKey (" + r + "), the Widevine server never asked",
                r.equals("ok") && want.equals(hash(wv)) && hitsOf("/ck/ok") == okBefore + 1 && hitsOf("/ck/drm") == 0);
        okBefore = hitsOf("/ck/ok");

        // A Laurl inside the Widevine element only: never read.
        Files.writeString(w.resolve(cenc + "ck_wvonly.mpd"), mpd("cenc",
                "<ContentProtection schemeIdUri=\"urn:uuid:e2719d58-a985-b3c9-781a-b030af78d30e\"/>"
                        + "<ContentProtection schemeIdUri=\"urn:uuid:9a04f079-9840-4286-ab92-e65be0885f95\"><dashif:Laurl>"
                        + base + "ck/ok</dashif:Laurl></ContentProtection>", "init.mp4"));
        r = dash(cenc + "ck_wvonly.mpd", w.resolve("ck_wvonly.mp4"), downloader(headers));
        check("clearkey DASH, a Laurl only in a PlayReady element: DRM (" + r + "), never asked",
                r.equals("drm") && hitsOf("/ck/ok") == okBefore);

        // A Laurl in the mp4protection element: not ClearKey's, never read.
        Files.writeString(w.resolve(cenc + "ck_mp4prot.mpd"), mpd("cenc",
                "<ContentProtection schemeIdUri=\"urn:mpeg:dash:mp4protection:2011\" value=\"cenc\"><dashif:Laurl>"
                        + base + "ck/ok</dashif:Laurl></ContentProtection>", "init.mp4"));
        r = dash(cenc + "ck_mp4prot.mpd", w.resolve("ck_mp4prot.mp4"), downloader(headers));
        check("clearkey DASH, a Laurl in the mp4protection element: encrypted (" + r + "), never asked",
                r.equals("encrypted") && hitsOf("/ck/ok") == okBefore);

        // A Widevine pssh in the init beside ClearKey (multi-DRM packaging):
        // the manifest chose ClearKey, its key opens the track.
        Files.write(w.resolve(cenc + "init_wv.mp4"), withWidevinePssh(Files.readAllBytes(w.resolve(cenc + "init.mp4"))));
        Files.writeString(w.resolve(cenc + "ck_psshwv.mpd"), mpd("cenc", clearKeyElements(base + "ck/ok"), "init_wv.mp4"));
        Path psshwv = w.resolve("ck_psshwv.mp4");
        r = dash(cenc + "ck_psshwv.mpd", psshwv, downloader(headers));
        check("clearkey DASH, a Widevine pssh in the init beside ClearKey: decrypted (" + r + "), one request",
                r.equals("ok") && want.equals(hash(psshwv)) && hitsOf("/ck/ok") == okBefore + 1);
        okBefore = hitsOf("/ck/ok");
        // The same init with no key to be had: DRM, no file.
        Files.writeString(w.resolve(cenc + "ck_psshwv_nourl.mpd"), mpd("cenc", clearKeyElements(null), "init_wv.mp4"));
        Path psshNo = w.resolve("ck_psshwv_nourl.mp4");
        r = dash(cenc + "ck_psshwv_nourl.mpd", psshNo, downloader(headers));
        check("clearkey DASH, a Widevine pssh and no license URL: DRM (" + r + "), no file",
                r.equals("drm") && !Files.exists(psshNo));

        // The license URL as a data: JWK set: no request.
        String jwk = "{\"keys\":[{\"kty\":\"oct\",\"kid\":\"" + kidB64(HlsHarness.CENC_KID) + "\",\"k\":\""
                + kidB64(HlsHarness.CENC_KEY) + "\"}]}";
        String dataUri = "data:application/json;base64," + Base64.getEncoder().encodeToString(jwk.getBytes(StandardCharsets.UTF_8));
        Files.writeString(w.resolve(cenc + "ck_data.mpd"), mpd("cenc", clearKeyElements(dataUri), "init.mp4"));
        Path data = w.resolve("ck_data.mp4");
        r = dash(cenc + "ck_data.mpd", data, downloader(headers));
        check("clearkey DASH, data: JWK license URL: downloaded (" + r + "), no request",
                r.equals("ok") && want.equals(hash(data)) && hitsOf("/ck/ok") == okBefore);

        // A redirect from the license URL is no answer.
        Files.writeString(w.resolve(cenc + "ck_redirect.mpd"), mpd("cenc", clearKeyElements(base + "ck/redirect"), "init.mp4"));
        Path redir = w.resolve("ck_redirect.mp4");
        r = dash(cenc + "ck_redirect.mpd", redir, downloader(headers));
        check("clearkey DASH, a redirecting license URL: refused (" + r + "), the target not asked, no file",
                !r.equals("ok") && hitsOf("/ck/ok") == okBefore && !Files.exists(redir));

        // cens and cbc1, through ClearKey too.
        for (String scheme : new String[]{"cens", "cbc1"}) {
            Files.writeString(w.resolve("cn_" + scheme + "/ck.mpd"), mpd(scheme, clearKeyElements(base + "ck/ok"), "init.mp4"));
            Path o = w.resolve("ck_dash_" + scheme + ".mp4");
            r = dash("cn_" + scheme + "/ck.mpd", o, downloader(headers));
            check("clearkey DASH " + scheme + ": every packet as in the clear stream (" + r + ")",
                    r.equals("ok") && want.equals(hash(o)));
        }

        // One file (SegmentBase, one Period): through the segment reader, not the merge.
        ByteArrayOutputStream whole = new ByteArrayOutputStream();
        byte[] init = Files.readAllBytes(w.resolve(cenc + "init.mp4"));
        whole.writeBytes(init);
        for (String line : Files.readAllLines(w.resolve(cenc + "index.m3u8"))) {
            if (!line.startsWith("#") && !line.isBlank()) {
                whole.writeBytes(Files.readAllBytes(w.resolve(cenc + line.trim())));
            }
        }
        Files.write(w.resolve(cenc + "whole.mp4"), whole.toByteArray());
        String single = mpd("cenc", clearKeyElements(base + "ck/ok"), "init.mp4")
                .replaceAll("<SegmentList.*</SegmentList>", "<BaseURL>whole.mp4</BaseURL><SegmentBase>"
                        + "<Initialization range=\"0-" + (init.length - 1) + "\"/></SegmentBase>");
        Files.writeString(w.resolve(cenc + "ck_single.mpd"), single);
        Path singleOut = w.resolve("ck_single.mp4");
        r = dash(cenc + "ck_single.mpd", singleOut, downloader(headers));
        check("clearkey DASH, one SegmentBase file: downloaded (" + r + ")", r.equals("ok") && want.equals(hash(singleOut)));

        // A private address is refused for a license, unless the manifest is on one.
        Dns lan = host -> List.of(InetAddress.getByAddress(host, new byte[]{10, 0, 0, 7}));
        Dns pub = host -> List.of(InetAddress.getByAddress(host, new byte[]{93, (byte) 184, (byte) 216, 34}));
        check("clearkey: a LAN address is private", HlsDownloader.isPrivate(lan, "lic.example"));
        check("clearkey: a public address is not", !HlsDownloader.isPrivate(pub, "lic.example"));
        check("clearkey: localhost is private", HlsDownloader.isPrivate(pub, "localhost"));

        // Key rotation: a KID met only in a sample is asked for once.
        AtomicInteger asked = new AtomicInteger();
        byte[] rotated = HexFormat.of().parseHex("fedcba9876543210fedcba9876543210");
        SampleAes sa = new SampleAes(new HashMap<>(), kid -> {
            asked.incrementAndGet();
            return kid.equals(HexFormat.of().formatHex(rotated)) ? HlsHarness.CENC_KEY : null;
        });
        byte[] plain = "thirty-two bytes of sample text!".getBytes(StandardCharsets.US_ASCII);
        byte[] iv = new byte[16];
        iv[0] = 7;
        Cipher c = Cipher.getInstance("AES/CTR/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(HlsHarness.CENC_KEY, "AES"), new IvParameterSpec(iv));
        byte[] enc = c.doFinal(plain);
        for (int round = 0; round < 2; round++) {
            byte[] sample = new byte[1 + 8 + enc.length];
            sample[0] = 8;
            System.arraycopy(iv, 0, sample, 1, 8);
            System.arraycopy(enc, 0, sample, 9, enc.length);
            int at = sa.decryptCommon(sample, 0, sample.length, true, 0, 0, false, rotated);
            check("clearkey rotation: sample " + round + " decrypted",
                    at == 9 && new String(sample, 9, plain.length, StandardCharsets.US_ASCII).equals(new String(plain, StandardCharsets.US_ASCII)));
        }
        check("clearkey rotation: the new KID asked for once (" + asked.get() + ")", asked.get() == 1);
        boolean noKey = false;
        try {
            sa.decryptCommon(new byte[]{8, 0, 0, 0, 0, 0, 0, 0, 0, 1, 2}, 0, 11, true, 0, 0, false, new byte[16]);
        } catch (SampleAes.NoKeyException e) {
            noKey = true;
        }
        check("clearkey rotation: a KID with no key is no key", noKey);

        // JWK parsing: only the KIDs asked; padding and hex tolerated.
        Map<String, byte[]> keys = ClearKeys.parseJwkSet("{\"keys\":[{\"kty\":\"oct\",\"kid\":\""
                + Base64.getUrlEncoder().encodeToString(HlsHarness.CENC_KID) + "\",\"k\":\""
                + HexFormat.of().formatHex(HlsHarness.CENC_KEY) + "\"},{\"kty\":\"oct\",\"kid\":\""
                + kidB64(new byte[16]) + "\",\"k\":\"" + kidB64(HlsHarness.CENC_KEY) + "\"}]}",
                List.of(HexFormat.of().formatHex(HlsHarness.CENC_KID)));
        check("clearkey JWK: only the KID asked, padded base64url and hex read",
                keys.size() == 1 && Arrays.equals(keys.get(HexFormat.of().formatHex(HlsHarness.CENC_KID)), HlsHarness.CENC_KEY));

        // ---- Keys the page gave its player ----
        String kidHex = HexFormat.of().formatHex(HlsHarness.CENC_KID);
        String keyHex = HexFormat.of().formatHex(HlsHarness.CENC_KEY);
        String marker = "<ContentProtection schemeIdUri=\"urn:mpeg:dash:mp4protection:2011\" value=\"cenc\""
                + " cenc:default_KID=\"" + uuid(HlsHarness.CENC_KID) + "\"/>";
        String commonPssh = "<ContentProtection schemeIdUri=\"urn:uuid:1077efec-c0b2-4d02-ace3-3c1e52e2fb4b\"/>";
        int allHits = hitsOf("/ck/ok") + hitsOf("/ck/other") + hitsOf("/ck/drm");
        for (String scheme : new String[]{"cenc", "cbcs"}) {
            Files.writeString(w.resolve("cn_" + scheme + "/pk.mpd"), mpd(scheme, marker + commonPssh, "init.mp4"));
            HlsDownloader pd = downloader(headers);
            pd.setPageKeys(Map.of(kidHex, keyHex));
            Path o = w.resolve("pk_" + scheme + ".mp4");
            r = dash("cn_" + scheme + "/pk.mpd", o, pd);
            check("page keys, DASH " + scheme + " with no license URL: every packet as in the clear stream (" + r + ")",
                    r.equals("ok") && want.equals(hash(o)));
        }
        Files.writeString(w.resolve(cenc + "pk_wv.mpd"), mpd("cenc", marker + widevine, "init.mp4"));
        HlsDownloader pw = downloader(headers);
        pw.setPageKeys(Map.of(kidHex, keyHex));
        Path pkwv = w.resolve("pk_wv.mp4");
        r = dash(cenc + "pk_wv.mpd", pkwv, pw);
        check("page keys, DASH Widevine-only with the KID's key from the page: decrypted (" + r + ")",
                r.equals("ok") && want.equals(hash(pkwv)));
        HlsDownloader po = downloader(headers);
        po.setPageKeys(Map.of("00112233445566778899aabbccddeeff", keyHex));
        Path pkOther = w.resolve("pk_other.mp4");
        r = dash(cenc + "pk.mpd", pkOther, po);
        check("page keys for another KID: encrypted, no file (" + r + ")", r.equals("encrypted") && !Files.exists(pkOther));
        Path pkWvOther = w.resolve("pk_wv_other.mp4");
        r = dash(cenc + "pk_wv.mpd", pkWvOther, po);
        check("page keys for another KID, Widevine named: DRM (" + r + "), no file", r.equals("drm") && !Files.exists(pkWvOther));
        // Keys from the page and a license URL: the page's, no request.
        int okNow = hitsOf("/ck/ok");
        HlsDownloader pLaurl = downloader(headers);
        pLaurl.setPageKeys(Map.of(kidHex, keyHex));
        Path pkL = w.resolve("pk_laurl.mp4");
        r = dash(cenc + "ck.mpd", pkL, pLaurl);
        check("page keys beside a license URL: the page's, no request (" + r + ")",
                r.equals("ok") && want.equals(hash(pkL)) && hitsOf("/ck/ok") == okNow);
        // One SegmentBase file: through the segment reader.
        Files.writeString(w.resolve(cenc + "pk_single.mpd"), single.replace(clearKeyElements(base + "ck/ok"), marker));
        HlsDownloader ps = downloader(headers);
        ps.setPageKeys(Map.of(kidHex, keyHex));
        Path pkS = w.resolve("pk_single.mp4");
        r = dash(cenc + "pk_single.mpd", pkS, ps);
        check("page keys, one SegmentBase file: downloaded (" + r + ")", r.equals("ok") && want.equals(hash(pkS)));
        // HLS fMP4 whose playlist names no key.
        StringBuilder noKeyLine = new StringBuilder();
        for (String line : Files.readAllLines(w.resolve(cenc + "index.m3u8"))) {
            if (!line.startsWith("#EXT-X-KEY")) {
                noKeyLine.append(line).append('\n');
            }
        }
        Files.writeString(w.resolve(cenc + "pk.m3u8"), noKeyLine.toString());
        HlsDownloader ph = downloader(headers);
        ph.setPageKeys(Map.of(kidHex, keyHex));
        Path pkH = w.resolve("pk_hls.mp4");
        r = hls(cenc + "pk.m3u8", pkH, ph);
        check("page keys, HLS fMP4 with no key line: every packet as in the clear stream (" + r + ")",
                r.equals("ok") && want.equals(hash(pkH)));
        r = hls(cenc + "pk.m3u8", w.resolve("pk_hls_none.mp4"), downloader(headers));
        check("no page keys, HLS fMP4 with no key line: encrypted (" + r + ")", r.equals("encrypted"));
        check("page keys: no license request in any of them",
                hitsOf("/ck/ok") + hitsOf("/ck/other") + hitsOf("/ck/drm") == allHits);
        // A frame for the tile, from the same streams.
        Files.write(w.resolve("cn_cbcs/pk.m3u8"), Files.readAllLines(w.resolve("cn_cbcs/index.m3u8")).stream()
                .filter(l -> !l.startsWith("#EXT-X-KEY")).toList());
        for (String u : new String[] {"cn_cenc/pk.m3u8", "cn_cbcs/pk.m3u8", "cn_cenc/pk.mpd", "cn_cbcs/pk.mpd",
                "cn_cenc/pk_wv.mpd"}) {
            for (boolean has : new boolean[] {true, false}) {
                MediaProbe p = new MediaProbe(new okhttp3.OkHttpClient(), Map.of());
                p.setWantKeyframe(1 << 20);
                p.setFetchKeys(false);
                p.setPageKeys(has ? Map.of(kidHex, keyHex) : Map.of());
                ProbeResult pr;
                try {
                    pr = p.probeUrl(base + u);
                } catch (MediaProbe.DashException e) {
                    pr = null; // nothing in it is clear
                }
                boolean decodes = false;
                if (pr != null && pr.keyframe != null) {
                    Path clip = w.resolve("pk_frame.mp4");
                    KeyframeClip.write(pr.keyframe, clip.toFile(), w.toFile());
                    decodes = HlsHarness.frames(clip, "v") == 1 && HlsHarness.decodeErrors(clip).isEmpty();
                }
                check("page keys, a frame of " + u + (has ? ": it decodes" : ": none without them"), decodes == has);
            }
        }
        // The store: by tab, a copy at queue time, a sub-frame never over the top frame.
        PageClearKeys.put(901, true, Map.of(kidHex, keyHex));
        PageClearKeys.put(902, true, Map.of(kidHex, "ffffffffffffffffffffffffffffffff"));
        Map<String, String> copy = PageClearKeys.forTab(901);
        PageClearKeys.put(901, false, Map.of(kidHex, "00000000000000000000000000000000"));
        check("page keys store: each tab its own key for one KID",
                keyHex.equals(PageClearKeys.forTab(901).get(kidHex))
                        && "ffffffffffffffffffffffffffffffff".equals(PageClearKeys.forTab(902).get(kidHex)));
        check("page keys store: a sub-frame does not replace the top frame's key, a queued copy is its own",
                keyHex.equals(PageClearKeys.forTab(901).get(kidHex)) && keyHex.equals(copy.get(kidHex)));
        PageClearKeys.put(903, true, Map.of(kidHex, "0123"));
        check("page keys store: a key that is not 16 bytes is ignored", PageClearKeys.forTab(903).isEmpty());
        PageClearKeys.dropTab(901);
        check("page keys store: a removed tab's keys are gone, the copy stays",
                PageClearKeys.forTab(901).isEmpty() && keyHex.equals(copy.get(kidHex)));

        // ---- HLS ----
        List<String> lines = Files.readAllLines(w.resolve(cenc + "index.m3u8"));
        String idLine = "#EXT-X-KEY:METHOD=SAMPLE-AES-CTR,URI=\"key.bin\",KEYFORMAT=\"identity\"";
        Files.writeString(w.resolve(cenc + "key.jwk"), jwk);
        String b64 = Base64.getEncoder().encodeToString(HlsHarness.CENC_KEY);
        String ck = "#EXT-X-KEY:METHOD=SAMPLE-AES-CTR,URI=\"%s\",KEYFORMAT=\"org.w3.clearkey\",KEYFORMATVERSIONS=\"1\"";
        String wvLine = "#EXT-X-KEY:METHOD=SAMPLE-AES-CTR,URI=\"data:text/plain;base64,AAAA\","
                + "KEYFORMAT=\"urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed\",KEYFORMATVERSIONS=\"1\"";
        Map<String, String> variants = new LinkedHashMap<>();
        variants.put("raw key", String.format(ck, "key.bin"));
        variants.put("data: key", String.format(ck, "data:text/plain;base64," + b64));
        variants.put("JWK key", String.format(ck, "key.jwk"));
        variants.put("uuid keyformat", String.format(ck, "key.bin").replace("org.w3.clearkey",
                "urn:uuid:e2719d58-a985-b3c9-781a-b030af78d30e"));
        variants.put("identity data: key", idLine.replace("key.bin", "data:text/plain;base64," + b64));
        for (Map.Entry<String, String> v : variants.entrySet()) {
            String name = "ck_" + v.getKey().replaceAll("[^a-z]", "") + ".m3u8";
            StringBuilder pl = new StringBuilder();
            for (String line : lines) {
                pl.append(line.equals(idLine) ? v.getValue() : line).append('\n');
            }
            Files.writeString(w.resolve(cenc + name), pl.toString());
            Path o = w.resolve("hls_" + name + ".mp4");
            r = hls(cenc + name, o, downloader(headers));
            check("clearkey HLS, " + v.getKey() + ": every packet as in the clear stream (" + r + ")",
                    r.equals("ok") && want.equals(hash(o)));
        }
        String[][] drm = {
                {"ClearKey then Widevine", String.format(ck, "key.bin") + "\n" + wvLine},
                {"Widevine then ClearKey", wvLine + "\n" + String.format(ck, "key.bin")},
                {"identity then Widevine", idLine + "\n" + wvLine},
        };
        StringBuilder wvOnly = new StringBuilder();
        for (String line : lines) {
            wvOnly.append(line.equals(idLine) ? wvLine : line).append('\n');
        }
        Files.writeString(w.resolve(cenc + "ck_wvonly.m3u8"), wvOnly.toString());
        Path wvo = w.resolve("hls_ck_wvonly.mp4");
        r = hls(cenc + "ck_wvonly.m3u8", wvo, downloader(headers));
        check("clearkey HLS, Widevine alone: DRM (" + r + "), no file", r.equals("drm") && !Files.exists(wvo));
        for (String[] v : drm) {
            String name = "ck_drm_" + v[0].replaceAll("[^a-zA-Z]", "") + ".m3u8";
            StringBuilder pl = new StringBuilder();
            for (String line : lines) {
                pl.append(line.equals(idLine) ? v[1] : line).append('\n');
            }
            Files.writeString(w.resolve(cenc + name), pl.toString());
            Path o = w.resolve("hls_" + name + ".mp4");
            r = hls(cenc + name, o, downloader(headers));
            check("clearkey HLS, " + v[0] + ": the open key wins, every packet as in the clear stream (" + r + ")",
                    r.equals("ok") && want.equals(hash(o)));
        }
    }
}
