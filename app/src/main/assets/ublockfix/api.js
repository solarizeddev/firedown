"use strict";

/*
 * uBlock Origin up to 1.75 stored the address of a list that grew to 40 MB.
 * Compiling it takes 2 GB in the app's process, and Android closes the app:
 * at every start when it was closed before the first compile was done, at
 * every update of that list otherwise. A newer uBlock keeps both the stored
 * list and the stored address.
 *
 * This runs once, privileged as every built-in extension is, and takes out of
 * uBlock's storage that list, the table of addresses (uBlock makes it again
 * from its own copy) and the compiled state made of them. The user's filters,
 * lists, rules and settings are other keys and are not touched.
 */

const { AddonManager } = ChromeUtils.importESModule("resource://gre/modules/AddonManager.sys.mjs");

Cu.importGlobalProperties(["indexedDB"]);

const UBLOCK = "uBlock0@raymondhill.net";
const DROP = [
  "cache/urlhaus-1",
  "cache/compiled/urlhaus-1",
  "assetSourceRegistry",
  "cache/selfie/staticMain",
  "cache/selfie/staticExtFilteringEngine",
  "cache/selfie/staticNetFilteringEngine",
];
// uBlock keeps those twice: in storage.local and in a database of its own.
const LOCAL = { name: "webExtensions-storage-local", store: "storage-local-data", context: -1 >>> 0 };
const OWN = { name: "uBlock0CacheStorage", store: "uBlock0CacheStorage", context: 0 };
// Set while uBlock is off for the repair, so a killed app can't leave it off.
const PREF_OFF = "firedown.ublockfix.off";
// Kept in Gecko's own prefs: this starts with Gecko, before the app can say
// that it is not needed, when the app was closed before it could remove it.
const PREF_DONE = "firedown.ublockfix.done";
const PREF_TRIES = "firedown.ublockfix.tries";
const MAX_TRIES = 5;

function drop(uuid, database) {
  const principal = Services.scriptSecurityManager.createContentPrincipal(
      Services.io.newURI("moz-extension://" + uuid + "/"), { userContextId: database.context });
  return new Promise((resolve, reject) => {
    const open = indexedDB.openForPrincipal(principal, database.name);
    let missing = false;
    open.onupgradeneeded = () => { // not there yet, and it is uBlock's to make
      missing = true;
      open.transaction.abort();
    };
    open.onerror = (event) => {
      event.preventDefault();
      if (missing) { resolve(); } else { reject(open.error); }
    };
    open.onsuccess = () => {
      const db = open.result;
      if (!db.objectStoreNames.contains(database.store)) {
        db.close();
        resolve();
        return;
      }
      const transaction = db.transaction(database.store, "readwrite", { durability: "strict" });
      const store = transaction.objectStore(database.store);
      for (const key of DROP) { store.delete(key); }
      transaction.oncomplete = () => { db.close(); resolve(); };
      transaction.onabort = () => { db.close(); reject(transaction.error); };
    };
  });
}

async function repair() {
  const addon = await AddonManager.getAddonByID(UBLOCK);
  const uuid = JSON.parse(Services.prefs.getStringPref("extensions.webextensions.uuids", "{}"))[UBLOCK];
  const tries = Services.prefs.getIntPref(PREF_TRIES, 0);
  const leftOff = Services.prefs.getBoolPref(PREF_OFF, false);
  if (!addon || !uuid || Services.prefs.getBoolPref(PREF_DONE, false) || tries >= MAX_TRIES) {
    if (addon && leftOff) { await addon.enable(); }
    Services.prefs.clearUserPref(PREF_OFF);
    return { done: true, tries };
  }
  Services.prefs.setIntPref(PREF_TRIES, tries + 1);
  // Off meanwhile: a running uBlock would write its table of addresses back.
  // Only one that runs: whoever turned it off keeps it off.
  const wasOn = addon.isActive || leftOff;
  Services.prefs.setBoolPref(PREF_OFF, wasOn);
  Services.prefs.savePrefFile(null);
  try {
    if (addon.isActive) { await addon.disable(); }
    for (const database of [LOCAL, OWN, LOCAL, OWN]) { // twice, for a write still on its way
      await drop(uuid, database);
    }
    Services.prefs.setBoolPref(PREF_DONE, true);
    return { done: true };
  } catch (e) {
    return { done: false, error: String(e) };
  } finally {
    if (wasOn) { await addon.enable(); }
    Services.prefs.clearUserPref(PREF_OFF);
  }
}

this.ublockFix = class extends ExtensionAPI {
  onStartup() {
    this.repaired = repair().catch((e) => ({ done: false, error: String(e) }));
  }

  getAPI() {
    return { ublockFix: { result: () => this.repaired } };
  }
};
