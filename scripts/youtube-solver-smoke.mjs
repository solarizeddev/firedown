// Runs the REAL youtube/background.js in a vm and drives getFromPrepared() —
// the one place the n-param/cipher solvers execute the YouTube player — with
// scripted "players" that start timer chains at init, the way the on-device
// SyntaxError flood (background.js line 267 > Function, every ~4.6 ms) says
// the real player does. Pins the scheduler quarantine: after a solve, nothing
// the player scheduled may run in the background page; the page's own
// schedulers come back intact, even when the player throws or replaces them.
//
//   node scripts/youtube-solver-smoke.mjs [path/to/background.js]
//
// No network: the solve input is the scripted player, not a real base.js.
import fs from "node:fs";
import vm from "node:vm";

const path = process.argv[2] || new URL("../app/src/main/assets/youtube/background.js", import.meta.url).pathname;
const src = fs.readFileSync(path, "utf8");

const ev = () => { const listeners = []; return { listeners, addListener(fn) { listeners.push(fn); }, removeListener() {}, hasListener() { return false; } }; };
const logs = [];
const reported = [];               // what Gecko would print as [JavaScript Error]
const handles = new Set();
const fire = (ctx, fn) => () => {
  try { typeof fn === "function" ? fn() : vm.runInContext(String(fn), ctx); }
  catch (e) { reported.push(`${e.name}: ${e.message}`); }
};
const browser = {
  webRequest: { onBeforeRequest: ev(), onBeforeSendHeaders: ev(), onHeadersReceived: ev(), onSendHeaders: ev(),
    onCompleted: ev(), onErrorOccurred: ev(), filterResponseData() { throw new Error("n/a"); } },
  tabs: { onUpdated: ev(), onRemoved: ev(), onActivated: ev(), query: async () => [], get: async () => ({}) },
  runtime: { onMessage: ev(), onMessageExternal: ev(), onConnect: ev(), getURL: (p) => p,
    sendNativeMessage: async (_app, msg) => (msg && msg.kind === "get-debug-flag") ? true : null,
    connectNative() { return { onMessage: ev(), onDisconnect: ev(), postMessage() {}, disconnect() {} }; } },
  storage: { local: { get: async () => ({}), set: async () => {}, remove: async () => {} } },
  cookies: { getAll: async () => [] },
  webNavigation: { onCommitted: ev(), onHistoryStateUpdated: ev(), onCompleted: ev(), onBeforeNavigate: ev() },
};
const ctx = {
  browser,
  console: { log: (...a) => logs.push(a.join(" ")), warn() {}, error() {}, info() {}, debug() {} },
  fetch: async () => { throw new Error("offline"); },
  URL, URLSearchParams, TextDecoder, TextEncoder, AbortSignal, AbortController, atob, btoa,
  clearTimeout: (h) => { clearTimeout(h); handles.delete(h); },
  clearInterval: (h) => { clearInterval(h); handles.delete(h); },
};
ctx.setTimeout = (fn, ms) => { const h = setTimeout(fire(ctx, fn), ms || 0); handles.add(h); return h; };
ctx.setInterval = (fn, ms) => { const h = setInterval(fire(ctx, fn), Math.max(ms || 0, 1)); handles.add(h); return h; };
ctx.requestAnimationFrame = (fn) => ctx.setTimeout(fn, 16);
const real = { setTimeout: ctx.setTimeout, setInterval: ctx.setInterval, requestAnimationFrame: ctx.requestAnimationFrame };
vm.createContext(ctx);
vm.runInContext(src + "\n;globalThis.__gfp = getFromPrepared;", ctx);

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
let ok = 0, bad = 0;
const check = (name, cond, detail) => {
  if (cond) { ok++; console.log("PASS", name); } else { bad++; console.log("FAIL", name, detail ?? ""); }
};
const restored = () => ctx.setTimeout === real.setTimeout && ctx.setInterval === real.setInterval
  && ctx.requestAnimationFrame === real.requestAnimationFrame;
const playerErrors = () => reported.filter((r) => r.startsWith("SyntaxError")).length;

await sleep(10); // the DEBUG flag resolves asynchronously

// 1. Init chains through every door: property access, bare identifier,
//    interval, rAF — each tick throws the device's SyntaxError.
ctx.__ticks = 0;
logs.length = 0;
const r1 = ctx.__gfp(`var _yt_player={};(function(g){var window=this;
  window.setInterval(function(){ __ticks++; Function("a+"); }, 0);
  setTimeout(function t(){ __ticks++; setTimeout(t, 0); Function("b+"); }, 0);
  window.requestAnimationFrame(function(){ __ticks++; });
  _result.id = setTimeout(function(){}, 0);
  _result.n = function(x){ return x + "!"; };
}).call(this);`);
await sleep(80);
check("init chains never run after the solve", ctx.__ticks === 0, `ticks=${ctx.__ticks}`);
check("no SyntaxError flood from player callbacks", playerErrors() === 0, `reported=${playerErrors()}`);
check("the solve result still works", r1.n && r1.n("abc") === "abc!");
check("quarantined ids are outside the real timer range", typeof r1.id === "number" && r1.id >= 0x40000000, r1.id);
check("page schedulers restored after the solve", restored());
check("debug log names what was quarantined", logs.some((l) => l.includes("[Solver] quarantined") && l.includes("setInterval")),
  logs.join(" | "));

// 2. References the player captured at init, and a chain it starts from a
//    microtask AFTER the run through a bare identifier.
ctx.__ticks = 0;
const before2 = playerErrors();
const r2 = ctx.__gfp(`(function(){ var st = this.setTimeout, st2 = setTimeout;
  Promise.resolve().then(function(){ setTimeout(function t(){ __ticks++; setTimeout(t, 0); Function("c+"); }, 0); });
  _result.n = function(x){ st(function(){ __ticks++; }, 0); st2(function(){ __ticks++; }, 0); return x; };
}).call(this);`);
r2.n("x");
await sleep(80);
check("captured references and a microtask-started chain stay inert", ctx.__ticks === 0, `ticks=${ctx.__ticks}`);
check("no errors from them either", playerErrors() === before2);

// 3. A player that does not compile (the truncated base.js case): the throw
//    still reaches the caller, and the page's schedulers come back.
let threw = null;
try { ctx.__gfp("var a = ("); } catch (e) { threw = e; }
check("a non-compiling player still throws to the caller", threw && threw.name === "SyntaxError", threw && threw.name);
check("schedulers restored after a throw", restored());
let shellFired = false;
ctx.setTimeout(() => { shellFired = true; }, 0);
await sleep(20);
check("the page's own timers still fire", shellFired);

// 4. A player that replaces the page's scheduler on globalThis.
ctx.__gfp(`globalThis.setTimeout = function(){ return -1; }; _result.n = function(x){ return x; };`);
check("a scheduler the player installs is undone", restored());

// 5. Every solver run goes through the quarantine.
const sites = (src.match(/Function\("_result"/g) || []).length;
check("exactly one Function(\"_result\", …) site", sites === 1, `sites=${sites}`);

// 6. The facade hand-over from the capture extension: only the sibling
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

// 7. The n solve runs the page's OWN player build. One version is served as
//    several builds whose n functions differ (a mobile page's plasma build
//    and the desktop player_ias build solve the same n to different values,
//    and googlevideo 403s the wrong one). The markers below are the ones the
//    real watch pages carry, the stylesheet link with the same version
//    prefix included.
if (typeof ctx.fetchAndCachePlayer === "function") {
  const realFetch = ctx.fetch;
  const fetched = [];
  let refuse = () => false;
  ctx.fetch = async (url) => {
    fetched.push(String(url));
    if (refuse(String(url))) return { ok: false, status: 404, text: async () => "" };
    return { ok: true, status: 200, text: async () => "/*" + url + "*/" + "x".repeat(20000) };
  };
  const solve = async (html) => { fetched.length = 0; const r = await ctx.fetchAndCachePlayer(html); return { r, fetched: [...fetched] }; };
  const P = "/s/player/fa0822aa";
  const mweb = `<link id="player-base-css" rel="stylesheet" href="${P}/mweb.css" media="none"/>`
    + `<link rel="preload" href="${P}/player-plasma-es6-tcl-es_ES.vflset/base.js" as="script">`
    + `<script>ytcfg.set({"PLAYER_JS_URL":"${P}/player-plasma-es6-tcl-es_ES.vflset/base.js"});</script>`
    + `<script src="${P}/player-plasma-es6-tcl-es_ES.vflset/base.js"></script>`;
  const web = `<link rel="stylesheet" href="${P}/www-player.css">`
    + `<script>var c={"jsUrl":"${P}/player_es6_tcl.vflset/es_ES/base.js"};</script>`;
  const a = await solve(mweb);
  check("a mobile page's n is solved with the build it names",
    a.fetched[0] === `https://www.youtube.com${P}/player-plasma-es6-tcl-es_ES.vflset/base.js` && a.r && a.r.source.includes("player-plasma"),
    JSON.stringify(a.fetched));
  check("the solver key names the build", a.r && a.r.version === "fa0822aa/player-plasma-es6-tcl-es_ES.vflset", a.r && a.r.version);
  const b = await solve(web);
  check("a desktop page's n is solved with its own build", b.fetched[0] === `https://www.youtube.com${P}/player_es6_tcl.vflset/es_ES/base.js`, JSON.stringify(b.fetched));
  check("two builds of one version never share a solver key", a.r && b.r && a.r.version !== b.r.version, `${a.r && a.r.version} / ${b.r && b.r.version}`);
  const c = await solve(`<link href="/s/player/abc12345/x.css" rel="stylesheet"><link href="/s/player/abc12345/player-plasma-ias-phone-en_US.vflset/base.js" rel="preload" as="script">`);
  check("a preload link alone names it, a stylesheet never does", c.fetched[0] === "https://www.youtube.com/s/player/abc12345/player-plasma-ias-phone-en_US.vflset/base.js", JSON.stringify(c.fetched));
  const d = await solve(`<script nonce="n" src="/s/player/abc12345/player_ias.vflset/de_DE/base.js"></script>`);
  check("a script src alone names it", d.r && d.r.version === "abc12345/player_ias.vflset/de_DE", d.r && d.r.version);
  const e = await solve(`{"jsUrl":"\\/s\\/player\\/abc12345\\/player-plasma-es6-tcl-es_ES.vflset\\/base.js"}`);
  check("a JSON-escaped jsUrl is unescaped", e.fetched[0] === "https://www.youtube.com/s/player/abc12345/player-plasma-es6-tcl-es_ES.vflset/base.js", JSON.stringify(e.fetched));
  // An unreachable page build: tried again, never replaced by another build
  // of the version (its n transform differs, the URL would be refused).
  refuse = (u) => u.includes("/dead0001/");
  const f = await solve(`<script>ytcfg.set({"PLAYER_JS_URL":"/s/player/dead0001/player-plasma-es6-tcl-es_ES.vflset/base.js"});</script>`);
  check("an unreachable page build is retried, and no other build stands in for it",
    f.r === null && f.fetched.length === 3 && f.fetched.every((u) => u.includes("/dead0001/player-plasma-es6-tcl-es_ES")),
    JSON.stringify({ fetched: f.fetched, r: f.r }));
  refuse = () => false;
  // A page with many videos: their captures name one script and arrive
  // together; it is fetched once.
  fetched.length = 0;
  const many = `<script>ytcfg.set({"PLAYER_JS_URL":"/s/player/beef0002/player-plasma-es6-en_US.vflset/base.js"});</script>`;
  const all = await Promise.all([1, 2, 3, 4].map(() => ctx.fetchAndCachePlayer(many)));
  check("four captures of one page fetch its player script once",
    fetched.length === 1 && all.every((r) => r && r.version === "beef0002/player-plasma-es6-en_US.vflset"),
    JSON.stringify({ fetched: fetched.length }));
  refuse = () => false;
  check("the cipher side reads the version out of every key shape",
    ["fa0822aa/player-plasma-es6-tcl-es_ES.vflset", "fa0822aa/player_ias.vflset/en_US", "fa0822aa-main", "fa0822aa-tv_es6", "fa0822aa"]
      .every((k) => typeof ctx.playerBaseVersion === "function" && ctx.playerBaseVersion(k) === "fa0822aa"));
  ctx.fetch = realFetch;
} else {
  check("fetchAndCachePlayer is reachable", false);
}

// 8. The n solve on ES6 builds (solver v13). Scripted players with the
//    shapes the mobile builds have: a URL class that is a closure-local
//    `class` no walk over exported objects reaches; a URL class guarded by
//    a runtime key (each call site writes a slot of a namespace array, the
//    constructor derives its field names from it); and a string table split
//    on "{" that holds a `class` entry, so a class-head rewrite inside it
//    would shift every entry after it. The transform is a string reverse.
{
  const solver = await ctx.loadSolver();
  const solveWith = (player) => {
    const r = ctx.__gfp(solver.preprocessPlayer(player, null));
    return { name: r._nName, n: r.n ? r.n("abcdefghij12345") : null };
  };
  const WANT = "54321jihgfedcba";
  const header = 'var _yt_player={};(function(g){var window=this;"use strict";';
  const footer = '})(_yt_player);';
  const local = solveWith(header
    + 'var Uq=class{constructor(a,b=!1){this.p=a;this.f=b}set(a,b){}get(a){var m=/[?&]n=([^&]+)/.exec(this.p);return a==="n"&&m?m[1].split("").reverse().join(""):null}};'
    + 'g.ok=function(){return 1};' + footer);
  check("a closure-local URL class is found through the class registry", local.n === WANT, JSON.stringify(local));
  const keyed = solveWith(header
    + "g.d='a{class{nkey{b'.split(\"{\");g.K=[];"
    + 'g.Dt=class{constructor(a,b=!1){var c=g.K[50]%1000;this[g.d[c^7]]={n:(/[?&]n=([^&]+)/.exec(a)||[])[1]}}set(a,b){}'
    + 'get(a){var v=this[g.d[2]][a];return v?v.split("").reverse().join("")+g.d[3]:null}};'
    + 'g.use=function(u){g.K[50]=2005;return new g.Dt(u)};' + footer);
  // The table's entries are read by meaning (here the output's suffix), so a
  // table shifted by a rewrite inside it gives the wrong n.
  check("a keyed URL class is solved, its key recovered at runtime", keyed.n === WANT + "b" && /key K\[50\]/.test(keyed.name || ""), JSON.stringify(keyed));
  // The tcl builds' shape: the key indexes a string table through a modulo,
  // so constructed without it the class does not throw, it answers null
  // (undefined % m is NaN, the table has no entry NaN). A wrapper class that
  // throws and has no working key sits before it in the registry.
  const keyedNull = solveWith(header
    + "var T='q{w{e{r{s{t{n{y'.split(\"{\");g.K=[];"
    + 'var Wr=class{constructor(a){this.z=a}set(a,b){}get(a){return this.z.missing.get(a)}};'
    + 'var Uz=class{constructor(a,b=!1){var c=g.K[3]%76335;this.k=T[c-2447];this.p=a}set(a,b){}'
    + 'get(a){if(a!==this.k)return null;var m=/[?&]n=([^&]+)/.exec(this.p);return m?m[1].split("").reverse().join(""):null}};'
    + 'g.f=function(u){g.K[3]=2453;return new Uz(u,!0)};' + footer);
  check("a keyed URL class that answers null without its key (tcl builds) is recovered, before a throwing wrapper",
    keyedNull.n === WANT && /key K\[3\]/.test(keyedNull.name || ""), JSON.stringify(keyedNull));
  const es5 = solveWith(header
    + 'g.wb=function(a,b){this.u=a};g.wb.prototype.get=function(a){var m=/[?&]n=([^&]+)/.exec(this.u);return m?m[1].split("").reverse().join(""):null};'
    + footer);
  check("an ES5 player's exported URL constructor still solves", es5.n === WANT, JSON.stringify(es5));
}

// 9. Which solver runs: a stored copy runs only when it is NEWER than the
//    bundle. One of the same version can be a different file (a draft
//    published under that number) and must not shadow the bundle.
{
  const bundled = Number((vm.runInContext("BUNDLED_SOLVER", ctx).match(/SOLVER_VERSION\s*=\s*(\d+)/) || [])[1]);
  const fake = (v) => `var SOLVER_VERSION = ${v}; function preprocessPlayer(){ return "stored-v${v}"; }`;
  const realGet = browser.storage.local.get;
  const which = async (v) => {
    browser.storage.local.get = async () => ({ "yt-solver-module": { code: fake(v), version: v, fetchedAt: Date.now() } });
    vm.runInContext("solverModule = null", ctx);
    const m = await ctx.loadSolver();
    return m.preprocessPlayer("", null) === `stored-v${v}` ? "stored" : "bundled";
  };
  check("a stored solver of the bundle's own version does not shadow the bundle", await which(bundled) === "bundled");
  check("an older stored solver does not either", await which(bundled - 1) === "bundled");
  check("a newer stored solver runs", await which(bundled + 1) === "stored");
  browser.storage.local.get = realGet;
  vm.runInContext("solverModule = null", ctx);
}

for (const h of handles) { clearTimeout(h); clearInterval(h); }
console.log(bad ? `FAILED ${bad} of ${ok + bad}` : `all ${ok} passed`);
process.exit(bad ? 1 : 0);
