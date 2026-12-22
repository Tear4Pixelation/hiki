# Real-browser RTC test (several people in one browser)

The JVM fuzz and simulations don't exercise the web build's text input. The 2026-11-24 browser test found a bug they
couldn't (every web keystroke replaced the whole block, see docs/rtc.md §4.3). Repeat this before releasing changes to
the editor, sync or socket code.

1. Build `:server:releaseArchiveLinuxX64` and unpack it in a scratch directory.
2. Run it hosted on a fresh data directory: `hiki-server --url http://localhost:18790 --port 18790 --data <dir>`.
   Open the printed setup link, create the admin and the owner account ("Anna"), and turn on open sign-up.
3. `python3 origin_proxy.py http://localhost:18790 18791` (needs `aiohttp`). Every hostname on the proxy port is a
   separate person and device: `http://127.0.0.1:18791` (Ben), `http://cleo.localhost:18791` (Cleo), … Cookies are
   per hostname, browser storage per origin.
4. Sign the others up there, share a page with them (Can edit), and open it in one tab each.
5. Scenarios: live typing, same-block typing from three people, Enter-split while another types, undo after another
   person typed, server stopped and restarted while everyone types, a page reload with unsent edits, the live-editing
   kill switch in /admin → About this server, remote carets. After each one check the server's log:
   `sqlite3 <dir>/workspaces/<id>.db "select operation_json from operations order by server_sequence desc limit 5"`.
   A typed character must produce a small `block.textDelta`, never a delete of the whole block.

Pitfalls:
- The Claude app's browser pane must be **visible**: while it is hidden, pages stop compositing and take no input.
- After a rebuild, unregister the service worker and clear its caches in every test tab (the PWA cache keeps serving
  the old wasm; check `performance.getEntriesByType('resource')` for the expected `.wasm` names).
- Background tabs throttle timers: an edit can reach the server late (seconds) without being lost.
- Test accounts are local only; keep their passwords in a scratch file, never in the repository.

Service worker (no server needed): `python3 tools/rtc-browser-test/service_worker_test.py app/src/wasmJsMain/resources/service-worker.js [<previous release's worker>]`
checks that a tab waiting to reload onto a new build keeps its own build's files, lazy files are cached on first use and
old caches go once their tabs are gone (headless Chromium via playwright, port 18810). Run it after changing
`service-worker.js` or `service-worker-manifest.js`.

Update install (no server needed): `python3 tools/rtc-browser-test/service_worker_update_test.py app/src/wasmJsMain/resources/service-worker.js`
checks that a new build copies unchanged files and downloads only changed ones, with progress, and that a file of
another build (a server directory caught half-rewritten, docs/update-flow.md §4.6) fails the install instead of being
cached (port 18811, or `HIKI_SW_TEST_PORT`).

Update flow end to end (docs/update-flow.md): `update_flow_e2e.py` against a hosted `:server:runJvm` whose `HIKI_WEB_DIR` is a
copy of the production bundle; its docstring lists the steps (setup, first-visit, open-tab, new-start, hidden, too-old).
