package com.solarized.firedown;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.annotation.Nullable;

import org.mozilla.geckoview.ContentBlocking;
import org.mozilla.geckoview.GeckoRuntimeSettings;

import java.io.File;


public class Preferences {

    private static final String TAG = Preferences.class.getSimpleName();

    public static final String UPDATE_APK = "firedown.apk";

    /**
     * Single source of truth for the downloaded-update APK location. It lives
     * in app-specific EXTERNAL files (getExternalFilesDir) — not getFilesDir —
     * because DownloadManager cannot write to internal app storage, and the
     * APK download now goes through DownloadManager (so it survives the app
     * process being evicted mid-download). App-specific external storage needs
     * no runtime permission. Falls back to internal storage only on the rare
     * device with no external volume mounted (DownloadManager can't write
     * there; the download is direct — see UpdateDirectDownload). The path matches
     * DownloadManager.Request.setDestinationInExternalFilesDir(ctx, null,
     * UPDATE_APK) so the receiver reads exactly what was written.
     */
    public static File getUpdateApkFile(Context context) {
        File dir = context.getExternalFilesDir(null);
        if (dir == null) {
            dir = context.getFilesDir();
        }
        return new File(dir, UPDATE_APK);
    }

    /**
     * Primary update-check endpoint. Sits behind Cloudflare. UpdateWorker
     * tries each URL in {@link #UPDATE_URL_FALLBACKS} until one succeeds.
     */
    public static final String UPDATE_URL = "https://www.firedown.app/status.json";

    /**
     * Fallback endpoints, tried in order after {@link #UPDATE_URL} fails.
     *
     * Spain's LaLiga court orders force major ISPs to block large blocks
     * of Cloudflare IPs during match windows (the Cloudflare-front blast
     * radius affects every Cloudflare-hosted service whether or not it's
     * related to piracy). The primary firedown.app endpoint becomes
     * unreachable for those users — TCP SYN is dropped, DNS-over-HTTPS
     * can't help because the block is IP-level, not DNS-level.
     *
     * The GitHub Raw mirror is hosted on Microsoft Azure IPs, not on
     * Cloudflare's, so the block doesn't catch it. The file is a
     * straight copy of status.json committed to the repo's main branch
     * — keep it updated alongside the firedown.app one.
     */
    public static final String[] UPDATE_URL_FALLBACKS = new String[]{
            UPDATE_URL,
            "https://raw.githubusercontent.com/solarizeddev/firedown/main/status.json",
    };

    public static final int EXTRA_TOUCH_AREA_DP = 12;

    public static final String CLIPBOARD_LABEL = "com.solarized.firedown.clipboard.label";

    // One-shot "you may need to play the embedded media first" banner on the
    // Capture sheet. Set once the user taps or dismisses it, so it never returns
    // (the toolbar Help item remains the permanent affordance).

    public static final String SORT_LOCAL = "com.solarized.firedown.preferences.sort.local";


    public static final String SORT_TABS_LIST = "com.solarized.firedown.preferences.sort.tabs.list";

    public static final String SORT_DOWNLOADS_LIST = "com.solarized.firedown.preferences.sort.downloads.list";

    public static final String SORT_VAULT_LIST = "com.solarized.firedown.preferences.sort.vault.list";

    // ---- bookmarks sync (docs/BOOKMARKS_SYNC.md) ----
    /** Whether bookmark sync is enabled (off by default; user opts in). */
    public static final String SYNC_ENABLED = "com.solarized.firedown.preferences.sync.enabled";
    /** The hosted backend base URL (api.firedown.app): bookmark sync, crash
     *  reports, feedback, the P2P mailboxes and relay credentials. Bookmark sync
     *  is pinned to this — there is no BYO-backend picker. See
     *  {@code SyncManager#backendUrl}. */
    public static final String SYNC_DEFAULT_BACKEND = "https://api.firedown.app";
    /** Epoch millis of the last successful sync (0 = never). */
    public static final String SYNC_LAST_SYNCED_AT = "com.solarized.firedown.preferences.sync.last.synced.at";
    /** Last server document version observed (status display). */
    public static final String SYNC_LAST_VERSION = "com.solarized.firedown.preferences.sync.last.version";
    /** True when the last terminal sync was a (non-transient) failure — drives
     *  the toolbar indicator's error state. Cleared on the next success. */
    public static final String SYNC_LAST_ERROR = "com.solarized.firedown.preferences.sync.last.error";
    /** True once the Bookmarks "sync is available" announce banner has been
     *  dismissed (or sync was enabled) — retires it permanently. */
    public static final String SYNC_BANNER_DISMISSED = "com.solarized.firedown.preferences.sync.banner.dismissed";
    /** Settings entry that opens the bookmarks-sync screen. */
    public static final String SETTINGS_SYNC = "com.solarized.firedown.preferences.settings.sync";
    /** Sync screen actions (clickable preferences). */
    public static final String SETTINGS_SYNC_SHOW_CODE = "com.solarized.firedown.preferences.sync.show.code";
    /** Exports the recovery code to a user-chosen text file (SAF). */
    public static final String SETTINGS_SYNC_RESTORE = "com.solarized.firedown.preferences.sync.restore";
    /** Opens the offline "How sync encryption works" FAQ dialog. */
    public static final String SETTINGS_SYNC_HELP = "com.solarized.firedown.preferences.sync.help";
    /** "I have a recovery code" — adopt another phone's code on this device (the
     *  new-phone door: the same code + the same folder = the same backups). */
    public static final String SETTINGS_SYNC_LINK_CODE = "com.solarized.firedown.preferences.sync.link.code";
    /** Right-to-erasure: delete the encrypted document from the server. */
    // (No category-header keys: the Backup screen is header-FREE — the last
    // header, Bookmarks, umbrella'd every row after it as its children, and
    // every category on the merged screen had collapsed to a single child.)

    // ---- Backup (encrypted downloads → a folder the user picks, SAF) ----
    // A SEPARATE feature from the local "Safe Folder" (file_safe / files/safe/),
    // which never leaves the device. Backup deliberately DOES leave the device,
    // end-to-end encrypted into a folder of the user's choosing (Google Drive,
    // Dropbox, Nextcloud, an SD card — any Storage Access Framework provider),
    // sharing the bookmark-sync recovery code (one key for both). User-facing
    // copy says "Backup", never "vault" — that word is the local Safe Folder.
    // Internal names keep the historical Cloud*/Vault* prefixes (the classes,
    // the keys below, the nav ids): the hosted service they were built for is
    // gone, the shapes survived — see CLAUDE.md "Backup — the folder model".
    /** Set once a backup folder has been chosen. Unlike bookmark sync there is
     *  no on/off switch (backup is action-driven — backing up a download sets it
     *  up on demand); this flag exists so disabling bookmark sync does NOT wipe
     *  the shared recovery code while Backup still needs it (and vice-versa).
     *  "Delete backed-up files" keeps it: the folder stays chosen, so the next
     *  backup lands in the same place. */
    public static final String CLOUD_BACKUP_ENABLED = "com.solarized.firedown.preferences.cloud.backup.enabled";
    /** True once the Downloads "back up your downloads" announce banner has been
     *  dismissed (or Backup got set up) — retires it permanently. The twin
     *  of {@link #SYNC_BANNER_DISMISSED}, which does the same for the Bookmarks
     *  list's sync banner. */
    public static final String CLOUD_BACKUP_BANNER_DISMISSED = "com.solarized.firedown.preferences.cloud.backup.banner.dismissed";
    /** False once the user picked "Off" in the player's Subtitles sheet: a
     *  downloaded subtitle then no longer shows by itself (it stays one tap
     *  away in the sheet). Picking a track turns it back on. Default true. */
    public static final String PLAYER_SUBTITLES_ON = "com.solarized.firedown.preferences.player.subtitles.on";
    /** CACHE, not a setting: the last successfully-read total bytes held in the
     *  backup folder (-1 = unknown). The in-memory {@code lastStatus()} snapshot
     *  dies with the process; this survives it so the Backup hero's
     *  folder-unreachable state can say "Last seen: N files · X" and the
     *  Downloads banner can gate on a known-empty folder without a listing.
     *  Cleared wherever the data it describes can vanish — "Delete backed-up
     *  files" and a forgotten folder. That clearing is what makes reading it
     *  back safe. */
    public static final String CLOUD_LAST_TOTAL_BYTES = "com.solarized.firedown.preferences.cloud.last.total.bytes";
    /** The file count twin of {@link #CLOUD_LAST_TOTAL_BYTES} (-1 = unknown). */
    public static final String CLOUD_LAST_FILE_COUNT = "com.solarized.firedown.preferences.cloud.last.file.count";
    /** The persisted SAF tree grant of the backup folder, as a URI string
     *  (absent = no folder chosen). The grant itself lives with the system
     *  ({@code takePersistableUriPermission}); this only remembers WHICH tree.
     *  Deliberately in the default prefs (which Auto Backup carries): on a
     *  restored install the URI names a grant this install does not hold, and
     *  the Backup screen's folder-unreachable state ("Choose the folder again")
     *  is exactly the right first screen for a new phone. */
    public static final String FOLDER_BACKUP_TREE_URI = "com.solarized.firedown.preferences.cloud.backup.folder.tree";
    /** The picked folder's display name as its provider reports it, remembered
     *  by FolderStore.isReachable so the "Google Drive › Backups" location can
     *  be painted without a provider round trip. Cleared with the tree. */
    public static final String FOLDER_BACKUP_TREE_NAME = "com.solarized.firedown.preferences.cloud.backup.folder.name";
    /** Settings entry that opens the Backup screen (historical key; unreferenced). */
    public static final String SETTINGS_CLOUD_BACKUP = "com.solarized.firedown.preferences.settings.cloud.backup";
    /** Backup screen actions (clickable preferences). */
    public static final String SETTINGS_CLOUD_BACKUP_STATUS = "com.solarized.firedown.preferences.cloud.backup.status";
    public static final String SETTINGS_CLOUD_BACKUP_FILES = "com.solarized.firedown.preferences.cloud.backup.files";
    /** The Backup screen's "Backup folder" row: title + the location as its
     *  summary; tap = change it (confirmed while the folder holds files). */
    public static final String SETTINGS_CLOUD_BACKUP_FOLDER = "com.solarized.firedown.preferences.cloud.backup.folder";
    public static final String SETTINGS_CLOUD_BACKUP_SHOW_CODE = "com.solarized.firedown.preferences.cloud.backup.show.code";
    /** The ONE erasure door on the Backup screen — opens the scoped sub-screen. */
    public static final String SETTINGS_CLOUD_DELETE = "com.solarized.firedown.preferences.cloud.delete";
    /** The Backup screen's two title-less card groups SyncSettingsFragment
     *  swaps by life stage: the recovery-code pair, and the daily-use rows
     *  (Backups / Sync bookmarks). Group containers, never persisted. */
    public static final String SETTINGS_CLOUD_GROUP_KEY = "com.solarized.firedown.preferences.cloud.group.key";
    public static final String SETTINGS_CLOUD_GROUP_USE = "com.solarized.firedown.preferences.cloud.group.use";
    /** The two rows of the "Delete backup data" sub-screen (CloudDeleteFragment). */
    public static final String SETTINGS_CLOUD_DELETE_BOOKMARKS = "com.solarized.firedown.preferences.cloud.delete.bookmarks";
    public static final String SETTINGS_CLOUD_DELETE_BACKUPS = "com.solarized.firedown.preferences.cloud.delete.backups";
    public static final String SETTINGS_CLOUD_BACKUP_HELP = "com.solarized.firedown.preferences.cloud.backup.help";

    /**
     * Bookmarks-list sort order toggle: false (default) = recency
     * (file_date DESC, the historical order), true = A–Z by title.
     * Governs only the unfiltered list — search results stay
     * recency-ordered.
     */
    public static final String SORT_BOOKMARKS_ALPHA = "com.solarized.firedown.preferences.sort.bookmarks.alpha";

    public static final String SETTINGS_AUTOFILL = "com.solarized.firedown.preferences.browser.password";

    /** Settings row opening the system's notification settings for the app. */
    public static final String SETTINGS_NOTIFICATIONS = "com.solarized.firedown.preferences.notifications";

    /**
     * Block "open in app" / "install our app" links a page fires BY ITSELF
     * (no tap, not typed: GeckoView's hasUserGesture false), Play Store
     * pushes included, with a snackbar naming the app and carrying Open.
     * A link the user tapped or typed always asks (the open-in-app sheet),
     * and mailto:/tel:/sms:/geo: are never blocked. When OFF, page-fired
     * links ask too. The rules are AppLinkPolicy's.
     *
     * Default ON: app-install/open nags are near-universally unwanted, matching
     * the app's other hardened defaults (HTTPS-only, disk cache off).
     *
     * The key value keeps the legacy …block.playstore.redirects name on purpose.
     * Changing the DEFAULT (false→true) needs no new key here: there's no
     * semantic inversion (true still means "block"), and the app never persists
     * defaults (no PreferenceManager.setDefaultValues), so an untouched install
     * reads the new default while a user who explicitly toggled keeps their
     * stored choice. (The new-key rule applies to enable→disable *inversions*,
     * which this isn't.)
     */
    public static final String SETTINGS_BLOCK_APP_REDIRECTS =
            "com.solarized.firedown.preferences.browser.block.playstore.redirects";

    public static final boolean DEFAULT_BLOCK_APP_REDIRECTS = true;

    /**
     * Address bar shows only the site's host at rest (www. stripped, no
     * scheme/path), the full URL once the field is focused — Chrome's and
     * Safari's shape (issue #306, item 4). Default OFF (maintainer call
     * after a build with it on: the full URL at rest is what Brave shows
     * and what the bar showed before the switch existed; the host-only
     * rendering stays as an opt-in). Applied by
     * {@code AutoCompleteEditText.setHostOnlyDisplay}; the full URL is the
     * stored location throughout, only the RESTING rendering changes, so
     * copy/edit/commit all see the real URL. Non-http(s) locations
     * (about:, file:, data:, error pages) always render in full. Flipping
     * the default needed no new key: the stored boolean keeps its meaning
     * (true = host only) and defaults are never persisted, so an untouched
     * install reads the new default and an explicit toggler keeps theirs.
     */
    public static final String SETTINGS_ADDRESS_BAR_HOST_ONLY =
            "com.solarized.firedown.preferences.browser.addressbar.hostonly";

    public static final boolean DEFAULT_ADDRESS_BAR_HOST_ONLY = false;

    /**
     * A link another app hands to Firedown (VIEW, SEND, a web search) opens
     * in a PRIVATE tab: out of history, its downloads in the Safe Folder.
     * Firefox for Android's "Open links in a private tab". OFF by default;
     * read by IntentHandler when the link arrives. The launcher's "New
     * private tab" shortcut (LauncherShortcuts) is the other way in.
     */
    public static final String SETTINGS_EXTERNAL_LINKS_PRIVATE =
            "com.solarized.firedown.preferences.browser.external.private";

    public static final boolean DEFAULT_EXTERNAL_LINKS_PRIVATE = false;

    /**
     * Settings → Privacy → "Let sites ask for your location". OFF by
     * default: no site gets the device's location and none asks. On, a site
     * asks with a dialog, Android asks for the location permission the first
     * time one is allowed, and each answer is kept per site (the shield's
     * Site permissions list shows it, with Reset). Turning it off forgets
     * every site's location answer (GeckoRuntimeHelper.setLocationPrompts).
     */
    public static final String SETTINGS_LOCATION_ASK =
            "com.solarized.firedown.preferences.browser.location.ask";

    public static final boolean DEFAULT_LOCATION_ASK = false;

    /** Every stored location answer was forgotten since the switch was last on (GeckoRuntimeHelper). */
    public static final String LOCATION_ANSWERS_FORGOTTEN =
            "com.solarized.firedown.preferences.browser.location.forgotten";

    public static final String SETTINGS_THEME = "com.solarized.firedown.preferences.theme";

    public static final String SETTINGS_THEME_DEFAULT = "com.solarized.firedown.preferences.theme.default";

    public static final String SETTINGS_THEME_DARK = "com.solarized.firedown.preferences.theme.dark";

    public static final String SETTINGS_THEME_LIGHT = "com.solarized.firedown.preferences.theme.light";

    public static final String SETTINGS_THEME_OLED = "com.solarized.firedown.preferences.theme.oled";

    /**
     * Sentinel value stored in {@link #SETTINGS_THEME} when the user picks
     * AMOLED mode. Distinct from {@link androidx.appcompat.app.AppCompatDelegate}
     * MODE_NIGHT_* constants (which are -1, 1, 2, 3) so it survives a
     * round-trip through getInt without colliding. App.onCreate translates
     * this to MODE_NIGHT_YES + the OLED theme overlay.
     */
    public static final int THEME_OLED = -100;

    /**
     * The {@code prefers-color-scheme} web pages are told, derived from the
     * SAME pref that picks the app theme. Dark and OLED → dark, Light →
     * light, "follow system" → {@link GeckoRuntimeSettings#COLOR_SCHEME_SYSTEM}
     * (Gecko tracks the OS setting itself there).
     *
     * <p>History: the runtime booted on {@code COLOR_SCHEME_SYSTEM} regardless
     * of the app theme, and the only writer afterwards was
     * {@code BrowserFragment.onConfigurationChanged}, which never fires for a
     * theme switch ({@code uiMode} is not in the manifest's
     * {@code configChanges}; AppCompat recreates the activity instead). So a
     * user on app-Dark with the OS on Light got light web pages — the "dark
     * mode for all tabs" half of issue #306 that was actually a bug. Every
     * reader of the theme pref for this purpose goes through here so the two
     * can't disagree.</p>
     */
    public static int getPreferredColorScheme(SharedPreferences sharedPreferences) {
        int theme = sharedPreferences.getInt(SETTINGS_THEME, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM);
        if (theme == THEME_OLED || theme == AppCompatDelegate.MODE_NIGHT_YES) {
            return GeckoRuntimeSettings.COLOR_SCHEME_DARK;
        }
        if (theme == AppCompatDelegate.MODE_NIGHT_NO) {
            return GeckoRuntimeSettings.COLOR_SCHEME_LIGHT;
        }
        return GeckoRuntimeSettings.COLOR_SCHEME_SYSTEM;
    }

    /**
     * JavaScript JIT is ENABLED by default — turning it off globally noticeably
     * degrades complex sites, so it belongs with the other advanced "harden at a
     * cost" toggles in the Security section rather than being something a normal
     * user has to discover and switch on. This is a "Disable JIT" switch
     * (default OFF = JIT enabled), mirroring the SETTINGS_DISABLE_WEBGL /
     * SETTINGS_DISABLE_WASM convention. {@link
     * com.solarized.firedown.geckoview.GeckoRuntimeHelper#setJITCompiler}
     * receives the inverted value.
     *
     * <p>Deliberately a NEW key: the previous SETTINGS_ENABLE_JIT
     * (default-disabled, opt-in) value must not carry over on update, or users
     * who never touched it would read back {@code false} and stay on the old
     * JIT-disabled baseline under the new default-enabled semantics.</p>
     */
    public static final String SETTINGS_DISABLE_JIT = "com.solarized.firedown.preferences.browser.disable.jit";

    public static final boolean DEFAULT_DISABLE_JIT = false;

    public static final String SETTINGS_DISABLE_WEBGL = "com.solarized.firedown.preferences.browser.disable.webgl";

    public static final boolean DEFAULT_DISABLE_WEBGL = false;

    public static final String SETTINGS_ENABLE_RESIST_FINGERPRINTING = "com.solarized.firedown.preferences.browser.enable.resist.fingerprinting";

    public static final boolean DEFAULT_RESIST_FINGERPRINTING = false;

    /**
     * Spoof the timezone to UTC (anti-fingerprinting). Default OFF — UTC clocks
     * confuse calendar/scheduling sites, so it is a deliberate opt-in for the
     * privacy-conscious, like {@link #SETTINGS_ENABLE_RESIST_FINGERPRINTING}.
     * Unlike global Resist Fingerprinting this flips ONLY the JSDateTimeUTC
     * fingerprinting-protection target (FPP is already enabled at runtime), so it
     * does not degrade the rest of the page or media capture. Applied by {@link
     * com.solarized.firedown.geckoview.GeckoRuntimeHelper#setTimezoneSpoofing},
     * which adds/clears "+JSDateTimeUTC" on the global
     * privacy.fingerprintingProtection.overrides pref (independent of the
     * per-site granularOverrides pref).
     */
    public static final String SETTINGS_SPOOF_TIMEZONE = "com.solarized.firedown.preferences.browser.spoof.timezone";

    public static final boolean DEFAULT_SPOOF_TIMEZONE = false;

    // NOTE: the "Enable WebRTC" toggle (…browser.enable.webrtc, default OFF)
    // was REMOVED — WebRTC is now always on, the stock-Firefox posture. The
    // classic local-IP leak is already covered by mDNS candidate obfuscation
    // (kept ON for browsing, flipped only inside a P2P share session), and the
    // off-default broke real sites (Meet/Discord/WhatsApp calls) while the P2P
    // share had to pref-dance around it. If a disable-style switch is ever
    // reintroduced, it needs a NEW key (the JIT/WASM inversion rule).

    /**
     * STUN server used by the P2P direct-share connection (the "what's my
     * public address" echo — the only external party a share ever contacts,
     * and only when the two devices are on different networks). ONE url is
     * ever handed to the engine: listing several would make ICE query them
     * all in parallel, leaking the user's IP to every fallback on every
     * share. The value is either a full stun: url from the settings list or
     * {@link #P2P_STUN_CUSTOM_VALUE}, in which case the url typed by the
     * user lives in {@link #SETTINGS_P2P_STUN_CUSTOM}. Resolve through
     * {@link #getP2pStunServer}.
     */
    /** Root-settings DOOR to the Direct share sub-screen (DirectShareFragment). */
    public static final String SETTINGS_P2P_SCREEN = "com.solarized.firedown.preferences.p2p.screen";
    /** Root-settings DOOR to the Security sub-screen (SecurityFragment). */
    public static final String SETTINGS_SECURITY_SCREEN = "com.solarized.firedown.preferences.security.screen";
    /** Root-settings DOOR (Privacy) to the blocked-stats sub-screen
     *  (BlockedStatsFragment) — the built-in ad blocker's lifetime tallies;
     *  its summary is the live count. */
    public static final String SETTINGS_BLOCKED_STATS_SCREEN = "com.solarized.firedown.preferences.privacy.blocked.stats";
    public static final String SETTINGS_P2P_STUN = "com.solarized.firedown.preferences.p2p.stun.server";

    public static final String DEFAULT_P2P_STUN = "stun:stun.cloudflare.com:3478";

    public static final String SETTINGS_P2P_STUN_CUSTOM = "com.solarized.firedown.preferences.p2p.stun.custom";

    public static final String P2P_STUN_CUSTOM_VALUE = "custom";

    public static String getP2pStunServer(SharedPreferences sharedPreferences) {
        String value = sharedPreferences.getString(SETTINGS_P2P_STUN, DEFAULT_P2P_STUN);
        if (P2P_STUN_CUSTOM_VALUE.equals(value)) {
            String custom = sharedPreferences.getString(SETTINGS_P2P_STUN_CUSTOM, "");
            // An empty custom entry falls back to the default rather than
            // silently downgrading every share to host-candidates-only.
            if (custom == null || custom.trim().isEmpty()) {
                return DEFAULT_P2P_STUN;
            }
            return custom.trim();
        }
        return value;
    }

    /**
     * Direct share: share the whole offer in the link ({@code FDS1.}, ~1.2 K
     * characters) instead of the short {@code FDO1.} link whose offer (file
     * name, size, device name) is held for 15 minutes by the rendezvous
     * mailbox. Off by default: a privacy preference set once, never a
     * question asked at every share.
     */
    public static final String SETTINGS_P2P_PRIVATE_LINKS = "com.solarized.firedown.preferences.p2p.private.links";
    public static final boolean DEFAULT_P2P_PRIVATE_LINKS = false;

    /**
     * OPTIONAL TURN relay for the P2P share — the ONLY way two peers that
     * can't reach each other directly (both on mobile data / CGNAT, or one
     * behind a full-tunnel VPN) can connect: the relay forwards the (still
     * E2E-encrypted) DataChannel. Default is EMPTY = no relay (the privacy
     * default — a share then contacts nothing but the STUN echo, and a
     * truly-unreachable pair fails honestly). When set, ICE only actually
     * relays through it if a direct path fails. Unlike STUN there is no shipped
     * list: TURN needs credentials, so it's a user-entered url + username +
     * credential (typically the user's own coturn). {@code turn:}/{@code turns:}
     * scheme is validated in the settings editor.
     */
    public static final String SETTINGS_P2P_TURN_URL = "com.solarized.firedown.preferences.p2p.turn.url";
    public static final String SETTINGS_P2P_TURN_USER = "com.solarized.firedown.preferences.p2p.turn.user";
    public static final String SETTINGS_P2P_TURN_CRED = "com.solarized.firedown.preferences.p2p.turn.cred";

    // NOTE: there is deliberately NO baked-in TURN credential. A static
    // credential shipped in the (open-source) app would hand the relay to the
    // whole internet as an open proxy. The first-party Firedown relay is FREE
    // and on by default, but its credentials are FETCHED per share session —
    // short-lived coturn REST creds from the endpoint below (anonymous GET, no
    // identifiers; server half in firedown-api handler_relay.go, coturn abuse
    // rails in deploy/turn-provision.sh). Fetch failure degrades to
    // direct+STUN-only. The user-configured TURN above remains as an ADDITIONAL
    // relay for networks the default can't cross.

    /** TURN credential minting endpoint for the P2P share's free relay
     *  fallback — same host the bookmark sync uses. Returns
     *  {@code {urls[], username, credential, ttl_seconds}} (coturn REST API);
     *  404 while the server side isn't deployed, which the controller treats
     *  as "no relay" and proceeds without one. */
    public static final String P2P_RELAY_CREDS_URL = SYNC_DEFAULT_BACKEND + "/v1/relay/creds";

    /** PoW challenge endpoint gating the relay-creds mint (anti-abuse): the
     *  client fetches {@code {challenge, pow_bits}}, solves the hashcash, and
     *  passes challenge+nonce to {@link #P2P_RELAY_CREDS_URL}. 404 when relay
     *  or PoW is off → the client skips straight to a relay-less share. */
    public static final String P2P_RELAY_CHALLENGE_URL = SYNC_DEFAULT_BACKEND + "/v1/relay/challenge";

    /** P2P answer-rendezvous BASE — the one-time mailbox that removes the
     *  reply step from a cross-network share. The sender mints an id, embeds
     *  {@code <base>/a/<id>} in the offer and long-polls {@code …?wait=1};
     *  the receiver POSTs its answer there. Self-contained offer (never
     *  uploaded); the LAN answer return is tried first, this second, the
     *  reply link/QR only if this is unreachable. Server half:
     *  firedown-api handler_rendezvous.go. */
    public static final String P2P_RENDEZVOUS_URL = SYNC_DEFAULT_BACKEND + "/v1/p2p";

    /** A configured TURN relay, or {@code null} when none is set. */
    public static final class P2pTurn {
        public final String url;
        public final String username;
        public final String credential;

        public P2pTurn(String url, String username, String credential) {
            this.url = url;
            this.username = username;
            this.credential = credential;
        }
    }

    /**
     * Signaling relay origin for the P2P share (see {@code signaling/server.js}),
     * a BUILD-TIME constant — deliberately NOT a settings row (a niche knob;
     * the "Link relay" preference + editor were removed to keep Direct share
     * settings to the two rows people actually use). EMPTY = serverless, the
     * shipping state: a shared link completes on the same network (LAN answer
     * return) and cross-network uses the reply code; the built-in TURN relay
     * covers the hard NETWORKS either way (signaling and media relay are
     * orthogonal). If a first-party relay (e.g. {@code https://sig.firedown.app})
     * is ever deployed, set it here and the whole one-link flow — controller
     * plumbing, deep-link routing — comes alive unchanged.
     */
    private static final String P2P_SIGNALING_DEFAULT = "";

    /** The signaling relay origin (no trailing slash), or empty = serverless. */
    @NonNull
    public static String getP2pSignalingUrl(SharedPreferences sharedPreferences) {
        return P2P_SIGNALING_DEFAULT;
    }

    @Nullable
    public static P2pTurn getP2pTurn(SharedPreferences sharedPreferences) {
        String url = sharedPreferences.getString(SETTINGS_P2P_TURN_URL, "");
        if (url == null || url.trim().isEmpty()) {
            return null;
        }
        return new P2pTurn(
                url.trim(),
                sharedPreferences.getString(SETTINGS_P2P_TURN_USER, "").trim(),
                sharedPreferences.getString(SETTINGS_P2P_TURN_CRED, "").trim());
    }

    /**
     * WebAssembly is ENABLED by default — disabling it globally broke sites
     * that hard-require WASM with no obvious recovery.
     * This is a "Disable WebAssembly" switch (default OFF = WASM enabled),
     * mirroring the SETTINGS_DISABLE_WEBGL convention. It is a plain global
     * switch on the Security screen, like JIT and WebGL: the per-site
     * allowlist + "Enable for {host}?" snackbar that once accompanied it
     * were built for the era when WASM was OFF by default and every user hit
     * broken sites; with the default flipped they only served the few who
     * deliberately turned WASM off, and were removed (own Room DB, detector
     * content script, settings sub-screen). Don't reintroduce them.
     *
     * <p>Gecko keeps {@code javascript.options.wasm_trustedprincipals} on,
     * so privileged engine code — the built-in translator's Bergamot WASM —
     * keeps running when this switch is on; it only affects web pages.</p>
     *
     * <p>Deliberately a NEW key: the previous SETTINGS_ENABLE_WEBASSEMBLY
     * (default-disabled) value must not carry over on update, or users who
     * never touched it would stay on the old disabled baseline.</p>
     */
    public static final String SETTINGS_DISABLE_WASM = "com.solarized.firedown.preferences.browser.disable.webassembly";

    public static final boolean DEFAULT_DISABLE_WASM = false;

    /** Root-settings DOOR to the Translations sub-screen (TranslationsFragment). */
    public static final String SETTINGS_TRANSLATIONS_SCREEN = "com.solarized.firedown.preferences.translations.screen";

    /** Root-settings DOOR to the Add-ons sub-screen (AddonsFragment). */
    public static final String SETTINGS_ADDONS_SCREEN = "com.solarized.firedown.preferences.addons.screen";

    /**
     * Gecko's built-in translator (Firefox Translations). ON by default —
     * GeckoView ships {@code browser.translations.enable=true} and the
     * engine is entirely on-device (Bergamot in WASM); the only network
     * touch is the one-time download of a language's model files from
     * Mozilla's Remote Settings the first time that language is translated.
     * OFF stops the per-page language detection too, so a user who wants no
     * Mozilla contact at all has one switch. Maps to
     * {@code browser.translations.enable} via
     * {@link com.solarized.firedown.geckoview.GeckoRuntimeHelper#setTranslationsEnabled}.
     */
    public static final String SETTINGS_TRANSLATIONS_ENABLED = "com.solarized.firedown.preferences.translations.enabled";

    public static final boolean DEFAULT_TRANSLATIONS_ENABLED = true;

    /**
     * Whether Gecko should OFFER a translation (the snackbar) when a page is
     * in a language the user doesn't read. Maps to
     * {@code browser.translations.automaticallyPopup} through
     * {@code GeckoRuntimeSettings.setTranslationsOfferPopup}; off, the
     * popup's "Translate page" row is still the manual door.
     */
    public static final String SETTINGS_TRANSLATIONS_OFFER = "com.solarized.firedown.preferences.translations.offer";

    public static final boolean DEFAULT_TRANSLATIONS_OFFER = true;

    public static final String SETTINGS_ENABLE_DRM = "com.solarized.firedown.preferences.browser.enable.drm";

    /**
     * HTTPS-only mode — refuse plaintext HTTP loads, show a warning page
     * with a per-site override option. Default ON: the privacy gain is
     * substantial and modern sites are nearly all HTTPS; the warning page
     * makes the rare HTTP-only site one click to allow.
     */
    public static final String SETTINGS_HTTPS_ONLY = "com.solarized.firedown.preferences.browser.https.only";
    public static final boolean DEFAULT_HTTPS_ONLY = true;

    /**
     * Disk cache toggle. Off = on-disk caching (default), On = in-memory
     * cache only. Disabling defeats cross-site cache fingerprinting and
     * leaves no cached content on disk to recover, at the cost of slower
     * repeat visits. Default OFF (= disk cache enabled) since the perf
     * cost is the more visible of the two effects. Naming follows the
     * "Disable X" convention used by SETTINGS_DISABLE_WEBGL — the switch
     * ON means the privacy-preferring action.
     */
    public static final String SETTINGS_DISABLE_DISK_CACHE = "com.solarized.firedown.preferences.browser.disable.disk.cache";
    public static final boolean DEFAULT_DISABLE_DISK_CACHE = false;

    /**
     * Disable Google Safe Browsing — its blocklist of malware / phishing
     * URLs sends URL hash prefixes to Google for matching. The switch ON
     * stops those network calls but loses warnings on known-bad sites.
     * Default OFF (= Safe Browsing on) because the security benefit is
     * concrete and the privacy leak is hash-prefixes not full URLs.
     * Naming follows the "Disable X" convention.
     */
    public static final String SETTINGS_DISABLE_SAFE_BROWSING = "com.solarized.firedown.preferences.browser.disable.safebrowsing";
    public static final boolean DEFAULT_DISABLE_SAFE_BROWSING = false;

    public static final String SETTINGS_ANTI_TRACKING = "com.solarized.firedown.preferences.browser.tracking";

    public static final String SETTINGS_ANTI_TRACKING_DEFAULT = "com.solarized.firedown.preferences.browser.tracking.default";

    public static final String SETTINGS_ANTI_TRACKING_STRICT = "com.solarized.firedown.preferences.browser.tracking.strict";

    public static final String SETTINGS_ANTI_TRACKING_CUSTOM = "com.solarized.firedown.preferences.browser.tracking.custom";

    public static final String SETTINGS_ANTI_TRACKING_STRIP_LIST = "com.solarized.firedown.preferences.browser.tracking.strip.list";

    public static final String SETTINGS_ANTI_TRACKING_USER_PARAMS = "com.solarized.firedown.preferences.browser.tracking.strip.user.params";

    // Default tracking query parameter strip list. Whitespace-separated.
    // Union of Brave's curated kSimpleQueryStringTrackers
    // (brave-core/components/query_filter/browser/utils.cc), Firefox's
    // privacy.query_stripping.strip_list defaults, and standard utm_*
    // campaign parameters. Conditional / host-scoped entries (mkt_tok,
    // igsh on instagram, si on youtube, ...) are intentionally excluded
    // — GeckoView's flat strip list cannot evaluate URL context, and
    // stripping them globally would break legitimate flows like
    // unsubscribe links.
    public static final String DEFAULT_QUERY_STRIP_LIST =
            "_kx _openstat at_recipient_id at_recipient_list bbeml bsft_clkid bsft_uid " +
                    "dclid epik et_rid fb_action_ids fb_comment_id fbclid gbraid gclid " +
                    "guce_referrer guce_referrer_sig hsCtaTracking igshid irclickid mc_cid mc_eid " +
                    "mkcid mkevt mkwid ml_subscriber ml_subscriber_hash msclkid mtm_cid oft_c " +
                    "oft_ck oft_d oft_id oft_ids oft_k oft_lk oft_sk oly_anon_id oly_enc_id pcrid " +
                    "pk_cid rb_clickid s_cid s_kwcid sc_customer sc_eh sc_uid sfmc_activityid " +
                    "sfmc_id sms_click sms_source sms_uph srsltid ss_email_id syclid ttclid " +
                    "twclid unicorn_click_id utm_campaign utm_content utm_medium utm_source " +
                    "utm_term vero_conv vero_id vgo_ee wbraid wickedid yclid ymclid ysclid";

    public static final String SETTINGS_CLEAR_DATA = "com.solarized.firedown.preferences.browser.clear";

    public static final String SETTINGS_DOWNLOADS = "com.solarized.firedown.preferences.downloads.location";

    public static final String SETTINGS_RESTORE_DOWNLOADS = "com.solarized.firedown.preferences.downloads.restore";
    /** Settings → Downloads → Storage: a click-row door to the Downloads-hosted Storage screen. */
    public static final String SETTINGS_STORAGE_SCREEN = "com.solarized.firedown.preferences.downloads.storage";

    /** The Captured sheet's standing choice: the highest quality a tap saves
     *  (CaptureChoice.BEST, 0, for no maximum) and whether captions in the
     *  phone's language come with it. */
    public static final String CAPTURE_MAX_QUALITY = "com.solarized.firedown.preferences.capture.max.quality";
    public static final String CAPTURE_CAPTIONS = "com.solarized.firedown.preferences.capture.captions";

    public static final String SETTINGS_SAVE_ASK = "com.solarized.firedown.preferences.downloads.save.ask";

    public static final String SETTINGS_GALLERY = "com.solarized.firedown.preferences.downloads.gallery";
    /** Internal: the gallery switch's backfill of files downloaded before it was turned on has run. */
    public static final String GALLERY_BACKFILLED = "com.solarized.firedown.preferences.downloads.gallery.backfilled";
    /** Internal: video rows marked "no thumbnail" before a mark needed two
     *  failures have been given another try (once). */
    public static final String THUMBNAIL_MARKS_RESET = "com.solarized.firedown.preferences.downloads.thumbnail.marks.reset";

    public static final boolean DEFAULT_SETTINGS_SAVE_ASK = false;

    public static final String SETTINGS_DOH = "com.solarized.firedown.preferences.browser.doh";

    public static final String SETTINGS_DOH_SWITCH = "com.solarized.firedown.preferences.browser.doh.switch";

    public static final String SETTINGS_DOH_PREF = "com.solarized.firedown.preferences.browser.doh.pref";

    public static final String SETTINGS_DOH_CUSTOM = "com.solarized.firedown.preferences.browser.doh.custom";

    /**
     * Sentinel SETTINGS_DOH value meaning "use the user-entered URL in
     * SETTINGS_DOH_CUSTOM". Every other SETTINGS_DOH value is itself a DoH
     * endpoint URL (see @array/settings_doh_servers). Must match the
     * trailing entryValue in that array.
     */
    public static final String SETTINGS_DOH_CUSTOM_VALUE = "custom";

    public static final String SETTINGS_TABS = "com.solarized.firedown.preferences.browser.tabs";
    public static final String SETTINGS_QUIT = "com.solarized.firedown.preferences.browser.quit";

    public static final String SETTINGS_QUIT_PREF = "com.solarized.firedown.preferences.browser.quit.pref";

    public static final String SETTINGS_QUIT_PREF_TABS = "com.solarized.firedown.preferences.browser.quit.pref.tabs";

    public static final String SETTINGS_QUIT_PREF_HISTORY = "com.solarized.firedown.preferences.browser.quit.pref.history";

    public static final String SETTINGS_QUIT_PREF_COOKIES = "com.solarized.firedown.preferences.browser.quit.pref.cookies";

    public static final String SETTINGS_QUIT_PREF_CACHE = "com.solarized.firedown.preferences.browser.quit.pref.cache";

    public static final String SETTINGS_COOKIES = "com.solarized.firedown.preferences.browser.cookies";

    // Default DoH endpoint when the toggle is enabled without an explicit
    // pick. Must match the first entry of @array/settings_doh_servers.
    // (DoH is gated by SETTINGS_DOH_SWITCH, off by default, so this only
    // takes effect once the user turns DoH on.)
    public static final String DEFAULT_SETTINGS_DOH = "https://dns.mullvad.net/dns-query";

    public static final String DEFAULT_SETTINGS_COOKIES = String.valueOf(ContentBlocking.CookieBehavior.ACCEPT_NON_TRACKERS);

    public static final String SETTINGS_VERSION = "com.solarized.firedown.preferences.about.version";

    public static final String SETTINGS_GECKO = "com.solarized.firedown.preferences.about.gecko";

    public static final String SETTINGS_UPDATE_CHECK = "com.solarized.firedown.preferences.about.update.check";

    public static final String SETTINGS_CONTACT = "com.solarized.firedown.preferences.about.contact";

    public static final String SETTINGS_WEBSITE = "com.solarized.firedown.preferences.about.website";

    public static final String SETTINGS_BLOCK_JAVASCRIPT = "com.solarized.firedown.preferences.browser.block.javascript";

    public static final String SETTINGS_APP_LOCK_MAIN = "com.solarized.firedown.preferences.lock.main";

    public static final String SETTINGS_APP_LOCK = "com.solarized.firedown.preferences.lock";

    public static final String SETTINGS_APP_LOCK_TIME = "com.solarized.firedown.preferences.lock.time";

    public static final String SETTINGS_APP_LOCK_UPDATE_TIME = "com.solarized.firedown.preferences.lock.update.time";

    public static final String SETTINGS_APP_LOCK_REQUIRED = "com.solarized.firedown.preferences.lock.required";

    public static final String SETTINGS_DONATE = "com.solarized.firedown.preferences.donate";

    /** Click-row → {@code ShareAppFragment} (QR + share-sheet link). */
    public static final String SETTINGS_SHARE_APP = "com.solarized.firedown.preferences.share.app";

    public static final String SETTINGS_SEARCH_ENGINE = "com.solarized.firedown.preferences.search.engine";

    /**
     * User-defined ("custom") search engine, Firefox-style: a display name,
     * a search-URL template with {@code %s} in place of the query, and an
     * optional suggestions-URL template (OpenSearch JSON). The templates are
     * validated at save time (SearchFragment) to contain exactly the
     * {@code %s} placeholder and no other {@code %} — both
     * {@code String.format} (search) and {@code URLUtil.composeSearchUrl}
     * (suggestions) consume them, and a stray {@code %} would throw in the
     * former while surviving the latter.
     */
    public static final String SETTINGS_SEARCH_ENGINE_CUSTOM = "com.solarized.firedown.preferences.search.engine.custom";
    public static final String SETTINGS_SEARCH_ENGINE_CUSTOM_ADD = "com.solarized.firedown.preferences.search.engine.custom.add";
    public static final String SETTINGS_SEARCH_ENGINE_CUSTOM_NAME = "com.solarized.firedown.preferences.search.engine.custom.name";
    public static final String SETTINGS_SEARCH_ENGINE_CUSTOM_URL = "com.solarized.firedown.preferences.search.engine.custom.url";
    public static final String SETTINGS_SEARCH_ENGINE_CUSTOM_SUGGESTION = "com.solarized.firedown.preferences.search.engine.custom.suggestion";

    /**
     * Sentinel stored in {@link #SETTINGS_SEARCH_ENGINE} while the custom
     * engine is selected. A sentinel — not the custom name — so renaming the
     * engine keeps the selection, and a deleted/renamed custom engine can
     * never shadow (or be shadowed by) a built-in. SearchFragment's name
     * validation rejects this value (and the built-in names) as a custom
     * engine name.
     */
    public static final String CUSTOM_SEARCH_ENGINE = "@custom";

    public static final String SETTINGS_ABOUT = "com.solarized.firedown.preferences.about";

    public static final String SETTINGS_LICENSE = "com.solarized.firedown.preferences.license";

    public static final String SETTINGS_SUPPORT = "com.solarized.firedown.preferences.support";

    /** Click-row → {@code FeedbackFragment} (anonymous POST /v1/feedback). */
    public static final String SETTINGS_FEEDBACK = "com.solarized.firedown.preferences.feedback";

    public static final String SETTINGS_TABS_ARCHIVE = "com.solarized.firedown.preferences.tabs.archive";

    public static final String SETTINGS_TABS_ARCHIVE_LAST_RUN = "com.solarized.firedown.preferences.tabs.archive.last.run";
    public static final String SETTINGS_TABS_ARCHIVE_INTERVAL = "com.solarized.firedown.preferences.tabs.archive.interval";
    /**
     * Archive same-page duplicate tabs, keeping the most recently used copy
     * (the Brave model). Default ON; gated under the master archive switch
     * but independent of the interval — the duplicate pass runs even with
     * the interval on "Never" (redundancy, not staleness).
     */
    public static final String SETTINGS_TABS_ARCHIVE_DUPLICATES = "com.solarized.firedown.preferences.tabs.archive.duplicates";

    /** Last time the web-history retention purge ran, used to throttle it to once/day. */
    public static final String SETTINGS_HISTORY_PURGE_LAST_RUN = "com.solarized.firedown.preferences.history.purge.last.run";

    /**
     * Snapshot of the archived-tab count at the moment the user last
     * dismissed the archive banner. The banner re-appears when the live
     * archived count exceeds this snapshot; tapping dismiss writes the
     * current count back so the banner stays gone until *more* tabs land
     * in the archive. Matches the count-driven inactive-tabs UX in
     * Fennec / Chrome / Edge.
     */
    public static final String SETTINGS_TABS_ARCHIVE_BANNER_DISMISSED_AT = "com.solarized.firedown.preferences.tabs.archive.banner.dismissed.at";

    /**
     * Cached archived-tab count windowed by {@link #SETTINGS_TABS_ARCHIVE_BANNER_LAST_INTERVAL}.
     * Written by the banner observer in TabsFragment whenever the
     * archived-count LiveData fires; read synchronously on the next
     * fragment open so we can decide whether to show the banner row
     * without waiting on the Room count query. Removes the ~250 ms
     * spinner gap between "open tabs page" and "tabs visible". Matches
     * how Chrome / Fenix avoid spinners on tab-switcher open — both
     * keep their tab + chrome state in an already-warm in-memory
     * store; for our archive count which lives in Room a small
     * SharedPreferences cache is the equivalent.
     *
     * <p>Default {@code -1} means "no cache, fall back to async wait".
     * The interval is stored alongside so a settings change
     * (day / week / month) invalidates the cache.</p>
     */
    public static final String SETTINGS_TABS_ARCHIVE_BANNER_LAST_COUNT = "com.solarized.firedown.preferences.tabs.archive.banner.last.count";
    public static final String SETTINGS_TABS_ARCHIVE_BANNER_LAST_INTERVAL = "com.solarized.firedown.preferences.tabs.archive.banner.last.interval";


    /**
     * "Reject cookie banners": the consent extension (assets/consent,
     * DuckDuckGo's autoconsent) answers consent pop-ups with reject and hides
     * the ones with no reject. Default ON. It replaced the patched uBlock's
     * cookie-notice list toggle, which hid banners (a different key: the
     * meaning changed from hiding to answering).
     */
    public static final String SETTINGS_REJECT_COOKIE_BANNERS = "com.solarized.firedown.preferences.consent.reject";
    public static final boolean DEFAULT_REJECT_COOKIE_BANNERS = true;

    public static final String DEFAULT_SEARCH_ENGINE = "DuckDuckGo";

    public static final String DEFAULT_SEARCH_AUTOCOMPLETE = "https://duckduckgo.com/ac/?q=%s&type=list";

    public static final String DEFAULT_SEARCH_FORMAT = "https://duckduckgo.com/?q=%s&ia=web";

    public static final int DEFAULT_DOWNLOADS = 0;

    public static final long FIVE_MINUTES_INTERVAL = 300_000L;
    public static final long FIFTEEN_MINUTES_INTERVAL = 900_000L;
    public static final long ONE_HOUR_INTERVAL = 3_600_000L;
    public static final long ONE_DAY_INTERVAL = 86_400_000L;
    public static final long ONE_WEEK_INTERVAL = 604_800_000L;
    public static final long THIRTY_DAYS_INTERVAL = 2_592_000_000L;
    public static final long NEVER_INTERVAL     = -1L;

    /** Web-history retention window: entries older than this are purged.
     *  NEVER_INTERVAL disables purging — history is kept indefinitely (like
     *  Firefox, which expires history by storage size, not a fixed age). The
     *  user can still clear it manually via the Delete-browsing dialog.
     *  WebHistoryDataRepository.purgeDatabase guards this value (a non-positive
     *  window must skip the purge, not delete everything). */
    public static final long HISTORY_RETENTION_INTERVAL = NEVER_INTERVAL;

    // Archive hygiene bounds, enforced on every auto-archive sweep
    // (GeckoStateDataRepository.archiveInactiveTabsLocked) so the archive
    // can't grow without limit — each archived row carries a full serialized
    // sessionState blob, so an "archive after 1 week" user would otherwise
    // accumulate them forever. No setting: these are sane fixed bounds. The
    // age horizon sits ABOVE the longest auto-archive interval (30 days) so a
    // tab the archive itself just moved is never immediately re-purged.
    /** Never keep more than this many archived tabs (newest by archive time). */
    public static final int  TABS_ARCHIVE_MAX_COUNT       = 200;
    /** Drop archived tabs whose archive time is older than this. */
    public static final long TABS_ARCHIVE_MAX_AGE_INTERVAL = 90L * ONE_DAY_INTERVAL;

    public static final int LIST_LIMIT = 25;



    public static boolean getJavascriptEnabled(SharedPreferences sharedPreferences){
        Log.d(TAG, "getJavascriptEnabled : " + !sharedPreferences.getBoolean(SETTINGS_BLOCK_JAVASCRIPT, false));
        return !sharedPreferences.getBoolean(SETTINGS_BLOCK_JAVASCRIPT, false);
    }

    public static boolean getSaveToGallery(SharedPreferences sharedPreferences){
        return sharedPreferences.getBoolean(SETTINGS_GALLERY, false);
    }

    /** Whether DNS-over-HTTPS is enabled (the master toggle). */
    public static boolean getDohEnabled(SharedPreferences sharedPreferences){
        return sharedPreferences.getBoolean(SETTINGS_DOH_SWITCH, false);
    }

    /**
     * The configured DoH endpoint URL: the persisted {@link #SETTINGS_DOH}
     * value is itself the URL for presets, or the user-entered
     * {@link #SETTINGS_DOH_CUSTOM} when the {@link #SETTINGS_DOH_CUSTOM_VALUE}
     * sentinel is selected. Single source of truth for every DoH consumer
     * (GeckoView TRR at boot/change, and the OkHttp resolver).
     */
    public static String getDohUri(SharedPreferences sharedPreferences){
        String value = sharedPreferences.getString(SETTINGS_DOH, DEFAULT_SETTINGS_DOH);
        if (SETTINGS_DOH_CUSTOM_VALUE.equals(value)) {
            return sharedPreferences.getString(SETTINGS_DOH_CUSTOM, "");
        }
        return value;
    }

    public static int getAntiTrackingCategories(SharedPreferences sharedPreferences){
        if(sharedPreferences.getBoolean(SETTINGS_ANTI_TRACKING_STRICT, false)){
            return ContentBlocking.AntiTracking.STRICT;
        }else if(sharedPreferences.getBoolean(SETTINGS_ANTI_TRACKING_DEFAULT, true)
                || sharedPreferences.getBoolean(SETTINGS_ANTI_TRACKING_CUSTOM, false)){
            return ContentBlocking.AntiTracking.DEFAULT;
        }else{
            return ContentBlocking.AntiTracking.NONE;
        }
    }

    public static int getEnhancedTrackingProtectionLevel(SharedPreferences sharedPreferences){
        if(sharedPreferences.getBoolean(SETTINGS_ANTI_TRACKING_STRICT, false)){
            return ContentBlocking.EtpLevel.STRICT;
        }else if(sharedPreferences.getBoolean(SETTINGS_ANTI_TRACKING_DEFAULT, true)
                || sharedPreferences.getBoolean(SETTINGS_ANTI_TRACKING_CUSTOM, false)){
            return ContentBlocking.EtpLevel.DEFAULT;
        }else{
            return ContentBlocking.EtpLevel.NONE;
        }
    }

    public static int getEnhancedTrackingProtectionCategories(SharedPreferences sharedPreferences){
        if(sharedPreferences.getBoolean(SETTINGS_ANTI_TRACKING_STRICT, false)){
            return ContentBlocking.EtpCategory.STRICT;
        }else{
            return ContentBlocking.EtpCategory.STANDARD;
        }
    }

    public static boolean getQueryParameterStrippingEnabled(SharedPreferences sharedPreferences){
        return sharedPreferences.getBoolean(SETTINGS_ANTI_TRACKING_CUSTOM, false);
    }

    public static String[] getQueryParameterStripList(SharedPreferences sharedPreferences){
        String raw = sharedPreferences.getString(SETTINGS_ANTI_TRACKING_STRIP_LIST, DEFAULT_QUERY_STRIP_LIST);
        if(raw == null) return new String[0];
        String trimmed = raw.trim();
        if(trimmed.isEmpty()) return new String[0];
        return trimmed.split("\\s+");
    }

    /**
     * DRM defaults to off: Firedown can't download DRM-protected content,
     * and with EME off a page can't learn which DRM formats the phone
     * supports. On, every page that asks for DRM gets it without a dialog.
     */
    public static boolean getDRMEnabled(SharedPreferences sharedPreferences){
        return sharedPreferences.getBoolean(SETTINGS_ENABLE_DRM, false);
    }


    public static int getCookieBehavior(SharedPreferences sharedPreferences){

        String cookieValue = sharedPreferences.getString(SETTINGS_COOKIES, DEFAULT_SETTINGS_COOKIES);

        return switch (cookieValue) {
            case "3" -> ContentBlocking.CookieBehavior.ACCEPT_VISITED;
            case "1" -> ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY;
            case "4" -> ContentBlocking.CookieBehavior.ACCEPT_NON_TRACKERS;
            case "5" -> ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY_AND_ISOLATE_OTHERS;
            case "2" -> ContentBlocking.CookieBehavior.ACCEPT_NONE;
            default -> ContentBlocking.CookieBehavior.ACCEPT_NON_TRACKERS;
        };
    }



}
