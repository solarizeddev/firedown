// Page-world state media handlers (generic page-state-bridge backend) plus the
// Mega.nz folder/file handlers — split verbatim out of the former
// parser-background.js. The old typeof-guarded globalThis reads of
// matchInParserBlocklist / __getAmbientHeaders are now real module imports —
// the guards existed only because the classic script ran before the deferred
// modules published them, which module evaluation order makes impossible.
import { log, sendNative, sendVariants, enumerateMasterNative, decodeHtmlEntities, registerMessageHandler, nameClip,
    tabClaims } from './common.js';
import { matchInParserBlocklist } from '../parser-blocklist.js';
import { getAmbientHeaders, dropDefaultPort, claimPlayerMedia, claimMaster, withFrameCaption, catcherCaptured, catcherCopiesOf, askFrameMeta,
    clipMetaOf, capturedRequestHeaders } from '../requests.js';

// Page-world state media (generic): any site that inlines its media into page
// state
// ----------------------------------------------------------------------------
// Some sites SSR-inline the playurl into a page-world JS global and fire no
// playurl XHR (a devalue IIFE carrying player.playUrl.dash.{video[],audio[]}).
// The wire and the DOM both miss it; only page-world JS can read it. The
// generic page-state-bridge.js content script (ONE file, <all_urls>, reads via
// the Xray wrappedJSObject waiver — no inject/WAR/CSP, no per-site files)
// finds the DASH slice, builds video+audio variants, and posts them here.
//
// Each rep's baseUrl is ONE complete .m4s track (DASH SegmentBase, byte-range
// accessed) — not a segment list — so {url: video, audioUrl: audio} routes to
// FFmpegMergeStrategy, which muxes the two whole-track files natively
// (FFmpegOkhttp does the range fetches). No ffmpeg.wasm.
//
// Referer: anti-leech CDNs check the page origin (some truncate without one),
// so we attach the page's own origin generically, no per-site host check.
// ============================================================================

// Every URL a bridge payload holds — the emitted variants/master plus the
// `siblings` the bridge folded into this one entity (a mixed HLS+progressive
// group emits the master and lists its mp4 renditions here) — handed to the
// generic catcher as the frame's claim (requests.js claimPlayerMedia), so
// neither the wire nor the content-script scrape emits the same clip again.
function claimUrlsOf(p) {
    const urls = [];
    if (typeof p.url === "string") urls.push(p.url);
    if (Array.isArray(p.variants)) {
        for (const v of p.variants) {
            if (v && typeof v.url === "string") urls.push(v.url);
            if (v && typeof v.audioUrl === "string") urls.push(v.audioUrl);
        }
    }
    if (Array.isArray(p.siblings)) {
        for (const u of p.siblings) if (typeof u === "string") urls.push(u);
    }
    return urls;
}

// The URLs of a bridge payload that ARE its clip, for the catcher-captured
// check: the URL it posts, and every manifest folded beside it (Brightcove's
// http and https copies of one master). A progressive sibling is a rendition
// the player may fetch on its own; the catcher capturing one does not make
// the master's ladder a duplicate.
// The bridge posts URLs as the page's state spells them; the native side
// compares them with the wire's, which never carries an explicit default
// port (requests.js urlKey).
function canonicalPayload(p) {
    if (typeof p.url === "string") p.url = dropDefaultPort(p.url);
    if (Array.isArray(p.siblings)) p.siblings = p.siblings.map((u) => (typeof u === "string" ? dropDefaultPort(u) : u));
    if (Array.isArray(p.variants)) {
        for (const v of p.variants) {
            if (v && typeof v.url === "string") v.url = dropDefaultPort(v.url);
            if (v && typeof v.audioUrl === "string") v.audioUrl = dropDefaultPort(v.audioUrl);
        }
    }
}

function clipUrlsOf(p, primaryUrl) {
    const urls = [primaryUrl];
    if (Array.isArray(p.siblings)) {
        for (const u of p.siblings) {
            if (typeof u === "string" && /\.(?:m3u8|mpd)(?:[?#]|$)/i.test(u)) urls.push(u);
        }
    }
    return urls;
}

// The name and picture of a clip the bridge could only give the page's title
// (titleFromPage: a plain <audio> in a custom player, a DOM <video> with no
// label of its own): the frame's content script is asked, as for a wire
// capture (requests.js askFrameMeta), and what it says about THIS clip — its
// card, its player's config, a declaration of its URL — replaces the page's
// title. Null when the frame names nothing of its own, or does not answer.
async function frameClipMeta(p, sender, tabId, primaryUrl) {
    if (!p.titleFromPage || tabId < 0 || typeof sender.frameId !== "number") return null;
    try {
        return clipMetaOf(await askFrameMeta(tabId, sender.frameId, primaryUrl));
    } catch (_) {
        return null;
    }
}

// The catcher sent this clip already, under the page's title or one its frame
// gave it; the bridge read the player's own name for it. The name goes to the
// native side as a capture of the same URL, which the repository refuses as
// a duplicate and takes the name from (a later copy that names the clip
// renames one listed with the page's title, or with no name at all). It
// carries the headers the catcher's copy carries: when it lands first, it is
// the one probed.
function nameCatcherCopy(details, url, pageUrl, title, img) {
    if (!title || typeof url !== "string") return;
    log("PAGE-STATE", `name the catcher's copy`, { url: url.slice(0, 80), title });
    const message = { type: "media", url, origin: pageUrl, tabId: details.tabId, request: details.requestId,
        name: decodeHtmlEntities(title), description: decodeHtmlEntities(title) };
    if (img) message.img = img;
    const headers = capturedRequestHeaders(details.tabId, url, pageUrl);
    if (headers.length) message.requestHeaders = headers;
    sendNative(message);
}

// The catcher's copies of these URLs, under the URL each was sent with (the
// same file under a refined query, a redirect target), take the name.
function nameCopiesOf(details, urls, pageUrl, title, img) {
    for (const copy of catcherCopiesOf(details.tabId, urls)) nameCatcherCopy(details, copy, pageUrl, title, img);
}

// Files of this clip the catcher sent before the bridge claimed them (the
// player fetched one of its sources, or was redirected from one): those rows
// take the clip's name.
function nameCatcherCopies(details, p, primaryUrl, pageUrl, title, img) {
    if (!title) return;
    const own = clipUrlsOf(p, primaryUrl).map((u) => String(u).split("#")[0]);
    const named = tabClaims(details.tabId, "catcher-copy-named", 10 * 60 * 1000, 256);
    for (const copy of catcherCopiesOf(details.tabId, claimUrlsOf(p))) {
        if (own.includes(copy) || !named.claim(copy + "\n" + title)) continue;
        nameCatcherCopy(details, copy, pageUrl, title, img);
    }
}

registerMessageHandler("page-state-media", (message, sender) => {
    const p = message.payload;
    if (!p || !Array.isArray(p.variants) || p.variants.length === 0) return;

    const tabId = sender.tab?.id ?? -1;
    const pageUrl = p.origin || sender.tab?.url || "";
    const details = {
        tabId,
        _resolvedTabId: tabId >= 0 ? tabId : undefined,
        url: pageUrl,
        requestId: `page-state-${Date.now()}`
    };
    claimPlayerMedia(tabId, sender.url || pageUrl, claimUrlsOf(p));

    // Attach the page's own origin as Referer so the native re-fetch
    // authenticates against anti-leech CDNs. Generic — derived from the page URL.
    let requestHeaders;
    try {
        requestHeaders = [{ name: "Referer", value: new URL(pageUrl).origin + "/" }];
    } catch (_) {
        requestHeaders = [];
    }

    log("PAGE-STATE", `received ${p.variants.length} variant(s)`, {
        title: p.title, origin: pageUrl.slice(0, 80), tabId
    });

    sendVariants(details, {
        variants: p.variants,
        origin: pageUrl,
        description: p.title,
        name: p.title,
        img: p.img,
        duration: p.durationMs > 0 ? p.durationMs : 0,
        requestHeaders
    });
});

// Progressive (single-URL) media variants read GENERICALLY from any page-world
// player's source/quality list (page-state-bridge readPlayerMedia → emitOneGroup),
// for any site that holds a playable URL in a JS global before the player fetches
// it on play (a custom player config, flashvars, a framework store, …). Some such
// players resolve their list through a same-origin JSON delegate whose body the
// generic catcher rejects (application/json), so nothing is captured until play;
// the bridge reads the list page-world (resolving any delegate) and posts the real
// progressive URLs here. Routed through sendVariants as progressive files
// (skipProbe is auto-set from any page duration). No special requestHeaders — and
// none are needed for the common case: these media URLs are query-signed and
// self-authorizing (verified in practice: the real browser fetch carries no
// Referer/Origin/Cookie). The played URL dedups by URL against this; for known
// CDN families a parser-blocklist.js block also covers a manually-selected
// other-quality URL, otherwise we rely on the URL dedup.
registerMessageHandler("page-state-progressive", (message, sender) => {
    // Fire-and-forget async, like page-state-hls below.
    handlePageStateProgressive(message, sender);
});

async function handlePageStateProgressive(message, sender) {
    const p = message.payload;
    if (!p || !Array.isArray(p.variants) || p.variants.length === 0) return;
    canonicalPayload(p);

    // Skip if a dedicated parser owns this host (same rationale as the HLS path
    // above — avoid the bridge duplicating a parser-owned capture). Check the
    // primary variant URL against the shared blocklist.
    const primaryUrl = p.variants[0] && p.variants[0].url;
    if (typeof primaryUrl === "string" && matchInParserBlocklist(primaryUrl)) {
        log("PAGE-STATE", `skip progressive — parser-owned host`, { url: primaryUrl.slice(0, 80) });
        return;
    }

    const tabId = sender.tab?.id ?? -1;
    const pageUrl = p.origin || sender.tab?.url || "";
    const details = {
        tabId,
        _resolvedTabId: tabId >= 0 ? tabId : undefined,
        url: pageUrl,
        requestId: `page-state-prog-${Date.now()}`
    };
    claimPlayerMedia(tabId, sender.url || pageUrl, claimUrlsOf(p));
    // The catcher already sent this clip (it saw the file first): one row,
    // which takes the player's name for the clip when the bridge has one.
    if (catcherCaptured(tabId, clipUrlsOf(p, primaryUrl))) {
        log("PAGE-STATE", `skip progressive — the catcher sent it`, { url: primaryUrl.slice(0, 80) });
        if (!p.titleFromPage) nameCopiesOf(details, clipUrlsOf(p, primaryUrl), pageUrl, p.title, p.img);
        return;
    }
    let img = p.img;
    let clipTitle = p.title;
    const named = await frameClipMeta(p, sender, tabId, primaryUrl);
    if (named) {
        clipTitle = named.name;
        if (named.img) img = named.img;
        if (catcherCaptured(tabId, clipUrlsOf(p, primaryUrl))) {
            nameCopiesOf(details, clipUrlsOf(p, primaryUrl), pageUrl, clipTitle, img);
            return;
        }
    }
    // An embed titled with its upload filename takes the host page's caption
    // (requests.js frameCaptions — a real title is never replaced).
    const title = withFrameCaption(tabId, sender.url || pageUrl, clipTitle, primaryUrl, !!p.titleFromPage && !named);
    // Only the page's title: a later copy that names the clip may rename it.
    const pageTitled = !!p.titleFromPage && !named && title === clipTitle;
    if (!pageTitled) nameCatcherCopies(details, p, primaryUrl, pageUrl, title, img);

    log("PAGE-STATE", `received ${p.variants.length} progressive variant(s)`, {
        title, origin: pageUrl.slice(0, 80), tabId
    });

    // Replicate the browser's MEDIA-ELEMENT request shape. These URLs are
    // query-signed/self-authorizing (no Referer/Origin/Cookie), but some
    // progressive CDNs 404 a bare GET (and a UA-only ffmpeg probe) and serve the
    // SAME url + token to a real <video> fetch as a 206: the difference is
    // `Accept: video/*` + `Sec-Fetch-Dest: video` + UA/Accept-Language. Send
    // those (NOT Referer/Origin, which such a play omits). Benign for
    // self-authorizing CDNs; a CDN that also fingerprints TLS (JA3/JA4) is still
    // unreachable to OkHttp. A declared-audio group (variant audioOnly) gets the
    // <audio>-element shape instead: Firefox's audio Accept string +
    // Sec-Fetch-Dest: audio; a video-shaped header set on an mp3 is exactly the
    // deviation a header-gating CDN rejects.
    const primaryAudio = !!(p.variants[0] && p.variants[0].audioOnly);
    const requestHeaders = primaryAudio
        ? [
            { name: "Accept", value: "audio/webm,audio/ogg,audio/wav,audio/*;q=0.9,application/ogg;q=0.7,video/*;q=0.6,*/*;q=0.5" },
            { name: "Sec-Fetch-Dest", value: "audio" },
            { name: "Sec-Fetch-Mode", value: "no-cors" },
            { name: "Sec-Fetch-Site", value: "cross-site" }
        ]
        : [
            { name: "Accept", value: "video/webm,video/ogg,video/*;q=0.9,application/ogg;q=0.7,audio/*;q=0.6,*/*;q=0.5" },
            { name: "Sec-Fetch-Dest", value: "video" },
            { name: "Sec-Fetch-Mode", value: "no-cors" },
            { name: "Sec-Fetch-Site", value: "cross-site" }
        ];
    if (typeof p.lang === "string" && p.lang) requestHeaders.push({ name: "Accept-Language", value: p.lang });
    if (typeof p.ua === "string" && p.ua) requestHeaders.push({ name: "User-Agent", value: p.ua });

    sendVariants(details, {
        variants: p.variants,
        origin: pageUrl,
        description: title,
        name: title,
        img,
        duration: p.durationMs > 0 ? p.durationMs : 0,
        requestHeaders,
        // Per-CLIP dedup: a single page can hold MANY distinct clips (multiple
        // players in one document), all with this same page origin — keying dedup
        // on the primary media URL lets each clip through instead of collapsing
        // them to the first. Cross-pass re-emit of the same clip is still gated by
        // the bridge's URL sentKeys + the repository's url-hash dedup.
        dedupKey: primaryUrl,
        pageTitled
    });
}

// HLS master read from a page-world JS player (page-state-bridge findPlayerHls):
// a site whose player fetches the (often obfuscated) master only on PLAY
// (preload:none) is invisible to the wire until the user clicks, but the player
// holds the de-obfuscated url at setup — the bridge reads it and posts it here.
// Routed through the normal HLS-master path (Java OkHttp-enumerates qualities,
// no probe), with the embed iframe's origin as Referer so the master fetch
// authenticates. enumerateMasterNative owns origin dedup; when the user does
// press play the wire sees the SAME signed master URL and the repository dedups
// it by URL, while its raw .ts segments are dropped natively (format==mpegts).
registerMessageHandler("page-state-hls", (message, sender) => {
    // Fire-and-forget async (we owe the bridge no response); the shared router
    // never returns a handler's value, so this can't become a responder.
    handlePageStateHls(message, sender);
});

async function handlePageStateHls(message, sender) {
    const p = message.payload;
    if (!p || typeof p.url !== "string") return;
    canonicalPayload(p);

    // The bridge's generic readers can pick up media on a site that already has
    // a DEDICATED parser (a player exposing the HLS master the parser captures
    // from its own API). The two emits carry different origins and rotating
    // signed tokens, so neither dedup collapses them. So the generic readers
    // consult the parser block-list (the catcher's oracle): a host a parser owns
    // is the parser's. The host-keyed branches (page-state-media, Mega) go
    // through other handlers and are unaffected.
    if (matchInParserBlocklist(p.url)) {
        log("PAGE-STATE", `skip HLS master — parser-owned host`, { url: p.url.slice(0, 80) });
        return;
    }

    const tabId = sender.tab?.id ?? -1;
    const pageUrl = p.origin || sender.tab?.url || "";
    const details = {
        tabId,
        _resolvedTabId: tabId >= 0 ? tabId : undefined,
        url: pageUrl,
        requestId: `page-state-hls-${Date.now()}`
    };
    // Claim BEFORE the origin dedup below: a second master of the same group
    // (Brightcove posts https/http × hls/dash) is "already sent" here, but the
    // frame and its URLs are still this clip's.
    claimPlayerMedia(tabId, sender.url || pageUrl, claimUrlsOf(p));
    // The player's own fetch of it may carry a credential we cannot read.
    const master = claimMaster(tabId, p.url);
    // The catcher already sent this master (the wire saw the player fetch it
    // a moment before the bridge read the player): one row, which takes the
    // player's name for the clip when the bridge has one.
    if (catcherCaptured(tabId, clipUrlsOf(p, p.url))) {
        log("PAGE-STATE", `skip HLS master — the catcher sent it`, { url: p.url.slice(0, 80) });
        if (!p.titleFromPage) nameCopiesOf(details, clipUrlsOf(p, p.url), pageUrl, p.title, p.img);
        return;
    }
    let img = p.img;
    let clipTitle = p.title;
    const named = await frameClipMeta(p, sender, tabId, p.url);
    if (named) {
        clipTitle = named.name;
        if (named.img) img = named.img;
        if (catcherCaptured(tabId, clipUrlsOf(p, p.url))) {
            nameCopiesOf(details, clipUrlsOf(p, p.url), pageUrl, clipTitle, img);
            return;
        }
    }
    // An embed titled with its upload filename takes the host page's caption
    // (requests.js frameCaptions — a real title is never replaced).
    const title = withFrameCaption(tabId, sender.url || pageUrl, clipTitle, p.url, !!p.titleFromPage && !named);
    // Only the page's title: a later copy that names the clip may rename it.
    const pageTitled = !!p.titleFromPage && !named && title === clipTitle;
    if (!pageTitled) nameCatcherCopies(details, p, p.url, pageUrl, title, img);

    // Prefer the REAL ambient headers (the exact Accept-Language / User-Agent
    // Gecko sends) over the bridge's reconstruction. The bridge can only rebuild
    // Accept-Language from navigator.languages, and a format slip there once cost
    // a 403 (missing ";q=0.9"). The catcher (now in this same extension) harvests
    // the real strings off every <all_urls> request and exports them from
    // requests.js (getAmbientHeaders); read them directly (graceful fallback to the bridge's
    // reconstructed p.lang / p.ua if not yet harvested). Both are browser-global,
    // so any request's values are correct for this fetch.
    let realAcceptLanguage = null, realUserAgent = null;
    try {
        const ambient = getAmbientHeaders();
        if (ambient && typeof ambient === "object") {
            if (typeof ambient.acceptLanguage === "string" && ambient.acceptLanguage) realAcceptLanguage = ambient.acceptLanguage;
            if (typeof ambient.userAgent === "string" && ambient.userAgent) realUserAgent = ambient.userAgent;
        }
    } catch (_) { /* ambient headers not yet harvested — use reconstruction */ }

    const acceptLanguage = realAcceptLanguage || p.lang;
    const userAgent = realUserAgent || p.ua;

    // Replicate the player's EXACT master request, because a strong CDN anti-bot
    // rejects ANY deviation from a real browser request (proven on-device: the
    // ONLY difference between a 403 and a 200 was a missing ";q=0.9" on
    // Accept-Language). Every header must byte-match what hls.js's fetch sends:
    // Origin (explicit — OriginInterceptor only derives it same-site), the
    // full-path Referer (the embed iframe URL), the Sec-Fetch-* trio
    // (Sec-Fetch-Site computed, not hardcoded), and Accept-Language + User-Agent
    // (REAL harvested values, else the bridge's navigator-read ones). ffmpeg
    // propagates all of these to the playlist/segment/key sub-requests on
    // download.
    //
    // Ceiling: this matches header VALUES; the strongest systems also fingerprint
    // TLS (JA3/JA4) and header order, which the native OkHttp client can't mimic.
    let requestHeaders;
    try {
        const pageUrlObj = new URL(pageUrl);
        const playerOrigin = pageUrlObj.origin; // scheme://host
        // Sec-Fetch-Site exactly as the browser derives it for this fetch:
        // same-origin / same-site (same registrable domain) / cross-site. The
        // registrable-domain test is a last-two-labels heuristic (no PSL), so a
        // multi-part eTLD like .co.uk would mis-read same-site as cross-site —
        // acceptable here because these stream CDNs live on a different
        // registrable domain than the embed host anyway, so the common answer is
        // cross-site and the heuristic returns it correctly.
        let secSite = "cross-site";
        try {
            const mediaUrl = new URL(p.url);
            const regDomain = (h) => h.split(".").slice(-2).join(".");
            if (mediaUrl.origin === playerOrigin) secSite = "same-origin";
            else if (regDomain(mediaUrl.hostname) === regDomain(pageUrlObj.hostname)) secSite = "same-site";
        } catch (_) {}
        requestHeaders = [
            { name: "Origin", value: playerOrigin },
            { name: "Referer", value: pageUrl },        // full embed iframe URL
            { name: "Sec-Fetch-Dest", value: "empty" },
            { name: "Sec-Fetch-Mode", value: "cors" },
            { name: "Sec-Fetch-Site", value: secSite }
        ];
        if (acceptLanguage) requestHeaders.push({ name: "Accept-Language", value: acceptLanguage });
        if (userAgent) requestHeaders.push({ name: "User-Agent", value: userAgent });
    } catch (_) {
        requestHeaders = [];
    }

    log("PAGE-STATE", `received HLS master`, {
        title, url: p.url.slice(0, 80), origin: pageUrl.slice(0, 80), tabId,
        ambient: !!realAcceptLanguage
    });

    const emit = (url, headers, resend) => {
        // The site's own name for this playlist, asked at each send: its data
        // may arrive between the first one and the credentialed one.
        const known = nameClip(url);
        return enumerateMasterNative(details, {
            url,
            origin: pageUrl,
            name: known ? known.name : title,
            description: known ? known.name : title,
            img: (known && known.img) || img,
            requestHeaders: headers,
            resend,
            measure: true,
            // One clip of several on the page (the bridge's postHlsMaster).
            clipId: (typeof p.clipId === "string" && p.clipId) ? p.clipId.slice(0, 200) : undefined,
            pageTitled: pageTitled && !known,
            siblings: Array.isArray(p.siblings) ? p.siblings : undefined
        });
    };
    if (master.wire) {
        emit(master.wire.url, master.wire.headers);
    } else {
        master.send = (url, headers) => emit(url, headers, true);
        emit(p.url, requestHeaders);
    }
}

// ClearKey keys a page gave its player (page-state-bridge findClearKeys):
// handed to native for this tab's downloads, which decrypt with them and ask
// no license server. Validated again here (16-byte hex both sides, 64 pairs
// at most); never logged.
registerMessageHandler("page-clearkeys", (message, sender) => {
    const tabId = sender.tab?.id;
    const keys = message.keys;
    if (typeof tabId !== "number" || tabId < 0 || !keys || typeof keys !== "object") return;
    const clean = {};
    let n = 0;
    for (const kid of Object.keys(keys)) {
        const key = keys[kid];
        if (/^[0-9a-f]{32}$/.test(kid) && typeof key === "string" && /^[0-9a-f]{32}$/.test(key)) {
            clean[kid] = key;
            if (++n >= 64) break;
        }
    }
    if (!n) return;
    log("PAGE-STATE", "ClearKey keys from the page", { tabId, kids: n, frame: sender.frameId });
    browser.runtime.sendNativeMessage("browser", {
        listener: "pageClearKeys", tabId, frameId: sender.frameId ?? 0,
        incognito: sender.tab?.incognito === true, keys: clean
    }).catch(() => {});
});

// Mega.nz folder link (page-state-bridge extractMega). The folder share key is
// in the URL fragment — invisible to the wire — so the bridge reads it page-world
// and hands us the folder handle + master key. We forward both to native, which
// enumerates the share tree (anonymous cs `f` call), decrypts each node key with
// the master key, and emits one entity per media file. The file bytes are
// AES-CTR ciphertext, so there's nothing to capture off the wire — the native
// MegaStrategy resolves the temp URL and decrypts on download. No origin dedup
// here: the native side dedups per file by its synthetic URL's uid, and re-enumeration is idempotent.
registerMessageHandler("mega-folder", (message, sender) => {
    const p = message.payload;
    if (!p || typeof p.folderHandle !== "string" || typeof p.masterKey !== "string") return;

    const tabId = sender.tab?.id ?? -1;
    const pageUrl = p.origin || sender.tab?.url || "";

    log("MEGA", `folder ${p.folderHandle}`, { origin: pageUrl.slice(0, 80), tabId });

    const message2 = {
        type: "mega-folder",
        url: pageUrl,
        origin: pageUrl,
        folderHandle: p.folderHandle,
        masterKey: p.masterKey,
        tabId,
        requestId: `mega-folder-${Date.now()}`
    };
    if (p.title) message2.name = decodeHtmlEntities(p.title);
    if (p.img) message2.img = p.img;

    sendNative(message2);
});

// Mega.nz single file / embed link (page-state-bridge extractMega). Same story
// as the folder case, but the 256-bit key in the fragment IS the cleartext file
// key (no master-key decryption). The native side fetches the file attributes
// (cs `g` with the public `p` handle, no g:1) for the real name + size, then
// MegaStrategy mints the temp download URL and AES-CTR-decrypts the stream. This
// is also the embedded-video path: the bridge runs in the cross-origin mega.nz
// /embed iframe (all_frames), so a Mega video embedded on a third-party page is
// captured without ever leaving that page.
registerMessageHandler("mega-file", (message, sender) => {
    const p = message.payload;
    if (!p || typeof p.fileHandle !== "string" || typeof p.fileKey !== "string") return;

    const tabId = sender.tab?.id ?? -1;
    const pageUrl = p.origin || sender.tab?.url || "";

    log("MEGA", `file ${p.fileHandle}`, { origin: pageUrl.slice(0, 80), tabId });

    const message2 = {
        type: "mega-file",
        url: pageUrl,
        origin: pageUrl,
        fileHandle: p.fileHandle,
        fileKey: p.fileKey,
        tabId,
        requestId: `mega-file-${Date.now()}`
    };
    if (p.title) message2.name = decodeHtmlEntities(p.title);
    if (p.img) message2.img = p.img;

    sendNative(message2);
});

