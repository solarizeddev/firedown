// Runs the REAL youtube/background.js in a vm and drives the capture side
// that does not depend on a hidden player page:
//   1. nothing of the deleted n solver is left, and the storage keys an older
//      build kept a solver and solved players under are cleared at start (a
//      stored "solver" broke every download on an upgraded phone);
//   2. the embed-facade hand-over from the capture extension.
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

console.log(bad ? `FAILED ${bad} of ${ok + bad}` : `all ${ok} passed`);
process.exit(bad ? 1 : 0);
