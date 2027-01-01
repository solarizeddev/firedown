// Niconico (nicovideo.jp) parser — split verbatim out of the former parser-background.js.
import { log, isOwnRequest, enumerateMasterNative, readFilteredJson, readFilteredBody, decodeHtmlEntities, resolveTabId, cookieQueryForTab, MetaCache } from './common.js';

// Niconico (nicovideo.jp)
// ----------------------------------------------------------------------------
// Two passive response filters, no request replay / signing on our side:
//   1. www.nicovideo.jp/api/watch/v3_guest/<id> (or /v3/) — the watch metadata.
//      Cache title / duration / thumbnail keyed by video id. A watch page
//      opened directly asks no such API: its document carries the same
//      metadata in <meta name="server-response">, read by a document filter.
//      With neither, the emit takes the tab's title.
//   2. nvapi.nicovideo.jp/v1/watch/<id>/access-rights/hls (POST, 201) — the
//      player mints the playable stream here; the response carries
//      data.contentUrl: a CloudFront-signed AES-128 HLS master on
//      delivery.domand. It is emitted as `type:"hls-master"`
//      (enumerateMasterNative): Java OkHttp-fetches the master text with the
//      Origin/Referer/Cookie domand validates and enumerates the renditions —
//      no ffmpeg probe, so the single-use AES key is never burned at capture
//      (see "Niconico domand AES key" in CLAUDE.md).
// parser-blocklist.js (`niconico`) keeps the generic catcher off the domand
// playlists and CMAF media.
//
// (A third, passive capture of the PLAYER's own master fetch used to sit here,
// keyed on a pending-master map that nothing ever filled — removed as dead
// code once the access-rights emit moved to Java enumeration.)
// ============================================================================

const NICO_META_TTL = 5 * 60 * 1000;
const NICO_META_MAX = 50;
const nicoMeta = new MetaCache(NICO_META_MAX, NICO_META_TTL); // videoId -> { title, durationMs, img }

function nicoCacheMeta(id, meta) {
    nicoMeta.set(id, meta);
}
function nicoGetMeta(id) {
    return (id && nicoMeta.get(id)) || null;
}

function nicoFilterJson(details, label, onParsed) {
    readFilteredJson(details, "NICO", label, (parsed, total) => {
        log("NICO", `${label}: parsed ${total} bytes`);
        onParsed(parsed);
    });
}

function nicoIdFromWatchApi(url) {
    const m = url.match(/\/api\/watch\/v3(?:_guest)?\/([A-Za-z0-9]+)/);
    return m ? m[1] : null;
}
function nicoIdFromAccess(url) {
    const m = url.match(/\/v1\/watch\/([A-Za-z0-9]+)\/access-rights/);
    return m ? m[1] : null;
}

function nicoIdFromWatchPage(url) {
    const m = url.match(/\/watch\/([A-Za-z]{0,2}[0-9]+)(?:[/?#]|$)/);
    return m ? m[1] : null;
}

// The video object of a watch response, found by shape (an object whose id is
// the video's and that has a string title), not by wrapper path: the same walk
// reads the API's data.video and the document's data.response.video.
function nicoFindVideo(node, id, depth = 0) {
    if (!node || typeof node !== "object" || depth > 8) return null;
    if (!Array.isArray(node) && node.id === id && typeof node.title === "string") return node;
    for (const k of Object.keys(node)) {
        const hit = nicoFindVideo(node[k], id, depth + 1);
        if (hit) return hit;
    }
    return null;
}

function nicoMetaOf(v) {
    const thumb = v.thumbnail || {};
    return {
        title: v.title || null,
        durationMs: typeof v.duration === "number" ? v.duration * 1000 : 0,
        img: thumb.largeUrl || thumb.url || thumb.middleUrl || undefined
    };
}

// The mobile site's document: a VideoObject in JSON-LD, else its og: tags.
function nicoParseMobileDocument(html) {
    for (const m of html.matchAll(/<script[^>]+type="application\/ld\+json"[^>]*>([\s\S]*?)<\/script>/gi)) {
        let node;
        try { node = JSON.parse(m[1]); } catch (e) { continue; }
        const list = Array.isArray(node) ? node : Array.isArray(node?.["@graph"]) ? node["@graph"] : [node];
        const v = list.find((n) => n?.["@type"] === "VideoObject");
        if (!v || typeof v.name !== "string") continue;
        const first = (x) => (Array.isArray(x) ? x[0] : x);
        const t = first(v.thumbnail);
        const d = /^PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?$/.exec(v.duration || "");
        const img = first(v.thumbnailUrl) || t?.contentUrl || t?.url;
        return {
            title: decodeHtmlEntities(v.name),
            durationMs: d ? ((+d[1] || 0) * 3600 + (+d[2] || 0) * 60 + (+d[3] || 0)) * 1000 : 0,
            img: typeof img === "string" ? img : undefined,
        };
    }
    const og = (p) => decodeHtmlEntities((html.match(new RegExp(`<meta[^>]+property="og:${p}"[^>]+content="([^"]*)"`, "i")) || [])[1] || "");
    const title = og("title").replace(/\s*[-|–]\s*(ニコニコ動画|niconico).*$/i, "").trim();
    return title ? { title, durationMs: 0, img: og("image") || undefined } : null;
}

/** The watch metadata a watch page's document carries, or null. */
function nicoParseWatchDocument(html, id) {
    const m = html.match(/<meta[^>]+name="server-response"[^>]+content="([^"]*)"/i)
        || html.match(/<meta[^>]+content="([^"]*)"[^>]+name="server-response"/i);
    if (!m) return nicoParseMobileDocument(html);
    let parsed;
    try {
        parsed = JSON.parse(decodeHtmlEntities(m[1]));
    } catch (e) {
        return null;
    }
    const v = nicoFindVideo(parsed, id);
    return v ? nicoMetaOf(v) : null;
}

function listenerNicoWatchDocument(details) {
    if (details.type !== "main_frame") return {};
    const id = nicoIdFromWatchPage(details.url);
    if (!id) return {};
    readFilteredBody(details, "NICO", "watch document", (html) => {
        const meta = nicoParseWatchDocument(html, id);
        if (!meta) { log("NICO", "watch document: no server-response video", { id }); return; }
        if (!nicoGetMeta(id)) nicoCacheMeta(id, meta);
        log("NICO", "cached metadata from the document", { id, title: meta.title });
    });
    return {};
}

// The tab's title without the site's suffix, for a watch page whose metadata
// was never read.
async function nicoTabTitle(tabId) {
    if (typeof tabId !== "number" || tabId < 0) return null;
    try {
        const tab = await browser.tabs.get(tabId);
        const t = (tab?.title || "").replace(/\s*[-|–]\s*(ニコニコ動画|niconico).*$/i, "").trim();
        return t && !/^https?:/i.test(t) ? t : null;
    } catch (e) {
        return null;
    }
}

function listenerNicoWatchApi(details) {
    if (isOwnRequest(details.url)) return {};
    const id = nicoIdFromWatchApi(details.url);
    log("NICO", "watch-api hit", { url: details.url.slice(0, 120), id, type: details.type });
    if (!id) return {};
    nicoFilterJson(details, "watch-api", (parsed) => {
        const v = nicoFindVideo(parsed, id) || parsed?.data?.video || {};
        nicoCacheMeta(id, nicoMetaOf(v));
        log("NICO", "cached metadata", { id, title: v.title });
    });
    return {};
}

// Hand the niconico signed master to native for OkHttp fetch + Java enumeration.
// Builds the headers domand validates (Origin/Referer + the domand cookie).
async function emitNicoMaster(details, id, contentUrl) {
    const origin = details.documentUrl || details.originUrl
        || (id ? `https://www.nicovideo.jp/watch/${id}` : details.url);
    let pageOrigin = "https://www.nicovideo.jp";
    try { pageOrigin = new URL(origin).origin; } catch (e) {}
    const requestHeaders = [
        { name: "Origin", value: pageOrigin },
        { name: "Referer", value: pageOrigin + "/" }
    ];
    let tabId = -1;
    try {
        // The capturing tab's jar (a private tab's domand cookie, not the
        // regular session's).
        tabId = await resolveTabId(details);
        const cookies = await browser.cookies.getAll(await cookieQueryForTab(tabId, { url: contentUrl }));
        if (cookies && cookies.length) {
            requestHeaders.push({ name: "Cookie", value: cookies.map(c => `${c.name}=${c.value}`).join("; ") });
        }
    } catch (e) { log("NICO", "cookie read failed", { error: e.message }); }
    const meta = nicoGetMeta(id) || {};
    const title = meta.title || await nicoTabTitle(tabId);
    enumerateMasterNative(details, {
        url: contentUrl,
        origin,
        name: title || undefined,
        description: title || undefined,
        img: meta.img,
        duration: meta.durationMs,
        requestHeaders
    });
}

function listenerNicoAccessHls(details) {
    if (isOwnRequest(details.url)) return {};
    const id = nicoIdFromAccess(details.url);
    log("NICO", "access-hls hit", { url: details.url.slice(0, 120), id, method: details.method, type: details.type });
    nicoFilterJson(details, "access-hls", (parsed) => {
        const contentUrl = parsed?.data?.contentUrl;
        // The endpoint is hit twice: the &__retry=0 POST returns a 238-byte
        // "accept" envelope whose contentUrl is a bare query string
        // ("?accepted=true&data=…") — NOT a playable URL — while the real POST
        // (201) returns the absolute https://delivery.domand…m3u8 master.
        // Require an absolute http(s) URL so we ignore the accept envelope and
        // don't mark-sent on it (which would dedup-block the real one).
        if (!contentUrl || !/^https?:\/\//i.test(contentUrl)) {
            log("NICO", "access-hls: no usable contentUrl", {
                status: parsed?.meta?.status,
                contentUrl: contentUrl ? String(contentUrl).slice(0, 40) : null
            });
            return;
        }
        // Hand the signed master to native: Java OkHttp-fetches it (with the
        // Origin/Referer/Cookie domand validates) and M3U8Parser enumerates the
        // per-quality variants — no ffmpeg probe, so the single-use key is never
        // burned at capture. Java falls back to a media capture if it can't parse.
        emitNicoMaster(details, id, contentUrl);
    });
    return {};
}

browser.webRequest.onBeforeRequest.addListener(
    listenerNicoWatchApi,
    { urls: ["*://www.nicovideo.jp/api/watch/v3_guest/*", "*://www.nicovideo.jp/api/watch/v3/*"], types: ["xmlhttprequest"] },
    ["blocking"]
);

browser.webRequest.onBeforeRequest.addListener(
    listenerNicoWatchDocument,
    { urls: ["*://www.nicovideo.jp/watch/*", "*://sp.nicovideo.jp/watch/*"], types: ["main_frame"] },
    ["blocking"]
);

browser.webRequest.onBeforeRequest.addListener(
    listenerNicoAccessHls,
    { urls: ["*://nvapi.nicovideo.jp/v1/watch/*/access-rights/hls*"], types: ["xmlhttprequest"] },
    ["blocking"]
);

// ============================================================================

export { nicoParseWatchDocument, nicoIdFromWatchPage };
