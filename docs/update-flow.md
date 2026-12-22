# Update flow and loading screen

Status: **approved 2026-12-02 (all recommendations), built on branch update-flow-mockup.** Mockup: `mockups/update-flow.html`. Two roadmap items
designed together:

- **A. Update Reliability and Communication (High):** a client too old for its server gets a dialog ("x days out of
  date, no sync until you update") with a per-platform update button; updating the web app takes one reload and says
  so (a toast).
- **B. Loading screen and download progress (Low):** plain HTML/CSS (Compose isn't loaded yet), indeterminate on a
  normal start, determinate download progress on the first start.

Nothing here is built. Values marked **proposed** need the user's OK.

## 1. Today: how a client learns it is too old

Two version numbers, both in `core` (`io.hiki.core.operations.CoreProtocol`):

| Constant | Value | Meaning |
|---|---|---|
| `OPS_VERSION` | 25 | The protocol this build speaks; sent on every sync request as `Hiki-Ops-Version`. |
| `FEED_COMPATIBLE_SINCE` | 21 | Oldest client that can still read this build's feed rows. |
| server `ROW_FEED_OPS_VERSION` (`HikiModule.kt`) | 21 | Reported as `minOpsVersion`; clients below it get **426**. |

Where it is detected:

1. **Adding a server** (`HikiAccountBackend.checkServer`, `GET /api/v1/health`): `opsVersion < app` →
   `ServerCheck.ServerTooOld` ("The server runs Hiki X, too old for this app"); `minOpsVersion > app` →
   `ServerCheck.AppTooOld` ("This app is too old for the server (Hiki X). Update it"). A text line in the sign-in flow.
2. **While syncing** (`storage/SyncClient.kt`): 426 or a feed whose `feedCompatibleSince` is above the app's ops
   version (`FeedTooNew`) → `BlockedReason.UpdateRequired`; 409 `serverTooOld` → `BlockedReason.ServerTooOld`. The
   sync indicator turns to **Sync stopped** (error colour, `ui-sync.md`) and its details say "The server has changes this
   version of Hiki can't read. Update Hiki to keep syncing." (`SessionSync.blockedText`). Local editing goes on; the
   outbox waits.
3. **Web only** (`wasmJsMain/Main.kt`, `LaunchedEffect(sessionState)`): on `UpdateRequired` the app flushes until
   nothing is unwritten, then calls `window.hikiUpdateNow()` (`service-worker-registration.js`), which runs
   `registration.update()`, tells the new worker to `skipWaiting` and reloads once it controls the page. Loop guard:
   once per 10 min per tab (sessionStorage).
4. **Desktop and Android:** nothing beyond the "Sync stopped" text. No button, no link, no version, no age.

Gaps for item A:

- **No release dates anywhere at runtime.** `SERVER_VERSION = "26.12.4.0"` (`HikiModule.kt`) is the single version
  source (root `build.gradle.kts` reads it by regex for the archive, image tag, desktop `packageVersion`, Android
  `versionName`/`versionCode`), but no date is stored; release dates exist only in `git log` (e.g. 26.11.1.1 on
  2026-11-27, 26.12.4.0 on 2026-12-02). "x days out of date" can't be computed today.
- **The app doesn't know its own release version** at runtime (no generated `BuildInfo` in `:app`; only the
  packaging metadata has it). The web app knows only its build hash (`HIKI_BUILD.version` in `sw.js`).
- `/api/v1/health` already returns `version`, `opsVersion`, `minOpsVersion` (no credential needed), so the client can
  ask the server for its version after a 426.
- The "too old" gate is the protocol, not the release: an app several releases behind still syncs as long as its ops
  version ≥ 21 (the server translates). So the dialog fires rarely (when `minOpsVersion` or `FEED_COMPATIBLE_SINCE`
  moves up: last at 26.11.3.1, ops 20 → 21).

## 2. Today: how the web app updates, and why it takes so many reloads

Files: `app/src/wasmJsMain/resources/{index.html, service-worker-registration.js, service-worker.js}`,
`app/webpack.config.d/service-worker-manifest.js` (generates `sw.js` with `HIKI_BUILD = {version, files, lazyFiles,
pageMarker}`), `server/.../WebAppRoutes.kt` (every file `Cache-Control: no-cache`, streamed with `FileContent`),
deploy.md "Offline web app".

Cache strategy: one cache `hiki-app-<build hash>` holds every file of one build, served **cache-first**; `/` asks the
server first (session check) but then serves **the cached page of the active build** even when the server answered
200 with a newer page. A new `sw.js` installs in the background (`cache.addAll` of all 72 files with
`cache: 'reload'`), then **waits**. The bundle's names aren't content-hashed, so builds are never mixed.

What a user sees after a deploy, tab open:

| # | Event | What runs | Why |
|---|---|---|---|
| 0 | Deploy. Open tab keeps working. | old build | Nothing ever calls `registration.update()` while a tab runs; browsers check `sw.js` only on navigation (and at most daily on events). The tab learns of the deploy only through a 426 (rare, §1). |
| 1 | User reloads (manual reload 1). | **old build** | The navigation is answered by the old worker from the old cache. The browser fetches the new `sw.js` in the background and starts installing (~30 MB raw / ~10.6 MB gzip). `register()` resolves while the new worker is still **installing**, and the registration script only checks `registration.waiting` at that moment → nothing switches. There is no `updatefound` / `statechange` listener for the starting tab. |
| 2 | User reloads again (manual reload 2). | old build boots… | Now `registration.waiting` is set, so the script posts `skipWaiting`. But `hiki.js` is a normal `<script>` right after the registration script, so the **old build has already started loading and booting** in parallel. |
| 3 | Automatic reload. | **new build** | `controllerchange` → `location.reload()`. The user sees the old app flash and restart. |

So: **two manual reloads and one automatic one**, with no message at any point (deploy.md states this: "a deploy reaches
a browser at its second start"). Worse cases:

- Reloading before the install finished (slow connection, 10.6 MB) restarts the count at step 1.
- Releases come in bursts (26.11.1.1 → 26.11.5.0 within two days; 26.12.1.0 → 26.12.4.0 within two days). A new
  `sw.js` while one is waiting makes the waiting one redundant: back to step 1.
- Every release precaches **all** files again (the version hash covers all of them, `cache.addAll` with
  `cache: 'reload'`), even the ones that didn't change (fonts, often the 0.9 MB SQLite wasm).
- Other tabs (since 2026-11-28) reload only when **hidden**, so a tab you keep looking at never updates.
- The install fails (and is retried only at the next start) if `/` is momentarily another build (mid-deploy) or the
  browser is signed out.
- **First visit downloads everything twice**: the page loads `hiki.js` and the wasm modules from the network (no
  controller yet) while the installing worker fetches the same files again with `cache: 'reload'` (bypassing the
  HTTP cache).

Desktop: `app/scripts/install-desktop.sh` builds (or takes `--from` an unpacked `hiki-desktop-<ver>-linux-x64.tar.gz`)
and swaps `~/.local/opt/hiki-desktop`. No update check, no notification; "run it again after each merge". Android:
`versionName`/`versionCode` from `SERVER_VERSION`, no store listing, no update channel. iOS: no native app; iPhone and
iPad use the web app (PWA), so they follow the web path.

## 3. Today: the web bootstrap (item B)

`index.html` loads, in order: `hiki.css`, `browser-check.js`, `startup-diagnostics.js`, `trusted-types.js`,
`service-worker-registration.js`, `hiki.js` (all with SRI `integrity` in production; no inline script or style: CSP).
The body holds only three hidden notices (insecure origin, unsupported browser, "Hiki couldn't start"). Until Compose
draws its first frame the page is **blank** (`--surface`), for 1–3 s from cache and much longer on a first visit.

Precached files (measured on the 2026-11-27 production build, 72 files):

| File | Raw | gzip |
|---|---|---|
| `c3db712b….wasm` (app) | 15.8 MB | 4.6 MB |
| `6c56c39d….wasm` (Skia) | 7.4 MB | 3.1 MB |
| `hiki.js` | 1.0 MB | 0.15 MB |
| `e97215a2….wasm` (SQLite) | 0.9 MB | 0.4 MB |
| fonts, PDF fonts, licences, small js | 4.8 MB | 2.3 MB |
| **Total** | **29.9 MB** | **≈ 10.6 MB** |

Plus the lazy colour emoji font (≈ 2 MB, first use only, since 26.11.5.0).

Can progress be measured? **Yes, with the right source of totals:**

- `Content-Length` is **not** reliable: Ktor's `FileContent` sends it, but the recommended Caddy config (`encode zstd
  gzip`, deploy.md) and nginx `gzip on` compress the wasm and js on the fly, which drops it (chunked).
- `fetch()` + `response.body.getReader()` counts **decoded** bytes, which equal the raw file sizes. So the build writes
  each file's raw size into `sw.js` (`HIKI_BUILD.sizes`), and progress = decoded bytes so far / sum of sizes.
  Works the same compressed or not, in Chrome, Firefox and Safari (iOS ≥ 18.2 is already required).
- The service worker does the downloading (install), so it reports progress to the page by `postMessage` to
  `clients.matchAll({includeUncontrolled: true})` (or a `BroadcastChannel('hiki-update')`).
- The Kotlin/Wasm loader's own `instantiateStreaming(fetch(…))` can't be observed, so the page must **not** race it:
  see §4.3.

## 4. Proposal

### 4.1 Versions and dates (server, build)

- `SERVER_RELEASE_DATE = "2026-12-02"` next to `SERVER_VERSION` in `HikiModule.kt` (the release checklist bumps both;
  the root build fails if it is missing or before the previous tag's date). **proposed**
- Root `build.gradle.kts` generates `io.hiki.app.BuildInfo { VERSION, RELEASE_DATE, PLATFORM }` for `:app` (all
  targets) from the same regex.
- `/api/v1/health` adds `releaseDate`. The 426 body adds `{serverVersion, serverReleaseDate, minOpsVersion}` so the
  client needs no second request.
- Client sends `Hiki-App-Version: 26.11.1.1 (web)` with sync requests (server logs which old clients still appear;
  admin panel can show "3 devices need an update" later).
- **"x days out of date"** = server release date − app release date (whole days, at least 1). 26.11.1.1
  (2026-11-27) on a 26.12.4.0 server (2026-12-02) → "5 days". Apps from before this change know no date: they keep
  today's behaviour (they can't show the new dialog anyway). A server without `releaseDate` (older): the dialog says
  "a newer version" without days.

### 4.2 Web: one-reload update, announced by a toast

1. **Notice a deploy while running.** The server reads its web build hash once at start (from `HIKI_WEB_DIR/sw.js`)
   and reports it in `/api/v1/health` (`webBuild`) and in the sync socket's hello. A deploy restarts the server, the
   socket reconnects, the app sees a different `webBuild` → `registration.update()`. Also on `visibilitychange` →
   visible and every 60 min (cheap: `sw.js` is 4 KB). **proposed**
2. **Download in the background, only what changed.** `HIKI_BUILD` gains per-file hashes and sizes; install copies
   unchanged files from the active build's cache and fetches only the changed ones (typically the app wasm and
   `hiki.js`, ≈ 5 MB gzip instead of 10.6). Progress messages as in §3.
3. **Toast when ready** (`updatefound` → `installed`): the app's snackbar (`ui-snackbar.md`, vibrant pill):
   **"A new version of Hiki is ready" · Reload**. Reload = `hikiPrepareReload` (flush) → `skipWaiting` → reload once on
   `controllerchange`. The loading screen shows "Updating Hiki…" for that moment.
4. **Or at a safe moment**: the existing "reload when hidden" rule (other tabs) also applies to the tab that got the
   toast; a tab that is next started gets the new build directly (5).
5. **At start: decide before booting.** Move `hiki.js` out of `index.html` into a new `hiki-loader.js` (plain JS,
   same-origin, SRI hash from the build) that: shows the loading screen; checks the registration; if a build is
   **waiting**, posts `skipWaiting` and reloads the 3 KB page **before** any wasm is fetched (invisible behind the
   loading screen); if one is **installing**, shows its progress and switches when done (at most ~10 s, then starts the
   old build and lets the toast handle it); else injects `hiki.js`.
6. **Too old (426)**: as today, but visible: the dialog (§4.4) opens in its "Updating" state with the download
   progress, then reloads. Loop guard stays.

Result: an open tab → **one click** (or zero, when it is next hidden); a new start → **zero visible reloads**.

### 4.3 Loading screen (item B)

- Static markup in `index.html` (`<main id="hiki-loading">`), styled by `hiki.css`, animated by CSS only (no inline
  style or script: CSP). Hidden when `data-hiki-started` is set (Main.kt already sets it after the first frame).
- **Normal start**: the Hiki icon (`icons/icon.svg`, 96 dp, as the PWA splash) and below it, after a 400 ms delay
  (no flash on a fast start), the **M3 Expressive loading indicator** (48 dp container, 38 dp morphing shape, `primary`;
  the spec's indicator for waits under ~5 s). Polygon keyframes are precomputed into `hiki.css`.
- **First visit** (no service worker controls the page): the loader registers the worker, **waits for its install**
  (which reports bytes) and starts the app only after it activated, so every file is downloaded once and the app
  then loads from the cache. Shows a **determinate wavy linear progress indicator** (M3 Expressive, 4 dp track,
  amplitude 3 dp, wavelength 40 dp; `primary` on `secondaryContainer`, stop dot) with "Downloading Hiki · 4.2 of
  10.6 MB" and "Next time Hiki starts at once, also offline." Falls back to the indeterminate start if the worker can't
  be used (private window, http).
- **Updating at start**: same layout, "Updating Hiki…" with the progress of the changed files.
- `startup-diagnostics.js` pauses its 60 s "couldn't start" timer while bytes are arriving.
- Wavy line: inline `<svg>` in `index.html` animated by `hiki.css` (CSP `img-src 'self'` forbids `data:` masks).

### 4.4 The "too old" dialog

Shown once per session when sync blocks with `UpdateRequired`; afterwards the Sync-stopped indicator's details carry
the same button. Local editing continues; the dialog may be dismissed ("Later").

- Title **"Update Hiki to keep syncing"**; body "This version of Hiki is **5 days** older than the one on
  hronopik.de. Sync is paused until you update. Your changes stay on this device and sync after the update."; a small
  version table (This device: Hiki 26.11.1.1 · 27 Nov 2026 / Server: Hiki 26.12.4.0 · 2 Dec 2026).
- Confirming button (FilledTonalButton) by platform:

| Platform | Button | Does |
|---|---|---|
| Web / installed web app (incl. iPhone, iPad) | **Update now** | §4.2: download with progress in the dialog, then reload. |
| iOS App Store app (future) | **Open App Store** | `itms-apps://` link to the listing. |
| Android | **Download update** (today) / **Open Play Store** (once listed) | Today: opens `https://<server>/download/android` (the release's APK, served by the server). |
| Desktop | **How to update** | Expands install-specific steps: today the Linux script install (download `hiki-desktop-26.12.4.0-linux-x64.tar.gz`, run `install-desktop.sh --from …`, restart; Copy buttons). The installer writes `install-kind` (`script`; later `msi`, `dmg`, `flatpak`) beside the app image so the dialog knows which steps to show. |

- States: **Out of date**, **Updating** (web: determinate progress, then "Restarting Hiki…"), **Couldn't update**
  (Retry), and for the opposite case **Server is out of date** (`ServerTooOld`: "hronopik.de runs Hiki 26.11.3.1,
  4 days older than this app. Sync is paused until the server is updated."; an admin gets "Open admin panel").

## 4.5 As built (2026-12-02)

- **Versions:** `SERVER_RELEASE_DATE` in HikiModule.kt (bump with `SERVER_VERSION`; the root build fails without it);
  core generates `io.hiki.core.HikiRelease`; `io.hiki.core.ReleaseAge` computes the days. No ops, workspace schema or
  accounts.db change.
- **Server:** `/api/v1/health` adds `releaseDate`, `webBuild` (read from `HIKI_WEB_DIR/sw.js` on each call) and
  `downloads`; the socket's `hello` answer carries `webBuild`; 426 bodies carry `serverVersion`, `serverReleaseDate`,
  `minOpsVersion` and the server logs the `Hiki-App-Version` of apps it turns away. **Downloads:** the admin puts
  `hiki-android.apk` and/or `hiki-desktop-linux-x64.tar.gz` into the data directory's `downloads/`; they are served at
  `/download/android` and `/download/desktop-linux` (no sign-in, saved as `hiki-<version>.apk` /
  `hiki-desktop-<version>-linux-x64.tar.gz`). Without the APK, Android's dialog says "Ask whoever runs <server> for the
  new version of Hiki" and has no download button.
- **Web:** `hiki-loader.js` replaces `service-worker-registration.js`; `index.html` keeps hiki.js's tag (with its SRI
  hash) in `<template id="hiki-app-script">`, which the loader copies into a new script element. sw.js's manifest is
  `app/web-build/service-worker-manifest-core.js` (`node --test hiki/app/web-build/`). The toast's Reload and the
  too-old flow go through `window.hikiReloadNow` / `window.hikiUpdateNow`; the app watches `window.hikiOnUpdate`.
- **App:** `io.hiki.app.update` (UpdateFlow in the shell, UpdateDialog, the pure UpdateDialogModel, AppUpdater per
  platform: WebAppUpdater, DesktopAppUpdater reading `install-kind` beside the app image, AndroidAppUpdater). The
  hero icon is `system_update` (FontSymbols); the server-too-old dialog uses `dns`, the failed one `cloud_off`.
- **Tests:** core ReleaseAgeTest; server UpdateInfoRoutesTest; app UpdateDialogModelTest, UpdateDialogUiTest; node
  tests of the manifest; `tools/rtc-browser-test/service_worker_update_test.py` (copied vs downloaded files, progress);
  `tools/rtc-browser-test/update_flow_e2e.py` (a real hosted server, counting reloads).

## 4.6 Fix: "Hiki couldn't start — Could not load hiki.js" after an update (2026-12-05)

**Seen:** after a server update, every reload showed "Could not load …/hiki.js (network, or its integrity didn't
match)": the page carried one build's SRI for hiki.js, the cache served another build's hiki.js.

**Cause:** a build's install downloaded its files first and checked only the page (`pageMarker`) at the end; the
files themselves were never compared with the manifest. When the server's directory changes during an install (a
rebuild in place: `wasmJsBrowserDistribution` syncs the files, then writes the SRI into index.html last, while the
server keeps serving; or files swapped one by one), the worker can take B's sw.js and page but A's hiki.js, and the
install succeeds. Its cache then holds a page and a hiki.js of different builds; served cache-first, the page's SRI
refuses hiki.js at **every** start until the next build. Reproduced headless (`tools/rtc-browser-test/
service_worker_mixed_build_test.py`, scenario `mid-copy-stays` with the old worker). Copying unchanged files from the
running build's cache spreads such a file into the next build. Also found: the running build's clean-up of legacy
caches deleted every other `hiki-app-*` cache, also the one a newer build was installing or waiting with.

**Fix:**
- **One build per cache (service-worker.js):** every file is checked against the manifest's hash (sha-256, first 16
  hex) before it goes into a build's cache: downloaded ones (a mismatch is downloaded again after 3 s, once; then the
  install fails and the next update check retries), copied ones, lazy ones, and a precached file the cache lost
  (refilled from the server only if it is this build's). A page missing from the cache is cached only with this
  build's `pageMarker`. The install fails if its cache disappeared meanwhile. The legacy clean-up deletes only the
  caches of the legacy clients it dropped.
- **Safety net (hiki-loader.js, startup-diagnostics.js):** if hiki.js still fails to load while the offline copy is
  in use, the loader (asked by startup-diagnostics.js before it shows the notice) checks that the server answers
  (`/api/v1/health`), unregisters the service worker, deletes the `hiki-app-*` caches and `hiki-meta`, and reloads:
  page and hiki.js then come from the server, and the worker installs afresh. Once per tab per 2 minutes
  (sessionStorage `hiki.appScript.recoveredAt`); offline, or a second failure, shows "Hiki couldn't start" as before.

## 5. Open questions (recommendations in bold)

All ten were decided as recommended on 2026-12-02.

See the report and the mockup's Alternatives panel; summarized:

1. Running tab with a new build ready: **toast + reload when hidden** / toast only / silent.
2. Too-old dialog on web: **opens directly in "Updating" (automatic, as today, but visible)** / asks first.
3. Dialog dismissable: **yes ("Later"), once per session, indicator keeps the button** / blocking.
4. Normal-start indicator: **M3 Expressive loading indicator (morphing shape)** / circular indeterminate / linear.
5. First-visit progress: **wavy linear** / flat linear / circular around the icon.
6. First visit waits for the worker's install (download once, then start) **yes** / start in parallel (double download, indeterminate).
7. Android distribution for the button: **APK served by the Hiki server at `/download/android`** now, Play Store later.
8. "x days" meaning: **server release date − app release date** / days since app release.
9. Toast after the reload ("Updated to Hiki 26.12.4.0 · What's new"): **no** for now (no changelog page yet) / yes.
