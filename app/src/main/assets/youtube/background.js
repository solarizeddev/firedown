// Storage keys an older build kept its n solver and solved players under:
// cleared once at start (a stored "solver" from the remote repository is what
// broke every download on an upgraded phone; nothing reads them any more).
const LEGACY_SOLVER_KEYS = ["yt-solver-module", "yt-player-cache", "yt-cipher-ops-cache"];
browser.storage.local.remove(LEGACY_SOLVER_KEYS).catch(() => {});

// The browser's own User-Agent: the watch page and the streams are asked
// for as the same browser that attests the PO token, not as a fixed
// Android and Firefox version that drifts from it.
const MOBILE_UA = (typeof navigator !== "undefined" && /Mobile/.test(navigator.userAgent || ""))
    ? navigator.userAgent
    : "Mozilla/5.0 (Android 12; Mobile; rv:151.0) Gecko/151.0 Firefox/151.0";


// Debug flag — BuildConfig.DEBUG via the native bridge (the webrequests
// extension's debug.js shape; see CLAUDE.md "Logging discipline"). The
// MessageDelegate answers get-debug-flag before dispatching on the nativeApp
// name, so the "youtube" app answers it too. Release builds resolve to false
// and every helper below short-circuits; a reply that never lands leaves the
// extension silent, which is the release behaviour anyway. Nothing in this
// file logs via console.* directly.
let DEBUG = false;
browser.runtime.sendNativeMessage("youtube", { kind: "get-debug-flag" })
    .then(r => { DEBUG = (r === true); }, () => {});
const log = (...args) => { if (DEBUG) console.log(...args); };
const warn = (...args) => { if (DEBUG) console.warn(...args); };
const logError = (...args) => { if (DEBUG) console.error(...args); };


// =============================================================================
// CONSTANTS & CONFIGURATION
// =============================================================================

const VIDEO_CACHE_LIMIT = 256;
const YT_VIDEO_ID_REGEX = /(?:v=|shorts\/|embed\/|live\/|\/v\/|\/e\/|youtu\.be\/|videoId%22%3A%22|videoId%22:%22)([a-zA-Z0-9_-]{11})/;

// Page fetch headers (Safari UA — matches yt-dlp web_safari)
const PAGE_FETCH_HEADERS = {
    "User-Agent": "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/15.5 Safari/605.1.15,gzip(gfe)",
    "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
    "Accept-Language": "en-us,en;q=0.5",
    "Sec-Fetch-Mode": "navigate",
    "Accept-Encoding": "gzip, deflate",
    "Connection": "keep-alive"
};

// Stream download headers — NO cookies, NO Origin/Referer to googlevideo CDN.
// Auth is baked into URL params (sig, lsig, bui, spc).
// Sending youtube.com cookies to googlevideo.com triggers 403.
// yt-dlp confirmed: only UA + Accept + identity encoding sent to CDN.
function YT_STREAM_HEADERS() {
    return [
        { name: "User-Agent", value: "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/139.0.0.0 Safari/537.36" },
        { name: "Accept", value: "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8" },
        { name: "Accept-Language", value: "en-us,en;q=0.5" },
        { name: "Sec-Fetch-Mode", value: "navigate" },
        { name: "Accept-Encoding", value: "identity" },
        { name: "Connection", value: "keep-alive" }
    ];
}

/**
 * Returns the browser's actual request headers captured from onBeforeSendHeaders.
 * Falls back to hardcoded YT_STREAM_HEADERS() if not yet captured.
 * These headers are sent to Java for CDN requests (SABR, direct download).
 */
function getBrowserHeaders() {
    return capturedBrowserHeaders || YT_STREAM_HEADERS();
}

// =============================================================================
// STATE
// =============================================================================

const videoCache = new Map();
let youtubeCookie = "";
let cachedVisitorData = null;
let cachedSapiSid = null;       // SAPISID cookie value
let cachedAuthUser = "0";       // authuser value


// Intercepted player API responses: videoId -> { playerResponse, timestamp }
// Populated by filterResponseData on /youtubei/v1/player
//
// Each entry holds a WHOLE player response (hundreds of KB), so each one carries
// its own expiry timer: the old removal paths were "used by processVideo" and a
// sweep that ran only when ANOTHER response was intercepted, so the last batch
// of a session stayed resident for the life of the process. Bounded in count
// too — a feed that prefetches many /player responses inside one TTL window.
const interceptedResponses = new Map();
const INTERCEPT_TTL = 60 * 1000; // 60 seconds
const INTERCEPT_MAX = 16;
// The player response is JSON of ~0.3–1.5 MB; the reader keeps a copy only up
// to this many bytes and passes anything larger through unread (the same
// write-through-and-cap shape as webrequests' common.js readers).
const INTERCEPT_BODY_MAX_BYTES = 16 * 1024 * 1024;

function storeInterceptedResponse(videoId, playerResponse) {
    const prev = interceptedResponses.get(videoId);
    if (prev) clearTimeout(prev.timer);
    interceptedResponses.delete(videoId);
    const entry = { playerResponse, timestamp: Date.now(), timer: 0 };
    entry.timer = setTimeout(() => {
        if (interceptedResponses.get(videoId) === entry) interceptedResponses.delete(videoId);
    }, INTERCEPT_TTL);
    interceptedResponses.set(videoId, entry);
    while (interceptedResponses.size > INTERCEPT_MAX) {
        const oldestId = interceptedResponses.keys().next().value;
        clearTimeout(interceptedResponses.get(oldestId).timer);
        interceptedResponses.delete(oldestId);
    }
}

// The tab's own watch request (get_watch / player) while it is in flight,
// per tab, so processVideo can wait for the response the page's player is
// about to get instead of fetching a second, separate one. That response
// is the one the player's own PO token was sent for.
const watchPending = new Map();   // tabId -> { promise, resolve, at }
const watchArrival = new Map();   // tabId -> [resolve]
const WATCH_START_WAIT_MS = 1500;
const WATCH_RESPONSE_WAIT_MS = 8000;

function watchRequestStarted(tabId) {
    let resolve;
    const promise = new Promise(r => { resolve = r; });
    watchPending.set(tabId, { promise, resolve, at: Date.now() });
    const waiting = watchArrival.get(tabId);
    if (waiting) { watchArrival.delete(tabId); for (const r of waiting) r(); }
}

function watchRequestEnded(tabId) {
    const p = watchPending.get(tabId);
    if (p) { watchPending.delete(tabId); p.resolve(); }
}

function timeoutAfter(ms) { return new Promise(r => setTimeout(r, ms)); }

// Resolves once the tab's watch request has answered, or at once when the
// tab makes none within WATCH_START_WAIT_MS.
async function waitForTabWatchResponse(tabId) {
    if (!(tabId >= 0)) return;
    let p = watchPending.get(tabId);
    if (!p) {
        await Promise.race([
            new Promise(r => {
                const list = watchArrival.get(tabId) || [];
                list.push(r);
                watchArrival.set(tabId, list);
            }),
            timeoutAfter(WATCH_START_WAIT_MS)
        ]);
        watchArrival.delete(tabId);
        p = watchPending.get(tabId);
        if (!p) return;
    }
    await Promise.race([p.promise, timeoutAfter(WATCH_RESPONSE_WAIT_MS)]);
}

function takeInterceptedResponse(videoId) {
    const entry = interceptedResponses.get(videoId);
    if (!entry) return null;
    clearTimeout(entry.timer);
    interceptedResponses.delete(videoId);
    return Date.now() - entry.timestamp < INTERCEPT_TTL ? entry.playerResponse : null;
}

// Browser request headers captured from onBeforeSendHeaders on youtube.com XHR calls.
// These are the actual headers the browser sends — User-Agent, Accept-Language, etc.
// Passed to Java for SABR CDN requests (CDN validates UA/Origin match the client session).
// Excludes Cookie (would cause 403 on googlevideo CDN) and other hop-by-hop headers.
let capturedBrowserHeaders = null;


// =============================================================================
// VIDEO TRACKING
// =============================================================================

const VIDEO_CACHE_TTL = 60 * 1000; // 60 seconds — allow re-processing after this

function extractVideoId(url) {
    const match = url.match(YT_VIDEO_ID_REGEX);
    return match ? match[1] : null;
}

// A channel's live page (/@name/live, /channel/<id>/live, /c/…, /user/…, or the
// old /name/live) plays the stream on air under an address with no video id.
const CHANNEL_LIVE_RE = /^\/(?:@[^/]+|(?:channel|c|user)\/[^/]+|[^/]+)\/live\/?$/;
function channelLivePath(url) {
    try {
        const u = new URL(url);
        return /(^|\.)youtube\.com$/.test(u.hostname) && CHANNEL_LIVE_RE.test(u.pathname) ? u.pathname : null;
    } catch (e) { return null; }
}

// The video a tab was last seen with: after an in-page navigation the player
// still holds it for a moment, and it is not the one the new page is about.
const lastTabVideo = new Map();

function trackVideo(tabId, videoId) {
    lastTabVideo.set(tabId, videoId);
    const key = `${tabId}:${videoId}`;
    const cached = videoCache.get(key);
    if (cached && (Date.now() - cached) < VIDEO_CACHE_TTL) return false;
    if (videoCache.size >= VIDEO_CACHE_LIMIT) {
        videoCache.delete(videoCache.keys().next().value);
    }
    videoCache.set(key, Date.now());
    log(`[Cache] New video: ${videoId} (tab ${tabId})`);
    return true;
}

function clearTabFromCache(tabId) {
    for (const key of videoCache.keys()) {
        if (key.startsWith(`${tabId}:`)) videoCache.delete(key);
    }
}


/**
 * Build variant pairs from YouTube adaptive formats.
 * Filters to mp4-muxable codecs: h264 and AV1 video, AAC audio.
 * AV1 fills resolutions above 1080p (4K, 1440p) where h264 isn't available.
 * One variant per unique resolution, paired with the default audio track's
 * best AAC rendition (original language — see selectDefaultAudio).
 * Returns { variants: [ { url, audioUrl, width, height, videoCodec,
 * audioCodec, itag, audioItag, audioTrackId, ... } ],
 * audioTracks: [ { id, name, original, itag, url, lastModified, xtags } ] }
 * — audioTracks is non-empty only for multi-audio-track videos.
 */
// WEB CLIENT INNERTUBE API — fetches SABR streaming URL + format metadata
// The web client returns serverAbrStreamingUrl and videoPlaybackUstreamerConfig
// which are needed by the Java SabrDownloader.
// =============================================================================


// =============================================================================
// AUDIO TRACK SELECTION — prefer the ORIGINAL-language track over dubs.
// Multi-audio videos (YouTube auto-dubbing) repeat the SAME itags once per
// track (e.g. one itag-140 per language, near-identical bitrates), and the
// track YouTube lists first / marks audioIsDefault is the VIEWER-LOCALE dub,
// not the source language. A plain best-bitrate pick therefore downloads the
// dub. Single-track videos carry no audioTrack field and are unaffected.
// =============================================================================

/**
 * Decode a format's xtags — base64url protobuf of key/value string pairs
 * (acont=original / acont=dubbed-auto / lang=en / drc=1). The values are
 * plain ASCII inside the decoded bytes, so a substring search is enough;
 * full protobuf parsing is unnecessary. Returns "" on any decode failure.
 */
function decodeXtags(xtags) {
    if (!xtags) return "";
    try {
        return atob(xtags.replace(/-/g, "+").replace(/_/g, "/")).toLowerCase();
    } catch (e) {
        return "";
    }
}

/**
 * Rank an audio stream's TRACK for the default download audio.
 * Signals, strongest first:
 *  - xtags acont=original — authoritative and locale-independent;
 *  - displayName containing "original" — YouTube localizes the name but most
 *    latin locales keep the word ("Inglés (original)", "Originale", …);
 *  - audioIsDefault — fallback for marker-less multi-track sets (pre-autodub
 *    videos, where the default IS the original);
 *  - dubbed/descriptive markers push a track down so it can never tie the
 *    original (descriptive = audio-description, never a wanted default).
 * The tiny DRC penalty prefers the untouched rendition WITHIN a track
 * without ever outweighing a track-level signal.
 */
function audioTrackScore(stream) {
    const xt = decodeXtags(stream.xtags);
    const name = (stream.trackDisplayName || "").toLowerCase();
    let score = 0;
    if (xt.includes("original")) {
        score += 100;
    } else if (name.includes("original")) {
        score += 90;
    }
    if (stream.trackIsDefault) score += 10;
    if (xt.includes("dubbed")) score -= 50;
    if (xt.includes("descriptive") || name.includes("descriptive")) score -= 200;
    if (xt.includes("drc")) score -= 1;
    return score;
}

/**
 * Pick the default audio stream: best bitrate WITHIN the original-language
 * track. Streams must carry { bitrate, xtags, trackId, trackDisplayName,
 * trackIsDefault }. Single-track input (no trackId anywhere) reduces to the
 * old best-bitrate pick.
 */
function selectDefaultAudio(audioStreams) {
    if (audioStreams.length === 0) return null;
    // Bitrate-descending first, so the strict > below keeps the BEST rendition
    // of whichever track wins the score.
    const sorted = audioStreams.slice().sort((a, b) => b.bitrate - a.bitrate);
    if (!sorted.some(s => s.trackId)) return sorted[0];

    let best = sorted[0];
    let bestScore = -Infinity;
    for (const s of sorted) {
        const score = audioTrackScore(s);
        if (score > bestScore) {
            best = s;
            bestScore = score;
        }
    }
    const trackCount = new Set(sorted.map(s => s.trackId)).size;
    log(`[Audio] ${trackCount} audio track(s), picked "${best.trackDisplayName || best.trackId}" (${best.trackId}, itag ${best.itag}, score ${bestScore})`);
    return best;
}

/**
 * Build the user-selectable audio track list for a multi-track video: one
 * entry per distinct track, each carrying that track's BEST rendition
 * (non-DRC preferred, then bitrate) so the Java side can swap the download's
 * audio FormatId/URL wholesale. Returns [] for single-track videos — the
 * picker section hides. The chosen (original) track is first; the rest keep
 * YouTube's listing order.
 */
function buildAudioTrackOptions(audioStreams, chosen) {
    if (!chosen || !chosen.trackId) return [];
    const byTrack = new Map();
    for (const s of audioStreams) {
        if (!s.trackId) continue;
        const cur = byTrack.get(s.trackId);
        if (!cur || betterRenditionWithinTrack(s, cur)) {
            byTrack.set(s.trackId, s);
        }
    }
    if (byTrack.size < 2) return [];
    const options = [];
    for (const s of byTrack.values()) {
        options.push({
            id: s.trackId,
            name: s.trackDisplayName || s.trackId,
            original: s.trackId === chosen.trackId,
            itag: s.itag,
            url: s.url || "",
            lastModified: s.lastModified || "0",
            xtags: s.xtags || ""
        });
    }
    options.sort((a, b) => (b.original ? 1 : 0) - (a.original ? 1 : 0));
    return options;
}

/** True when a beats b as the rendition to download WITHIN one track:
 *  non-DRC over DRC first, then higher bitrate. */
function betterRenditionWithinTrack(a, b) {
    const aDrc = decodeXtags(a.xtags).includes("drc") ? 1 : 0;
    const bDrc = decodeXtags(b.xtags).includes("drc") ? 1 : 0;
    if (aDrc !== bDrc) return aDrc < bDrc;
    return (a.bitrate || 0) > (b.bitrate || 0);
}


// =============================================================================
// MAIN VIDEO PROCESSING
// =============================================================================

// =============================================================================
// NATIVE PORT — bidirectional messaging with Java (OkHttp fetch)
// =============================================================================

let youtubePort = null;
const pendingFetches = new Map(); // requestId -> { resolve, reject, timer }

function connectPort() {
    try {
        youtubePort = browser.runtime.connectNative("youtube");
        youtubePort.onMessage.addListener((msg) => {
            if (msg.type === "fetchResult" && msg.requestId) {
                const pending = pendingFetches.get(msg.requestId);
                if (pending) {
                    clearTimeout(pending.timer);
                    pendingFetches.delete(msg.requestId);
                    pending.resolve(msg);
                }
            }
        });
        youtubePort.onDisconnect.addListener(() => {
            warn("[Port] Disconnected (onDisconnect fired)");
            youtubePort = null;
            // Reject all pending fetches
            for (const [id, pending] of pendingFetches) {
                clearTimeout(pending.timer);
                pending.reject(new Error("Port disconnected"));
            }
            pendingFetches.clear();
        });
        log("[Port] Connected to native youtube port");
    } catch (e) {
        warn("[Port] Failed to connect:", e.message);
        youtubePort = null;
    }
}

function nativeFetch(url, headers, options = {}) {
    const { method = "GET", body = null, timeoutMs = 15000 } = options;
    return new Promise((resolve, reject) => {
        if (!youtubePort) connectPort();
        if (!youtubePort) { reject(new Error("No port")); return; }

        const requestId = `fetch-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
        const timer = setTimeout(() => {
            pendingFetches.delete(requestId);
            // Treat a timeout as "the port may be silently broken". After
            // GeckoView session-store faults (`WindowEventDispatcher: win is null`),
            // outbound port.postMessage still succeeds but inbound replies
            // never arrive — onDisconnect doesn't fire either. Force-recycle
            // the port so the NEXT nativeFetch starts on a fresh channel.
            // Reject all in-flight fetches so they don't sit forever on the
            // dead channel; the rejection lets processVideo's catch block run
            // and the EXIT instrumentation actually fires.
            warn(`[Port] Fetch timeout for ${url.substring(0, 80)} — recycling port`);
            try {
                if (youtubePort) youtubePort.disconnect();
            } catch (e) {}
            // Reject any other pending fetches (they're using the same dead port)
            for (const [id, pending] of pendingFetches) {
                clearTimeout(pending.timer);
                pending.reject(new Error("Port recycled after timeout"));
            }
            pendingFetches.clear();
            youtubePort = null;
            // Reconnect immediately so the next call has a working port
            connectPort();
            reject(new Error("Fetch timeout"));
        }, timeoutMs);

        pendingFetches.set(requestId, { resolve, reject, timer });

        const msg = { type: "fetch", requestId, url, headers };
        if (method !== "GET") msg.method = method;
        if (body) msg.body = body;
        try {
            log(`[Port] postMessage fetch ${requestId} → ${url.substring(0, 80)}`);
            youtubePort.postMessage(msg);
        } catch (e) {
            // postMessage threw synchronously — port is in a bad state
            clearTimeout(timer);
            pendingFetches.delete(requestId);
            warn(`[Port] postMessage threw: ${e.message} — recycling`);
            try { if (youtubePort) youtubePort.disconnect(); } catch (_) {}
            youtubePort = null;
            connectPort();
            reject(e);
        }
    });
}

// =============================================================================
// MAIN VIDEO PROCESSING
// =============================================================================

/**
 * Send a message to the native YouTube handler with incognito flag resolved from the tab.
 */
async function sendYouTubeNative(message) {
    if (message.incognito === undefined) {
        const tabId = message.tabId;
        if (tabId >= 0) {
            try {
                const tab = await browser.tabs.get(tabId);
                message.incognito = tab?.incognito || false;
            } catch (e) {
                message.incognito = false;
            }
        } else {
            message.incognito = false;
        }
    }
    return browser.runtime.sendNativeMessage("youtube", message);
}

/**
 * Walk playerResponse.captions for every caption track and emit one native
 * message per track. Routed via `type: "timedtext"` so the Kotlin side picks
 * UrlType.TIMEDTEXT → TimedTextStrategy, which converts json3 → SRT and
 * writes the file out. The video's `title` rides as `name` so the resulting
 * BrowserDownloadEntity is "Title [en].srt" rather than "timedtext [en].srt"
 * — the entity-rename short-circuit in GeckoInspectTask keeps that suffix.
 *
 * ASR (auto-generated) tracks get "-auto" appended to the language code so
 * a manual EN and a generated EN don't collide on disk and are visually
 * distinguishable in the Subtitle chip view.
 *
 * No-ops cleanly when:
 *   - playerResponse has no captions block (rare; private/unlisted videos)
 *   - the tracks array is empty
 *   - a track is missing baseUrl (defensive — YouTube has shipped both
 *     `baseUrl` and `baseURL` in the past depending on client)
 */
async function emitYouTubeCaptions(details, playerResponse, videoTitle, videoUrl) {
    try {
        const tracks = playerResponse
            ?.captions
            ?.playerCaptionsTracklistRenderer
            ?.captionTracks;
        if (!Array.isArray(tracks) || tracks.length === 0) return;

        const tabId = details._resolvedTabId ?? details.tabId;
        let incognito = false;
        if (tabId >= 0) {
            try {
                const tab = await browser.tabs.get(tabId);
                incognito = tab?.incognito || false;
            } catch (e) {}
        }
        // Header set modelled on the HAR capture of a successful caption
        // fetch from m.youtube.com (the host that owns MWEB-minted URLs).
        // Origin / Referer / Sec-Fetch-Site all reference m.youtube.com
        // so the request reads as a same-origin in-page caption load.
        // X-YouTube-Client-Name=2 = MWEB; X-YouTube-Client-Version is
        // pulled out of playerResponse.responseContext below. Accept-
        // Encoding stays identity because okhttp can't decode brotli.
        const headers = [
            { name: "User-Agent", value: MOBILE_UA },
            { name: "Accept", value: "*/*" },
            { name: "Accept-Language", value: "en-US,en;q=0.5" },
            { name: "Accept-Encoding", value: "identity" },
            { name: "Origin", value: "https://m.youtube.com" },
            { name: "Referer", value: "https://m.youtube.com/" },
            { name: "Sec-Fetch-Dest", value: "empty" },
            { name: "Sec-Fetch-Mode", value: "cors" },
            { name: "Sec-Fetch-Site", value: "same-origin" },
            { name: "X-YouTube-Client-Name", value: "2" }
        ];
        const clientVersion = playerResponse?.responseContext?.serviceTrackingParams
            ?.flatMap(p => p.params || [])
            ?.find(p => p.key === "cver")?.value
            || playerResponse?.responseContext?.mainAppWebResponseContext?.clientVersion
            || null;
        if (clientVersion) {
            headers.push({ name: "X-YouTube-Client-Version", value: clientVersion });
        }

        let emitted = 0;
        for (const t of tracks) {
            const rawBaseUrl = t.baseUrl || t.baseURL;
            if (!rawBaseUrl) continue;

            // YouTube ships captionTracks[].baseUrl as either absolute
            // (https://www.youtube.com/api/timedtext?...) or relative
            // (/api/timedtext?...) depending on which client served the
            // playerResponse. The Kotlin side's GeckoInspectTask.run()
            // rejects non-http URLs via UrlStringUtils.isURLLike and
            // silently aborts, so we need an absolute URL here.
            //
            // Host choice matters: MWEB-minted URLs are owned by
            // m.youtube.com — the HAR capture of a successful caption
            // fetch confirms it. Pointing at www.youtube.com sends the
            // request to the wrong vhost and YouTube replies HTTP 200
            // with an empty text/html body (silent rejection).
            const baseUrl = /^https?:\/\//i.test(rawBaseUrl)
                ? rawBaseUrl
                : `https://m.youtube.com${rawBaseUrl.startsWith("/") ? "" : "/"}${rawBaseUrl}`;

            // Build the full client-param tail the real MWEB player appends
            // to its caption requests. The working HAR capture proves these
            // ride alongside &pot= — both are required; a PoToken alone with
            // a bare baseUrl still gets the empty-body silent reject. None of
            // these are in the signed `sparams` set, so appending them does
            // not invalidate the signature. fmt=json3 forces the events/segs
            // schema TimedTextStrategy parses (default srv3 is XML).
            // &potc=1&pot=<token> is appended later, on the Kotlin side, by
            // TimedTextStrategy after it mints via PoTokenGenerator.
            const extra = new URLSearchParams();
            extra.set("fmt", "json3");
            extra.set("xorb", "2");
            extra.set("xobt", "3");
            extra.set("xovt", "3");
            extra.set("cbrand", "mozilla");
            extra.set("cbr", "Firefox");
            extra.set("cbrver", "151.0");
            extra.set("c", "MWEB");
            if (clientVersion) extra.set("cver", clientVersion);
            extra.set("cplayer", "UNIPLAYER");
            extra.set("cmodel", "firefox for android");
            extra.set("cos", "Android");
            extra.set("cosver", "12");
            extra.set("cplatform", "MOBILE");
            const url = baseUrl + (baseUrl.includes("?") ? "&" : "?") + extra.toString();

            const langBase = t.languageCode || "und";
            const language = t.kind === "asr" ? `${langBase}-auto` : langBase;

            // Plumb videoId + visitorData under a minimal `sabr` block
            // so JsonHelper.parse picks them up the same way it does for
            // SABR variants — no schema changes. TimedTextStrategy uses
            // them to mint a PoToken via PoTokenGenerator.generate(...).
            const videoIdForPot = playerResponse?.videoDetails?.videoId;
            const visitorDataForPot = playerResponse?.responseContext?.visitorData
                || (typeof cachedVisitorData === "string" ? cachedVisitorData : null);

            const message = {
                type: "timedtext",
                url,
                origin: videoUrl,
                name: videoTitle,
                language,
                headers,
                tabId,
                request: details.requestId,
                incognito
            };
            if (videoIdForPot && visitorDataForPot) {
                message.sabr = {
                    videoId: videoIdForPot,
                    visitorData: visitorDataForPot
                };
            }
            await sendYouTubeNative(message);
            emitted++;
        }
        log(`[Captions] Emitted ${emitted}/${tracks.length} caption track(s) for ${videoUrl}`);
    } catch (e) {
        warn(`[Captions] Failed to emit captions: ${e?.message || e}`);
    }
}

async function processVideo(details, videoId) {
    // A pool page is not the user's: it hands a download its session
    // (runHiddenSession) and is never captured.
    if (hiddenTabs.has(details._resolvedTabId ?? details.tabId)) return "hidden-page";
    // Universal canary gate. Multiple paths trigger processVideo
    // (tabs.onUpdated, webRequest.onHeadersReceived, intercept, embed,
    // content-script messages). Only the tabs.onUpdated path was checking
    // for yt-dlp-wins. The others would happily run the full pipeline for
    // it, including setTimeout-based waits and nativeFetch — all wasted
    // work for a URL YouTube always returns ERROR for.
    //
    // More importantly: every call here costs an entry in the JS event
    // loop's pending-callback queue. Reproductions show that subsequent
    // setTimeout callbacks stop firing after a yt-dlp-wins processVideo
    // is in flight, breaking the extension for real video clicks.
    if (videoId === 'yt-dlp-wins') {
        log(`[Process] Skipping yt-dlp-wins canary (videoId always returns ERROR)`);
        return;
    }

    const _t0 = Date.now();
    log(`[Process] Starting for ${videoId}`);
    let _stage = 'init';
    let _exitMode = 'unknown';
    try {
        const videoUrl = `https://www.youtube.com/watch?v=${videoId}`;
        // MWEB URL for HTML fetch — must match the browser's context (m.youtube.com)
        // to get a serverAbrStreamingUrl with c=MWEB that works with mobile origin/headers.
        // Desktop www.youtube.com gives c=WEB URLs which reject MWEB SABR requests.
        const mwebVideoUrl = `https://m.youtube.com/watch?v=${videoId}`;

        // Cookie wait removed. The youtubeCookie global is populated at extension
        // startup by the browser-state capture path; if it's missing, content.js
        // hasn't run yet on any tab, which means there's nothing to wait for.
        // Previously this used setTimeout(300ms) as a buffer, but setTimeout
        // becomes unreliable in this WebExtension after GeckoView session-store
        // faults (eventDispatcher = undefined breaks the macrotask scheduler).
        // The HTML fetch path will fall back to minimal cookies if youtubeCookie
        // is empty, so a missing cookie at this point isn't fatal.
        _stage = 'cookie-check';

        // =====================================================================
        // Strategy 1: Use intercepted /player API response (SPA navigations)
        // The filterResponseData interceptor captures the browser's own API
        // call — fully authenticated, zero extra network calls.
        // =====================================================================

        let playerResponse = null;
        let streamSource = null;

        // Check if interceptor already captured a response
        const intercepted = takeInterceptedResponse(videoId);
        if (intercepted) {
            playerResponse = intercepted;
            streamSource = "intercepted";
            log(`[Process] Using intercepted API response for ${videoId}`);
        }

        // An in-page navigation: the page asks for the watch data itself.
        // Wait for that answer and use it.
        if (!playerResponse && details._inPage) {
            _stage = 'watch-wait';
            await waitForTabWatchResponse(details._resolvedTabId);
            const late = takeInterceptedResponse(videoId);
            if (late) {
                playerResponse = late;
                streamSource = "intercepted";
                log(`[Process] Using the page's own watch response for ${videoId}`);
            }
        }

        // A full page load: the page built its player from the answer in its
        // own HTML, which no request filter saw. Ask the tab's player for it,
        // so the capture is the page's own stream session (the n the page
        // player sends for it then applies, whatever its build) rather than
        // a second session from a fetch of our own.
        const pageTabId = details._resolvedTabId ?? details.tabId;
        let pageSession = null;
        let captureVisitor = null;   // this capture's session's visitor (see sabrData)
        if (!playerResponse && pageTabId >= 0 && await tabShowsVideo(pageTabId, videoId, details)) {
            _stage = 'page-player';
            const fromPage = await readTabPlayerResponse(pageTabId, videoId);
            if (fromPage && fromPage.pr) {
                playerResponse = fromPage.pr;
                pageSession = fromPage;
                streamSource = "intercepted-page";
                log(`[Process] Using the page player's own response for ${videoId}`);
            }
        }

        // Intercept-wait removed. In practice, every observed processVideo flow
        // uses streamSource="html" — the player API XHR interceptor never fires
        // for MWEB because YouTube embeds playerResponse in the page HTML, not
        // in a separate XHR. The 800ms setTimeout wait was dead time.
        //
        // The intercept fast-path is still checked SYNCHRONOUSLY above for the
        // case where the XHR did arrive before processVideo ran. We just don't
        // wait for one that hasn't arrived yet.
        _stage = 'intercept-skipped';

        // =====================================================================
        // Strategy 2: Extract from page HTML (first page load)
        // First navigation to youtube.com has ytInitialPlayerResponse embedded
        // in the HTML — no XHR call, so the interceptor doesn't fire.
        // Also needed for visitor data extraction.
        // =====================================================================

        let html = null;

        if (!playerResponse) {
            _stage = 'cookies-collect';
            let browserCookies = "";
            if (youtubeCookie) {
                browserCookies = youtubeCookie;
            } else {
                // Time-bound the cookies API. browser.cookies.getAll can hang
                // indefinitely after the GeckoView session-store fault — and
                // since this runs before any nativeFetch, a hang here means
                // [Port] postMessage is never reached.
                try {
                    const cookies = await Promise.race([
                        browser.cookies.getAll({ domain: ".youtube.com" }),
                        new Promise((_, rej) => setTimeout(() => rej(new Error("cookies.getAll timeout")), 1500))
                    ]);
                    if (cookies && cookies.length > 0) browserCookies = cookies.map(c => `${c.name}=${c.value}`).join("; ");
                } catch (e) {
                    warn(`[Process] cookies.getAll failed/timed out: ${e.message}`);
                }
            }
            _stage = 'cookies-done';

            const minimalCookies = "PREF=hl=en&tz=UTC; SOCS=CAI";

            function buildHeaders(cookieString) {
                return [
                    // Use mobile Firefox UA to get MWEB response with c=MWEB streaming URL
                    { name: "User-Agent", value: MOBILE_UA },
                    { name: "Accept", value: PAGE_FETCH_HEADERS["Accept"] },
                    { name: "Accept-Language", value: PAGE_FETCH_HEADERS["Accept-Language"] },
                    { name: "Sec-Fetch-Mode", value: PAGE_FETCH_HEADERS["Sec-Fetch-Mode"] },
                    { name: "Accept-Encoding", value: PAGE_FETCH_HEADERS["Accept-Encoding"] },
                    { name: "Connection", value: PAGE_FETCH_HEADERS["Connection"] },
                    { name: "Cookie", value: cookieString }
                ];
            }

            const cookieStrategies = browserCookies
                ? [browserCookies, minimalCookies]
                : [minimalCookies];

            for (const cookieString of cookieStrategies) {
                try {
                    // Fetch m.youtube.com to get MWEB playerResponse with c=MWEB streaming URL.
                    // Tightened timeout from default 15s → 8s. The native fetch uses OkHttp
                    // directly (independent of GeckoView tabs/sessions), so a stuck reply
                    // means the network or YouTube itself is slow. 8s is plenty for any
                    // working response and lets the queue recover faster when YouTube is
                    // throttling the device or DNS is misbehaving.
                    _stage = 'html-fetch';
                    const nativeResp = await nativeFetch(mwebVideoUrl, buildHeaders(cookieString), { timeoutMs: 8000 });
                    if (!nativeResp?.html || nativeResp.html.length < 10000) continue;

                    const prMatch = nativeResp.html.match(/ytInitialPlayerResponse\s*=\s*({.+?});/s);
                    if (!prMatch) continue;

                    const pr = JSON.parse(prMatch[1]);
                    const status = pr.playabilityStatus?.status;

                    if (status === "OK") {
                        html = nativeResp.html;
                        playerResponse = pr;
                        streamSource = "html";
                        log(`[Process] Extracted playerResponse from HTML for ${videoId}`);
                        break;
                    }
                    log(`[Process] HTML status: ${status} with ${cookieString === browserCookies ? 'browser' : 'minimal'} cookies`);
                } catch (e) {
                    log(`[Process] HTML fetch failed: ${e.message}`);
                }
            }

            // JS fetch fallback for HTML
            if (!playerResponse) {
                try {
                    const response = await fetch(mwebVideoUrl, { headers: {
                        ...PAGE_FETCH_HEADERS,
                        "User-Agent": MOBILE_UA,
                        "Cookie": browserCookies || minimalCookies
                    } });
                    if (response.ok) {
                        const text = await response.text();
                        const prMatch = text.match(/ytInitialPlayerResponse\s*=\s*({.+?});/s);
                        if (prMatch) {
                            const pr = JSON.parse(prMatch[1]);
                            if (pr.playabilityStatus?.status === "OK") {
                                html = text;
                                playerResponse = pr;
                                streamSource = "html-jsfetch";
                            }
                        }
                    }
                } catch (e) {}
            }
        }

        // Extract visitor data from HTML (always useful for fallback auth)
        if (html) {
            const vdMatch = html.match(/["']VISITOR_DATA["']\s*:\s*["']([^"']+)["']/) || html.match(/"visitorData"\s*:\s*"([^"]+)"/);
            if (vdMatch) { cachedVisitorData = vdMatch[1]; captureVisitor = vdMatch[1]; }
        }
        // Also from playerResponse
        if (playerResponse?.responseContext?.visitorData) {
            cachedVisitorData = playerResponse.responseContext.visitorData;
            captureVisitor = playerResponse.responseContext.visitorData;
        }
        // The page's own session names its visitor: it wins over the HTML
        // fetched for the listing, which is a session of our own.
        if (pageSession?.visitorData) {
            cachedVisitorData = pageSession.visitorData;
            captureVisitor = pageSession.visitorData;
        }

        // What kind of session produced this streaming URL: the facts a
        // refused PO token is diagnosed from. Names and flags only, never a
        // cookie's value.
        if (DEBUG) {
            try {
                const visitorIdOf = (vd) => {
                    try {
                        const b = atob(decodeURIComponent(vd).replace(/-/g, "+").replace(/_/g, "/"));
                        return b.substring(2, 13);
                    } catch (e) { return "?"; }
                };
                const cookieNames = (youtubeCookie || "").split(";")
                    .map(c => c.trim().split("=")[0]).filter(Boolean);
                const has = (n) => cookieNames.includes(n);
                const cfgVd = html ? (html.match(/["']VISITOR_DATA["']\s*:\s*["']([^"']+)["']/) || [])[1] : null;
                const prVd = playerResponse?.responseContext?.visitorData || null;
                const flag = (name) => {
                    if (!html) return "no-html";
                    const m = html.match(new RegExp(name + "(?:=|%3D|\\\\u003d)(\\w+)"));
                    return m ? m[1] : "absent";
                };
                log(`[Session] ${videoId} source=${streamSource}`
                    + ` cookies=${cookieNames.length}`
                    + ` visitorCookie=${has("VISITOR_INFO1_LIVE")} yec=${has("__Secure-YEC")}`
                    + ` login=${has("SAPISID") || has("__Secure-3PAPISID")} loginInfo=${has("LOGIN_INFO")}`
                    + ` socs=${has("SOCS")} consent=${has("CONSENT")}`
                    + ` loggedIn=${html ? /"LOGGED_IN"\s*:\s*true/.test(html) : "no-html"}`
                    + ` datasync=${html ? /"DATASYNC_ID"\s*:\s*"[^"]+"/.test(html) : "no-html"}`
                    + ` cfgVisitor=${cfgVd ? visitorIdOf(cfgVd) + "/" + cfgVd.length : "none"}`
                    + ` pageVisitor=${pageSession?.visitorData ? visitorIdOf(pageSession.visitorData) + "/" + pageSession.visitorData.length : "none"}`
                    + ` prVisitor=${prVd ? visitorIdOf(prVd) + "/" + prVd.length : "none"}`
                    + ` contentPot=${flag("html5_generate_content_po_token")}`
                    + ` sessionPot=${flag("html5_generate_session_po_token")}`
                    + ` playability=${playerResponse?.playabilityStatus?.status}`
                    + ` potInPr=${!!playerResponse?.streamingData?.serviceIntegrityDimensions}`);
            } catch (e) {
                log(`[Session] diagnostics failed: ${e?.message || e}`);
            }
        }

        let videoTitle = playerResponse?.videoDetails?.title || "Unknown";
        // The channel, not the video's own description: the capture's
        // description is the clip's author everywhere (an X post's "@handle"),
        // and shortDescription — often paragraphs of links — made the Info
        // sheet unreadable (2026-12).
        let videoDescription = playerResponse?.videoDetails?.author
            || playerResponse?.microformat?.playerMicroformatRenderer?.ownerChannelName || "";
        const thumbnails = playerResponse?.videoDetails?.thumbnail?.thumbnails;
        const thumbnailUrl = thumbnails?.length ? thumbnails[thumbnails.length - 1].url : "";

        // =====================================================================
        // Process the player response (intercepted or HTML)
        // Build variants + SABR data from whatever we got
        // =====================================================================

        if (playerResponse?.streamingData) {
            const streamingData = playerResponse.streamingData;
            const adaptiveFormats = streamingData.adaptiveFormats || [];
            log(`[Process] streamingData [${streamSource}]: ${adaptiveFormats.length} adaptive, SABR=${!!streamingData.serverAbrStreamingUrl}${playerResponse.videoDetails?.isLive === true ? ", live" : ""}`);

            // Build SABR data
            let sabrData = null;
            const sabrUrl = streamingData.serverAbrStreamingUrl || null;
            const sabrConfig = streamingData.videoPlaybackUstreamerConfig
                || playerResponse?.playerConfig?.mediaCommonConfig?.mediaUstreamerRequestConfig?.videoPlaybackUstreamerConfig
                || null;

            if (sabrUrl && sabrConfig) {
                const sabrFormats = [];
                for (const fmt of adaptiveFormats) {
                    const mime = fmt.mimeType || "";
                    const codecMatch = mime.match(/codecs="([^"]+)"/);
                    const codec = codecMatch ? codecMatch[1].split(",")[0].trim() : "";
                    sabrFormats.push({
                        itag: fmt.itag,
                        lastModified: fmt.lastModified || "0",
                        xtags: fmt.xtags || "",
                        mimeType: mime, codec,
                        width: fmt.width || 0, height: fmt.height || 0,
                        bitrate: fmt.bitrate || 0, fps: fmt.fps || 0,
                        sampleRate: fmt.audioSampleRate || "0",
                        channels: fmt.audioChannels || 0,
                        contentLength: fmt.contentLength || "0",
                        audioTrackId: fmt.audioTrack?.id || "",
                        audioTrackDisplayName: fmt.audioTrack?.displayName || "",
                        audioIsDefault: fmt.audioTrack?.audioIsDefault === true
                    });
                }
                sabrData = {
                    serverAbrStreamingUrl: sabrUrl,
                    videoPlaybackUstreamerConfig: sabrConfig,
                    formats: sabrFormats,
                    videoId: videoId,
                    // This capture's own visitor: the shared cachedVisitorData is
                    // rewritten by every capture running alongside (a page with
                    // many embeds), and a token minted for another session's
                    // visitor is never accepted for this stream.
                    visitorData: captureVisitor || null,
                    clientVersion: null
                };
                // Extract client version for CDN cver= matching
                // Tier 0: the page's own session (a capture from its player)
                if (pageSession?.clientVersion) {
                    sabrData.clientVersion = pageSession.clientVersion;
                }
                // Tier 1: HTML page (MWEB / direct fetch path)
                if (!sabrData.clientVersion && html) {
                    const cvMatch = html.match(/["']INNERTUBE_CLIENT_VERSION["']\s*:\s*["']([^"']+)["']/)
                        || html.match(/"clientVersion"\s*:\s*"([^"]+)"/);
                    if (cvMatch) {
                        sabrData.clientVersion = cvMatch[1];
                    }
                }
                // Tier 2: intercepted playerResponse metadata (SPA / XHR path)
                if (!sabrData.clientVersion && playerResponse?.responseContext?.serviceTrackingParams) {
                    for (const stp of playerResponse.responseContext.serviceTrackingParams) {
                        const cvParam = stp.params?.find(p => p.key === "cver");
                        if (cvParam?.value) {
                            sabrData.clientVersion = cvParam.value;
                            break;
                        }
                    }
                }
                log(`[Process] SABR data ready: ${sabrFormats.length} formats (cver=${sabrData.clientVersion})`);
            }

            // The listing: titles, qualities and the stream data that names
            // them. Nothing here is downloaded as it is: a download takes its
            // stream session (URL with the player's own n, token, config)
            // from a hidden watch page's real player (runHiddenSession), so
            // no n is solved and no token is minted here.
            if (sabrData) {
                const sabrBuilt = buildSabrOnlyVariants(sabrData);
                const sabrVariants = sabrBuilt.variants;
                if (sabrVariants.length > 0) {
                    const streamHeaders = getBrowserHeaders();
                    const duration = parseInt(playerResponse.videoDetails?.lengthSeconds || "0", 10) * 1000;
                    const message = {
                        type: "variants", url: videoUrl, origin: videoUrl,
                        name: videoTitle, description: videoDescription, img: thumbnailUrl,
                        duration, headers: streamHeaders,
                        tabId: details._resolvedTabId ?? details.tabId,
                        request: details.requestId,
                        variants: sabrVariants, audioTracks: sabrBuilt.audioTracks,
                        sabr: sabrData,
                        skipProbe: true   // itag-based SABR metadata; no probe needed
                    };
                    await sendYouTubeNative(message);
                    log(`[Process] Sent ${sabrVariants.length} SABR variant(s) to native: ${videoId} [${streamSource}] (SABR-only)`);
                    await emitYouTubeCaptions(details, playerResponse, videoTitle, videoUrl);
                    _exitMode = 'sent-sabr-only';
                    return;
                }

            }

        }

        // =====================================================================
        // End of extraction strategies.
        //
        // Previously this fell through to an ANDROID_VR innertube fallback,
        // but YouTube has tightened that client: in practice it returns
        // playabilityStatus=ERROR for every video the web client couldn't
        // already extract (including age-gated, region-locked, and private
        // videos). Removing it eliminates ~200ms of useless latency and the
        // confusing `[ANDROID_VR] Rejected` errors in logs.
        //
        // If HTML extraction yielded nothing usable, we're done. The native
        // downloader will surface the failure to the user.
        // =====================================================================

        logError(`[Process] No streams available from any source for ${videoId}`);
        _exitMode = 'no-streams';

    } catch (e) {
        _exitMode = 'error';
        logError(`[Process] Error for ${videoId} (stage=${_stage}):`, e);
    } finally {
        if (_exitMode === 'unknown') _exitMode = 'returned';
        const _dt = Date.now() - _t0;
        // Always emit one line per processVideo call so silent hangs/returns
        // are visible. If the function ran to a normal "Sent N variant(s)"
        // success, _exitMode stays 'returned' but the dt is small. If a
        // nativeFetch hung and never resolved, _dt will be huge or this line
        // simply never appears (which is itself a strong signal).
        log(`[Process] EXIT ${videoId} stage=${_stage} mode=${_exitMode} dt=${_dt}ms`);
    }
    // How it ended, for a caller that must know whether anything was emitted
    // (the facade hand-over below); every other caller ignores it.
    return _exitMode;
}

/**
 * Build variants from SABR format metadata when no direct URLs are available.
 * Used when the intercepted web response has SABR data but formats lack URLs.
 * Returns { variants, audioTracks }
 * (audioTracks entries carry no URL here; the SABR FormatId is the identity).
 */
/**
 * A quality's download size in bytes: its video format's contentLength plus
 * the audio's, the two files the download muxes. The Captured sheet and the
 * quality picker show it beside the resolution. 0 when either side doesn't
 * state one (the UI then shows no size rather than half of one).
 */
function pairByteSize(video, audio) {
    const v = Number(video?.contentLength) || 0;
    const a = Number(audio?.contentLength) || 0;
    return v > 0 && a > 0 ? v + a : 0;
}

function buildSabrOnlyVariants(sabrData) {
    // Normalize to selectDefaultAudio's track-field names (SABR format entries
    // carry the audio track under audioTrackId/audioTrackDisplayName)
    const audioFormats = sabrData.formats.filter(f =>
        f.mimeType.startsWith("audio/") && f.codec.toLowerCase().startsWith("mp4a"))
        .map(f => ({
            ...f,
            trackId: f.audioTrackId || "",
            trackDisplayName: f.audioTrackDisplayName || "",
            trackIsDefault: f.audioIsDefault === true
        }));
    const videoFormats = sabrData.formats.filter(f =>
        f.mimeType.startsWith("video/") && (f.codec.toLowerCase().startsWith("avc") || f.codec.toLowerCase().startsWith("av01")));

    if (audioFormats.length === 0 || videoFormats.length === 0) {
        return { variants: [], audioTracks: [] };
    }

    // Original-language track first, best bitrate within it
    const bestAudio = selectDefaultAudio(audioFormats);

    // Same-height codec tie-break: H264 over AV1
    // (universally decodable — see the comment there), AV1 only fills rungs
    // H264 doesn't reach.
    const isAvc = (c) => c.toLowerCase().startsWith("avc") ? 1 : 0;
    videoFormats.sort((a, b) => b.height - a.height
        || (isAvc(b.codec) - isAvc(a.codec))
        || b.bitrate - a.bitrate);
    const seenH = new Set();
    const variants = [];

    for (const vf of videoFormats) {
        if (seenH.has(vf.height)) continue;
        seenH.add(vf.height);
        variants.push({
            url: "", audioUrl: "",
            width: vf.width, height: vf.height,
            videoCodec: vf.codec, audioCodec: bestAudio.codec,
            itag: vf.itag, audioItag: bestAudio.itag,
            size: pairByteSize(vf, bestAudio),
            videoLastModified: vf.lastModified, videoXtags: vf.xtags,
            audioLastModified: bestAudio.lastModified, audioXtags: bestAudio.xtags,
            // Per-variant track id (the SABR audio track the variant asks for)
            audioTrackId: bestAudio.trackId || ""
        });
    }
    return { variants, audioTracks: buildAudioTrackOptions(audioFormats, bestAudio) };
}

// =============================================================================
// PLAYER API RESPONSE INTERCEPTOR
// Intercepts the browser's own /youtubei/v1/player XHR responses using
// filterResponseData. The browser handles all auth — we just read the data.
// This gives us SABR URL + ustreamer config + format metadata for free.
//
// Three scenarios:
// 1. SPA navigation (most common): browser fires XHR to /player → we capture it
// 2. First page load: playerResponse is embedded in HTML (ytInitialPlayerResponse)
//    → no XHR, interceptor doesn't fire, processVideo falls back to HTML extraction
// 3. Embedded iframe: /embed/ID loads its own /player XHR → we capture it
// =============================================================================

browser.webRequest.onBeforeRequest.addListener(
    (details) => {
        if (details.method !== "POST") return;

        const watchTab = details.tabId;
        let filter;
        try { filter = browser.webRequest.filterResponseData(details.requestId); }
        catch (e) { return; }
        if (watchTab >= 0) watchRequestStarted(watchTab);
        const chunks = [];
        let bytes = 0;
        let overflow = false;

        filter.ondata = event => {
            bytes += event.data.byteLength;
            if (!overflow) {
                if (bytes > INTERCEPT_BODY_MAX_BYTES) {
                    overflow = true;
                    chunks.length = 0;   // release the copy; keep passing through
                } else {
                    chunks.push(new Uint8Array(event.data));
                }
            }
            filter.write(event.data); // pass through unmodified to browser
        };

        filter.onstop = () => {
            filter.close();
            if (overflow) { watchRequestEnded(watchTab); return; }
            try {
                const totalLength = chunks.reduce((sum, c) => sum + c.length, 0);
                const combined = new Uint8Array(totalLength);
                let offset = 0;
                for (const chunk of chunks) {
                    combined.set(chunk, offset);
                    offset += chunk.length;
                }

                const responseText = new TextDecoder().decode(combined);
                // /player answers the player response itself; get_watch
                // answers a list whose first part holds it.
                const parsed = JSON.parse(responseText);
                const holder = Array.isArray(parsed)
                    ? (parsed.find(x => x && x.playerResponse) || {})
                    : (parsed && parsed.playerResponse ? parsed : null);
                const playerResponse = holder ? holder.playerResponse : parsed;
                if (holder && playerResponse && !playerResponse.responseContext
                        && holder.responseContext) {
                    playerResponse.responseContext = holder.responseContext;
                }

                if (playerResponse?.playabilityStatus?.status !== "OK") return;

                const videoId = playerResponse?.videoDetails?.videoId;
                if (!videoId) return;

                const streamingData = playerResponse.streamingData;
                if (!streamingData) return;

                const adaptiveCount = streamingData.adaptiveFormats?.length || 0;
                const hasSabr = !!streamingData.serverAbrStreamingUrl;
                const hasUstreamer = !!(streamingData.videoPlaybackUstreamerConfig
                    || playerResponse?.playerConfig?.mediaCommonConfig?.mediaUstreamerRequestConfig?.videoPlaybackUstreamerConfig);

                log(`[Intercept] Captured player response for ${videoId}`
                    + ` (${adaptiveCount} formats, SABR=${hasSabr}, ustreamer=${hasUstreamer})`);

                // Store for processVideo to pick up (self-expiring, capped)
                storeInterceptedResponse(videoId, playerResponse);

                // Trigger processing if tabs.onUpdated already fired for this video
                // (SPA navigations: tab URL changes → processVideo starts → waits for intercept)
                // If processVideo hasn't been triggered yet, tabs.onUpdated will handle it
                const tabId = details.tabId;
                if (tabId >= 0) {
                    setTimeout(() => {
                        if (trackVideo(tabId, videoId)) {
                            log(`[Intercept] Triggering processVideo for ${videoId}`);
                            processVideo({
                                url: `https://www.youtube.com/watch?v=${videoId}`,
                                tabId,
                                _resolvedTabId: tabId,
                                requestId: `intercept-${tabId}-${Date.now()}`
                            }, videoId);
                        }
                    }, 100);
                }
            } catch (e) {
                // Not a player response or parse error — ignore
            } finally {
                watchRequestEnded(watchTab);
            }
        };

        filter.onerror = () => {
            try { filter.close(); } catch (e) {}
            watchRequestEnded(watchTab);
        };
    },
    {
        urls: [
            "*://*.youtube.com/youtubei/v1/player*",
            "*://*.youtube.com/youtubei/v1/get_watch*",
            "*://youtubei.googleapis.com/youtubei/v1/player*"
        ],
        types: ["xmlhttprequest"]
    },
    ["blocking", "requestBody"]
);


// A capture of a fresh page load starts on the page's first request, before
// its content script exists: ask again until it answers (it then waits for
// the player itself), within the same budget the player wait has.
// =============================================================================
// HIDDEN PLAYER PAGES — the download pool (HiddenPlayerSessions in Java)
// =============================================================================
// Every YouTube download takes its stream session from a hidden watch page's
// own player: the page player's response (stream URL, ustreamer config,
// formats), its own n for that stream, its own PO token, the page's client
// version and visitor. Java opens the page with &fdh=<lease> and closes
// it when the session arrives (or on failure, a deadline, a stop).
const HIDDEN_TABS_MAX = 16;
const HIDDEN_PLAY_WAIT_MS = 40000;
// A video this short can arrive whole on the first (placeholder) request.
const SHORT_VIDEO_MAX_S = 120;
const HIDDEN_PLAYER_WAIT_MS = 45000;
const hiddenTabs = new Map();          // tabId -> { leaseId, videoId, started }
const hiddenStreamWaiters = new Map(); // "<tabId>:<stream id>" -> { tabId, ei, resolve }
const HIDDEN_MARK_RE = /[?&]fdh=(L\d+)(?:[&#]|$)/;

function markHiddenTab(tabId, leaseId, videoId) {
    if (!(tabId >= 0) || !leaseId || !videoId) return null;
    let entry = hiddenTabs.get(tabId);
    if (!entry || entry.leaseId !== leaseId) {
        entry = { leaseId, videoId, started: false };
        hiddenTabs.delete(tabId);
        hiddenTabs.set(tabId, entry);
        while (hiddenTabs.size > HIDDEN_TABS_MAX) hiddenTabs.delete(hiddenTabs.keys().next().value);
        browser.runtime.sendNativeMessage("youtube", { kind: "hidden-tab", leaseId, tabId }).catch(() => {});
    }
    return entry;
}

// The first navigation carries the mark (fdh=): the tab is known before its
// first request (a redirect may drop it; the content script's hello covers that).
browser.webNavigation.onBeforeNavigate.addListener((d) => {
    if (d.frameId !== 0) return;
    const m = HIDDEN_MARK_RE.exec(d.url || "");
    if (!m) return;
    const videoId = extractVideoId(d.url);
    if (videoId) markHiddenTab(d.tabId, m[1], videoId);
});

browser.tabs.onRemoved.addListener((tabId) => { hiddenTabs.delete(tabId); });

function hiddenSessionFailed(leaseId, reason) {
    log(`[Pool] ${leaseId}: no session (${reason})`);
    browser.runtime.sendNativeMessage("youtube", { kind: "player-session-failed", leaseId, reason }).catch(() => {});
}

function withN(url, n) {
    return url.replace(/([?&]n=)[^&]*/, `$1${encodeURIComponent(n)}`);
}

async function runHiddenSession(tabId, entry) {
    if (entry.started) return;
    entry.started = true;
    const { leaseId, videoId } = entry;
    // A pool page may take as long as its lease allows to hold the video (a
    // slow connection): only a player holding it with no stream ends early.
    const page = await readTabPlayerResponse(tabId, videoId, HIDDEN_PLAYER_WAIT_MS);
    if (!page) {
        hiddenSessionFailed(leaseId, "the page player gave no answer");
        return;
    }
    if (page.blocked) {
        hiddenSessionFailed(leaseId, `${page.blocked}${page.reason ? ": " + page.reason : ""}`);
        return;
    }
    const pr = page.pr;
    const status = pr.playabilityStatus?.status;
    if (status && status !== "OK") {
        hiddenSessionFailed(leaseId, `${status}${pr.playabilityStatus?.reason ? ": " + pr.playabilityStatus.reason : ""}`);
        return;
    }
    const sd = pr.streamingData || {};
    const url = sd.serverAbrStreamingUrl;
    const config = sd.videoPlaybackUstreamerConfig
        || pr.playerConfig?.mediaCommonConfig?.mediaUstreamerRequestConfig?.videoPlaybackUstreamerConfig;
    if (!url || !config) {
        hiddenSessionFailed(leaseId, "no SABR stream");
        return;
    }
    const streamId = streamIdOf(url);
    let ei = "";
    try { ei = new URL(url).searchParams.get("ei") || ""; } catch (e) {}
    let timer = null;
    const waitKey = `${tabId}:${streamId}`;
    let poll = null;
    const first = new Promise((resolve) => {
        const waiter = { tabId, ei, resolve, placeholder: null };
        hiddenStreamWaiters.set(waitKey, waiter);
        const early = entry.early && entry.early.get(`${streamId}:${ei}`);
        if (early) {
            if (early.real) resolve(early.real);
            else waiter.placeholder = early.placeholder;
        }
        timer = setTimeout(() => resolve(null), HIDDEN_PLAY_WAIT_MS);
        // A short video arrives whole in the answer to the first request,
        // which carries only the placeholder: the player never asks again,
        // so the real token never comes. Once the player says it has loaded
        // everything, that first request's session is the session.
        // Only a short video that is not live: at the live edge, or while a
        // pre-roll ad plays, the player can also say "all loaded", and a long
        // or live stream on the placeholder hits the attestation wall.
        const lengthSeconds = Number(pr.videoDetails?.lengthSeconds) || 0;
        const shortVideo = pr.videoDetails?.isLive !== true && lengthSeconds > 0
            && lengthSeconds <= SHORT_VIDEO_MAX_S;
        poll = shortVideo && setInterval(async () => {
            if (!waiter.placeholder) return;
            const all = await browser.tabs.sendMessage(tabId, { type: "fdLoadedAll", videoId, lengthSeconds }, { frameId: 0 })
                .catch(() => false);
            if (all === true) {
                log(`[Pool] ${leaseId}: ${videoId} loaded whole on the first request; its session is the session`);
                resolve(waiter.placeholder);
            }
        }, 1000);
    });
    try {
        const played = await browser.tabs.sendMessage(tabId, { type: "fdPlayHidden", videoId }, { frameId: 0 })
            .catch(() => "no content script");
        log(`[Pool] ${leaseId}: ${videoId} ${played}`);
        const req = await first;
        if (!req) {
            hiddenSessionFailed(leaseId, "the player did not start");
            return;
        }
        const formats = (sd.adaptiveFormats || []).map((f) => ({
            itag: f.itag, lastModified: f.lastModified || "0", xtags: f.xtags || "" }));
        log(`[Pool] ${leaseId}: session for ${videoId} (n=${req.n}, ${formats.length} formats)`);
        browser.runtime.sendNativeMessage("youtube", {
            kind: "player-session", leaseId, videoId,
            url: withN(url, req.n), ustreamerConfig: config, formats,
            clientVersion: page.clientVersion || "", visitorData: page.visitorData || "",
            token: req.token,
            live: !!(pr.videoDetails && pr.videoDetails.isLive === true),
        }).catch(() => {});
    } finally {
        clearTimeout(timer);
        clearInterval(poll);
        hiddenStreamWaiters.delete(waitKey);
    }
}

const PAGE_PLAYER_ASK_MS = 11000;
async function readTabPlayerResponse(tabId, videoId, waitMs = PAGE_PLAYER_ASK_MS) {
    const deadline = Date.now() + waitMs;
    let text = null, answered = false;
    while (!answered && Date.now() < deadline) {
        try {
            text = await Promise.race([
                browser.tabs.sendMessage(tabId, { type: "fdGetPlayerResponse", videoId, waitMs }, { frameId: 0 }),
                new Promise((r) => setTimeout(() => r(undefined), Math.max(0, deadline - Date.now()))),
            ]);
            answered = true;
        } catch (e) {
            await new Promise((r) => setTimeout(r, 300));   // no content script yet
        }
    }
    if (text && typeof text.blocked === "string") {
        log(`[Process] page player will not play ${videoId}: ${text.blocked}`);
        return { blocked: text.blocked.slice(0, 64), reason: typeof text.reason === "string" ? text.reason.slice(0, 300) : null };
    }
    if (!text || typeof text.pr !== "string") {
        log(`[Process] page player gave no response for ${videoId} (${answered ? "none held" : "no answer"})`);
        return null;
    }
    let pr = null;
    try { pr = JSON.parse(text.pr); } catch (e) { return null; }
    if (!pr || String(pr.videoDetails?.videoId || "") !== videoId) return null;
    if (!pr.streamingData?.serverAbrStreamingUrl && !(pr.streamingData?.adaptiveFormats || []).length) return null;
    const str = (v) => (typeof v === "string" && v.length > 0 && v.length < 1000 ? v : null);
    return { pr, visitorData: str(text.visitorData), clientVersion: str(text.clientVersion) };
}


// Only a tab whose top page IS this video's watch or Shorts page has a
// player to ask: an embed's host page, a YouTube home or search page, or a
// page that moved on would only run the wait out.
const EMBED_REQUEST_RE = /^(?:embed-|cs-embed-|facade-)/;
async function tabShowsVideo(tabId, videoId, details) {
    if (EMBED_REQUEST_RE.test(String(details.requestId || ""))) return false;
    let url = details.type === "main_frame" ? details.url : null;
    if (!url) {
        try { url = (await browser.tabs.get(tabId))?.url; } catch (e) { return false; }
    }
    try {
        const u = new URL(url);
        if (!/(^|\.)youtube\.com$/.test(u.hostname)) return false;
        // Its player was just asked, and holds this video.
        if (details._playerHolds && channelLivePath(url)) return true;
        if (!/^\/(watch|shorts\/|live\/)/.test(u.pathname)) return false;
    } catch (e) { return false; }
    return extractVideoId(url) === videoId;
}


function streamIdOf(url) {
    try { return new URL(url).searchParams.get("id") || ""; } catch (e) { return ""; }
}


// First length-delimited field `want` of a protobuf message, or null.
function protoBytesField(bytes, want) {
    let o = 0;
    const varint = () => {
        let v = 0, shift = 0;
        while (o < bytes.length) {
            const b = bytes[o++];
            if (shift < 28) v |= (b & 0x7f) << shift;
            shift += 7;
            if (!(b & 0x80)) return v >>> 0;
        }
        return -1;
    };
    while (o < bytes.length) {
        const key = varint();
        if (key < 0) return null;
        const field = key >>> 3, wire = key & 7;
        if (wire === 0) { if (varint() < 0) return null; }
        else if (wire === 1) o += 8;
        else if (wire === 5) o += 4;
        else if (wire === 2) {
            const len = varint();
            if (len < 0 || o + len > bytes.length) return null;
            if (field === want) return bytes.subarray(o, o + len);
            o += len;
        } else return null;
    }
    return null;
}

function base64Url(bytes) {
    let bin = "";
    for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
    return btoa(bin).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

// A pool page's player: its first request for the stream it was given (its
// tab, its ei; a visible tab playing the same video shares the stream id)
// with a real token hands over that stream's n and the player's own token.
// The first request carries a 10-byte placeholder; the real one follows once
// the player's attestation is done. Other tabs are not read.
browser.webRequest.onBeforeRequest.addListener(
    (details) => {
        if (details.method !== "POST" || !hiddenTabs.has(details.tabId)) return;
        const streamId = streamIdOf(details.url);
        const waiter = hiddenStreamWaiters.get(`${details.tabId}:${streamId}`);
        const raw = details.requestBody && details.requestBody.raw;
        if (!raw || !raw.length) return;
        let total = 0;
        for (const part of raw) { if (part.bytes) total += part.bytes.byteLength; }
        if (!total || total > 65536) return;
        const body = new Uint8Array(total);
        let at = 0;
        for (const part of raw) {
            if (!part.bytes) continue;
            body.set(new Uint8Array(part.bytes), at);
            at += part.bytes.byteLength;
        }
        const streamer = protoBytesField(body, 19);
        const token = streamer ? protoBytesField(streamer, 2) : null;
        log(`[Pool] tab ${details.tabId} stream request ${streamId}${waiter ? "" : " (no waiter)"}, token ${token ? token.length : 0} bytes`);
        if (!token || !token.length || token.length > 4096) return;
        let n = "", ei = "";
        try {
            const q = new URL(details.url).searchParams;
            n = q.get("n") || "";
            ei = q.get("ei") || "";
        } catch (e) {}
        if (!n) return;
        const rec = { n, token: base64Url(token) };
        if (!waiter) {
            // The page's player autoplays: its first requests can come before
            // runHiddenSession is waiting for them. Kept on the tab's entry
            // (gone with the tab), first of each kind, a few streams at most.
            const entry = hiddenTabs.get(details.tabId);
            if (!entry) return;
            entry.early = entry.early || new Map();
            const key = `${streamId}:${ei}`;
            const e = entry.early.get(key) || { placeholder: null, real: null };
            if (token.length >= 16) e.real = e.real || rec;
            else e.placeholder = e.placeholder || rec;
            entry.early.delete(key);
            entry.early.set(key, e);
            while (entry.early.size > 4) entry.early.delete(entry.early.keys().next().value);
            return;
        }
        if (ei !== waiter.ei) return;
        if (token.length >= 16) {
            waiter.resolve(rec);
        } else if (!waiter.placeholder) {
            // The first request's placeholder: the session only when the
            // player never needs another request (runHiddenSession).
            waiter.placeholder = rec;
        }
    },
    { urls: ["*://*.googlevideo.com/videoplayback*"], types: ["xmlhttprequest"] },
    ["requestBody"]
);

// =============================================================================
// LISTENERS
// =============================================================================

const urlToTabCache = new Map();
const URL_TAB_CACHE_TTL = 30 * 1000;

browser.tabs.onUpdated.addListener((tabId, changeInfo, tab) => {
    if (changeInfo.url || changeInfo.status === "complete") {
        const url = tab.url;
        if (url) {
            urlToTabCache.set(url, { tabId, timestamp: Date.now() });
            try { const u = new URL(url); urlToTabCache.set(u.origin + u.pathname, { tabId, timestamp: Date.now() }); } catch {}
        }
    }
    // Trigger on URL change (SPA navigation) or page complete (reload/fresh load)
    const triggerUrl = changeInfo.url || (changeInfo.status === "complete" ? tab.url : null);
    if (triggerUrl) {
        const videoId = extractVideoId(triggerUrl);
        // Skip the "yt-dlp-wins" canary probe: the native FireDown app navigates
        // tab 10001 to https://m.youtube.com/watch?v=yt-dlp-wins as a health
        // check. It's exactly 11 alphanumeric chars so the video ID regex
        // matches it, but YouTube always returns ERROR for this ID. No point
        // running the full extraction pipeline just to fail at every stage.
        const inPage = !!changeInfo.url && tab.status === "complete";
        if (videoId && videoId !== 'yt-dlp-wins' && trackVideo(tabId, videoId)) {
            processVideo({ url: triggerUrl, tabId, _resolvedTabId: tabId, _inPage: inPage, requestId: `tab-${tabId}-${Date.now()}` }, videoId);
        }
        const livePath = videoId ? null : channelLivePath(triggerUrl);
        if (livePath) captureChannelLive(tabId, triggerUrl, livePath, inPage);
    }
});

// Which video a channel's live page plays: its player is asked, the address
// doesn't say. A channel not on air has no player there, and nothing happens.
async function captureChannelLive(tabId, url, path, inPage) {
    const not = inPage ? lastTabVideo.get(tabId) || null : null;
    let videoId = null;
    for (let i = 0; i < 20 && videoId === null; i++) {
        try {
            videoId = await browser.tabs.sendMessage(tabId, { type: "fdPlayerVideoId", path, not }, { frameId: 0 }) || "";
        } catch (e) {
            await new Promise((r) => setTimeout(r, 300));   // no content script yet
        }
    }
    if (typeof videoId !== "string" || !/^[a-zA-Z0-9_-]{11}$/.test(videoId)) return;
    log(`[Live] ${path} plays ${videoId} (tab ${tabId})`);
    if (trackVideo(tabId, videoId)) {
        processVideo({ url, tabId, _resolvedTabId: tabId, _inPage: inPage, _playerHolds: true, requestId: `live-${tabId}-${Date.now()}` }, videoId);
    }
}

browser.tabs.onRemoved.addListener((tabId) => {
    clearTabFromCache(tabId);
    lastTabVideo.delete(tabId);
    watchRequestEnded(tabId);
    watchArrival.delete(tabId);
    for (const [url, entry] of urlToTabCache) { if (entry.tabId === tabId) urlToTabCache.delete(url); }
});

setInterval(() => {
    const now = Date.now();
    for (const [url, entry] of urlToTabCache) { if (now - entry.timestamp > URL_TAB_CACHE_TTL) urlToTabCache.delete(url); }
}, URL_TAB_CACHE_TTL);

async function resolveTabId(details) {
    if (details.tabId >= 0) return details.tabId;
    if (details._resolvedTabId >= 0) return details._resolvedTabId;

    // 1. Check URL-to-tab cache (populated by onUpdated)
    const urlsToCheck = [details.originUrl, details.url, details.documentUrl].filter(Boolean);
    for (const url of urlsToCheck) {
        const cached = urlToTabCache.get(url);
        if (cached && Date.now() - cached.timestamp < URL_TAB_CACHE_TTL) { details._resolvedTabId = cached.tabId; return cached.tabId; }
        try { const base = new URL(url); const bc = urlToTabCache.get(base.origin + base.pathname);
            if (bc && Date.now() - bc.timestamp < URL_TAB_CACHE_TTL) { details._resolvedTabId = bc.tabId; return bc.tabId; }
        } catch {}
    }

    try {
        // 2. For embeds: match the parent page URL (originUrl/documentUrl) against
        //    all open tabs. This avoids the active-tab race condition when the user
        //    switches tabs between the iframe request and the async query.
        const parentUrls = [details.originUrl, details.documentUrl].filter(Boolean);
        if (parentUrls.length > 0) {
            const allTabs = await browser.tabs.query({ currentWindow: true });
            for (const pUrl of parentUrls) {
                try {
                    const pOrigin = new URL(pUrl).origin;
                    const match = allTabs.find(t => t.url && t.url.startsWith(pOrigin));
                    if (match) { details._resolvedTabId = match.id; return match.id; }
                } catch {}
            }
        }

        // 3. Fall back to active tab
        const active = await browser.tabs.query({ active: true, currentWindow: true });
        if (active.length > 0) { details._resolvedTabId = active[0].id; return active[0].id; }

        // 4. Last resort: find any YouTube tab
        const tabs = await browser.tabs.query({ url: "*://*.youtube.com/*" });
        if (tabs.length > 0) { const t = tabs[0]; details._resolvedTabId = t.id; return t.id; }
    } catch (e) {}
    return -1;
}

browser.webRequest.onHeadersReceived.addListener(
    async (details) => {
        const videoId = extractVideoId(details.url);
        if (!videoId) return;
        const tabId = await resolveTabId(details);
        if (trackVideo(tabId, videoId)) { details._resolvedTabId = tabId; processVideo(details, videoId); }
    },
    { urls: [
        "*://*.youtube.com/watch*",
        "*://*.youtube.com/embed/*",
        "*://*.youtube.com/shorts/*",
        "*://*.youtube.com/v/*",
        "*://*.youtube.com/e/*",
        "*://*.youtube.com/live/*",
        "*://*.youtu.be/*",
        "*://youtubei.googleapis.com/*",
        "*://*.youtube-nocookie.com/embed/*",
        "*://*.youtube-nocookie.com/v/*",
        "*://*.youtube-nocookie.com/e/*"
    ], types: ["main_frame", "sub_frame", "xmlhttprequest"] }
);

function captureBrowserState(details) {
    const headers = details.requestHeaders;
    if (!headers) return;

    // Capture cookies (for SAPISID auth)
    const cookieHeader = headers.find(h => h.name.toLowerCase() === "cookie");
    if (cookieHeader?.value) {
        const newCookie = cookieHeader.value.trim();
        if (!youtubeCookie) {
            log(`[Auth] Cookie captured (${newCookie.length} chars)`);
        }
        youtubeCookie = newCookie;
        const sapisidMatch = newCookie.match(/(?:^|;\s*)SAPISID=([^;]+)/);
        if (sapisidMatch) cachedSapiSid = sapisidMatch[1];
    }

    // Capture browser headers for SABR CDN requests.
    // Only from XHR (xmlhttprequest) to get the headers the YouTube player uses,
    // not navigation headers. Skip Cookie/Host/Content-* — managed separately.
    if (details.type === "xmlhttprequest") {
        const SKIP = new Set(["cookie", "host", "content-type", "content-length",
            "accept-encoding", "connection", "te", "pragma", "cache-control"]);
        const filtered = headers
            .filter(h => !SKIP.has(h.name.toLowerCase()))
            .map(h => ({ name: h.name, value: h.value }));
        if (filtered.length > 0) {
            capturedBrowserHeaders = filtered;
        }
    }
}
browser.webRequest.onBeforeSendHeaders.addListener(captureBrowserState, { urls: ["*://*.youtube.com/*"] }, ["requestHeaders"]);

// =============================================================================
// EMBED IFRAME DETECTION
// webNavigation.onCompleted fires reliably for sub_frame navigations in
// GeckoView, unlike webRequest.onHeadersReceived which may be skipped for
// cross-origin iframes when the parent page is not in host_permissions.
// =============================================================================

browser.webNavigation.onCompleted.addListener(
    (details) => {
        // Only care about iframes (frameId > 0), top-level is handled by tabs.onUpdated
        if (details.frameId === 0) return;
        const videoId = extractVideoId(details.url);
        if (!videoId) return;
        const tabId = details.tabId;
        log(`[Embed] webNavigation.onCompleted: video ${videoId} in iframe (tab ${tabId}, frame ${details.frameId})`);
        if (trackVideo(tabId, videoId)) {
            processVideo({ url: details.url, tabId, _resolvedTabId: tabId, requestId: `embed-${tabId}-${Date.now()}` }, videoId);
        }
    },
    { url: [
        { hostContains: "youtube.com" },
        { hostContains: "youtube-nocookie.com" },
        { hostContains: "youtu.be" }
    ] }
);

// Content-script fallback: if content.js detects it's inside an embed iframe,
// it can send { type: "embedVideo", url: location.href } to trigger processing.
browser.runtime.onMessage.addListener((msg, sender) => {
    if (msg?.type === "fdPoolHello" && sender.tab && sender.frameId === 0) {
        const entry = markHiddenTab(sender.tab.id, String(msg.leaseId || ""), String(msg.videoId || ""));
        if (entry) runHiddenSession(sender.tab.id, entry).catch((e) => hiddenSessionFailed(entry.leaseId, e.message));
        return;
    }
    if (msg?.type === "embedVideo" && msg.url) {
        const videoId = extractVideoId(msg.url);
        if (!videoId) return;
        const tabId = sender.tab?.id ?? -1;
        log(`[Embed] Content script reported embed: ${videoId} (tab ${tabId})`);
        if (trackVideo(tabId, videoId)) {
            processVideo({ url: msg.url, tabId, _resolvedTabId: tabId, requestId: `cs-embed-${tabId}-${Date.now()}` }, videoId);
        }
    }
});

// Cross-extension hand-over from the capture extension (downloader@): a
// YouTube embed FACADE on a page it watches — a thumbnail card that creates
// the player iframe only on the tap, so no youtube.com frame exists yet for
// the listeners above to see. The message names the video and the hosting
// tab, which is all processVideo needs: it fetches the watch page itself, as
// the embed-frame path already runs it. The reply says whether anything was
// emitted (the caller releases its claim otherwise); a video this tab
// processed within trackVideo's window is reported as owned. Only the
// sibling extension is heard, by id.
const FACADE_SENDER_ID = "downloader@solarized.dev";
const FACADE_VIDEO_ID_RE = /^[a-zA-Z0-9_-]{11}$/;
const FACADE_EMITTED = new Set(["sent-variants", "sent-sabr-only"]);
if (browser.runtime.onMessageExternal) {
    browser.runtime.onMessageExternal.addListener((msg, sender) => {
        if (sender?.id !== FACADE_SENDER_ID || msg?.kind !== "youtube-facade") return undefined;
        const videoId = typeof msg.videoId === "string" && FACADE_VIDEO_ID_RE.test(msg.videoId) ? msg.videoId : null;
        const tabId = Number.isInteger(msg.tabId) ? msg.tabId : -1;
        if (!videoId || tabId < 0) return Promise.resolve(false);
        if (!trackVideo(tabId, videoId)) {
            log(`[Facade] ${videoId} already processed for tab ${tabId}`);
            return Promise.resolve(true);
        }
        log(`[Facade] Embed facade on tab ${tabId}: ${videoId}`);
        const url = typeof msg.embedUrl === "string" && msg.embedUrl.startsWith("https://")
            ? msg.embedUrl : `https://www.youtube.com/embed/${videoId}`;
        const details = { url, tabId, _resolvedTabId: tabId, requestId: `facade-${tabId}-${Date.now()}` };
        return processVideo(details, videoId).then((mode) => FACADE_EMITTED.has(mode));
    });
}


// =============================================================================
// INIT
// =============================================================================

log("[Init] YouTube SABR extension loaded (intercept + HTML)");

connectPort();

(async () => {
    try {
        const tabs = await browser.tabs.query({});
        for (const tab of tabs) {
            if (tab.url) {
                urlToTabCache.set(tab.url, { tabId: tab.id, timestamp: Date.now() });
                try { const u = new URL(tab.url); urlToTabCache.set(u.origin + u.pathname, { tabId: tab.id, timestamp: Date.now() }); } catch {}
            }
        }
        log(`[Init] Cached ${urlToTabCache.size} URLs from ${tabs.length} existing tabs`);
    } catch (e) {}
})();