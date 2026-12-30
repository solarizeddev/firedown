// Pluto TV — names only. The page-state bridge captures the player's master
// (parsers/page-state.js; the token it needs: requests.js claimMaster), but a
// page has one title for everything it plays: a film's page also runs a live
// channel in the background, and both arrived as "Ver <film> gratis en línea
// | Pluto TV" with Pluto's logo.
//
// The master's URL holds what it plays (/stitch/hls/<episode|channel>/<id>/),
// and Pluto's own data describes that id: the page's __NEXT_DATA__ and its
// JSON answers. Three shapes, read off the live site (2026-12), found by
// walking for them, not by endpoint:
//   film      { contentId, title, description, thumbnailSet[] }, or with its
//             pictures as movieAssets.filepath_* paths
//   episode   the same with seriesTitle, seasonNum, episodeNum
//   channel   { videoContentId, channelName, resolvedfilepathDefaultBackground },
//             and its listings { videoContentId, title: <the programme> }
// The public service-*.clusters.pluto.tv APIs answer other shapes; the web
// page does not call them.
//
// Pluto's synopsis is not passed on: native joins a description to a short
// name, and the file would be called "Headhunters - Un reclutador …".
//
// This module emits NOTHING, so it has no parser-blocklist.js rule: a block
// would only drop the capture it names. A clip nothing described keeps the
// page's title, and a description that arrives after the capture's last send
// does not rename it.
import { log, tryParseJson, filterResponseText, readFilteredBody, registerClipNamer, MetaCache } from './common.js';

const PLUTO_PATTERNS = ["*://*.pluto.tv/*"];
const STITCH_RE = /\/stitch\/(?:hls|dash)\/(?:episode|channel)\/([0-9a-f]{24})\//i;
const ID_RE = /^[0-9a-f]{24}$/i;

// The live guide describes about a thousand channels.
export const plutoMeta = new MetaCache(4000, 12 * 3600_000);

const text = (v) => (typeof v === "string" ? v.trim() : "");
// thumbnails.cbsig.net resizes by path: "/_x/w300-q80/<path>". The bare path is
// the original, ten times the bytes of the width asked for here.
const httpUrl = (v) => (/^https?:\/\//i.test(text(v)) ? text(v).replace(/^http:/i, "https:")
    .replace(/^(https:\/\/thumbnails\.cbsig\.net)\/(?:_x\/w\d+-q\d+\/)?/i, "$1/_x/w1024-q80/") : "");
// "files/<path>" in the data is <path> behind the image resizer on the site.
const assetUrl = (v) => {
    const m = /^files\/(.+\.(?:jpe?g|png|webp))$/i.exec(text(v));
    return m ? `https://wwwimage-us.plutostatic.tv/thumbnails/photos/w1024-q80/${m[1]}` : "";
};

function plutoPicture(o) {
    const set = (Array.isArray(o.thumbnailSet) ? o.thumbnailSet : []).filter((t) => httpUrl(t?.url))
        .sort((a, b) => (b.width || 0) / (b.height || 1) - (a.width || 0) / (a.height || 1));   // the tile is 16:9
    return httpUrl(o.resolvedfilepathDefaultBackground) || assetUrl(o.movieAssets?.filepath_movie_thumbnail)
        || (set.length ? httpUrl(set[0].url) : "") || httpUrl(o.thumb) || httpUrl(o.resolvedfilePathThumb);
}

function plutoName(o) {
    const own = text(o.title) || text(o.label);
    const series = text(o.seriesTitle);
    if (!own || !series || series === own) return own;
    const [season, number] = [Number(o.seasonNum), Number(o.episodeNum)];
    const two = (n) => String(n).padStart(2, "0");
    return [series, season > 0 && number > 0 ? `S${two(season)}E${two(number)}` : "", own].filter(Boolean).join(" - ");
}

const MAX_NODES = 300_000;

// Every described id in a body: [{ id, rank, name, img }]. The
// same id is described several times, some only by a label: the higher rank's
// name wins (a channel's own name over its programme's).
export function collectPlutoItems(root) {
    const out = [];
    const stack = [root];
    for (let nodes = 0; stack.length && nodes < MAX_NODES; nodes++) {
        const o = stack.pop();
        if (Array.isArray(o)) {
            for (const v of o) if (v && typeof v === "object") stack.push(v);
            continue;
        }
        const channel = text(o.videoContentId);
        const clip = text(o.contentId);
        if (ID_RE.test(channel)) {
            // A listing names the programme: only the one on air stands in for
            // a channel nothing named.
            const name = text(o.channelName);
            const now = Date.now();
            const onAir = !(o.startTimestamp > now) && !(o.endTimestamp <= now);
            if (name || (onAir && text(o.title))) {
                out.push({ id: channel, rank: name ? 3 : 1, name: name || text(o.title), img: plutoPicture(o) });
            }
        } else if (ID_RE.test(clip) && plutoName(o)) {
            out.push({ id: clip, rank: text(o.seriesTitle) || text(o.description) ? 2 : 0, name: plutoName(o), img: plutoPicture(o) });
        }
        for (const v of Object.values(o)) if (v && typeof v === "object") stack.push(v);
    }
    return out;
}

function rememberPlutoBody(body, details) {
    const t0 = Date.now();
    if (!body || !/"(?:videoC|c)ontentId"/.test(body)) return;
    const data = tryParseJson(body);
    if (!data || typeof data !== "object") return;
    const items = collectPlutoItems(data);
    for (const it of items) {
        const id = it.id.toLowerCase();
        const had = plutoMeta.get(id);
        const [best, other] = had && had.rank > it.rank ? [had, it] : [it, had];
        plutoMeta.set(id, { rank: best.rank, name: best.name, img: best.img || other?.img || "" });
    }
    if (items.length) log("PLUTO", `${items.length} description(s) read`, {
        from: details.url.slice(0, 80), method: details.method, chars: body.length, ms: Date.now() - t0 });
}

// What a playlist of Pluto's is called, or null.
export function plutoNamer(url) {
    let u;
    try { u = new URL(url); } catch (_) { return null; }
    if (!/(?:^|\.)pluto\.tv$/i.test(u.hostname)) return null;
    const at = STITCH_RE.exec(u.pathname);
    return (at && plutoMeta.get(at[1].toLowerCase())) || null;
}
registerClipNamer(plutoNamer);

// Only a JSON answer is filtered, so this waits for the headers: playlists,
// beacons and a binary licence are never touched. Not by method: the guide,
// which names the channels, is a POST to /api/tn/app-shell/graphql/.
function listenerPlutoData(details) {
    const type = (details.responseHeaders || []).find((h) => h.name.toLowerCase() === "content-type");
    if (details.method === "OPTIONS" || !/^application\/(?:[\w.-]+\+)?json\b/i.test(text(type?.value))) return {};
    filterResponseText(details, (body) => rememberPlutoBody(body, details));
    return {};
}
browser.webRequest.onHeadersReceived.addListener(
    listenerPlutoData, { urls: PLUTO_PATTERNS, types: ["xmlhttprequest"] }, ["blocking", "responseHeaders"]);

function listenerPlutoDocument(details) {
    readFilteredBody(details, "PLUTO", "document", (html) => {
        const m = /<script[^>]*\bid="__NEXT_DATA__"[^>]*>([\s\S]*?)<\/script>/.exec(html || "");
        if (m) rememberPlutoBody(m[1], details);
    });
    return {};
}
browser.webRequest.onBeforeRequest.addListener(
    listenerPlutoDocument, { urls: PLUTO_PATTERNS, types: ["main_frame"] }, ["blocking"]);
