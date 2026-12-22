# Select Blocks (block select mode): design

> Status: **decided 2026-12-03** (§9); design + mockup, no app code yet. Roadmap item "Select Blocks" (Queued). Mockup:
> `mockups/embeds.html` (Screen "Select mode"). Embed blocks (docs/embeds.md) and the Canvas feature build on it.

The user's words: *"Shift-clicking on the three dots next to the block or using the new 'select' item in the
corresponding context menu, you enter select mode where the three dots turn into a checkbox and you can select blocks,
not text. A toolbar appears at the bottom of the screen with specific options, including clear formatting, comment.
More importantly, this mode will be used by other features."*

## 0. Summary

- **Select mode** is an editor state, not a selection kind: while it is on, the block handle (⋮, editor.md §14) of
  **every** block becomes an M3 checkbox, a click on a block toggles it instead of placing a caret, and a **floating
  toolbar** (M3 Expressive floating toolbar, vibrant) sits at the bottom centre of the page pane.
- It is **one reusable component** with a *purpose*: `Free` (the roadmap item: any set of blocks, own toolbar) and
  `Range` (contiguous only, no gaps; used by `/embed`, "Edit range", canvas embeds and range comments). Other features
  pass their own toolbar actions.
- Text selection across blocks (editor.md §4) stays as it is. Select mode selects **blocks**: the unit is a block id
  (a callout or quote selects as one container with its body, as dragging moves it, editor.md §14).
- No new operations. Every toolbar action is an existing operation (or a compound of them) and **one undo step**.

## 1. Entering and leaving

| Way in | Result |
|---|---|
| **Shift+click on ⋮** (desktop) | Select mode on, that block selected. In select mode Shift+click on another checkbox extends the range from the last toggled block |
| Block menu (⋮ click) → **Select** (new item, icon `check_box`, first in the menu's last-but-one group, above Delete block) | Select mode on, that block selected |
| Context menu (right-click / Shift+F10) Block group → **Select** | Same; a text selection across blocks enters with every block it touches selected |
| **Esc** while editing a block, with no menu open and no text selected (**proposed**; today Esc only hides the formatting bar, editor.md §2) | Select mode on, the caret's block selected (Notion's Esc). A second Esc leaves |
| Touch: **long press** a block → menu → **Select** | Select mode on; afterwards a **tap** toggles a block (no long press needed). Touch has no handle (editor.md §14), so in select mode the checkbox appears in a 40 dp gutter that the text column makes room for |

| Way out | |
|---|---|
| **Esc** | Leaves (the selection is dropped; nothing changed) |
| ✕ on the toolbar | Leaves |
| A click into empty space below the last block, or into the page title | Leaves |
| An action that ends the job (Delete, Move to…, Turn into, Embed elsewhere) | Leaves after it ran; Copy/Comment/Clear formatting keep the mode on |
| Navigating to another page | Leaves |

## 2. What it looks like (M3)

- **Checkbox beside the handle (decided 2026-12-03):** an 18 dp M3 checkbox (40 dp touch target) appears on every
  block (not only on hover) in the gutter, and the **⋮ handle stays visible to its LEFT** on every block, so the
  single-block menu (Turn into, Duplicate, Comment, Delete block…) is still one click away. A click on ⋮ in select mode
  opens that block's menu and doesn't change the selection; the gutter grows from 30 dp to 64 dp while the mode is on.
  On the phone the same pair (⋮ then checkbox) sits in a 72 dp gutter; a tap on ⋮ opens the block's menu as a
  long press does. Unselected: `outline` 2 dp border; selected: `primary` fill,
  `on-primary` check.
- **Selected blocks:** a `secondary-container` tint (no border) behind the block, 12 dp corners; consecutive selected
  blocks merge into one shape (inner corners 4 dp, like the connected lists). Blocks keep their rendered (not Markdown)
  look; no caret anywhere.
- **Floating toolbar** (M3 Expressive "floating toolbar", vibrant colour scheme: `primary-container` container,
  `on-primary-container` icons), 64 dp high, 16 dp above the pane's bottom, centred, `elev3`:
  `[✕] 3 blocks │ Comment · Clear formatting · Turn into ▾ · Copy as Markdown · Embed elsewhere… · ⋯ │ [Delete]`.
  Overflow ⋯ (an M3 menu): Duplicate, Move to…, Copy block links. Delete is a standard icon button at the end after a
  vertical divider (not a paired FAB: M3 pairs a FAB with the *primary* action, and Delete is not that). Phone: the toolbar docks (M3 **docked
  toolbar**, full width, above the gesture area) with 5 slots: Comment, Clear formatting, Turn into, Embed, ⋯.
- The count reads "1 block", "3 blocks"; containers count as one ("Callout + 4 blocks" is not shown, keep it simple).

## 3. Keys in select mode

| Key | Effect |
|---|---|
| ↑ / ↓ | Move the focus ring (a 2 dp `secondary` outline) between blocks |
| Space | Toggle the focused block |
| Shift+↑ / Shift+↓ | Extend/shrink the contiguous selection from the anchor (the last toggled block) |
| Shift+click | Select every block between the anchor and the clicked one |
| Ctrl/⌘+click | Toggle one block (same as a plain click in Free mode; kept for muscle memory) |
| Ctrl/⌘+A | Select every block of the page (again: none) |
| Ctrl/⌘+C / Ctrl/⌘+X | Copy / cut as Markdown (blocks separated by a blank line, as editor.md §4); the clipboard also carries a Hiki flavour with the source page and block ids so a paste can offer **Paste as embed** (embeds.md §3.4) |
| Delete / Backspace | Delete the selected blocks (one undo step, snackbar "Deleted 3 blocks" with Undo) |
| Ctrl/⌘+D | Duplicate below the last selected block |
| Ctrl/⌘+Shift+M (and Ctrl+Alt+M) | Comment (§4) |
| Enter | Leave select mode with the caret at the end of the focused block |
| Esc | Leave |

## 4. The toolbar's actions

| Action | Rule | Operations |
|---|---|---|
| **Comment** | One **block-range thread** (new level `blocks`, comments.md §1): anchored at the first and last selected block of a *contiguous* selection; disabled with a gap ("Select blocks next to each other to comment"). The range uses the same `BlockRange` as embeds (embeds.md §2), so blocks added between are covered | `comment.create` with a `BlockRangeAnchor`; needs Comment on the page |
| **Clear formatting** | Removes inline marks (bold, italic, strikethrough, inline code, highlight) from every selected text block; links, mentions, inline math and formulas stay; block kinds stay (use Turn into → Text for that). Database, code, math, divider, table, image blocks are skipped | One `block.editText`/delta per changed block, one compound = one undo step |
| **Turn into ▸** | The existing Turn into menu applied to each block that can turn (editor.md §14) | Compound |
| **Copy as Markdown** | As Ctrl+C | none |
| **Embed elsewhere…** | Range only (disabled with a gap): page picker → the embed is appended to the chosen page (or "Copy as embed" puts it on the clipboard). embeds.md §3.3 | `block.create` on the target |
| **Duplicate** | Copies right after the last selected block, new ids, the copies become the selection | `block.create` × n |
| **Move to…** | Page picker; the blocks go to the end of the target page in order (comments go along as with `block.move`) | `block.move` × n |
| **Delete** | Danger; snackbar with Undo | `block.delete` × n |

**Rights:** on a view-only page select mode still works (Copy, Embed elsewhere, Comment when the person can comment);
editing actions are hidden, not disabled, for people who can't edit (a view-only reader sees a 3-action toolbar).

## 5. Real-time collaboration

- The selection is **local** (a set of block ids, plus the anchor) and is not sent as presence in v1 (**proposed**; a
  later "Jan is selecting 3 blocks" outline in their caret colour fits ui-rtc-carets.md if wanted).
- A selected block that someone else deletes drops out of the selection (the count updates); a block someone inserts
  between selected blocks is **not** selected in Free mode (the set is ids), but **is** inside in Range mode (a range is
  bounds, §6), shown with the same tint.
- Remote carets stay visible inside selected blocks (ui-rtc-carets.md); typing by others continues live.
- Actions apply to the blocks as they are when the action runs (each operation carries its own preconditions; a block
  deleted meanwhile is skipped and the snackbar says "2 of 3 blocks changed").

## 6. The component other features use

```kotlin
// app, io.hiki.app.editor.select
sealed interface SelectPurpose {
    data object Free : SelectPurpose                      // the roadmap item
    data class Range(val allowWholePage: Boolean) : SelectPurpose   // embeds, Edit range, canvas, range comments
}
class BlockSelectState(pageId: PageId, purpose: SelectPurpose) {
    val selected: Set<BlockId>                             // Free
    val range: BlockRange?                                 // Range: core type, embeds.md §2
    fun toggle(block: BlockId); fun extendTo(block: BlockId); fun selectAll(); fun clear()
}
@Composable fun BlockSelectToolbar(state: BlockSelectState, actions: List<SelectAction>, onClose: () -> Unit)
```

**Range purpose:** the first click sets the anchor, every later click (or Shift+arrow) sets the other end; every block
between is selected and its checkbox is shown checked and disabled (no skipping). Clicking a block inside the range
shrinks the range to end there. "Whole page" (a toggle on the toolbar) selects the open range "start to end of page".

## 7. Effort

About **4–5 days** for the UI (handle → checkbox, click routing, keys, toolbar desktop + docked phone, the actions over
existing operations, Clear formatting as a pure core function `InlineMarks.clear(text)` with tests, the Range purpose).
The block-range comment thread is **+2–3 days** (anchor type, resolver, panel quote "3 blocks"), and can follow.

## 8. Open questions (with recommendations)

1. **Esc enters select mode** (Notion) while editing a block? **Recommend yes**; today Esc only hides the formatting
   bar, which still happens first when the bar is up.
2. **Comment on several blocks:** a new block-range thread level, or disable Comment unless one block is selected?
   **Recommend the range thread** (it reuses embeds' `BlockRange`); until it is built, Comment is enabled for one block.
3. **Clear formatting keeps links?** **Recommend yes** (links are content, not formatting; Notion keeps them too).
4. **Delete in the toolbar** or only in ⋯? **Recommend in the toolbar** at the end after a divider (it is the most
   common bulk action), with Undo.
5. **Broadcast the selection as presence?** **Recommend not in v1.**
6. **Phone:** docked toolbar (recommended) vs the same floating toolbar. Docked keeps the thumb zone and matches the
   docked formatting bar on phones.

## 9. Decided (the user, 2026-12-03)

| # | Question | Decision |
|---|---|---|
| 1 | Esc enters select mode | **Yes**, from a block being edited. In select mode the **⋮ stays visible left of the checkbox** on every block (§2) |
| 2 | Comment on several blocks | **A new thread kind**: the block-range thread (`BlockRangeAnchor`, shares `BlockRange` with embeds) |
| 3 | Clear formatting keeps links | **Yes** |
| 4 | Delete in the toolbar | **Yes**, at the end after a divider, with Undo |
| 5 | Selection as presence | **Not in v1** |
| 6 | Phone toolbar | **Docked** |
