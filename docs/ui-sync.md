# Sync status — UI spec

> Status: implemented 2026-11-13 (M3 wiring), **not yet reviewed by the user**. Code: `app/src/commonMain/.../shell/SyncStatusUi.kt` (UI), `.../sync/SessionSync.kt` (state), `.../sync/UnsavedChanges.kt` (texts). Sync itself: [operations.md](operations.md) §6 and "Implementation notes (M3)".

## Indicator

- **Where:** the content area's top bar, directly before Undo and Redo (wide windows: `ContentTopBar`; compact windows: the top app bar, before ⋮, which holds Undo and Redo since 2026-12-23, ui-formatting-bar.md "The phone's top bar"). Same component as Undo/Redo: a stock M3 `IconButton` (48 dp target), a 24 dp Material Symbol (optical size 24, generated like the other icons) and an M3 plain tooltip below it.
- **States** (`SyncIndicator`):

| State | Symbol | Tooltip | When |
|---|---|---|---|
| Synced | `cloud_done` | Synced | Last cycle succeeded and nothing is waiting. |
| Syncing | `sync` | Syncing… | First sync not done yet, or local changes waiting. Shown only if it lasts **1 s**: a push after each edit takes ~250 ms on localhost and would otherwise flash on every action. |
| Offline | `cloud_off` | Offline: changes are kept on this device | The last attempt failed; the client retries by itself (backoff 1–60 s). A retry stays Offline until it reaches the server (`SyncStatus.shownPhase`): no flicker to Syncing every few seconds. Web: the browser's `offline` event, or no answer to the health check (every 20 s while visible, 5 s timeout), shows Offline at once and closes the socket; `online` or an answer reconnects and syncs at once (WebNetworkWatch). |
| Sync stopped | `sync_problem`, `error` colour | Sync stopped | Sync needs the user: signed out, server or app too old, different workspace. The only state in a colour: M3 reserves `error` for errors, and this is the one state that will not fix itself. |
| Not syncing | `cloud_off` | Not syncing: saved on this device only | No server configured (Android without `sync.properties`, the web app served by anything but a Hiki server). |

- No animation (the `sync` symbol does not spin): the bar stays calm; the state is a glance, not a progress indicator.

## Details dialog

A click on the indicator opens an M3 `AlertDialog`. **Decision: a dialog, not a `HikiMenu`-style popup.** HikiMenu is the M3 *menu* (a list of commands); this is information with at most one fixing action. A rich tooltip would be the M3 element for "information about this control", but it is hard to reach on touch and keyboard and cannot hold a list. The dialog matches the other information dialogs (Trash).

- Icon: the state's symbol (24 dp); title: Synced / Syncing / Offline / Sync stopped / Not syncing.
- Body: the problem text first if any (e.g. "Can't reach the server: Connection refused", "You were signed out of the server. Sign in again to keep syncing."), then label/value rows (`bodyMedium`, labels `onSurfaceVariant`, 128 dp label column): **Server** (URL), **Last synced** (just now, 5 min ago, …, or "Not yet"), **Waiting to sync** ("Nothing" / "3 changes"), **Couldn't be saved** (only if > 0). "Not syncing" shows one sentence instead: "This device is not connected to a sync server. Your pages are saved on this device only."
- Buttons (app-wide rule, ui-sidebar.md "Dialog buttons"): **Done** is the `FilledTonalButton` (focused, Enter closes). Text buttons before it, only when they apply: **Show unsaved** (refused changes kept), then one fixing action: **Sign in** (web, signed out; opens `/login`), **Review** (different workspace; reopens the confirmation below), or **Try again** (offline or stopped).

## Different workspace on the server

When the server holds another workspace than this device (it was reset, or the device points at another server), sync stops and an `AlertDialog` opens by itself (operations.md §7):

- Icon `sync_problem`; title **Use the server's workspace?**
- "The server at <url> holds a different workspace than this device. This happens when the server was reset or this device now connects to another server. Until you decide, sync is stopped and nothing changes here."
- "Using the server's workspace replaces the pages on this device with the server's. Changes not synced yet are sent to the server first; any that no longer fit are kept as changes that couldn't be saved."
- **Not now** (text button; Escape and the scrim too) keeps sync stopped; the indicator shows "Sync stopped" and its details offer **Review**. **Use server's workspace** (filled tonal, focused) calls `adoptServerWorkspace()`.
- No error colours: nothing is lost by waiting, and the choice is the user's.

## Changes that couldn't be saved

When the server refuses a local change (e.g. it moved a page into a subpage that another device had moved under it; operations.md §6.4), the change is undone locally, removed from the undo history, and its content kept on the device (`rejected_operations`).

- **Snackbar** (the shared snackbar, [ui-snackbar.md](ui-snackbar.md); bottom of the content area, like the undo snackbar): "1 change couldn't be saved" / "N changes couldn't be saved", action **Show**, dismiss icon, long duration. Several rejections before the user sees the snackbar are combined into one.
- **Show** opens an `AlertDialog`: icon `sync_problem`, title "1 change couldn't be saved", the sentence "The server refused these changes, so they are not in your pages. Their content is kept on this device.", then a list (max 320 dp, scrolls): per refused operation one line per change (`bodyLarge`: "New page “Notes”", "“Design” renamed to “Design v2”", "“X” moved", "New text on “Page”: “…”") and a supporting line (`bodyMedium`, `onSurfaceVariant`): "Couldn't be saved because it would have put a page inside its own subpage · just now". **Done** (filled tonal).
- The details dialog's **Show unsaved** lists every kept refused change, newest first.
- Not yet: restoring a refused change's content (e.g. "Add as new page"). Text content arrives with the editor (M5); the list is the way to see it until then.

### A subproperty refused because its parent is no longer a Group (VISION.md §3, 2026-11-15)

When the server refuses "subproperty added under a property that another device changed away from Group", a **dialog** shows instead of the snackbar (other rejections keep the snackbar):
- `Couldn’t add “num” to “ka”`, "“ka” was changed to Text on another device." Actions: **Discard** (text button) and **Make “ka” a Group again** (`FilledTonalButton`).
- **Make “ka” a Group again**: when pages got values for “ka” meanwhile, it continues into `Make “ka” a Group again?`: "“num” is added to it.", "2 pages got a value for “ka” meanwhile. A group holds subproperties, not a value: what should happen to them?" and the same three choices and dry run as converting to Group in the type editor (ui-types.md), explicit empties included (*Empty*); Cancel, **Make it a Group** (tonal). Without such values it applies at once. The refused subproperty's own name, a taken or a blank name shows the inline error under the name field ("“num” is being added too. Choose another name.") and disables **Make it a Group**.
- Several such rejections show one after another (`SessionSync.subpropertyConflicts`).

Code: `sync/SubpropertyConflicts.kt` (dialog, its state and actions), `SessionSync` (routes classified rejections), `shell/AppShell.kt`. Test: `SubpropertyConflictUiTest`; screenshots `subproperty-conflict-dialog-*`, `subproperty-conflict-values-*`, `subproperty-conflict-name-error-*` in `app/build/types-screenshots/`.

**Wired (backend merged).** `SessionSync.conflictBackend` is `StoreSubpropertyConflicts` (null when local only): `classifyRejection(operation, reason, detail, registry)` recognises the conflict; **Discard** is `syncStorage.discardRejected(operationId)`; **Make it a Group again** submits `planRegroup(view, cause, toGroup)` through the workspace's undo history, then discards the rejection; its dry run is `planRetype(view, parentId, Group).toGroup`. The refused push comes before the cycle's pull, so the rejection is classified again once the cycle ended (only then has the device seen the other device's retype). `SubpropertyConflictUiTest` and the screenshots run a real rejection (`RejectedSubpropertyScenario`: two devices on the embedded server, a held-back push).

**Proposed — for user review:**
- If “ka” is a Group again by now (another device converted it back): "“ka” was changed on another device and is a Group again.", with **Discard** and **Add “num” again** (re-submits the subproperty, no values step).
- The moved values' proposed subproperty name avoids the refused subproperty's name; choosing that name anyway does nothing.
- Dismissing the dialog (outside click, Esc) leaves the refused change among the unsaved changes (details → Show unsaved); Discard drops it.
- "Make it a Group" as the second dialog's confirm label; its first line "“num” is added to it." restates what the action does.

## Where sync runs (per platform)

- **Desktop:** the app starts its embedded server (`EmbeddedHikiServer`, in-process, 127.0.0.1, default port **18741**, a free port if taken) on the same data directory and syncs with it by bearer token. Window close: stop sync, flush and close the database (≤ 2 s), stop the server.
- **Web:** syncs only when served by a Hiki server (checked with `GET /api/v1/health` on the page's origin); credentials are the browser's session cookie from the plain-HTML `/login`. Elsewhere (dev server on 18731, static hosting) it is "Not syncing".
- **Android:** no in-process server; syncs only with a server configured in `sync.properties`.

### `sync.properties` (until there is a settings UI)

Desktop: in the data directory next to `client.db` (`~/.local/share/hiki/sync.properties`); Android: `Android/data/io.hiki/files/sync.properties` (`adb push`). Created on first start as a commented template. Keys: `serverUrl` + `token` (a remote server; desktop then starts no embedded server), `embeddedServerPort`, `webDirectory` (desktop only: the web bundle the embedded server serves at `/`; `./gradlew :app:run` sets it to this checkout's `app/build/dist/wasmJs/productionExecutable`). Read at start.

## Open

- A real settings screen (server URL, token, sign out) replaces `sync.properties`.
- Restoring the content of refused changes.
- Android over plain `http://` needs a network security config (cleartext is blocked by default).
