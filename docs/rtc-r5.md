# Hiki: RTC phase R5 (epoch reset, log compaction, block moves, live titles): design

> Status: **approved 2026-11-28** with every §11 recommendation. **R5.0 to R5.4 built** (see "Built" at the
> end; R5.4 2026-11-29: OPS 25, workspace schema 25 (renumbered from 23 at the 2026-12-01 merge), no client migration). Decisions are still marked **(proposed)** where they were written. Builds on [rtc.md](rtc.md) (§2 CRDT, §2.4 seeding, §2.6 split

> Status: **approved 2026-11-28 with every §11 recommendation.** Built: **R5.1** (log compaction, see "Built: R5.1"
> at the end), **R5.3** (live titles, "Built: R5.3"; OPS 24, client migration 19, workspace schema 22). Earlier text: proposed 2026-11-28, for review. Decisions are marked **(proposed)**; the
> numbered questions in §11 need the user's answer. Builds on [rtc.md](rtc.md) (§2 CRDT, §2.4 seeding, §2.6 split
> limitation, §7 limits, "Built" notes), [comments.md](comments.md) §4 (anchors on character ids, built 2026-11-28),
> [notifications-api.md](notifications-api.md) (mention keys), operations.md §7 (server log), accounts.md A18 (row
> feed), A22 (history), A29 (RTC readiness), A33 (backups) and deploy.md (forward migrations, pre-update backups).
>
> **Numbers:** comments took OPS 22, client migration 17, server workspace schema 19 and accounts.db 11 (all on
> master). R5 proposes **OPS 23**, **client migration 18**, **workspace schema 20** (the first step that needs each
> takes it; steps shipped later take the next numbers, §7, §8); accounts.db stays 11.
> `FEED_COMPATIBLE_SINCE` stays **21**, so OPS-21 and OPS-22 apps keep syncing. No other branch claims these numbers
> as of 2026-11-28; check again when building.

## 0. The proposals in one table

| Part | Proposal | Why |
|---|---|---|
| Epoch reset (§3) | A system operation `block.reseed` drops a block's CRDT state: the block becomes "plain" again and everyone derives the same fresh seed. Done for idle blocks past a soft size, and inline when a write would break the hard limit. | Turns a 54 KB state into ~1.7 KB; uses the existing seed rule, so old apps need nothing new. |
| Offline deltas after a reset (§3.4) | The server keeps the old state for 90 days and **translates** a stale delta onto the new ids (same characters, same places). Conflict copy only after 90 days. | Nothing typed offline turns into a conflict copy because of housekeeping. |
| Comments, carets, mentions (§3.5) | Anchors remapped in the reset's commit (`remapToSeed`, the hook comments left for R5); carets re-sent; inbox mention keys renamed. | Every id-holder survives a reset. |
| Log compaction (§4) | Keep `block.textDelta` operations **7 days**, everything else 90 days as today; pruned typing becomes per-10-minute "page activity" rows; departures dated without the log. | Live typing would otherwise cut the whole log to a few days and fill backups. |
| `block.split` / `block.merge` (§5) | Enter and Backspace-merge **move** characters with their ids between blocks; the server routes late typing to where the characters went. | Fixes §2.6 and the duplicate-on-concurrent-merge; comment anchors follow by id, so the editor's re-anchoring becomes unnecessary for new apps. |
| Live titles (§6) | `page.titleDelta`: titles become CRDT text like blocks; `page.rename` stays and applies as a diff. | Two people typing in a title merge instead of last-write-wins. |
| Order (§8) | Measure → log compaction → epoch reset → titles → split/merge, each soaked in production. | Cheapest and safest first; split/merge is the biggest change. |

## 1. What exists (facts this design builds on)

- **The seed version already is an epoch number.** A `BlockText` state carries `seedVersion`; every delta carries
  `seed`; a delta whose seed differs from the state's is refused (`TextDeltaError.StaleSeed`). A plain block (no
  `text_state`) at `(text T, textVersion v)` is the implicit state `seed(T, v)`: replica `seed`, clocks
  `v·2³² + 0 … len−1` (`BlockTexts.stateOf`, `seedVersionOf`). Seed ids are therefore unique **per block only**.
- **Device ids are unique per device and workspace** since the R2 hardening (`DeviceTextClocks`, one counter per
  device, persisted). **`~diff` ids are not**: diff writes allocate per state (`TextClocks.PerState`), so
  `<device>~diff@0` exists in many blocks.
- **Limits:** state ≤ 4 × text + 64 KB (encoded bytes), ≤ 256 replicas; a write past them is **rejected** today
  (`TextApply.checked`).
- **Server log** (`operations` table): retention "90 days or 1M operations, whichever keeps less", run hourly and at
  start (`SyncService.compact`, `HikiModule.COMPACTION_INTERVAL`). What reads it: duplicate detection (by
  `operation_id` while the row exists, then by `devices.compacted_device_sequence`), the dating of row departures
  (`pruneFeedBookkeeping`: it prunes departures only if the log still reaches back 90 days), diagnostics
  (`operationLog`) and tests that replay it. **The feed doesn't** (rows, A18). **Page history isn't built** (A22 gives
  an API shape, gap G6). Backups (A33) copy the whole workspace file, log included: 7 daily + 4 weekly.
- **Comments** (comments.md §4, §12): anchors are `CharRef`s (`<replica>@<clock>` + side) into one block. The editor
  writes `comment.reanchor` in the same operation for its own Enter (`CommentReanchoring.afterEnter`), Backspace
  merge (`afterMerge`) and paste of a cut; a **server healing pass** re-finds quotes after deletes, creates and `~diff`
  writes. `CommentAnchors.remapToSeed(anchor, oldState, newState)` exists, unused, marked `TODO(R5)`.
- **Mentions in page text** have `mentionId = <blockId>/<replica>@<clock>` (the char id of the link's `[`); the inbox
  keys MentionInPage items `pagemention:<mentionId>`. A writer that retypes a block pairs removed and added mentions
  of the same person into one upsert **under the old key** (notifications-api.md §2).
- **Known limits this phase can close:** §2.6 (text typed into the tail during someone's Enter stays at the end of the
  first block) and `concurrentMergeDuplicates` (two people merging the same block append it twice; rtc.md "Built: live
  multi-editor fuzz").
- **Sync order:** a sync cycle pushes the outbox **before** it fetches the feed (`SyncClient.syncOnce`). So an
  offline device's old-epoch deltas reach the server before the device sees the reset.

## 2. Measurements

**Production (read-only, by the coordinator, 2026-11-28; question 1 answered).** 4 workspaces; each operation log
holds at most 3,853 operations / 1.5 MB. Only 5 blocks have a `text_state` (largest 484 bytes for 171 characters):
states are not a problem yet. **The log is:** `block.textDelta` operations reach 9.6 KB, because the editor's batch
(one emit, §4.3 of rtc.md) carried each typed character as its own insert entry: 40–52 inserts per operation, ~180
bytes of JSON each (two replica UUIDs, clocks, one character). Coalescing (below) removes that.

**Real codec (R5.0, measured).** `BlockTextSizeBenchmarkTest` (core, jvmTest) runs the scenarios on `BlockText` and
`TextCodec.encode`, with realistic clocks (device counters around 10⁶ from `DeviceTextClocks`, seed clocks 2³⁷,
UUID replica ids). One "edit" is a change at a *new* spot by a random person (typing a word, deleting a few
characters, replacing a word); continuous typing at one spot stays one run and costs almost nothing. These numbers
replace the earlier Python model (which was ~20–50 % pessimistic).

| Block, edits by | Hard limit (4×text + 64 KB) reached after | At 1,000 edits |
|---|---|---|
| Paragraph, 600 chars, 1 person | ~5,500 edits | 15.5 KB, 1,009 runs |
| Paragraph, 600 chars, 5 people | ~5,475 edits | 15.8 KB, 1,038 runs |
| Long block, 5,000 chars, 3 people | ~4,300 edits | 35.1 KB, 1,825 runs |
| Table block, 4,000 chars, cell edits, 4 people | ~4,550 edits | 30.1 KB, 1,553 runs (7.9 bytes per visible char) |
| Rolling log, 3,000 chars, append + trim oldest | ~14,700 edits | 7.9 KB, 502 runs |

Where the bytes go (a 1,700-character block, 3 people):

| Edits | Live runs | Tombstone runs | State | Seed of the same text | Feed row (base64) |
|---|---|---|---|---|---|
| 200 | 247 | 131 (545 chars) | 8.1 KB | 1.8 KB | 10.8 KB |
| 1,000 | 593 | 734 (2,819 chars) | 22.8 KB | 1.8 KB | 30.5 KB |
| 2,000 | 658 | 1,545 (5,829 chars) | 35.0 KB | 1.8 KB | 46.7 KB |

What this says:

- **Tombstones grow without bound** (~15 bytes per tombstone run: +811 runs, +12.2 KB from 1,000 to 2,000 edits);
  fragmentation of the live text levels off (+65 live runs). A full reseed leaves the text plus a few bytes (1.8 KB).
- **The hard limit is far away** (thousands of edits at different spots), so rejection is rare. **The real cost comes
  earlier:** every write rewrites the whole state on the server and every feed row ships it (a 23 KB state is a 30 KB
  feed row per device).
- **Operation log:** before coalescing, a typing batch of ~50 keystrokes was ~11 KB of JSON (production: up to
  9.6 KB). Live typing with someone present writes up to 10 operations a second, so the log grew by megabytes per
  typist-hour. After coalescing, the same batch is ~0.5 KB; the log's growth is then dominated by the number of
  operations, not their size. §4's retention still applies, but its urgency drops by ~20×.

**Coalescing (R5.0 addition, no format change).** The editor batches typing between two emits as one
`block.textDelta` whose inserts are one per keystroke. The writer (`LocalTextWrites.prepare`, every outgoing delta)
now calls `TextDelta.coalesced()`: an insert that continues the insert right before it in the list (same replica,
its first clock = previous clock + previous length, its left origin = the previous insert's last character, the same
right origin: a Fugue run) is merged into it with the concatenated text, exactly as the state's runs store it; touching
delete ranges of one replica (Backspace runs) merge too. Typing after a Backspace stays one run (the deleted
character is the left origin). Semantically identical: every character keeps its origins, inserts keep their list
order, deletes the same set; applying the coalesced delta gives the same state bytes and the same accept/reject
result on every state (property test `TextDeltaCoalescingTest`: 200 seeds × 3 replicas, random typing with jumps,
Backspace, forward delete, selections, pastes, emoji; random causal delivery orders, duplicates in either form,
partial deliveries; the uncoalesced, coalesced and mixed worlds stay byte-identical). Measured on a typical batch
(48 keystrokes with two typos fixed): **49 inserts + 3 deletes, 11,057 bytes → 1 insert + 2 deletes, 515 bytes
(−96 %)**; over the fuzz's sessions, 66,386 inserts → 14,575. Older apps keep sending uncoalesced deltas; both forms
apply identically everywhere, so nothing needs a version.

## 3. Epoch reset

### 3.1 What a reset is **(proposed)**

A new system-only change kind **`block.reseed(blockId, atTextVersion)`**, written by the server's writer like the
comment healing pass (`SyncService.pushAsSystem`):

- **Applies** only if the block is at `atTextVersion` and has a state; otherwise it does nothing (pure, so a replay or
  a duplicate is harmless).
- **Result:** `text` unchanged, `textState = null`, `textVersion = atTextVersion + 1`, `textDeviceId` unchanged, and a
  new optional field **`reseededAt = atTextVersion + 1`** (`blocks.reseeded_at`, additive, absent in JSON when null).
  Every replica then derives the same fresh state `seed(T, v+1)` from the row alone. **No new state format, nothing an
  older app can't read:** a plain block is something every OPS-21 app already understands.
- **Why bump the version:** everything that watches text versions (the editor's reloads and unloaded rows, the feed
  join's "larger version wins", undo preconditions) sees that the ids changed.
- **Why `reseededAt`:** a full-text writer (`block.editText` from MCP, `database.set`, …) whose base is the version
  just before the reset would otherwise get a conflict copy for a change that changed no text. The stale-base rule
  (`detectTextConflict`) treats `textVersion == reseededAt && base == reseededAt − 1` as current. Pure; works the same
  on the device and the server.
- **Not relayable** (an OPS-22 socket doesn't know the kind): live viewers get a feed nudge.

*Alternatives:* (a) **keep visible ids, drop only tombstones** (Yjs-style GC): leaves the fragmented live runs (~11 KB
in the table above) and still needs id translation, because later deltas name the dropped tombstones as origins;
rejected. (b) **Reset without bumping the version:** fewer moving parts, but version watchers would keep old-epoch
replicas alive; rejected.

### 3.2 When **(proposed)**

- **Soft, idle blocks:** the hourly compaction job reseeds blocks whose state is over **8 × the text's UTF-8 bytes +
  16 KB** (≈ 1,000 edits at different spots in the model), **no text write for 30 minutes**, and **no socket has the
  page open**. At most 1,000 blocks per run, in commits of 100. Idle and unopened means no live replica holds the old
  ids, so in practice only offline devices see a reset.
- **Hard, inline:** a write that would break the hard limit (bytes or 256 replicas) is applied and the block reseeded
  **in the same commit**, instead of being rejected as today. The operation is then not relayed (something was
  appended); live peers reload through the feed and their in-flight deltas are translated (§3.4).
- **Titles** (§6) use the same rules with `page.reseedTitle`.
- **Kill switch:** `HIKI_RTC_RESEED=off` stops new resets (translation stays on, it is needed for resets already
  made). The thresholds are server settings so the soak can start high.

### 3.3 The epoch archive **(proposed)**

Server-only table (workspace schema 20), never in the feed:

```sql
CREATE TABLE text_epochs(
  target TEXT NOT NULL,            -- 'b:<blockId>' or 't:<pageId>' (title)
  seed_version INTEGER NOT NULL,   -- the old state's seedVersion (what stale deltas carry)
  reseeded_at INTEGER NOT NULL,    -- the new textVersion
  old_state TEXT NOT NULL,         -- the old state, base64 (≤ the hard limit; typically 15–30 KB)
  at_sequence INTEGER NOT NULL, at_time INTEGER NOT NULL,
  PRIMARY KEY(target, seed_version));
```

Kept **90 days** (the feed and replica retention: a device away longer gets a full `replace` anyway), pruned by the
compaction job.

### 3.4 Old-epoch deltas: translation **(proposed)**

A delta whose `seed` is older than the block's state is looked up in `text_epochs` and **translated** by a pure core
function (`EpochTranslation.translate(delta, oldState, currentState, reseedVersion)`). The mapping of an id:

1. present in the current state → unchanged (characters typed after the reset, and every character a translated
   delta inserted: translation **keeps the inserted characters' own ids**, which are unique per device);
2. visible in the old state at index *i* → `seed@(reseedVersion·2³² + i)`;
3. a tombstone in the old state → for an origin, the nearest character visible at reset on that side (left origin:
   walk left, right origin: walk right), mapped by rule 2, or none (block start / end); for a delete, dropped (it was
   deleted already);
4. unknown in both → the operation is rejected and kept for recovery (a bug, as today).

Inserts are translated in order, so an insert whose origin is an earlier insert of the same delta finds it by rule 1.
The translated delta carries the current seed and integrates normally; several resets in a row chain through their
archive rows. The same translation is applied to everything else that names old ids (§3.5). A translated operation is
not relayed live (the original names ids live viewers don't have); the feed brings it.

**What the user sees:** text typed offline lands where it was typed, merged with whatever happened meanwhile, exactly
as if no reset had happened (the order among concurrent inserts into the same gap can differ from what Fugue would have
chosen; it is the same on every device because only the server translates). **Fallback** after 90 days (archive row
gone): the delta's still-visible inserted text becomes a conflict copy after the block, as §2.5 does for typing into a
deleted block.

**Devices don't translate.** A device re-applying its pending old-epoch delta on the new row fails (stale seed) and
keeps it in the outbox for the server, as today; because a cycle pushes before it fetches, the server has normally
translated it before the device sees the reset. A device can't translate exactly itself: rule 2 needs the text **at
the moment of the reset**, which the device may never have seen. The editor's in-memory replica is covered by its
existing rule (rtc.md "Built (editor, R2)": unemitted ops whose ids are lost are re-diffed onto the stored text, which
the reset didn't change).

*Alternatives:* **conflict copy of the pending text** (rtc.md §7's first plan): simple, but a housekeeping job would
then make copies of normal offline typing; rejected. **Rebase by diff on the device** (diff the device's text before
and after its pending deltas, re-apply the diff on the new seed): works without an archive but places typing wrongly
when the same text occurs twice and can't handle deletes of text others changed meanwhile; rejected as the main path.

### 3.5 Everything else that holds character ids

| Holder | At the reset | Later, from an old-epoch device |
|---|---|---|
| **Comment anchors** (text threads) | The reset's commit writes `comment.reanchor` (system) through `CommentAnchors.remapToSeed` for every text thread on the block. **Extension:** a collapsed anchor ("Text deleted", no visible character) is remapped to a zero-width anchor at the same offset instead of returning null, so quote healing keeps working. | `comment.create` / `comment.reanchor` naming old ids are translated by §3.4 before apply; a thread created offline on text that existed resolves as a text thread, not a block thread. |
| **`seen` ranges** of `block.delete` (rtc.md §2.5) | — | Translated by §3.4 (ids visible at reset become their seed ids). **Without this a stale delete would copy the whole block as "unseen".** |
| **Remote carets** | Carets naming old ids stop resolving; the receiver draws nothing for them (no error) and the sender re-sends after its editor reloads the block. The live fuzz's "every caret resolves" becomes "resolves after the sender's next update". | — |
| **Undo templates** (`TextUndo`, own inserted ids) | — | A device's undo of a text change made before the reset finds none of its ids: it falls back to the full-text undo with the "Changed on another device. Undo anyway?" dialog (rare: resets only hit blocks idle for 30 minutes). |
| **Mention ids** (`mentionId`, inbox keys) | Every mention in the block gets a new `[` id. The comment notification producer must **not** treat this as removed + added. **Proposed:** the reset renames the inbox keys (`pagemention:<old>` → `pagemention:<new>`, and the stored target's `mentionId`) through a new `Notifier.rekey(oldKey, newKey)`, after the commit like other deliveries. The same rekey also fixes today's pairing case (notifications-api.md §2 keeps the old key, so a later removal retracts a key that doesn't exist). Question 6. | — |
| **Live relay / `LiveJournal`** | Old-epoch live deltas a device holds fail on the new row and are dropped; the feed has the translated text. | — |

### 3.6 Older apps

OPS-21 and OPS-22 apps need nothing: they read the reset as a plain block, their stale deltas are translated by the
server, and comment reanchors arrive as ordinary rows (OPS-22) or are left out (OPS-21, which doesn't get comments).
They only lack the undo fallback (an old app's undo after a reset re-types or deletes nothing for those ids; same
class of limit as the "undo after a full-text write" in rtc.md "Built: R2 backend").

## 4. Operation-log compaction

### 4.1 What may go **(proposed)**

| Data | Needed for | Proposal |
|---|---|---|
| `block.textDelta` operations | dedupe of resends; debugging; tests' replay | **Keep 7 days** (`HIKI_LOG_TEXT_RETENTION`), then summarize (§4.2) and delete |
| Every other operation | dedupe; future page history (A22) of structure: moves, deletes, renames, properties | Keep as today: 90 days, the 1M cap counted **over these only** |
| `rejected_operations` | recovery of refused text | Unchanged (separate table) |
| `text_epochs`, `text_moves` (§3.3, §5.2) | translation and routing of late operations | 90 days |

**Duplicate detection stays exact.** When deltas of device D received before the cutoff are deleted, the job raises
D's `compacted_device_sequence` to the highest `device_sequence` of **any** operation D sent before the cutoff (all of
them were committed or rejected, so a resend of any of them is a duplicate). Without this, a resend of a pruned delta
would be classified `OutOfOrder` instead of `Duplicate` (`classifyPushedOperation`).

**Departures dated without the log.** Today departures are pruned only while the log reaches back 90 days; with typing
pruned that never holds again and `row_departures` would grow forever. **Proposed:** a small `sequence_times(minute,
first_sequence)` table (one row per minute with commits, 90 days ≈ 130,000 rows) that `pruneFeedBookkeeping` and
`firstSequenceReceivedAfter` read instead of `operations`.

**Backups** need nothing: they copy the file (`VACUUM INTO`, so freed pages don't travel). Smaller log, smaller
backups. Deleting from the live file leaves free pages that SQLite reuses; no `VACUUM` of the live file.

### 4.2 Page activity instead of keystrokes **(proposed)**

Before deleting, the job folds the deltas into `page_activity(page_id, author_id, bucket_start, operations,
chars_inserted, chars_deleted)` with 10-minute buckets, kept 90 days. That is what a page history needs for typing
("Anna edited, 14:00–14:20"); restoring an old version needs snapshots, which is G6's own design, not R5's. Nothing
reads `page_activity` until history is built; it costs a few rows per page per active hour.

*Alternative:* **squash** a device's consecutive deltas on a block into one logged operation. Smaller gain in live
sessions (other devices' deltas interleave every 100 ms, which breaks a squash run), more code, and the dedupe ids get
complicated; rejected.

### 4.3 Metrics **(proposed)**

`SyncHealth` and `/admin` → Storage gain: log rows and bytes per kind (text vs. other), the 10 largest text states,
resets per day (soft / hard), translated operations, routed inserts (§5), fallback copies. The server logs one line
per compaction run with these counts. They decide the thresholds after the soak.

## 5. `block.split` and `block.merge`

### 5.1 The kinds **(proposed)**

- **`block.split(blockId, after: CharRef?, newBlock: {id, position, parentId?})`**: every item of the block after the
  character `after` (null: all of them), visible and tombstones, moves **with its id** to the new block (or into a
  deleted block being restored, for undo of a merge, §5.5). Markup the new block needs (`- `, `> `, re-opened `**`)
  is an ordinary `block.textDelta` of the new block in the same operation; the same for markup the first block loses.
- **`block.merge(blockId, into: BlockId)`**: every item of the block is appended at the end of `into` with its id;
  the block is deleted (trash, as today) with `mergedInto` set. Markup changes (dropping `- `) are deltas in the same
  operation.
- **Source tombstones:** the moved items stay in the source block as tombstones. Old apps' deltas and comments still
  find their ids there, and undo can put the items back in place (§5.5). A later reset of the source drops them.
- **Revive in place:** items moved into a block that holds tombstones with the same ids (the block they came from)
  take back those positions instead of being appended. This makes merge the exact inverse of split and vice versa.
- **Footprint:** Edit on the page of both blocks (they are on one page; moving to another page is `block.move`).
  Relayable (one page) to sockets whose `hello` said OPS ≥ 23; older live sockets get a nudge.
- **Placement of concurrent splits:** the new block goes **right after the block that actually held the moved
  characters**, whatever position the device chose (with two Enters in one block, the second split may find its
  `after` character already moved by the first; it then splits that block). The server sets the position; devices
  converge through the feed.

### 5.2 Routing late operations **(proposed)**

A delta for block A written by someone who didn't know that A's tail moved names A's ids. The server keeps:

```sql
CREATE TABLE text_moves(
  from_target TEXT NOT NULL, replica TEXT NOT NULL, clock INTEGER NOT NULL, length INTEGER NOT NULL,
  to_target TEXT NOT NULL, to_replica TEXT NOT NULL,   -- see §5.3 for renamed ids
  at_sequence INTEGER NOT NULL);
```

When a delta for A names a moved id, the server routes it: an **insert** goes to the block that now holds its left
origin (its right origin if the left one stayed in A and the right one moved: an insert right at the split point stays
in A, deterministic); a **delete** goes to the block holding the id; a move of a move follows the chain (latest
`at_sequence` wins). The routed parts become deltas of those blocks in the same server operation. A target on another
page (moved there later) is used only if the author has Edit there; otherwise the old behaviour (the insert lands at
A's tombstones, §2.6). Kept 90 days.

A `block.split` whose `after` the log places in the split's **own new block** is not routed but applied where it was
written (2026-12-14, editor fuzz seed 38). Only the undo of a merge (§5.5) splits into a block that exists: Enter moved
`after` from A into B, B was reset (renamed, so merging B back appended its items instead of reviving the old ids, and
no move back is logged), B was merged into A, and the undo splits A right after `after`'s tombstone there, with the
merged items behind it. Its author saw the merge. Routed, the split would split B into itself and was refused, so the
undo failed for everyone. Devices don't route (§5.2), so they apply it the same way and converge.

The store doesn't route (only the editor does, for its own unemitted typing, §5.5): a device re-applying its pending
delta to A in a rebase puts the text at A's tombstones until the feed brings the server's routed result (that is today's §2.6 behaviour, now only for seconds). With the push-before-fetch
cycle the server has usually routed it already.

**Results:** typing into the tail during someone's Enter ends up in the second block (§2.6 closed). Two people merging
the same block: the second merge finds the block already merged and empty of live items and does nothing
(`concurrentMergeDuplicates` closed). Typing into a block someone merged away lands in the merged text, not in a
conflict copy (§2.5's copy remains for blocks really deleted).

### 5.3 Ids must stay unique when they move **(proposed)**

Seed ids and `~diff` ids are unique per block only (§1). Moving `seed@(2³² + 5)` from A into C, where C is a plain
block at the same version, would put two characters with one id into C: the second is skipped as a duplicate
everywhere, silently. So moved items in these per-block namespaces are **qualified with their source block**:
`seed` → `seed:<A>`, `<device>~diff` → `<device>~diff:<A>` (≤ 128 characters; any name is valid for the decoder, and
apply already refuses inserts under any replica but the operation's device, so no one can write them). Revive in place
undoes the qualification. Device ids are moved unchanged. `text_moves.to_replica` records the rename for routing;
comment anchors moved by the apply are renamed in the same apply. One more rule: after a reset, a block's `~diff`
clocks start at `seedVersion · 2³²`, so a block that is reset and then moved again can't repeat an earlier qualified
id.

### 5.4 Comments

- **The apply carries the anchors** (as `block.move` already carries threads): a text thread whose start lies in the
  moved items moves to the target block with the same ids (renamed by §5.3 if qualified). A range across the split point
  stays in the first block, shortened, as comments.md decided. In a merge, the merged block's block threads become text
  threads on the merged-in span (comments.md §4.2's rule, now from ids instead of offsets).
- **So `CommentReanchoring.afterEnter` / `afterMerge` are not needed by OPS-23 editors**, and the "undo of an Enter"
  healing by full context isn't needed either (undo is a move back by ids). They stay for OPS-22 apps (which still
  split by delete + create and write their own reanchors) and the server healing pass stays for them and for MCP's
  full-text writers. Removing them is a cleanup once `minOpsVersion` is 23 (not proposed now).
- **Mentions** keep their `[` id when moved (renamed only if it was a seed or `~diff` id: then the rekey of §3.5).

### 5.5 Editor and undo

- **Enter** inside a paragraph, heading, list item or quote writes `block.split` (+ markup deltas); **Backspace at the
  start** and **Delete at the end** write `block.merge`; a **delete across blocks** deletes the inner blocks (with
  `seen`) and merges the last block's remainder. Code blocks, tables, callout titles and math keep their current
  paths. Paste keeps creating blocks (a split of the tail is optional, later).
- **Undo:** the inverse of a split is a merge back (revive in place); the inverse of a merge is a split into the
  restored block. Others' typing in between moves along and stays (selective undo, rtc.md §4.4).
- **Live:** a peer's editor applying a relayed split or merge moves its replica's items the same way; its unemitted
  typing in the moved tail is routed by the editor the way the server does (the editor holds both blocks of the page).

### 5.6 Older apps

OPS-22 apps keep splitting by delete + create, with §2.6 and their own reanchors; they read moved blocks as ordinary
states. Their deltas naming moved ids are routed by the server, so their typing reaches the right block too.

## 6. Live page titles

- **`page.titleDelta(pageId, delta)`** **(proposed)**: the title as a `BlockText`, exactly as a block: `Page.titleState`
  (`pages.title_state`), `Page.titleVersion` (row-local counter, 0 for existing pages and an unconfirmed create, which
  seed as 1, like blocks), `Page.titleReseededAt`. All additive JSON, absent when default; client migration 18 and
  workspace schema 20 add the columns.
- **Rules:** the title rules of today (`MAX_TITLE_LENGTH` 1,000, `requireText(wholeText)`, no lone surrogates); state
  limit as blocks; footprint as `page.rename`. Relayable: the relay rule (A29) grows "or the page row P itself".
  Viewers who don't have P open (sidebars, link titles elsewhere) get the normal nudge.
- **`page.rename` stays** (sidebar rename, database row title cells, MCP, old apps) and applies as a diff of the
  `~diff` replica, so its last-write-wins meaning is unchanged and it can't break concurrent title typing.
- **Editor:** the title field gets a `TextReplica` like a block (the client rule, 100 ms batching, IME holding, minimal
  patches); selective undo for title typing; `page.rename`'s `PageTitleIs` undo stays for the other paths.
- **Carets in titles:** not in R5 (question 5).

## 7. Versions, schemas, feeds

Listed as if all of R5 shipped in one release; shipped step by step (question 7), each later step takes the next OPS
number and the next client migration and workspace schema for its own columns.

| Item | Value |
|---|---|
| `OPS_VERSION` | **23**: `block.split`, `block.merge`, `page.titleDelta`, system-only `block.reseed` and `page.reseedTitle`; `Block.reseededAt`, `Page.titleState/titleVersion/titleReseededAt` |
| `FEED_COMPATIBLE_SINCE` | **21** (unchanged): every new row field is additive; OPS-21/22 apps keep syncing. `/health` `minOpsVersion` stays 21 |
| Client migration | **18**: `blocks.reseeded_at`, `pages.title_state`, `pages.title_version`, `pages.title_reseeded_at` (only adds columns) |
| Workspace schema | **20**: the same columns, `text_epochs`, `text_moves`, `page_activity`, `sequence_times`; fixture `server20-accounts11` written by `writeFixture`, older fixtures kept |
| accounts.db | 11 (unchanged; the rekey updates existing columns) |
| Socket | the server remembers the `hello` `opsVersion` per socket; relays OPS-23 kinds only to OPS-23 sockets. `hello`'s answer gains `features: ["moves", "liveTitles"]` so the server can switch them off (§10) |
| Server-only kinds | `block.reseed`, `page.reseedTitle` are refused from devices (`deviceId` must be the server's) |

## 8. Build order **(proposed)**

Each step ships alone and soaks in production before the next (the stability rule, rtc.md §0).

| Step | Contents | Ships |
|---|---|---|
| **R5.0** Measure | core benchmark of state sizes with the real codec (the §2 scenarios); metrics of §4.3; the VPS query if OK'd (question 1) | yes (metrics only) |
| **R5.1** Log compaction | per-kind retention, `compacted_device_sequence` raise, `sequence_times`, `page_activity`; first release **dry run** (logs what it would delete), next release deletes | yes → soak |
| **R5.2** Epoch reset | `block.reseed`, `reseededAt` rule, `text_epochs`, translation (deltas, `seen`, comment anchors), `remapToSeed` collapsed extension, undo fallback, inbox rekey; first with the hard path and a high soft threshold | yes → soak |
| **R5.3** Live titles | `page.titleDelta`, title replica in the editor, relay rule, title reseed | yes → soak |
| **R5.4** Split and merge | kinds, revive in place, qualification, `text_moves` routing, editor Enter/Backspace/Delete/cross-block delete, undo, comment carrying, relay gating | yes → soak |

R5.1 and R5.0 can run in parallel; R5.3 doesn't depend on R5.2 except for title reseeds (left out until R5.2 is in).
R5.1 needs no OPS bump (server only; workspace schema 20 for `page_activity` and `sequence_times`). OPS 23 and client
migration 18 come with R5.2; R5.3 and R5.4 take the next numbers when they ship in later releases (question 7); R5.4 is workspace schema 25 (see "Numbers after the 2026-11-30 merge").

## 9. Test plan

| Layer | Tests |
|---|---|
| Core: reset | `EpochTranslation` property tests: random states, a stale delta made on an older state, a reset, more edits; the translated result keeps every inserted character not deleted by someone who saw it, in the same order relative to the characters visible at the reset; idempotent; chained resets; `seen` translation never copies seen text; decoder fuzz unchanged |
| Core: moves | convergence fuzz over N replicas with splits, merges, typing and deletes delivered in server order: all replicas equal; **no id live in two blocks; no duplicate id in one block** (new invariant); revive in place restores the exact text; qualification round-trips |
| Core: comments | anchors through split, merge, undo of each, reset: the resolved text equals the quote unless deleted (the healing pass never runs for OPS-23 operations: counter must stay 0) |
| Server | `ConvergenceSimulationTest`: new buckets for resets (threshold forced tiny: `-Phiki.sim.reseedBytes=512`), mixed OPS-22/OPS-23 clients (delete + create vs. split), log pruning mid-run (resends answered `Duplicate`, never `OutOfOrder`), the CRDT-aware lost-text check across resets and moves; `MigrationTest` 19 → 20 with the new fixture; departures pruned with a short log; `page_activity` sums; rekey of mention keys; relay gating by socket OPS |
| Editor | `MultiEditorFuzzTest` (live and not): Enter/Backspace/Delete as split/merge, forced resets during typing and during IME composition, title typing by several editors; invariants as rtc.md plus "carets resolve after the sender's next update", **`concurrentMergeDuplicates` = 0** as a failure for OPS-23 participants |
| Native | `:server:linuxX64ReleaseTest` (the writer and the compaction job run natively; deploy.md pre-deploy rule) |
| Browser | web app in 2 tabs (two devices, rtc.md "Multiple tabs") and a desktop app: Enter and Backspace while the other types in the tail; a forced reset (`HIKI_RTC_RESEED_SOFT_BYTES=1` on a dev server) while typing and composing (a Japanese IME on desktop, the web's composition events); live title typing; comments on text that is split, merged and reset |

Budget as usual: 200 seeds per step, `convergenceSimulation` 5,000 and live `editorFuzz` 2,000 before each deploy.

## 10. Rollout and rollback

- **Order of the update:** server first (as always; it accepts OPS-22 and OPS-23 apps), then the web app comes with
  it, desktop and Android as their updates land. No app is forced to update (`minOpsVersion` 21).
- **Switches, so a binary rollback is rarely needed** (migrations are forward-only; a rollback means restoring the
  pre-update backup and losing what came after, deploy.md):
  - `HIKI_RTC_RESEED=off` / setting: no new resets. Translation stays.
  - `HIKI_LOG_TEXT_RETENTION=off`: the log keeps deltas as today (the cap still applies).
  - `HIKI_RTC_MOVES=off` / setting: `hello` stops advertising `moves`; apps fall back to delete + create at once.
    Moved blocks stay valid; routing stays on.
  - `HIKI_RTC_LIVE_TITLES=off`: apps write `page.rename` again.
- **Soak signals** (from §4.3's metrics and the server log): resets per day, translations and their fallbacks,
  routed inserts, conflict copies per day (must not rise), rejected operations (must stay 0 for these kinds), log
  size and backup size.
- **Thresholds** start high (only the hard path in the first week), then the soft threshold of §3.2.

## 11. Open questions for the user

1. **Measure on the VPS first?** A read-only query on production (operations per kind and their bytes, the largest
   `text_state`s, log size) before choosing thresholds. **Recommended: yes** (needs your OK; nothing is written).
2. **Epoch reset by full reseed** (§3.1), translating old-epoch deltas through a 90-day archive (§3.4), conflict copy
   only after 90 days. **Recommended: yes.** (Alternatives: tombstone-only GC; conflict copies of offline typing.)
3. **Reset thresholds:** soft = 8 × text bytes + 16 KB, idle 30 minutes, page not open; hard = inline instead of
   rejecting. **Recommended: yes, starting with the hard path only for a week.**
4. **Log:** keep typing operations 7 days, everything else 90 days; typing older than 7 days only as 10-minute page
   activity. **Recommended: yes.** (Shorter, 24 h, is possible once the soak shows no need for the raw deltas.)
5. **Carets in titles:** leave out of R5 (titles merge live, but no coloured caret in the title)? **Recommended:
   leave out.**
6. **Inbox mention keys:** add `Notifier.rekey` and use it for resets and for today's retyping pairing (a small change
   to the comments/inbox code, notifications-api.md §2). **Recommended: yes**; worth telling the comments session.
7. **One OPS 23 for all of R5**, or a separate OPS bump per shipped step? **Recommended:** OPS 23 with R5.2 (reset);
   titles and moves take 24 and 25 if they ship in later releases. Each bump is harmless now that
   `feedCompatibleSince` keeps older apps syncing.
8. **Split/merge scope:** Enter, Backspace, Delete and cross-block delete only; paste and the outline/drag paths keep
   creating blocks. **Recommended: yes.**
9. **Build order** R5.0 → R5.1 → R5.2 → R5.3 → R5.4 (§8), titles before split/merge because they are smaller and
   user-visible. **Recommended: yes**; swap R5.3 and R5.4 if the §2.6 limitation bothers more than title merging.

## Built: R5.0 (2026-11-28, branch `rtc-r5.0`)

No OPS, client migration or workspace schema number taken; no format change.

- **Measurement:** `core/src/jvmTest/.../text/BlockTextSizeBenchmarkTest.kt` runs the §2 scenarios with the real codec
  (the tables in §2 are its output) and the typing batch before/after coalescing. Production numbers in §2.
- **Coalescing:** `TextDelta.coalesced()` (core, `text/TextDelta.kt`), applied by `LocalTextWrites.prepare` to every
  outgoing `block.textDelta` (after `TextUndo.resolve`, before the reused-clock backstop). Property test
  `TextDeltaCoalescingTest`; `LocalTextWritesTest.typedKeystrokesLeaveAsOneInsert`. A typical 48-keystroke batch:
  11,057 → 515 bytes of JSON (−96 %).
- **Metrics (§4.3, the parts that exist before R5.1–R5.4):** `SyncService.textStorage()` → `TextStorageMetrics`: log
  rows and JSON sizes of operations with a `block.textDelta` vs. all others, blocks with a `text_state` and their total
  decoded size, the 10 largest states (block id, bytes, text length, deleted; no text). Served in `SyncHealth.textStorage`
  (`GET …/sync/health`; the admin panel's 5-minute page counts call `health(includeTextStorage = false)`), as a
  "Text editing" section on `/admin/storage` (cached 5 minutes per workspace), and as one server log line per hourly
  compaction run (`Text storage <workspace>: log … text ops (… B), … other (… B); … states (… B), largest …`). Resets,
  translations, routed inserts and fallback copies are added by the steps that create them.
- **Tests:** `:core:jvmTest` (all), `SyncServiceTest.textStorageCountsTypingOperationsAndStates`, the server's
  `SyncServiceTest`/`SyncRoutesTest`/admin classes, `LocalOperationWriterTest`, `:app:editorFuzz` 200 seeds live.

## Built: R5.1 (log compaction, 2026-11-28)

Branch `rtc-r5.1`; workspace schema **20**, no OPS bump, no client change. Code: `server/…/LogRetention.kt`
(`LogRetentionSchema`, `TextLogRetention`, `TextLogFolding`, `TextLogJob`, `TextLogReport`), `SyncService`
(`compact`, `compactTextLog`, `pruneFeedBookkeeping`, `compactLog`, `recordSequenceTime`).

- **Schema 20** (forward migration 19 → 20, fixture `server20-accounts12`, older fixtures kept): `sequence_times`
  and `page_activity` as §4.1/§4.2, plus **`devices.author_id`** (below). The migration dates every logged minute
  and fills `devices.author_id` from the log (a temporary index on `operations(device_id, server_sequence)`, dropped
  in the same step).
- **Typing** = an operation whose changes are all `block.textDelta` (mixed operations stay like structure). The job
  runs after the 90-day / 1M compaction (start + hourly): batches of 500 rows read and decoded on a reader, then one
  short writer task per batch (page-activity upserts, deletes, device bounds, cursors), at most 500 batches a run.
  The commit path only gains one `INSERT OR IGNORE` into `sequence_times` per minute (cached minute).
- **Dry run first:** `TextLogRetention.DEFAULT_PRUNING = DryRun`; folding into `page_activity` happens in both modes,
  deleting only with `HIKI_LOG_TEXT_PRUNING=delete` (deploy.md "Operation-log compaction" says how to switch and how
  the next release flips the default). Each run logs `text log retention (dry-run, keep 7d): would delete N typing
  operations (B) of D devices, oldest received …; dry-run total …; K page-activity buckets updated`; `SyncHealth.textLog`
  and `/admin` (Overview → "Typing log retention") show it. Separate meta cursors per pass (`text_log_activity_through`,
  `text_log_dry_run_through`, `text_log_pruned_through`): each row is decoded once per pass, and switching to deleting
  rescans once without folding twice.
- **The bookkeeping bug fixed:** departures were pruned only while the log reached back 90 days, so a log shortened
  by its operation count (and, with pruned typing, every log) never let them go: `row_departures` grew forever. Now
  `pruneFeedBookkeeping` dates them by `sequence_times` (prunes once the dating reaches back past the cutoff;
  `departuresKeptFrom` still makes older cursors resend every row, so a minute-step error can't lose a departure).
  The 90-day log limit reads `sequence_times` too (no scan of `operations.received_at`, which has no index); the 1M
  cap counts **rows** the log holds (gaps from pruned typing don't count), as an `OFFSET` on the primary key only
  when the cap can bite. `sequence_times` and `page_activity` are kept 90 days (the newest older minute is kept as
  the proof that the dating reaches back).

**Every reader of the `operations` table, and how it stays correct:**

| Reader | After R5.1 |
|---|---|
| Duplicate detection (`findOperationSequence` by `operation_id`, `classifyPushedOperation`) | Deleting device D's typing raises D's `compacted_device_sequence` to the highest deleted device sequence **in the same transaction**: a resend is found by id (kept) or falls under the bound (deleted) → `Duplicate`, never `OutOfOrder`. Tested directly (every resend after pruning, also as one reversed batch) and in the simulation (0 out-of-order pushes asserted). |
| Rejections (`rejected_operations`, feed `REJECTION_PART`) | Separate table, untouched; checked before classification as before. |
| The server's sequence (`queryLatestSequence` at start, feed header `MAX(server_sequence)`) | The log's latest row is never deleted (`SCAN_OPERATIONS` stops below `MAX`); restart test. |
| Departures' dating, the 90-day limit (`pruneFeedBookkeeping`, `compactLog`) | `sequence_times` (above). |
| Conflict-copy author (`authorKeyOfDevice`, ConflictCopyAuthor, rtc.md §2.5 "Labels") | Reads `devices.author_id`, written with every logged operation (`upsertDevice`; rejections keep it), after the in-memory `deviceAuthors`. Better than before: a device whose operations were compacted away still names its copies. |
| File uploader (`FileSchema.REFERENCE_AUTHOR`, images) | `devices.author_id` of the block's `text_device_id`, newest block by `row_versions.changed_at`. |
| `operationLog` (diagnostics, tests, the simulation's history) | Has gaps where typing was pruned (already had a moving start). The simulation records the log before every compaction; app tests run with the real clock (nothing is 7 days old). |
| MCP (`McpTools`) | Uses `devices.last_device_sequence`, not the log; its test reads `author_id` of operations it just wrote. |
| Page history (A22, G6) | Not built. `page_activity` is its source for typing older than 7 days; structure stays 90 days. |
| Backups (A33) | Copy the file (`VACUUM INTO`): smaller once deleting. |

**Tests:** `TextLogRetentionTest` (common, also native): dry run counts/folds/deletes nothing and doesn't recount;
deleting keeps structure, resends stay duplicates, dry run → delete folds nothing twice; recent typing and the latest
operation stay; the sequence survives a restart; `off`; departures pruned with a shortened log (the bug); age limit
and page-activity retention; `devices.author_id` without the log; folding sums; settings parsing.
`SchemaFixtureTest` (19 → 20 on every fixture: tables, backfills). `ConvergenceSimulationTest` and
`FilteredSyncSimulationTest`, 200 seeds each: compaction steps now prune typing with **zero retention, deleting**
(3 of 4 compaction steps), plus the old tiny-count compaction; convergence, the lost-text checks and "no push out of
order" hold. `:server:linuxX64ReleaseTest` (native release build).

**R5.1's second step** (with R5.2): `TextLogRetention.DEFAULT_PRUNING = Delete`; 26.11.4.0 shipped the dry run
(deploy.md "Operation-log compaction").

## Built: R5.2 (epoch reset, 2026-11-28)

Branch `rtc-r5.2`. **OPS 23**, **client migration 18**, **workspace schema 21** (R5.1 took 20); `FEED_COMPATIBLE_SINCE`
stays 21, `minOpsVersion` 21, accounts.db unchanged. Code: core `text/EpochTranslation.kt` (`TextEpoch`,
`EpochTranslation.translate/translateSeen/translatePosition/uncrossed`), `Change.BlockReseed`, `Block.reseededAt`;
server `EpochReset.kt` (`EpochSchema`, `ReseedSettings`, `EpochResetMetrics`) and `SyncService` (`prepareEpochs`,
`appendReseed`, `appendHardResets`, `archiveSeedMoves`, `reseedIdleBlocks`, `runReseed`).

- **`block.reseed(blockId, atTextVersion)`** as §3.1 (pure, system only, not undoable, not relayed). The stale-base rule
  (`detectTextConflict`) knows `reseededAt`. Schema: `blocks.reseeded_at` (both sides), `text_epochs` (§3.3, plus an
  index on `at_time`); fixture `server21-accounts12`.
- **Hard path first** (§3.2, the soak plan): the server applies writes leniently (`ApplyContext.allowsOverLimitText`,
  on while resets are on) and resets every block left past `4 × text + 64 KB` **in the same commit**; a write that would
  take a block past 256 replicas resets it **before** applying (the delta is then translated). A device's local apply
  is lenient too (the server's rows replace it). **Soft path** after every compaction run with a **high** default
  (`8 × UTF-8 bytes + 48 KB`, idle 30 min, pages no socket has open; target after the soak: 16 KB). Kill switch
  `HIKI_RTC_RESEED=off` (translation stays); settings in deploy.md "Epoch reset".
- **Translation** (§3.4) before apply: stale `block.textDelta`s through their archive chain, `seen` of `block.delete`,
  anchors of `comment.create`/`comment.reanchor`; the log stores the translated operation, which is never relayed.
  No archive row: the delta becomes empty and its typed text a conflict copy. Two findings: (1) `~diff` clocks now start
  at `seedVersion · 2³²`, so every id is unique across a block's epochs (translation passes later ids through);
  (2) a translated insert can end up with **crossed origins** (its own earlier character placed after the translated
  right origin in the new epoch); integrating it wrote a state no decoder accepts (editor fuzz seed 72), so the server
  **uncrosses** it (keeps the left origin, takes the next character as right origin).
- **Implicit epochs:** a plain block whose version moves on without a text change (an unchanged full-text write keeps
  it plain and bumps the version) gets an archive row too (the seed of the same text), so deltas on its old seed
  translate; before R5.2 they were rejected as stale (the convergence simulation found it).
- **Comments** (§3.5): the reset's operation carries a `comment.reanchor` per open text thread (`remapToSeed`; a
  collapsed anchor stays collapsed as a zero-width anchor at the same offset; `resolve` now honours the refs' sides, which
  `anchorOf` always wrote as Before/After; in an empty text the thread becomes a block thread with "text changed").
- **Inbox:** `Notifier.rekey(oldKey, newKey)` (InAppNotifier: renames `source_key` and the target's `mentionId`, keeps
  read/archived; a recipient already holding the new key loses the old item). The reset plans one rekey per mention;
  the retyping pairing now rekeys to the **new** mention's key (notifications-api.md §2: a later removal retracts a key
  that exists).
- **Undo fallback** (§3.5): `UndoPrecondition.TextEpochIs`; after a reset "Undo anyway" writes the text from before the
  change. Seedless undo deltas get the local seed (so the server can translate them), and undo writes full text through
  the client rule (no local `~diff` ids, which a reset could leave different from the server's).
- **Editor:** an empty `unemitted` takes the stored seed; typing during a composition over a held-back state of a newer
  epoch falls back to the full-text rule; a typing write refused locally as a stale seed (the feed brought the reset
  between the editor's reload and its emit) is written as the editor's full text instead (`staleTextFallback`, base =
  the replica's version, so `reseededAt` makes it no conflict).
- **Metrics:** `SyncHealth.epochs` (soft/hard resets, translated operations, fallback copies since start; archive rows
  and bytes) and one log line per compaction run.
- **Not built (later steps):** title reseeds (not in R5.3 either), `text_moves` (R5.4), `/admin` UI for the epoch metrics (the
  health JSON and the log line have them), a forced-reset browser test (deploy.md gives the dev-server settings).
- **Known limit:** two pieces an offline device typed around text others deleted can swap order when both gaps collapse
  into one (§3.4 "What the user sees"; `EpochTranslationTest` asserts the order only without such deletes).

**Tests:** `EpochTranslationTest` (200 seeds: one or two resets, others typing before/after, partial delivery;
every undelivered typed character survives, order kept without deletes by others, idempotent, convergence in any
interleaving, `seen` carried, decodable states), `CommentAnchorsTest` (collapsed remap at start/middle/end, empty text,
offline anchors), `TextDeltaApplyTest` (reseed, lenient limit, `reseededAt` rule, `~diff` floor, undo fallback),
`MigrationTest` 17 → 18, `SchemaFixtureTest` (20 → 21 on every fixture), `EpochResetTest` (common, also native: hard
reset in the same commit, kill switch, soft skips open/busy pages, stale deltas through two resets + duplicates,
fallback copy after 90 days, stale delete copies only unseen text, comment anchors and offline comments, editText base
before the reset, inbox rekeys). Simulations with resets forced at tiny thresholds (`-Phiki.sim.reseedBytes`, default 48,
hard at 4×), 200 seeds each: `ConvergenceSimulationTest` 737 resets (348 hard), 296 translated, 0 fallbacks;
`FilteredSyncSimulationTest` 198 resets (82 hard), 54 translated, 0 fallbacks. `:app:editorFuzz` 200 seeds live with
a 600-byte hard limit and forced resets of every block in random rounds: 2,309 forced + 174 hard resets, passes.

## Built: R5.3 (live titles, 2026-11-28, branch `rtc-r5.3`)

Approved with question 5 (no carets in titles) and without title reseeds (they come once R5.2 is in).

**Numbers (merged with R5.2 on branch `claude/rtc-implementation-2a28b5`):** `OPS_VERSION` **24** (23 is R5.2's),
client migration **19** (18 is R5.2's), workspace schema **22** (21 is R5.2's); `FEED_COMPATIBLE_SINCE` stays 21. The
placeholders this branch had for R5.2's steps are gone; fixture `server22-accounts12` was written again after the
merge (it holds schema 21's `blocks.reseeded_at` and `text_epochs` too). Titles have no epochs: a title undo keeps
`UndoPrecondition.Always`, title deltas never get a stamped seed, and a title write past the state limit is rejected
(never applied leniently: only block text is reset).

- **Core:** `Change.PageTitleDelta(pageId, delta)` (`page.titleDelta`), `Page.titleVersion` / `Page.titleState`
  (additive JSON, absent when 0 / null). `PageTitles` (`TextApply.kt`) is `BlockTexts` for titles (seed of
  `(title, titleVersion)`, version 0 seeds as 1; limits: 1,000 characters, state 4 × text + 64 KB, 256 replicas, no lone
  surrogates added). `page.create` confirmed → title version 1; every confirmed title write counts it up (a rename to
  the same title writes nothing, as before). `page.rename` applies as a diff of the author's `~diff` replica
  (`PageTitles.diffOrPlain`), keeping its `PageTitleIs` undo; `page.titleDelta`'s undo is selective (`TextUndo` now
  works on `TextTarget`s: block text and titles, `TextTargets.kt`). Footprint as `page.rename`.
- **Client rule:** `LocalTextWrites` coalesces title deltas and gives reused clocks fresh ids; with `fullTextAsDeltas`
  (the editor) a `page.rename` becomes a `page.titleDelta` of the device's own ids. Other local writers (the sidebar's
  rename dialog, database row titles) keep `page.rename` and its "Undo anyway?". **Known limit** (the class of rtc.md
  "R2 backend", `pendingDiffBlocks`): such a rename's local `~diff` ids can differ from the server's when someone else
  edits the title in between; title typing on this device before the feed confirms the rename can then name a
  character that means something else there (misplaced, or rejected and kept for recovery). The simulation models it
  like blocks (`pendingDiffTitles`).
- **Storage:** client migration 19 (`SharedSchema.liveTitlesR53`, also on `snapshot_pages`), `RowSql` page columns,
  the writer's clock counter covers title deltas; `LiveJournal` / `LiveIntegration` join live title deltas into older
  feed rows exactly like block text (`TextTarget`).
- **Server:** schema 22 (same columns). **Relay rule** (A29): `page.titleDelta` is relayable; a row write of the page
  P itself is allowed when only its title changed (`LiveRelayRule.onlyTitleChanged`), so title typing, also mixed
  with typing in P's blocks, is relayed; a rename or a title delta with a move is not. **Gating:** the socket keeps
  its `hello` ops version; `LiveProtocol.minOpsVersionOf` (24 for an operation with a title delta) skips older
  sockets, which get the feed nudge. **Older apps:** they store page rows without the title state (they ignore it and
  only write `page.rename`, harmless); their feed cursors are sealed with a new format byte (`withoutTitleStates`, 3)
  and an app that updated to OPS 24 presenting one gets the whole state again, so it never seeds a title from a
  stale plain row. Title typing counts as typing for the live text budget (`PushAdmission`), the 7-day log retention
  and page activity (`TextLogFolding`) and the text metrics.
- **Editor:** `TitleReplica` + the title region of `PageEditorState`: the replica is built on the store's page row
  (`EditorStore.loadPage`) at open and on every reload; each keystroke becomes ops at once, also the web's and desktop
  IMEs' whole-text replaces (`MinimalFieldChanges` with the caret as tie-break, whole code points); emitted as one
  `page.titleDelta` with the block debounce (100 ms while others are on the page); remote title edits are integrated
  and patched in with minimal replaces, the selection mapped by ids; during an IME composition they are held back and
  written when it ends. The field shows the stored title exactly ("Untitled" as the empty field); spaces at its ends
  are trimmed on blur as an ordinary edit (before, the field hid them while typing). Without a readable row the old
  path stays (`page.rename`). No carets in titles. Sidebar, search, links and breadcrumbs keep reading `Page.title`.
- **Not built:** title reseeds (`page.reseedTitle`, with R5.2); the `HIKI_RTC_LIVE_TITLES` switch and the `hello`
  `features` list (§7, §10).
- **Tests:** core `PageTitleDeltaTest` (seed and versions, merge in either order, idempotence, rules and limits,
  rename as a diff merging with typing, selective undo of inserts and deletes with redo, client rule, coalescing and
  the reuse guard, convergence of 3 devices in random causal orders with duplicates: 200 seeds), `FootprintTest`,
  `SerializationTest` (golden JSON), `OperationPropertyTest` / `FootprintFuzzTest` with title deltas in
  `RandomChanges`; storage `MigrationTest` (17 → 19), `RebaseTest` (pending title typing under a remote rename and
  title typing, no reused clock), `LiveIntegrationTest` (live title join); server `LiveTitleSyncTest` (merge, feed
  carries the state, an OPS-23 app keeps syncing and an update starts over), `LiveRelayRuleTest`, `LiveRelayLeakTest`
  (title typing reaches only OPS-24 viewers that may view the page, never the hidden page's title, revocation
  mid-typing), `SchemaFixtureTest`, `ConvergenceSimulationTest` / `FilteredSyncSimulationTest` 200 seeds each with
  title deltas (553 / 501 committed); app `PageEditorStateTest` (title typing as one delta, trim on blur, Enter,
  remote title typing with pending typing and the caret, a platform keystroke as one minimal insert between equal
  neighbours, IME hold-back, selective undo after someone else typed) and `MultiEditorFuzzTest` with title typing (6 %
  of the actions, field or platform input; per round the field equals the replica; every title delta deletes only
  what the user removed and inserts no more than typed; at the end every title field shows the converged title).


## Merged: R5.2 + R5.3 (2026-11-28, branch `claude/rtc-implementation-2a28b5`)

Numbers as reserved: **OPS 24** (23 = R5.2), `FEED_COMPATIBLE_SINCE` 21, **client migration 18** = R5.2
(`reseeded_at`), **19** = R5.3 (titles), **workspace schema 21** = R5.2 (`EpochSchema`), **22** = R5.3. No placeholder
is left; fixture `server21-accounts12` kept, `server22-accounts12` written again (it holds schema 21's tables).
`MigrationTest` checks 17 → 18 and 18 → 19 separately.

- **Text apply:** one integrate/diff path for blocks and titles with both the length limit (titles: 1,000) and R5.2's
  lenient over-limit write (blocks only; a title past the state limit is refused, title reseeds are not built). `~diff`
  clocks start at the epoch floor for titles too (only keeps ids unique for a later title reseed). Selective undo works on
  `TextTarget`s: a block undo keeps `TextEpochIs` and the stamped seed of seedless deltas; a title undo keeps `Always`
  and an unstamped seed (titles have no epochs).
- **Crossed origins / undecodable states refused in apply:** `BlockText.validate` also checks crossed origins once the
  delta's own earlier inserts are in place (`TextDeltaError.CrossedOrigins`; checked on a copy, only for a delta with
  such an origin), and `BlockTexts.checked` refuses a state that doesn't decode back to its text. Pure, so every replica
  refuses the same delta; the wire stays `malformed` + detail (no new rejection reason for older apps),
  `TextWrite.Failed.kind` (`TextWriteFailure`) types it for logs and tests. A client can't corrupt a block or a title.
- **Link repair, then reset:** the server's follow-up operations apply leniently like the write they follow. Before, a
  raced link refresh that took a block past the state limit had its label repair **refused** (`state larger than …`),
  and the hard reset then seeded from the doubled label. Hard resets now judge every written block by its state after
  the follow-ups (`EpochResetTest.aHardResetAfterALinkRepairSeedsFromTheRepairedText`, which fails without the fix).
- **Editor fuzz seeds 11 / 58 (failed in batch runs, passed alone):** fuzz nondeterminism hiding a real bug. R5.2's
  forced resets called the server without `runBlocking`, so the test scheduler ran the clients while the server's
  writer thread worked, and the interleaving followed the machine's load; and every rerun was another scenario anyway
  (random UUIDv7 device ids decide CRDT tie-breaks). Now the call blocks, ids come from the seed
  (`IdSource.override`, null outside tests), the sync clients' jitter is seeded, and each seed prints a fingerprint
  (identical across runs). Seeds then reproduced alone (48, 128, 214: a caret that never resolved at the end) and
  showed the bug: the socket hub held its send lock while control messages waited for the message budget (up to
  10 s), so caret updates, meant to go outside the control pace, waited behind a burst of pushes. Pacing now has its
  own lock (`SyncSocketHub.paceMutex`).
- **Deterministic seeds found one more:** non-live seed 9: an edit without a change list (programmatic, or an input path
  that reports none) became a plain diff, which kept the first of two equal characters (decomposed "ñ**ñ" → "n": the
  first tilde stayed, the second, never selected, was deleted). A pure insertion or deletion there now goes where the
  caret is (`MinimalFieldChanges`, as titles do), in whole code points (`PageEditorState.typingDiff`,
  `PageEditorStateTest.anEditWithoutAChangeListDeletesWhatWasReplacedWhereTheCaretIs`).

## Built: R5.4 (block moves, 2026-11-29, branch `rtc-r5.4`)

Scope as approved (question 8): Enter, Backspace merge, Delete-at-end merge and cross-block delete; paste and the
outline/drag paths keep creating blocks. **OPS 25** (`CoreProtocol.MOVES_OPS_VERSION`), **workspace schema 25** (23 when built; renumbered at the merge, see "Numbers after the 2026-11-30 merge")
(`text_moves`), **no client migration** (no row field is new: older apps read moved blocks as ordinary states, so
nothing is sealed), `FEED_COMPATIBLE_SINCE` 21, `minOpsVersion` 21, accounts.db unchanged. Fixture `server25-accounts13`.

- **Core** (`text/TextMoves.kt`, `text/TextRouting.kt`, `operations/MoveEdits.kt`): `Change.BlockSplit(blockId,
  newBlockId, position, after?, seed?)` and `Change.BlockMerge(blockId, into)` as §5.1. A move works on items (characters
  with explicit origins) and rebuilds both states with runs merged as far as the origins allow. **Append** when the target
  holds none of the moved ids (outside left origins → the target's last item, outside right origins → the end; origins
  inside the moved items are kept, so a late insert between two moved characters lands where it would have); **revive in
  place** otherwise (moved ids take back their tombstones, others are placed after the previous revived one). Split then
  merge restores the exact characters (`TextMovesTest`). **Qualification** (§5.3): `seed` → `seed:<tag>`,
  `<device>~diff` → `<device>~diff:<tag>` with the block id's 16 bytes as 22 base64url characters, so a qualified name is
  at most 64 characters: an older app's local apply refuses longer names in a `block.delete`'s `seen`, so §5.3's
  `:<blockId>` would have broken deletes on OPS-24 apps. `BlockTexts.deviceOfReplica` reads qualified names. A move
  whose visible ids the target shows already is refused (never for workspace-unique ids). A merge of a block without live
  text only trashes it (a second merge of the same block adds nothing: `concurrentMergeDuplicates`). An existing
  `newBlockId` takes the items back (undo of a merge; also when someone restored it meanwhile). Inverses: split → merge
  back; merge → split of the target before the first merged-in character into the restored block (and a delete again
  when it was merged from the trash). Comments (§5.4, `carryCommentsOnMove`): threads whose start moved go along with
  renamed ids; a range across the split point stays (shortened by the tombstones); a merged block's block threads become
  text threads on the merged-in text. Footprints in accounts.md A20. Relayed live only to OPS-25 sockets
  (`LiveProtocol.minOpsVersionOf`).
- **Server** (`TextMoveSchema.kt`, `SyncService.prepareMoves`, `recordTextMoves`, `prepareEpochs`): apply reports moves
  through `ApplyContext.textMoves`; the writer stores them in `text_moves` (indexes on source, target and id; pruned with
  the epoch archive). Before the translation of §3.4, `prepareMoves` routes (`TextRouting`): an insert goes where its
  left origin went unless its right origin stayed (made after the move), one at the start of a merged-away block where
  its right origin went, deletes where their characters went; **routed inserts are recorded as moves too** (the author's
  next typing names them in the old block), and an id the named block never held on the server (the author's own view
  put it there) is looked up by id. A split whose `after` moved splits the holder (new block right after it, the holder's
  seed then). Deltas after a move in the same operation aren't routed (their author knew it). Routed operations aren't
  relayed. A merge into a block deleted meanwhile keeps a conflict copy of the merged text.
- **Moves and resets (R5.2):** a split carries its source's `seed`; made on an older epoch, its `after` and the
  qualified ids its new block's deltas name are translated through the source's archive. An id a device names in a
  block that the block's current epoch doesn't hold (moved characters of an older epoch of their source) is carried
  through the archives of the block a qualified name says or of the blocks that moved text into it (`MovedIdCarrier`).
  `archiveSeedMoves` also archives a plain block's seed that moved before a state was written in the same operation
  (found by the convergence simulation, seed 132).
- **Safety net:** an operation with a move, one the server rewrote, or a delta on moved text (qualified ids, a block in
  `text_moves`, the author's own unknown characters) that is refused for unknown origins or deletes is re-anchored
  (`sanitizedForMoves`: unknown origins dropped, then uncrossed; unknown deletes dropped) and applied: a device's view
  can hold ids the server placed elsewhere, and typed text must not be refused for that. Counted in
  `SyncHealth.epochs` (`textMoves`, `routedOperations`, `moveRows`); states still never fail to decode (`checked`).
- **Editor** (editor.md "Moves"): `MoveEdits` from the same `BlockEditing` results, with the ids of the active block's
  replica or of stored states this editor hasn't changed since the last reload; the old compound otherwise
  (`writesMoves = false` forces it). Typing appends anchor on the last visible character (`BlockText.insert(…,
  afterVisible)`, also the client rule and move markup): an append after trailing tombstones a split left would be routed
  into the new block. The store's full-text fallback now also answers unknown origins (`FALLBACK_DETAILS`), and the editor
  drops its replica when the fallback was written (`SubmitResult.Committed.wroteFallback`). **Not built:** the editor's
  own routing of unemitted typing in a relayed move (the server routes it; the feed corrects the editor within a cycle),
  the `HIKI_RTC_MOVES` switch and the `hello` `features` list (§10; R5.3 skipped its switch too), `Block.mergedInto`.
- **Also fixed on the way:** an insert and a delete of the same character in one operation undid to a re-typed character
  (the inverse ignores deletes of characters the same operation inserted).
- **Tests:** `TextMovesTest` (qualification, split/merge revive, routing, at the split point, second merge, 200-seed
  fuzz of typing, deletes, splits, merges and routed late deltas: every state decodes, no duplicate id, no
  workspace-unique id visible twice), `BlockMoveApplyTest`, `FootprintTest`, `SerializationTest`, `OperationPropertyTest`
  / `FootprintFuzzTest` with moves in `RandomChanges`; server `BlockMoveSyncTest` (common, also native: routing, concurrent
  merges, holder splits, merge into the trash, older apps' Enter, reset targets), `LiveRelayRuleTest`,
  `LiveRelayLeakTest` (splits reach only OPS-25 viewers that may view the page), `SchemaFixtureTest`;
  `ConvergenceSimulationTest` (even clients move, odd ones delete + create; 121 moves, 21 routed) and
  `FilteredSyncSimulationTest` (65 moves, 8 routed), 200 seeds each; `PageEditorStateTest`; `MultiEditorFuzzTest` with
  `concurrentMergeDuplicates` failing and a move-aware lost-text check. Runs: `:core:jvmTest`, `:storage:jvmTest`,
  `:server:jvmTest`, `:app:jvmTest`, `:app:compileKotlinWasmJs`, `:server:compileKotlinLinuxX64`,
  `:server:linuxX64ReleaseTest` pass; `:app:editorFuzz` live seeds 1–300 (1,074 move writes) and non-live seeds 1–200
  (663 move writes) pass, `concurrentMergeDuplicates=0` throughout. The last fixes: a late relay of a move (seed 266,
  below) and crossed origins on moved text re-anchored by the safety net (live seed 95, non-live 106; elsewhere a
  crossed delta stays refused, `BlockMoveSyncTest.crossedOriginsOnMovedTextAreReanchoredNotRefused`).
- **Live relay of moves (live editor fuzz seed 266):** a relay can land after a feed that already holds its operation
  (the server commits, a feed reads, then the relay arrives). That is the R3 live path as it was; it was harmless while
  every relayable kind was idempotent (text deltas, deletes, restores), but a split replayed after later edits moved
  their text out again and restored its block, so a viewer kept rows the server never had. `LiveIntegration.applyLive`
  now leaves a move whose effect the confirmed state shows (a split whose new block exists, a merge whose block is in
  the trash) to the feed (`LiveIntegrationTest.aLateRelayOfAMoveTheFeedAlreadyHoldsIsNotAppliedAgain`).
- **Browser findings of 26.11.5.1** (`rtc-r5.4-browser-findings.md`, fixed 2026-11-29):
  1. *Remote split while someone types in the moved tail; 4: the caret stayed in the source block.* The editor didn't
     follow a move: its field kept the text from before, its next full-text write put the moved text back (a stale base,
     so a conflict copy per keystroke). `PageEditorState.followMovedCaret` (on every reload): when the stored active block
     no longer shows the character left of the caret but another block on the page does (named as that block names it:
     qualified for seed and `~diff` ids), the editor follows it there. Unsent typing anchored on moved characters is
     carried (re-named, anchored on the target's state) and written to the target at once; typing that anchors on
     characters that stayed is written to the source. Field, caret (same character), focus and the replica move along.
  2. *Remote merge dropped the typist's focus* (the active block left the page, so `activeBlockId` became null): the same
     follow keeps the caret on its characters in the target block, focus kept.
  3. *Mis-anchored fast typing.* Not reproduced in the JVM (`aFastBurstWithEnterAndReloadsKeepsEveryCharacterInOrder`,
     web-style whole-text input at 30/80 ms with Enter and reloads, passes before and after). Changed: an append now
     anchors between the last visible character and the item right after it (before, the open right origin left the
     place relative to trailing tombstones to a tie-break). Lead for the next browser run: seq 186's "originRight = the
     character right after originLeft" is the shape the server's §5 safety net writes when it re-anchors a delta it
     would otherwise refuse (it logs `…was re-anchored`); the browser run's "0 rejected operations" fits that. If the log
     shows such lines, the cause is the client delta the net repaired, and the net may need to refuse instead.
  JVM reproductions in `PageEditorStateTest` ("Remote moves under the typist"); live fuzz seed 40 (a reset of the target
  between the follow and the next write) is why carried typing is written at once.
- **Browser retest of 5fd143f5 (1a/1b/1c, 2, 3 still failing): the web's interleaving.** `reloadFromStore` read the
  blocks in a loop until no local write happened meanwhile, but then suspended once more to read the page row (live
  titles, R5.3, commit 17aaddc0). On the web a suspension lets the debounced write and keystrokes run: a write there left
  the blocks stale, and the replica was rebuilt without the just-written characters, so the field lost them, the caret
  jumped back one character, and the next keystrokes anchored on the wrong neighbours (1a's "BEN- before", 1b's insert
  at the block start, 3's batch "not counting" its own earlier insert). The JVM tests reload with `runBlocking`, where
  nothing runs in between, so they never saw it. **This race is in production (26.11.5.0, master 451f2ff5).** Fix: the
  page row is read inside the loop; nothing suspends between reading and rebuilding. `aWriteDuringTheReloadsPageReadKeeps
  TheTypedTextAndTheCaret` drives the web's order (a hook on the test store runs the write during the page read) and
  failed before. The move follow (1c, 2) also works now without a matching replica (right after a write). The core delta
  builder was checked separately (`BatchedTypingTest`: two-insert batches at the block end, coalesced or not, with and
  without trailing tombstones) and is correct. **Not verified in a real browser yet.**
- **Fast typing on the web (browser bisect: every release since 26.11.3.0), found with a console trace of the field.**
  Not the delta builder: the ops recorded exactly what the field showed. Compose's web input (`DomInputStrategy`,
  `NativeInputEventsProcessor`, CMP 1.13) applies the DOM's `beforeinput` events once per animation frame, each
  `insertText` as `[SetSelection(target range), CommitText]`, the target range being the hidden contenteditable's caret
  when the event fired; the element is updated from the field only later (`updateState`). When the field's state reaches
  it after the browser has taken the next key, that key's range is an older caret, and the key lands one character (two
  with three keys in a frame) before the caret: traced `orig 'burst 1 '(8) → 'burst 1q '`, field caret 8, key at 7.
  Every later key follows the moved caret, so the skipped characters drift to the block end and Enter takes them along.
  Under load (three tabs) 9 of 10 bursts at 30 ms; Backspace takes the same range path. Fix: `StaleWebCaret` (web only)
  in the block's and the title's input transformation: a platform edit (one replace of the whole text) that is a pure
  insertion, or the deletion of the one character before the caret, somewhere else than at the field's own collapsed
  caret (`originalSelection`, which the session's commands were applied to) is redone at that caret. A real caret move
  reaches the field as its own edit first; not during an IME composition. `aWebKeystrokeAtAnOlderCaretIsTypedAtTheFieldsCaret`
  and `aWebBackspaceAtAnOlderCaretDeletesBeforeTheFieldsCaret` (`typeAtStaleWebCaret` replays the session's batch) failed
  before. Second form, found because the first fix alone still left 8/10 damaged once the console trace (which slowed
  the page) was gone: right after a typed key the session writes the same text again with its older caret one character
  back (a rare-log build counted 21 in 10 bursts), and the next key went there, unrecognisable as misplaced. Such a
  selection edit within 250 ms of typing keeps the field's caret (`aWebSelectionEditOneBackRightAfterTypingKeepsTheCaret`,
  failed before); a move further back is taken. Hiding the DOM's target ranges from Compose instead (a `beforeinput`
  capture listener) made it worse, 10/10: the session's own caret is just as old. Browser, final build: 10 bursts at
  30 ms with three tabs and 5 lines at 70 ms, 0 damaged in two runs (9/10 and 8/10 before).
- **1b: conflict copies and the tail written back (browser, 3 people).** Ben typed at the end while Anna split before it.
  The relayed split reached his store; the server routed his sent characters to the new block, and its feed brought rows
  where the old block never had them, so his next delta (anchored on them) was rejected locally (`UnknownOrigin`) and the
  store wrote the editor's full-text fallback: the moved tail back into the old block, on a stale base, a conflict copy per
  write; and `wroteFallback` dropped the replica, so the follow had nothing to work with. The root: the rebase kept
  pending typing that names routed characters in the outbox unapplied ("the server will reject it the same way"; it
  routes it), so those characters were in no block here. Fix: the rebase's re-apply and the local writer route such a
  delta like the server (`TextRoutingOnPage`: `TextRouting.route` with a locator over the page's other live blocks,
  seed and `~diff` ids under their qualified names; see the next item); the outbox keeps a re-applied operation as
  written. `RebaseTest.pendingTypingAfterRoutedCharactersIsRoutedWithThem` and
  `LocalOperationWriterTest.typingAnchoredOnOwnCharactersAnotherBlockHoldsIsRoutedThere` failed before. A fallback still
  written logs `Hiki: wrote the editor's full-text fallback after … (routing: …)`.
- **Scenario 2 and 1b's caret: the store didn't route.** The editor reloads when typing pauses. By then the typist's
  last characters were in no live block of her store: written after the move reached it, anchored on characters it
  moved, they went to the old block's tombstones (in the trash after a merge), while the server routed them to the
  target. `followMovedCaret` found its anchor nowhere: after a merge the editor ended editing (no focus, the next keys
  lost); after a split it stayed in the source. A first fix carried such "typing in transit" along from the editor; the
  live fuzz (seeds 31, 188) showed it re-writing characters that were in a block after all, so it was replaced: the
  store routes every `block.textDelta` whose left origin or deleted character isn't visible in its block but is held by
  another block of the page (only a move puts a device's id there), when writing and in the rebase's re-apply, like the
  server (`TextRoutingOnPage`; not an operation that splits or merges itself, nor undo templates). The typing is then
  in a live block and the follow finds it. `LocalOperationWriterTest.typingAnchoredOnCharactersAMergeMovedGoesToTheTarget`
  and `PageEditorStateTest.aRemoteMergeWhileTypingContinuesFollowsWithTheTypingWrittenSince` failed before.
- **Open, seen once:** in one of six scenario-2 setups on the final build, Anna's setup line "merged away a" (typed at
  80 ms right after Enter) lost its "e" ("amrged"). Not reproduced in 10 more lines typed right after Enter (`bursts`)
  nor in four more setups; no fallback was written and the server logged nothing. Lead: typing right after Enter
  (TypingHold's replay, the new block's replica built after the split's write).
- **Driver** (`tools/rtc-browser-test/`): `rtc_browser_driver.py` and `run_build.sh` (a release archive or `local`: the
  built server and web bundle), `HIKI_TRACE_FILE` for the pages' console, scenarios after the setup (`SCENARIOS`), the
  `caret` step one person at a time (the browser's contexts share a clipboard: parallel reads returned the same text),
  1a/1b on the shared Projects page (the setup shares only Projects, so 1a/1b on Start typed into pages Ben and Cleo
  could not see). Final build (acaae59e): typing 0/10 bursts and 0/5 lines damaged; 1a and 1b in three fresh setups
  and scenario 2 in six merges pass with the carets (1a: Ben in the source, Cleo in the new block; 1b: Ben in the tail,
  Cleo in the source; 2: Cleo in the target, her "XYZ" there) and focus right, no conflict copies, no fallback written,
  no server warnings; one setup line lost a character (the open item below).
- **Open:** paste and typing over a cross-block selection stay copy + delete
  (scope), counted as `legacyCopyDuplicates`. Found on the way, R5.2-era: the fuzz's forced resets of every block make
  stale-epoch moves far more frequent than production (resets only touch blocks idle 30 minutes on no open page).

## Numbers after the 2026-11-30 merge (R5.4 renumbered)

Master took the next workspace schema numbers for two non-RTC changes so it stays contiguous and deployable:
**workspace schema 23** = device owner (`devices.principal_key`, security review S1, `DeviceOwnerSchema`),
**24** = page-level "May add agents" (`access_entries.may_add_agents`, accounts.md 17, `AccessSchema.pageAgentsMigration`);
**accounts.db 13** = guest accounts (guest-accounts.md §10). No OPS or client migration numbers were used.

**R5.4 moved from workspace schema 23 to 25** when master was merged into `rtc-r5.4` (release 26.12.2.0):
`ServerSchema.VERSION` 25, `text_moves` under migration key `24` (24 → 25), `SchemaFixtureTest` checks it ("Schema 25"),
and its fixture is `server25-accounts13` (written with `writeFixture`; `server23-accounts12` dropped; `server24-accounts13`
stays as master wrote it, so a 26.12.1.0 data dir is tested to migrate to 25). It keeps **OPS 25** (nothing else took an
OPS number) and needs no client migration.

## Seed 1385: a checker false alarm, not lost text (2026-12-11)

`ConvergenceSimulationTest` failed for seed 1385 alone ("typed character …@0 of block …07 lost at 41 without being
deleted"), on master, on 49dcf99b and on the released 26.12.8.0. **No text was lost; the CRDT-aware lost-text check
(§9, rtc.md §8) was too narrow.** The log, by sequence:

- An earlier operation trashes block 07 (its text stays, as for every deleted block).
- 36: device D, which hadn't pulled that, types "c0-4" into 07 as a `block.textDelta`. 37: the server copies it
  ("⚠ Conflict copy from … c0-4", rtc.md §2.5, typing into a deleted block).
- 41 (D, still with 07 live in its view): `block.merge` 07 into 03, then `block.editText` 03 with 03's old text "c2-3"
  (the simulation's full-text write sometimes writes a block's text as it was) at 03's current `baseTextVersion`. The
  merge moves 07's characters, D's own "c0-4" among them, to 03 (§5.1); D's full-text write in the same operation
  replaces them.

So D's typed characters left 07 and are not in 03 afterwards. The check accepted a vanished typed character only if a
delta named it or the *same* block got a full-text write, and looked for moved ids only in the blocks *after* the
operation; a merge into a block the same operation full-text writes fell between the two. The product is right: the
characters were D's own (in its view, deleted by its own write), the text of 03 that D overwrote was informed
(`baseTextVersion` current), and D's typing is in the copy of 37 anyway.

No client sends this combination: the editor's Backspace/Delete merge (`MoveEdits`) is a merge plus optional markup
deltas on the *source*, never a full-text write of the target. Only the simulation's random operations (a merge, then an
`editText` that picks the target) produce it; one seed in 5,000 hit it.

**Fix (checker only, no OPS or schema change):** a typed character that a `block.merge` / `block.split` of the operation
moved into a block the same operation full-text writes counts as knowingly deleted by that write if its device had seen
it (its own, or inserted at or before the device's last pulled sequence). An unseen one still fails the check: that would
be a real loss, since the uninformed-overwrite copy compares only the target's text before the operation.
`BlockMoveApplyTest.aMergeIntoABlockTheSameOperationRewritesDropsOnlyWhatItsDeviceHadInView` replays the sequence on
the core apply.
