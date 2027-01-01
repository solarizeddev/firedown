// Instagram parser — split verbatim out of the former parser-background.js.
// Also exports sendInstagramItem + the media-item walk helpers for the
// Threads parser (same backend, same item shape — see threads.js).
import { log, tryParseJson, isOwnRequest, markOwnRequest, sendVariants, sendNative, cacheTabUrl, ensureTabId, registerSpaHandler, readFilteredBody, decodeHtmlEntities, markSent, alreadySentUnder, tabClaims, tabOfDetails, tabUrls } from './common.js';
import { tabCache } from '../tab-state.js';

const QUEUE_MAX_LENGTH = 256;

const COOKIE_CACHE_KEY = "instagram_cookie_cache";
const COOKIE_CACHE_TTL = 5 * 60 * 1000;
// ============================================================================
// Instagram queue — holds requests waiting for cookies
// ============================================================================

const instagramQueue = new Map();

// Keyed "<tab>|<shortcode>": a shortcode queued for one tab must not swallow
// the same shortcode queued by another.
function addToInstagramQueue(details) {
    const key = `${tabOfDetails(details)}|${details.shortcode}`;
    if (instagramQueue.has(key)) {
        log("QUEUE", `Already queued: ${key}`);
        return;
    }
    if (instagramQueue.size >= QUEUE_MAX_LENGTH) {
        const firstKey = instagramQueue.keys().next().value;
        instagramQueue.delete(firstKey);
        log("QUEUE", `Queue full, removed oldest: ${firstKey}`);
    }
    instagramQueue.set(key, details);
    log("QUEUE", `Added to queue: ${key}`, { queueSize: instagramQueue.size });
}

// ============================================================================
// Instagram — helpers
// ============================================================================

const INSTAGRAM_HEADERS = {
    "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36",
    "X-Requested-With": "XMLHttpRequest",
    "Origin": "https://www.instagram.com",
    "Referer": "https://www.instagram.com",
    "Accept-Language": "en-us,en;q=0.5",
    "Accept-Encoding": "gzip, deflate, br",
    "Accept": "*/*"
};

function getInstagramThumbnail(item) {
    // API v1 shape: image_versions2.candidates[] sorted by width
    const candidates = item?.image_versions2?.candidates;
    if (Array.isArray(candidates) && candidates.length > 0) {
        return [...candidates].sort((a, b) => (b.width || 0) - (a.width || 0))[0].url;
    }

    // GraphQL shapes
    if (item?.display_url) return item.display_url;
    if (item?.thumbnail_src) return item.thumbnail_src;
    if (item?.thumbnail_url) return item.thumbnail_url;

    // Clips/reels cover frame
    if (item?.media_cropping_info?.thumbnails?.[0]?.url) return item.media_cropping_info.thumbnails[0].url;

    // Profile pic of the owner as last resort for stories
    if (item?.user?.profile_pic_url) return item.user.profile_pic_url;

    return null;
}

async function getInstagramCookies() {
    try {
        const cached = await browser.storage.local.get(COOKIE_CACHE_KEY);
        if (cached[COOKIE_CACHE_KEY]) {
            const { value, timestamp } = cached[COOKIE_CACHE_KEY];
            if (Date.now() - timestamp < COOKIE_CACHE_TTL) return value;
        }

        const cookies = await browser.cookies.getAll({ domain: ".instagram.com" });
        if (cookies.length === 0) return null;

        const cookieString = cookies.map(c => `${c.name}=${c.value}`).join("; ");
        await browser.storage.local.set({
            [COOKIE_CACHE_KEY]: { value: cookieString, timestamp: Date.now() }
        });

        log("INSTAGRAM", `Cached ${cookies.length} cookies`);
        return cookieString;
    } catch (e) {
        log("INSTAGRAM", `Failed to get cookies`, e.message);
        return null;
    }
}

async function fetchInstagramGraphQL(shortcode, cookieString) {
    const graphqlUrl = `https://www.instagram.com/graphql/query/?doc_id=8845758582119845&variables=${encodeURIComponent(JSON.stringify({ shortcode }))}`;
    markOwnRequest(graphqlUrl);

    // Bounded: a stalled response otherwise holds the pendingShortcodes claim
    // for Necko's whole response timeout (minutes).
    const response = await fetch(graphqlUrl, {
        method: "GET",
        headers: new Headers({ ...INSTAGRAM_HEADERS, "Cookie": cookieString }),
        signal: AbortSignal.timeout(IG_FETCH_TIMEOUT_MS)
    });

    return tryParseJson(await response.text());
}

// ============================================================================
// Instagram — video extraction from different response shapes
// ============================================================================

// Instagram/Threads video_versions quality tiers. `type` is the only thing that
// distinguishes renditions on lean items (Threads logged-out: each version is
// just {type, url} — no width/height/bitrate). Lower type = higher quality; the
// best tier is the source rendition, so it carries the item's original_*.
const IG_QUALITY_TIER = { 101: "High", 102: "Medium", 103: "Low", 104: "Lowest" };

/**
 * Build sendVariants() variants from an IG/Threads video_versions array.
 * Prefers each rendition's own width/height; for lean items that ship only a
 * `type`, the best tier gets the item's real original_* resolution and the
 * lower tiers get a quality-name label, so the picker rows are distinct instead
 * of all blank or all showing the same source resolution.
 */
function buildInstagramVariants(videoVersions, ow, oh) {
    // Threads commonly lists the SAME progressive URL several times under
    // different `type` ids (101/102/103) — verified by HAR to be byte-identical
    // URLs, i.e. NOT distinct renditions (Threads ships one progressive file
    // with no per-rendition dimensions). Dedup by URL so the picker shows one
    // row per actual file instead of N identical ones. When a post genuinely
    // does carry distinct URLs per type, they survive and are labelled by tier.
    const seenUrl = new Set();
    const versions = [];
    for (const v of videoVersions) {
        if (!v || typeof v.url !== "string" || seenUrl.has(v.url)) continue;
        seenUrl.add(v.url);
        versions.push(v);
    }
    let bestType = Infinity;
    for (const vv of versions) {
        if (typeof vv?.type === "number" && vv.type < bestType) bestType = vv.type;
    }
    return versions.map(v => {
        const variant = { url: v.url };
        if (v.width && v.height) {
            variant.width = v.width;
            variant.height = v.height;
        } else if (typeof v.type === "number" && v.type === bestType && ow && oh) {
            variant.width = ow;
            variant.height = oh;
        } else if (typeof v.type === "number") {
            variant.label = IG_QUALITY_TIER[v.type] || ("Quality " + v.type);
        }
        return variant;
    });
}

// ============================================================================
// Instagram — inline DASH manifest (video_dash_manifest)
// ============================================================================
// Meta's DASH is SegmentBase: each Representation is ONE
// whole-track fbcdn .mp4 BaseURL byte-range-fetched by the player — so a
// rendition downloads as a plain video+audio URL pair muxed natively by
// FFmpegMergeStrategy, no manifest handed to ffmpeg. This is not only the
// quality ladder (the progressive video_versions usually collapse to a single
// baseline file): on dash-eligible clips the "progressive" URL IS the DASH
// video-only track — HAR-verified: identical path to the avc1 Representation's
// BaseURL, 844-byte single-track init, and the live player range-fetches that
// very URL as its video track while pulling audio from a separate file. A
// progressive-only capture of those is a SILENT download, so when a manifest
// parses, the same-path progressive rows are dropped (see
// buildInstagramItemVariants).

const MPD_DURATION_RE = /mediaPresentationDuration="PT(?:(\d+)H)?(?:(\d+)M)?(?:([\d.]+)S)?"/;
const MPD_REPRESENTATION_RE = /<Representation\b([^>]*)>([\s\S]*?)<\/Representation>/g;
const MPD_ATTR_RE = /([\w:-]+)="([^"]*)"/g;

function parseMpdDurationMs(mpd) {
    const m = mpd.match(MPD_DURATION_RE);
    if (!m) return 0;
    const hours = parseInt(m[1] || "0", 10);
    const minutes = parseInt(m[2] || "0", 10);
    const seconds = parseFloat(m[3] || "0");
    const ms = Math.round(((hours * 60 + minutes) * 60 + seconds) * 1000);
    return Number.isFinite(ms) && ms > 0 ? ms : 0;
}

/**
 * Minimal reader for Meta's machine-generated MPD (regex on Representation
 * blocks — deliberately not a general XML parser: the manifest is one shape,
 * and this stays runnable under node for the HAR-replay tests). Returns
 * { videos: [{url,width,height,bandwidth}] height-desc, audio: {url,bandwidth}
 * | null, durationMs }. BaseURLs are XML-escaped (&amp;) — decoded here.
 */
function parseInstagramDashManifest(mpd) {
    const videos = [];
    let audio = null;
    let m;
    MPD_REPRESENTATION_RE.lastIndex = 0;
    while ((m = MPD_REPRESENTATION_RE.exec(mpd)) !== null) {
        const attrs = {};
        let a;
        MPD_ATTR_RE.lastIndex = 0;
        while ((a = MPD_ATTR_RE.exec(m[1])) !== null) attrs[a[1]] = a[2];

        const base = m[2].match(/<BaseURL>([\s\S]*?)<\/BaseURL>/);
        if (!base) continue;
        const url = decodeHtmlEntities(base[1].trim());
        if (!/^https?:\/\//.test(url)) continue;

        const mime = attrs.mimeType || "";
        const codecs = attrs.codecs || "";
        const bandwidth = parseInt(attrs.bandwidth || "0", 10) || 0;

        if (mime.startsWith("audio/") || (!mime && /^(mp4a|opus|ec-3|ac-3)/i.test(codecs))) {
            // Best (highest-bandwidth) audio rendition wins
            if (!audio || bandwidth > audio.bandwidth) {
                audio = { url, bandwidth };
            }
        } else if (mime.startsWith("video/") || attrs.width) {
            videos.push({
                url,
                width: parseInt(attrs.width || "0", 10) || 0,
                height: parseInt(attrs.height || "0", 10) || 0,
                bandwidth
            });
        }
    }
    videos.sort((a, b) => (b.height - a.height) || (b.bandwidth - a.bandwidth));
    return { videos, audio, durationMs: parseMpdDurationMs(mpd) };
}

/** URL identity without the (rotating, signed) query string. */
function urlPath(u) {
    return typeof u === "string" ? u.split("?")[0] : "";
}

/**
 * tryParseJson with anti-hijack-prefix tolerance. Meta prepends junk to JSON
 * bodies ("for (;;);" today; "while(1);" and variants have shipped on other
 * Meta surfaces) — when the whole-string parse fails, retry from the first
 * JSON delimiter instead of pattern-matching the prefix of the day.
 */
function tolerantParseJson(str) {
    const parsed = tryParseJson(str);
    if (parsed) return parsed;
    const obj = str.indexOf("{");
    const arr = str.indexOf("[");
    const start = (obj < 0) ? arr : (arr < 0 ? obj : Math.min(obj, arr));
    if (start > 0) return tryParseJson(str.slice(start));
    return null;
}

/**
 * Full variant list for one media item: DASH renditions (each a video URL +
 * the best audio URL, merged at download) when a manifest is present and
 * parses, plus any progressive video_versions that are genuinely distinct
 * files. Progressive rows whose PATH matches a DASH video rendition are the
 * video-only track itself (a silent download — see the section comment) and
 * are dropped; so are height-duplicates of a DASH rendition. With no or an
 * unparseable manifest this reduces exactly to the old progressive-only list.
 * Returns { variants, durationMs } — durationMs from the MPD, a fallback for
 * items that carry no video_duration (the lean xig_polaris_media shape).
 */
function buildInstagramItemVariants(item) {
    let progressive = Array.isArray(item.video_versions) && item.video_versions.length > 0
        ? buildInstagramVariants(item.video_versions, item.original_width || 0, item.original_height || 0)
        : [];

    // Old web-GraphQL node shape: a single `video_url` string + `dimensions`
    // (no video_versions array). parseInstagramQuery reads it under its two
    // known wrappers; building it here as well lets the shape WALK emit it
    // from any wrapper (see isInstagramMediaItem).
    if (progressive.length === 0 && typeof item.video_url === "string" && /^https?:\/\//.test(item.video_url)) {
        progressive = [{
            url: item.video_url,
            width: item.dimensions?.width || item.original_width || 0,
            height: item.dimensions?.height || item.original_height || 0
        }];
    }

    // api-v1 items carry the MPD at top level; GraphQL nodes nest it under
    // dash_info.
    const mpd = item.video_dash_manifest || item.dash_info?.video_dash_manifest;
    if (typeof mpd !== "string" || mpd.indexOf("<MPD") === -1) {
        return { variants: progressive, durationMs: 0 };
    }

    const dash = parseInstagramDashManifest(mpd);
    if (dash.videos.length === 0) {
        return { variants: progressive, durationMs: dash.durationMs };
    }

    const variants = dash.videos.map(v => {
        const variant = { url: v.url, width: v.width, height: v.height };
        if (dash.audio) variant.audioUrl = dash.audio.url;
        // Both tracks' bandwidth: with the MPD's duration it is the size
        // estimate the quality picker shows.
        const bitrate = (v.bandwidth || 0) + (dash.audio?.bandwidth || 0);
        if (bitrate > 0) variant.bitrate = bitrate;
        return variant;
    });

    const dashPaths = new Set(dash.videos.map(v => urlPath(v.url)));
    const dashHeights = new Set(dash.videos.map(v => v.height));
    for (const p of progressive) {
        if (dashPaths.has(urlPath(p.url))) continue;         // the video-only track
        if (p.height && dashHeights.has(p.height)) continue; // quality already covered
        variants.push(p);
    }

    log("IG-DASH", `manifest: ${dash.videos.length} video rendition(s), audio=${!!dash.audio}, +${variants.length - dash.videos.length} progressive, duration=${dash.durationMs}ms`);
    return { variants, durationMs: dash.durationMs };
}

/**
 * Extract and send videos from an Instagram media API item.
 * Returns the number of sendVariants emits (0 = the item carried no video),
 * so callers can decide whether a fallback extraction is still needed.
 */
/** Whether the request belongs to the page of the post {@code code} (/p/, /reel/, /reels/, /tv/). */
const IG_POST_RE = /^https?:\/\/[^/]*instagram\.com\/(?:[^/?#]+\/)?(?:p|reels?|tv)\/([A-Za-z0-9_-]+)/;

function urlIsPost(url, code) {
    const m = IG_POST_RE.exec(url || "");
    return !!m && m[1] === code;
}

// The request's page, or the tab's newest address: a post opened from a
// profile grid is an in-app navigation, and the body carrying it can belong to
// the profile's document.
function pageIsPost(details, code) {
    const page = details.type === "main_frame" ? details.url : (details.documentUrl || details.originUrl || "");
    if (urlIsPost(page, code)) return true;
    let newest = null;
    let newestTs = -1;
    for (const [url, ts] of tabUrls(tabOfDetails(details))) {
        if (ts >= newestTs) { newest = url; newestTs = ts; }
    }
    return urlIsPost(newest, code);
}

// A carousel's picture slides seen while the tab was not on the post (the
// profile grid's data): sent when the tab opens that post.
function igPendingPictures(tabId) {
    return tabCache(tabId, "ig-pending-pictures", 64, 10 * 60 * 1000);
}

function sendPendingPictures(tabId, code) {
    const pending = igPendingPictures(tabId);
    const p = pending.get(code);
    if (!p) return;
    pending.delete(code);
    const details = { tabId, _resolvedTabId: tabId, requestId: p.requestId };
    let n = 0;
    for (const media of p.slides) {
        if (sendInstagramPicture(details, media, p.origin, p.author, p.caption)) n++;
    }
    log("IG-ITEM", `Sent ${n} carousel picture(s) on opening the post`, { code, tabId });
}

/**
 * A carousel's picture slide as an image capture: its largest candidate,
 * named like the post's videos (the author, the caption). Once per (tab,
 * slide). The page's own <img> of the same slide is a smaller copy the
 * native picture hash folds into this one.
 */
function sendInstagramPicture(details, media, origin, author, caption) {
    const url = getInstagramThumbnail(media);
    if (!url || !/^https?:/.test(url)) {
        log("IG-ITEM", `Carousel picture with no picture URL`, { keys: Object.keys(media || {}).slice(0, 40) });
        return false;
    }
    const slide = media.pk || media.id || urlPath(url);
    if (!igPictureClaims(tabOfDetails(details)).claim(slide)) return false;
    const message = { url, type: "image", origin, tabId: tabOfDetails(details), request: details.requestId };
    if (author) message.name = author;
    if (caption) message.description = caption;
    log("IG-ITEM", `Sending carousel picture`, { slide, url: url.slice(0, 80) });
    // The post is captured: no fallback fetch for it.
    markSent(`${origin}#${slide}`, tabOfDetails(details));
    sendNative(message);
    return true;
}

function igPictureClaims(tabId) {
    return tabClaims(tabId, "ig-picture", 10 * 60 * 1000, 512);
}

function sendInstagramItem(details, item, originOverride) {
    // Field fallbacks span the two item families: api-v1/mobile (caption.text,
    // user.username, code) and old web-GraphQL nodes (edge_media_to_caption,
    // owner.username, shortcode). A code-less item still gets a stable origin
    // from its pk/id — origins are identity, not URLs to fetch.
    const videoText = item.caption?.text
        || item.edge_media_to_caption?.edges?.[0]?.node?.text || "";
    const author = item.user?.username || item.owner?.username || null;
    const code = item.code || item.shortcode;
    const origin = originOverride
        || `https://www.instagram.com/p/${code || item.pk || item.id}`;
    const img = getInstagramThumbnail(item);
    const duration = Math.round((item.video_duration || 0) * 1000);

    log("IG-ITEM", `sendInstagramItem called`, {
        code,
        author,
        origin,
        mediaType: item.media_type,
        hasVideoVersions: !!item.video_versions,
        videoVersionsCount: item.video_versions?.length || 0,
        hasCarousel: !!item.carousel_media,
        carouselCount: item.carousel_media?.length || 0,
        hasImg: !!img,
        imgSource: img ? (
            item?.image_versions2?.candidates?.length ? "image_versions2" :
            item?.display_url ? "display_url" :
            item?.thumbnail_src ? "thumbnail_src" :
            item?.thumbnail_url ? "thumbnail_url" :
            "other"
        ) : "none",
        duration
    });

    let sent = 0;

    const main = buildInstagramItemVariants(item);
    if (main.variants.length > 0) {
        log("IG-ITEM", `Sending ${main.variants.length} video variant(s)`, { code, firstUrl: main.variants[0]?.url?.slice(0, 80) });
        sendVariants(details, {
            variants: main.variants, origin, description: videoText, img, name: author,
            // The lean SSR item shape carries no video_duration — the MPD's
            // mediaPresentationDuration fills it in.
            duration: duration || main.durationMs
        });
        sent++;
    }

    if (item.carousel_media) {
        let carouselVideos = 0;
        // A picture slide is listed only on the post's own page: a feed's
        // carousels would put every slide of every post in the sheet. The page
        // shows one slide at a time, so the rest were listed only once swiped to.
        const pictures = !!code && pageIsPost(details, code);
        let carouselPictures = 0;
        const parked = [];
        for (const media of item.carousel_media) {
            const cv = buildInstagramItemVariants(media);
            if (cv.variants.length === 0) {
                if (!pictures) {
                    parked.push(media);
                } else if (sendInstagramPicture(details, media, origin, author, videoText)) {
                    carouselPictures++;
                    sent++;
                }
                continue;
            }
            carouselVideos++;
            const mediaImg = getInstagramThumbnail(media) || img;
            const mediaDuration = Math.round((media.video_duration || 0) * 1000);
            sendVariants(details, {
                variants: cv.variants, origin, description: videoText, img: mediaImg, name: author,
                duration: mediaDuration || cv.durationMs,
                // Per-CLIP dedup key: carousel slides all share the post's
                // origin, and sendVariants' origin-dedup dropped every video
                // after the first (HAR-verified: a 20-slide carousel with two
                // videos emitted one). The slide's pk is stable across
                // re-reads (the signed URL rotates, so it dedups a refresh
                // where the raw URL wouldn't); the URL path is the fallback.
                dedupKey: `${origin}#${media.pk || media.id || urlPath(cv.variants[0].url)}`
            });
            sent++;
        }
        if (parked.length > 0 && code && tabOfDetails(details) >= 0) {
            igPendingPictures(tabOfDetails(details)).set(code, {
                slides: parked, origin, author, caption: videoText, requestId: details.requestId,
            });
        }
        log("IG-ITEM", `Carousel: ${carouselVideos} video(s), ${carouselPictures} picture(s) in ${item.carousel_media.length} slides`, { code, parked: parked.length });
    }

    if (sent === 0) {
        log("IG-ITEM", `Item has no downloadable video — nothing to send`, { code, mediaType: item.media_type });
    }

    return sent;
}

// ============================================================================
// Instagram/Threads media-item deep walk — shared by the Instagram SSR doc
// filter (below) and the Threads doc/API filters (threads.js imports these).
// Meta Relay payloads nest the item deep (require[..].__bbox.require[..]
// .__bbox.result.data… puts video_versions at depth ~15-22), so the caps are
// generous on purpose: a cap of 14 bails two levels short of the item.
// ============================================================================

function isInstagramMediaItem(obj) {
    if (!obj || typeof obj !== "object") return false;
    if (Array.isArray(obj.video_versions) && obj.video_versions.length > 0) return true;
    // An item can be DASH-only (video_dash_manifest with no video_versions)
    if (typeof obj.video_dash_manifest === "string" && obj.video_dash_manifest.indexOf("<MPD") !== -1) {
        return true;
    }
    // Old web-GraphQL node shape: a bare video_url string (+ dimensions/
    // shortcode). Historically reachable only through parseInstagramQuery's
    // two hardcoded wrappers — matching the SHAPE here frees it from wrapper
    // churn like every other item form.
    if (typeof obj.video_url === "string" && /^https?:\/\//.test(obj.video_url)) return true;
    if (Array.isArray(obj.carousel_media)
        && obj.carousel_media.some(m =>
            (Array.isArray(m?.video_versions) && m.video_versions.length > 0)
            || (typeof m?.video_dash_manifest === "string" && m.video_dash_manifest.indexOf("<MPD") !== -1))) {
        return true;
    }
    // A carousel of pictures only: its slides are listed on its own page.
    if (Array.isArray(obj.carousel_media) && (obj.code || obj.shortcode)
        && obj.carousel_media.some(m => m?.image_versions2?.candidates?.length > 0)) {
        return true;
    }
    return false;
}

function walkInstagramMediaItems(node, onItem, depth, seen, counter) {
    if (!node || typeof node !== "object" || depth > 40) return;
    if (counter.visited++ > 50000) return;
    if (seen.has(node)) return;
    seen.add(node);
    const matched = isInstagramMediaItem(node);
    if (matched) onItem(node);
    if (Array.isArray(node)) {
        for (const v of node) walkInstagramMediaItems(v, onItem, depth + 1, seen, counter);
    } else {
        for (const k in node) {
            // A matched item's carousel slides are emitted BY the item
            // (sendInstagramItem's carousel loop, per-slide dedupKey) — don't
            // also collect them as standalone items, which would double-emit
            // every slide under a second identity.
            if (matched && k === "carousel_media") continue;
            walkInstagramMediaItems(node[k], onItem, depth + 1, seen, counter);
        }
    }
}

// The same item is often inlined several times — a canonical record (user +
// caption + duration + thumbnails) and lean Relay fragments carrying only
// video_versions. Keep the richest candidate per code so metadata isn't lost
// to a lean copy.
function instagramItemRichness(item) {
    let score = 0;
    if (item?.user?.username || item?.owner?.username) score += 2;
    if (item?.caption?.text || item?.edge_media_to_caption?.edges?.length) score += 1;
    if (item?.video_duration) score += 1;
    if (item?.image_versions2?.candidates?.length) score += 1;
    if (Array.isArray(item?.carousel_media) && item.carousel_media.length) score += 1;
    return score;
}

// Stable identity for folding duplicate inlines of one clip. pk (the media
// id) is the canonical key — the rich record and the lean Relay fragments of
// the SAME clip all carry it, so richness folding works even when only one
// copy has the code. code/shortcode are the fallbacks (old GraphQL nodes);
// an item with none of these is dropped (nothing to key or attribute it by).
function instagramItemKey(item) {
    return item.pk || item.id || item.code || item.shortcode || null;
}

// Walk one parsed JSON value, folding every video item into bestByCode keyed
// on the item identity, keeping the richest record per clip.
function collectInstagramMediaItems(parsed, bestByCode) {
    walkInstagramMediaItems(parsed, (item) => {
        const key = instagramItemKey(item);
        if (!key) return;
        const prev = bestByCode.get(key);
        if (!prev || instagramItemRichness(item) > instagramItemRichness(prev)) {
            bestByCode.set(key, item);
        }
    }, 0, new WeakSet(), { visited: 0 });
}

/**
 * Shape-based catch-all: walk a whole parsed response for anything that IS a
 * media item, wherever the wrapper of the day nests it, and emit each. This
 * is the robustness backbone — the item shape (video_versions/carousel_media
 * + code) has been stable across Meta surfaces for years while the wrappers
 * (query names, gating objects, edge nesting) churn every few months; keying
 * on the shape means a renamed query can't lose the video. Runs AFTER the
 * specific handlers on every path: their emits land first (precise
 * metadata/origins win the repository race) and the sentOrigins dedup in
 * sendVariants collapses any overlap, so this can only ADD captures the
 * hand-coded shapes missed. Returns the number of items emitted.
 */
function walkAndSend(details, parsed, label) {
    const bestByCode = new Map();
    collectInstagramMediaItems(parsed, bestByCode);
    for (const item of bestByCode.values()) {
        sendInstagramItem(details, item);
    }
    if (bestByCode.size > 0) {
        log("IG-WALK", `${label}: ${bestByCode.size} media item(s) via shape walk`);
    }
    return bestByCode.size;
}

/**
 * Extract and send videos from an Instagram GraphQL response (the old web
 * GraphQL node shape — video_url + dimensions, NOT the mobile item shape the
 * generic walk matches). Returns the number of emits so callers can fall
 * back to the shape walk when this recognized nothing.
 */
function parseInstagramQuery(details, parsed) {
    let sent = 0;
    const shortcodeMedia = parsed.data?.xdt_shortcode_media;
    if (shortcodeMedia) {
        const code = shortcodeMedia.shortcode;
        const origin = `https://www.instagram.com/p/${code}`;
        const text = shortcodeMedia.edge_media_to_caption?.edges?.[0]?.node?.text || "";
        const img = shortcodeMedia.display_url || shortcodeMedia.thumbnail_src || null;
        const duration = Math.round((shortcodeMedia.video_duration || 0) * 1000);
        const author = shortcodeMedia.owner?.username || null;

        if (shortcodeMedia.__typename === "XDTGraphSidecar") {
            for (const { node } of (shortcodeMedia.edge_sidecar_to_children?.edges || [])) {
                if (node?.__typename !== "XDTGraphVideo") continue;
                const nodeImg = node.display_url || img;
                const nodeDuration = Math.round((node.video_duration || 0) * 1000);
                sendVariants(details, {
                    variants: [{ url: node.video_url, width: node.dimensions?.width || 0, height: node.dimensions?.height || 0 }],
                    origin, description: text, img: nodeImg, name: author, duration: nodeDuration
                });
                sent++;
            }
        } else if (shortcodeMedia.video_url) {
            sendVariants(details, {
                variants: [{ url: shortcodeMedia.video_url, width: shortcodeMedia.dimensions?.width || 0, height: shortcodeMedia.dimensions?.height || 0 }],
                origin, description: text, img, name: author, duration
            });
            sent++;
        }
        return sent;
    }

    const timeline = parsed.data?.user?.edge_owner_to_timeline_media;
    if (timeline?.edges) {
        for (const { node } of timeline.edges) {
            if (node?.__typename !== "GraphVideo" || !node.video_url) continue;
            const code = node.shortcode;
            const origin = `https://www.instagram.com/p/${code}`;
            const text = node.edge_media_to_caption?.edges?.[0]?.node?.text || "";
            const nodeImg = node.display_url || node.thumbnail_src || null;
            const nodeDuration = Math.round((node.video_duration || 0) * 1000);
            const author = node.owner?.username || null;
            sendVariants(details, {
                variants: [{ url: node.video_url, width: node.dimensions?.width || 0, height: node.dimensions?.height || 0 }],
                origin, description: text, img: nodeImg, name: author, duration: nodeDuration
            });
            sent++;
        }
    }
    return sent;
}

// ============================================================================
// Instagram — fetch strategies
// ============================================================================

// In-flight shortcode fetches, keyed "<tab>|<shortcode>" — an in-flight fetch
// for one tab must not skip the same post opened in another.
const pendingShortcodes = new Set();
const IG_FETCH_TIMEOUT_MS = 15_000;

/**
 * Primary entry point for fetching Instagram content by shortcode.
 * Uses GraphQL directly (media API needs numeric ID, not shortcode).
 */
async function fetchInstagramByShortcode(details, shortcode) {
    const pendingKey = `${tabOfDetails(details)}|${shortcode}`;
    if (pendingShortcodes.has(pendingKey)) {
        log("INSTAGRAM", `Already fetching shortcode, skipping`, { shortcode });
        return;
    }

    pendingShortcodes.add(pendingKey);
    log("INSTAGRAM", `Fetching by shortcode`, { shortcode });

    // Everything after the claim runs inside the try: the tab/cookie awaits
    // used to sit before it, so a rejection there (neither rejects today —
    // both helpers catch — but one small change would) left the shortcode
    // claimed for the life of the process and blocked every later fallback
    // for it. The finally is the single release.
    try {
        await ensureTabId(details);
        const cookieString = await getInstagramCookies();

        if (!cookieString) {
            details.shortcode = shortcode;
            addToInstagramQueue(details);
            return;
        }

        const parsed = await fetchInstagramGraphQL(shortcode, cookieString);
        if (parsed) {
            if (parseInstagramQuery(details, parsed) === 0) {
                // Query shape changed but media may still be in there somewhere
                walkAndSend(details, parsed, "shortcode fetch");
            }
        } else {
            log("INSTAGRAM", `GraphQL response failed to parse`);
        }
    } catch (e) {
        log("INSTAGRAM", `Shortcode fetch error`, e.message);
    } finally {
        pendingShortcodes.delete(pendingKey);
        log("INSTAGRAM", `Finished processing shortcode`, { shortcode });
    }
}

// ============================================================================
// Instagram — webRequest listeners (filterResponseData + content script fallback)
// ============================================================================

/**
 * Primary strategy: use filterResponseData to intercept API responses inline.
 * This reads the response as it streams through without replaying the request.
 * Falls back to content script injection if filter fails.
 */

// Deliberately BROAD: all of graphql + the whole
// /api/ REST surface on EVERY instagram.com host, instead of a hand-kept
// endpoint/host list — a new endpoint name (the /api/v1/clips/-of-next-year)
// or a host shuffle (www → i → a future subdomain; `*.instagram.com` also
// matches the bare apex) must not be a capture miss. Over-matching is cheap:
// the filter passes bytes through unmodified and the shape walk ignores
// anything without a video. `/graphql*` covers /graphql, /graphql?…, and
// /graphql/query alike (the path glob matches across the query string).
// NO URL KNOWLEDGE — every XHR/fetch response on any instagram.com host is
// read. History: this list was `/graphql*` + `/api/*`, and HAR 26-09-04
// (logged-out MOBILE `/p/<code>`) showed the item had moved to the Comet
// router, `POST /ajax/route-definition/` (line 2 of its NDJSON body, under a
// `PolarisLoggedOutImmersiveViewerStackedRoot…` preloader), while the DOCUMENT
// carried only a lean "landing page upsell" shape (`video_image`, no
// video_versions). The shape walk found the item at depth 5 the moment it was
// handed the bytes — the miss was the URL gate in front of it, and every
// endpoint rename repeats that class. So the gate is now CONTENT, not path:
// the filter is pass-through, bodies over IG_MAX_BODY_BYTES are dropped
// unread, a body that neither starts like JSON nor carries an item marker is
// skipped before parsing, and the walk no-ops on media-less JSON. Don't
// re-add a path list here.
const IG_API_PATTERNS = [
    "*://*.instagram.com/*"
];

/** Buffering cap for the XHR filter — the largest media-bearing body seen is
 *  a ~300 KB Bloks payload; anything past this is passed through unread. */
const IG_MAX_BODY_BYTES = 8 * 1024 * 1024;

/** Item markers — the keys isInstagramMediaItem matches, quoted as JSON
 *  keys. Used (a) to let a non-JSON-looking body through to the parser, and
 *  (b) to decide whether the string-scan fallback has anything to find. */
const IG_ITEM_MARKER_RE = /"(?:video_versions|video_dash_manifest|video_url)"/;
const IG_ITEM_MARKER_ESCAPED_RE = /\\"(?:video_versions|video_dash_manifest|video_url)\\"/;

function listenerInstagramApiFilter(details) {
    const url = details.url;

    if (isOwnRequest(url)) return {};

    // No per-request log here: the host-wide registration sees EVERY xhr the
    // page makes, including Instagram's /ajax/bz telemetry beacon every ~2 s,
    // and a line per request read as an infinite loop in logcat. Only a body
    // that actually gets parsed logs (onstop below).

    // Create the filter SYNCHRONOUSLY — before any async work
    let filter;
    try {
        filter = browser.webRequest.filterResponseData(details.requestId);
    } catch (e) {
        log("IG-FILTER", `Failed to create filter`, { error: e.message, requestId: details.requestId });
        return {};
    }

    const chunks = [];
    let buffered = 0;
    let oversized = false;

    filter.ondata = (event) => {
        filter.write(event.data);  // Pass through unmodified — always
        if (oversized) return;
        buffered += event.data.byteLength;
        if (buffered > IG_MAX_BODY_BYTES) {
            // Past the cap: keep passing through, stop keeping bytes.
            oversized = true;
            chunks.length = 0;
            return;
        }
        chunks.push(new Uint8Array(event.data));
    };

    filter.onstop = () => {
        filter.close();

        const total = chunks.reduce((acc, c) => acc + c.byteLength, 0);
        if (total === 0) {
            // Empty bodies (beacons, 204s) are silent — see the note at the top.
            if (oversized) {
                log("IG-FILTER", `Body over ${IG_MAX_BODY_BYTES} bytes, passed through unread`, { url: url.slice(0, 80) });
            }
            return;
        }
        log("IG-FILTER", `Response complete`, {
            requestId: details.requestId,
            totalBytes: total,
            chunks: chunks.length,
            url: url.slice(0, 80)
        });

        const combined = new Uint8Array(total);
        let offset = 0;
        for (const chunk of chunks) {
            combined.set(chunk, offset);
            offset += chunk.byteLength;
        }

        let str = new TextDecoder("utf-8").decode(combined);

        // Strip Instagram's "for (;;);" anti-hijacking prefix
        if (str.startsWith("for (;;);")) {
            str = str.slice(9);
            log("IG-FILTER", `Stripped anti-hijacking prefix`);
        }

        // Content gate (the host-wide match reads every XHR): a body that
        // neither starts like JSON nor mentions an item key has nothing for
        // us — beacons, HTML fragments, plain text — skip it before parsing.
        const hasMarker = IG_ITEM_MARKER_RE.test(str) || IG_ITEM_MARKER_ESCAPED_RE.test(str);
        const first = str.charAt(str.search(/\S|$/));
        if (first !== "{" && first !== "[" && !hasMarker) {
            log("IG-FILTER", `Not JSON and no item marker, skipping`, { url: url.slice(0, 80), first });
            return;
        }
        const scanIfMissed = (emitted) => {
            if (emitted === 0 && hasMarker) {
                scanEmbeddedItems(details, url, str);
            }
        };

        log("IG-FILTER", `Decoded body`, {
            length: str.length,
            preview: str.slice(0, 150),
            requestId: details.requestId
        });

        const parsed = tolerantParseJson(str);
        if (!parsed) {
            // Meta streams some GraphQL as newline-delimited JSON objects
            // (deferred @stream payloads).
            // Whole-body parse fails on those; process each line instead.
            const lines = str.split("\n");
            const objs = [];
            for (const line of lines) {
                const obj = tolerantParseJson(line);
                if (obj) objs.push(obj);
            }
            if (objs.length === 0) {
                log("IG-FILTER", `JSON parse failed`, { firstChars: str.slice(0, 80) });
                scanIfMissed(0);
            } else {
                log("IG-FILTER", `NDJSON body: ${objs.length} object(s)`, { url: url.slice(0, 80) });
                Promise.all(objs.map(obj => Promise.resolve().then(() => processFilteredInstagramResponse(details, url, obj))))
                    .then(counts => scanIfMissed(counts.reduce((a, n) => a + (n || 0), 0)))
                    .catch(e => log("IG-FILTER", `processing failed`, e?.message));
            }
            return;
        }

        const topKeys = Object.keys(parsed);
        log("IG-FILTER", `Parsed OK`, { keys: topKeys.join(", "), url: url.slice(0, 80) });

        // Process in a microtask to avoid blocking
        Promise.resolve().then(() => processFilteredInstagramResponse(details, url, parsed))
            .then(count => scanIfMissed(count || 0))
            .catch(e => log("IG-FILTER", `processing failed`, e?.message));
    };

    filter.onerror = () => {
        log("IG-FILTER", `Filter error`, { error: filter.error, requestId: details.requestId });
        try { filter.close(); } catch (e) {}
    };

    return {};
}

function processFilteredInstagramResponse(details, url, parsed) {
    // Ensure we have a tabId
    ensureTabId(details);

    // Emits recognized by the SPECIFIC handlers below. Whatever they miss,
    // the shape-based catch-all walk at the end picks up — the specific
    // handlers exist for precise metadata (and the old web-GraphQL node
    // shape the walk can't match), not as the only door.
    let found = 0;

    if (url.includes("graphql")) {
        log("IG-FILTER", `Routing: graphql`, {
            dataKeys: parsed.data ? Object.keys(parsed.data).join(", ") : "none",
            hasShortcodeMedia: !!parsed.data?.xdt_shortcode_media,
            hasTimeline: !!parsed.data?.user?.edge_owner_to_timeline_media,
            hasPrefetch: !!parsed.extensions?.all_video_dash_prefetch_representations
        });

        // Shortcode media or timeline (old GraphQL shape — video_url nodes,
        // which the item-shape walk can NOT match, so this stays load-bearing)
        found += parseInstagramQuery(details, parsed);

        // Scan all data keys for feed items (xdt_api__v1__feed, clips, etc.)
        // Skip prefetch — the actual video_versions are already in the feed edges
        if (parsed.data) {
            for (const [key, value] of Object.entries(parsed.data)) {
                if (!value || typeof value !== "object") continue;

                // Connection edges
                if (value.edges && Array.isArray(value.edges)) {
                    for (const edge of value.edges) {
                        // Unwrap the media from various nesting patterns:
                        // - Profile timeline: edge.node directly IS the media
                        // - Home timeline: edge.node.media, edge.node.explore_story.media
                        // - Stories/reels: edge.node is a reel container with .items[]
                        const candidates = [
                            edge.node?.media,
                            edge.node?.explore_story?.media,
                            edge.node
                        ];

                        for (const node of candidates) {
                            if (!node) continue;

                            // Direct video on the node
                            if (node.video_versions || node.media_type === 2 || node.video_url || node.carousel_media) {
                                sendInstagramItem(details, node);
                                found++;
                                break; // Don't double-count the same edge
                            }
                        }

                        // Stories/reels: edge.node.items[] contains the actual media
                        const reelNode = edge.node;
                        if (reelNode && Array.isArray(reelNode.items)) {
                            for (const item of reelNode.items) {
                                if (item && (item.video_versions || item.media_type === 2 || item.carousel_media)) {
                                    sendInstagramItem(details, item);
                                    found++;
                                }
                            }
                        }
                    }
                }

                // Direct items array
                if (value.items && Array.isArray(value.items)) {
                    for (const item of value.items) {
                        if (item && (item.video_versions || item.media_type === 2 || item.carousel_media)) {
                            sendInstagramItem(details, item);
                            found++;
                        }
                    }
                }

                // Single media wrapper
                if (value.media && typeof value.media === "object" && !Array.isArray(value.media)) {
                    const m = value.media;
                    if (m.video_versions || m.media_type === 2 || m.video_url) {
                        sendInstagramItem(details, m);
                        found++;
                    }
                }

                // Direct video object
                if (value.video_versions || (value.media_type === 2 && value.code)) {
                    sendInstagramItem(details, value);
                    found++;
                }

                // xig_polaris_media (2025): the media sits under a gating
                // wrapper — data.xig_polaris_media.if_not_gated_logged_out is
                // the item itself (SSR-verified shape; covered here too for
                // SPA navigations that fetch the same query as an XHR).
                const gated = value.if_not_gated_logged_out;
                if (gated && typeof gated === "object" && !Array.isArray(gated)
                        && (gated.video_versions || gated.media_type === 2 || gated.carousel_media)) {
                    sendInstagramItem(details, gated);
                    found++;
                }
            }
            if (found > 0) {
                log("IG-FILTER", `GraphQL feed: sent ${found} video(s)`, { url: url.slice(0, 80) });
            }
        }
    } else if (url.includes("/api/v1/media") && url.includes("/info")) {
        const item = parsed?.items?.[0];
        if (item?.video_versions || item?.carousel_media) {
            found += sendInstagramItem(details, item);
            log("IG-FILTER", `Media info: sent`, { code: item.code });
        }
    } else if (url.includes("/api/v1/")) {
        // Feed endpoints
        found += processInstagramFeedItems(details, parsed, url);
    }

    // Shape-based catch-all — the robustness backbone (see walkAndSend). Runs
    // on EVERY response, not only when found === 0: a response can mix a
    // recognized shape with a new wrapper the handlers miss, and the
    // sentOrigins dedup collapses re-emits of what the handlers already sent.
    // Returns the total emit count — the filter uses a zero to decide whether
    // the string-scan fallback (scanEmbeddedItems) has work to do.
    return found + walkAndSend(details, parsed, `api catch-all (${found} via handlers)`);
}

// ============================================================================
// Instagram — string-scan fallback (behind the shape walk)
// ============================================================================

/**
 * Last line of defence when a body CONTAINS an item key but the shape walk
 * emitted nothing. Two structural blind spots of a JSON walk, each real:
 *
 *  1. The item is serialized as a STRING inside the JSON — Meta's Bloks
 *     payloads ship `{"payload":"{\"...\"}"}`, and a walk sees one opaque
 *     string. Found by locating the escaped marker (`\"video_versions\"`),
 *     taking the enclosing JSON string token, JSON-decoding it, and running
 *     the parser on the inner text (recursively, bounded).
 *  2. The item sits where the walk cannot reach — past its depth cap or node
 *     budget, or under a container it does not descend. Found by locating
 *     the plain marker and brace-matching outward to the smallest enclosing
 *     object that parses; that object IS the item (or holds it shallowly),
 *     and walkAndSend takes it from there.
 *
 * Runs only on a zero-emit body with a marker present, so the common case
 * never pays for it. Everything it finds still goes through walkAndSend →
 * sendInstagramItem: the same dedup, permalink gating and metadata rules.
 * Debug-logged under IG-SCAN so a HAR that needed it says so.
 */
const IG_SCAN_MAX_DEPTH = 3;
const IG_SCAN_MAX_MARKERS = 16;
const IG_SCAN_MAX_CANDIDATES = 64;
// Longest object span enclosingJsonObject will brace-match / parse per
// candidate `{`, and the total characters one call may scan across all its
// candidates. A media item is tens of KB; a candidate whose object runs past
// the span cap is a wrapper (up to the root object itself — which the walk
// already parsed and found nothing in), not "the smallest enclosing object".
// Without these bounds each candidate scanned to the END of the body on an
// unbalanced or huge span, so one marker in an 8 MB body cost up to 64 full
// passes (the body is filtered on the background page; a multi-second stall
// there delays every capture on the tab).
const IG_SCAN_MAX_SPAN = 512 * 1024;
const IG_SCAN_CHAR_BUDGET = 4 * 1024 * 1024;

function scanEmbeddedItems(details, url, text, depth = 0) {
    if (depth > IG_SCAN_MAX_DEPTH || typeof text !== "string") return 0;
    let emitted = 0;

    // (1) Item inside a JSON string: decode the enclosing string token and
    // parse its contents as a body of its own.
    const escaped = /\\"(?:video_versions|video_dash_manifest|video_url)\\"/g;
    let seenTokens = 0;
    let m;
    while ((m = escaped.exec(text)) && seenTokens < IG_SCAN_MAX_MARKERS) {
        const token = enclosingJsonStringToken(text, m.index);
        if (!token) continue;
        seenTokens++;
        escaped.lastIndex = token.end;               // skip the rest of this token
        let inner = null;
        try { inner = JSON.parse('"' + text.slice(token.start + 1, token.end) + '"'); } catch (e) { inner = null; }
        if (typeof inner !== "string" || inner.length === 0) continue;
        const parsed = tolerantParseJson(inner.startsWith("for (;;);") ? inner.slice(9) : inner);
        let n = parsed ? walkAndSend(details, parsed, `scan: string-embedded (depth ${depth})`) : 0;
        if (n === 0) n = scanEmbeddedItems(details, url, inner, depth + 1);
        emitted += n;
    }
    if (emitted > 0) {
        log("IG-SCAN", `string-embedded item(s) emitted`, { url: url.slice(0, 80), emitted, depth });
        return emitted;
    }

    // (2) Item the walk could not reach: brace-match outward from the marker.
    const plain = /"(?:video_versions|video_dash_manifest|video_url)"/g;
    let markers = 0;
    while ((m = plain.exec(text)) && markers < IG_SCAN_MAX_MARKERS) {
        markers++;
        const obj = enclosingJsonObject(text, m.index);
        if (!obj) continue;
        const n = walkAndSend(details, obj, `scan: enclosing object (depth ${depth})`);
        if (n > 0) {
            emitted += n;
        }
    }
    if (emitted > 0) {
        log("IG-SCAN", `enclosing-object item(s) emitted`, { url: url.slice(0, 80), emitted, depth });
    } else if (markers > 0) {
        log("IG-SCAN", `marker present but nothing extractable`, { url: url.slice(0, 80), markers, depth });
    }
    return emitted;
}

/** The JSON string token (start/end quote indices) that contains position
 *  {@code idx}, or null. Inside a token every quote is escaped, so the first
 *  unescaped quote on either side delimits it. */
function enclosingJsonStringToken(text, idx) {
    let start = idx;
    while (start >= 0) {
        if (text.charCodeAt(start) === 34 /* " */ && !isEscapedAt(text, start)) break;
        start--;
    }
    if (start < 0) return null;
    let end = idx;
    while (end < text.length) {
        if (text.charCodeAt(end) === 34 && !isEscapedAt(text, end)) break;
        end++;
    }
    if (end >= text.length || end <= start) return null;
    return { start, end };
}

function isEscapedAt(text, i) {
    let backslashes = 0;
    for (let k = i - 1; k >= 0 && text.charCodeAt(k) === 92 /* \ */; k--) backslashes++;
    return (backslashes % 2) === 1;
}

/** The smallest parseable JSON object that spans position {@code idx}: try
 *  each `{` before idx (nearest first, bounded), brace-match forward
 *  string-aware, and JSON.parse the span if it reaches past idx. A `{` that
 *  lives inside a string fails the parse and is skipped. */
function enclosingJsonObject(text, idx) {
    let candidates = 0;
    let budget = IG_SCAN_CHAR_BUDGET;
    for (let start = text.lastIndexOf("{", idx); start >= 0 && candidates < IG_SCAN_MAX_CANDIDATES
            && budget > 0; start = text.lastIndexOf("{", start - 1)) {
        candidates++;
        const limit = Math.min(text.length, start + IG_SCAN_MAX_SPAN);
        const end = matchObjectEnd(text, start, limit);
        budget -= (end < 0 ? limit : end + 1) - start;
        if (end < idx) continue;              // closes before the marker: a sibling
        if (end < 0) continue;                // unbalanced / over the span cap from here
        const obj = tryParseJson(text.slice(start, end + 1));
        if (obj && typeof obj === "object") return obj;
    }
    return null;
}

/** Index of the `}` closing the object opened at {@code start}, string- and
 *  escape-aware; -1 when it never closes before {@code limit} (exclusive). */
function matchObjectEnd(text, start, limit = text.length) {
    let depth = 0;
    let inString = false;
    for (let i = start; i < limit; i++) {
        const c = text.charCodeAt(i);
        if (inString) {
            if (c === 92) { i++; continue; }  // skip the escaped char
            if (c === 34) inString = false;
            continue;
        }
        if (c === 34) { inString = true; continue; }
        if (c === 123) depth++;
        else if (c === 125) {
            depth--;
            if (depth === 0) return i;
        }
    }
    return -1;
}

function processInstagramFeedItems(details, parsed, url) {
    let found = 0;

    if (Array.isArray(parsed.items)) {
        for (const item of parsed.items) {
            if (item && (item.video_versions || item.media_type === 2 || item.carousel_media)) {
                sendInstagramItem(details, item);
                found++;
            }
        }
    }

    if (Array.isArray(parsed.feed_items)) {
        for (const fi of parsed.feed_items) {
            const item = fi.media_or_ad;
            if (item && (item.video_versions || item.media_type === 2 || item.carousel_media)) {
                sendInstagramItem(details, item);
                found++;
            }
        }
    }

    if (Array.isArray(parsed.reels_media)) {
        for (const reel of parsed.reels_media) {
            if (Array.isArray(reel.items)) {
                for (const item of reel.items) {
                    if (item && (item.video_versions || item.media_type === 2)) {
                        sendInstagramItem(details, item);
                        found++;
                    }
                }
            }
        }
    }

    if (parsed.reels && typeof parsed.reels === "object" && !Array.isArray(parsed.reels)) {
        for (const reel of Object.values(parsed.reels)) {
            if (Array.isArray(reel.items)) {
                for (const item of reel.items) {
                    if (item && (item.video_versions || item.media_type === 2)) {
                        sendInstagramItem(details, item);
                        found++;
                    }
                }
            }
        }
    }

    if (Array.isArray(parsed.sectional_items)) {
        for (const section of parsed.sectional_items) {
            for (const m of (section.layout_content?.medias || [])) {
                if (m.media && (m.media.video_versions || m.media.media_type === 2 || m.media.carousel_media)) {
                    sendInstagramItem(details, m.media); found++;
                }
            }
            for (const m of (section.layout_content?.fill_items || [])) {
                if (m.media && (m.media.video_versions || m.media.media_type === 2 || m.media.carousel_media)) {
                    sendInstagramItem(details, m.media); found++;
                }
            }
        }
    }

    if (Array.isArray(parsed.media_info_list)) {
        for (const item of parsed.media_info_list) {
            if (item && (item.video_versions || item.media_type === 2)) {
                sendInstagramItem(details, item); found++;
            }
        }
    }

    if (found > 0) {
        log("IG-FILTER", `Feed: sent ${found} video(s)`, { url: url.slice(0, 80) });
    }
    return found;
}

// ---- Page navigation listener (SSR doc filter + GraphQL fallback) ----

/**
 * Post/reel pages SSR-inline the media item into the document's
 * <script data-sjs> Relay blobs (2025 shape: result.data.xig_polaris_media
 * .if_not_gated_logged_out — verified by HAR on a logged-out reel, where the
 * page's own graphql XHRs carry only experiments + Bloks login-wall payloads
 * and the video exists NOWHERE else on the wire). Read the document RESPONSE
 * with filterResponseData — never the DOM: Meta's bootstrap consumes the
 * data-sjs scripts the instant they parse. The item walk
 * is shape-based (video_versions/carousel_media), so it finds the media
 * wherever the query name of the day nests it.
 *
 * The old behavior — an own GraphQL fetch by shortcode — is kept only as the
 * FALLBACK for documents whose SSR carries no media (some logged-in shapes);
 * it broke as the primary path when the API changed (the fetch's doc_id
 * query stopped returning media for logged-out sessions).
 */
function listenerInstagramPage(details) {
    if (details.type !== "main_frame") return;

    const url = details.url;
    if (details.tabId >= 0) cacheTabUrl(url, details.tabId);

    const match = url.match(/\/(?:reel|p)\/([A-Za-z0-9_-]+)/);
    const shortcode = match?.[1] || null;

    const filtering = readFilteredBody(details, "IG-PAGE", "doc filter", (html, bytes) => {
        const sjsRegex = /<script[^>]*\bdata-sjs\b[^>]*>([\s\S]*?)<\/script>/g;
        const bestByCode = new Map();
        let scriptCount = 0;
        let m;
        while ((m = sjsRegex.exec(html)) !== null) {
            scriptCount++;
            const parsed = tryParseJson(m[1]);
            if (parsed) collectInstagramMediaItems(parsed, bestByCode);
        }

        // Hedge against Meta renaming the data-sjs attribute: when that pass
        // yields nothing, rescan EVERY application/json script (superset of
        // the data-sjs set in today's markup). Post/reel pages only, and only
        // on a miss, so the extra JSON parses cost nothing in the common case.
        if (bestByCode.size === 0) {
            const jsonRegex = /<script[^>]*type="application\/json"[^>]*>([\s\S]*?)<\/script>/g;
            while ((m = jsonRegex.exec(html)) !== null) {
                scriptCount++;
                const parsed = tryParseJson(m[1]);
                if (parsed) collectInstagramMediaItems(parsed, bestByCode);
            }
        }

        log("IG-PAGE", `doc filter: ${bytes} bytes, ${scriptCount} script(s) scanned, ${bestByCode.size} media item(s)`, { url: url.slice(0, 100) });

        // A PERMALINK document addresses exactly one post — emit only the
        // item whose code matches the URL's shortcode. A logged-in reel/post
        // page preloads SUGGESTED/next clips into the same SSR blobs (drawn
        // from recent activity, so a clip just watched in another tab shows
        // up here), and capturing those attributes never-viewed videos to
        // this tab. Suggested reels the user actually swipes to arrive as
        // XHRs the API filter captures then. Feed/profile/explore documents
        // (no shortcode in the URL) keep capture-everything, and if NO item
        // matches the shortcode (a wrapper that renamed code), fall back to
        // emitting all — a miss is worse than an extra.
        let docItems = [...bestByCode.values()];
        if (shortcode) {
            const addressed = docItems.filter(it => (it.code || it.shortcode) === shortcode);
            if (addressed.length > 0 && addressed.length < docItems.length) {
                log("IG-PAGE", `permalink doc: ${docItems.length - addressed.length} non-addressed item(s) skipped`, { shortcode });
            }
            if (addressed.length > 0) docItems = addressed;
        }
        for (const item of docItems) {
            sendInstagramItem(details, item);
        }

        if (bestByCode.size === 0 && shortcode) {
            // Through the SAME deferred decision the SPA handler uses — never a
            // direct fetch. A photo post (no video) used to cost TWO credentialed
            // doc_id requests per view: this immediate one, then the SPA
            // handler's 2.5 s later (nothing had been sent under the origin, so
            // its gate passed too). And on a logged-out mobile permalink this
            // one raced the route-definition XHR the API filter was about to
            // emit from. One (tab, shortcode) decision covers both producers.
            log("IG-PAGE", `doc had no media, deferring to the shortcode fallback`, { shortcode });
            scheduleShortcodeFallback(details.tabId, shortcode, () => details);
        }
    });

    // Filter creation failed (shouldn't happen on stock GeckoView) — keep the
    // old fetch-by-shortcode path so the page still captures.
    if (!filtering && shortcode) {
        log("IG-PAGE", `doc filter unavailable, GraphQL fallback`, { shortcode });
        fetchInstagramByShortcode(details, shortcode);
    }
}

// ---- Listener registrations ----

// filterResponseData on Instagram API — intercepts response inline
browser.webRequest.onBeforeRequest.addListener(
    listenerInstagramApiFilter,
    { urls: IG_API_PATTERNS, types: ["xmlhttprequest"] },
    ["blocking"]
);

// Page navigations (main_frame) — SSR doc filter, needs "blocking" for
// filterResponseData (the old registration passed [] because it only fired
// a side fetch; the doc read is why it now must block).
//
// ALL www.instagram.com documents, not just /p/ and /reel/: the logged-in
// HOME FEED (and profile/explore pages) SSR-inline the first screenful of
// posts into the same data-sjs Relay blobs (HAR-verified 26-08-09: the feed
// document carries video items under xdt_api__v1__feed__timeline__connection
// — the scroll-time copies arrive as graphql XHRs the API filter reads, but
// the SSR ones exist NOWHERE else on the wire, and the fbcdn media is
// parser-block-listed, so a path-gated registration lost them entirely).
// Same broad-match stance as IG_API_PATTERNS: the walk ignores documents
// without media, and the GraphQL fetch fallback stays shortcode-gated so a
// feed/profile document (no shortcode in the URL) never fires it.
browser.webRequest.onBeforeRequest.addListener(
    listenerInstagramPage,
    { urls: ["*://*.instagram.com/*"], types: ["main_frame"] },
    ["blocking"]
);

// ============================================================================
// Instagram — cookie change handler (process queued requests)
// ============================================================================

browser.cookies.onChanged.addListener(async (changeInfo) => {
    if (!changeInfo.cookie.domain.includes("instagram.com")) return;

    await browser.storage.local.remove(COOKIE_CACHE_KEY);

    if (changeInfo.removed || instagramQueue.size === 0) return;

    log("COOKIES", `Processing ${instagramQueue.size} queued request(s)`);
    const cookieString = await getInstagramCookies();
    if (!cookieString) return;

    for (const [key, queuedDetails] of instagramQueue) {
        const shortcode = queuedDetails.shortcode;
        if (!pendingShortcodes.has(key)) {
            fetchInstagramByShortcode(queuedDetails, shortcode);
        } else {
            log("COOKIES", `Skipping queued ${shortcode}, already in flight`);
        }
    }
    instagramQueue.clear();
});

// ============================================================================

// The SPA handler is the LAST-RESORT capture path, not the first: a permalink
// load is owned by the main_frame doc filter (which has its own GraphQL
// fallback when the document carries no media), and an in-app navigation by
// the Comet router XHR the API filter reads. tabs.onUpdated fires for the SAME
// url several times per load (the url change, then every status=complete —
// three to four ticks in ~2 s on-device), and the old handler ran the
// shortcode GraphQL fetch on every one of them, on top of a capture the doc
// filter had already emitted: a log full of "SPA navigation detected /
// Fetching by shortcode" that read as a loop. Two guards, both load-bearing:
//   (1) one attempt per (tab, shortcode) per IG_SPA_SEEN_TTL_MS — the tick
//       storm collapses to one decision;
//   (2) the decision is DEFERRED by IG_SPA_GRACE_MS and fetches only if
//       nothing has been emitted under the origin by then. The grace is a
//       sanctioned timer (timer-vs-count rule): the wait is on an external
//       response the filters read, and the fallback — fetch anyway — is
//       correct in both directions. `alreadySentUnder` (not `alreadySent`)
//       so a carousel whose only videos are slides (per-slide dedupKeys,
//       bare origin never marked) counts as captured.
const IG_SPA_GRACE_MS = 2500;
const IG_SPA_SEEN_TTL_MS = 30000;
const IG_SPA_SEEN_MAX = 64;
// Check-and-claim: true when this (tab, shortcode) decided within the TTL.
// The decisions live in the tab's state (dropped with the tab).
function spaSeenRecently(tabId, shortcode) {
    return !tabClaims(tabId, "ig-spa", IG_SPA_SEEN_TTL_MS, IG_SPA_SEEN_MAX).claim(shortcode);
}

// The ONE deferred shortcode-fallback decision per (tab, shortcode): wait the
// grace for the document / router / API filters to emit, fetch only if nothing
// landed under the origin. Both the SPA handler and the document filter's
// no-media branch route through here, so they can't each fire a fetch.
function scheduleShortcodeFallback(tabId, shortcode, makeDetails) {
    if (spaSeenRecently(tabId, shortcode)) return;
    const origin = `https://www.instagram.com/p/${shortcode}`;
    setTimeout(() => {
        if (alreadySentUnder(origin, tabId)) {
            log("IG-PAGE", `shortcode fallback not needed, already captured`, { shortcode, tabId });
            return;
        }
        log("IG-PAGE", `shortcode fallback fetch`, { shortcode, tabId });
        fetchInstagramByShortcode(makeDetails(), shortcode);
    }, IG_SPA_GRACE_MS);
}

function checkAndProcessInstagramUrl(url, tabId) {
    if (!url || !url.includes("instagram.com")) return;
    // Match both /reel/CODE, /p/CODE, and /username/reel/CODE (SPA navigation from profiles)
    const match = url.match(/instagram\.com\/(?:[A-Za-z0-9_.]+\/)?(?:reel|p)\/([A-Za-z0-9_-]+)/);
    if (!match?.[1]) return;
    const shortcode = match[1];
    log("IG-PAGE", `SPA navigation detected`, { shortcode, url: url.slice(0, 80), tabId });
    sendPendingPictures(tabId, shortcode);
    scheduleShortcodeFallback(tabId, shortcode, () => ({ tabId, url, _resolvedTabId: tabId }));
}

// Tab-URL / SPA-navigation trigger (was the hardcoded call in tabs.onUpdated).
registerSpaHandler(checkAndProcessInstagramUrl);

export { sendInstagramItem, isInstagramMediaItem, walkInstagramMediaItems, instagramItemRichness, collectInstagramMediaItems };
