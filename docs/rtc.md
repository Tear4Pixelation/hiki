# Hiki: real-time collaboration (RTC): design

> Status: **approved by the user 2026-11-24** with every recommendation of §10 (own Fugue; OPS 17, renumbered 21 when merged onto master on 2026-11-27, plus
> `feedCompatibleSince`; live editing on by default with the kill switch; conflict copy for typing into a deleted
> block; split limitation accepted; selective text undo; titles last-write-wins until R5). R1 (`core/text`), R2 and
> the R3 live path are built (§9 "Built: …"); "(proposed)" below now reads as decided. Builds on accounts.md A27 (one socket, page subscriptions), A28 (presence), A29 (RTC readiness), operations.md
> §3 (text edits), §4 (undo), §6 (sync) and editor.md.

## 0. Goals and the stability rule

**Goal:** two or more people (or one person on two devices) type in the same page, even in the same block, and see
each other's characters within about 150 ms, with coloured carets. Offline edits to the same block merge character
by character instead of producing conflict copies.

**The stability rule** (user, 2026-11-24: "I really like how the app is doing right now"): RTC must not destabilise
what works today. Concretely:

1. **Shipped in phases that each work on their own and get soaked in production** before the next one starts (§9).
   Phase R2 (character merging over normal sync) is useful without any live path; the live path (R3) only makes it
   faster.
2. **The live path is an accelerator, never the source of truth.** The outbox and the row feed stay the durable
   path. Anything the socket loses, the feed delivers; a client can always fall back to normal sync with no data
   difference.
3. **Kill switches:** a server setting and an environment variable (`HIKI_RTC_LIVE=off`) turn the live relay off.
   Clients then sync exactly as before, just slower. No client-side flag can corrupt data.
4. **Failure degrades, never crashes:** if a CRDT state can't be decoded or an integration throws (a bug), the client
   reloads the row from the store and logs; the server rejects the operation (kept for recovery, as today).
5. **Pure core, heavy property tests** (§8): the CRDT is a pure Kotlin module in `core` with convergence fuzzing
   before any UI uses it.

## 1. What changes, in one picture

```
 today:   keystroke ─500ms─▶ block.editText(full text, base) ─200ms─▶ POST ─▶ writer ─▶ nudge ─▶ GET feed ─▶ rebase
                                                         stale base ⇒ conflict copy          (≈ 0.8–1.5 s)

 R2:      keystroke ─500ms─▶ block.textDelta(CRDT ops) ──────────▶ POST ─▶ writer ─▶ nudge ─▶ GET feed ─▶ merge
                                                         concurrent ⇒ characters merge, no conflict copy

 R3:      keystroke ─100ms─▶ block.textDelta ─▶ outbox ─▶ socket {"op"} ─▶ writer ─▶ {"live"} to page viewers
                                               (durable)                 (commit)   (≈ 50–150 ms)
                                               feed still runs, lazily, and confirms everything
```

## 2. The text CRDT

### 2.1 Choice **(proposed)**

**An own implementation of Fugue** (Weidner & Kleppmann, "The Art of the Fugue", 2023: the "FugueMax" variant,
which equals Yjs's YATA ordering minus its interleaving anomaly), in `core/src/commonMain/.../text/`, no
dependency.

- **Why own code:** `core` runs on JVM, Kotlin/Native (the server) and Wasm (web). No maintained Kotlin
  Multiplatform text CRDT exists. Yjs/Yrs or Automerge would need three bindings (JS on web, JNI on the JVM, a
  C library on native), a second serialization format and a large dependency on the server, against the
  "minimal attack surface" rule in VISION §6.
- **Why Fugue:** proven convergence and **maximal non-interleaving**: two people typing at the same spot get two
  readable runs, never "HWeolrllod". RGA interleaves backwards inserts; Logoot/LSEQ interleave and grow ids.
- **Size:** about 1,000–1,500 lines with run-length encoding, plus tests. The server being the total orderer does not
  make the CRDT unnecessary (offline replicas still edit concurrently), but it does mean **causal delivery is free**:
  a device only ever references characters it has seen, and everything it has seen was committed before its own
  operation, so origins always exist when the server applies it (§2.4).

*Alternatives:* Yjs-compatible encoding through bindings (rejected above); server-side operational transformation
with central rebase, like ProseMirror's collab module (rejected in operations.md §3: offline divergence needs a
CRDT anyway); per-block last-write-wins as today (what RTC replaces).

### 2.2 Model

Per block, a `BlockText` state:

- **Items** in document order, run-length encoded: `Run(replica, clock, length, originLeft, originRight, content | deletedLength)`.
  A character's id is `(replica, clock + offset)`.
- **Replicas** are listed once per state (`replicas: List<DeviceId>`, items refer to them by index), so ids stay
  small. The device id is the existing per-install `DeviceId`.
- **Deleted characters keep their id and drop their content** (tombstones with a length only), like Yjs's GC: a
  deleted paragraph costs a few bytes.
- **Materialized text** is the concatenation of live runs. The block row keeps `text` as today, so search, export,
  formulas, MCP, footprints and the server's access index read it unchanged.
- **Encoding:** a compact binary format (varints), base64 in JSON. Strictly validated on decode (lengths, indices,
  replica table bounds, total size); a malformed state or delta is rejected, never partially applied.

### 2.3 Operations

New change kind **`block.textDelta(blockId, delta)`**, where `delta` is
`{seed?, inserts: [{id, originLeft?, originRight?, text}], deletes: [{replica, clock, length}]}`.

- Integration is **idempotent and commutative**: an insert whose id exists is skipped, a delete of an already deleted
  range is skipped.
- Validation like `block.editText`: the text rules of `requireText` (no control characters but `\n` `\t`), the
  100,000-character limit on the **result**, and a state-size limit (§7).
- **Footprint:** Edit on the block's page plus references in the **inserted** text (same as `block.editText`).
- **Relayable** (A29): yes, it touches only the block's page.
- **Text version:** a confirmed apply still bumps `textVersion` and sets `textDeviceId`, so everything that watches
  versions keeps working.

### 2.4 Plain blocks, seeding, and `block.editText`

Existing blocks have no CRDT state. **No migration rewrites them.** Instead:

- **Deterministic seeding:** a block without state at confirmed `(text T, textVersion v)` has the implicit state
  `seed(T, v)`: one run of replica `seed`, clocks `v·2³² + 0 … len(T)−1`. Every replica that knows `(T, v)` derives the
  identical ids, so no one has to "convert" a block first, and two devices that start typing in the same old block
  offline agree. Version 0 (a create not confirmed yet, only ever local) seeds as 1, the version the server's confirmed
  create gets, so typing into a new block before sync names the server's ids (hardening, §9).
- A delta made against a seed carries `seed = v`. If the block is still plain at `v`, or already has a state that
  contains `seed@v`, it integrates. Otherwise the delta is **stale** (only possible if a plain edit advanced the block,
  which no OPS-21 writer does; see the next point) and is rejected with its full resulting text kept for recovery.
- **`block.editText` stays valid forever** (MCP write tools, table cell typing, "Undo anyway", imports, old code
  paths): `applyOperation` turns it into a delta by a **deterministic character diff** (common prefix/suffix, then
  Myers on the middle) against the current text when `baseTextVersion` is current. With a stale base the existing
  conflict-copy rule applies unchanged. So full-text writers and CRDT writers can't corrupt each other.
- **The client rule (built with R2):** the page editor's own full-text writes never reach the server as
  `block.editText`. A device's diff picks ids where it applies, and the server's state can differ from the device's
  (someone else's edit in between), so a later delta of the device could name a character that means something else
  on the server (misplaced text, even a split surrogate pair). The device's writer (`LocalTextWrites`, storage's
  `LocalOperationWriter`) therefore diffs each editor `block.editText` against its local optimistic state with the
  device's **own** replica and writes the `block.textDelta`: the server integrates exactly those ids and concurrent
  edits merge. A stale one (made on an older text than another device's newer one the device already has) becomes the
  same delta plus the conflict copy the server would have made, in the same operation. Only the editor asks for this
  (`fullTextAsDeltas`): it coordinates its in-memory replica with the store, so the writer's ids can't collide with
  ids it has not written yet. Other local writers (`DatabaseEngine`, …) and server-side writers (MCP,
  `formula.rewrite`, `database.set` on the server) keep the diff of the `~diff` replica.

### 2.5 Conflict copies

- `block.textDelta` never produces a conflict copy: concurrent edits merge.
- `block.editText` with a stale base still does (§2.4).
- **Labels name the author (decided by the user 2026-11-28):** every copy reads `⚠ Conflict copy from Anna: …` (a
  fenced, atomic or table copy: the label paragraph `⚠ Conflict copy from Anna:`; a value copy: the property
  `⚠ Conflict copy from Anna: <name>`). **Anna is the author of the text inside the copy** (readers take the label
  as "this text is Anna's"; corrected the same day from "whoever's edit caused it"): a stale `block.editText`'s copy
  names the block's last text writer before the overwrite (`textDeviceId`), a value copy the overwritten value's
  writer, a copy of text typed into a deleted block the typist (the operation's own author), a copy of unseen text on
  delete the typists of the unseen characters (their replicas, a `~diff` replica counted as its device:
  `unseenTextAuthorsOf`; several are joined "Anna, Ben"; if any of them can't be named, no name). The text is stored
  once for everyone, so it is always the author's display name, never per-viewer wording ("you", "your other
  device"). Names: an account's display name, an agent's name, a link guest's "Visitor" or "Lukas (visitor)"
  (G-SH4). The name is put on one line and cut at 60 characters (`conflictCopyPrefix`). **No guessing:** where no
  name is known (local mode: no accounts; a local-only workspace; text the server itself wrote; a device the log no
  longer holds; the client rule's copies, see below) the copy keeps the unnamed form `⚠ Conflict copy: …` of before.
  **Both forms are copies**: anything that recognises copies uses `isConflictCopyText` (`CONFLICT_COPY_PREFIX` stays
  for old copies).
  - *Server:* the writer maps the text's device to the principal it pushed as: an in-memory map of every device that
    pushed since the start (with its session, for a link guest's typed name; `push(…, sessionId)`: HTTP
    `Principal.LinkHolder.sessionId`, socket the peer's `session:` key), else the newest `operations.author_id` of
    that device (a backward rowid scan; no schema change; after a restart a guest is "Visitor"). Then
    `SyncService.conflictAuthorNames` (a `ConflictAuthorNames` resolver; hosted mode `hostedConflictAuthorNames(accounts)`,
    set when a workspace opens; local mode `NONE`) gives the name. Asked only when an operation makes a copy.
  - *Client:* the client rule's copy (§2.4) holds another device's text, and a device can't name another device's
    person, so it is **unnamed**. Tests: `TrashAndConflictTest`, `UnseenDeleteCopyTest`, `ConflictCopyAuthorTest`
    (value copy, the log after a restart), `ConflictCopyNamesTest` (hosted: an account, a link guest's typed name).
- **Typing into a block someone else just deleted or merged away (proposed):** a delta that **inserts** text into a
  block deleted by another device gets a conflict copy of the inserted text, placed after the block it was merged into
  (or after the deleted block's position), labelled with the author. Today such text silently sits in the trash,
  which breaks "nothing is ever silently lost" once two people edit live.
- **Deleting text you haven't seen** (the other order; built 2026-11-24, closes the R2 hardening "Known gap"): a
  `block.delete` carries `seen`, **the character ids the block's text state held at the deleter**, per replica as
  merged clock ranges (`{replica, ranges: [start, length, …]}`, visible and deleted characters, `BlockText.seenRanges`).
  Every device's writer adds it to every delete from its local optimistic state (`LocalTextWrites.withSeenRanges`), also
  for a block already deleted locally, which someone may have restored and typed into. When the delete applies, the
  server appends a conflict copy of the block's visible characters outside those ranges, in document order
  (`unseenTextCopyOf`, pure in core; the deleter's own device and `~diff` replicas count as seen; blank text isn't
  copied), with the same machinery, placement and label as the copy above, in the same server operation. Covers
  Backspace-merge, block delete, cross-block delete, cut and redo of a delete. A delete without `seen` behaves as
  before; the restore of an undo brings the block back and the copy stays. Limits: 256 replicas, 4,096 ranges (a
  device with more sends `[]`, "saw nothing": a spare copy, never a loss). **Why ranges, not a vector** of one highest
  clock per replica (built first): the live relay is best effort, so a device can hold a replica's later characters
  without an earlier insert it missed while its socket was down; the live-mode fuzz caught a vector claiming such text
  as seen (it would have gone to the trash). Ranges say exactly what the device had.

### 2.6 Known limitation: splits and merges

Blocks are separate rows, so **Enter** is "delete the tail from block A, create block B with that text". A character
someone else types into the tail at the same moment stays in block A (anchored to the deleted characters), right at
A's end, instead of moving to B. With live editing both people see it at once and can fix it; offline it is rare.
A proper fix (a `block.split` kind that moves character ids between blocks) is possible later without a format break
**(proposed: accept for now)**. This matches what Notion does.

**Closed by R5.4 (OPS 25, rtc-r5.md §5, "Built: R5.4"):** an OPS-25 editor writes Enter as `block.split` and Backspace /
Delete merges as `block.merge`, which move the characters with their ids; the server routes typing that names the moved
characters to the block they went to (`text_moves`), so text typed into the tail during someone's Enter ends up in the
second block, and two people merging the same block no longer append it twice (`concurrentMergeDuplicates` is a failure
in the editor fuzz now). OPS-21 to OPS-24 apps keep splitting by delete + create, with this limitation for their own
splits; their deltas naming moved characters are routed too.

## 3. Client storage and sync

- **Schema:** `blocks.text_state BLOB NULL` (client migration 16, server workspace schema 18, `SharedSchema`, fixtures
  for both). `Block` gains `textState: String? = null` (base64), so an older client ignores it.
- **Feed rows are joined, not overwritten**, for blocks that have a state: the row from the feed is merged into the
  local confirmed state (union of items and tombstones). A row is a superset of anything the server ever relayed, so
  the join can never lose a live delta that arrived before the feed did. Epoch resets (§7) replace instead.
- **Rebase** (unwind pending, apply rows, re-apply pending) works unchanged: re-applying a pending delta on a newer
  state is exactly what the CRDT is for. `RebaseTest` gets delta cases.
- **OPS_VERSION 21** (approved as 17; master used 17–20 meanwhile). Every OPS bump blocks older clients completely (`FeedTooNew` / 426). The web app is served by
  the server and is always current; **installed desktop and Android apps must update** before they sync with an R2
  server **(proposed: accept; reinstall the desktop app as part of the release)**. To stop future additive changes
  from forcing this again, R2 also adds `feedCompatibleSince` to the feed header: newer clients only refuse a feed
  whose *compatible-since* version is above theirs.

## 4. Live path (R3)

### 4.1 Socket messages (additions to SocketProtocol, accounts.md A27)

| Direction | Message | Meaning |
|---|---|---|
| client → server | `{"hello":{"opsVersion":21,"live":true}}` | first message after auth; the socket now has a version handshake |
| client → server | `{"op":{"workspaceId", "operations":[…]}}` | push outbox operations (any kind; the socket is just a faster POST; built as a batch, see "Built: R3") |
| server → client | `{"ack":{"workspaceId","results":[…]}}` | `Accepted` / `Duplicate` / `Rejected` per operation, same as the HTTP push (or `error`) |
| server → client | `{"live":{"workspaceId","pageId","operation"}}` | a committed relayable operation on a page this socket has open |
| server → client | `{"liveOff":{}}` | live relay is switched off (kill switch); the client falls back silently |

- **Same pipeline as the HTTP push:** `{"op"}` goes through the same DoS limits, quota check, footprint
  authorization and single writer. Nothing new is trusted.
- **Relay rule (A29):** after commit, an accepted operation whose kinds are all relayable and whose footprint touches
  only page P is sent to every *other* socket with P open, through that socket's `DeviceGate` at the new snapshot
  (a revoke stops the relay in the same commit). Other operations reach subscribers as a feed nudge, as today.
- **Order:** relay order is commit order, per workspace.
- **Rate limits:** a separate budget for `op` messages (proposed 30 per second per socket, 1,500 ops per minute per
  session for `block.textDelta`); the existing 20 per 10 s stays for control messages.

### 4.2 Client

- The outbox stays the durable record: an edit is written to SQLite first, then sent over the socket (or HTTP when
  there is no socket). Nothing in the editing path waits for the server (offline-first rule).
- A received `live` operation is applied to the local state like a feed row (a join for text), inside the writer's
  rebase so pending operations stay on top. The editor gets it through the existing `StoreEvent` stream.
- **Feed cycles are coalesced while live:** commits that the socket already relayed in full don't trigger an
  immediate feed cycle; the server sends a lazy nudge after 2 s of quiet so the cursor advances and the outbox gets
  confirmed. Today every commit causes push + GET + rebase on every viewer, which would be too heavy per keystroke.
- **Adaptive batching:** the editor emits a delta every **100 ms** while someone else has the page open (presence
  already knows), and keeps the 500 ms debounce otherwise, so solo editing writes no more operations than today.
  Undo grouping is independent of either.

### 4.3 Editor (the riskiest part)

Today a remote change into the focused block replaces the whole field and keeps the caret at the same numeric
offset; pending local typing hides remote text until a conflict copy appears (`PageEditorState.reloadFromStore`).

R2/R3 change this:

- The active block keeps an in-memory `BlockText` replica. A local edit (from the `TextFieldState` change list)
  becomes CRDT ops at once; the debounce only decides when they are emitted.
- A remote delta is integrated into the same replica, and the field is patched with **minimal range edits**
  (`replace(start, end, text)` per changed range). The local selection is **mapped through the change** (an insert
  before the caret moves it right), never kept at its old number.
- **IME composition** (spike R0, 2026-11-24, branch `rtc-r0-spike`): in Compose 1.13 **any** programmatic edit,
  even a selection-only one, commits an active composition. Desktop can then duplicate text through an IME event in
  the gap, web overwrites the wrong characters and inserts the composed text twice, and Android restarts the keyboard.
  There is no public API to restore a composition range. So:
  - while `blockField.composition != null`, remote deltas are integrated into the block's CRDT replica at once (so
    local ops made meanwhile stay valid) but **not written into the field**. When `snapshotFlow { composition }`
    turns null, the field is patched once. No timeout forces an edit into a live composition; leaving the block or
    losing focus ends it.
  - selection-only refreshes (today's `refreshActiveField`) are skipped while composing too.
  - the patch is one `blockField.edit { replace(…) back to front; selection = mapped }`, with the selection always
    set from CRDT ids. Compose's automatic adjustment pushes a caret right on an insert exactly at it and drops the
    selection direction.
  - programmatic edits land in the field's own undo history: clear it after each remote patch (Hiki's undo is the
    real one).
- **Platform input** (found in the browser, 2026-11-24): Compose's skiko input session applies every batch of
  platform edit commands as `replace(0, length, newText)` (`TextInputSession.skiko.kt`, `onEditCommand`), and
  `TextFieldBuffer`'s change list keeps that range. Every web keystroke (`NativeInputEventsProcessor`: `insertText`,
  Backspace, IME) and every desktop AWT input-method event (`DesktopPlatformInput.replaceInputMethodText`) takes that
  path; desktop `KEY_TYPED` does not (`replaceSelectedText`). Taken as reported, one keystroke became a delta deleting
  and re-inserting the whole block: remote carets jumped to the start, concurrent typing duplicated the block, a
  concurrent delete came back. `MinimalFieldChanges` trims each reported change to what differs (the caret after the
  edit picks the side between equal neighbours), so the change list always yields minimal ops. With no replica yet
  (nothing typed since activation) a remote patch maps the caret through the block's last loaded state too.
- Inactive blocks just re-render from the store, as today.
- Tables re-render their Markdown per cell edit, so they keep writing `block.editText`; the device's writer turns it
  into a delta of the device's own ids (§2.4, the client rule): concurrent edits to different cells merge; the same
  cell merges by characters.

**Built (editor, R2, 2026-11-24; integrated with the backend on `claude/rtc-implementation-2a28b5`):**
`PageEditorState` keeps the active block's `BlockText` replica (`TextReplica`: what the field shows, remote edits held
back during a composition, unemitted local ops). User input becomes ops at once from the field's own change list
(`TextFieldBuffer.changes`, recorded in `blockInputTransformation`, so typing between two equal characters is
anchored where it was typed); a field change that the recorded edits don't explain (a programmatic replacement) falls
back to a diff. The debounce only decides when the accumulated `block.textDelta` is written. `reloadFromStore`
integrates unemitted ops into the store's fresh state (re-diffed if their ids are lost and they were made on the
stored text; otherwise the old rule: local text on its old version, whose write then carries the conflict copy),
patches the field with `RemoteTextPatch` (id-based hunks, selection mapped by ids) and clears the field's undo
history; with a composition active it holds the patch back until `composition` turns null or a command needs it.
`BlockTextSource` reads the stored state (`BlockTexts.stateOf`: `textState`, or the seed of a plain block). **No
replica is built on a local copy of a row:** every block the editor submits is "unloaded" until the next reload (and
every block during an undo or redo), because its entry in `blocks` keeps an old `textState`/`textVersion` while the
store already holds this device's newer ids; a replica built there would reuse clocks or seed wrong ids. Commands,
full-text typing and the menus keep writing `block.editText`; the editor's store asks the writer for the client rule
(`enqueue(…, fullTextAsDeltas = true)`). Text undo is the backend's selective undo: undoing my typing after another
device typed in the block reverts only mine, without "Undo anyway?".

### 4.4 Undo

- For text in CRDT blocks, undo is **selective: it reverts only your own changes**. Undoing an insert deletes those
  character ids; undoing a delete re-inserts the text at the same anchors. Someone else's edits in between are kept,
  so the "Changed on another device. Undo anyway?" dialog no longer appears for text (it stays for structure: moves,
  deletes, titles, properties) **(proposed)**.
- Typing groups (1 s) and per-page stacks are unchanged.

## 5. Carets and selections (R4)

- `presence` gains an optional `caret: {blockId, anchor, focus}` where anchor and focus are **character ids** with a
  side (before or after), not offsets, so a caret stays correct while others type. Throttled to 10 per second,
  conflated, never persisted, same privacy gate as presence (A28: only viewers who can see the page now; hiding
  yourself hides your caret too).
- **UI (needs a mockup, §10):** a 2 dp caret in the person's presence colour with a small name flag, and their
  selection as a tint of that colour; drawn per block through `EditorGeometry` (layout offsets already map raw text to
  shown text). Shown in inactive blocks too.
- **Built (R4, 2026-11-24, branch `rtc-r4-carets`; UI spec [ui-rtc-carets.md](ui-rtc-carets.md), approved).** Wire:
  `SocketPresence.caret` = `SocketCaret {blockId, anchor, focus, anchorBlockId?, typing}`, each end a
  `SocketCharRef {id: "<replica>@<clock>" | null (block start), side: "before" | "after"}`; the server relays
  `{"carets":{"workspaceId","pageId","carets":[PresenceCaret {viewerId, sessionId, …}]}}`, a message of its own so a
  caret change goes out within `CaretTiming.RELAY_INTERVAL_MILLIS` (100 ms) while the viewer list keeps its 1 s flush;
  names and colours come only from the presence list (`viewerId` = `PresenceViewer.id`; `sessionId` random per socket).
  `PresenceRegistry` keeps the caret on the socket's announcement (memory only), sends it through the recipient's
  `DeviceGate.carets` under the presence rules, re-checks every page each second. Client: `SyncSocketHub.reportCaret`
  (only on the announced page, 10/s conflated, outside the control pace), `caretsOf`. Server budget:
  `SocketLimits.CARET_BURST` (30 per 2 s) per socket before frames count against the 20/10 s limit. The sender skips
  its own characters not written yet (the caret sits where they will appear for others) and uses `before` at the
  start of a visual line. Additions to the spec's wire form: `anchorBlockId` (selections across blocks, editor.md §4)
  and `typing` (for "Typing in …" and the announcement).

### Multiple tabs (web, 2026-11-27)

The web app runs in up to **4 tabs** of one origin at once (docs/operations.md §5.4, branch `web-multi-tab`). Each tab
takes a **tab slot**: a Web Lock and its own OPFS SAH pool, hence its own database per workspace with its own device
id, outbox, cursor and replica, and its own socket. To RTC a tab is just **another device of the same user**: edits in
one tab reach the others through the live path (`{"op"}` → server → `{"live"}`) and the feed, exactly as between a
laptop and a phone; nothing tab-specific exists on the wire or the server. Consequences:
- **Presence and carets (A28) are unchanged:** the server's gate never sends a user their own sessions, so the user's
  other tabs are left out of the facepile and carets, as their other devices are.
- **Undo** is per tab (per session), as per device.
- A new slot's database syncs the workspace from scratch on first open; slot 1 keeps the single-tab database.
- The fifth tab sees "Hiki is open in 4 tabs" with **Use here** (takes over slot 1).

## 6. Security

- Every inbound `op` is authorized exactly like an HTTP push (A19); nothing is authorized once per socket.
  **Including the session** (2026-11-28): before every message that acts (`op`, presence and carets, `subscribe`,
  `open`) the socket reads its session's row (`SessionService.isCurrentlyValid`: not revoked, not expired, user
  active; a link session through `ShareLinks.isLive`), uncached, so a revocation by the CLI, expiry or a disabled user
  refuses the very next message (`ack` `sessionRevoked`, then `{"session":"revoked"}` and the close), not up to 60 s
  later. Once told to close, a socket acts on nothing more, not even messages already received behind the close, and
  gets nothing more. The 60 s re-check stays for sockets that send nothing. Test:
  `RevocationLeakTest.everySocketMessageIsAuthorizedAgainstTheSessionAsItIsNow`.
- Relay goes through `DeviceGate` per recipient at the commit's snapshot; leak tests extend `PresenceLeakTest` and
  `CanaryLeakTest` with live operations (a link guest, a page outside the link, revocation mid-typing, a blocked
  person).
- The CRDT decoder is a parser of untrusted input: strict bounds, no recursion on input depth, fuzzed (§8).
- State-size and replica-count limits stop a client from bloating a block (§7).

## 7. Limits, size, compaction

- **Per block:** text ≤ 100,000 characters (unchanged); state ≤ 4× the text plus 64 KB; at most 256 replicas.
- **Epoch reset (R5.2, built; [rtc-r5.md](rtc-r5.md) §3 and "Built: R5.2"):** when a write would grow a state past its
  limit, the server applies it and writes a fresh seed (`block.reseed`, new epoch) in the same commit; idle blocks over
  a soft threshold are reset by the hourly job. A pending offline delta against the old epoch is **translated** by the
  server through a 90-day archive (`text_epochs`), not turned into a conflict copy (only after 90 days).
- **Operation log:** live typing writes about 10 operations per second per typist into the server log (100 ms
  batches). Log pruning/compaction in R5, measured on the VPS first (A29 target: 500 small operations per second per
  workspace).

## 8. Testing (what makes this safe)

| Layer | Tests |
|---|---|
| CRDT (core) | convergence fuzz: N replicas, random inserts/deletes, random delivery order with duplicates, all must equal; against a reference list model; idempotence; non-interleaving; encode/decode round trip; decoder fuzz with malformed bytes |
| Apply (core) | `block.textDelta` limits, seeding, `editText` → diff delta, conflict copy for typing into a deleted block; `FootprintTest`, `FootprintFuzzTest`, `OperationPropertyTest` with deltas in `RandomChanges` |
| Storage | `RebaseTest` with deltas; feed join; migration 16 test |
| Server | `ConvergenceSimulationTest` with a delta bucket and a CRDT-aware lost-text check (every inserted character is present unless deleted by someone who had seen it); schema 18 fixture; live relay tests; leak tests (§6); rate limits |
| Editor | remote delta into the focused block keeps the caret in place relative to the text; pending local typing plus remote typing merge without a conflict copy; IME composition test; `MultiEditorFuzzTest`: 3–6 editors on their own stores through a real server (§9, "R2 hardening") |
| End to end | two `SyncClient`s through the hosted server: latency p50/p95, kill switch on/off mid-session, socket drop mid-typing |

Usual budget: 200 seeds per step, 5,000 before each deploy.

## 9. Build order and rollout

| Phase | Contents | Ships to production? |
|---|---|---|
| **R0** | Spike (throwaway): Compose 1.13 `TextFieldState` programmatic edits during IME composition on web, desktop, Android; caret mapping prototype | no |
| **R1** | `core/text`: Fugue `BlockText`, encoding, property tests. No behaviour change | with R2 |
| **R2** | `block.textDelta`, `text_state` column, seeding, `editText` diff, deleted-block conflict copy, OPS 21 + `feedCompatibleSince`, feed join, rebase, editor emits deltas (still 500 ms), selective text undo, simulation | **yes → soak** |
| **R3** | socket `hello`/`op`/`ack`/`live`, relay with gate, coalesced feed, adaptive 100 ms batching, remote deltas into the focused field, kill switch, leak tests | **yes → soak** |
| **R4** | carets and selections (mockup first) | yes |
| **R5** | epoch reset, op-log compaction, metrics, maybe `block.split` and live titles | later |

R1 and the R0 spike can run in parallel with the R4 mockup.

**R5 design:** [rtc-r5.md](rtc-r5.md) (approved 2026-11-28; R5.0, R5.1 and R5.2 built): epoch reset as a reseed with translation of
old-epoch deltas through a 90-day archive (replaces §7's conflict copy), per-kind log retention (typing 7 days),
`block.split`/`block.merge` moving character ids (closes §2.6 and the concurrent-merge duplicates; comment anchors
follow by id), live titles (`page.titleDelta`), build order R5.0–R5.4.

### Built: R2 backend (2026-11-24, branch `rtc-r2-backend`)

Core, storage and server; the editor half is a separate branch.

- **`block.textDelta`** (`Change.BlockTextDelta(blockId, delta)`, OPS 21; built as 17): apply in `core/…/operations/TextApply.kt`
  (`BlockTexts`): decode `Block.textState` or seed `(text, textVersion)`, require every inserted id to use the
  operation's device, text rules per insert, then the result's 100,000 characters, ≤ 256 replicas and state ≤ 4 × text
  + 64 KB (binary bytes of `TextCodec.encode`). A delta that changes nothing writes nothing. Never throws.
- **Every other text write to an existing block** (`block.editText` current or stale, `database.set`,
  `formula.rewrite`, `view.renameSharedField`) applies as the deterministic diff (`diffToDelta`), so the stored state
  always materializes to the text and other devices' deltas keep merging. Diff writes use the replica
  `<deviceId>~diff`, never the device's own (see the clock-reuse invariant below). A stored state that can't be read
  (never expected) is dropped by a diff write: the block becomes plain again. A stale `block.editText` still gets the
  conflict copy, unchanged.
- **Diff on code points:** `TextDiff` runs Myers on code points, so a hunk never splits a surrogate pair (emoji fuzz
  test).
- **Clock-reuse invariant** (superseded by the device's clock counter, "R2 hardening" below): a device's deltas pick the next clock from its local optimistic state, which holds every
  pending delta (the outbox is re-applied on each rebase); `RebaseTest.aDeviceNeverReusesAClockAcrossARebase`. Diff
  writes pick ids where they apply (device and server may differ); the separate `~diff` replica keeps those from ever
  colliding with a later delta's ids. Remaining edge: a delta whose origin is a diff character the device wrote and
  the server placed differently integrates next to that character on the server (never lost, but it can land inside
  an emoji's surrogate pair, which the server's SQLite stores as `?`). Closed for the editor by the client rule
  (§2.4): it writes no `~diff` characters of its own. Full-text writers outside the editor don't write typed blocks;
  the simulation models that (`pendingDiffBlocks`: no typing on the device's own unconfirmed diff characters). As a
  last guard the writer gives a delta that reuses one of the device's clocks fresh ids (`LocalTextWrites`).
- **Selective text undo:** the inverse of a delta is a *template* (`TextUndo`): delete its own inserted ids, re-type
  the visible text it deleted after its tombstone anchor (placeholder replica `undo`). `TextUndo.resolve` gives it the
  device's fresh ids at undo time, in `LocalOperationWriter.submit` and in the `planUndo` dry run; apply rejects an
  unresolved template. Precondition `Always`, so no "Undo anyway" for deltas. `block.editText` keeps its
  `BlockTextIs` inverse. Known limit: undoing a delta after a full-text write to the same block restores the text but
  may place it differently (its anchors are tombstones the full-text write passed).
- **Typing into a deleted block** (§2.5): the server appends a conflict copy (`⚠ Conflict copy from <typist>: ` + the
  typed characters still visible) after the block, whoever deleted it (the row doesn't record who). Labelled with the
  typist's name, the text's author, since 2026-11-28 (§2.5, "Labels").
- **Storage:** `blocks.text_state TEXT` (base64, the JSON form; not a BLOB) in client migration 16, server workspace
  schema 18, `SharedSchema.createBlocks`, `RowSql`, `snapshot_blocks`; server fixture `server18-accounts10` holds a block
  with a state. Feed rows **overwrite** as before (the join comes with R3).
- **Versions:** OPS 21; the feed header's `feedCompatibleSince` is 21 (`CoreProtocol.FEED_COMPATIBLE_SINCE`), and a
  client refuses a feed only if it is above its own OPS (a header without it: `serverOpsVersion`). `/health` keeps
  `minOpsVersion` 14: OPS-20 apps sync nothing (their feed check sees 21 → "Update Hiki"). (Built as 17/16/15; renumbered
  on merging master, see "Built: merged onto master".)
- **Tests:** `TextDeltaApplyTest`, `TextDiffTest`, `FootprintTest` cases, `RandomChanges` delta bucket in the property
  and footprint fuzz tests, `RebaseTest` delta cases, `MigrationTest` 15 → 16, `SyncRoutesTest`, `SyncClientTest`
  (compatible feed), and `ConvergenceSimulationTest` with deltas and the CRDT-aware lost-text check: no logged insert
  reuses an id, every typed character arrives with its content, and one vanishes only by a delta naming its id or a
  full-text write (whose uninformed overwrites still need a copy); typing into a deleted block needs a copy.

### Built: R2 integrated (2026-11-24, branch `claude/rtc-implementation-2a28b5`)

Backend and editor halves merged; the `BlockTextSource` seam reads the stored state and writes `block.textDelta`
(no TEMPORARY parts left). Additions: the client rule (§2.4) with the client-made conflict copy for stale editor
writes, the "unloaded rows" rule and the field change lists (§4.3), the clock-reuse guard. Tests:
`LocalTextWritesTest`; `SyncClientTest.anEditorFullTextWriteMergesWithConcurrentTypingAndLaterTypingKeepsItsPlace`
(bold toggle on one device, typing on another, then typing next to the bold markers: merged in place; without the
rule the server made a conflict copy); `ConvergenceSimulationTest` writes half the operations as the editor does
(`editorFullTextDeltas`); `PageEditorStateTest` typing as deltas, typing between two equal characters through the
field's input transformation, selective undo after another device typed (rows from a simulated other device).
Deviation: the rule is opt-in for the editor's writes, not every local `block.editText` (see §2.4).

### Built: R3 live path (2026-11-24, branch `rtc-r3-live`)

- **Protocol** (core `SocketProtocol.kt`, `LiveProtocol`): `{"hello":{"opsVersion","live"}}` first after auth (the hub's
  `askForLive`, default on: an app only syncs with a server at least as new), answered `{"hello":{"live":bool}}`;
  `{"op":{"workspaceId","operations":[…]}}` is a **batch** (deviation from the one-operation row in §4.1: one round trip
  for a burst; same limit of 100 as the HTTP push), answered by one `{"ack":{"workspaceId","results"}}` in order, or
  `{"ack":{…,"error","retryAfterSeconds"?}}` with nothing applied; `{"live":{"workspaceId","pageId","operation"}}`;
  `{"liveOff":{}}`, and `{"hello":{"live":true}}` again when an admin switches it back on. Op frames ≤ 60,000 bytes
  (the server reads 64 KiB frames); bigger batches go over HTTP.
- **Server.** `PushAdmission` is the HTTP push's checks (count, link holder's budget, session budget, quota), now shared
  by `handlePush` and the socket; then `SyncService.push(…, originSocketId)` (the writer authorizes per change, A19).
  Op frames have their own budget (30 a second per socket, more closes it); batches of only `block.textDelta` take the
  session's **live text budget** (`HIKI_LIMIT_LIVE_TEXT_OPERATIONS_PER_MINUTE`, 1,500) instead of the push budget (600),
  for signed-in users and link guests alike (a link guest's anonymous budget of 120 a minute would stop live typing).
- **Relay rule** (`LiveRelayRule`, A29 confirmed against the footprint code): every change kind in
  `block.textDelta`/`create`/`delete`/`restore`/`move`, every footprint need a page need on one page P (a delta that adds
  a schema or saved-view reference is not relayed), every written row a block of P before and after with P's feed
  scope, and nothing appended for it (no conflict copy, no follow-up). **`block.editText` is not relayable** (deviation
  from A29's list): it applies as a diff whose ids depend on the state where it applies, and a client applying it to
  its own confirmed state could pick other ids than the server, which the feed join would then duplicate. The editor
  sends deltas anyway (§2.4).
- **Relay** (`SyncSockets.relay`, the writer's `LiveRelayHook`): on the writer right after `publishSnapshot` sets the
  commit's snapshot and before the notifier, so order is commit order and every recipient's `DeviceGate.liveOperation`
  runs at that snapshot (a revoke, block or group removal in the same commit stops it). Recipients: sockets with the
  page subscription that said `hello` with live, never the origin socket; subscribers are read from an immutable copy of
  the page registry (no suspension on the writer). Operations over 256 K characters of JSON aren't relayed.
- **Lazy nudges** (`FeedNotifier.Decision.Lazy`): a scope only live operations touched, held by a socket (received or
  pushed), doesn't nudge it at once; its nudge job sends one after 2 s without such commits, at the latest 10 s after
  the first (so steady typing still confirms outboxes and advances cursors). Anything else nudges as before.
- **Kill switch** (`LiveSwitch`): `HIKI_RTC_LIVE=off` or `server_settings` `rtc.liveEditing` (/admin → About this server →
  "Live editing", audited `settings.changed`, Undo). Off: `hello` answers false, no relay, live sockets get `liveOff`;
  `op` still works as a push (the simpler safe choice); nudges are immediate.
- **Client** (storage): `SyncSocketHub.live`, `pushOperations` (acks matched per workspace in order; a timeout, drop,
  `liveOff` or `invalidMessage` answers null), `liveOperations` (only for pages open here). `SyncTransport` gained
  defaults `live`/`pushLive`/`liveOperations`. `SyncClient`: while live a local commit pushes at once over the socket
  (`runLivePusher`, under the cycle's mutex: never both in flight); anything the socket can't take requests the normal
  cycle. Pushes start after the highest answered device sequence (`acknowledgedThrough`, reset on out-of-order, blocked,
  adopt, a reordered outbox), so lazy feed cycles don't resend live-pushed operations. Live operations of other devices
  are applied in a rebase (`LiveIntegration.applyLive`, a confirmed apply: text versions count up as on the server);
  one that doesn't apply is retried with my own acknowledged deltas of its blocks first (typing right after my
  unconfirmed text), else dropped (the feed brings it). The **feed join** (`LiveJournal`): live deltas are numbered by
  arrival; a feed's rows get the deltas that arrived after it was requested re-integrated (text version the larger);
  entries up to the request are forgotten after integration. Other fields of such an older row win until the next feed.
- **Seed fix** (`BlockTexts.seedVersionOf`): a plain block seeds as version max(v, 1). A block whose create isn't
  confirmed is at 0 on its device and 1 on the server; typing into it before the feed confirms the create (Enter, then
  typing, with the lazy feed the normal case) was refused as stale.
- **Editor**: `PageEditorState.othersPresent` (from `SessionSync.viewersOf` through `PageEditing.othersPresentSource`,
  set by `AppShell`): typing is written every 100 ms while it goes on (a throttle), else after 500 ms idle. The editor
  reloads only for rebases that may concern its page (`HikiEditorStore.mayConcern`: not for rebases that wrote only
  blocks of other pages), conflated.
- **Tests:** `LiveRelayLeakTest` (hosted: relay to other live viewers only, never the sender or a socket without hello;
  a link guest, a page outside the link, revocation mid-typing, a blocked member, group removal, link revocation; the
  canary oracle; kill switch at runtime with `liveOff`/`hello`; lazy nudge; op budget), `LiveRelayRuleTest` (writer
  candidates and commit order, live text budget, switch), `LiveEditingEndToEndTest` (two client stacks on the hosted
  server: **latency p50 31 ms, p95 40 ms** locally over 40 keystrokes; concurrent typing merges; socket drop
  mid-typing; kill switch mid-session; devices and server converge with empty outboxes), `LiveIntegrationTest`
  (before-images keep live text, feed join, typing after my acknowledged text, typing into an unconfirmed block),
  `SyncSocketHubLiveTest`, `PageEditorStateTest` (100 ms batching, page-filtered rebases).

### Built: R2 hardening (2026-11-24, branch `rtc-hardening`)

The R2 soak a single-user server can't give, replaced by tests with many people, and what they found.

- **Clock allocation:** every text id of a device comes from **one monotonic counter** (`DeviceTextClocks`, core
  `text/TextClocks.kt`), owned by the writer (`LocalOperationWriter.textClocks`) and shared with the editor
  (`EditorStore.textClocks`). The editor's replica allocates from it at once while typing; the writer allocates inside
  its transaction (the client rule's diffs, undo re-inserts, the reuse guard). An allocation is at or above both the
  counter and the block state's next clock and moves the counter past it, so two allocations never overlap: no reuse
  by construction, even with two editors on one store or a writer allocating while the editor holds unwritten ids. The
  counter is persisted with every commit as the `device` key `next_text_clock` and moved past every id of the device an
  operation writes, so a rejected operation's ids (gone from every state) aren't handed out after a restart either.
  **No migration:** `device` is a key-value table; absent means 0, and allocation never goes below a block's own next
  clock. Server diffs keep `~diff` (`TextClocks.PerState`). The reuse guard stays as a backstop (the fuzz fails if it
  ever fires). Tests: `TextClocksTest`, `TextClockAllocationTest` (two replicas on one stored state, restart, writer ids
  vs. unwritten editor ids).
- **Surrogates: rejected, not repaired.** Apply refuses a text write that leaves more lone surrogates than the block
  had (`BlockTexts.addsUnpairedSurrogates`; deltas, diffs, `block.editText`), and `block.create` and titles with any
  (`requireText(wholeText)`). Counting instead of "none" keeps a block with old damage writable. Why not repair: apply
  must stay a pure function of state and operation, so every replica that integrates a delta (server, rebase, the R3
  relay, the feed join) gets the same result; moving an insert out of a pair would need ids or origins the author never
  sent. Correct clients never get there: the diff runs on code points, the editor widens field changes that touch the
  inside of a pair to whole code points (`CodePointHunks`, Compose reports "😀"→"😃" as a low-half replacement), and
  never places a selection end inside a pair. Two code-point edits merged in any order can't split a pair (a pair is
  inserted and deleted together, no one names its high half as an origin with the low half to its right), so a
  rejection is a bug, kept for recovery. Emoji fuzz: `SurrogateApplyTest` (3 devices, code-point edits in any order
  never rejected and never leave a lone half; adversarial split inserts and half deletes always rejected, block
  unchanged). Simulation seed 97 and its neighbours pass.
- **Multi-editor fuzz** (`app/…/editor/MultiEditorFuzzTest.kt`, support in `MultiEditorFuzzSupport.kt`): 3–6 real
  `PageEditorState`s, each on its own SQLite store and device with a real `SyncClient`, through a real in-process
  `SyncService`. Per round each participant places the caret or selects, types (emoji, ZWJ sequences, flags,
  combining marks, CJK), line breaks (in code blocks through the field), Ctrl+B/I, Enter, Backspace-merge, multi-block
  paste, deletes in and across blocks, indents, undo/redo ("anyway" on conflicts), deletes blocks, goes offline for
  2–6 rounds, restarts the app, and composes with a simulated IME (the R0 reflection) while remote edits arrive; 65 %
  of the work lands in one "hot" block per round. Everything client-side runs on one virtual-time scheduler (store
  writers too: `SqliteHikiStore.open(writerContext)`); server calls block, so a seed replays the same interleaving (ids
  are random UUIDs, so ties can differ). Invariants every round: no exception, no operation rejected locally or by the
  server, caret and selection inside the block and never inside a surrogate pair, without a composition the field
  equals the replica and the block and nothing is held back, a sync keeps a collapsed caret right after the same
  character id. At the end: every store holds exactly the server's pages and blocks (text and `textState`), every
  editor shows its store, and the server log replays to the server's state with the CRDT-aware lost-text check (as
  the simulation's) plus "no lone surrogate stored"; the clock-reuse backstop never fired. 100 seeds in `jvmTest`
  (≈ 6 min), `:app:editorFuzz` 2,000; `-Phiki.editorFuzz.seeds/firstSeed`. **Live mode:** `-Phiki.editorFuzz.live=true`, see
  "Built: live multi-editor fuzz".
- **Bugs the fuzz found, fixed, each with a regression test:**
  1. *Equal block keys crashed the editor.* Two people pressing Enter after the same block get the same key
     (`FractionalIndex.between` is deterministic); Enter, paste, "Add block above" or a drag between the two then threw
     "Keys out of order". `FractionalIndex.after/nAfter/at` skip equal keys (the new block goes after, or before, all
     of them); used by `BlockEditing`, `CompoundEdits`, the editor's database/insert/move paths. `EqualPositionsTest`.
  2. *Typing into a new block before its create was confirmed was refused by the server* (`StaleSeed(1, 0)`): locally
     the block is at text version 0, the server confirms the create at 1, and the implicit seed used the version. Enter
     then typing is the normal flow, so this lost typing on every sync race. A plain block at version 0 now seeds as
     version 1 (`BlockTexts.seedVersionOf`), exactly as the server will; a pure function of the row, so every replica
     agrees. `PendingBlockSeedTest`.
  3. *Undo's numeric caret could land inside an emoji* after someone else's edit shifted the text; Enter there cut the
     emoji in half (now refused by apply instead of stored as `?`). The editor snaps every selection end to code points
     (`setFieldContent`, `syncFromField`). `RtcHardeningRegressionTest`.
- **Measured** (100 seeds): ≈ 2,950 rounds, 450 participants, 45,000 typed characters tracked by id, 2,700 caret
  checks across syncs, 170 remote patches held back during a composition; conflict copies only for text typed into a
  block deleted elsewhere (§2.5) or the client rule's stale case, never for concurrent typing.
- **Known gap, closed (2026-11-24):** a block deleted (Backspace-merge, block delete, cross-block delete, cut) by
  someone who had **not received** text another person typed into it meanwhile took that text to the trash without a
  conflict copy. Now `block.delete` carries the ids the deleter's state held and the server copies the rest (§2.5,
  "Deleting text you haven't seen"). The fuzz's former counter is an invariant: every such character is in the copy, or
  the deleter had received it live first (then it was seen); anything else fails the run.

### Built: live multi-editor fuzz (2026-11-24, branch `claude/rtc-implementation-2a28b5`)

The R3/R4 soak with many people, in process (`-Phiki.editorFuzz.live=true`; `LiveFuzzSupport.kt`).

- **What is real:** every participant's client stack (store, writer, editor with 100 ms batching, `SyncClient` started
  with its live pusher, live integration and feed join, a real `SyncSocketHub` on virtual time), and on the server
  `SyncService.push` with the socket as origin and the writer's own relay candidates (`LiveRelayRule` after the real
  commit, commit order). **What is simulated** (`FuzzSocketServer`, since `SyncSockets`/`SocketConnection` need a Ktor
  WebSocket session): the server's frame handling (`hello`, `op` → push → `ack`, `open` → `opened`, `presence` with a
  caret → `carets`/`presence` at once, no 100 ms/1 s flush), the relay fan-out (the same rule as `SyncSockets.relay`;
  the owner's `DeviceGate` admits everything) and the kill switch. Not modelled: `PushAdmission` budgets, op and caret
  rate limits, lazy nudges (the fuzz runs feed cycles itself, less often for live participants).
- **Scenarios:** 3–10 participants, about three in four live and the rest HTTP-only (mixed); about half of all
  participants (both modes) type as the platform input session delivers keys on the web and to a desktop IME, one
  `replace(0, length, newText)` per keystroke (`typeAsPlatformInput`), the rest through the field's change list; a quarter of the runs
  with everyone in the same block; socket drops mid-typing (server side and the app's `dropConnection`), offline
  phases (socket refused), restarts (hub and sync restarted), kill switch flips mid-run (`liveOff`, `hello` again).
- **New invariants (both modes):** every remote caret a participant holds resolves through the editor's own mapping
  inside its block and never inside a surrogate pair, and at the end every one resolves; every editor `block.textDelta`
  for typing or an in-place command deletes only ids the user removed and inserts no more than typed (a whole-block
  replacement fails; the web build's bug); no insert repeats ≥ 24 characters (80 %) of text the block still shows
  (duplicated text); deletes of unseen typing as above.
- **Bugs found and fixed, each with a regression test:**
  1. *A `seen` clock vector lost text after a missed live delivery* (seed 21): see §2.5; the first build carried one
     highest clock per replica. `UnseenDeleteCopyTest.aMissedEarlierInsertIsCopiedThoughLaterOnesOfTheSameReplicaWereSeen`.
  2. *A remote caret drawn inside an emoji* (seed 15): `CaretRefs.mapOffset` (shown text vs. state) took a UTF-16
     common prefix that can end between two emoji sharing a high surrogate (😀 and 👍), so the caret was sent as "after
     the high half of 👍". `mapOffset`, `refAt` and `offsetOf` snap to code points.
     `RemoteCaretModelTest.aCaretNeverNamesOrResolvesInsideASurrogatePair`.
  3. *A platform keystroke in a code block duplicated the block* (platform-input mode, seed 14): the fence guard
     (`keepCodeFences`) clamped the whole-text replace into the code when the new text didn't keep the fences as they
     were (Backspace at the start of the code), so the whole text went into the code again.
     `PageEditorStateTest.platformInputAtACodeBlocksFenceNeverDuplicatesTheBlock`.
  4. *A platform keystroke in a block with a list line pasted the block again*: `transformBlockInput` read the whole
     new text as inserted text holding several blocks and ran it as a paste (and never saw a soft-keyboard Enter).
     Both decisions now use the narrowed changes. `PageEditorStateTest.platformTypingInABlockWithAListLineIsTypingNotAPasteOfTheBlock`.
  The typing check never fired on the hardware-key path; with the platform-input mode and the web fix's narrowing
  switched off it fails at once (seed 1: a 203-character whole-block replacement), so it guards that fix.
  5. *A caret on a just-written block named characters nobody had* (live seed 80): right after a command wrote a
     block, its entry in `blocks` is a local copy (new text, old or no state), and `caretStateOf` seeded a state from
     it; the caret never resolved for anyone. It follows the editor's unloaded-rows rule now.
     `PageEditorStateTest.theCaretIsNeverDescribedOnALocalCopyOfAJustWrittenBlock`.
- **Known limitations found (counted, not failed):** text moved by a merge or a delete across blocks is copied under
  new ids (copy + delete, like splits in §2.6), so two people merging the same block at once append it twice, and an
  undo that re-types deleted text (§4.4) repeats text someone else restored or a merge moved meanwhile
  (`concurrentMergeDuplicates`). A `block.merge` kind next to `block.split` (R5) would fix the merge case. **Fixed by R5.4** (rtc-r5.md "Built: R5.4"): merges move ids, the counter is a failure for the editors now.
- **Measured (2026-11-24, merged code `ab31db79`, a parallel Ladybird build loading the machine):** 300 seeds live
  (≈ 26 min, ≈ 5 s a seed; 3–10 participants, ≈ 6.6 on average, ≈ 80 % of them live) and 300 non-live (≈ 15 min), each
  with every invariant above; 100 non-live seeds in `jvmTest` (284 s). A typical 20-seed live slice: 623 rounds, 132
  participants (109 live, 58 typing as the platform), 4,337 live deliveries, 220 socket drops, 48 kill-switch flips,
  5,912 remote caret checks, 738 typing deltas checked, 12,117 typed characters followed by id, 48 copies of unseen
  text in deleted blocks, 480 characters of deleted blocks seen only through the live relay. The 2,000-seed live run and
  the 5,000-seed simulation are the pre-deploy check.

### Built: merged onto master (2026-11-27, merge `d85c4f8b`, master `bfb4c83a` = Server 26.11.2.0)

RTC was built on Server 0.8.6; master moved 245 commits and used OPS 17–20, workspace schemas 16–17 and client
migration 15 for other features (select choices, database views, moves across workspaces, group sorts, images).
- **Renumbered:** `OPS_VERSION` **21** (history line "21: block.textDelta …"), `FEED_COMPATIBLE_SINCE` 21,
  `LiveProtocol.MIN_OPS_VERSION` 21 (a client sends `hello` only to an OPS-21 server; 17–20 servers don't know it),
  server workspace schema **18** (`17 to listOf(SharedSchema.ADD_BLOCK_TEXT_STATE)`), client migration **16**
  (`MigrationTest.version15WithBlocksMigratesToVersion16AndTakesTextDeltas`). The branch-only fixture
  `server16-accounts8` (RTC's old schema 16, never released) is gone; `server18-accounts10` (written by `writeFixture`,
  a block with a text state) is new, master's fixtures are kept. `/health`'s `minOpsVersion` stays 14 (master's
  policy). Unchanged and still fitting: `device.next_text_clock` (key-value, no migration), `block.delete`'s optional
  `seen`.
- **Conflicts, both sides kept:** the writer runs master's group-sort and board appends before the live relay check
  (anything appended makes an operation non-relayable); master's move freeze in `SyncService.push` carries
  `originSocketId`; `PushAdmission` stays the shared check and the socket's `{"op"}` now answers `moved` like the HTTP
  push (`movedRejections`, `DeviceGate.redactedResults`; `MoveLeakTest`); `SyncSocketHub` takes master's subscribe-race
  fix plus `hello`; `DosLimits` has the live text and the move budgets. Editor: `caretRangeOf` (math bodies, callout
  titles, quote prefixes) replaces `codeContentRange` in `setFieldContent`, `patchField` and `keepCodeFences` (with
  the narrowed changes); the input transformation runs `transformBlockInput`, `keepCalloutTitle`, then
  `recordFieldEdit` (so the CRDT ops include the callout fix); master's URL-over-selection paste reads the narrowed
  change; `emitPending` refreshes stale page-link snapshots through the full-text path (a delta by the client rule),
  never during a composition or with held-back remote text.
- **Master features checked for CRDT state:** Duplicate block, callouts (insert, wrap, move with children), images
  (insert, replace, alt), math blocks (`keepMathBody`), moves and copies across workspaces (`BlockCreate` of the text:
  the target block is plain at version 1 and seeds alike everywhere; nothing of the source's state or ids is
  carried), templates (`BlockCreate`), the server's board and group-sort rewrites (`database.set`, the `~diff` write).
  All write through the editor's pipeline (client rule, `markUnloaded`) or through apply's diff. Fixed: master's new
  block placements (`ContainerEditing.wrap/insertCallout/move/duplicate`, image and callout inserts) used
  `FractionalIndex.between` of neighbours and threw on the equal keys concurrent Enters leave (fuzz bug 1); they use
  `at`/`nAt`/`after`/`nAfter` now (`EqualPositionsTest.containerEditsNextToEqualKeysNeverThrow`).
- **Not changed:** a remote caret on a line with rendered inline math spans the line, while master's local caret there
  is text-sized (positions agree: both map through `layoutOffsetOf`).
- `:app:editorFuzz` takes `-Phiki.editorFuzz.batches=K` like master's simulations.
- **Verified (merged code, nice 10, 4 workers):** `jvmTest` core 1,088, storage 124, server 599, app 1,075 tests green
  (`SyncSocketHubTest.aWorkspaceRegisteredWhileTheConnectionStartsIsStillSubscribed`, master's, timed out once under
  the full four-module load and passed in every run of its own); `:app:compileKotlinWasmJs`, `:core:` and
  `:server:compileKotlinLinuxX64`. Pre-deploy (user, 2026-11-27: 1,000 and 500 seeds): `:server:convergenceSimulation`
  1,000 seeds in 4 batches green in 8 min 15 s (50,671 committed operations, 9,973 text deltas, 3,260 editor
  full-text deltas, 68 copies of unseen text); live `:app:editorFuzz` 500 seeds in 4 batches green in 16 min (15,163
  rounds, 3,254 participants, 2,685 live, 93,961 live deliveries, 5,737 socket drops, 141,759 remote caret checks,
  19,010 typing deltas checked, 307,163 typed characters followed by id).
## 10. Open questions for the user

1. **CRDT:** own Fugue implementation in `core` (recommended) vs. Yjs through bindings?
2. **OPS 17 (now 21) forces installed desktop/Android apps to update** before syncing with the new server. OK? (Recommended:
   yes, plus `feedCompatibleSince` so additive changes stop doing this later.)
3. **Typing into a block someone else deleted or merged:** conflict copy of the typed text (recommended) or leave it
   in the trash as today?
4. **Splits during concurrent typing:** accept the limitation of §2.6 for now (recommended)?
5. **Text undo reverts only your own changes**, no "Undo anyway" dialog for text (recommended)?
6. **Live editing on by default** for every workspace, with the admin kill switch (recommended), or opt-in per
   workspace as a beta?
7. **Page titles:** stay last-write-wins for now and become live in R5 (recommended)?
