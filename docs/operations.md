# Hiki: operations, undo, local storage and sync

> Status: design for M2 (operations + local storage) and M3 (server + sync), 2026-11-13. Draft for review. It supersedes PROTOTYPE.md §4.4 where they differ.

## Changes vs. PROTOTYPE.md

- **Changes inside one operation.** An operation carries an ordered list of changes, applied all-or-nothing, instead of a single payload. Split = "edit text + create block", merge = "edit text + delete block", each with one server sequence.
- **Deleting a page marks only that page.** Subpages and blocks are hidden because an ancestor is in the trash. Restoring the page brings the whole subtree back. (The prototype marked every page in the subtree.)
- **The conflict check also looks at who wrote last.** A conflict copy is made only if the block's text version is newer than the edit's base version *and* the last writer was a different device. Otherwise a device's own quick successive edits would create conflict copies of themselves.
- **Second browser tab: a lock, not a SharedWorker.** OPFS sync access handles only work in dedicated workers, so a SharedWorker can't own the database. Uses the Web Locks API plus a "Use here" takeover.

## 0. Principles

- **Every change is an operation.** The editor, sidebar, undo, the server's conflict copies and later imports all produce operations; nothing writes rows directly.
- **One pure `apply`** in `core` runs unchanged on clients and server.
- **Nothing is ever silently lost.** The server orders operations and the clients decide what to send. The loser of a conflict becomes a conflict copy; a rejected operation is kept and shown to the user.
- **Room to grow.** The format must stay open to M6 (properties & types) and to real-time collaboration with a text CRDT per block.

## 1. Operations

### 1.1 Envelope

An **operation** is an envelope around an ordered list of **changes**, applied **atomically**: all or none, with one `serverSequence`.

```kotlin
@Serializable
data class Operation(
    val formatVersion: Int = 1,          // envelope format, see 1.4
    val operationId: OperationId,        // UUIDv7, globally unique, idempotency key
    val deviceId: DeviceId,              // stable random id per install
    val deviceSequence: Long,            // strictly increasing per device, no gaps
    val createdAt: Instant,              // informational only, never used for ordering
    val changes: List<Change>,           // 1..maxChangesPerOperation
)

@Serializable
data class ConfirmedOperation(
    val serverSequence: Long,            // global, gap-free, assigned by the server
    val receivedAt: Instant,             // server clock; used for "deleted at" in the trash
    val authorId: String? = null,        // set by the server from auth (multi-user later), never by the client
    val operation: Operation,
)
```

**Decision:** a list of changes, so that split and merge are atomic and can be rejected or undone as one unit.
- *Alternative:* one change per operation plus a `groupId`.
- Rejected, because a partial rejection could leave half a split behind.

### 1.2 Change kinds (M2–M3)

Serialized `kind` names are stable and must never be renamed.

| `kind` | Fields | Notes |
|---|---|---|
| `page.create` | `pageId, parentId?, position, title` | |
| `page.rename` | `pageId, title` | Last write wins by server order; no conflict copy for titles . Since OPS 24 it applies as a diff of the author's `~diff` replica into the title's text CRDT (rtc-r5.md §6): the title ends as written, concurrent title typing keeps merging |
| `page.titleDelta` | `pageId, delta` | Character-level title edit (rtc-r5.md §6, OPS 24), exactly as `block.textDelta` on `Page.titleState`/`titleVersion`: concurrent deltas merge; inserted ids must use the author's device; title rules (1,000 characters, no lone surrogates added); footprint as `page.rename`; relayed live to OPS-24 sockets with the page open; the page editor's title writes it |
| `page.move` | `pageId, parentId?, position` | Cycle check |
| `page.delete` | `pageId` | Sends the page and its subtree to the trash (6.6) |
| `page.restore` | `pageId, parentId?, position?` | A new parent is needed only if an ancestor is still in the trash |
| `block.create` | `blockId, pageId, position, text` | |
| `block.editText` | `blockId, text, baseTextVersion` | Full-text replace (3) |
| `block.textDelta` | `blockId, delta` | Character-level text edit through the block's text CRDT (rtc.md §2.3, OPS 21): concurrent deltas merge, no conflict copy; inserted ids must use the author's device; text typed into a deleted block gets a server conflict copy (rtc.md §2.5). Since OPS 17 `block.editText` (and every other text write) applies as a deterministic diff delta of the author's `~diff` replica |
| `block.split` | `blockId, newBlockId, position, after?, seed?` | Enter as a move (rtc-r5.md §5, OPS 25): every item of the block's text CRDT after the character `after` (null: all) moves **with its id** into `newBlockId` (new, or an existing block that takes the ids back: the undo of a merge); the items stay in the source as tombstones; seed and `~diff` ids are qualified with their source block. The server routes a split whose `after` moved to the block holding it (the new block right after that block) and translates one made on an older epoch (`seed`). Comment threads whose start moved go along. Inverse: `block.merge` back. Relayed live to OPS-25 sockets only |
| `block.merge` | `blockId, into` | Backspace/Delete across blocks as a move (OPS 25): every item moves with its id to the end of `into` (or back into its tombstones there), the block goes to the trash; a block without live text only goes to the trash (so a second merge of the same block adds nothing). Block threads become text threads on the merged-in text. A merge into a block deleted meanwhile keeps a conflict copy of the text. Inverse: `block.split` into the restored block. Relayed live to OPS-25 sockets only |
| `block.reseed` | `blockId, atTextVersion` | **Server only** (OPS 23, rtc-r5.md §3.1): the epoch reset. A block at `atTextVersion` with a text state keeps its text, drops the state (`textState = null`), moves to version `atTextVersion + 1` and records it as `reseededAt`; everyone derives the same fresh seed. Anything else is a no-op. Refused from every device (footprint system only); not undoable, not relayed |
| `block.move` | `blockId, pageId, position` | Also between pages |
| `block.delete` | `blockId, seen?` | Soft delete. `seen` (OPS 21, optional; absent reads as before): the character ids the block's text state held at the deleter, `[{replica, ranges: [start, length, …]}]` (clock ranges, visible and deleted; every device's writer adds it from its local optimistic state); the server then appends a conflict copy of the visible characters outside it, i.e. text someone else typed that the deleter hadn't received (rtc.md §2.5). At most 256 replicas and 4,096 ranges (a device with more sends `[]`: "saw nothing", a spare copy); footprint and inverse unchanged |
| `block.restore` | `blockId` | |
| `page.purge` | `pageId` | Deletes a page in the trash forever with its subtree ("Delete forever", "Empty trash"; accounts.md "Trash purging"). Not undoable |

**Editor commands are compound operations built from primitives**, not separate kinds:
- **Split:** `[block.editText(head), block.create(tail)]`
- **Merge:** `[block.editText(joined), block.delete(second)]`
- **Paste:** `[block.editText(current), block.create × N]`
- **`/page`:** `[page.create(child), block.editText(current with link)]`

So the server never needs to understand an editor-level command, and undo comes for free.

### 1.3 Model additions

- `Page`: `deleted: Boolean`, `deletedAt: Instant?`.
- `Block`:
  - `textVersion: Long`: the `serverSequence` of the last accepted text edit.
  - `textDeviceId: DeviceId?`: the device that wrote it. Needed by the conflict rule in 6.5.

### 1.4 Serialization and versioning

- kotlinx.serialization JSON. `Change` is a `sealed interface`, every subclass has an explicit `@SerialName`, and the class discriminator is `"kind"`.
- **Adding kinds** (M6, e.g. `type.define`, `page.setProperty`, `page.implementType`):
  - Add a new sealed subclass plus one `apply` branch, one inverse branch and one validation branch.
  - Existing kinds never change meaning.
  - New fields on existing kinds are allowed only if they have defaults *and* old clients can safely ignore them. Anything that changes meaning is a new kind.
- **`CoreProtocol.OPS_VERSION`:** an integer bumped whenever kinds are added.
  - The client sends it in the `Hiki-Ops-Version` header.
  - The server rejects pushes containing kinds it doesn't know (`UnsupportedKind`).
  - Pull responses include `serverOpsVersion`.
- **Unknown kinds when decoding:** a polymorphic default deserializer maps them to `Change.Unknown(kind, rawJson)`, preserving the raw data.
  - A **client** that pulls an operation containing `Change.Unknown` **stops applying at that sequence**. It never skips it, which would make it diverge.
  - It shows "Update Hiki to keep syncing" and keeps working offline, with the outbox still queuing.
- **Decoding strictness:**
  - The server decodes strictly (`ignoreUnknownKeys = false`).
  - Clients decode leniently (`true`).
- `formatVersion` is reserved for envelope changes. It is 1 for now.

## 2. The pure apply contract

`apply` must not load 200k blocks into memory. So it reads through an interface and returns row writes rather than a new state.

```kotlin
interface StateView {                      // in-memory (tests) and SQLite (client + server)
    fun page(pageId: PageId): Page?        // including deleted ones
    fun block(blockId: BlockId): Block?
    fun parentChain(pageId: PageId): List<PageId>   // bounded by maxTreeDepth
    fun nextSiblingPosition(blockId: BlockId): FractionalIndex?
}

data class ApplyContext(val serverSequence: Long?, val receivedAt: Instant?)   // null = local optimistic apply

sealed interface ApplyResult {
    data class Applied(val rowWrites: List<RowWrite>) : ApplyResult      // each RowWrite has before + after images
    data class Rejected(val reason: RejectionReason, val detail: String) : ApplyResult
}

fun applyOperation(view: StateView, operation: Operation, context: ApplyContext): ApplyResult
```

- **Changes apply in sequence against an overlay view**, so the second change sees the first. If any change fails, the whole operation is `Rejected` and nothing is written.
- **`RowWrite(entityKind, entityId, before: Row?, after: Row)`** gives the caller the before-images for free. Rebase (6.4) relies on this.
- **Text versions:**
  - With `serverSequence` set, a text edit sets `textVersion = serverSequence` and `textDeviceId = operation.deviceId`.
  - A local optimistic apply leaves both unchanged, so new local edits always carry the last *confirmed* version as their base.

**Validation** (identical on client and server):
- **Well-formed:**
  - Ids are valid UUIDs, and `position` passes `FractionalIndex.validateOrderKey`.
  - Positions are at most 1,024 chars. Clients re-space keys longer than 128 chars by emitting moves.
  - Titles are at most 1,000 chars and text at most 100,000 chars. Neither may contain control characters other than `\n` and `\t`.
- **Existence:**
  - Referenced pages and blocks must exist.
  - A `*.create` with an id that already exists is rejected with `AlreadyExists`.
- **Tree:**
  - For `page.move` and for `page.restore` with a new parent, the new parent must not be the page itself or one of its descendants. This is checked by walking `parentChain(newParent)`.
  - Maximum depth is 256.
- **Trash never causes a rejection.** Edits, creating blocks, moving into a trashed parent and creating a subpage under a trashed page are all accepted, and the result simply sits in the trash.
  - Rejecting them would cascade: a rejected `page.create` would also reject every block created on it offline.
  - Only real impossibilities are rejected: malformed input, unknown ids, cycles and limits.
- **Limits:** at most 500 changes per operation. Larger pastes are split into several operations that share one undo group.

**Idempotency** is handled by the envelope:
- The server looks up `operationId` in its log first. If it's there, it answers `Duplicate(serverSequence)` and applies nothing.
- The client applies pulled operations only if `serverSequence > lastAppliedSequence`. It recognises its own operations by `operationId` (6.4).

## 3. Text edits

**Decision:** replace the full text per block, with `baseTextVersion` (as in PROTOTYPE.md §4.4).
- **Why:** blocks are small, so this costs little, is trivially idempotent, and the inverse is just the old text.
- **Conflicts** are handled per block: last write wins by server order, plus a conflict copy (6.5).
- **Debounce.** An edit is emitted:
  - after 500 ms idle;
  - when the caret leaves the block;
  - before any structural command (the pending text becomes the head of the split or merge);
  - before undo or redo;
  - on flush (§5.3).

  There is at most one pending edit per block, and it carries the latest text.
- **Undo granularity** is independent of the debounce. A typing group can span several `block.editText` operations (§4).
- **Real-time collaboration** (superseded by docs/rtc.md; R2 built 2026-11-24: `block.textDelta` and `Block.textState`
  instead of the `textModel` / `block.convertText` / `block.crdtUpdate` sketched here). The original note:
  - Add a per-block `textModel` (`plain` today, or `crdt`) and the new kinds `block.convertText(blockId, model)` and `block.crdtUpdate(blockId, updateBytesBase64)`.
  - `block.editText` stays valid for plain blocks. The server stays the orderer and relay; the CRDT merges inside the block.
  - Nothing in the envelope or in block identity changes.
- *Alternative:* diff or splice operations with character offsets.
  - Rejected: concurrent splices need operational transformation, which amounts to building a bad CRDT.
  - When that need arrives, use a real CRDT instead.

## 4. Undo and redo with inverse operations

Inverses are computed from the pre-state at local apply time: `invert(change, viewBefore): List<UndoChange>`, where `UndoChange(change, precondition)`.

| Change | Inverse | Precondition at undo time |
|---|---|---|
| `page.create` / `block.create` | `*.delete` | none (soft delete, so it can always be restored) |
| `*.delete` | `*.restore` | entity is still deleted |
| `*.restore` | `*.delete` | entity is not deleted |
| `page.rename` | `page.rename(oldTitle)` | title still equals ours |
| `page.titleDelta` | selective, as `block.textDelta` (rtc-r5.md §6) | none |
| `block.split` | `block.merge(new into source)`: the moved items take back their places (revive in place); others' typing in the moved text moves along (rtc-r5.md §5.5) | none |
| `block.merge` | `block.split(target after the character before the merged-in text, into the merged block)`, which restores it (and a delete again when it was merged from the trash) | none |
| `page.move` / `block.move` | move back to the old parent or page and position | parent and position still equal ours |
| `block.editText` | `block.editText(oldText, base = current textVersion)` | text still equals ours |
| `block.textDelta` | selective: delete the characters it inserted, type again what it deleted (a template resolved with fresh ids at undo time, rtc.md §4.4) | the block is still on the epoch the change was made in (`TextEpochIs`): other people's edits in between are kept, so no "Undo anyway?" for text; after an epoch reset (rtc-r5.md §3.5) the ids are gone: "Undo anyway" writes the block's text from before the change back (full text) |

- **Preconditions detect remote operations that arrived between an edit and its undo** (decided by the user 2026-11-13, JetBrains-style).
  - If every precondition in the group holds, the undo runs directly.
  - If any precondition fails, the UndoManager does **not** apply anything. It returns an `UndoConflict` listing the affected entities (page/block, what changed: text, title, position, deleted state). The UI then shows a **dialog**: "Changed on another device since your edit. Undo anyway?" with **Undo anyway** and **Cancel**.
  - **Undo anyway** applies the whole inverse group, ignoring the preconditions. Text edits use the current `textVersion` as base, so this is a normal last-write-wins edit (no conflict copy). The overwritten values are captured as a new undo group, so the forced undo can itself be undone.
  - **Cancel** keeps the group on the undo stack unchanged.
  - Your own changes therefore always stay undoable, even after a sync came in.
  - Open: whether changes made *on other devices* should also be undoable from this device (a shared/global undo history). Not in M2; see VISION.md.
  - A CRDT undo manager replaces this later for CRDT blocks.
- **Running an undo:**
  1. Flush the pending text edit.
  2. Evaluate the preconditions.
  3. Emit **one normal operation** with the surviving inverse changes. It goes through the outbox like any other.
  4. Push its inverses onto the redo stack. (The undo operation itself is not pushed onto the undo stack.)
- **Grouping** carries over the existing `UndoHistory` rules:
  - Typing in the same block with less than 1 s between keystrokes is one group; moving the caret elsewhere breaks it.
  - Split, merge, paste (including chunked pastes), `/page`, drag-moves and sidebar actions are each their own group.
  - A group stores its inverse changes in reverse order, the source `operationId`s, and the caret before and after.
- **Scopes:**
  - Each page has its own stack: block changes plus a rename from the page header.
  - The workspace has its own stack for the sidebar tree.
  - Focus picks which stack is used.
  - Each stack holds at most 500 groups, kept in memory only and not persisted across reloads.
- **Redo invalidation:** any new local change in a scope clears that scope's redo stack. Remote operations don't clear it; preconditions protect redo too.
- **Rejection:** the rejected operation's inverses are removed from every group, and groups left empty are dropped.

## 5. Local storage (client)

### 5.1 Schema (migration 2 on top of the prototype)

| Table | Columns / purpose |
|---|---|
| `pages` | `id PK, parent_id, position, title, deleted, deleted_at, description_of, title_version, title_state` (the last two: live titles, client migration 19, rtc-r5.md §6); index `(parent_id, position, id)`. Holds the **optimistic** state (confirmed + pending). |
| `blocks` | `id PK, page_id, position, text, text_version, text_device_id, deleted`; index `(page_id, deleted, position, id)`. Optimistic state. |
| `outbox` | `device_sequence PK, operation_id UNIQUE, operation_json, created_at, push_attempts, last_error`. Pending operations in order. |
| `pending_before_images` | `device_sequence, ordinal, entity_kind, entity_id, before_json (NULL = row did not exist)`; PK `(device_sequence, ordinal)`. Lets pending operations be unwound exactly. |
| `operation_log` | `server_sequence PK, operation_id UNIQUE, operation_json`. Confirmed history; prunable, never needed for correctness. |
| `rejected_operations` | `operation_id PK, operation_json, reason, rejected_at`. Kept so the user can recover the content. |
| `sync_state` | `last_applied_sequence`, `server_workspace_id` (detects a server reset or a different server), `snapshot_sequence`. |
| `device` | `device_id`, `next_device_sequence`. |

**Migrations:**
- Forward-only, one transaction per version, tracked with `PRAGMA user_version`. A database newer than the app is refused.
- `PRAGMA quick_check` runs at startup.
- Every migration gets a test that upgrades a fixture database.

### 5.2 Write path (one transaction)

`LocalOperationWriter.submit(changes)` runs on one serialized writer coroutine:
1. `BEGIN IMMEDIATE`.
2. Allocate `deviceSequence`.
3. Run `applyOperation` against the SQLite view with `serverSequence = null`.
4. Write the rows, insert the `outbox` row, and insert the `pending_before_images` rows.
5. `COMMIT`.
6. Notify the UI and wake the sync loop.

The editor updates its in-memory state immediately; the store write follows asynchronously. A rejection at this point is a bug, because the UI runs the same validation first. If it happens, log it and reload the page state.

### 5.3 Flush

`flushPendingEdits()` emits all debounced text edits and waits until the writer queue is empty. It is called:
- **Web:** on `visibilitychange → hidden` (the reliable signal) and on `pagehide`. A `beforeunload` prompt is shown while work is unflushed or in flight.
- **Desktop:** in the window-close handler, which awaits the flush (2 s timeout) before exiting and stopping the in-process server.
- **Android:** in `onPause`/`onStop`.

### 5.4 Several browser tabs (tab slots)

**Built 2026-11-27 (branch `web-multi-tab`; user decision: the web app runs in several tabs now that RTC merges
concurrent edits live).** Before, one tab owned the database and every other tab showed "Hiki is open in another tab".

An OPFS SAH pool holds access handles to **every file in its directory**, so two tabs can never share one pool, even
for different files. Each tab therefore takes a **slot** with its own pool (`TabSlots`, `TabLock` in
`storage/…/TabLock.kt`):

| Slot | Web Lock | SAH pool (OPFS directory) |
|---|---|---|
| 1 | `hiki-db` (unchanged) | `hiki-sahpool` (unchanged: nothing migrates, the single-tab data stays where it is) |
| 2–4 | `hiki-db-slot-<k>` | `hiki-sahpool-slot<k>` |

1. On startup the tab takes the **first free slot**: `navigator.locks.request(<slot lock>, { ifAvailable: true })` for
   k = 1..4. The worker selects that slot's pool (`hikiUsePool`, sent before anything installs a pool), and every
   database the tab opens, lists or deletes is in it.
2. **Each slot is another device.** The file names inside a pool are the same as in slot 1
   (`client-<serverKey>-<workspaceId>.db`, `hiki-client.db`); the slot suffix is on the pool, which is what has to
   differ. So each slot has its own database per workspace, with its own device id/device row, outbox, cursor and
   replica, and RTC merges the tabs' edits live (docs/rtc.md "Multiple tabs"). A slot's database syncs from scratch the
   first time it opens a workspace.
3. **All four slots taken:** the tab shows "Hiki is open in 4 tabs" ("Hiki can be used in up to 4 tabs at a time. Close
   one of them, or use Hiki here instead of in the tab where it was opened first.") with **Use here**.
4. **Use here** first takes a slot that became free meanwhile (a tab was closed). Otherwise it takes over **slot 1** as
   before: a `BroadcastChannel("hiki-db")` message; only the tab owning slot 1 reacts: it flushes, closes its database
   worker, releases the lock and shows "Opened in another tab" (its own **Use here** works the same way). Tabs in slots
   2–4 ignore the message. A tab that handed slot 1 over and then gets a *different* slot reloads (its accounts backend
   belonged to the old slot's databases). After the message the tab tries for **any** free slot every 250 ms for ~15 s
   (`ifAvailable`, never a queued request: a queued one can't be withdrawn), then shows "Hiki is open in 4 tabs"
   again. So when several tabs press **Use here** at once, one gets slot 1 and the others are told again instead of
   waiting until the winner closes (2026-11-28; before, they hung on an empty surface). They never broadcast again on
   their own (no ping-pong).
5. A tab still running a build from before multi-tab takes `hiki-db` (slot 1) and is compatible: new tabs use 2–4.
6. Browsers without Web Locks (before Safari 15.4) get no protection, as before: every tab is slot 1.
7. Closing a tab releases its lock; the next tab reuses the lowest free slot, so a reopened tab normally gets its
   old slot (and database) back.

**Stale slots.** Each tab records its slot's last use in localStorage (`hiki.tabs.slot<k>.lastUsed`, epoch ms) at
start, hourly, and whenever it is hidden. At a start that took a slot, slots **2–4** other than the own one whose last
use is ≥ 30 days ago are cleaned up in the background (`StaleSlotCleanup`): the slot's lock is taken (a slot in use is
skipped), every database in its pool is opened and its outbox plus refused operations counted; only at **0** is the
whole pool deleted (`hikiRemovePool`, the sqlite-wasm `removeVfs`) and its record forgotten. A database that can't be
read keeps the slot. Slot 1 is never cleaned up; a slot without a record is never deleted.

**Unused databases (2026-11-28, `UnusedDatabaseSweep`).** Hide, Sign out and remove and a lost workspace delete only
the acting tab's copy. The other slots' copies go at a start: a per-workspace database (`client-*.db`; never
`hiki-client.db`) is *unused* when the accounts registry (read fresh) names it for no shown workspace and no parked
account (`AccountRegistryState.databasesInUse`; a hidden workspace's copy is unused: Show syncs it again). Only with
nothing unsynced in it (outbox plus refused operations = 0; unreadable: kept).
1. The own slot, after the accounts are prepared and **before** a database opens (awaited: one worker for the file
   list, more only for unused databases).
2. In the background, after the stale-slot cleanup: slot 1 and every other slot with a last-use record, each only
   while its lock is free (taken for the sweep, released after): never one another tab holds.
An empty registry sweeps nothing (it may have been cleared while the databases stayed). No server (`prepareWebStart`
without a mode): no sweep.

**Shared per origin (checked for multi-tab correctness, 2026-11-27):**
- *localStorage settings* (theme, fonts, editor preferences, …): shared, last write wins, read at start: fine.
- *Accounts registry* (`hiki.accounts.registry`): shared. `AccountRegistry.update` now applies each change to the
  **stored** value instead of the tab's in-memory copy, which another tab may have changed since (a lost update).
- *Pinned and expanded pages* (`sidebar.pinnedPages`, `sidebar.expandedPages`): same fix (toggle applied to the
  stored list). *Last opened page*, recent searches and visit counts: last write wins, harmless.
- *Session cookie*: shared (one account per browser profile); signing out in one tab ends the others' sessions too,
  which then show sign-in as on any revoked session.
- *Sockets*: one per tab (A27); 4 tabs stay far below the 16 sockets per session.
- *Presence/carets (A28)*: the user's other tabs are their own devices, so they are left out of the facepile and carets
  as before (the server and `SessionSync` exclude the user's own devices).
- *BroadcastChannel takeover*: only slot 1 reacts (above).
- *Deleting a database* (Hide, a lost workspace, Sign out and remove): deletes the copy in the acting tab's slot only;
  another slot's copy of a *lost* workspace goes when that slot learns of the loss itself; after Hide or Sign out and
  remove the other copies go at the next start (*Unused databases* above).
- *Service worker* (2026-11-28): a new build waits and is switched to when a tab starts, which reloads that tab only;
  the origin's other tabs reload when they are **next hidden**, after the app flushed (docs/deploy.md "Offline web
  app", "Updates").
- *Scoped link view* (`/s/l/`): in-memory database, no slot, unaffected.
- *No server* (the web app served by a bare development server, `prepareWebStart` without a mode): each slot's
  `hiki-client.db` is a separate local-only database, so tabs don't share content there.

**Verified 2026-11-27** (release build, local mode, headless Chromium over CDP, one origin): 3 tabs held `hiki-db`,
`hiki-db-slot-2`, `-3` with OPFS directories `.hiki-sahpool`, `-slot2`, `-slot3`; typing in one tab appeared live in
the others (two device ids in the server's log; no facepile for the own tabs); a closed tab's slot was reused on
reopen; the 5th tab showed "Hiki is open in 4 tabs" and its **Use here** took slot 1 (the old tab: "Opened in another
tab"); slot 4 aged to 40 days was deleted at the next reload of another tab. Tests: `TabLockTest`,
`StaleSlotCleanupTest`, `UnusedDatabaseSweepTest`, `AccountsPureTest`, `LocalSettingsTest`.

**Verified 2026-11-28** (same setup, every tab in its own window so all render): with the workspace marked hidden in
the registry, the next start deleted slot 1's copy before opening and then slots 2 and 3's in the background; two tabs
pressing **Use here** together: one got slot 1 within a second, the other showed the empty surface while retrying and
"Hiki is open in 4 tabs" again after ~15 s.

*Alternative considered:* a SharedWorker that owns one database for all tabs.
- Not directly possible, because `FileSystemSyncAccessHandle` only exists in dedicated workers.
- It would need leader election and proxying over `BroadcastChannel`; slots reuse RTC instead.

## 6. Sync protocol

> **Since M8.2 (OPS_VERSION 14) devices receive rows, not operations:** the pull (`GET /operations`), the snapshot and
> the `410` resync below are replaced by the row feed (accounts.md A18, "Built in M8.2"). Push, the outbox,
> idempotency, device sequences, the one writer, the server's internal `serverSequence`, conflict copies and rebase by
> unwind and re-apply stay; the rebase applies the feed's rows instead of pulled operations, and text and value
> versions are row-local counters. The sections below describe M3 and are kept for the parts that stay.

### 6.1 Ordering

- **One writer on the server** assigns `serverSequence = last + 1` inside the transaction that appends to the log. Sequences are global and gap-free.
- **Per-device order:** the server stores `lastDeviceSequence` per device.
  - An operation with a lower or equal `deviceSequence` and a known `operationId` gets `Duplicate`.
  - A gap or a reordering gets `OutOfOrder`, and the client resends from the start of its outbox.

### 6.2 Endpoints (`/api/v1`, extends PROTOTYPE.md §4.5)

- **`POST /operations`:** body `{operations: [...]}`, at most 100 operations and 1 MB.
  - The response is per operation: `Accepted(serverSequence) | Duplicate(serverSequence) | Rejected(reason, detail)`.
  - Operations are processed in order. A rejection does not abort the rest of the batch.
- **`GET /operations?after=N&limit=M`:**
  - Returns `{operations, latestSequence, hasMore, serverOpsVersion, workspaceId}`. Default limit 500, maximum 1,000.
  - Returns `410 Gone` if `N < compactedBefore`, which means: resync from a snapshot.
- **`GET /snapshot`:** NDJSON, gzipped. A header `{workspaceId, snapshotSequence}` followed by page and block rows, including tombstones.
- **`GET /sync` (WebSocket):** the server sends `{latestSequence}` when new operations exist, and the client then pulls. Later, real-time collaboration carries operations over the same socket.

### 6.3 Client sync loop

**Triggers:** app start, a WebSocket notification, a new outbox entry (debounced 200 ms), and reconnect with backoff.

**Each cycle:**
1. Push the outbox in order.
2. Pull until `hasMore = false`.
3. Integrate each pulled page (6.4).

The push response does **not** change local state. Only pulling integrates operations, so the server's order is the only order.

### 6.4 Rebase (confirmed state with pending operations on top)

The tables hold the optimistic state. Integrating a pulled page of operations is one transaction:
1. **Fast path:** if the outbox is empty, apply the pulled operations in order and go to step 6.
2. **Unwind:** restore `pending_before_images` in reverse `deviceSequence` order. The tables now hold exactly the confirmed state.
3. **Apply the pulled operations** in `serverSequence` order with `ApplyContext(serverSequence)`.
   - If an operation is ours (its `operationId` is in the outbox), delete it from the outbox together with its before-images. It is now confirmed.
   - If an operation contains `Change.Unknown`, stop, roll back to the last good sequence and block sync (1.4).
4. **Re-apply** the remaining pending operations in `deviceSequence` order (`serverSequence = null`), recomputing their before-images.
   - If a pending operation no longer applies, keep it in the outbox without applying it. The server will reject it with the same reason, since it runs the same code in the same order.
5. Append the confirmed operations to `operation_log`.
6. Update `last_applied_sequence`.

- **Cost:** O(pending + incoming) rows, never the whole dataset.
- **Future-proof:** before-images are row-level and independent of kind, so M6 kinds get rebase support for free.
- *Alternative:* shadow `confirmed_*` tables. Rejected, because they double both storage and every write.

**When the server rejects an operation:**
1. Remove it from the outbox and store it in `rejected_operations`.
2. Unwind and re-apply the pending operations without it. This is the rollback.
3. Prune the undo groups.
4. Show a message such as "1 change couldn't be saved: page would become its own subpage", with **Show**, which reveals the rejected text so it can be copied.
5. Where the app can offer more, it classifies the stored rejection (operation, reason, detail) against the current state, e.g. `classifyRejection` for a subproperty added under a property another device changed away from Group (properties.md §1.9), and offers a fix as a new operation. A rejected operation stays in `rejected_operations` until the user deals with it: `SyncStorage.discardRejected(operationId)` forgets it (Discard, or after the fix was submitted).

### 6.5 Conflict copy (server)

When a `block.editText` arrives, the server checks:

`block.textVersion > change.baseTextVersion && block.textDeviceId != operation.deviceId`

If that holds:
1. The server applies the edit (last write wins by server order).
2. In the same transaction it appends a **server-generated operation**, with the next sequence and the server's own `deviceId`. It is a `block.create` at `between(block.position, nextSiblingPosition)` with the text `⚠ Conflict copy from Anna: ` followed by the overwritten text, Anna being the display name of the author of that text: the block's last text writer before the overwrite (`textDeviceId`, mapped to the principal that device pushed as), not the stale edit's writer (decided by the user 2026-11-28, rtc.md §2.5 "Labels"). Where no name is known (local mode) the label is the unnamed `⚠ Conflict copy: ` of before; both forms count as copies (`isConflictCopyText`).
   A fenced block (text starting with ` ``` `: code blocks, `hiki-database` blocks) gets two `block.create`s instead, a label paragraph `⚠ Conflict copy from Anna:` and then the overwritten text verbatim, because a block's kind comes from its first characters and a prefix would break the fence (databases.md G15). The copy follows the label: `between(label, nextSiblingPosition)`.

The device check matters because a device's own successive edits share the same stale base. Without it, each would conflict with the previous one.

The rule and the copy are pure `core` functions (`detectTextConflict`, `conflictCopyChanges(…, author, …)`, `conflictCopyPrefix`), so they can be unit-tested. The server finds the device's principal (memory, else the log's `author_id`) and the name from its `ConflictAuthorNames` resolver (accounts in hosted mode), only when a copy is made; unknown: unnamed.

### 6.6 Soft deletes, trash and subpages

- **Deleting a page that has (non-deleted) subpages shows a dialog** (decided by the user 2026-11-13):
  - **Move to trash with subpages:** `[page.delete(pageId)]`, as below.
  - **Flatten:** remove only this page and keep its subpages. They move up one level, to the deleted page's parent, in its place and in their existing order (positions from `nBetween(previousSibling, nextSibling, childCount)`). Compound operation `[page.move(child₁, parentOfDeleted, position₁), …, page.delete(pageId)]` with one undo group.
  - Pages without subpages go to the trash directly, with an undo snackbar.
- **`page.delete` sets `deleted` on that page only.**
  - A page is visible only if neither it nor any ancestor is deleted. So subpages and their blocks go to the trash with it, and restoring the page restores the whole subtree.
  - A subpage that was trashed separately before stays in the trash.
- **The trash list** shows deleted pages that have no deleted ancestor (the tops of deleted subtrees), each with its subtree.
- **Restoring a page whose ancestor is still in the trash:** the UI offers "Restore to top level", which sends `page.restore(pageId, parentId = null, position)`.
- **Blocks:** `block.delete` and `block.restore` set and clear a flag. Every merge leaves one tombstone.
- **Retention (after M3):**
  - After 30 days, `page.purge` hard-deletes the page, its subtree and their blocks.
  - Block tombstones older than 30 days are physically removed during server compaction.
  - Clients learn about removals from the snapshot sequence or from the `page.purge` operation.

## 7. Server

- **Ktor**, using the same `core` (`applyOperation`, validation, `detectTextConflict`).
- **Storage:** SQLite in WAL mode.
  - `operations(server_sequence PK, operation_id UNIQUE, device_id, device_sequence, author_id, received_at, operation_json)`
  - `devices(device_id PK, last_device_sequence)`
  - Materialized `pages` and `blocks`, with the same schema as the client (table definitions shared from `storage`).
  - `meta(workspace_id, compacted_before, ops_version)`
- **Write path:** a single writer coroutine (a `Channel`) runs `BEGIN IMMEDIATE` for each pushed batch: dedupe, apply, append, conflict copies.
  - After the commit it notifies WebSocket subscribers.
  - Reads use separate read-only connections.
- **Snapshots:**
  - Streamed from the materialized tables inside one read transaction (WAL gives a consistent view), tagged with `latestSequence`.
  - Fresh clients always start from a snapshot, then pull from `snapshotSequence` onwards.
  - Rows are streamed, never collected in memory, to stay inside the RAM budget.
- **Compaction:**
  - The log is trimmed to the last 90 days or 1M operations, and `compacted_before` is raised; typing (`block.textDelta`-only operations) only 7 days (rtc-r5.md §4, R5.1).
  - **Epoch reset** (rtc-r5.md §3, R5.2, workspace schema 21): a block whose text state grows past the hard limit
    (`4 × text + 64 KB`, or 256 replicas) is reset by a `block.reseed` in the same commit as the write; the hourly job
    resets idle blocks (no text write for 30 minutes, page not open in any socket) over the soft threshold. The old
    state goes to `text_epochs` (90 days): an operation that still names its ids (an offline delta, a `block.delete`'s
    `seen`, a comment anchor) is **translated** before it applies and stored translated; without its archive row the
    delta's typed text becomes a conflict copy. `HIKI_RTC_RESEED=off` stops new resets (deploy.md "Epoch reset").
  - A client that falls behind gets `410`. It keeps its outbox, loads the snapshot into fresh tables, re-applies its pending operations and continues.
  - The same path handles a changed `workspaceId` (server reset), after a confirmation dialog.
- **Limits:**
  - Request body: 1 MB.
  - Batch: 100 operations; 500 changes per operation.
  - Fields: as in §2.
  - Pull `limit`: at most 1,000.
  - WebSocket: at most 16 connections per session, at most 1 inbound message per second before real-time collaboration exists, and a 60 s ping timeout.
  - A per-device push rate limit, logged when hit.

## 8. Security touchpoints (see PROTOTYPE.md §4.6)

- **Auth:**
  - API clients use a bearer token.
  - The browser gets a cookie from the plain-HTML `POST /login`, with `HttpOnly; SameSite=Strict; Secure` over https.
  - The WebSocket authenticates by cookie or by its first message, never by URL.
  - The server derives `authorId` itself and never trusts one from the client.
- **Host and Origin:**
  - Local mode binds to `127.0.0.1`, and `Host` must be `127.0.0.1:<port>` or `localhost:<port>`.
  - State-changing requests and WebSocket upgrades require `Origin` to equal the server's own origin, or to be absent when a bearer token is used.
- **No secrets in URLs or logs.** Tokens never go in query strings. Logs record operation ids and kinds, never page text, titles or tokens.
- **Parsing:** strict JSON decoding on the server, size limits enforced before decoding, and every field checked by the shared `core` validation.
- **Other:** the token file has mode `0600`; no telemetry; no outbound calls.

## 9. Test plan

- **Core unit tests:**
  - Each kind: apply, validation failure, inverse, precondition skip.
  - Split, merge and paste as compound operations.
  - Cycle rejection, depth limit, trash visibility, and restore with an ancestor in the trash.
  - A `detectTextConflict` truth table, including the same-device case.
  - Serialization round trip, `Change.Unknown` preservation, and a golden JSON file per kind.
- **Property-based tests** (seeded, own generator), for random valid states and operations:
  - `apply` followed by the inverse gives the original state (ignoring `textVersion`/`textDeviceId`).
  - Applying the same `operationId` twice is a no-op.
  - Tree invariants hold: no cycles, and every parent exists.
  - Restoring before-images exactly undoes `apply`.
- **Differential storage test:** the same random operation sequence on the in-memory and the SQLite `StateView` gives identical state, on JVM and on Wasm.
- **Rebase test:** for random confirmed and pending sets, rebasing gives the same result as applying everything in server order and then the pending operations.
- **Convergence simulation:** an in-memory server and 3–5 clients on a seeded random schedule.
  - **Events:** random offline/online; colliding edits (same block, cyclic moves, delete parent while editing child, restore); duplicated or dropped responses; a crash after commit but before push; restarts; a `410` followed by snapshot resync.
  - **Assertions after a quiescent sync:**
    - Every client's state equals the server's.
    - No text is lost: every text a device ever confirmed locally is either current text, a conflict copy or a rejected operation.
  - **Runs:** 500 seeds in CI, 20k nightly. Failures print their seed.
- **Server integration (Ktor test host):**
  - Push, pull, duplicate and out-of-order handling, and rejections.
  - The snapshot to pull handover, the `410` path, and WebSocket notify.
  - All §4.6 checks: wrong or missing token, bad `Host`, bad `Origin`, oversized body, and a token in a query string being ignored.
- **Migration tests:** a fixture database for every schema version.
- **Web:** two-tab lock and takeover; flush on `visibilitychange`.

## Implementation notes (M2, 2026-11-13)

Decisions taken while implementing M2 where this document was silent or had to bend. Code: `core/…/operations`, `core/…/sql`, `storage/`.

**Apply and views (§2)**
- All view functions `suspend` (the web client reaches SQLite through a worker). The interface is split: `RowReader` (page, block) ⊂ `TreeReader` (+ `parentChain`, `childPages(parentId?)`) ⊂ `StateView` (+ `nextSiblingPosition`). `applyOperation` takes a `TreeReader`. `childPages` (including deleted, `null` = top level) was added for the depth check of a moved subtree and for flatten.
- `ApplyResult.Applied` also carries the operation's inverse (computed on the overlay, change by change); `Rejected` carries the failing `changeIndex` (null for envelope errors).
- `ApplyContext` takes `serverSequence` and `receivedAt` together. A local `page.delete` uses `operation.createdAt` as the provisional `deletedAt`.
- A confirmed `block.create` also sets `textVersion`/`textDeviceId` (it is a text write).
- `page.restore` with a `parentId` but no `position` is `Malformed`; with a `position` the page is also moved (top level when `parentId` is null).
- Rejection reasons on the wire: `malformed`, `tooManyChanges`, `unsupportedFormatVersion`, `unsupportedKind`, `notFound`, `alreadyExists`, `cycle`, `treeTooDeep`.
- OPS_VERSION 19 (cross-workspace moves, [move-across-workspaces.md](move-across-workspaces.md) §2.6) adds two server-side reasons: **`moving`** (retryable, transient and never stored: the page is frozen while a move runs; the outbox keeps the operation and retries after a back-off) and **`moved`** (the page left this workspace; its detail carries `targetWorkspaceId` only to an OPS 19 client of a signed-in user who can view the page there now, everyone else gets plain `notFound`). Clients don't forward `moved` operations into the target's outbox yet (planned client migration, U4): they are kept as rejected, like a lost page.

**Undo (§4)**
- `planUndo(undoChanges, view, force)` checks the changes in order on a preview, so each sees the earlier ones.
- An undo whose preconditions hold but which apply would now reject (e.g. moving a page back would create a cycle because another device moved its old parent under it) is also an `UndoConflict`, with aspect `NotApplicable`. "Undo anyway" leaves such changes out (`droppedChanges`); if nothing is left, the group is dropped (`NothingApplicable`).
- The forced undo's inverse, computed against the state it overwrote, becomes the redo group: **Redo** after "Undo anyway" restores the other device's values. That is how the forced undo "can itself be undone".
- An undo change whose effect is already in place (it would write nothing: the other device trashed the page our restore had brought back, or chose the same title) is left out of the undo operation (`UndoPlan.Ready.alreadyInPlace`; with nothing else to write, no operation at all). Its redo is built from the precondition, i.e. our own value (`alreadyInPlaceMirror`), so even then Undo anyway is reversible; before 2026-11-14 such a forced undo wrote a no-op, consumed the group and left nothing to redo ("Undo anyway does nothing"). The same holds unforced for undoing a creation the other device already deleted.
- `UndoManager.force(conflict)` checks the conflict's `groupId` is still on top of the stack (`Stale` otherwise). A failed submit keeps the group.

**Trash and flatten (§6.6)**
- Flatten positions are `nBetween(deletedPage.position, firstSiblingWithAGreaterPosition)`, which also works when siblings share a position. Subpages already in the trash stay under the deleted page. More than 499 subpages are split into several operations of one undo group (`UndoGrouping.ContinuePrevious`).
- "Restore to top level" appends after the last top-level page.

**Storage (§5, §6.4)**
- The shared `pages`/`blocks` DDL and queries live in `core` (`io.hiki.core.sql`), not in `storage`: the native server cannot depend on `storage` (androidx.sqlite has no `mingwX64`). Queries are plain strings with positional `SqlValue` arguments behind `SqlExecutor`; the androidx adapter binds from 1, a SQLDelight adapter will bind from 0. A test checks that a migrated client database has exactly the shared table shapes.
- `sync_state` and `device` stay key-value tables (`last_applied_sequence`, `device_id`, `next_device_sequence`). `rejected_operations` has an extra `detail` column. Migration 2 drops the version 1 `outbox`, which no version 1 code ever wrote.
- `HikiStore.save()` is gone: rows change only through `LocalOperationWriter`. `loadAllPages()` includes deleted pages (the sidebar derives the tree and the trash).
- A rejected local submit commits nothing and uses no device sequence, so the outbox has no gaps.
- Rebase is `LocalOperationWriter.rebase { … }`: unwind, the caller's integration (`applyConfirmed`, `rejectPending`), re-apply, in one transaction on the writer. `applyConfirmed` already does steps 5–6 (operation log, `last_applied_sequence`) and removes our own operations from the outbox.
- `PRAGMA quick_check` failures, including a check that itself fails with `SQLITE_CORRUPT`, raise `StoreIntegrityException`; a newer schema raises `NewerSchemaException`.
- Store events (`OperationCommitted`, `Rebased`) are hints; the buffer drops the oldest after 256.

**Second tab (§5.4)**
- `TabLock` is common code over a `TabLockPlatform` (Web Locks + BroadcastChannel on web). The owner releases the lock even if flushing or closing fails (`TakenOver(closeFailure)`), so the other tab is never stuck. Without the Web Locks API the lock is a no-op.

**Not done in M2**
- The differential in-memory vs SQLite test runs on the JVM only; storage has no browser test runner yet.
- Wiring flush (`visibilitychange`, window close, `onPause`) and the tab lock into the app is M2.5 (UI).

## Implementation notes (M3, 2026-11-13)

Decisions taken while implementing M3. Code: `server/`, `storage/…/Sync*.kt`, `core/…/sync`.

**Server (§6, §7)**
- `SyncService` runs core's shared SQL through a SQLDelight-backed `SqlExecutor` (binds from 0). Writes run on one dedicated writer thread (SQLDelight binds a transaction to its thread), with group commit as before; the suspend apply runs inside the transaction via `runBlocking` on that thread (it never really suspends). Reads use the driver's reader connections, each a single statement.
- Schema version and identity live in `meta` (`schema_version`, `workspace_id`, `server_device_id`, `compacted_before`, `ops_version`), not `PRAGMA user_version`, which SQLiter manages itself on native. A database with tables but no `meta` (the M1 spike's opaque log) is refused.
- **A rejected operation advances the device's sequence** and is stored in `rejected_operations`, so a resend (lost response) gets the same `Rejected` answer instead of `OutOfOrder`, and the device's later operations are not blocked.
- **A device's first push may start at any sequence** (§6.1 assumed 1): after a server reset the client keeps its outbox, whose head is not 1.
- `compactedBefore` means "every sequence below it was removed"; `GET /operations?after=N` answers 410 if `N + 1 < compactedBefore`, and also if the page read does not start at `N + 1` (compaction raced the read). The latest operation is never compacted (it carries the snapshot sequence). Compaction also records, per device, the highest compacted device sequence: a late resend of a compacted operation is `Duplicate(0)` ("contained in every snapshot").
- **Conflict copies** follow §6.5 per edited block (the block as it was before the operation), all copies of one operation in one server operation (`deviceId` = the server's, its own device sequence). No copy when nothing is lost: the overwritten text is empty or equals the new text. Clients may not push with the server's device id (`malformed`).
- `receivedAt` is truncated to milliseconds before apply (it is stored in ms and becomes `deletedAt`), so clients replay identical rows.
- **Wire format:** push results are `{"status":"accepted"|"duplicate"|"rejected"|"outOfOrder", …}`; pull operations are `ConfirmedOperation` JSON (`authorId` omitted while null); errors are `{"error", "serverOpsVersion", "workspaceId"?}`. Types in `io.hiki.core.sync`.
- `Hiki-Ops-Version` newer than the server's → 409 `serverTooOld` for the whole push (the client blocks with "update the server"). Strict decoding means **any new field on an existing kind must also bump `OPS_VERSION`**, or an older server answers 400 instead of 409 (refines §1.4).
- New push header `Hiki-Workspace-Id`: a server with another workspace answers 409 `workspaceChanged` and applies nothing, so a client never pushes into a reset or different server before the user confirmed (§7).
- **Snapshot**: NDJSON lines `{"header":{workspaceId, snapshotSequence, serverOpsVersion}}`, `{"page":…}`, `{"block":…}`, `{"end":{pageCount, blockCount}}`, from one `UNION ALL` statement (one WAL read). **Not gzipped:** Ktor's compression plugin does not exist for Kotlin/Native and the in-process server talks to localhost; a hosted server can compress at its reverse proxy.
- WebSocket: inbound frames were silently cut by the request body limit (the upgrade request's body is the socket); upgrades are now exempt (`maxFrameSize` limits frames).
- Not done: the per-device push rate limit (§7); trash retention and block tombstone removal (after M3).

**Security (§8)**
- Token: 32 bytes from `Uuid.random()` (the platform CSPRNG on every target; 244 random bits), base64url, in `server-token` (created empty, `chmod 600`, then written). A data directory the server creates is `0700`. On Windows both rely on `%APPDATA%`'s ACL.
- Local mode: `Host` must be `localhost:<port>` or `127.0.0.1:<port>` (the bound port when started on port 0). `Origin` is required to be ours on non-GET requests and upgrades; a missing `Origin` is accepted with a bearer token, without a session cookie, or on an upgrade (browsers always send `Origin` there). Hosted mode: `HIKI_PUBLIC_ORIGIN`; `Host`/`Origin` must match it and the cookie gets `Secure` for https.
- Sessions are in memory (a restart signs browsers out), at most 64; login allows 10 failures per minute, then 429. WebSocket auth: bearer header, cookie, or a first message `{"token":…}` within 5 s; 16 sockets per credential; more than 5 inbound messages in 5 s closes the socket.
- Default data directory: `$XDG_DATA_HOME/hiki` (ignored if relative), else `~/.local/share/hiki` on Linux; `%APPDATA%\Hiki` on Windows; `~/Library/Application Support/Hiki` on macOS (JVM). `HIKI_DATA_DIR` must be absolute.

**Client sync (§6.3, §6.4)**
- `SyncClient` (storage) runs a cycle as one mutex-protected unit: push all of the outbox (batches ≤ 100 operations and ≤ 1 MB, the stored JSON as is), integrate rejections, snapshot for a fresh client (no workspace id yet), then pull pages until `!hasMore`, each integrated by one `rebase`. Pulled pages must be contiguous (a gap is a protocol error, never skipped).
- **Snapshot load keeps the outbox:** the cycle pushes first and remembers each acknowledged operation's server sequence; after loading a snapshot at sequence S, acknowledged operations with sequence ≤ S (including `Duplicate(0)`) leave the outbox, the rest are re-applied. The download goes into staging tables (migration 3) in transactions of 1,000 rows and is swapped in with one rebase; a stream without its end line or with wrong counts is discarded.
- Workspace change (409 or a different `workspaceId` on pull or snapshot) blocks sync; `adoptServerWorkspace()` (after the dialog) forgets the workspace id, and the next cycle runs like a fresh client: push the outbox (operations on pages the new server lacks are rejected and kept), then load its snapshot.
- Blocking states (`UpdateRequired`, `ServerTooOld`, `Unauthorized`, `WorkspaceChanged`) stop sync until `resume()`; network and protocol errors retry with exponential backoff (1 s … 60 s, jitter 0.5–1). `OutOfOrder` is a warning (the next cycle resends from the head).
- Undo planning and submit run in one writer transaction (`UndoTransactionRunner`, implemented by `LocalOperationWriter`), closing the M2 risk.
- Web worker: the SAH pool is installed at open and paused (handles released) when the last database closes; the store terminates its worker on close; `:memory:` only when the context has no OPFS at all (explicit, with the warning). Otherwise a failed open throws `StorageUnavailableException`.

**Convergence simulation (§9)**: real server and 3–5 real SQLite clients in one JVM (`server/src/jvmTest/…/sync`), 200 seeds per test run (~35 s), `:server:convergenceSimulation` for 5,000 (§9 asked for 500/20k; 200/5k per the M3 brief to keep runtime reasonable). "No text lost" is checked as: every locally committed operation is in the server log or in that client's `rejected_operations`, and every overwrite of another device's text made without seeing it (§6.5) has its copy in the next operation.

**Open risks**
- An operation whose JSON alone exceeds 1 MB (500 changes of long text) can never be pushed: the server answers 413 and sync retries forever. Clients should split such pastes by size, not only by change count.
- A client restored from a backup reuses device sequences the server has seen: `OutOfOrder` forever. Needs a "new device id" recovery.
- Browser sessions and the login throttle are per process and in memory.
- The web app must be served from the server's origin for the session cookie (same-origin fetch); the server now serves the bundle (`HIKI_WEB_DIR`, see below). The dev server on another port stays local only.

## Implementation notes (M3 app wiring, 2026-11-13)

How the app uses the sync client. Code: `app/.../sync/SessionSync.kt`, `app/.../data/HikiSession.kt`, platform entry points. UI: [ui-sync.md](ui-sync.md).

- **One `SessionSync` per session.** `HikiSession.open(store, …, syncTarget)` creates `SyncClient(store as SqliteHikiStore, HttpSyncTransport(baseUrl, credentials), …)` in a scope on `Dispatchers.Default` (pulls decode JSON, snapshots can be large) and starts it; `HikiSession.close()` stops it before closing the store. `onOperationsRejected` switches to the UI dispatcher, prunes the undo groups (`UndoManager.onOperationRejected`, under the page tree's action mutex) and adds the operations to the "couldn't be saved" notice. Rebases reload the page tree (as in M2.5).
- **Undo is atomic now:** `UndoManager.undo/redo/force(scope, runner)` with the store's `LocalOperationWriter` as runner (plus a wrapper that notes the touched pages); afterwards the tree reloads all pages, since the transaction's row writes are not handed out.
- **Welcome pages with sync:** a device that has never synced (no `workspaceId`) seeds only after its first successful cycle, and only if the workspace is still empty. Otherwise every new device would push a second welcome tree. A device's existing local data that has never synced (the M2.5 desktop database) is simply pushed by the first cycle (its whole outbox), then the snapshot is loaded; nothing is replaced.
- **Credentials per platform:** desktop bearer token of its embedded server (or `sync.properties`); Android bearer token from `sync.properties`; web `BrowserSession` when `GET /api/v1/health` on the page's own origin answers like a Hiki server.
- **Web bundle on the server:** `ServerConfig.webDirectory` (`HIKI_WEB_DIR`, `EmbeddedHikiServer.start(webDirectory = …)`). `/` serves `index.html` to signed-in browsers and redirects to `/login` otherwise; other files are streamed (64 KiB chunks, `no-cache`, `nosniff`) to anyone passing the Host check (they are the public app, no data). Path segments may not be empty, start with `.`, or contain `/`, `\`, `:` or NUL. Common code (kotlinx-io), so the native server serves it too.
- **Desktop embedded server:** port 18741 by default (fixed, so the browser's origin, its OPFS database and its sign-in stay the same across restarts; 18740 stays the standalone server's), probed first and a free port if taken. Close order: stop sync → flush and close the store (≤ 2 s) → stop the server. A failed embedded start stops the engine again (closes the database).
- **Flush (§5.3) is unchanged from M2.5** and verified: web `visibilitychange`/`pagehide` → `awaitIdle`, `beforeunload` prompt only while writes are queued; desktop close as above; Android `onPause`/`onStop`.
- **Second tab:** the M2.5 reload-and-retry workaround is removed (closing the store releases the OPFS pool); `StorageUnavailableException` shows "Hiki's storage is in use" with Try again. The tab that hands over also stops its sync before closing.
- Tests: `app/src/jvmTest/.../sync/SessionSyncTest.kt` (two sessions against `EmbeddedHikiServer` converge; pre-sync data pushed without a second welcome tree; a rejected move pruned from undo and reported; a different workspace blocks until adopted), `server/.../WebAppRoutesTest.kt`.

## Implementation notes (M8.2, the row feed, 2026-11-16)

What changed in this document's protocol; the design and every decision are in accounts.md A18 ("Built in M8.2") and
G5.

- **§1.3, §2 text versions:** a confirmed text write sets `textVersion = before + 1` (row-local), a value write
  `version = version at that key + 1`; the conflict rule of §6.5 is unchanged. `OPS_VERSION` 14.
- **§6.2:** `POST /operations` answers `accepted` / `duplicate` without a sequence. `GET /operations` and `GET /snapshot`
  answer 426 `upgradeRequired`. `GET /feed?cursor=` (headers `Hiki-Device-Id`, `Hiki-Ops-Version`,
  `Hiki-Workspace-Id`) streams NDJSON: access, removals, rows, end with the next sealed cursor, the device's confirmed
  device sequence and its rejections. The WebSocket sends `{"feed":{"workspaceId":…}}`, no sequence.
- **§6.3, §6.4:** a cycle pushes, then integrates one feed in one rebase: unwind, removals, rows (staged above 2,000
  rows or when the feed replaces the state), settle the outbox up to the confirmed device sequence (rejected ones to
  `rejected_operations`, accepted ones to the device's own `operation_log`), re-apply, store the cursor. A feed
  without a usable cursor replaces the confirmed rows (`replace`) under the outbox; there is no `410`.
- **§5.1 client schema (migration 13):** `sync_state.feed_cursor` replaces `last_applied_sequence` and
  `snapshot_sequence`; `operation_log` holds the device's own confirmed operations keyed by device sequence.
- **§7 server (schema 10):** `row_versions`, `row_departures`, `replicas`, `replica_scopes`, `devices.incarnation`,
  `meta.incarnation`; compaction also prunes departures (90 days by time) and replicas (90 days unused).
- **§8:** every byte a device receives is made by `DeviceGate` (`OutgoingPathsTest`); cursors are sealed with
  XChaCha20-Poly1305 (Tink on the JVM, libsodium on native) under `server-secret.key` (0600).
- **§9 convergence simulation:** on the feed, with lost feed requests and responses, cut-off feeds and long offline
  phases; quiescence is a round in which nobody pushed or received anything.
