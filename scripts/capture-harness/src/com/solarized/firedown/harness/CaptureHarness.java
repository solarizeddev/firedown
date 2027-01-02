package com.solarized.firedown.harness;

import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.capture.*;
import com.solarized.firedown.data.capture.CaptureSections.BatchSummary;
import com.solarized.firedown.data.entity.*;
import com.solarized.firedown.data.repository.BrowserDownloadRepository;
import com.solarized.firedown.media.StreamEntity;
import com.solarized.firedown.ui.diffs.CaptureItemDiffCallback;
import com.solarized.firedown.utils.MessageHelper;
import java.util.*;

/** Drives the REAL CaptureSections / CaptureMark / CaptureItem /
 *  CaptureItemDiffCallback against a stand-in entity. */
public class CaptureHarness {
  static int pass, fail;
  static void check(String name, boolean ok) { if (ok) pass++; else { fail++; System.out.println("FAIL " + name); } }
  static BrowserDownloadEntity e(int uid, String mime, String url, String origin) { return new BrowserDownloadEntity(uid, mime, url, origin); }
  static String shape(List<CaptureItem> items) {
    StringBuilder b = new StringBuilder();
    for (CaptureItem i : items) {
      b.append(switch (i.type) {
        case CaptureItem.TYPE_TILE -> "T" + i.uid() + (i.showDomain ? "d" : "") + (i.choice.caption != null ? "c" + i.choice.caption.getUid() : i.choice.captionMissing ? "m" : "") + (i.onlyVideo ? "w" : "") + (i.markOnly ? "" : i.entity != null && CaptureSections.isVideo(i.entity) && !i.onlyVideo && LABELS ? "v" : "");
        case CaptureItem.TYPE_SQUARE -> "S" + i.uid();
        case CaptureItem.TYPE_HEADER -> "H" + i.group + ":" + i.count;
        default -> "F" + i.count + (!i.collapsible ? "h" : i.open ? "o" : "c"); }).append(' ');
    }
    return b.toString().trim();
  }
  static CaptureSections.Earlier earlier(int total, boolean open, String... domains) {
    return new CaptureSections.Earlier(total, open, true, List.of(domains), List.of());
  }
  /** Nothing of the page listed: open, and a heading rather than a toggle. */
  static CaptureSections.Earlier earlierOnly(int total, String... domains) {
    return new CaptureSections.Earlier(total, true, false, List.of(domains), List.of());
  }
  static CaptureDownloadState row(String url, int status, int progress, boolean live, int err) {
    CaptureDownloadState s = new CaptureDownloadState(); s.url = url; s.status = status; s.progress = progress; s.live = live; s.errorType = err; return s;
  }

  static final List<String> EN = List.of("en-US", "en");
  static final Comparator<StreamEntity> ORDER = (p, q) -> Integer.compare(digits(q.info), digits(p.info));
  static int digits(String s) { String d = s == null ? "" : s.replaceAll("[^0-9]", ""); return d.isEmpty() ? 0 : Integer.parseInt(d); }
  static java.util.function.Function<BrowserDownloadEntity, CaptureChoice> choices(List<BrowserDownloadEntity> tab, CaptureChoice.Setting s) {
    CaptureChoice.Captions c = CaptureChoice.Captions.of(tab);
    return x -> CaptureChoice.of(x, s, c, ORDER);
  }
  /** A video with one rendition per short side, landscape. */
  static BrowserDownloadEntity ladder(int uid, String origin, int... sides) {
    BrowserDownloadEntity v = e(uid, "video/mp4", "v" + uid, origin);
    for (int h : sides) v.streams.add(new StreamEntity(h + "p", h * 16 / 9, h));
    return v;
  }
  static CaptureChoice pick(BrowserDownloadEntity v, int max) {
    return CaptureChoice.of(v, new CaptureChoice.Setting(max, false, EN), CaptureChoice.Captions.NONE, ORDER);
  }
  static String got(BrowserDownloadEntity v, int max) { CaptureChoice c = pick(v, max); return c.stream == null ? "none" : c.stream.info; }
  static BrowserDownloadEntity track(int uid, String origin, String tag) {
    BrowserDownloadEntity t = e(uid, "text/vtt", "t" + uid, origin); t.name = tag == null ? "subs.vtt" : "A [1] film [" + tag + "].vtt"; return t;
  }
  static int caption(List<String> languages, String... tags) {
    BrowserDownloadEntity v = e(1, "video/mp4", "v", PAGE);
    List<BrowserDownloadEntity> tab = new ArrayList<>(List.of(v));
    for (int i = 0; i < tags.length; i++) tab.add(track(10 + i, PAGE, tags[i]));
    CaptureChoice c = CaptureChoice.of(v, new CaptureChoice.Setting(0, true, languages), CaptureChoice.Captions.of(tab), ORDER);
    return c.caption != null ? c.caption.getUid() - 10 : c.captionMissing ? -1 : -2;
  }

  /** What a tap saves under "Quality: ... · Captions: ...". */
  static void choice() {
    BrowserDownloadEntity v = ladder(1, PAGE, 360, 2160, 1080, 720);
    check("quality: best is the default", got(v, 0).equals("2160p") && CaptureChoice.DEFAULT.maxQuality == 0 && !CaptureChoice.DEFAULT.captions);
    check("quality: the one asked for", got(v, 1080).equals("1080p") && got(v, 720).equals("720p"));
    check("quality: the closest below", got(v, 480).equals("360p") && got(ladder(2, PAGE, 720, 360), 1080).equals("720p"));
    check("quality: all above, the lowest", got(ladder(3, PAGE, 2160, 1440), 1080).equals("1440p"));
    check("quality: one rendition is that one", got(ladder(4, PAGE, 2160), 480).equals("2160p") && !pick(ladder(4, PAGE, 2160), 480).qualityApplies);
    BrowserDownloadEntity portrait = e(5, "video/mp4", "p", PAGE);
    portrait.streams.addAll(List.of(new StreamEntity("1080p", 1080, 1920), new StreamEntity("720p", 720, 1280)));
    check("quality: a portrait video by its short side", got(portrait, 1080).equals("1080p") && got(portrait, 720).equals("720p"));
    BrowserDownloadEntity rounded = e(6, "video/mp4", "r", PAGE);
    rounded.streams.addAll(List.of(new StreamEntity("1088p", 1920, 1088), new StreamEntity("736p", 1280, 736), new StreamEntity("536p", 1280, 536)));
    check("quality: 1088 rows are 1080p", got(rounded, 1080).equals("1088p") && got(rounded, 720).equals("736p") && got(rounded, 480).equals("536p"));
    BrowserDownloadEntity label = e(7, "video/mp4", "l", PAGE);
    label.streams.addAll(List.of(new StreamEntity("1080p60", 0, 1080), new StreamEntity("720p", 0, 720)));
    check("quality: no width, the label", got(label, 720).equals("720p") && got(label, 1080).equals("1080p60"));
    BrowserDownloadEntity unknown = e(8, "video/mp4", "u", PAGE);
    unknown.streams.addAll(List.of(new StreamEntity("1080p", 1920, 1080), new StreamEntity("2.5 Mbps", 0, 0), new StreamEntity("480p", 854, 480)));
    check("quality: a rung of unknown size stands down", got(unknown, 480).equals(got(unknown, 0)) && !pick(unknown, 480).qualityApplies && pick(unknown, 480).options);
    BrowserDownloadEntity withAudio = ladder(9, PAGE, 1080, 720);
    StreamEntity ao = new StreamEntity("44100 Hz", 0, 0); ao.audioOnly = true; withAudio.streams.add(ao);
    check("quality: an audio-only rung is never the pick", got(withAudio, 720).equals("720p") && got(withAudio, 480).equals("720p") && pick(withAudio, 480).qualityApplies);
    BrowserDownloadEntity same = e(10, "video/mp4", "s", PAGE);
    StreamEntity first = new StreamEntity("720p", 1280, 720), second = new StreamEntity("720p", 1280, 720);
    same.streams.addAll(List.of(new StreamEntity("1080p", 1920, 1080), first, second));
    check("quality: equals, the order's first", pick(same, 720).stream == first);
    check("quality: the entity's list is left in its order", got(v, 720) != null && v.streams.get(0).info.equals("360p"));
    check("quality: no streams, nothing stated", got(e(11, "video/mp4", "n", PAGE), 720).equals("none") && !pick(e(11, "video/mp4", "n", PAGE), 720).options);
    BrowserDownloadEntity song = ladder(12, PAGE, 1080, 720); song.audio = true;
    check("quality: not a video, untouched", got(song, 480).equals("1080p") && !pick(song, 480).qualityApplies && pick(song, 480).options);

    check("captions: the phone's language", caption(EN, "es", "en", "fr") == 1);
    check("captions: a person's before a generated one", caption(EN, "en-auto", "en-GB") == 1 && caption(EN, "es", "en-auto") == 1);
    check("captions: its own region first", caption(List.of("es-MX", "es"), "es-419", "es", "es-MX") == 2 && caption(List.of("es-ES", "es"), "es-419", "es") == 1
        && caption(List.of("es-ES", "es"), "en", "es-419") == 1);
    check("captions: the script a phone's tag names", caption(List.of("zh-Hans-CN", "zh"), "zh-Hant", "zh-Hans") == 1);
    check("captions: another language, none and it says so", caption(EN, "es", "fr") == -1);
    check("captions: a track that names no language is never guessed", caption(EN, (String) null) == -2 && caption(EN, null, "en") == 1 && caption(EN, null, "es") == -1);
    check("captions: a video with none says nothing", caption(EN) == -2);
    BrowserDownloadEntity a = e(1, "video/mp4", "a", PAGE), b = e(2, "video/mp4", "b", PAGE);
    List<BrowserDownloadEntity> shared = List.of(a, b, track(10, PAGE, "en"));
    CaptureChoice s = CaptureChoice.of(a, new CaptureChoice.Setting(0, true, EN), CaptureChoice.Captions.of(shared), ORDER);
    check("captions: two videos on one address, never added by itself", s.caption == null && s.captionMissing && !s.captionsApply && s.options);
    CaptureChoice off = CaptureChoice.of(a, new CaptureChoice.Setting(0, false, EN), CaptureChoice.Captions.of(List.of(a, track(10, PAGE, "en"))), ORDER);
    check("captions: off adds and says nothing, the menu shows", off.caption == null && !off.captionMissing && off.captionsApply && off.options);

    CaptureItem plain = CaptureItem.tile(a, 0, false, false, false, pick(ladder(20, PAGE, 720), 0), null), rich = CaptureItem.tile(a, 0, false, false, false, pick(v, 0), null);
    CaptureItem cc = CaptureItem.tile(a, 0, false, false, false, off, null);
    check("line: only when a menu changes something", !CaptureChoice.anyQuality(List.of(plain)) && CaptureChoice.anyQuality(List.of(plain, rich))
        && !CaptureChoice.anyCaptions(List.of(plain, rich)) && CaptureChoice.anyCaptions(List.of(plain, cc))
        && !CaptureChoice.anyQuality(List.of(CaptureItem.header(0, 3))));
  }

  static boolean LABELS;
  static final String PAGE = "https://site.example/watch/42";
  static final String CDN = "https://cdn.site.example/v/42/";

  /** A probed single progressive file: one video stream, no URL on it (the
   *  capture's own URL is the file), its length from the response. */
  static BrowserDownloadEntity clip(int uid, String url, int w, int h, long durUs, long len) {
    BrowserDownloadEntity c = e(uid, "video/mp4", url, PAGE);
    c.type = 1; c.tabId = 7; c.durationUs = durUs; c.fileLength = len;
    c.streams.add(new StreamEntity(h + "p", w, h));
    c.tags.add(new MediaTagEntity(MediaTagEntity.TYPE_QUALITY, h + "p"));
    return c;
  }

  /** The bridge's source list: one capture, every rendition named by URL. */
  static BrowserDownloadEntity group(int uid, String primary, String[] urls, int[] heights) {
    BrowserDownloadEntity g = e(uid, "video/mp4", primary, PAGE);
    g.type = 1; g.tabId = 7; g.durationUs = 60_000_000L; g.variants = urls.length > 1;
    for (int i = 0; i < urls.length; i++) {
      StreamEntity r = new StreamEntity(heights[i] + "p", 0, heights[i]); r.setStreamUrl(urls[i]); g.streams.add(r);
    }
    return g;
  }

  static List<BrowserDownloadEntity> listed(com.solarized.firedown.data.repository.BrowserDownloadRepository repo) {
    repo.postComplete();
    List<BrowserDownloadEntity> l = repo.getData().getValue();
    return l != null ? l : List.of();
  }

  static void renditions(Comparator<StreamEntity> byHeight) {
    // the URL test: the two files differ only in a resolution token
    check("renditions: _720p / _1080p", CaptureRenditions.onlyResolutionDiffers(CDN + "clip_720p.mp4?s=a", CDN + "clip_1080p.mp4?s=b"));
    check("renditions: /720/ and /1080/ path segments",
        CaptureRenditions.onlyResolutionDiffers("https://cdn.x/720/clip.mp4", "https://cdn.x/1080/clip.mp4"));
    check("renditions: frame sizes and named rungs",
        CaptureRenditions.onlyResolutionDiffers("https://cdn.x/vid/1280x720/a.mp4", "https://cdn.x/vid/854x480/a.mp4")
        && CaptureRenditions.onlyResolutionDiffers("https://www.cdn.x/clip_hd.mp4", "https://cdn.x/clip_sd.mp4"));
    check("renditions: another clip's id is not a resolution",
        !CaptureRenditions.onlyResolutionDiffers("https://cdn.x/42/clip_720p.mp4", "https://cdn.x/43/clip_1080p.mp4")
        && !CaptureRenditions.onlyResolutionDiffers("https://cdn.x/1234/clip.mp4", "https://cdn.x/5678/clip.mp4"));
    check("renditions: hash names, another host, the same path are not",
        !CaptureRenditions.onlyResolutionDiffers("https://cdn.x/a1b2c3.mp4", "https://cdn.x/d4e5f6.mp4")
        && !CaptureRenditions.onlyResolutionDiffers("https://cdn.x/clip_720p.mp4", "https://cdn.y/clip_1080p.mp4")
        && !CaptureRenditions.onlyResolutionDiffers("https://cdn.x/get.mp4?q=720", "https://cdn.x/get.mp4?q=1080"));
    check("renditions: durations of two encodes match, two clips' do not",
        CaptureRenditions.closeDurations(120_000_000L, 120_400_000L) && CaptureRenditions.closeDurations(5_000_000L, 5_200_000L)
        && !CaptureRenditions.closeDurations(5_000_000L, 5_400_000L) && !CaptureRenditions.closeDurations(7_200_000_000L, 7_201_500_000L)
        && !CaptureRenditions.closeDurations(0, 0));

    BrowserDownloadEntity a = clip(101, CDN + "clip_720p.mp4", 1280, 720, 60_000_000L, 20_000_000L);
    BrowserDownloadEntity b = clip(102, CDN + "clip_1080p.mp4", 1920, 1080, 60_100_000L, 45_000_000L);
    check("renditions: another resolution of a listed clip", CaptureRenditions.otherRendition(a, b));
    BrowserDownloadEntity bTab = clip(103, CDN + "clip_1080p.mp4", 1920, 1080, 60_000_000L, 1); bTab.tabId = 8;
    BrowserDownloadEntity bPage = clip(104, CDN + "clip_1080p.mp4", 1920, 1080, 60_000_000L, 1); bPage.origin = PAGE + "/other";
    BrowserDownloadEntity bLong = clip(105, CDN + "clip_1080p.mp4", 1920, 1080, 75_000_000L, 1);
    BrowserDownloadEntity bSame = clip(106, CDN + "clip_hd.mp4", 1280, 720, 60_000_000L, 1);
    check("renditions: not across tabs, pages, durations or at the same height",
        !CaptureRenditions.otherRendition(a, bTab) && !CaptureRenditions.otherRendition(a, bPage)
        && !CaptureRenditions.otherRendition(a, bLong) && !CaptureRenditions.otherRendition(a, bSame));
    BrowserDownloadEntity bTall = clip(107, CDN + "clip_1080p.mp4", 1080, 1920, 60_000_000L, 1);
    BrowserDownloadEntity bHls = clip(108, CDN + "clip_1080p.mp4", 1920, 1080, 60_000_000L, 1); bHls.type = 3;
    BrowserDownloadEntity bAudio = clip(109, CDN + "clip_1080p.mp4", 1920, 1080, 60_000_000L, 1); bAudio.audio = true;
    BrowserDownloadEntity bNoDur = clip(110, CDN + "clip_1080p.mp4", 1920, 1080, 0, 1);
    check("renditions: not another shape, a stream, audio, or an unknown duration",
        !CaptureRenditions.otherRendition(a, bTall) && !CaptureRenditions.otherRendition(a, bHls)
        && !CaptureRenditions.otherRendition(a, bAudio) && !CaptureRenditions.otherRendition(a, bNoDur));

    String[] srcs = {CDN + "x91f.mp4", CDN + "y72c.mp4"};
    BrowserDownloadEntity g = group(120, srcs[1], srcs, new int[] {720, 1080});
    BrowserDownloadEntity sA = clip(121, srcs[0], 1280, 720, 60_000_000L, 1);
    BrowserDownloadEntity sB = clip(122, srcs[1], 1920, 1080, 60_000_000L, 1);
    BrowserDownloadEntity sOther = clip(123, CDN + "z00a.mp4", 1920, 1080, 60_000_000L, 1);
    BrowserDownloadEntity sTab = clip(124, srcs[0], 1280, 720, 60_000_000L, 1); sTab.tabId = 8;
    check("renditions: a source list covers its own URL and its renditions'",
        CaptureRenditions.covers(g, sA) && CaptureRenditions.covers(g, sB) && CaptureRenditions.listsUrl(g, srcs[0] + "#t=1"));
    check("renditions: a stream spelled with its default port is the wire's copy of it",
        CaptureRenditions.trivial("https://h.example:443/live/playlist.m3u8?a=1#x")
            .equals(CaptureRenditions.trivial("https://h.example/live/playlist.m3u8?a=1"))
        && CaptureRenditions.trivial("http://h.example:80/a.mp4").equals("http://h.example/a.mp4")
        && !CaptureRenditions.trivial("https://h.example:8443/a.mp4").equals("https://h.example/a.mp4")
        && !CaptureRenditions.trivial("http://h.example:443/a.mp4").equals("http://h.example/a.mp4"));
    check("renditions: but no other file, tab, or capture with renditions",
        !CaptureRenditions.covers(g, sOther) && !CaptureRenditions.covers(g, sTab) && !CaptureRenditions.covers(sA, g)
        && !CaptureRenditions.covers(g, group(125, srcs[0], srcs, new int[] {720, 1080})));

    com.solarized.firedown.data.repository.BrowserDownloadRepository repo =
        new com.solarized.firedown.data.repository.BrowserDownloadRepository();
    repo.addValue(a);
    repo.addValue(b);
    List<BrowserDownloadEntity> l = listed(repo);
    BrowserDownloadEntity m = l.size() == 1 ? l.get(0) : null;
    check("repo: a second resolution folds into the first capture", m != null && m.uid == 101 && m.variants
        && m.streams.size() == 2 && m != a);
    check("repo: every folded rendition names its file and size",
        m != null && (CDN + "clip_720p.mp4").equals(m.streams.get(0).getStreamUrl()) && m.streams.get(0).size == 20_000_000L
        && (CDN + "clip_1080p.mp4").equals(m.streams.get(1).getStreamUrl()) && m.streams.get(1).size == 45_000_000L);
    CaptureFacts.Size fs = m != null ? CaptureFacts.size(m, byHeight) : null;
    check("repo: the tile states the best rendition and its own size", m != null
        && "1080p".equals(CaptureFacts.quality(m, byHeight)) && fs != null && !fs.estimate && fs.bytes == 45_000_000L
        && m.fileLength == 0 && m.tags.isEmpty());
    check("repo: the listed capture on screen is left alone", a.streams.size() == 1 && "".equals(a.streams.get(0).getStreamUrl())
        && !a.variants && a.fileLength == 20_000_000L);
    repo.addValue(clip(111, CDN + "clip_480p.mp4", 854, 480, 59_900_000L, 9_000_000L));
    l = listed(repo);
    check("repo: a third resolution joins the same capture", l.size() == 1 && l.get(0).streams.size() == 3);
    BrowserDownloadEntity again = clip(112, CDN + "clip_1080p.mp4", 1920, 1080, 60_000_000L, 45_000_000L);
    check("repo: a folded rendition captured again is a duplicate", repo.contains(again, 0));
    repo.addValue(again);
    repo.addValue(clip(113, "https://cdn.site.example/v/43/clip_1080p.mp4", 1920, 1080, 60_000_000L, 1));
    l = listed(repo);
    check("repo: another clip on the page stays its own capture", l.size() == 2);

    // the scrape's single <source>s first, then the bridge's source list
    com.solarized.firedown.data.repository.BrowserDownloadRepository r2 =
        new com.solarized.firedown.data.repository.BrowserDownloadRepository();
    r2.addValue(clip(131, srcs[0], 1280, 720, 60_000_000L, 1));
    r2.addValue(clip(132, srcs[1], 1920, 1080, 60_000_000L, 1));
    BrowserDownloadEntity otherTab = clip(133, srcs[0], 1280, 720, 60_000_000L, 1); otherTab.tabId = 8;
    r2.addValue(otherTab);
    BrowserDownloadEntity g2 = group(134, srcs[1], srcs, new int[] {720, 1080});
    check("repo: a source list is probed past a single capture of its URL", !r2.contains(g2, 2) && r2.contains(g2, 0));
    r2.addValue(g2);
    l = listed(r2);
    long onTab7 = l.stream().filter(x -> x.tabId == 7).count();
    check("repo: the source list replaces both single captures", onTab7 == 1
        && l.stream().anyMatch(x -> x == g2) && l.size() == 2);
    // ...and in the other order the singles are duplicates of it
    com.solarized.firedown.data.repository.BrowserDownloadRepository r3 =
        new com.solarized.firedown.data.repository.BrowserDownloadRepository();
    r3.addValue(group(141, srcs[1], srcs, new int[] {720, 1080}));
    BrowserDownloadEntity late = clip(142, srcs[0], 1280, 720, 60_000_000L, 1);
    check("repo: a single of a listed rendition is not probed", r3.contains(late, 0));
    r3.addValue(late);
    r3.addValue(clip(143, srcs[1], 1920, 1080, 60_000_000L, 1));
    l = listed(r3);
    check("repo: the source list stays the one capture", l.size() == 1 && l.get(0).uid == 141);

    // A player's HLS master listing beside it the progressive file a scan
    // reported first (a card's preview of the same clip): the master takes
    // its place, whatever its rendition count.
    String file = "https://cdn.player.example/videos/GwU5zXwY-F07RO208.mp4";
    String hls = "https://cdn.player.example/manifests/GwU5zXwY.m3u8";
    BrowserDownloadEntity single = clip(151, file, 270, 480, 141_000_000L, 1);
    single.name = "Does it feel like the government is helping you?"; single.namedByPage = true;
    BrowserDownloadEntity master = group(152, hls, new String[] {hls + "?r=1", hls + "?r=2"}, new int[] {360, 720});
    master.type = 3; master.siblings = new ArrayList<>(List.of(file));
    BrowserDownloadEntity lone = group(153, hls, new String[] {hls + "?r=1"}, new int[] {720});
    lone.type = 3; lone.siblings = new ArrayList<>(List.of(file));
    BrowserDownloadEntity elsewhere = clip(154, file, 270, 480, 141_000_000L, 1); elsewhere.tabId = 8;
    check("siblings: a master covers a file it folded, with one rendition or several",
        CaptureRenditions.covers(master, single) && CaptureRenditions.covers(lone, single)
        && CaptureRenditions.listsUrl(master, file + "#t=1"));
    check("siblings: but not in another tab, nor a file it did not fold",
        !CaptureRenditions.covers(master, elsewhere)
        && !CaptureRenditions.covers(master, clip(155, CDN + "z00a.mp4", 1920, 1080, 60_000_000L, 1)));
    BrowserDownloadRepository r4 = new BrowserDownloadRepository();
    r4.addValue(single);
    r4.addValue(elsewhere);
    BrowserDownloadEntity titled = group(156, hls, new String[] {hls + "?r=1", hls + "?r=2"}, new int[] {360, 720});
    titled.type = 3; titled.siblings = new ArrayList<>(List.of(file));
    titled.name = "Front page"; titled.namedByPage = true; titled.pageTitled = true;
    check("siblings: the master is probed past the file a scan reported", !r4.contains(titled, 2));
    r4.addValue(titled);
    l = listed(r4);
    BrowserDownloadEntity kept = l.stream().filter(x -> x.tabId == 7).findFirst().orElse(null);
    check("siblings: the master replaces that file's capture, the other tab's stays",
        l.size() == 2 && kept != null && kept.uid == 156);
    check("siblings: ...and takes its name when the master had only the page's title",
        kept != null && single.name.equals(kept.name) && !kept.pageTitled && titled.pageTitled);
    BrowserDownloadRepository r5 = new BrowserDownloadRepository();
    r5.addValue(lone);
    check("siblings: in the other order, the file is a duplicate of the master",
        r5.contains(clip(157, file, 270, 480, 141_000_000L, 1), 0));

    // A master read as text (GeckoInspectTask.processMaster): its parts,
    // a bare video, the sound and the subtitles, are the player's own requests.
    BrowserDownloadEntity fox = textMaster(161, "https", "t=1", 265_465_000L);
    BrowserDownloadEntity bareVideo = clip(162, part("https", "v720", "t=1"), 1280, 720, 265_465_000L, 1);
    BrowserDownloadEntity bareAudio = clip(163, part("https", "a0", "t=1"), 0, 0, 265_465_000L, 1);
    BrowserDownloadRepository r6 = new BrowserDownloadRepository();
    r6.addValue(bareVideo); r6.addValue(bareAudio); r6.addValue(fox);
    l = listed(r6);
    check("text master: takes the place of its bare video and its sound", l.size() == 1 && l.get(0).uid == 161);
    check("text master: a part asked for later is this capture again",
        r6.contains(clip(164, part("https", "v288", "t=1"), 512, 288, 265_465_000L, 1), 0)
        && r6.contains(clip(165, part("https", "s0", "t=1"), 0, 0, 0, 1), 0)
        && r6.contains(clip(166, part("https", "a0", "t=1"), 0, 0, 0, 1), 0));
    r6.addValue(textMaster(167, "http", "t=2", 265_465_000L));
    check("same renditions: under another scheme and token they are one tile", listed(r6).size() == 1);
    BrowserDownloadEntity reload = textMaster(168, "https", "t=3", 265_465_000L); reload.visitId = 9;
    BrowserDownloadEntity longer = textMaster(169, "https", "t=4", 300_000_000L);
    BrowserDownloadEntity unknown = textMaster(170, "https", "t=4", 0);
    BrowserDownloadEntity framed = textMaster(171, "https", "t=5", 265_465_000L); framed.origin = "https://player.example/embed";
    BrowserDownloadEntity otherTab2 = textMaster(172, "https", "t=5", 265_465_000L); otherTab2.tabId = 8;
    BrowserDownloadEntity fewer = textMaster(173, "https", "t=5", 265_465_000L);
    fewer.streams = new ArrayList<>(fewer.streams.subList(0, 1));
    check("same renditions: a player in a frame reports its own page", CaptureRenditions.sameRenditions(fox, framed));
    check("same renditions: not after a reload, at another length or none, on another tab, or with one missing",
        CaptureRenditions.sameRenditions(fox, textMaster(174, "http", "t=9", 265_465_000L))
        && !CaptureRenditions.sameRenditions(fox, reload) && !CaptureRenditions.sameRenditions(fox, longer)
        && !CaptureRenditions.sameRenditions(fox, unknown) && !CaptureRenditions.sameRenditions(unknown, unknown)
        && !CaptureRenditions.sameRenditions(fox, otherTab2)
        && !CaptureRenditions.sameRenditions(fox, fewer) && !CaptureRenditions.sameRenditions(fox, bareVideo));
    // Parts signed anew: the CDN puts another token in each answer.
    BrowserDownloadEntity signedVideo = clip(181, part("https", "v720", "t=77"), 1280, 720, 265_432_000L, 1);
    BrowserDownloadEntity signedAudio = clip(182, part("https", "a0", "t=77"), 0, 0, 265_400_000L, 1);
    signedAudio.origin = "https://player.example/embed";
    BrowserDownloadRepository r7 = new BrowserDownloadRepository();
    r7.addValue(signedVideo); r7.addValue(textMaster(183, "https", "t=1", 265_465_000L)); r7.addValue(signedAudio);
    r7.addValue(clip(184, part("http", "v288", "t=78"), 512, 288, 265_432_000L, 1));
    l = listed(r7);
    check("parts: under another token they are the master's, before it and after it", l.size() == 1 && l.get(0).uid == 183);
    BrowserDownloadEntity onReload = clip(185, part("https", "v720", "t=77"), 1280, 720, 265_432_000L, 1); onReload.visitId = 9;
    BrowserDownloadEntity onTab8 = clip(186, part("https", "v720", "t=77"), 1280, 720, 265_432_000L, 1); onTab8.tabId = 8;
    BrowserDownloadEntity live = textMaster(187, "https", "t=1", 0);
    BrowserDownloadEntity notAPlaylist = textMaster(188, "https", "t=1", 265_465_000L);
    notAPlaylist.siblings = new ArrayList<>(List.of(CDN + "a.mp4?t=1", CDN + "b.mp4?t=1"));
    check("parts: not on another visit or tab, at another length, another path, nor a file",
        CaptureRenditions.isPart(fox, signedVideo)
        && !CaptureRenditions.isPart(fox, onReload) && !CaptureRenditions.isPart(fox, onTab8)
        && !CaptureRenditions.isPart(fox, clip(189, part("https", "v720", "t=77"), 1280, 720, 30_000_000L, 1))
        && !CaptureRenditions.isPart(fox, clip(190, part("https", "v720", "t=77"), 1280, 720, 0, 1))
        && !CaptureRenditions.isPart(fox, clip(191, part("https", "v999", "t=77"), 1280, 720, 265_432_000L, 1))
        && !CaptureRenditions.isPart(notAPlaylist, clip(192, CDN + "a.mp4?t=2", 1280, 720, 265_432_000L, 1)));
    check("parts: a live stream's have no length either",
        CaptureRenditions.isPart(live, clip(193, part("https", "v720", "t=77"), 1280, 720, 0, 1))
        && !CaptureRenditions.isPart(live, signedVideo));
    check("parts: known limit, beside a master of unknown length only the path tells a playlist apart",
        CaptureRenditions.isPart(live, clip(197, part("https", "v720", "v=another-video"), 1280, 720, 0, 1)));
    // Subtitles a video's own playlist lists belong to it, however many videos the page has.
    {
      BrowserDownloadEntity va = group(201, CDN + "a/hi.m3u8", new String[] {CDN + "a/lo.m3u8", CDN + "a/hi.m3u8"}, new int[] {360, 720});
      BrowserDownloadEntity vb = group(202, CDN + "b/hi.m3u8", new String[] {CDN + "b/lo.m3u8", CDN + "b/hi.m3u8"}, new int[] {360, 720});
      BrowserDownloadEntity aEn = caption(203, "A [en].vtt", 201), aEs = caption(204, "A [es].vtt", 201), bDe = caption(205, "B [de].vtt", 202);
      BrowserDownloadEntity loose = caption(206, "Loose [en].vtt", 0), orphan = caption(207, "Gone [en].vtt", 299);
      CaptureChoice.Captions c = CaptureChoice.Captions.of(List.of(aEn, va, loose, vb, bDe, aEs, orphan));
      check("own captions: no tile of their own; a loose or an orphaned one on a page of two videos keeps its tile",
          c.ridesWithVideo(aEn) && c.ridesWithVideo(aEs) && c.ridesWithVideo(bDe) && !c.ridesWithVideo(loose) && !c.ridesWithVideo(orphan));
      check("own captions: a video's page offers its own first, never another video's",
          c.tracksOf(va).subList(0, 2).equals(List.of(aEn, aEs)) && !c.tracksOf(va).contains(bDe) && c.tracksOf(va).contains(loose)
          && c.tracksOf(vb).get(0) == bDe && !c.tracksOf(vb).contains(aEn));
      CaptureChoice.Setting en = new CaptureChoice.Setting(0, true, List.of("en-US", "en"));
      CaptureChoice ofA = CaptureChoice.of(va, en, c, ORDER), ofB = CaptureChoice.of(vb, en, c, ORDER);
      check("own captions: a tap saves the phone's language, and not a loose track of unknown owner",
          ofA.caption == aEn && ofA.captionsApply && ofA.options && ofB.caption == null && ofB.captionMissing && ofB.captionsApply);
      CaptureChoice.Captions one = CaptureChoice.Captions.of(List.of(va, aEs, loose));
      check("own captions: on a page with one video the page's own tracks count too",
          CaptureChoice.of(va, en, one, ORDER).caption == loose && one.ridesWithVideo(loose));
      check("own captions: off is off", CaptureChoice.of(va, new CaptureChoice.Setting(0, false, List.of("en")), c, ORDER).caption == null);
      BrowserDownloadRepository r9 = new BrowserDownloadRepository();
      BrowserDownloadEntity first = textMaster(208, "http", "t=1", 265_465_000L), copy = textMaster(209, "https", "t=2", 265_465_000L);
      r9.addValue(first); r9.addValue(copy);
      check("own captions: only the capture that is listed brings its own", r9.holds(first) && !r9.holds(copy));
      // Its address is one of the parts the video folded.
      BrowserDownloadEntity s0 = caption(210, "LA store [en].vtt", 208); s0.url = part("http", "s0", "t=1");
      r9.addValue(s0); r9.addValue(s0);
      r9.addValue(textMaster(211, "https", "t=3", 265_465_000L));
      l = listed(r9);
      check("own captions: listed beside the video whose playlist names them, once, and they stay",
          l.size() == 2 && l.contains(s0) && !CaptureRenditions.covers(first, s0));
    }
    // The page's player names its sound track; the clip has the page's title.
    for (boolean trackFirst : new boolean[] {true, false}) {
      BrowserDownloadEntity track = clip(194, part("https", "a0", "t=77"), 0, 0, 265_400_000L, 1);
      track.name = "en (Main)"; track.namedByPage = true;
      BrowserDownloadEntity titledClip = textMaster(195, "https", "t=1", 265_465_000L);
      titledClip.name = "LA store takes stand"; titledClip.namedByPage = true; titledClip.pageTitled = true;
      BrowserDownloadRepository r8 = new BrowserDownloadRepository();
      if (trackFirst) { r8.addValue(track); r8.addValue(titledClip); }
      else { r8.addValue(titledClip); r8.addValue(track); r8.adoptPageName(track); }
      l = listed(r8);
      check("parts: a track's name is not the clip's, " + (trackFirst ? "listed first" : "listed later"),
          l.size() == 1 && l.get(0).name.equals("LA store takes stand"));
      BrowserDownloadEntity namedVideo = clip(196, part("https", "v288", "t=77"), 512, 288, 265_432_000L, 1);
      namedVideo.name = "Influencers"; namedVideo.namedByPage = true;
      if (trackFirst) { r8 = new BrowserDownloadRepository(); r8.addValue(namedVideo); r8.addValue(titledClip); }
      else r8.addValue(namedVideo);
      l = listed(r8);
      check("parts: a rendition's name is, " + (trackFirst ? "listed first" : "listed later"),
          l.size() == 1 && l.get(0).name.equals("Influencers"));
    }
    // Two videos whose renditions only the query tells apart.
    String q = "https://cdn.site.example/play.m3u8?v=";
    BrowserDownloadEntity q1 = group(175, q + "1&q=720", new String[] {q + "1&q=360", q + "1&q=720"}, new int[] {360, 720});
    BrowserDownloadEntity q2 = group(176, q + "2&q=720", new String[] {q + "2&q=360", q + "2&q=720"}, new int[] {360, 720});
    q1.durationUs = q2.durationUs = 60_000_000L;
    check("same renditions: addresses that only the query tells apart prove nothing",
        !CaptureRenditions.sameRenditions(q1, q2));
    // Known limit: two videos on one page, of one length, whose renditions
    // have the same paths and differ only in the query, are taken for one.
    String hi = "https://cdn.site.example/hi.m3u8?id=", lo = "https://cdn.site.example/lo.m3u8?id=";
    BrowserDownloadEntity k1 = group(177, hi + "1", new String[] {lo + "1", hi + "1"}, new int[] {360, 720});
    BrowserDownloadEntity k2 = group(178, hi + "2", new String[] {lo + "2", hi + "2"}, new int[] {360, 720});
    k1.durationUs = 60_000_000L; k2.durationUs = 60_000_000L;
    check("same renditions: known limit, only the query tells two equally long videos apart", CaptureRenditions.sameRenditions(k1, k2));
    k2.durationUs = 62_000_000L;
    check("same renditions: ...another length does", !CaptureRenditions.sameRenditions(k1, k2));
  }

  static BrowserDownloadEntity caption(int uid, String name, int of) {
    BrowserDownloadEntity e = clip(uid, CDN + uid + "/list.m3u8", 0, 0, 0, 0);
    e.mime = "text/vtt"; e.name = name; e.captionOf = of; e.type = 13; e.streams = null;
    return e;
  }

  static String part(String scheme, String name, String token) {
    return scheme + "://m.example/clip7/" + name + "/rendition.m3u8?" + token;
  }

  static BrowserDownloadEntity textMaster(int uid, String scheme, String token, long durationUs) {
    BrowserDownloadEntity e = group(uid, part(scheme, "v720", token),
        new String[] {part(scheme, "v720", token), part(scheme, "v288", token)}, new int[] {720, 288});
    e.type = 3; e.durationUs = durationUs;
    e.siblings = new ArrayList<>(List.of(part(scheme, "v720", token), part(scheme, "v288", token),
        part(scheme, "a0", token), part(scheme, "s0", token)));
    return e;
  }

  static final String IMG = "https://img.site.example/2026/10/19/WhatsApp%20Image-U201-1200x840.jpg";

  /** A probed image: its pixels in the stream info, its perceptual hash. */
  static BrowserDownloadEntity picture(int uid, String url, int w, int h, long pHash, String name) {
    BrowserDownloadEntity p = e(uid, "image/jpeg", url, PAGE);
    p.tabId = 7; p.pHash = pHash; p.streams.add(new StreamEntity(w + "x" + h, w, h));
    if (name != null) { p.name = name; p.namedByPage = true; p.description = name + " (LP)"; }
    else p.name = "WhatsApp%20Image-U201-1200x840.jpg";
    return p;
  }

  static BrowserDownloadEntity live(int visit, String page, String url) {
    BrowserDownloadEntity m = e(url.hashCode(), "application/dash+xml", url, page);
    m.tabId = 7; m.visitId = visit;
    return m;
  }

  /** A stream that plays on moves to the page where it is asked for now. */
  static void seenAgain() {
    String mpd = "https://cdn.example/live/77.mpd?x=1", list = "https://site.example/live/", own = "https://site.example/show/videos/77/";
    BrowserDownloadRepository r = new BrowserDownloadRepository();
    BrowserDownloadEntity first = live(1, list, mpd);
    r.addValue(first);
    r.seenAgain(live(1, list, mpd));
    r.seenAgain(live(2, own, mpd));
    check("seen again: one request after the page changed moves nothing", listed(r).get(0).visitId == 1);
    r.seenAgain(live(2, own, mpd));
    BrowserDownloadEntity m = listed(r).get(0);
    check("seen again: the second moves the stream to the page it plays on", listed(r).size() == 1 && m.visitId == 2
        && own.equals(m.origin) && m.uid == first.uid);
    check("seen again: the capture on screen is left alone", first.visitId == 1 && list.equals(first.origin));
    r.seenAgain(live(3, list, mpd));
    r.seenAgain(live(4, own, mpd));
    check("seen again: one request on each of two pages moves nothing", listed(r).get(0).visitId == 2);
    String mp4 = "https://cdn.example/clip.mp4";
    BrowserDownloadRepository r2 = new BrowserDownloadRepository();
    r2.addValue(live(1, list, mp4));
    for (int i = 0; i < 3; i++) r2.seenAgain(live(2, own, mp4));
    check("seen again: a file asked for in ranges stays where it was", listed(r2).get(0).visitId == 1);
  }

  /** The name a page gives an image (the content script's report) reaches
   *  the capture whichever copy of the image was listed first. */
  static void pageNames() {
    String named = "Una calle de Oliva totalmente inundada";
    // the wire's unnamed copy first, then the report refused before its probe
    BrowserDownloadRepository r = new BrowserDownloadRepository();
    BrowserDownloadEntity wire = picture(201, IMG, 1200, 840, 0x5a5aL, null);
    r.addValue(wire);
    BrowserDownloadEntity report = picture(201, IMG, 0, 0, 0, named);
    check("names: the report of a listed image is not probed again", r.contains(report, 0));
    r.adoptPageName(report);
    List<BrowserDownloadEntity> l = listed(r);
    BrowserDownloadEntity m = l.size() == 1 ? l.get(0) : null;
    check("names: the listed capture takes the page's name", m != null && named.equals(m.name) && m.namedByPage
        && (named + " (LP)").equals(m.description) && m.uid == 201 && m.pHash == 0x5a5aL);
    check("names: the capture on screen is left alone", m != wire && !wire.namedByPage
        && "WhatsApp%20Image-U201-1200x840.jpg".equals(wire.name));
    BrowserDownloadEntity late = picture(201, IMG, 0, 0, 0, "Another alt for the same picture");
    r.adoptPageName(late);
    check("names: the first name the page gave stays", named.equals(listed(r).get(0).name));

    // both probed (the report won the race to the probe): addValue fills it
    BrowserDownloadRepository r2 = new BrowserDownloadRepository();
    r2.addValue(picture(202, IMG, 1200, 840, 0x5a5aL, null));
    r2.addValue(picture(202, IMG, 1200, 840, 0x5a5aL, named));
    l = listed(r2);
    check("names: a probed named duplicate names the listed one", l.size() == 1 && named.equals(l.get(0).name));
    // named first: the wire's copy changes nothing
    BrowserDownloadRepository r3 = new BrowserDownloadRepository();
    r3.addValue(picture(203, IMG, 1200, 840, 0x5a5aL, named));
    r3.addValue(picture(203, IMG, 1200, 840, 0x5a5aL, null));
    r3.adoptPageName(picture(203, IMG, 0, 0, 0, null));
    l = listed(r3);
    check("names: an unnamed copy never takes the name away", l.size() == 1 && named.equals(l.get(0).name));
    // the same picture at another URL (perceptual hash), then a larger copy
    BrowserDownloadRepository r4 = new BrowserDownloadRepository();
    r4.addValue(picture(204, IMG.replace("1200x840", "400x280"), 400, 280, 0x5a5aL, null));
    r4.addValue(picture(205, IMG.replace("1200x840", "300x210"), 300, 210, 0x5a5bL, named));
    l = listed(r4);
    check("names: the same picture at another URL names the listed copy", l.size() == 1 && l.get(0).uid == 204
        && named.equals(l.get(0).name));
    r4.addValue(picture(206, IMG, 1200, 840, 0x5a5aL, null));
    l = listed(r4);
    check("names: a larger copy keeps the name the page gave", l.size() == 1 && l.get(0).uid == 206
        && named.equals(l.get(0).name) && l.get(0).namedByPage && (named + " (LP)").equals(l.get(0).description));
    BrowserDownloadEntity hero = picture(207, IMG.replace("1200x840", "2400x1680"), 2400, 1680, 0x5a5aL, "Hero alt");
    r4.addValue(hero);
    check("names: a larger copy the page names keeps its own name", "Hero alt".equals(listed(r4).get(0).name));
    // a video listed with no name takes one too (clipNames has the media
    // rules); never: a forced name, another tab
    BrowserDownloadRepository r5 = new BrowserDownloadRepository();
    BrowserDownloadEntity v = e(208, "video/mp4", CDN + "v.mp4", PAGE); v.tabId = 7; v.name = "v";
    r5.addValue(v);
    BrowserDownloadEntity vn = e(208, "video/mp4", CDN + "v.mp4", PAGE); vn.tabId = 7; vn.name = "Page title"; vn.namedByPage = true;
    r5.adoptPageName(vn);
    BrowserDownloadEntity forced = picture(209, IMG, 1200, 840, 0x1L, null); forced.forced = true; forced.name = "decrypted";
    r5.addValue(forced);
    r5.adoptPageName(picture(209, IMG, 0, 0, 0, named));
    BrowserDownloadEntity other = picture(210, IMG.replace(".jpg", "-b.jpg"), 1200, 840, 0x77L, null); other.tabId = 8;
    r5.addValue(other);
    BrowserDownloadEntity otherReport = picture(210, IMG.replace(".jpg", "-b.jpg"), 0, 0, 0, named);
    r5.adoptPageName(otherReport);
    l = listed(r5);
    check("names: a capture listed with no name takes one, never a forced one, never across tabs",
        l.stream().anyMatch(x -> x.uid == 208 && "Page title".equals(x.name))
        && l.stream().anyMatch(x -> x.uid == 209 && "decrypted".equals(x.name))
        && l.stream().anyMatch(x -> x.uid == 210 && !x.namedByPage));
    clipNames();
  }

  static BrowserDownloadEntity media(int uid, String url, String name, boolean pageTitled, String thumb) {
    BrowserDownloadEntity v = e(uid, "video/mp4", url, PAGE);
    v.tabId = 7; v.name = name; v.namedByPage = name != null; v.pageTitled = pageTitled; v.thumbnail = thumb;
    v.description = name == null ? null : name + " (desc)";
    return v;
  }

  /** A clip listed with only the page's title takes the name a later copy
   *  of the same file gives it (the scan reported the clip before its card
   *  had text, the wire's copy named it). Never the reverse. */
  static void clipNames() {
    String M = CDN + "hls/181123_1_00vid-rv-trump-rallies/master.m3u8";
    BrowserDownloadRepository r = new BrowserDownloadRepository();
    BrowserDownloadEntity page = media(301, M, "The New York Times - Breaking News", true, "/og.jpg");
    r.addValue(page);
    BrowserDownloadEntity wire = media(301, M, "Trump Campaigns for Republicans", false, "/poster.jpg");
    check("clip names: a later copy of a listed clip is not probed again", r.contains(wire, 0));
    r.adoptPageName(wire);
    List<BrowserDownloadEntity> l = listed(r);
    BrowserDownloadEntity m = l.size() == 1 ? l.get(0) : null;
    check("clip names: a page-titled clip takes the name a later copy gives it", m != null
        && "Trump Campaigns for Republicans".equals(m.name) && !m.pageTitled && "/poster.jpg".equals(m.thumbnail)
        && "Trump Campaigns for Republicans (desc)".equals(m.description));
    check("clip names: the capture on screen is left alone", m != page && page.pageTitled);
    r.adoptPageName(media(301, M, "Another page title", true, "/og2.jpg"));
    check("clip names: a page-titled copy never takes the clip's name away",
        "Trump Campaigns for Republicans".equals(listed(r).get(0).name));
    // both probed: addValue fills it
    BrowserDownloadRepository r2 = new BrowserDownloadRepository();
    r2.addValue(media(302, M, "Site title", true, null));
    r2.addValue(media(302, M, "Clip title", false, null));
    l = listed(r2);
    check("clip names: a probed copy that names the clip renames the listed one", l.size() == 1
        && "Clip title".equals(l.get(0).name) && l.get(0).thumbnail == null);
    // a clip already named by itself keeps its name
    BrowserDownloadRepository r3 = new BrowserDownloadRepository();
    r3.addValue(media(303, M, "Card title", false, null));
    r3.adoptPageName(media(303, M, "Other card title", false, null));
    check("clip names: a clip named by itself keeps its name", "Card title".equals(listed(r3).get(0).name));
    // another tab's copy names nothing here
    BrowserDownloadRepository r4 = new BrowserDownloadRepository();
    r4.addValue(media(304, M, "Site title", true, null));
    BrowserDownloadEntity elsewhere = media(304, M, "Clip title", false, null); elsewhere.tabId = 8;
    r4.adoptPageName(elsewhere);
    check("clip names: never across tabs", "Site title".equals(listed(r4).get(0).name));
    // two page titles: the first stays
    BrowserDownloadRepository r5 = new BrowserDownloadRepository();
    r5.addValue(media(305, M, "Front page title", true, null));
    r5.adoptPageName(media(305, M, "Section page title", true, null));
    check("clip names: a page's title never replaces another page's title",
        "Front page title".equals(listed(r5).get(0).name) && listed(r5).get(0).pageTitled);
    // listed with no name at all (its frame never answered): any name the
    // page gives is more, and a page's title can still be replaced later
    BrowserDownloadRepository r6 = new BrowserDownloadRepository();
    BrowserDownloadEntity bare = media(306, M, "master.m3u8", false, null);
    bare.namedByPage = false;
    r6.addValue(bare);
    r6.adoptPageName(media(306, M, "Front page title", true, null));
    BrowserDownloadEntity n6 = listed(r6).get(0);
    check("clip names: a clip listed with no name takes even the page's title",
        "Front page title".equals(n6.name) && n6.namedByPage && n6.pageTitled);
    r6.adoptPageName(media(306, M, "Clip title", false, "/p.jpg"));
    n6 = listed(r6).get(0);
    check("clip names: ...and then the clip's own name", "Clip title".equals(n6.name) && !n6.pageTitled
        && "/p.jpg".equals(n6.thumbnail));
  }

  public static void main(String[] a) {
    // typeRank orders video, audio, subtitle, other, image
    check("rank", CaptureSections.typeRank(e(1,"video/mp4","u","o")) == 0
        && CaptureSections.typeRank(e(1,"audio/mp4","u","o")) == 1
        && CaptureSections.typeRank(e(1,"text/vtt","u","o")) == 2
        && CaptureSections.typeRank(e(1,"application/zip","u","o")) == 3
        && CaptureSections.typeRank(e(1,"image/png","u","o")) == 4);

    // every capture but an image is a tile (the Downloads grid tile); a video
    // is told apart for the caption count and the "Video on" name, and audio
    // in a video container (the entity's audio flag) is not one
    BrowserDownloadEntity m4a = e(2, "video/mp4", "a.m4a", "o"); m4a.audio = true;
    check("tiles are everything but images", CaptureSections.isTile(e(1,"video/mp4","u","o"))
        && CaptureSections.isTile(e(1,"audio/mp4","u","o")) && CaptureSections.isTile(e(1,"text/vtt","u","o"))
        && CaptureSections.isTile(e(1,"application/zip","u","o")) && !CaptureSections.isTile(e(1,"image/gif","u","o")));
    check("audio-flagged mp4 is audio, not video", !CaptureSections.isVideo(m4a) && CaptureSections.isAudioCapture(m4a)
        && CaptureSections.typeRank(m4a) == 1);
    check("hls master is a video, an audio playlist is not", CaptureSections.isVideo(e(1,"application/x-mpegurl","u","o"))
        && !CaptureSections.isVideo(e(1,"audio/mpegurl","u","o")));

    // current page: video, audio, sub, 3 images; earlier: video, 2 images
    String P = "https://clips.example/v", Q = "https://firedown.app/s";
    List<BrowserDownloadEntity> shown = List.of(
        e(1,"video/mp4","v1",P), e(2,"audio/mp4","a1",P), e(3,"text/vtt","s1",P),
        e(4,"image/gif","g1",P), e(5,"image/png","i1",P), e(6,"image/png","i2",P),
        e(7,"video/mp4","v2",Q), e(8,"image/png","i3",Q), e(9,"image/png","i4",Q));
    Set<Integer> current = Set.of(1,2,3,4,5,6);
    shown.get(2).name = "Clip [en].vtt";
    java.util.function.Function<BrowserDownloadEntity, CaptureChoice> cc = choices(shown, new CaptureChoice.Setting(0, true, EN));
    java.util.function.Function<BrowserDownloadEntity, CaptureChoice> plainChoice = x -> CaptureChoice.NONE;
    List<CaptureItem> items = CaptureSections.build(shown, x -> current.contains(x.getUid()), x -> false, 3, 40, earlier(43, false, "firedown.app"), Map.of(), cc);
    check("fold closed: " + shape(items), shape(items).equals("T1c3w T2 T3 H0:3 S4 S5 S6 F43c"));

    // open, one earlier site: the fold names it, the tiles don't repeat it
    items = CaptureSections.build(shown, x -> current.contains(x.getUid()), x -> false, 3, 40, earlier(43, true, "firedown.app"), Map.of(), cc);
    check("fold open: " + shape(items), shape(items).equals("T1c3w T2 T3 H0:3 S4 S5 S6 F43o T7 H1:40 S8 S9"));

    // an "Images" header heads the squares under it, up to the next row that
    // is not a square (the fold here): its select check takes exactly those,
    // and a square finds the header to repaint. Positions in the list above:
    // 0 T1, 1 T2, 2 T3, 3 H0, 4-6 squares, 7 F, 8 T7, 9 H1, 10-11 squares.
    check("squares under the page's header", CaptureSections.squaresUnder(items, 3).equals(List.of(4, 5, 6)));
    check("squares under the earlier header", CaptureSections.squaresUnder(items, 9).equals(List.of(10, 11)));
    check("only a header heads squares", CaptureSections.squaresUnder(items, 0).isEmpty()
        && CaptureSections.squaresUnder(items, 7).isEmpty() && CaptureSections.squaresUnder(items, 4).isEmpty()
        && CaptureSections.squaresUnder(items, -1).isEmpty() && CaptureSections.squaresUnder(items, 99).isEmpty());
    check("a square's header", CaptureSections.headerAbove(items, 4) == 3 && CaptureSections.headerAbove(items, 6) == 3
        && CaptureSections.headerAbove(items, 10) == 9 && CaptureSections.headerAbove(items, 11) == 9);
    check("no header for a non-square", CaptureSections.headerAbove(items, 1) == -1
        && CaptureSections.headerAbove(items, 3) == -1 && CaptureSections.headerAbove(items, 7) == -1
        && CaptureSections.headerAbove(items, -1) == -1);

    // open, several earlier sites: each earlier tile carries its own
    items = CaptureSections.build(shown, x -> current.contains(x.getUid()), x -> false, 3, 40, earlier(43, true, "firedown.app", "a.example"), Map.of(), cc);
    check("fold open, many sites: " + shape(items), shape(items).equals("T1c3w T2 T3 H0:3 S4 S5 S6 F43o T7d H1:40 S8 S9"));

    // a page of images only: the header still leads them (it carries the
    // section's select check), and the fold follows
    List<BrowserDownloadEntity> imgs = List.of(e(5,"image/png","i1",P), e(6,"image/png","i2",P), e(8,"image/png","i3",Q));
    items = CaptureSections.build(imgs, x -> current.contains(x.getUid()), x -> false, 2, 1, earlier(1, true, "firedown.app"), Map.of(), plainChoice);
    check("images only, open: " + shape(items), shape(items).equals("H0:2 S5 S6 F1o H1:1 S8"));
    items = CaptureSections.build(imgs, x -> current.contains(x.getUid()), x -> false, 2, 1, earlier(1, false, "firedown.app"), Map.of(), plainChoice);
    check("images only, closed: " + shape(items), shape(items).equals("H0:2 S5 S6 F1c"));

    // no current page (home): everything is earlier, under the fold as a heading
    items = CaptureSections.build(shown, x -> false, x -> false, 0, 4, earlierOnly(9, "clips.example", "firedown.app"), Map.of(), plainChoice);
    check("no anchor: " + shape(items), shape(items).equals("F9h T1d T2d T3d H1:4 S4 S5 S6 T7d S8 S9"));
    // (input not re-sorted, so two squares sit after a tile, under no header
    // of their own: the header above the tile is not theirs, and its check
    // takes only the squares right under it)
    check("a tile ends a header's squares", CaptureSections.squaresUnder(items, 4).equals(List.of(5, 6, 7))
        && CaptureSections.headerAbove(items, 9) == -1 && CaptureSections.headerAbove(items, 10) == -1
        && CaptureSections.headerAbove(items, 7) == 4);

    // the page caught nothing yet: the earlier videos under the heading,
    // never a lone fold
    List<BrowserDownloadEntity> vids = List.of(e(7,"video/mp4","v2",Q), e(10,"video/mp4","v3",Q));
    items = CaptureSections.build(vids, x -> current.contains(x.getUid()), x -> false, 0, 0, earlierOnly(2, "firedown.app"), Map.of(), plainChoice);
    check("page has none: " + shape(items), shape(items).equals("F2h T7 T10"));

    // the open decision: nothing of the page listed opens it whatever the
    // user chose before; otherwise the user's choice, closed until they make
    // one
    check("open: page empty, no choice", CaptureSections.earlierOpen(null, 0));
    check("open: page empty, closed before", CaptureSections.earlierOpen(Boolean.FALSE, 0));
    check("closed: page listed, no choice", !CaptureSections.earlierOpen(null, 5));
    check("closed: page listed, closed", !CaptureSections.earlierOpen(Boolean.FALSE, 5));
    check("open: page listed, opened", CaptureSections.earlierOpen(Boolean.TRUE, 5));
    // (the second video sits after the squares because the input was not
    // re-sorted for "one group" here; the builder keeps input order inside a
    // group, and the view model's sort puts the tiles first.)

    // only the current page: no fold
    items = CaptureSections.build(shown.subList(0, 6), x -> true, x -> false, 3, 0, CaptureSections.Earlier.NONE, Map.of(), plainChoice);
    check("current only: " + shape(items), shape(items).equals("T1w T2 T3 H0:3 S4 S5 S6"));

    // the limit cut the list before any earlier capture: the fold still ends it
    items = CaptureSections.build(shown.subList(0, 2), x -> true, x -> false, 3, 0, earlier(5, false, "firedown.app"), Map.of(), plainChoice);
    check("limit before the fold: " + shape(items), shape(items).equals("T1w T2 F5c"));

    // the CC count lands on the video only, never on the audio-flagged mp4
    BrowserDownloadEntity subEn = e(13, "text/vtt", "s9", P); subEn.name = "Clip [en].vtt";
    BrowserDownloadEntity cm = e(11, "video/mp4", "m", P); cm.audio = true;
    items = CaptureSections.build(List.of(e(1,"video/mp4","v1",P), cm), x -> true, x -> false, 0, 0, CaptureSections.Earlier.NONE, Map.of(), choices(List.of(e(1,"video/mp4","v1",P), cm, subEn), new CaptureChoice.Setting(0, true, EN)));
    check("cc on video only: " + shape(items), shape(items).equals("T1c13w T11"));

    // the page's only video spans the row; with two, neither does (no video
    // is "the" one), and an earlier page's lone video never does
    List<BrowserDownloadEntity> twoVids = List.of(e(1,"video/mp4","v1",P), e(12,"video/mp4","v4",P), e(3,"text/vtt","s1",P));
    items = CaptureSections.build(twoVids, x -> true, x -> false, 0, 0, CaptureSections.Earlier.NONE, Map.of(), plainChoice);
    check("two videos, none wide: " + shape(items), shape(items).equals("T1 T12 T3"));
    items = CaptureSections.build(List.of(e(7,"video/mp4","v2",Q)), x -> false, x -> false, 0, 0, earlierOnly(1, "firedown.app"), Map.of(), plainChoice);
    check("earlier lone video, not wide: " + shape(items), shape(items).equals("F1h T7"));
    // a swipe feed loads the next clip ahead (YouTube Shorts): it is another
    // item, so the clip on screen keeps the row, and when that one was not
    // captured the next one never takes it
    List<BrowserDownloadEntity> swipe = List.of(e(1,"video/mp4","v1",P), e(12,"video/mp4","v4",Q));
    items = CaptureSections.build(swipe, x -> true, x -> x.getUid() == 12, 0, 0, CaptureSections.Earlier.NONE, Map.of(), plainChoice);
    check("clip on screen wide, the next one not: " + shape(items), shape(items).equals("T1w T12"));
    items = CaptureSections.build(List.of(e(12,"video/mp4","v4",Q)), x -> true, x -> true, 0, 0, CaptureSections.Earlier.NONE, Map.of(), plainChoice);
    check("only the next clip, never wide: " + shape(items), shape(items).equals("T12"));
    // the page's one video spans even with an earlier page's video open below
    items = CaptureSections.build(List.of(e(1,"video/mp4","v1",P), e(7,"video/mp4","v2",Q)), x -> x.getUid() == 1, x -> false, 0, 0, earlier(1, true, "firedown.app"), Map.of(), plainChoice);
    check("one video, earlier open: " + shape(items), shape(items).equals("T1w F1o T7"));

    // the fold's thumbnails: pictures first, anything else only to fill
    List<BrowserDownloadEntity> early = List.of(e(3,"text/vtt","s",Q), e(8,"image/png","i",Q), e(7,"video/mp4","v",Q),
        e(12,"application/zip","z",Q), e(9,"image/png","j",Q));
    List<Integer> pv = new ArrayList<>(); for (BrowserDownloadEntity x : CaptureSections.preview(early)) pv.add(x.getUid());
    check("preview pictures first: " + pv, pv.equals(List.of(8, 7, 9)));
    pv.clear(); for (BrowserDownloadEntity x : CaptureSections.preview(List.of(e(3,"text/vtt","s",Q), e(12,"application/zip","z",Q)))) pv.add(x.getUid());
    check("preview fills with the rest: " + pv, pv.equals(List.of(3, 12)));

    // a filename is not a title: "Video on <site>" takes its place
    for (String junk : new String[] { null, "", "src", "master.m3u8", "index.m3u8", "videoplayback",
        "6aaaf5204d3859992c30a380.mp4", "720p.mp4", "IMG_20240101_1234.mp4" }) {
      check("filename-like: " + junk, CaptureSections.isFilenameLike(junk));
    }
    for (String title : new String[] { "Northern Lights.mp4", "Coral_Reef.mp4", "coral-reef", "Interstellar",
        "Ambient visuals for focus", "MyVideo.mp4", "Episode 12" }) {
      check("a title: " + title, !CaptureSections.isFilenameLike(title));
    }

    // marks by URL: stronger wins, FILE_NOT_FOUND is no mark
    Map<String,CaptureMark> byUrl = CaptureSections.marksByUrl(List.of(
        row("v1", Download.ERROR, 0, false, MessageHelper.IOEXCEPTION),
        row("v1", Download.PROGRESS, 42, false, 0),
        row("a1", Download.FINISHED, 100, false, 0),
        row("s1", Download.ERROR, 0, false, MessageHelper.FILE_NOT_FOUND),
        row("q720", Download.QUEUED, 0, false, 0),
        row("i1", Download.PROGRESS, Download.PROCESSING_PROGRESS, false, 0),
        row("i2", Download.PROGRESS, 0, true, 0),
        row("i3", Download.ERROR, 0, false, MessageHelper.BAD_REQUEST)));
    check("progress beats error", byUrl.get("v1").state == CaptureMark.PROGRESS && byUrl.get("v1").percent == 42);
    check("finished is saved", byUrl.get("a1").state == CaptureMark.SAVED);
    check("file-not-found is no mark", !byUrl.containsKey("s1"));
    check("processing = finishing", byUrl.get("i1").finishing && byUrl.get("i1").indeterminate && byUrl.get("i1").percent == 100);
    check("live = indeterminate", byUrl.get("i2").indeterminate && !byUrl.get("i2").finishing);
    check("failed", byUrl.get("i3").state == CaptureMark.FAILED);

    // marks by uid: a variant's URL matches its capture
    BrowserDownloadEntity v = e(20, "video/mp4", "master.m3u8", P);
    v.streams.add(new StreamEntity("q1080")); v.streams.add(new StreamEntity("q720")); v.streams.add(new StreamEntity((String) null));
    BrowserDownloadEntity saved = e(21, "audio/mp4", "a1", P);
    BrowserDownloadEntity none = e(22, "image/png", "nothing", P);
    Map<Integer,CaptureMark> byUid = CaptureSections.marksByUid(List.of(v, saved, none), byUrl);
    check("variant url matches", byUid.get(20) != null && byUid.get(20).state == CaptureMark.PENDING);
    check("own url matches", byUid.get(21).state == CaptureMark.SAVED);
    check("unmatched has none", !byUid.containsKey(22));
    // the capture URL AND a variant both matched: the stronger mark wins
    BrowserDownloadEntity both = e(23, "video/mp4", "a1", P); both.streams.add(new StreamEntity("q720"));
    check("stronger across keys", CaptureSections.marksByUid(List.of(both), byUrl).get(23).state == CaptureMark.PENDING);

    // stronger ordering
    CaptureMark prog = CaptureMark.fromRow(Download.PROGRESS, 10, false, 0), pend = CaptureMark.fromRow(Download.QUEUED, 0, false, 0),
        sav = CaptureMark.fromRow(Download.FINISHED, 0, false, 0), fl = CaptureMark.fromRow(Download.ERROR, 0, false, 1);
    check("stronger", CaptureMark.stronger(sav, prog) == prog && CaptureMark.stronger(pend, sav) == pend
        && CaptureMark.stronger(fl, sav) == sav && CaptureMark.stronger(null, fl) == fl && CaptureMark.stronger(pend, null) == pend);
    check("mark equality", prog.equals(CaptureMark.fromRow(Download.PROGRESS, 10, false, 0)) && !prog.equals(CaptureMark.fromRow(Download.PROGRESS, 11, false, 0)));

    // batch summary: no row yet counts as pending
    Map<Integer,CaptureMark> bm = new HashMap<>();
    bm.put(1, sav); bm.put(2, prog); bm.put(3, pend); bm.put(4, fl);
    BatchSummary s = CaptureSections.summarize(List.of(1,2,3,4,5), bm);
    check("summary counts", s.total == 5 && s.saved == 1 && s.downloading == 1 && s.pending == 2 && s.failed == 1 && !s.isDone());
    check("summary percent", s.percent == (100 + 10 + 0 + 100 + 0) / 5);
    check("summary done", CaptureSections.summarize(List.of(1,4), bm).isDone());

    // origins: distinct, non-empty, capped
    List<BrowserDownloadEntity> many = new ArrayList<>();
    for (int i = 0; i < 1000; i++) { many.add(e(i, "image/png", "u" + i, "o" + i)); many.add(e(i, "image/png", "u", "o" + i)); }
    many.add(e(5000, "image/png", "u", null)); many.add(e(5001, "image/png", "u", ""));
    List<String> origins = CaptureSections.origins(many);
    check("origins capped", origins.size() == CaptureSections.MAX_ORIGINS && origins.get(0).equals("o0") && new HashSet<>(origins).size() == origins.size());

    // a subtitle rides with its video when the page has ONE: the Captions
    // menu and the video's options offer it. With several videos on one
    // address nobody can tell whose it is, so it keeps its tile.
    BrowserDownloadEntity one = e(40, "video/mp4", "dv", P);
    BrowserDownloadEntity q1 = e(41, "video/mp4", "ov", Q), q2 = e(42, "video/mp4", "ov2", Q);
    BrowserDownloadEntity podcast = e(43, "video/mp4", "ad.m4a", "https://r.example/a"); podcast.audio = true;
    BrowserDownloadEntity noOrigin = e(49, "video/mp4", "nv", null);
    CaptureChoice.Captions cap = CaptureChoice.Captions.of(List.of(one, q1, q2, podcast, noOrigin));
    // The earlier pages' only tile, of any kind, is the card; never the big one.
    {
      BrowserDownloadEntity now = e(311, "video/mp4", "Now", P), was = e(312, "video/mp4", "Was", Q), song = e(313, "audio/mpeg", "Song", Q), pic = e(314, "image/png", "Pic", Q);
      java.util.function.BiFunction<List<BrowserDownloadEntity>, int[], String> shape = (list, n) -> {
        StringBuilder b = new StringBuilder();
        for (CaptureItem i : CaptureSections.build(list, x -> x == now, x -> false, 0, n[1],
            new CaptureSections.Earlier(n[0], n[2] == 1, true, List.of("q.example", "r.example"), List.of()), Map.of(), plainChoice))
          if (i.type == CaptureItem.TYPE_TILE) b.append(i.uid()).append(i.onlyVideo ? "big" : i.lone ? "card" : "").append(i.showDomain ? "@ " : " ");
        return b.toString().trim();
      };
      check("earlier tile: alone it is the card, a sound too, and names its site",
          shape.apply(List.of(now, was), new int[]{1, 0, 1}).equals("311big 312card@") && shape.apply(List.of(song), new int[]{1, 0, 1}).equals("313card@"));
      check("earlier tile: pictures beside it do not count",
          shape.apply(List.of(was, pic), new int[]{5, 4, 1}).equals("312card@"));
      check("earlier tile: two are tiles, one the limit left of several too, a closed fold has none",
          shape.apply(List.of(now, was, song), new int[]{2, 0, 1}).equals("311big 312@ 313@") && shape.apply(List.of(now, was), new int[]{5, 0, 1}).equals("311big 312@")
          && shape.apply(List.of(now, was), new int[]{1, 0, 0}).equals("311big"));
      check("page's only sound: a tile, never the card",
          !CaptureSections.build(List.of(song), x -> true, x -> false, 0, 0, CaptureSections.Earlier.NONE, Map.of(), plainChoice).get(0).lone);
      CaptureItemDiffCallback d = new CaptureItemDiffCallback();
      CaptureItem half = CaptureItem.tile(was, 1, false, false, false, CaptureChoice.NONE, null), card = CaptureItem.loneTile(was, false, false, CaptureChoice.NONE, null);
      check("earlier tile: a second one landing rebinds it", d.areItemsTheSame(half, card) && !d.areContentsTheSame(half, card) && d.getChangePayload(half, card) == null);
    }
    // Subtitle files named after the video's own file.
    {
      String d = "https://cdn.example/Some%20Film/";
      BrowserDownloadEntity film = e(301, "video/mp4", "Some Film", P), other = e(302, "video/mp4", "Trailer", P);
      film.url = d + "Some%20Film.mp4"; other.url = d + "Trailer.mp4";
      BrowserDownloadEntity de = track(303, P, "de"), far = track(304, P, "en"), plain = track(305, P, null);
      de.url = "http://CDN.example/Some Film/Some%20Film.de.srt?x=1"; far.url = "https://cdn.example/else/Some%20Film.en.srt"; plain.url = d + "Some%20Film.srt";
      CaptureChoice.Captions c = CaptureChoice.Captions.of(List.of(film, other, de, far, plain));
      check("named captions: the video's own on a page of two; another folder's and one with no language keep their tiles",
          c.ridesWithVideo(de) && !c.ridesWithVideo(far) && !c.ridesWithVideo(plain)
          && c.tracksOf(film).contains(de) && !c.tracksOf(other).contains(de) && c.tracksOf(other).contains(far));
      CaptureChoice.Setting german = new CaptureChoice.Setting(0, true, List.of("de"));
      check("named captions: a tap on its video saves it, on the other not",
          CaptureChoice.of(film, german, c, ORDER).caption == de && CaptureChoice.of(other, german, c, ORDER).caption == null);
      BrowserDownloadEntity webm = e(306, "video/webm", "Some Film", P); webm.url = d + "Some%20Film.webm";
      CaptureChoice.Captions formats = CaptureChoice.Captions.of(List.of(film, webm, other, de));
      check("named captions: one film in two formats, a track of each",
          formats.ridesWithVideo(de) && formats.tracksOf(film).contains(de) && formats.tracksOf(webm).contains(de) && !formats.tracksOf(other).contains(de));
      check("named captions: the language of a file name",
          "pt-BR".equals(SubtitleNames.language(d + "Film.pt_br.srt")) && "es-419".equals(SubtitleNames.language(d + "Film.es-419.vtt"))
          && "en".equals(SubtitleNames.language("https://a.example/subs/en.vtt?t=1")) && SubtitleNames.title("https://a.example/subs/en.vtt") == null
          && "Dr. Who".equals(SubtitleNames.title("https://a.example/Dr.%20Who.fr.srt"))
          && SubtitleNames.language(d + "as-it-is.vtt") == null && SubtitleNames.language(d + "Film.xx.srt") == null
          && SubtitleNames.language(d + "subs.vtt") == null && SubtitleNames.language(d + "Film.S01.srt") == null
          && "pt-BR".equals(SubtitleNames.language(d + "pt-BR.vtt")) && "en".equals(SubtitleNames.language(d + "Film.eng.srt"))
          && SubtitleNames.language(d + "my-film.vtt") == null && SubtitleNames.language(d + "to-do.srt") == null
          && SubtitleNames.language(d + "cat.vtt") == null && SubtitleNames.language(null) == null && SubtitleNames.language(d + "100%.de.srt").equals("de"));
    }
    check("track rides with its page's one video", cap.ridesWithVideo(track(44, P, "en")) && cap.ridesWithVideo(track(44, P, "es")));
    check("a track that names no language keeps its tile", !cap.ridesWithVideo(track(44, P, null)));
    check("track keeps its tile: two videos, no video, no origin", !cap.ridesWithVideo(track(45, Q, "en"))
        && !cap.ridesWithVideo(track(46, "https://r.example/a", "en"))
        && !cap.ridesWithVideo(track(46, null, "en"))
        && !CaptureChoice.Captions.NONE.ridesWithVideo(track(44, P, "en")));
    check("only tracks ride", !cap.ridesWithVideo(one) && !cap.ridesWithVideo(e(47, "image/png", "i", P)));
    // what the view model does: drop the riding tracks, then build
    BrowserDownloadEntity sQ = e(48, "text/vtt", "s2", Q); sQ.name = "B [en].vtt";
    List<BrowserDownloadEntity> tabJ = List.of(e(1, "video/mp4", "v1", P), subEn, e(5, "image/png", "i1", P), q1, q2, sQ);
    CaptureChoice.Captions capJ = CaptureChoice.Captions.of(tabJ);
    List<BrowserDownloadEntity> shownJ = tabJ.stream().filter(t -> !capJ.ridesWithVideo(t)).toList();
    Set<Integer> currentJ = Set.of(1, 13, 5);
    items = CaptureSections.build(shownJ, t -> currentJ.contains(t.getUid()), x -> false, 1, 0,
        earlier(3, true, "firedown.app"), Map.of(), choices(tabJ, new CaptureChoice.Setting(0, true, EN)));
    check("track left to its video, or its own tile: " + shape(items), shape(items).equals("T1c13w H0:1 S5 F3o T41m T42m T48"));
    choice();

    // one label rule per page: any video that states its captions, and every
    // video wears the play mark alone; else all keep the word
    LABELS = true;
    items = CaptureSections.build(shownJ, t -> true, x -> false, 1, 0, CaptureSections.Earlier.NONE, Map.of(), choices(tabJ, new CaptureChoice.Setting(0, true, EN)));
    check("labels: captions stated, the mark alone on all: " + shape(items), shape(items).equals("T1c13 H0:1 S5 T41m T42m T48"));
    items = CaptureSections.build(shownJ, t -> true, x -> false, 1, 0, CaptureSections.Earlier.NONE, Map.of(), choices(tabJ, CaptureChoice.DEFAULT));
    check("labels: options on one, the mark alone on all: " + shape(items), shape(items).equals("T1 H0:1 S5 T41 T42 T48"));
    items = CaptureSections.build(List.of(q1, q2), t -> true, x -> false, 0, 0, CaptureSections.Earlier.NONE, Map.of(), choices(List.of(q1, q2), CaptureChoice.DEFAULT));
    check("labels: nothing to choose, the word on all: " + shape(items), shape(items).equals("T41v T42v"));
    LABELS = false;

    // diff: a mark-only change is a payload; a presentation change is not
    CaptureItemDiffCallback diff = new CaptureItemDiffCallback();
    BrowserDownloadEntity x = e(30, "video/mp4", "v", P);
    CaptureItem a0 = CaptureItem.tile(x, 0, false, false, false, CaptureChoice.NONE, null);
    CaptureItem a1 = CaptureItem.tile(x, 0, false, false, false, CaptureChoice.NONE, prog);
    CaptureItem a2 = CaptureItem.tile(x, 0, true, false, false, CaptureChoice.NONE, null);
    check("same item", diff.areItemsTheSame(a0, a1) && diff.areItemsTheSame(a0, a2));
    check("mark change differs", !diff.areContentsTheSame(a0, a1) && diff.getChangePayload(a0, a1) == CaptureItemDiffCallback.PAYLOAD_MARK);
    check("presentation change no payload", !diff.areContentsTheSame(a0, a2) && diff.getChangePayload(a0, a2) == null);
    // a second video landing un-spans the first: a full rebind, not a mark payload
    CaptureItem aw = CaptureItem.tile(x, 0, false, true, false, CaptureChoice.NONE, null);
    check("only-video change rebinds", diff.areItemsTheSame(a0, aw) && !diff.areContentsTheSame(a0, aw) && diff.getChangePayload(a0, aw) == null);
    // the setting changed: the tile states something else, a full rebind
    BrowserDownloadEntity lad = ladder(50, P, 1080, 720);
    CaptureItem q0 = CaptureItem.tile(lad, 0, false, false, false, pick(lad, 0), null), q7 = CaptureItem.tile(lad, 0, false, false, false, pick(lad, 720), null);
    check("choice change rebinds, the same choice does not", !diff.areContentsTheSame(q0, q7) && diff.getChangePayload(q0, q7) == null
        && diff.areContentsTheSame(q0, CaptureItem.tile(lad, 0, false, false, false, pick(lad, 0), null)));
    check("headers by group", diff.areItemsTheSame(CaptureItem.header(0, 3), CaptureItem.header(0, 4))
        && !diff.areItemsTheSame(CaptureItem.header(0, 3), CaptureItem.header(1, 3))
        && !diff.areContentsTheSame(CaptureItem.header(0, 3), CaptureItem.header(0, 4)));
    check("tile vs square never same", !diff.areItemsTheSame(a0, CaptureItem.square(x, 0, null)));
    CaptureItem f0 = CaptureItem.fold(3, false, true, List.of("a"), List.of(x)), f1 = CaptureItem.fold(3, true, true, List.of("a"), List.of(x));
    check("fold same", diff.areContentsTheSame(f0, CaptureItem.fold(3, false, true, List.of("a"), List.of(x))));
    check("fold open rebinds", diff.areItemsTheSame(f0, f1) && !diff.areContentsTheSame(f0, f1) && diff.getChangePayload(f0, f1) == null);
    check("fold count, sites, preview rebind", !diff.areContentsTheSame(f0, CaptureItem.fold(4, false, true, List.of("a"), List.of(x)))
        && !diff.areContentsTheSame(f0, CaptureItem.fold(3, false, true, List.of("a", "b"), List.of(x)))
        && !diff.areContentsTheSame(f0, CaptureItem.fold(3, false, true, List.of("a"), List.of(e(31, "video/mp4", "w", P)))));
    // a heading becoming a toggle (the page's first capture lands) is a rebind
    CaptureItem fh = CaptureItem.fold(3, true, false, List.of("a"), List.of(x));
    check("fold heading -> toggle rebinds", diff.areItemsTheSame(fh, f1) && !diff.areContentsTheSame(fh, f1));

    // ── CaptureFacts: the quality a tap downloads and the size beside it ──
    Comparator<StreamEntity> byHeight = (p, q) -> Integer.compare(q.height, p.height);
    BrowserDownloadEntity ladder = e(40, "video/mp4", "v", P);
    StreamEntity r360 = new StreamEntity("360p", 640, 360), r1080 = new StreamEntity("1080p", 1920, 1080),
        r720 = new StreamEntity("720p", 1280, 720);
    ladder.streams.addAll(List.of(r360, r1080, r720));
    check("facts: the quality is the rendition a tap downloads (the best)",
        "1080p".equals(CaptureFacts.quality(ladder, byHeight)) && CaptureFacts.defaultVariant(ladder, byHeight) == r1080);
    check("facts: the entity's list is left in its order", ladder.streams.get(0) == r360);
    BrowserDownloadEntity single = e(41, "video/mp4", "v", P);
    single.tags.add(new MediaTagEntity(MediaTagEntity.TYPE_QUALITY, "720p"));
    check("facts: no streams -> the quality tag", "720p".equals(CaptureFacts.quality(single, byHeight)));
    BrowserDownloadEntity audioOnly = e(42, "video/mp4", "v", P);
    StreamEntity ao = new StreamEntity("44.1 kHz", 0, 0); ao.audioOnly = true; audioOnly.streams.add(ao);
    check("facts: an audio-only rendition names no video quality", CaptureFacts.quality(audioOnly, byHeight) == null);

    // size: the rendition's exact size, else the capture's length, else bitrate x duration
    ladder.durationUs = 60_000_000L;
    r1080.bitrate = 2_000_000;
    CaptureFacts.Size est = CaptureFacts.size(ladder, byHeight);
    check("facts: bitrate x duration is an ESTIMATE (2 Mbit/s x 60 s = 15 MB)",
        est != null && est.estimate && est.bytes == 15_000_000L);
    ladder.fileLength = 99_000_000L;
    CaptureFacts.Size len = CaptureFacts.size(ladder, byHeight);
    check("facts: the capture's own length beats an estimate, and is exact",
        len != null && !len.estimate && len.bytes == 99_000_000L);
    r1080.size = 48_234_567L;
    CaptureFacts.Size exact = CaptureFacts.size(ladder, byHeight);
    check("facts: the rendition's stated size beats both", exact != null && !exact.estimate && exact.bytes == 48_234_567L);
    check("facts: a rendition with neither size nor bitrate has no size",
        CaptureFacts.variantSize(r720, ladder.durationUs) == null && CaptureFacts.size(e(43, "video/mp4", "v", P), byHeight) == null);
    r720.bitrate = 1_000_000;
    check("facts: no duration, no estimate", CaptureFacts.variantSize(r720, 0) == null
        && CaptureFacts.variantSize(r720, 8_000_000L).bytes == 1_000_000L);

    // a download row's resolution as the picker's label (its short side:
    // a portrait 720x1280 clip is 720p, as YouTube names it)
    check("facts: resolution -> quality", "720p".equals(CaptureFacts.qualityOfResolution("1280x720"))
        && "720p".equals(CaptureFacts.qualityOfResolution("720x1280")));
    check("facts: not a resolution -> null", CaptureFacts.qualityOfResolution(null) == null
        && CaptureFacts.qualityOfResolution("720p") == null && CaptureFacts.qualityOfResolution("x720") == null
        && CaptureFacts.qualityOfResolution("1280x") == null && CaptureFacts.qualityOfResolution("0x720") == null);

    // the picker names the codec only where the ladder mixes families
    StreamEntity c1 = new StreamEntity("2160p", 3840, 2160), c2 = new StreamEntity("1080p", 1920, 1080),
        c3 = new StreamEntity("720p", 1280, 720);
    c1.videoCodec = "av01.0.12M.08"; c2.videoCodec = "avc1.640028"; c3.videoCodec = "avc1.4d401f";
    check("facts: AV1 above H.264 is a mixed ladder", CaptureFacts.mixedVideoCodecs(List.of(c1, c2, c3)));
    check("facts: one family with different profiles is not", !CaptureFacts.mixedVideoCodecs(List.of(c2, c3)));
    StreamEntity aud = new StreamEntity("audio", 0, 0); aud.audioOnly = true; aud.videoCodec = "mp4a";
    check("facts: an audio-only rung never makes a ladder mixed", !CaptureFacts.mixedVideoCodecs(List.of(c2, aud)));
    check("facts: codec family", "av01".equals(CaptureFacts.codecFamily("av01.0.08M.08"))
        && "h264".equals(CaptureFacts.codecFamily("h264")) && CaptureFacts.codecFamily(" ") == null);

    // a download mark carries the row's resolution (the PICKED quality)
    CaptureDownloadState picked = row("v720", Download.PROGRESS, 40, false, 0); picked.resolution = "1280x720";
    CaptureMark pm = CaptureSections.marksByUrl(List.of(picked)).get("v720");
    check("mark: carries the download row's resolution", pm != null && "1280x720".equals(pm.resolution));
    check("mark: resolution is part of its value", !pm.equals(CaptureMark.fromRow(Download.PROGRESS, 40, false, 0))
        && pm.equals(CaptureMark.fromRow(Download.PROGRESS, 40, false, 0, "1280x720"))
        && CaptureMark.fromRow(Download.PROGRESS, 40, false, 0, "").resolution == null);

    CaptureMark zero = CaptureMark.fromRow(Download.PROGRESS, 0, false, 0), some = CaptureMark.fromRow(Download.PROGRESS, 3, false, 0),
        queued = CaptureMark.fromRow(Download.QUEUED, 0, false, 0), liveMark = CaptureMark.fromRow(Download.PROGRESS, 0, true, 0),
        muxing = CaptureMark.fromRow(Download.PROGRESS, Download.PROCESSING_PROGRESS, false, 0), done = CaptureMark.fromRow(Download.FINISHED, 100, false, 0);
    check("replace: stopped only once it says how far it is", CaptureMark.canBeReplaced(some) && CaptureMark.canBeReplaced(queued) && !CaptureMark.canBeReplaced(zero));
    check("replace: offered from the start", CaptureMark.mayBeReplaced(zero) && CaptureMark.mayBeReplaced(some) && CaptureMark.mayBeReplaced(queued));
    check("replace: never a live stream, one finishing, or none", !CaptureMark.canBeReplaced(liveMark) && !CaptureMark.mayBeReplaced(liveMark)
        && !CaptureMark.canBeReplaced(muxing) && !CaptureMark.mayBeReplaced(muxing) && !CaptureMark.mayBeReplaced(done) && !CaptureMark.mayBeReplaced(null) && !CaptureMark.canBeReplaced(null));

    renditions(byHeight);
    pageNames();
    seenAgain();

    System.out.println(pass + " passed, " + fail + " failed");
    if (fail > 0) System.exit(1);
  }
}
