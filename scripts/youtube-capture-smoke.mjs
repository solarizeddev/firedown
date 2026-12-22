// Runs the REAL youtube/background.js in a vm and drives the capture side
// that does not depend on a hidden player page:
//   1. nothing of the deleted n solver is left, and the storage keys an older
//      build kept a solver and solved players under are cleared at start (a
//      stored "solver" broke every download on an upgraded phone);
//   2. the embed-facade hand-over from the capture extension;
//   3. a channel's live page (/@name/live): the player names the video.
// The hidden-page session hand-over is youtube-token-smoke.mjs's.
//
//   node scripts/youtube-capture-smoke.mjs [path/to/background.js]
//
// No network.
import fs from "node:fs";
import vm from "node:vm";

const path = process.argv[2] || new URL("../app/src/main/assets/youtube/background.js", import.meta.url).pathname;
const src = fs.readFileSync(path, "utf8");

const ev = () => { const listeners = []; return { listeners, addListener(fn) { listeners.push(fn); }, removeListener() {}, hasListener() { return false; } }; };
const removed = [];
const browser = {
  webRequest: { onBeforeRequest: ev(), onBeforeSendHeaders: ev(), onHeadersReceived: ev(), onSendHeaders: ev(),
    onCompleted: ev(), onErrorOccurred: ev(), filterResponseData() { throw new Error("n/a"); } },
  tabs: { onUpdated: ev(), onRemoved: ev(), onActivated: ev(), query: async () => [], get: async () => ({}) },
  runtime: { onMessage: ev(), onMessageExternal: ev(), onConnect: ev(), getURL: (p) => p,
    sendNativeMessage: async (_app, msg) => (msg && msg.kind === "get-debug-flag") ? true : null,
    connectNative() { return { onMessage: ev(), onDisconnect: ev(), postMessage() {}, disconnect() {} }; } },
  storage: { local: { get: async () => ({}), set: async () => {}, remove: async (keys) => { removed.push(...[].concat(keys)); } } },
  cookies: { getAll: async () => [] },
  webNavigation: { onCommitted: ev(), onHistoryStateUpdated: ev(), onCompleted: ev(), onBeforeNavigate: ev() },
};
const ctx = {
  browser,
  console: { log() {}, warn() {}, error() {}, info() {}, debug() {} },
  fetch: async () => { throw new Error("offline"); },
  URL, URLSearchParams, TextDecoder, TextEncoder, AbortSignal, AbortController, atob, btoa,
  setTimeout, clearTimeout, setInterval: (fn, ms) => { const h = setInterval(fn, ms); h.unref(); return h; }, clearInterval,
};
vm.createContext(ctx);
vm.runInContext(src, ctx);

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
let ok = 0, bad = 0;
const check = (name, cond, detail) => {
  if (cond) { ok++; console.log("PASS", name); } else { bad++; console.log("FAIL", name, detail ?? ""); }
};

await sleep(10); // the DEBUG flag resolves asynchronously

// 1. No solver, and its old storage is cleared.
{
  for (const name of ["loadSolver", "getOrCreateSolvers", "transformUrl", "fetchAndCachePlayer", "getOrCreateCipherOps",
      "primeTabPlayer", "reportPagePlayerN", "BUNDLED_SOLVER"]) {
    check(`no ${name}`, vm.runInContext(`typeof ${name}`, ctx) === "undefined");
  }
  check("the old solver storage keys are cleared at start",
    ["yt-solver-module", "yt-player-cache", "yt-cipher-ops-cache"].every((k) => removed.includes(k)), JSON.stringify(removed));
}

// 2. The facade hand-over from the capture extension: only the sibling
//    extension is heard, a well-formed message runs processVideo for the
//    hosting tab and answers whether it emitted, a repeat within the per-tab
//    window answers "owned" without running it again, garbage answers false.
{
  const external = browser.runtime.onMessageExternal.listeners[0];
  check("the background listens for external messages", typeof external === "function");
  const calls = [];
  const realProcess = ctx.processVideo;
  ctx.processVideo = async (details, videoId) => { calls.push({ tab: details._resolvedTabId, url: details.url, videoId }); return "sent-variants"; };
  const from = (id) => ({ id });
  const msg = { kind: "youtube-facade", videoId: "dQw4w9WgXcQ", tabId: 7, pageUrl: "https://news.example/p", embedUrl: "https://www.youtube.com/embed/dQw4w9WgXcQ?feature=oembed" };
  const r1 = external ? await external(msg, from("downloader@solarized.dev")) : null;
  check("a facade from the capture extension runs processVideo for its tab and reports the emit",
    r1 === true && calls.length === 1 && calls[0].tab === 7 && calls[0].videoId === "dQw4w9WgXcQ" && calls[0].url === msg.embedUrl,
    JSON.stringify({ r1, calls }));
  const r2 = external ? await external(msg, from("downloader@solarized.dev")) : null;
  check("the same video again within the window is owned, not processed twice", r2 === true && calls.length === 1, JSON.stringify({ r2, calls }));
  const r3 = external ? external({ ...msg, videoId: "aaaaaaaaaaa" }, from("someone@else")) : null;
  check("another sender is not heard", r3 === undefined && calls.length === 1, JSON.stringify({ r3, calls }));
  const r4 = external ? await external({ ...msg, videoId: "not an id", tabId: 8 }, from("downloader@solarized.dev")) : null;
  check("a malformed video id answers false", r4 === false && calls.length === 1, JSON.stringify({ r4 }));
  ctx.processVideo = async () => "no-streams";
  const r5 = external ? await external({ ...msg, videoId: "bbbbbbbbbbb", tabId: 9 }, from("downloader@solarized.dev")) : null;
  check("a run that found no streams answers false, so the caller releases its claim", r5 === false, JSON.stringify({ r5 }));
  ctx.processVideo = realProcess;
}

// 3. A channel's live page: the address has no video id, so the page's player
//    is asked, once per navigation, and never for another kind of page.
{
  const onUpdated = browser.tabs.onUpdated.listeners[0];
  const calls = [], asked = [];
  const realProcess = ctx.processVideo;
  ctx.processVideo = async (details, videoId) => { calls.push({ ...details, videoId }); return "sent-variants"; };
  let holds = "4t4AQ15yj1M";
  browser.tabs.sendMessage = async (tabId, msg, opts) => { asked.push({ tabId, msg, opts }); return typeof holds === "function" ? holds(msg) : holds; };
  const go = async (tabId, url, status = "complete", changeUrl = false) => {
    calls.length = 0; asked.length = 0;
    onUpdated(tabId, changeUrl ? { url } : { status }, { url, status });
    await sleep(20);
  };
  await go(21, "https://m.youtube.com/@LofiGirl/live");
  check("live page: its player is asked, and that video captured for the tab",
    asked.length === 1 && asked[0].msg.type === "fdPlayerVideoId" && asked[0].msg.path === "/@LofiGirl/live" && asked[0].opts?.frameId === 0
      && calls.length === 1 && calls[0].videoId === "4t4AQ15yj1M" && calls[0]._resolvedTabId === 21, JSON.stringify({ asked, calls }));
  check("...and the page player counts as showing it",
    await ctx.tabShowsVideo(21, "4t4AQ15yj1M", { ...calls[0], type: "main_frame" }) === true);
  check("...which an address with no id alone does not",
    await ctx.tabShowsVideo(21, "4t4AQ15yj1M", { url: "https://m.youtube.com/@LofiGirl/live", type: "main_frame" }) === false);
  await go(21, "https://m.youtube.com/@LofiGirl/live");
  check("the same stream again within the window is not captured twice", calls.length === 0, JSON.stringify(calls));
  let tab = 30;
  for (const p of ["/channel/UCSJ4gkVC6NrvII8umztf0Ow/live", "/c/LofiGirl/live", "/user/x/live", "/LofiGirl/live/"]) {
    await go(++tab, "https://www.youtube.com" + p);
    check(`live page: ${p}`, calls.length === 1 && asked[0]?.msg.path === p, JSON.stringify({ asked, calls }));
  }
  for (const u of ["https://m.youtube.com/@LofiGirl", "https://m.youtube.com/@LofiGirl/videos", "https://m.youtube.com/live",
      "https://m.youtube.com/@LofiGirl/live/about", "https://news.example/@LofiGirl/live", "https://m.youtube.com/feed/trending"]) {
    await go(++tab, u);
    check(`not a live page: ${u}`, asked.length === 0 && calls.length === 0, JSON.stringify({ asked, calls }));
  }
  await go(++tab, "https://m.youtube.com/live/4t4AQ15yj1M");
  check("/live/<id> keeps its own path: the address names the video", asked.length === 0 && calls.length === 1, JSON.stringify({ asked, calls }));
  // From a video to the live page without a reload: the player still holds it.
  await go(60, "https://m.youtube.com/watch?v=dQw4w9WgXcQ");
  holds = (msg) => (msg.not === "dQw4w9WgXcQ" ? "4t4AQ15yj1M" : "dQw4w9WgXcQ");
  await go(60, "https://m.youtube.com/@LofiGirl/live", "complete", true);
  check("in-page navigation: the video before is ruled out", calls.length === 1 && calls[0].videoId === "4t4AQ15yj1M", JSON.stringify({ asked, calls }));
  for (const [name, v] of [["no player (not on air)", ""], ["a malformed id", "<script>"], ["no answer", undefined]]) {
    holds = v;
    await go(++tab + 100, "https://m.youtube.com/@LofiGirl/live");
    check(`live page, ${name}: nothing captured`, calls.length === 0 && asked.length === 1, JSON.stringify({ asked, calls }));
  }
  browser.tabs.onRemoved.listeners.forEach((l) => l(60));
  check("a closed tab leaves nothing behind", vm.runInContext("!lastTabVideo.has(60)", ctx));
  ctx.processVideo = realProcess;
}

console.log(bad ? `FAILED ${bad} of ${ok + bad}` : `all ${ok} passed`);
process.exit(bad ? 1 : 0);
