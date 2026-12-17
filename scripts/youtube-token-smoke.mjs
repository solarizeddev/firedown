// Runs the REAL youtube/background.js in a vm and drives the parts that take
// the page player's PO token and the page's own watch answer:
//   - the protobuf reader and the base64url encoder;
//   - a hidden pool page's session hand-over: the page player's response,
//     its first stream request for that stream (its tab, its ei, a real
//     token), the player-session message, and the failures;
//   - the watch-answer interceptor (get_watch's list, /player's object, bad
//     bodies) and the stream id it remembers;
//   - the wait for the page's own watch answer.
//
//   node scripts/youtube-token-smoke.mjs [path/to/background.js]
//
// No network. processVideo itself is not driven here.
import fs from "node:fs";
import vm from "node:vm";

const path = process.argv[2] || new URL("../app/src/main/assets/youtube/background.js", import.meta.url).pathname;
const src = fs.readFileSync(path, "utf8");

const ev = () => { const listeners = []; return { listeners,
  addListener(fn, filter, extra) { listeners.push({ fn, filter, extra }); }, removeListener() {}, hasListener() { return false; } }; };
const native = [];
const tabMsgs = [];
const filters = [];
const browser = {
  webRequest: { onBeforeRequest: ev(), onBeforeSendHeaders: ev(), onHeadersReceived: ev(), onSendHeaders: ev(),
    onCompleted: ev(), onErrorOccurred: ev(),
    filterResponseData() { const f = { written: [], closed: false, write(d) { this.written.push(d); }, close() { this.closed = true; } }; filters.push(f); return f; } },
  tabs: { onUpdated: ev(), onRemoved: ev(), onActivated: ev(), query: async () => [], get: async () => ({}),
    sendMessage: async (tabId, msg, opts) => { tabMsgs.push({ tabId, msg, opts }); return "ok"; } },
  runtime: { onMessage: ev(), onMessageExternal: ev(), onConnect: ev(), getURL: (p) => p,
    sendNativeMessage: async (_app, msg) => { if (msg && msg.kind === "get-debug-flag") return true; native.push(msg); return null; },
    connectNative() { return { onMessage: ev(), onDisconnect: ev(), postMessage() {}, disconnect() {} }; } },
  storage: { local: { get: async () => ({}), set: async () => {}, remove: async () => {} } },
  cookies: { getAll: async () => [] },
  webNavigation: { onCommitted: ev(), onHistoryStateUpdated: ev(), onCompleted: ev(), onBeforeNavigate: ev() },
};
const ctx = { browser, console: { log() {}, warn() {}, error() {}, info() {}, debug() {} },
  fetch: async () => { throw new Error("offline"); },
  URL, URLSearchParams, TextDecoder, TextEncoder, AbortSignal, AbortController, atob, btoa,
  setTimeout, clearTimeout, setInterval: (fn, ms) => { const h = setInterval(fn, ms); h.unref(); return h; }, clearInterval };
vm.createContext(ctx);
vm.runInContext(src + `\n;globalThis.__t = { protoBytesField, base64Url, markHiddenTab, runHiddenSession, hiddenTabs, hiddenStreamWaiters,
  waitForTabWatchResponse, watchRequestStarted, watchRequestEnded, takeInterceptedResponse, watchPending };`, ctx);
const T = ctx.__t;

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
let ok = 0, bad = 0;
const check = (name, cond, detail) => {
  if (cond) { ok++; console.log("PASS", name); } else { bad++; console.log("FAIL", name, detail ?? ""); }
};

// ── a protobuf writer of our own, to build what the page would send ──────
const varint = (n) => { const o = []; let v = n >>> 0; do { let b = v & 0x7f; v >>>= 7; if (v) b |= 0x80; o.push(b); } while (v); return o; };
const len = (field, bytes) => [...varint((field << 3) | 2), ...varint(bytes.length), ...bytes];
const vint = (field, n) => [...varint(field << 3), ...varint(n)];
const fix32 = (field) => [...varint((field << 3) | 5), 1, 2, 3, 4];
const fix64 = (field) => [...varint((field << 3) | 1), 1, 2, 3, 4, 5, 6, 7, 8];
const u8 = (a) => Uint8Array.from(a);
const token = (n, fill = 0x41) => Array.from({ length: n }, (_, i) => (fill + i) & 0xff);
// A stream request body: some state, then streamer context (19) holding
// client info (1), the token (2) and a playback cookie (3).
const sabrBody = (tok, { withToken = true, pad = 0 } = {}) => u8([
  ...vint(1, 7), ...len(2, token(10)), ...fix32(4), ...fix64(6), ...len(5, token(pad)),
  ...len(19, [...len(1, token(30)), ...(withToken ? len(2, tok) : []), ...len(3, [])]),
]);

await sleep(10);

// 1. the reader
{
  const t = token(85);
  const body = sabrBody(t);
  const st = T.protoBytesField(body, 19);
  const got = st && T.protoBytesField(st, 2);
  check("reader: finds the token under 19.2 past varint, fixed32 and fixed64 fields",
    got && got.length === 85 && got[0] === t[0] && got[84] === t[84]);
  check("reader: a field that is absent is null", T.protoBytesField(body, 77) === null);
  check("reader: an empty field is an empty array, not null", T.protoBytesField(st, 3)?.length === 0);
  check("reader: a truncated body is null", T.protoBytesField(body.subarray(0, body.length - 20), 19) === null);
  check("reader: a length running past the end is null", T.protoBytesField(u8([...varint((19 << 3) | 2), 100, 1, 2]), 19) === null);
  check("reader: an unknown wire type is null", T.protoBytesField(u8([(1 << 3) | 3, 0, ...len(19, [1])]), 19) === null);
  check("reader: an empty body is null", T.protoBytesField(u8([]), 19) === null);
  check("reader: a field number above 15 (two-byte key) is found", T.protoBytesField(u8(len(300, [9, 9])), 300)?.length === 2);
  check("reader: the first of two same-numbered fields is the one returned",
    T.protoBytesField(u8([...len(19, [1]), ...len(19, [2, 2])]), 19)?.length === 1);
}

// 2. the encoder
{
  const e = T.base64Url(u8([0xfb, 0xff, 0xfe, 0x00]));
  check("encoder: url-safe alphabet, no padding", e === "-__-AA", e);
  const t = token(85);
  const round = Buffer.from(T.base64Url(u8(t)), "base64url");
  check("encoder: 85 bytes round-trip to 114 characters", T.base64Url(u8(t)).length === 114 && round.equals(Buffer.from(t)));
  check("encoder: empty input is an empty string", T.base64Url(u8([])) === "");
}

// 3. a hidden pool page hands its player's session over
const streamL = browser.webRequest.onBeforeRequest.listeners.find((l) => l.filter?.urls?.some((u) => u.includes("googlevideo")));
check("listener: registered for googlevideo stream requests, with the request body, not blocking",
  !!streamL && streamL.extra.includes("requestBody") && !streamL.extra.includes("blocking"));
const url = (id) => `https://rr1---sn-x.googlevideo.com/videoplayback?expire=1&id=${id}&sabr=1`;
const streamUrl = (id, ei, n = "RAWN") => `https://rr1---sn-x.googlevideo.com/videoplayback?expire=1&ei=${ei}&id=${id}&n=${n}&sabr=1`;
const req = (tabId, url, body, over = {}) => ({ method: "POST", tabId, url,
  requestBody: body ? { raw: [{ bytes: body.buffer.slice(body.byteOffset, body.byteOffset + body.byteLength) }] } : undefined, ...over });
const sessions = () => native.filter((m) => m.kind === "player-session");
const failures = () => native.filter((m) => m.kind === "player-session-failed");
// The page answers fdGetPlayerResponse with its player's own response.
const pageAnswers = new Map();   // tabId -> answer
const loadedAll = new Set();     // tabs whose player holds the whole video
browser.tabs.sendMessage = async (tabId, msg, opts) => {
  tabMsgs.push({ tabId, msg, opts });
  if (msg.type === "fdGetPlayerResponse") return pageAnswers.get(tabId) ?? null;
  if (msg.type === "fdPlayHidden") return "playing";
  if (msg.type === "fdLoadedAll") return loadedAll.has(tabId);
  return null;
};
const playerResponse = (videoId, id, ei, extra = {}) => JSON.stringify({
  videoDetails: { videoId }, playabilityStatus: { status: "OK" },
  streamingData: { serverAbrStreamingUrl: streamUrl(id, ei), videoPlaybackUstreamerConfig: "CFG",
    adaptiveFormats: [{ itag: 137, lastModified: "111", xtags: "" }, { itag: 140, lastModified: "222", xtags: "x" }] },
  ...extra });
const runFor = async (tabId, leaseId, videoId) => {
  const entry = T.markHiddenTab(tabId, leaseId, videoId);
  const p = T.runHiddenSession(tabId, entry);
  await sleep(20);
  return p;
};
{
  pageAnswers.set(11, { pr: playerResponse("vidHIDDEN01", "o-H1", "EI1"), visitorData: "VIS", clientVersion: "2.2026" });
  const done = runFor(11, "L7", "vidHIDDEN01");
  check("hidden: the page's tab is told it is a pool page (hidden-tab to native)",
    native.some((m) => m.kind === "hidden-tab" && m.leaseId === "L7" && m.tabId === 11));
  // A visible tab playing the same video, same stream id: not this page's.
  streamL.fn(req(3, streamUrl("o-H1", "EI1", "VISN"), sabrBody(token(85, 0x20))));
  // The page's first request: the 10-byte placeholder.
  streamL.fn(req(11, streamUrl("o-H1", "EI1", "PAGEN"), sabrBody(token(10, 0x21))));
  // Another stream session (another ei) in the page: not the one given.
  streamL.fn(req(11, streamUrl("o-H1", "EI-OTHER", "OTHERN"), sabrBody(token(85, 0x22))));
  await sleep(10);
  check("hidden: nothing is handed over yet (another tab, a placeholder, another session)", sessions().length === 0,
    JSON.stringify(sessions()));
  streamL.fn(req(11, streamUrl("o-H1", "EI1", "PAGEN"), sabrBody(token(85, 0x30))));
  await done;
  const s = sessions()[0] || {};
  check("hidden: the player's own request hands over the session",
    sessions().length === 1 && s.leaseId === "L7" && s.videoId === "vidHIDDEN01", JSON.stringify(s));
  check("hidden: the URL is the page's own with the player's n, the token the player's",
    /[?&]n=PAGEN(&|$)/.test(s.url) && /ei=EI1/.test(s.url) && Buffer.from(s.token, "base64url")[0] === 0x30, s.url);
  check("hidden: config, formats, client version and visitor come with it",
    s.ustreamerConfig === "CFG" && s.formats.length === 2 && s.formats[1].lastModified === "222"
      && s.clientVersion === "2.2026" && s.visitorData === "VIS", JSON.stringify(s));
  check("hidden: the waiter is gone once served", T.hiddenStreamWaiters.size === 0);
  check("hidden: the player was started for its stream request",
    tabMsgs.some((m) => m.tabId === 11 && m.msg.type === "fdPlayHidden" && m.opts?.frameId === 0), JSON.stringify(tabMsgs.map(m => m.msg.type)));
}
{
  pageAnswers.set(12, { pr: JSON.stringify({ videoDetails: { videoId: "vidAGE00001" },
    playabilityStatus: { status: "LOGIN_REQUIRED", reason: "Sign in to confirm your age" },
    streamingData: { serverAbrStreamingUrl: streamUrl("o-H2", "EI2"), videoPlaybackUstreamerConfig: "CFG" } }) });
  await runFor(12, "L8", "vidAGE00001");
  check("hidden: a page that cannot play says why (playability)",
    failures().some((f) => f.leaseId === "L8" && /LOGIN_REQUIRED/.test(f.reason)), JSON.stringify(failures()));
  pageAnswers.set(13, { blocked: "LOGIN_REQUIRED", reason: "Sign in to confirm your age" });
  await runFor(13, "L9", "vidNOSTRM01");
  check("hidden: a player that holds the video with no stream passes on its own status and reason",
    failures().some((f) => f.leaseId === "L9" && f.reason === "LOGIN_REQUIRED: Sign in to confirm your age"),
    JSON.stringify(failures()));
  // A short video: the first request (the placeholder) brings it whole.
  pageAnswers.set(16, { pr: playerResponse("vidSHORT001", "o-H6", "EI6", { videoDetails: { videoId: "vidSHORT001", lengthSeconds: "19" } }),
    visitorData: "V", clientVersion: "2" });
  const short = runFor(16, "L10", "vidSHORT001");
  streamL.fn(req(16, streamUrl("o-H6", "EI6", "SHORTN"), sabrBody(token(10, 0x11))));
  await sleep(1300);
  check("hidden: a placeholder alone is not the session while the player may ask again",
    !sessions().some((x) => x.leaseId === "L10"));
  loadedAll.add(16);
  await short;
  const sh = sessions().find((x) => x.leaseId === "L10") || {};
  check("hidden: once the player holds the whole video, the first request's session is handed over",
    /[?&]n=SHORTN(&|$)/.test(sh.url || "") && Buffer.from(sh.token || "", "base64url").length === 10, JSON.stringify(sh));
  // A long video or a live stream is never handed over on its placeholder,
  // whatever the player says it has loaded (the live edge, an ad).
  for (const [tab, lease, vid, details] of [
    [18, "L12", "vidLONG0001", { lengthSeconds: "600" }],
    [19, "L13", "vidLIVE0001", { lengthSeconds: "0", isLive: true }],
  ]) {
    pageAnswers.set(tab, { pr: playerResponse(vid, "o-L" + tab, "EIL" + tab, { videoDetails: { videoId: vid, ...details } }),
      visitorData: "V", clientVersion: "2" });
    loadedAll.add(tab);
    runFor(tab, lease, vid);
    await sleep(30);
    streamL.fn(req(tab, streamUrl("o-L" + tab, "EIL" + tab, "PLN"), sabrBody(token(10, 0x14))));
  }
  await sleep(1300);
  check("hidden: a long video or a live stream is not handed over on its placeholder",
    !sessions().some((x) => x.leaseId === "L12" || x.leaseId === "L13")
      && !tabMsgs.some((m) => (m.tabId === 18 || m.tabId === 19) && m.msg.type === "fdLoadedAll"),
    JSON.stringify(sessions().map((x) => x.leaseId)));
  // The player autoplays: its request can come before the session waits.
  pageAnswers.set(17, { pr: playerResponse("vidEARLY001", "o-H7", "EI7"), visitorData: "V", clientVersion: "2" });
  const e17 = T.markHiddenTab(17, "L11", "vidEARLY001");
  streamL.fn(req(17, streamUrl("o-H7", "EI-OLD", "OLDN"), sabrBody(token(85, 0x12))));
  streamL.fn(req(17, streamUrl("o-H7", "EI7", "EARLYN"), sabrBody(token(85, 0x13))));
  await T.runHiddenSession(17, e17);
  const ea = sessions().find((x) => x.leaseId === "L11") || {};
  check("hidden: a request made before the session waited is not lost (another ei still ignored)",
    /[?&]n=EARLYN(&|$)/.test(ea.url || "") && Buffer.from(ea.token || "", "base64url")[0] === 0x13, JSON.stringify(ea));
  const before = sessions().length;
  streamL.fn(req(14, streamUrl("o-H9", "EI9"), sabrBody(token(85, 0x40))));
  check("hidden: a tab that is no pool page is never read", sessions().length === before);
}

// 5. the watch-answer interceptor
const watchL = browser.webRequest.onBeforeRequest.listeners.find((l) => l.filter?.urls?.some((u) => u.includes("get_watch")));
check("interceptor: matches get_watch and /player", !!watchL && watchL.filter.urls.some((u) => u.includes("/player")));
const player = (vid, id, status = "OK") => ({ playabilityStatus: { status }, videoDetails: { videoId: vid },
  streamingData: { serverAbrStreamingUrl: url(id), adaptiveFormats: [{ itag: 137 }], videoPlaybackUstreamerConfig: "cfg" } });
const feed = async (bodyText, tabId = -1, how = "stop") => {
  filters.length = 0;
  watchL.fn({ method: "POST", tabId, requestId: "r" + Math.random(), url: "https://m.youtube.com/youtubei/v1/get_watch" });
  const f = filters[0];
  const bytes = new TextEncoder().encode(bodyText);
  f.ondata({ data: bytes.slice(0, 10).buffer }); f.ondata({ data: bytes.slice(10).buffer });
  if (how === "stop") f.onstop(); else f.onerror();
  return f;
};
{
  const f = await feed(JSON.stringify([{ responseContext: { visitorData: "VD1" }, playerResponse: player("vidWATCH001", "o-W1") }, { watchNextResponse: {} }]));
  check("interceptor: the body is passed through to the page untouched and the filter closed", f.written.length === 2 && f.closed);
  const got = T.takeInterceptedResponse("vidWATCH001");
  check("interceptor: get_watch's list yields the player response", got?.videoDetails?.videoId === "vidWATCH001");
  check("interceptor: ...with the list part's visitor data carried over", got?.responseContext?.visitorData === "VD1");
  await feed(JSON.stringify(player("vidPLAYER01", "o-P1")));
  check("interceptor: /player's plain object still works", T.takeInterceptedResponse("vidPLAYER01")?.videoDetails?.videoId === "vidPLAYER01");
  await feed(JSON.stringify({ playerResponse: player("vidWRAPPED1", "o-R1") }));
  check("interceptor: an object holding playerResponse works", T.takeInterceptedResponse("vidWRAPPED1") !== null);
  await feed(JSON.stringify([{ playerResponse: player("vidBLOCKED1", "o-X1", "LOGIN_REQUIRED") }]));
  check("interceptor: a response that is not playable is not kept", T.takeInterceptedResponse("vidBLOCKED1") === null);
  await feed(JSON.stringify([{ watchNextResponse: {} }]));
  await feed("not json at all");
  await feed("[]");
  check("interceptor: lists without a player response and bad bodies are ignored without throwing", true);
  filters.length = 0;
  watchL.fn({ method: "GET", tabId: 1, requestId: "g", url: "https://m.youtube.com/youtubei/v1/get_watch" });
  check("interceptor: a GET is left alone", filters.length === 0);
}

// 6. waiting for the page's own watch answer
{
  let t0 = Date.now();
  await T.waitForTabWatchResponse(-1);
  check("wait: no tab, no wait", Date.now() - t0 < 50);
  t0 = Date.now();
  await T.waitForTabWatchResponse(21);
  let dt = Date.now() - t0;
  check("wait: a tab that makes no watch request is given 1.5 s, then the old path", dt >= 1400 && dt < 2200, dt + "ms");
  // the request is already in flight
  T.watchRequestStarted(22);
  t0 = Date.now();
  setTimeout(() => T.watchRequestEnded(22), 200);
  await T.waitForTabWatchResponse(22);
  dt = Date.now() - t0;
  check("wait: an answer in flight is waited for and no longer", dt >= 150 && dt < 600, dt + "ms");
  check("wait: ...and the pending entry is gone", !T.watchPending.has(22));
  // the request starts after we began waiting
  t0 = Date.now();
  setTimeout(() => T.watchRequestStarted(23), 300);
  setTimeout(() => T.watchRequestEnded(23), 500);
  await T.waitForTabWatchResponse(23);
  dt = Date.now() - t0;
  check("wait: a request that starts while waiting is picked up", dt >= 450 && dt < 1000, dt + "ms");
  // two waiters on one tab
  T.watchRequestStarted(24);
  setTimeout(() => T.watchRequestEnded(24), 150);
  t0 = Date.now();
  await Promise.all([T.waitForTabWatchResponse(24), T.waitForTabWatchResponse(24)]);
  check("wait: two waiters on one tab both return", Date.now() - t0 < 600);
  // the interceptor ends the wait on every exit
  for (const [how, body, name] of [["stop", JSON.stringify([{ playerResponse: player("v1", "o-1", "ERROR") }]), "an unplayable answer"],
      ["stop", "garbage", "an unreadable answer"], ["error", "x".repeat(20), "a failed read"]]) {
    const tab = 30 + Math.floor(Math.random() * 1000);
    const p = (async () => { filters.length = 0; })();
    await p;
    watchL.fn({ method: "POST", tabId: tab, requestId: "w" + tab, url: "https://m.youtube.com/youtubei/v1/get_watch" });
    const f = filters[0];
    const waiter = T.waitForTabWatchResponse(tab);
    t0 = Date.now();
    f.ondata({ data: new TextEncoder().encode(body).buffer });
    if (how === "stop") f.onstop(); else f.onerror();
    await waiter;
    check(`wait: ${name} ends the wait at once`, Date.now() - t0 < 300 && !T.watchPending.has(tab));
  }
  // a closed tab releases its waiter
  T.watchRequestStarted(40);
  const w = T.waitForTabWatchResponse(40);
  t0 = Date.now();
  for (const l of browser.tabs.onRemoved.listeners) l.fn(40);
  await w;
  check("wait: closing the tab ends the wait", Date.now() - t0 < 300 && !T.watchPending.has(40));
}

console.log(`${ok} passed, ${bad} failed`);
process.exit(bad ? 1 : 0);
