# Hiki

Production code of Hiki. Plan: [`../IMPLEMENTATION.md`](../IMPLEMENTATION.md), background: [`../VISION.md`](../VISION.md).
The prototype in `../Protiki/` is reference only.

## Modules

| Module | Kind | Contents |
|---|---|---|
| `core` | KMP (jvm, wasmJs, android) | Pure logic: model and ids, inline Markdown parser, display projection, block editing, inline formatting, fractional indexing. |
| `storage` | KMP (jvm, wasmJs, android) | SQLite store (androidx.sqlite): bundled SQLite on desktop/Android, SQLite-Wasm in a Web Worker on OPFS for web (`storage/web-worker/`). Operation writer, outbox, rebase, and the sync client (`SyncClient`, `HttpSyncTransport` on Ktor's client). |
| `server` | KMP (linuxX64, mingwX64, jvm; Ktor CIO, SQLDelight drivers) | Sync server ([`docs/operations.md`](docs/operations.md) §6–8): push/pull/snapshot/WebSocket, auth token, login page. Native binaries for self-hosting; the JVM build runs in-process in the desktop app (`EmbeddedHikiServer`). |
| `app` | Compose Multiplatform (jvm, wasmJs, android) | UI: app shell and sidebar (page tree, [`docs/ui-sidebar.md`](docs/ui-sidebar.md)) on the local store, synced with a server ([`docs/ui-sync.md`](docs/ui-sync.md)); the desktop runs the server in-process. Content area is a placeholder until the editor (M5). Material Symbols icons in `icons/`, bundled fonts in `HikiFonts`. |
| `androidApp` | Android application | Android entry point (separate module because of AGP 9). |

## Requirements

- JDK 21 (Gradle toolchain). Gradle comes with the wrapper (`./gradlew`).
- Android SDK with platform `android-37.1`. Set `sdk.dir` in `local.properties` (not committed) or `ANDROID_HOME`.
- Node.js and Yarn are downloaded by Gradle for the web build.

## Build and run

Desktop (JVM). Starts the built-in sync server on <http://127.0.0.1:18741> (same data directory, `hiki-server.db` next to
`client.db`) and syncs with it; `sync.properties` in the data directory can name a remote server instead
([`docs/ui-sync.md`](docs/ui-sync.md)). Do not run `:server:runJvm` on the same data directory at the same time.

```bash
./gradlew :app:run
```

Installed desktop app (Linux): `app/scripts/install-desktop.sh` builds `:app:createDistributable` and installs it to
`~/.local/opt/hiki-desktop` with a launcher entry.

Native Wayland. The app runs as a Wayland client (no XWayland; tiling compositors such as niri resize it at once, and
input follows the compositor's real outputs) when all of these hold, checked at the start of `main()` before AWT loads:
`WAYLAND_DISPLAY` is set, `HIKI_X11` is not, and the Java runtime is a JetBrains Runtime with the Wayland toolkit
(`lib/libawt_wlawt.so`). It then sets `awt.toolkit.name=WLToolkit` and `compose.swing.render.on.graphics=true` and shows
the UI in a `JFrame` + `ComposePanel` (Compose's `Window` can't render on that toolkit yet). Otherwise it is the usual
X11 window. `HIKI_X11=1` forces X11. On Wayland every frame passes through Swing graphics, which is only smooth on the
JBR's Vulkan pipeline (`sun.java2d.vulkan=true`, set unless `HIKI_VULKAN=0`). If Vulkan doesn't come up (the screen's
graphics configuration isn't a `VKGraphicsConfig`), the app restarts itself on X11 before opening any data;
`HIKI_WAYLAND=1` stays on Wayland with software blitting instead.
`createDistributable` bundles such a runtime when it finds one:
`-Phiki.jbrHome=<dir>` or `HIKI_JBR_HOME`, else the newest `jbr` of a JetBrains Toolbox IDE
(`~/.local/share/JetBrains/Toolbox/apps/*/jbr`). Nothing is downloaded; those runtimes have no jlink/jpackage, so the
build packages with the JDK and then swaps the JBR in as `lib/runtime`. Without one the app keeps the JDK runtime (X11
only). `:app:run` uses the Gradle toolchain JDK, so it is always X11.

Web, development server on <http://localhost:18731> (port 8080 is taken on the dev machine):

```bash
./gradlew :app:wasmJsBrowserDevelopmentRun
```

Web, production build (Binaryen-optimised; output in `app/build/dist/wasmJs/productionExecutable/`):

```bash
./gradlew :app:wasmJsBrowserDistribution
```

The production build bundles from its own directory (`build/wasm/packages/hiki-production/`), so a dev server running at the same time cannot leak the development `.wasm` into it, and `wasmJsVerifyDistribution` fails the build if the shipped module is not Binaryen's output. Serve the folder with any static file server; OPFS storage and the clipboard need https or localhost.

Android (debug APK in `androidApp/build/outputs/apk/debug/`):

```bash
./gradlew :androidApp:assembleDebug
./gradlew :androidApp:installDebug   # with a device or emulator connected
```

Server (listens on 127.0.0.1:18740). Data and the access token (`server-token`, mode 0600, created on first start)
live in `$XDG_DATA_HOME/hiki` (fallback `~/.local/share/hiki`) on Linux and `%APPDATA%\Hiki` on Windows.
Environment: `HIKI_PORT`, `HIKI_HOST`, `HIKI_DATA_DIR` (absolute), `HIKI_PUBLIC_ORIGIN` (hosted mode, e.g. `https://hiki.example.com`),
`HIKI_WEB_DIR` (absolute: the web app bundle to serve at `/`), `HIKI_TRUSTED_PROXIES` (comma-separated peers whose
`X-Forwarded-For` counts), `HIKI_ALLOW_INSECURE=1` (hosted over `http://` on a public host).

**Hosted mode** (`HIKI_PUBLIC_ORIGIN` set; docs/accounts.md A12, A36, "Built in M8.4a") uses accounts instead of the token:
the first start prints a one-time setup link (`https://<host>/setup/…`) that creates the first admin; the existing
workspace becomes theirs and `server-token` is retired. `http://` origins are accepted only for private hosts. Admin
commands on the data directory, also while the server runs:
`hiki-server admin setup-link | create-admin <username> [name] | reset-link <username> | reset-2fa <username>`.

```bash
./gradlew :server:runJvm                                     # JVM
./gradlew :server:linkReleaseExecutableLinuxX64              # native: server/build/bin/linuxX64/releaseExecutable/hiki-server.kexe
./gradlew :server:linkReleaseExecutableMingwX64              # Windows .exe (cross-compiled)
curl http://localhost:18740/api/v1/health
curl -H "Authorization: Bearer $(cat ~/.local/share/hiki/server-token)" http://localhost:18740/api/v1/operations
```

Browsers sign in at <http://localhost:18740/login> with the token. In-process (desktop): `EmbeddedHikiServer.start()`
returns the base URL and the token for `HttpSyncTransport`.

### Web app served by the server (sync in the browser)

The web app syncs only when the Hiki server serves it (same origin, so the browser sends the session cookie from
`/login`); from the dev server or any other static server it works local only. Build the bundle, point the server at it,
then open the server's address, sign in with the token, and the app opens at `/`:

```bash
./gradlew :app:wasmJsBrowserDistribution
HIKI_WEB_DIR=$PWD/app/build/dist/wasmJs/productionExecutable ./gradlew :server:runJvm   # http://127.0.0.1:18740/
```

Use `127.0.0.1` or `localhost` consistently: they are different origins (separate browser databases and sign-ins).

### Two-device sync (desktop + browser)

1. `./gradlew :app:wasmJsBrowserDistribution` (once, and after web changes).
2. `./gradlew :app:run`: the desktop app's built-in server serves that bundle (the log line says so).
3. Open <http://127.0.0.1:18741/> in a browser, sign in with the token from `~/.local/share/hiki/server-token`.
4. Edit pages on either side; the other follows within about a second. The sync indicator next to Undo/Redo shows
   the state; click it for details.

The built-in server's browser sessions live in memory: after restarting the desktop app the browser shows "Sync
stopped" and **Sign in** in the indicator's details.

## Test

```bash
./gradlew :core:jvmTest :core:wasmJsTest   # core on JVM and on Wasm (Node.js)
./gradlew :storage:jvmTest                 # SQLite store and transactions on JVM
./gradlew :server:jvmTest :server:linuxX64Test   # routes, security, sync end to end, convergence simulation (200 seeds)
./gradlew :server:convergenceSimulation    # 5,000 seeds (-Phiki.simulation.seeds=N, -Phiki.simulation.firstSeed=S)
server/scripts/native-smoke-test.sh        # built Linux binary end to end (needs Node.js); see the script for wine
server/scripts/measure.sh native 18790 server/build/bin/linuxX64/releaseExecutable/hiki-server.kexe   # RSS under load
./gradlew :app:jvmTest                     # sidebar logic, store-backed tree, sync wiring against the embedded server
```

## Notes

- After changing npm dependencies (e.g. `storage/web-worker/package.json`), run `./gradlew kotlinWasmUpgradeYarnLock` and commit `kotlin-js-store/`; the web build fails otherwise.
- `--continuous` does not re-copy `index.html`; restart the dev server after changing it.
- Toolchain versions live in `gradle/libs.versions.toml`, each with the reason for the choice. Update deliberately.

## License

Hiki is free software under the **GNU Affero General Public License, version 3 or (at your option) any later
version** (`AGPL-3.0-or-later`); the full text is in [LICENSE](LICENSE). An additional permission
([LICENSE-APP-STORE-EXCEPTION.md](LICENSE-APP-STORE-EXCEPTION.md)) allows distributing the apps through app stores
such as Apple's App Store; the source always stays available under the AGPL. If you run a modified Hiki for others over a
network, you must offer them its source code (AGPL §13).

Hiki is fully open source. There is no closed, "enterprise" or paid-only edition, and there won't be one.
Contributions stay under the same licence, with no contributor agreement: see [CONTRIBUTING.md](CONTRIBUTING.md). Third-party components and their licences
are listed in [deploy/THIRD-PARTY-NOTICES.txt](deploy/THIRD-PARTY-NOTICES.txt).
