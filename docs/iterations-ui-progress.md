# Iterations UI: build progress

Resume notes for the Iterations UI worktree (spec [ui-iterations.md](ui-iterations.md), design [iterations.md](iterations.md)).
Branch: `worktree-agent-a993dbe85983fae66`, based on `worktree-agent-a6613d90e8f9d4adf` (master 49dcf99b + design).

## Steps

| # | Step | State |
|---|---|---|
| 1 | Base branch, frozen mockup copy `Protiki/iterations/`, UI spec `ui-iterations.md` | done |
| 2 | Seam: the backend's seam files (a9256a88, model update d59354c3) + TEMPORARY `FakeIterationsBackend` | done |
| 3 | Shell wiring: top-bar button, sidebar page menu, palette, Ctrl+Alt+S / Ctrl+Alt+H, Esc, back entries (e496c68a) | done |
| 4 | Save dialog (message required), Edit message, Delete, Restore, Not available offline dialogs (0061b376) | done |
| 5 | Panel (wide side sheet / phone full screen): Now row, day groups, rows, ⋮ menus, footer, sync states | done |
| 6 | Old iteration read-only view (read-only editor over the snapshot) with banner, phone "← message" bar | done |
| 7 | Diff view: summary, properties, blocks word-level, collapsed runs, database rows; per-item restore | done |
| 8 | Restore flow: confirm dialog, one undo step, snackbar Undo; copy to new page; delete/keep | done (copy refused by the fake) |
| 9 | `IterationsUiTest` (6, desktop + phone), `IterationsScreenshotTest` (24 PNGs in app/build/iterations-screenshots), wasm compile | done |
| 10 | Backend branch merged (e173a27a); `StoreIterationsBackend` in `HikiApp` (`rememberIterationsBackend`), fake in jvmTest only; `StoreIterationsAppTest` vs the in-process server (740a4160) | done; merge again when the backend's publish/move/quota fixes are done |
| 12 | Canvas pages on their canvas: old view read only, comparison with card marks (Added/Changed/Removed/Moved) and per-card restore; `IterationCanvasTest`, `IterationCanvasScreenshotTest` (c7cf4cf9) | done |
| 13 | Backend daa16186 merged by the coordinator (1c48b1f8); `localRows = session.iterationFrozenRows()` in `IterationsWiring.kt` | done |
| 14 | "Unpublished" badge prepared (`IterationTexts.isUnpublished`, false until the seam has it; neutral outlined lead and pill, title without "Published"); footer sizes in the move's format (base 1024) | done: reads `IterationEntry.unpublished` (backend merge 0c486da4); Keep / "Unpublished ones go after 90 days"; tests `IterationTextsTest`, `IterationsUiTest.anUnpublishedVersionShowsItsNeutralBadgeAndKeep` (publish → delete → restore end to end is covered server-side by `PublishApiTest`; the embedded server has no system-write hook for an app test) |
| 11 | Phone dialogs (Save, Restore, Edit message, Delete) docked to the bottom above the keyboard (user, 2026-12-11) | done |

## Seam status

Real backend: the backend branch `worktree-agent-a8f557a593ee1b643` is merged; `HikiApp` provides
`StoreIterationsBackend` (`iterations/IterationsWiring.kt`). `FakeIterationsBackend` lives in jvmTest and is swapped in
through `LocalIterationsBackendOverride` (`WithFakeIterations`) for the UI tests and screenshots.

Fixed on this branch (tell the backend): the client store's `LockedStateView` didn't forward `pageIteration` /
`pageIterationsOfPage`, so the app listed no iterations at all.

## Notes

- Over-the-page panel steps aside for an old view (found by the block-restore test: the overlay covered the restore
  buttons at 1280 dp).
- Phone dialogs dock to the bottom (`ShareSmallDialogFrame(docked = true)`), right on the keyboard.
- "Don't save" on a waiting row stays as the backend does it (save, then delete; user, 2026-12-11).
