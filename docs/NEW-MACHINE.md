# Continuing development on another machine

Firedown links one compiled dependency that is built in its own repo and takes
hours (a Docker Gecko build): the patched GeckoView AAR from
[firedown-geckoview](https://github.com/solarizeddev/firedown-geckoview). It is not
in git. It travels as a **GitHub Release asset** of that repo, **pinned** in this
repo's `gradle.properties`, and is **fetched automatically** at Gradle sync. So a
new machine needs no library toolchain — only the pinned release to exist.

```
 build box                                   any other machine
 ─────────                                   ─────────────────
 firedown-geckoview: ./build.sh docker       git clone firedown
   → ./build.sh publish                      gh auth login
         ─── GitHub Release (tar.gz+sha256) ──▶  ./gradlew assembleDebug
 firedown: bump the pin in gradle.properties,      └ settings.gradle → scripts/fetch-prebuilts.sh
   commit                                               └ ~/.m2/…/geckoview/     ← firedown-geckoview@geckoview-<pin>
```

## One-time, on the machine that holds the compiled library (do this FIRST)

The pin in `gradle.properties` names a release that must exist. From the box
where the library was compiled:

```bash
# GeckoView — ~/.m2 must hold the pinned GECKOVIEW_VERSION (config/build.env)
cd firedown-geckoview
./build.sh publish                           # tag = geckoview-<version>, e.g. geckoview-157.0.20260924084938
```

It refuses an existing version, sha256s the asset, and prints the
`gradle.properties` line to pin. If the pin already matches, nothing else to do.

## On the new machine

1. Install: JDK 17, Android SDK (platform 37.1;
   Android Studio installs these on first sync), `git`, `bash`, `tar`,
   `sha256sum`, and the **GitHub CLI**: `gh auth login` (the library repo is
   private; this is the only credential the fetch needs. Without `gh`, export
   `GITHUB_TOKEN` with read access to it instead.)
2. Clone the app and build:
   ```bash
   git clone https://github.com/solarizeddev/firedown.git && cd firedown
   ./gradlew assembleDebug      # or open in Android Studio — sync fetches GeckoView
   ```
   The first sync prints `[prebuilts] downloading …`, verifies its sha256
   and installs GeckoView into
   `~/.m2/repository/org/mozilla/geckoview/`. Every later sync is silent.
3. Only if you will **rebuild GeckoView** there too, clone its repo as well; its
   `CLAUDE.md` carries the toolchain story (Docker). A library built locally lands exactly where
   the fetch would put it and is never re-fetched or overwritten.
4. Only if you will run the **browser harnesses**
   (`frame-meta-harness.mjs`, `bridge-dom-harness.mjs`, …): Node.js 18+, then
   `sh scripts/setup-playwright.sh` — Playwright and its Chromium into
   `~/.cache/firedown-playwright`, no root and no `npm i -g` (which fails where
   npm's global prefix is the system's). It needs `curl` and `unzip` (or
   `bsdtar`): it downloads the browsers itself, because `playwright install`
   hung unpacking them on Arch. Where Playwright's Chromium will not start (a
   distribution it builds nothing for), `FIREDOWN_CHROMIUM=/usr/bin/chromium`
   uses the system one.

## Things git does NOT carry — copy by hand if the new machine needs them

| what | where | needed for |
|---|---|---|
| Release signing key | wherever the Studio release wizard keeps it (`app/release/` is only its `output-metadata.json`) | signed release APKs; debug builds need nothing |
| `firedown.mappingUploadToken` (+ optional `firedown.mappingUploadUrl`) | `~/.gradle/gradle.properties` | `assembleRelease` (the `uploadReleaseMapping` task fails loudly without it; `-Pfiredown.mappingUpload=false` skips it) |
| `gh` login / `GITHUB_TOKEN` | `gh auth login` | the prebuilt fetch, publishing releases, `uploadUpdateRelease` |
| The old release APKs update patches start from | nothing to copy: `releaseStatus` downloads them from the URLs in `release-history.json` into `~/.gradle/caches/firedown-release-apks/` and checks their hashes | a release build's patches; it needs ~3 GB of free memory per patch job (`-Pfiredown.patchJobs=1` on a small machine, `-Pfiredown.updateDeltas=false` to skip them) |
| Gecko source + toolchain caches (`gecko/`, `.docker-build/`, `~/.mozbuild`) | firedown-geckoview, tens of GB | **don't copy** — `./build.sh docker` recreates them; a machine that only develops the app never needs them |
| `local.properties` (`sdk.dir`) | app root | Studio writes it on first open |

## Bumping GeckoView

1. Rebuild it on whichever box has the toolchain.
2. Publish: `./build.sh publish`
   (a NEW `GECKOVIEW_BUILD_DATE` per published build; a coordinate is
   published once, the script refuses a second upload under the same version).
3. In this repo change the pin in `gradle.properties`, commit.
4. Other machines: the next sync fetches it, beside the older version's `~/.m2`
   dir. `scripts/fetch-prebuilts.sh --force` replaces a copy of the same version.

## Why Releases, not git LFS / GitHub Packages / committing the binaries

The AAR is ~165 MB and changes only when the library is rebuilt. Committing it
(or LFS) keeps every revision in every clone forever
and LFS bandwidth on a private repo is metered; GitHub Packages' free private
tier holds about three AARs. A Release asset is free, unmetered, up to 2 GB,
addressed by a tag, and `gh` already carries the private-repo credential. The
cost is the pin and `gh auth login` once per machine.
