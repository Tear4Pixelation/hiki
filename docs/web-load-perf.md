# Web app load performance (cold start, workspace opening, offline)

Roadmap item (High): "Loading the Web App and new Workspaces takes Ages on iPad even in Offline". Measured 2026-12-11
on branch `worktree-agent-a545e8386e714096c` (based on master 49dcf99b); round 2 (the approved proposals) in §7.

## 1. Method

- **Build:** the production bundle (`:app:wasmJsBrowserDistribution`, Binaryen-optimised), served by a hosted JVM
  server (`:server:runJvm`, `HIKI_PUBLIC_ORIGIN=http://localhost:18760`), data in `build/perf/data`. No reverse proxy,
  so nothing is compressed (production compresses at Caddy/nginx, §4).
- **Browser:** headless Chromium (Playwright, persistent profile so the service worker, OPFS and localStorage survive
  reloads), viewport 1180 × 820, **CPU throttled 4×** (`Emulation.setCPUThrottlingRate`) to approximate an iPad. The
  throttle applies to the page's main thread; SQLite runs in a worker that is probably not throttled, so worker-side
  times are optimistic.
- **Data:** account "Anna"; workspace "Big" with **1,600 pages and 9,600 blocks** (nested 2 levels, pushed through the
  normal push endpoint), a tiny "Personal" workspace. The first font theme setup dialog was suppressed
  (`hiki.ui.fontThemeChosen`), as on a device that chose a theme.
- **Instrumentation** (kept in the app, costs one null check when unused):
  - `performance.mark("hiki:…")`: `loader`, `app-script` (hiki.js injected), `app-script-loaded` from hiki-loader.js;
    `main`, `fonts-loaded`, `health-answered`, `store-open`, `tree-loaded`, `session-open`, `first-sync` from the app
    (`StartupMarks`). Read them with `performance.getEntriesByType('mark')`; `?debugTiming` also logs them.
  - The harness wraps `WebAssembly.instantiateStreaming` (compile + instantiate times) and `Worker` (every message to
    and from the SQLite worker, with its SQL and round-trip time).
- **Runs**, one profile in sequence: **first** visit (service worker install, wasm, fonts, the current workspace's
  first feed), **warm** reload, **newws** (switch to the never-opened 1,600-page workspace via the registry, reload →
  its first feed), **warmbig** (reload, Big local), **offline** (`context.setOffline`), **lie-fi** (the server's port
  accepts connections and never answers: a network that reaches nothing, e.g. Wi-Fi without internet or a server
  unreachable behind its address; the browser still says "online").
- Scripts (not in the repo; in the worktree's `build/perf/`): `server.sh`, `setup.py` (accounts and data),
  `measure.py` (runs, marks, resources, worker log), `workers.py` (worker traffic between two marks), `blackhole.py`.
- Run-to-run variance is about ±15 % (the machine was also building at times).

## 2. Measured phases

Milliseconds from navigation start (4× CPU). "Usable" = `session-open`: the shell shows the workspace's page tree from
local data. `first-sync` = the first sync cycle finished (for a never-opened workspace: its pages appear only then).

| Run | Phase | Before | After |
|---|---|---:|---:|
| first visit | service worker install (`loader` → `app-script`, 31 MB decoded from localhost) | 1,460 | 1,150 |
| | wasm compile + instantiate (app module 19.3 MB / Skia 7.2 MB, in parallel) | 1,830 / 1,200 | 1,060 / 730 |
| | `main` (wasm running) | 5,047 | 3,304 |
| | `fonts-loaded` (first frame) | 6,392 | 4,102 |
| | health → store open (new database: migrations; SQLite workers started) | 2,812 (3 workers) | 1,383 (1 worker) |
| | usable (`session-open`) | 9,419 | 5,609 |
| | `first-sync` | 12,907 | 7,646 |
| warm reload | `main` | 1,403 | 1,281 |
| | health → store open | 557 (3 workers) | 405 (1 worker) |
| | usable | 2,435 | 2,141 |
| **never-opened workspace, 1,600 pages** | usable (empty tree until the feed is in) | 2,810 | 2,511 |
| | feed download (3.5 MB NDJSON, localhost) | 292 | 337 |
| | **`first-sync` (pages appear)** | **26,743** | **6,179** |
| | SQLite worker messages after `session-open` | 43,597 | 413 |
| warm reload, Big local | usable | 2,225 | 2,019 |
| offline (browser knows) | `app-script` (loader's update check) | 245 | 93 |
| | usable | 2,178 | 1,851 |
| **lie-fi** (server never answers) | page itself (`loader`) | **never (> 200 s)** | 3,101 |
| | usable | **never (> 200 s)** | **7,599** |

The "before" first visit ran while nothing else ran; part of its difference to "after" (wasm compile, `main`) is
variance, not a fix. The fixed phases are the store opening, the first feed and the network waits.

Sizes (the build of this branch):

| File | Raw | gzip -9 | brotli 11 |
|---|---:|---:|---:|
| app `.wasm` | 19,286 KB | 5,450 KB | 3,747 KB |
| Skia `.wasm` | 7,241 KB | 2,967 KB | 2,347 KB |
| SQLite `.wasm` | 858 KB | 396 KB | 344 KB |
| `hiki.js` | 969 KB | 151 KB | 120 KB |
| composeResources (fonts, licences) | 4.5 MB | | |

Second and later starts take every file from the service worker's cache (0 bytes transferred, verified).

## 3. Causes, ranked

1. **The first feed of a workspace cost three worker round trips per row** (fixed). Every SQL statement on the web is
   `prepare` + `step` + `close`, each a `postMessage` to the SQLite worker and back, and `stageFeedRows` ran one
   `INSERT` per row (plus one per access level). 1,600 pages → 14,400 rows → 43,597 messages → **24 s at 4×** after
   the 3.5 MB feed had arrived in 0.3 s. The workspace stays empty meanwhile. This is "new workspaces take ages".
2. **A network that reaches nothing blocked the start for minutes** (fixed). With the page in the cache:
   - the service worker answered `/` network-first with no timeout (the page didn't even load in 200 s);
   - hiki-loader.js waited up to 6 s for `sw.js`;
   - the health probe had no timeout; `registerLocalServer` then awaited a second health call (for the server's
     name) and `/me`, 30 s request timeout each.

   Airplane mode fails fast and was fine; Wi-Fi without internet, a captive portal or an unreachable server is what
   an iPad "offline" usually is, and that hung. This is "takes ages even in offline".
3. **Wasm compile/instantiate, ~0.8–1.8 s at 4× on every start** (not fixed, P6). Chromium caches compiled wasm;
   Safari has no compiled-wasm cache, so on the iPad every start compiles 19 MB + 7 MB again.
4. **The rest of a first feed, ~3.7 s for 1,600 pages at 4×** (not fixed, P1/P2): decoding 14,400 NDJSON lines with
   kotlinx.serialization on the main thread (wasm has one thread), staging, and the rebase. The worker answers in
   milliseconds; its replies wait for the busy main thread.
5. **Three SQLite workers per start** (fixed): the legacy-database check and the unused-database sweep each started
   a short-lived worker (load and compile SQLite, install the OPFS pool) before the session's own worker. ~150 ms each
   here (unthrottled worker); more on an iPad, where every OPFS access handle is slower.
6. **First-visit download**: 31 MB decoded, ~9 MB gzip / ~6.5 MB brotli for the wasm. Production depends on the
   proxy compressing (deploy.md's full Caddy config has `encode zstd gzip`; the repo's minimal `deploy/Caddyfile`
   doesn't, P4). Only the first visit and updates pay it.
7. **`PRAGMA quick_check` on every database open** (not changed, P5): reads the whole file; 65 ms for the
   1,600-page database here, grows linearly with size.
8. **Fonts:** 25 TTFs (1.4 MB) on a first visit (the "Pick a look" dialog loads every preview face, first run only),
   and all 19 KaTeX files as soon as a page with math is shown. Each is parsed on the main thread. Small, P8.

## 4. Fixes (done on this branch)

| # | Fix | Where | Gain (4×) | Risk |
|---|---|---|---|---|
| F1 | Prepared statements kept per SQL text (LRU 64; reset after each use; schema and transaction statements never kept; closed before the connection) | `storage/…/AndroidxSqlExecutor.kt`, `ClientDatabase.close` | a repeated statement: 1 worker message instead of 3 (all platforms reuse statements now) | Low: unit-tested (reuse, early-stopped query, failed statement not kept, `DROP TABLE` with kept statements) |
| F2 | Multi-row `INSERT … VALUES (…),(…)` (≤ 999 parameters per statement) for a feed's staged rows (bucketed per staging table, order kept within a table) and for access levels | `storage/…/MultiRowInsert.kt`, `SyncStorage.stageFeedRows`, `PendingOperations.storeAccess` | never-opened 1,600-page workspace: **26.7 s → 6.2 s** to its pages (43,597 → 413 messages) | Low: same effect as one row per statement (SQLite applies rows in order); an upsert clause falls back to one row at a time |
| F3 | One SQLite worker per start: `WebDatabaseFiles` uses the tab's parked pool worker and parks it afterwards; the session opens in it | `storage/…/WebStore.kt` (`withPoolWorker`), `WebDatabaseFiles.kt` | 2 fewer worker starts (SQLite load + OPFS pool install) per start and per workspace switch's file checks; first visit store opening 2.8 → 1.4 s | Low: the existing parking rules (`hikiReleased`) decide; another pool's worker never evicts the parked one |
| F4 | Bounded network waits at start: health probe ≤ 3 s with a remembered mode (0 when `navigator.onLine` is false); the server name refreshes in the background once known; `/me` ≤ 4 s when a signed-in account is known (no answer = offline, exactly today's offline path) | `WebStoreOpening.kt`, `HikiAccountBackend.registerLocalServer/adoptBrowserSession` | lie-fi: from never to 16.4 s | Low: a first start (nothing remembered) waits as before |
| F5 | Service worker: with the page cached, `/` waits ≤ 3 s for the server; the loader's `sw.js` check waits ≤ 3 s (was 6 s) and not at all when offline | `service-worker.js`, `hiki-loader.js` | lie-fi page: never → 3 s; offline start: `app-script` 245 → 93 ms | Low: a new build found later still comes as the toast; the signed-out redirect still comes from the app's `/me` |
| F6 | A page the service worker had to answer from its cache after ≥ 2.5 s (`window.hikiServerUnanswered`, from Navigation Timing) skips the remaining server waits: no update check, health counts as unreachable, `/me` ≤ 1 s | `hiki-loader.js`, `WebStoreOpening.kt` | lie-fi: 16.4 → **7.6 s** | Low: a slow but working network loses only the start's update check and session check, both retried later |

Tests: new `MultiRowInsertTest` (5); `RebaseTest`, `SqliteHikiStoreTest`, `TransactionsTest`, `MigrationTest`,
`SyncClientMovedOutTest`, `SyncClientUnknownKindsTest`; `WebAccountsTest`, `LegacyDatabaseMigrationTest`,
`LocalWorkspaceSettingsTest`; `service_worker_test.py` and `service_worker_update_test.py`;
`:app:compileKotlinWasmJs` and three production builds with `wasmJsVerifyDistribution`. No server code changed.

## 5. Proposals

Decided 2026-12-11: P1, P2, P5, P6 (safe wins), P7 (safe variant) and P8 approved and built (§7); P3 and P4 need
nothing (production serves zstd through Caddy); P9 waits for iPad numbers.

| # | Proposal | Expected gain | Risk / what it touches |
|---|---|---|---|
| P1 | **Decode and stage the first feed in the SQLite worker** (built, §7.1). | Most of the remaining ~3.7 s per 1,600 pages at 4×, and the UI stays responsive meanwhile | Medium: the worker protocol (ours) and SyncClient's receive path; no sync protocol, OPS or schema change |
| P2 | **Show a never-opened workspace progressively** (built, §7.5). | Pages visible before the whole feed is integrated | A18's "integrate in one transaction" as the user sees it (§7.5) |
| P3 | **Precompressed static files**: the build writes `.br`/`.gz` next to the wasm/js; the server sends them with `Content-Encoding` when the request accepts it (`Vary: Accept-Encoding`). | First visit/update ~31 MB → ~6.5 MB on servers without a compressing proxy | Not needed: production compresses at Caddy |
| P4 | **Check the production proxy** compresses wasm, js and the NDJSON feed. | | Done: production serves zstd through Caddy |
| P5 | **`PRAGMA quick_check` less often than at every open** (built, §7.2). | Tens of ms per open now, linear in database size | Integrity check timing (§7.2) |
| P6 | **Smaller app wasm** (safe wins built, the rest reported, §7.4). | Safari compiles on every start: compile time is roughly proportional to size | Build settings only |
| P7 | **Open the last workspace's database while `/me` is in flight** (safe variant built, §7.6). | One store opening per start online | Security review S1's account order (§7.6) |
| P8 | **Fonts**: fewer KaTeX and preview fonts at start (built, §7.3). | 9 fewer font files per start | Low |
| P9 | **Tune the new thresholds** (3 s page wait, 2.5 s "unanswered" signal, 3 s health, 4 s/1 s `/me`) with real iPad numbers, e.g. via `?debugTiming`. | — | — |

## 6. Not measured

- **A real iPad / Safari (WebKit)**: Playwright's WebKit build on this machine doesn't start (it needs `libicu` 74;
  installing a newer Playwright browser means a download). JavaScriptCore has no compiled-wasm cache, its OPFS
  access handles and `postMessage` are slower than Chromium's, so the worker-message fixes (F1–F3) should matter
  more there, not less. To measure on the iPad: open the app with `?debugTiming` and read the console (Web
  Inspector), or `performance.getEntriesByType('mark')`.
- **Real network latency**: everything ran on localhost (RTT ~0). Each sequential request at start (health, `/me`,
  `/workspaces`, the feed) adds one real RTT in production; P7's gain grows with it (the store opens during them).
- **Worker CPU throttling**: the 4× throttle is the main thread's; worker-side times are unthrottled.
- **Frame/rendering costs** (Skia, first paint of a large page tree) were not separated from the marks.

## 7. Round 2: the approved proposals (built)

Same method as §1 (4× CPU, the same data, production builds). Columns: **R1** = after round 1 (the "After" of §2),
**P1+P8** = with P1, P5, P6 and P8, **all** = with P2 and P7 too. Single runs, ±15 % variance; compare the spans
between marks more than the absolute times.

| Run | Span | R1 | P1+P8 | all |
|---|---|---:|---:|---:|
| warm reload | `health-answered` → `store-open` | 405 | 473 | **248** |
| | `health-answered` → usable (`session-open`) | 439 | 529 | **351** |
| | `main` → usable | 860 | 1,128 | **812** |
| warm reload, Big local | `health-answered` → usable | 486 | 534 | **340** |
| offline | `health-answered` → usable | 486 | 425 | **351** |
| **never-opened workspace (1,600 pages)** | `session-open` → `first-sync` | 3,668 | **2,514** | 2,692 |
| | SQLite worker `step` round trips (main thread) | 435 (2,329 ms) | **271 (1,212 ms)** | |
| | first sidebar rows (screenshots every ~150 ms) | at `first-sync` | at `first-sync` | **~0.95 s before `first-sync`** |
| start | font files loaded | 25 | **16** | 16 |
| | app `.wasm` raw / gzip | 19,750 / 5,450 KB | **18,653 / 5,235 KB** | 18,653 / 5,235 KB |

### 7.1 P1: the first feed staged in the SQLite worker

A workspace's first feed (no cursor) on the web is fetched by the database's own worker (`hikiStageFeed`,
`storage/web-worker/worker.js` with `feed-rows.js`; `WebFeedStager.kt`): same GET, headers and cookie as
`HttpSyncTransport` (`feedRequest`), so **no protocol change**. The worker parses the NDJSON lines and writes page and
block rows to the staging tables in transactions of 2,000 rows, only while the app has no transaction open
(`sqlite3_get_autocommit`), with the same multi-row statements as F2. Which fields become which columns comes from
Kotlin (`FeedStagingSpec`, the twin of `RowSql.pageArguments/blockArguments`); a value the spec can't map exactly (a
trashed page's `deletedAt`, a version beyond 2^53, an unknown layout) sends the line back. Every other line (header,
levels, removals, other row kinds) returns to `SyncClient` as text, in order, and is handled as before; the end line's
counts and `stagedRowCount()` are checked as before, and the integration is still the one rebase transaction.
Anything but a 200 falls back to the normal request (its error handling). Desktop and Android are unchanged
(`feedStager` null). Tests: `FeedStagingSpecTest` (the spec against the Kotlin path, and the fixture for
`tools/web-perf/feed_rows_test.mjs`, which checks `feed-rows.js` against the same cases).

### 7.2 P5: `PRAGMA quick_check` weekly

`ClientDatabase.prepare` runs `quick_check` when the database has no record of a passed check (new, from before this
rule, or unreadable), when the last passed check is older than **7 days**, when the clock went back, and before any
migration (an upgrade never writes into a damaged file). The time is the device key `integrity_checked_at` (no
schema change). Why not "after an unclean shutdown": a web tab is almost never closed cleanly, and a crash needs no
extra check, because SQLite's rollback journal keeps every commit atomic; `quick_check` is for damage underneath
(storage, a bug), which a weekly check still finds. A header too damaged to read `user_version` is still refused
at once. Tests: `MigrationTest.quickCheckRunsWeeklyAndWhenTheClockWentBack`, and the damaged database is refused
(a week later).

### 7.3 P8: fonts

- **KaTeX** (`MathFonts`): the app shell's publish renderer composes `MathFonts.Load()`, so math fonts loaded at
  every start. Now in two sets, each switched in **only when all its files are there** (`preloadFont` per face):
  the core 11 files (Main ×4, Math ×2, AMS, Size1–4) as before, so nothing reflows when a page with math opens; the
  9 optional ones (sans-serif ×3, typewriter, calligraphic ×2, fraktur ×2, script, ~166 KB) only when a formula
  names one of their commands (any command containing `sf`, `tt`, `cal`, `frak` or `scr`, what latex-parser 1.7.5
  maps to them), when an export or publish needs them (`awaitAll`), or 8 s after math was first composed (idle). The
  optional families were found only through those commands (the renderer's symbol table never uses them). Before,
  the families changed font by font as each file arrived.
- **Font previews**: the theme grid and pickers waited for every preview face (each preset's faces plus every family
  at 400) before showing any card. Each card now waits only for its own faces (`PreviewFacesLoaded`), so the
  first-run "Pick a look" grid loads the presets' faces and the picker's families load when the picker shows them.
  Cards keep their fixed size and draw in the interface font until their faces arrive (the approved loading state).

### 7.4 P6: the app wasm

What the 19.75 MB (before) held: code 14.85 MB (46,287 functions), imported string constants 2.84 MB (54,472 strings,
each import carries its text), globals 1.36 MB, types 0.49 MB. By package (unoptimised code, names kept):
`io.hiki.app.sharing` 6.4 %, `editor` 6.1 %, `databases` 4.1 %, `identity` 3.3 %, Compose foundation text 3.3 %,
`groups`, `canvas`, `shell`, `core.accounts`, `properties` ~2.5 % each, Material 3 translations 1.9 %, the LaTeX
renderer and parser 1.6 + 1.5 %. No single big item; the size is the app's breadth.

Built (safe): the Compose compiler's **trace markers and source information are off** for the app
(`composeCompiler { includeTraceMarkers = false; includeSourceInformation = false }`): 2,735 marker strings
(`Name (File.kt:line)`) with their `traceEventStart` calls, and the source information strings, only served Android
Studio's system tracing (with runtime-tracing, unused) and the Layout Inspector. **19,750 → 18,653 KB raw, 5,450 →
5,235 KB gzip.** Behaviour is unchanged (the UI tests of the touched areas pass).

Not built (reported):
- **Binaryen flags**: the Kotlin plugin already runs `-O3` four times with `--gufa`, `--closed-world`, `--type-ssa`,
  `--type-merging`, `--traps-never-happen` and a final `-Oz`; another `-Oz`/`--converge` pass promises a few percent
  at best, for minutes of build time. Not worth a custom step.
- **109 strings embedding the build machine's absolute source paths** (`ic#37:[ File '<hiki:app>/home/…/PageEditor.kt'
  <- …]`, part of 0.32 MB of long strings), emitted by the compiler for some composable lambdas: a small size cost and a
  leak of build paths; worth a Kotlin issue or a reproducible-build path mapping (`-Xklib-relative-path-base`).
- **Lazily loaded features** (sharing, databases, canvas, export behind a second module): Kotlin/Wasm builds one
  module per app today; splitting needs tooling that isn't there. Revisit when Kotlin/Wasm supports it.
- String constants as imports (2.8 MB) are how Kotlin/Wasm passes strings to JS; class names for reflection
  (`::class.simpleName`) are most of them. Not changeable from the app.

### 7.5 P2: a never-opened workspace's pages while its first feed streams

While a workspace's first feed is received (`SyncClient.receivingFirstFeed`, no cursor yet), `SessionSync` reads the
pages staged so far every 250 ms (`SyncStorage.stagedPagesAfter`, by rowid, only the new ones) and hands them to the
page tree (`StorePageTreeStore.addFirstSyncPreview`), which shows them **read only**: actions look pages up among the
live ones (none yet), creating a page waits, and the sidebar doesn't open a page while the preview shows
(`SidebarController.canOpenPages`). Rows only ever join (a page staged twice stays; a child waits for its parent, so
nothing appears at the top level and then moves), and they are laid out by the tree's normal order, with no extra
animation. When the feed is integrated, the live tree replaces the preview in one step (`endFirstSyncPreview` reloads
first, so no empty frame); in the measurement the sidebar's image didn't change at that moment. If the first sync
fails, the preview stays until a later sync succeeds (the rows are what the server sent; still read only).

**How this squares with A18's "apply it all in one transaction"**: the rule is about the **live tables** (pages,
blocks, the cursor): they still change only in the feed's one integration transaction, after the end line's counts
matched. The preview reads the **staging tables**, which A18 already writes in short transactions while a large feed
streams and which nothing but the integration reads. A crash mid-feed leaves only staging rows, emptied by the next
feed's start (as before); nothing partial is ever live, and nothing the user does can act on a previewed row. What the
user sees changes (rows before the whole feed is in); what is stored doesn't. Tests: `FirstSyncPreviewTest`.

### 7.6 P7 (safe variant): the remembered workspace prepared while `/me` is in flight

At the start, when this browser remembers a signed-in account on its home server (`RememberedStart.of`: the last
opened account, not retired, not signed out, its last opened workspace shown and **not in `removedDatabaseNames`**,
the server in hosted mode), `prepareRememberedWorkspace` opens that database in the slot's worker (SQLite start, pool,
migrations, the integrity check when due) and reads its page tree and first page into memory
(`SqliteHikiStore.preloadTree`, dropped by any write before the session reads them), in parallel with `/health` and
`/me`. The open is quiet (no `?debugTiming` lines naming it) and nothing is composed: the store stays inside
`StartPreparation` until `WebStart.takePrepared` hands it to the first session opening, **only if** that opening is the
same account and database, with a sync target, and the registry as `/me` left it still has that account signed in
as the same user (`RememberedStart.confirmedBy`). Otherwise (another account, signed out, the start failing or
changing course) it is closed unused and the opening goes today's way. A `/me` that times out leaves the registry as
it was, so the start opens the remembered workspace offline exactly as before, on the prepared store. File work during
the start (exists, the sweep's file list) waits for the preparation and goes to the open slot worker; Hiki's worker
commands now answer over a MessagePort of their own, so they never cross the SQLite driver's messages; deleting or
reading another database file closes the prepared one first, and the worker refuses to delete an open database. If the
own-slot sweep would have to open unused databases (rare), the prepared one is closed first.

**Why it keeps security review S1's account order guarantee**: S1 requires that a database is only shown for the
account the server confirms, and that another user's database never opens as theirs. The preparation shows nothing,
logs nothing and exposes nothing until `/me` has answered and the accounts backend has made the same decision it makes
today (which account, which workspace); the prepared store is used only when that decision is the remembered one, and
the owner check on the opened database (`relocateIfForeign`, S1's follow-up) still runs on it before the session
opens. A different account or a signed-out answer discards it. The only effect that precedes `/me` is the open
itself (migrations, the device's integrity record), which today's path would apply to the same database of the same
remembered account the moment it opens it; a never-opened workspace's empty database file may be created early.
Tests: `StartPreparationTest` (the remembered start, the same account, a different account and a signed-out answer
discard it unused and close it once, a timed-out check, a failed preparation) and
`SqliteHikiStoreTest.aPreloadedTreeAnswersOnceAndNotAfterAWrite`.

Measured (warm reload, the remembered account): the store is open when the backend asks for it (`store open after 0
ms` in the `?debugTiming` log), `health-answered` → usable 529 → **351 ms** (Big local: 534 → 340 ms). On a real
network the gain grows with `/me`'s round trip, which it now overlaps.
