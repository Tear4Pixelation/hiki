# Iterations: backend progress

Design: [iterations.md](iterations.md). Seam: [iterations-api.md](iterations-api.md). Branch: the backend worktree
(`worktree-agent-a8f557a593ee1b643`), based on the design branch + master 49dcf99b.

**Version numbers taken** (master had OPS 26, workspace schema 26, client schema 20, accounts.db 15):
OPS **27**, workspace schema **27**, client schema **21**, accounts.db **16** (`published_versions.iteration_id`).

## Done

- [x] Decision 3 → message required (iterations.md, mockup default).
- [x] Seam doc `iterations-api.md` (commit "Iterations seam: …").
- [x] Core `io.hiki.core.iterations`: models, `SnapshotCapture` (+ `columnPath`), `IterationDiff`, `IterationRestore`
      (page / block / property / row values / copy), `SnapshotObjects` (content-addressed, 256-row chunks, SHA-256),
      `IterationApi` paths; `WordDiff`. Tests: `IterationCoreTest`, `FootprintTest`.
- [x] Operations (OPS 27): `page.saveIteration` (alone in its operation), `iteration.edit`, `iteration.delete`,
      `iteration.keep`; row kind `pageIteration`; footprints per decision 16 (Published system-only, Agent kind only
      by an agent); accounts.md A20 rows.
- [x] Server: schema 27 (`page_iterations`, `iteration_objects` with ref counts, `iteration_files`), capture in the
      commit (`IterationStore`, `ServerFrozenRows` evaluating database views as the author), feed part 20 left out
      for OPS < 27 (cursor format 5), routes list / snapshot (ETag, 304) / diff through `DeviceGate.iterationBody`,
      redaction at read time (`IterationReads`), purge releases objects, retention job (`IterationRetention`, daily
      04:30, automatic kinds after 90 days unless kept). Fixture `server27-accounts15`.
- [x] Client: schema 21 (`page_iterations`, `iteration_cache`), staging/purge, `SyncTransport.workspaceGet`,
      `SessionSync.workspaceGet`/`isConnected`, `SqliteHikiStore` cache (LRU 50 MB), `PageEditing.submitAsOneUndoStep`
      / `undoNewest`, `StoreIterationsBackend` (list, Now, read, diff, restore with "Before restoring" + one undo
      group, copy, edit, delete, keep, cancel = delete of the pending save).
- [x] MCP: `list_iterations`, `read_iteration`, `diff_iterations`, `save_iteration`, `restore_iteration` (saves
      "Before restoring" first; never writes values/types the agent can't edit), Agent iteration before an
      `update_page` replacing/deleting > 10 blocks. accounts.md tool table.

Tests run (all green): core `IterationCoreTest`, `FootprintTest`; storage `MigrationTest`; server
`IterationSyncTest`, `McpIterationsTest`, `mcp.*`, `SchemaFixtureTest`, `OutgoingPathsTest`,
`WorkspaceIsolationLeakTest`, `CanaryLeakTest`, `PurgeTest`, `LiveRelayLeakTest`. Compiles: `:app:compileKotlinJvm`,
`:app:compileKotlinWasmJs`, `:server:compileKotlinLinuxX64`.

## Not done (gaps)

- [x] Publishing (decision 14): a page/subtree site's version saves a "Published" iteration of its root page
      (system operation, message = label, body = note); `published_versions.iteration_id` points to it; deleting the
      version deletes it. Fixture `server27-accounts16` (replaces the unreleased `server27-accounts15`).
- [x] Move across workspaces: live iterations travel as system saves carrying their snapshots (rewritten to the
      target's ids), times, authors, Keep and "Moved from"; a move keeps ids, a copy derives new ones; Undo brings
      them back; files only old iterations show are copied too (`MoveIterationsTest`).
- [x] Quota: objects live in the workspace database, so `StorageQuotas` counts them by unique stored bytes; a full
      workspace accepts iteration deletes and un-keeps. The file collector keeps files a live iteration names.
- [x] Now row from local data: `ViewFrozenRows` (core) over any view engine; `HikiSession.iterationFrozenRows()` →
      `StoreIterationsBackend(localRows = …)` (wiring is the UI branch's).
- [x] Objects DEFLATE-packed behind a 0x00 marker when smaller; unmarked (older) objects read as before.
- [x] `LockedStateView` forwards the iteration queries (the UI branch's fix, same text) + `IterationStoreTest`.

## Still open

- [ ] "Don't save" on a Waiting row = save followed by delete (the coordinator is asking the user).
- [ ] Restoring a deleted published version doesn't bring back its iteration (deleted with the version).
- [x] A move's quota check counts the moving iterations' stored bytes (`MoveIterationsTest`).
- [x] 200 seeds each: `ConvergenceSimulationTest` and `FilteredSyncSimulationTest` pass (2026-12-11).
- [x] A deleted published version's iteration becomes "Unpublished" (`iteration.setPublished`, `unpublishedAt`), Published
  again on restore (`PublishApiTest`).
- [x] The move preview's `bytes` is the quota check's figure (rows + images + iterations).

## Notes

- Without `localRows`, the device's Now row keeps the latest iteration's frozen rows (row changes from the server's
  diff when online).
- Backups include iterations: their tables live in the workspace database.
