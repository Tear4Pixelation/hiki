# Iterations: UI

> Status: **approved 2026-12-11** with every ★ recommendation of the mockup's Alternatives panel (decisions 1–20 of
> [iterations.md](iterations.md) §17) **except decision 3: the message is required** (Save stays disabled until a message
> is typed; automatic iterations show their generated message). Review round 1 added the top-bar button, the Now row's
> Compare and Save, the back arrow / Esc / system back out of every old view, and the phone section.
> Mockup: `mockups/iterations.html` (served on 18762); **frozen reference copy `Protiki/iterations/iterations.html`**.
> Design: [iterations.md](iterations.md) (§4 list, §5 view, §5a phones, §6 diff, §7.5 sync states, §8 databases, §9
> restore). Seam: [iterations-api.md](iterations-api.md). Build progress: [iterations-ui-progress.md](iterations-ui-progress.md).

Code: `app/src/commonMain/kotlin/io/hiki/app/iterations/`.

## 1. Entry points

| Where | What |
|---|---|
| **Top bar** (wide and medium) | 40 dp icon button `history`, tooltip "Iterations (Ctrl+Alt+H)" (⌘⌥H on Apple). Toggles the panel; **selected** while it is open (`secondaryContainer` / `onSecondaryContainer`, `selected` semantics). In the real bar it sits **between the Comments button and Share** (the design's "between Share and the comments button"; the app's bar reads facepile · Comments · Iterations · Share · sync · Undo · Redo · Outline). |
| **Top bar** (phone, < 600 dp) | The same button in the compact top app bar, before Share (☰ · title · … Comments · **Iterations** · Share · sync · undo · redo). The real phone bar has no ⋮; see §8 "Deviations". |
| **Page menu** | The page's ⋮ menu is the **sidebar row's More menu** (the app has no ⋮ in the top bar). A group after Export…: **Save iteration…** (`commit`, trailing "Ctrl+Alt+S") and **Iterations** (`history`, trailing "Ctrl+Alt+H"). Without OPS 27 on the server both show disabled with the supporting text "Needs a newer server". |
| **Command palette** | "Page: Save iteration" (keywords: commit, snapshot, version, checkpoint) and "Page: Iterations" (history, versions, compare, restore), with the shortcut labels. Save is listed only with Edit. |
| **Shortcuts** | **Ctrl+Alt+S** opens the Save dialog; **Ctrl+Alt+H** toggles the panel (Cmd+Option on Apple). Ctrl+S is not used. |

## 2. Save dialog

- `ShareSmallDialogFrame` (M3 basic dialog, `surfaceContainerHigh`, 28 dp corners, 440 dp, at most window − 24 dp),
  opening like ShareEntry.kt (card fade + scale 0.95, rows staggered). Title **"Save iteration"**.
- **Message** field (outlined, single line, ≤ 500 characters, focused at once so the keyboard comes up on touch),
  supporting line **"Required"** at the start and "*n* / 500" at the end. **Save is disabled until the message has a
  non-blank character.** Enter saves (when enabled); Esc / scrim cancel.
- Under the field the change box (`surfaceContainerHighest`, 16 dp corners): "Since “*last message*”: 2 changed · 1 added
  · 1 property · 1 row" with **Review changes** (text button; closes the dialog and opens the comparison latest → now),
  and the second line "This page only. Database rows are kept as their values." With no changes: "No changes since
  “*message*”" and the confirm button reads **Save anyway**.
- Offline: a note row (`cloud_off`) "You're offline. The iteration saves when you're online, and will include changes
  others make until then."
- Actions: **Cancel** (TextButton) · **Save** (FilledTonalButton, `ConfirmButton`).
- After Save: snackbar "Iteration saved “*message*”" with **Show** (opens the panel) when the panel is closed; offline:
  "Saves when you're online".
- **Phones:** the dialog sits **docked above the on-screen keyboard** (its centring box ends at the keyboard's top,
  `onScreenKeyboardBottomInset`), so the field and the actions are never covered.

## 3. Iterations panel (wide) / list (phone)

- **Wide and medium:** a 360 dp M3 standard side sheet on `surfaceContainerLow` beside the page (inline from the
  comments panel's inline width, else over the page with elevation and start corners), like the comments panel. Head
  "Iterations" (Title Large) and Close (`close`). Opening it closes the comments panel and the other way round (one side
  sheet at a time).
- **Phone:** the list is **full screen** over the page (`surface`), head "← Iterations"; the arrow and the back gesture
  close it.
- **Now row** (first): `edit_note` lead, "Now", "*n* changes since “*message*”" / "No changes since the last iteration"
  (wraps on phones). A second line, end-aligned, with **Compare** (TextButton, `compare`; opens latest → now; disabled
  without changes) and **Save** (FilledTonal, `commit`; opens the Save dialog; hidden without Edit). **Clicking the row
  itself does nothing.** End padding 12 dp so Save lines up with the rows' ⋮.
- **Day groups** ("Today", "Yesterday", "Dec 9"; Title Small, `onSurfaceVariant`), then rows newest first in a
  segmented list (`surfaceContainer`, 4 dp inner corners, 16 dp outer). A row: 40 dp lead circle (`commit`; Published:
  `public` on `tertiaryContainer`; Unpublished (a published version deleted): `public` outlined, neutral, pill
  "Unpublished", title the bare message; Before restoring: `settings_backup_restore` outlined; Agent: `smart_toy` outlined;
  waiting: `schedule` on the warn container), message (Body Large, one line, ellipsized; Published rows read "Published
  v2.3"), then the kind label pill and "Jan · 14:02 · 4 changes" (+ " · Restored from “…”", " · Moved from *workspace*") (Body Medium, `onSurfaceVariant`, never italic). Min
  height 64 dp (72 dp on touch). **The whole row opens the iteration read-only**; the row being viewed is
  `secondaryContainer`; the "from" row of a comparison has a 2 dp `primary` ring.
- **Row ⋮** (`HikiMenu`, the app's menu; anchored, flips above when there is no room, also on phones):
  1. Open · Compare with now · Compare with previous · Compare with… (then pick a second row: the list shows "Pick an
     iteration to compare with “*message*”" with Cancel; Esc cancels)
  2. Restore… · Copy to new page
  3. Edit message · Keep / Don't keep (automatic kinds only, supporting "Automatic ones go after 90 days" / "Kept until
     deleted") · Delete (danger; Published ones disabled "Delete the published version first")
  Offline and not cached: the view/compare/restore/copy items disabled with "Not available offline". Long-press on a
  row opens the same menu on touch.
- **Footer:** `cloud_done` "12 iterations · 84 KB" (sizes as the move's storage figures: base 1024, one decimal); offline `cloud_off` "Offline. Iterations saved here wait for the
  connection; iterations you opened before can be viewed."; old server `info` "This server is older and doesn't keep
  iterations yet. Ask your admin to update Hiki." (and the Save button and menu items disabled).

### 3.1 Sync states (§7.5)

| State | Row |
|---|---|
| Saved offline, waiting | group "Waiting to sync" on top; lead `schedule`; label "Waiting to sync"; second line "Saves when you're online"; row click does nothing; ⋮: Edit message, Don't save (danger) |
| Offline, not cached | lead and message at 38 %; second line "Not available offline"; click opens the info dialog "Not available offline" ("Connect to view this iteration. Iterations you opened before, and the newest three of each page, stay on this device.") with OK |
| Rejected | second line "Couldn't save: *reason*", ⋮ Dismiss |
| Server too old | Save disabled, menu items disabled "Needs a newer server", footer note |

## 4. Old iteration (read-only)

- The page area shows the snapshot in the **editor's read-only mode** (a read-only `PageEditorState` over the snapshot's
  blocks: select, copy, follow links; nothing changes): the title, the frozen properties (read-only rows, values as
  their display text, ƒ for computed), the blocks, and each database block as its **frozen table** ("Checklist · As of
  Dec 9, 16:20"). Comments, presence, carets and the discussion are hidden.
- **Banner** at the top of the column (`secondaryContainer`, 16 dp corners, 8/8/8/16 padding):
  - wide: **back arrow** (`arrow_back`, 40 dp, tooltip "Back to the page (Esc)") first, then "*Message*" (Title
    Medium) over "Jan · Dec 9, 16:20 · read-only" (or "· changes from then to now" / "· changes to “*other*”", Body
    Medium), then **Show changes / Hide changes** (TextButton) and **Restore…** (tonal, `surfaceContainerLowest`);
  - phone: no back arrow in the banner (the top bar has it), the actions wrap onto their own end-aligned line.
- Under it (old view only) the note line (Body Small, `onSurfaceVariant`): "Includes changes up to 14:02:31. Comments
  and presence are hidden here; embeds show their live content."
- **Ways out:** the banner's back arrow, **Esc** (after menus and dialogs took theirs), **browser Back / Android back /
  iPad swipe** (opening pushes a navigation entry), and on phones the top bar. Leaving returns to the live page with the
  panel as it was (phones: to the full-screen list if the view was opened from it).
- **Phone top bar** while viewing: "← *message*" (or "← Changes · *message*"), the arrow and the back gesture leave.
- The top-bar Iterations button keeps toggling the panel next to the old iteration (wide).

## 5. Comparison (diff)

- Inline only (★ inline; side by side later). Summary chips first: "2 changed" (`surfaceContainerHighest`), "1 added"
  (ok container), "1 removed" (error container), "1 property", "2 rows".
- The title (word diff if it changed). **Properties** section: rows "icon · Name · ~~old~~ → new" with a per-value
  restore icon button (`settings_backup_restore`, tooltip "Restore this value"); computed values marked ƒ and never
  restorable. Then **Blocks**: each block with a 4 dp start bar (added: `onOkContainer` 60 %, removed: `error`, changed:
  `tertiary`); changed text **word-level**: insertions on the ok container, deletions struck through in `error` on
  `errorContainer`; removed blocks struck through; "Added" / "Removed" / "Paragraph → Heading 2" labels (Body Small).
  Runs of ≥ 2 unchanged blocks collapse to a full-width pill "*n* unchanged blocks" (`unfold_more`) that expands in place.
- **Restore one block**: an icon button at the block's end (wide: on hover or focus; touch: always visible, the block
  leaves room for it). Only in comparisons whose "to" side is now.
- **Databases**: the block's header "Checklist · 2 rows changed · setup: 1 change", the setup lines ("View *Table*: Sort:
  Due, ascending → Done, then Due"), and a table of **changed rows only** (added rows tinted ok, removed ones tinted
  error with the title struck and the reason under it, changed cells tinted `tertiaryContainer` with the old value
  struck above the new one), a last column with **Restore values** / **Restore row**, and "*n* unchanged rows hidden.
  ƒ *Days left* is computed: it follows other values and is never restored." The table scrolls horizontally inside its
  block on phones; **long-press on a row** opens a menu with the same Restore action (and Open row page).

### 5.1 Canvas pages

- **Old iteration:** the page's canvas itself, read only (the app's canvas renderer over the snapshot: pan, zoom,
  select; nothing changes), under the banner and the "Includes changes up to …" line. It opens on the whole canvas
  and never touches the page's remembered viewport.
- **Comparison:** the summary chips and changed properties, then one plane: the newer side's cards plus the removed
  ones where they were. Each changed card has a 2 dp outline and a label pill above it: **Added** (ok tone),
  **Changed** (tertiary; "Changed · Resized" etc.), **Removed** (error, dashed outline, tinted), **Moved** (secondary;
  its old place drawn as a dashed outline of the same size, joined to the card by a faint dashed line). The view opens
  fitted to the changed cards and their old places. Connectors have no marks.
- **Restore per card** (the seam's block restore): the pill's `settings_backup_restore` button, "Restore this card" /
  "Remove this card" for an added one; always shown (no hover), 40 dp on touch. Whole-page restore stays in the banner.
- Phones: the same plane; at low zoom the 40 dp touch pills can sit over neighbouring cards.

## 6. Restore

- **Whole page** (banner Restore…, row ⋮ Restore…): confirm dialog with the `settings_backup_restore` tile, "Restore this
  iteration?", body "The page goes back to **message** (Dec 9, 16:20). The current state is saved first as an
  iteration, and Undo works." / "Comments stay. People editing now keep what they type.", the checkbox row "Also restore
  values of *n* changed rows" (off by default; supporting "Rows are pages: the change shows wherever they appear.
  Computed values follow.") when rows changed, the offline note when offline. Actions **Cancel** (TextButton) ·
  **Restore** (FilledTonalButton).
- Then: one undo step labelled "Restore iteration" (after the automatic "Before restoring" iteration), the view closes
  to the live page, snackbar "Restored “*message*”" · **Undo**.
- **One block / one value / one row**: at once, one undo step each, snackbar "Block restored" / "Value restored" /
  "Values of “*row*” restored" / "“*row*” restored from the trash" · **Undo**.
- **Copy to new page**: snackbar "Copied to a new page “*Title* (*message*)”" · **Open**.
- **Delete**: a confirm dialog (destructive Delete), then snackbar "Iteration deleted" (no Undo: the seam has no
  undelete). **Keep**: "Kept until you delete it" / "Goes after 90 days".

## 7. Motion and layout rules

- Nothing animates in late or reflows: the panel appears with the comments panel's behaviour (no slide), rows have
  fixed heights, the comparison is computed before it is shown (a 2 dp linear progress line under the banner while a
  snapshot loads, at most). Dialogs open like ShareEntry.kt; menus are HikiMenu's own.
- Typography roles only (`MaterialTheme.typography`), no hand-written sizes; secondary text is never italic; whole rows
  are clickable; touch targets ≥ 48 dp (icon buttons 40 dp visual in a 48 dp target).

## 8. Deviations from the mockup (and why)

| Mockup | App | Why |
|---|---|---|
| Top bar "sync · Share · Iterations · Comments · ⋮" | facepile · Comments · **Iterations** · Share · sync · Undo · Redo · Outline | The app's bar has its own order (comments before Share, no ⋮); the button keeps the design's place *between* Comments and Share. |
| Page ⋮ menu in the top bar | the sidebar row's More menu | The app's page menu lives there. |
| Phone bar "☰ · title · Iterations · Share · ⋮" | ☰ · title · Comments · Iterations · Share · sync · undo · redo | The phone bar's other actions already exist; Iterations sits before Share as designed. |
| Message "(optional)" ★ | **Required** | The user's decision 3. |
| Panel over the page beside an old view | Over the page (content narrower than the inline width) the panel steps aside while an old iteration or comparison is open and comes back with the page | Over the page it would cover the view's restore actions; beside the page (wide windows) it stays. |
| Centred dialogs on phones | Save, Restore, Edit message and Delete dock to the bottom on phones (< 600 dp), full width, top corners only, right above the keyboard | The user's decision (2026-12-11), like the app's other docked touch UI. |
| Delete · Undo snackbar | Delete confirm dialog, snackbar without Undo | The seam has no undelete. |
