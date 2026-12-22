# Canvas: design

> Status: **design + mockup, 2026-12-03; questions answered the same day** (see "Decided"). Nothing built. Mockup:
> `mockups/canvas.html` (Alternatives panel; ★ = recommended). Related, designed in parallel: **Embed blocks**
> (`/embed`, a contiguous range of blocks from another page, picked in "Select Blocks" mode, shown live). This
> document assumes only that an embed block's text names **a source page and a first and last block** and that its
> live range is "every block of the source page whose position lies between first and last, inclusive"; the exact
> syntax is the embed design's.

The user's words: "An infinite canvas for organizing blocks from pages or creating new ones. You can add: Embeds: like
Embed blocks but it adds its own container/card on the canvas; a new text block (also now selectable and embeddable by
other pages); arrows between blocks; item headers; ..."

## Decided (2026-12-03)

The user's answers to §10, and the design feedback that changed the model:

| # | Decision |
|---|---|
| 1 | A canvas is **a kind of page** (`Page.layout = Canvas`). |
| 2 | Floating toolbar at the **bottom centre** (phone too). |
| 3, 11 | Feedback, applied in §2, §6.4, §6.5: **frames are opaque, with no outline** (fill only); card and frame surfaces are **chosen per mode**: light cards in a frame **`surfaceContainerLow`** ("two steps lighter", after High and Container were "still way too dark") on `surfaceContainerLowest` frames, a light card straight on the plane `surfaceContainerLowest`; dark cards `surfaceContainerHighest` on `surfaceContainer` frames; no card shadows at rest (§6.5). **Sticky notes are removed as an item** ("same purpose as text, different thing: confusing and redundant"). Instead **any item can be coloured**: while an item is selected or edited, a small **item toolbar stays on its left** with a **colour circle** that picks one of **six colours: the five callout hues + grey** (grey confirmed) or none. The colour is a field of the item's placement. |
| — | **Comments** ("adding comments needs to be implemented"): designed in §4 on the existing comment system, moved into **C1**. Shown as **pins on items** ("very nice, I wouldn't change it"; the "beside the item" alternative is dropped); **the pin's number counts open threads**, not comments. |
| — | **Embed card look on the canvas**: still open; the default is now the **card look the user chose for embeds in pages** (one surface, a "From <page>" label row inside, actions on hover); header strip, footer caption and accent bar stay as alternatives for now. |
| 4 | Page ↔ canvas conversion **later (C5)**. |
| 5 | Other pages embed **one card, or part of one card**; no ranges across cards. |
| 6 | **No nested frames** before C5. |
| 7 | **Elbow** arrows by default. |
| 8 | Undo **skips silently** geometry fields (`At`, `Size`, `Z`) someone else changed since; text and deletions keep the "Undo anyway?" dialog. |
| 9 | **Simple routing** first (own two items only). |
| 10 | Pan/zoom is **private per device**. |
| 12 | **Full editing on phones.** |
| 13 | Canvases get **their own icon** (`dashboard_customize`) but **stay among the pages** in the sidebar's pages section; no separate section. |
| 14 | Live **database cards in C4**. |

## Built: C1 (2026-12-04, branch of the C1 agent, not merged)

Versions: **OPS 26** (`CoreProtocol.CANVAS_OPS_VERSION`; FEED_COMPATIBLE_SINCE stays 21), **workspace schema 26**
(`SharedSchema.canvasC1`: `pages.layout`, `blocks.canvas`), **client schema 20**, accounts.db unchanged (15); fixture
`server26-accounts15`. Older apps: feed cursors issued to OPS < 26 are marked (`FeedCursor.withoutCanvas`, format byte 4)
and an updated app presenting one gets the whole state again; `canvas.set` is relayed live only to OPS-26 sockets.

As built (core `io.hiki.core.canvas`, app `io.hiki.app.canvas`, MCP `read_page`/`append_to_page`), with the decisions
this document left open:

- **Validation**: a frame or member head must be a block of the same page (else `malformed`; missing: `notFound`); a
  frame item can't sit in a frame; a frame named in `at.frame` must be a frame item (or have no placement). The item
  limits of §2.7 (5,000 heads etc.) are **not enforced yet** (only the 4 KiB placement and the style keys
  `textAlign`, `fontScale`); unknown placement fields are kept in the row and read leniently by clients.
- **Undo**: `UndoChange.softPrecondition` is skipped silently even under "Undo anyway" (forced), since others' geometry
  is newer intent either way. The conflict aspect of a failing hard canvas precondition (colour, placement) is
  `Position`.
- **Unplaced lane**: every unplaced block is its own one-block card (a member needs a placed head). `append_to_page`
  on a canvas therefore writes a real placement: one new card (head + members) at `canvas {x, y, frame}` or right of
  the content where the lane starts. MCP `read_page` writes one `<!-- item <id> kind=… frame=… x=… y=… w=… h=… -->`
  line per item in reading order; `create_page` with `layout` stays C4.
- **Creating**: the sidebar "+" stays a one-click New page; **New canvas** is in the page "⋯" menu (a subpage canvas)
  and the command palette (top level). `/canvas` in a page is not built.
- **Card editing** goes through the embed card's editable content (`EmbeddedBlocks` + `PageEmbeds` over the canvas
  page's own editor, seam `CanvasCardEditing`): Enter inside a card makes the new block a member in the same operation
  (`EmbedEdge.createdBlockChanges`). The formatting bar and slash menu are not drawn on the canvas yet (Ctrl/⌘+Shift+M
  makes a text thread from the selection in a card).
- **Draw cache**: inactive cards draw their blocks' display text (bold/italic/links styled, list markers as text
  glyphs; tables as "▦ Table", inline formula chips and rendered math as source). Images and the edited card are
  composables.
- **Page card tool**: until the page picker lands on the canvas it links the canvas page itself; its link is ordinary
  block text.
- **Icons**: canvas glyphs without a generated Material Symbol yet (`dashboard_customize`, `arrow_selector_tool`,
  `pan_tool`, `crop_free`, `arrow_right_alt`, `center_focus_strong`, `flip_to_front/back`, `chat_bubble`) are
  hand-drawn stand-ins in `CanvasSymbols` (TEMPORARY).
- **Viewport** memory is per session (in memory), not yet persisted per device.
- Not in C1 as built: search's zoom-to-item, "Copy link to item", the palette's "Canvas: Zoom to fit/selection"
  commands (Shift+1 / Shift+2 and the zoom menu do it), the formatting bar in cards, persisted viewports. **All built
  since, with the limits, the page picker and the real icons: see "Built: C1 gaps and C2" below.**

## Built: C1 gaps and C2 (2026-12-05, branch `worktree-agent-a94203ae78404dd37`, not merged)

Versions: unchanged numbers. **OPS 26 was extended** (unreleased): two new `canvas.set` fields `connectorHeads`
(`none|end|both`) and `connectorDash` (boolean), so arrow style edits are per-field LWW like the others. No schema
change (workspace 26, client 20, accounts.db 15 stay).

C1 gaps closed, with the decisions the design left open:

- **Formatting bar and slash menu in cards** (`CanvasCardTools`): the editor's `FormattingBar`, `InlineMenuOverlay`
  and Ctrl/⌘+K's `LinkPickerMenu`, positioned from the edited card's `EditorGeometry` through the plane's scale.
  Desktop: floating above the selected text; phone: docked at the bottom while a card is edited (the canvas toolbar
  steps aside). The canvas provides a `PopoverKeyGuard` and the `PopoverFocusSink`: while a popover is open no key
  reaches the card. The bar's Comment makes a text thread (as Ctrl/⌘+Shift+M). `/embed` in a card is dropped with
  "Embeds on a canvas come with embed cards" (C3).
- **Page card tool**: `PagePickerMenu` ("Add a page card") opens above the toolbar's button; the card lands in the
  middle of the view. While the tool stays active, a click on the plane opens the picker at that point instead.
- **Limits (§2.7)**: checked once per operation, after its changes, for pages that a creating change touched
  (`block.create`, split, move, restore, `page.copyBlocks`, a whole placement): `malformed` only when a count is over
  its limit *and grew* (a full canvas can still shrink or be edited). Typing is never counted. The app checks first
  and says "This canvas is full: it holds at most 5,000 items. Delete some to add more." (blocks / arrows alike); a
  refusal from the store gets the same sentence.
- **Palette**: "Canvas: Zoom to fit" (Shift+1) and "Canvas: Zoom to selection" (Shift+2; listed disabled with "Select
  items on the canvas first"), through `ActiveCanvas` (the canvas on screen).
- **Search**: content hits now carry their block (`ContentMatch.blockId`, the request search only); a hit on a
  **canvas** opens it zoomed to the block's item (300 ms, ≥ 90 %, selected). Hits on document pages open as before.
  The canvas follows `InboxPageTargets`, so Inbox items (threads, mentions) on a canvas zoom to their item too.
- **Copy link to item**: in the selection toolbar for one item; the link is the app's block route
  `hiki:page/<page>?block=<head>` (PageRoutes, not the `#block=` of §5), opened like any route.
- **Viewport per device**: `CanvasViewportMemory` in `DevicePreferences` (key `canvas.viewports`: the 64 most recently
  left canvases, zoom and pan), saved 600 ms after the view settles and on leaving.
- **Icons**: the TEMPORARY drawings are gone; `CanvasSymbols` names generated `FontSymbols` (the generator learned a
  `Filled` suffix for FILL 1, used by `dashboard_customize`'s filled form and `chat_bubble`).

C2 as built:

- **Arrows**: drawn above the items from `CanvasRouting` (core, pure): `Side.Auto` picks the facing sides by the
  rectangles' shapes; **elbow** leaves and enters by 24 dp stubs and meets in a middle segment (one corner for mixed
  sides); straight; curved (a sampled cubic, tangents normal to the sides). Lines are `onSurfaceVariant` 2 dp
  (`primary` 3 dp selected), 6 dp off the sides, filled arrowheads, 6/6 dashes; the label on a `surface` pill with an
  `outlineVariant` border at the route's middle (Full only; Compact draws no label, Overview thin lines). An arrow whose
  end item is missing is not drawn (the "drawn dashed to the last bounds + Reattach" of §2.5 is not built).
- **Drawing**: the Arrow tool (A) drags from the item (or point) pressed to the item (or point) released on; a selected
  card's **side handles** (mockup `.sidehandle`: 14 dp `primary` dots 22 dp outside each side; not on frames; the left
  one is left out while the item toolbar covers it) drag an arrow out of it. Ends attach with `Side.Auto`; a loose end
  snaps to the 8 dp grid. Elbow by default. One operation (label block + placement), selected afterwards.
- **Selecting and editing**: a click within 6 screen px of a route (or on its label) selects the arrow; double-click
  edits its label (the label block, on the pill). The arrow toolbar above it: Straight · Elbow · Curved │ no heads ·
  end · both · dashed │ Label · Comment · Delete (phones: 34 dp buttons, no Label). End handles drag to reattach (onto
  an item or the plane). The elbow's middle-segment handle is not built.
- **Moving** items re-routes their arrows live (the move preview); a selected arrow's loose ends move with the
  selection. Deleting an item deletes its arrows in the same operation; duplicating takes along the arrows whose item
  ends are all duplicated (remapped; loose ends shift with the copies).
- **Comments on arrows**: block threads on the label block; the pin and popover sit at the label; the panel lists
  arrows after the items ("Arrow" or its label).
- **Groups**: Ctrl+G / the toolbar's Group gives the selected items (arrows apart) one new group id; a click or a
  marquee selects the whole group, so it moves together; Ctrl+Shift+G / Ungroup clears it.
- **Align / distribute**: an Align menu in the selection toolbar from two items (left, centres, right, top, middles,
  bottom; distribute horizontally / vertically from three, the outer two stay). Items keep their frames (coordinates
  stay frame-relative). One operation each.
- **Sync / undo**: per-field LWW as C1; route, heads, dash, ends and group undo with the normal precondition dialog,
  geometry (`at`) skips silently.
- **MCP / export**: `read_page` ends with `## Connections`, one line per arrow:
  `- <!-- connector <id> from=<item> to=<item> route=elbow heads=end --> Idea A → Idea B: label`; the Markdown/HTML
  fallback ends with `## Connections` and `- Idea A → Idea B: label` (↔ both heads, — none, … a loose end).
- Known limits: an Enter typed in an arrow's label makes a second block that shows in the Unplaced lane; arrows may
  cross other items (own-items routing, decided 9). **Changed in C3 below** (Enter, deleted ends, the bend handle,
  arrows behind cards).

## Built: C3 and the C2 follow-ups (2026-12-05, same branch, not merged)

Versions: OPS 26 extended once more (unreleased): `canvas.set` field **`connectorMid`** (a number, -1..2; the
connector's `mid`, default 0.5 and omitted). Its undo skips silently like `at`/`size`/`z` (it is geometry). No schema
change.

- **Embed cards** (§2.2, §3): an item whose block is an embed block draws **the app's embed card** (the page embeds'
  card look, decided: header "From *Page*" with Open source / Edit range / Unembed, the live blocks, every state of
  embeds.md §3.3, no-access without a title), through the seam `CanvasEmbedCards` (`AppCanvasEmbedCards` wraps
  `EmbedBlock` and `EmbedPickers`; the embed UI can change behind it). On the light plane the card's body takes the
  canvas card surface (Lowest on the plane, Low in a frame) and its header one step up, so it doesn't melt into the
  `surfaceContainer` plane; dark keeps the page look. Default width 400 dp, height measured from the live card. At
  Compact and Overview it is a card with the chip "From *Page*" (or "Embedded content").
- **Selecting vs editing an embed card**: until it is edited, a cover keeps the pointer for the canvas (select, move,
  marquee); double-click (Enter) edits it: its source's blocks are edited in place (embeds.md §5 A) with the host's
  Undo/Redo; Esc leaves. The formatting bar over an edited embed card is not drawn yet (the embed's geometry is inside
  the embed card).
- **Creating**: the **Embed tool (E)** is enabled: its button opens the page search (`EmbedPickers`: page search, then
  the range picker); a click on the plane with the tool opens it there. `/embed` typed in a text card opens the same
  pickers and puts the embed as its **own card right of that card** (a text card never holds an embed block). Edit
  range re-opens the pickers on the card's source and replaces its text. Remove deletes the card.
- **Embedding canvas cards in pages** (§5): the selection toolbar's **Copy embed** (one card; not frames or arrows)
  puts the card's embed text on the clipboard (`embedTextOf` its blocks); pasted into a page it is an embed block of
  that card. `/embed` with a **canvas as the source** shows **the canvas itself** in the range dialog (seam
  `LocalCanvasSourcePicker`, provided by the page content): read only, pick mode (no toolbar; a bar "Embed “card”" ·
  Cancel · Embed); a click picks one card, embedded whole (decided 5: one card, no ranges across cards). Frames and
  arrows are refused with a reason; a card of the canvas the embed goes into is refused ("A card can't be embedded on
  its own canvas", §5). Picking single blocks inside a card (Shift+click) is not built.
- **Arrows behind cards** (chosen): the plane draws frames, then arrows, then cards. Arrows no longer run over card
  text; a click on a card where an arrow passes behind it picks the card (cards, then arrows, then frames). The label
  pill goes to the middle of the **longest stretch of the route that no card covers** (the route's middle when it is
  all clear), so a label stays readable. Trade-off accepted: a route passing under a card is hidden there.
- **One-line labels**: Enter (any modifier) while typing an arrow's label ends the typing; no second block.
- **Deleted end items** (§2.5): the canvas reads the page's deleted placed blocks (`EditorStore.deletedCanvasBlocksOf`)
  and `CanvasScene.lastKnownRect`; an arrow to a deleted item is routed to its last place, drawn dashed, with a dashed
  outline there and one **Reattach** chip per lost item (it selects the arrow; its end handle then drags onto another
  item). Restoring the item heals it. The arrow still deletes with its item when the item is deleted here.
- **Elbow bend handle** (§6.3): a selected elbow with a middle segment (two bends between facing sides) shows a small
  pill on that segment; dragging moves it along its axis (`ElbowBend.midAt`), the drop writes `connectorMid`.

## Built: pie menu (2026-12-05, same branch, not merged)

Adding items by direction, as in Blender (mockups/canvas-pie.html, the ★ choices; app/.../canvas/CanvasPie.kt):
- **Hold C**: the pie opens at the pointer; past a 22 dp dead-zone the nearest slot within 45° is highlighted (8°
  hysteresis at a boundary); releasing C makes it at the pie's centre, releasing in the dead-zone cancels. Auto-repeat
  never reopens it; a release counts only if C is not pressed again within 60 ms. Not while a card or field is typed
  in, in read-only canvases, pick mode or with the Arrow tool.
- **Double-click on empty plane (desktop)**: the pie in click mode: click a pill, flick past 130 dp, or press its
  letter; the centre ×, Esc or a click outside cancel. Touch and phones keep the double-tap Add list.
- Slots: Text T (N), Image I (NE), Page P (E), Frame F (S), Embed E (W); Page and Embed open their pickers there.
- New items from the pie and the Add list are centred on its point: by the item's size where known (an image), else its
  default (Text 320 × 56, Page card 280 × 88, Embed 400 × 160, Frame 640 × 400); Page and Embed after their pickers
  too. A creating tool's click still puts the item's corner there.
- Pills spring in once per opening; the highlighted one is primary-container with 12 dp corners (shape morph) and
  1.06 scale; wedge and line under the pills, a needle dot on the centre. Moves never recompose (the pointer is read
  while drawing, the highlight changes only with the slot); reduced motion snaps.

## Built: review round 1 (2026-12-05, same branch, not merged)

- Batch A/B as listed in canvas-progress.md (snackbars, focus, editor-identical layout, double-click caret, wheel,
  Zoom to fit, drag handle, colours, toolbar gaps, frame handles, own-frame rule, connection points).
- **Sizing (approved mockups/canvas-sizing.html):** text, embed and page cards **fit their content** by default
  (`size.h` null); the selection toolbar's connected group **Fit content | Fixed size** switches it. **Side handles
  only**: left/right set the width (a fitting card keeps fitting), top/bottom set a fixed height; while a card fits only
  the bottom one shows, quieter (outlined), with the app's plain tooltip "Drag to set a fixed height"; a double-click on
  the top or bottom handle fits again. A **fixed card scrolls inside**: a thin thumb (4 dp, on-surface-variant 38 %) on
  hover or selection, soft fades at the edges with more; the wheel over it scrolls the card, not the plane. The scroll is
  per device (`CanvasState.cardScroll`, not synced). **Editing** a fixed card keeps its size and scroll; **Open in full**
  (`open_in_full`, top-right) edits it in a dialog (desktop, 28 dp corners) or full screen (phone) with the formatting
  bar; closing returns to the card. No format change.
- **Middle-button drag pans** (over items too; on the web the browser's autoscroll is cancelled).
- **Connection points adapt to the size**: about one per 100 dp of a side, at least 3, plus the four corners; they fade
  in with the pointer's distance, solid dots without outline; only the snap target has a `primary` ring.

## 0. Summary

- **A canvas is a page kind** (`Page.layout = Canvas`): a page whose body is laid out on a plane instead of in a
  column. It sits in the sidebar, has a title, properties, a type, access, comments, a trash entry and a URL like any
  page. Not a block inside a page (§1).
- **Every canvas item is made of ordinary blocks of that page.** A text card is one or more blocks (any card can be
  coloured; there is no separate sticky note); a frame title and an arrow's label are block text; an embed card is one block whose text is an embed block; a page card is
  one block whose text is a page link; an image is an image block. So RTC text, comments, search, backlinks, files,
  trash, copy and permissions work as they do today, and **canvas text is embeddable by other pages with the same
  embed block** (source page + first/last block).
- **Geometry lives next to the block**, not in its text: a new nullable column `blocks.canvas` (canonical JSON) and one
  new change kind `canvas.set(blockId, field, value)`, **per-field last writer wins** like `database.set`. Position
  carries its frame (`{frame, x, y}` as one field) so concurrent "move into frame" and "move" never mix coordinate
  systems. Z-order is a `FractionalIndex` in the placement; block `position` keeps meaning reading order.
- **Rendering**: one Compose `Layout` over a spatial index, culled to the viewport; layer-scaled while a gesture runs,
  re-laid out at the exact zoom when it settles; three levels of detail (full, compact, overview).
- **MVP (C1, ~3 weeks)**: canvas pages, text/frame/page-card/image items with item colours, pan/zoom, select, move, resize,
  z-order, undo, sync, Markdown fallback, MCP read. Arrows (C2), embed cards + embedding canvas text (C3, after Embed
  blocks), export/publish/comments pins/minimap (C4).

## 1. What a canvas is: a page kind (recommended) vs. a block

| | **A. Page kind** ★ | B. A canvas block inside a page |
|---|---|---|
| Sidebar, URL, title, type, properties, access, publish | free: it is a page | the host page's; a canvas has no identity of its own |
| Where items live | blocks of the canvas page | blocks of the host page that the column must hide, or a second block namespace |
| Embedding canvas text elsewhere | "page + first/last block", unchanged | the items are blocks of the host page interleaved with its column: ranges get ambiguous |
| Full-screen pan/zoom, keyboard, touch | the whole screen | a nested scroll region in a scrolling column: gesture conflicts (wheel, pinch, drag) |
| Precedent | the type description page (`Page.descriptionOf`) is already "a page with another body" | databases are blocks, but a database shows *other* pages; it owns no content |
| A canvas inside a document | an embed block of the canvas (or of one frame) in the document, live (C4) | native |

**Recommendation: A.** B's only advantage (a small canvas inline in a document) comes back as an embed of a canvas
frame (§6.6), which the embed feature gives anyway. A canvas page can have subpages like any page; its children show
in the sidebar, not on the plane (a page card is the way to put a page on it).

In the sidebar a canvas stays **among the pages** of the pages section, in its place in the tree, with its own icon
(`dashboard_customize`) instead of the page icon (decided 13). Creating: sidebar "+" menu and the page's "⋯" menu get **New canvas**; `/canvas` in a page creates a subpage of kind
canvas and links it (like `/page`). Converting an existing page is later (Q4).

## 2. Data model

### 2.1 Page

```kotlin
data class Page(…, val layout: PageLayout = PageLayout.Document)   // new; column pages.layout TEXT NULL ("canvas")
enum class PageLayout { Document, Canvas }
```

- `page.create` gains an optional `layout` (additive; absent = Document). No `page.setLayout` in C1 (Q4).
- Old clients ignore the column and show a canvas page as a column of its blocks in block order (§2.6).

### 2.2 Items are blocks

An **item** is a run of blocks of the canvas page that share one placement. The first block of the run is the item's
**head**; it carries the item's geometry. Later blocks of a multi-block text card carry only `{"in": "<headId>"}`.

| Item | Blocks | How its look is chosen |
|---|---|---|
| **Text card** | 1..n blocks of any text kind (paragraph, heading, list, checkbox, quote, code, math, callout, table) | `kind: "text"`; optional `color` (§2.3) |
| **Frame / section** | 1 block: the title (one line; a heading kind sets its size) | `kind: "frame"` |
| **Embed card** | 1 block whose text is an embed block (Embed blocks' syntax) | the block's kind (`BlockKind.Embed`) |
| **Page card** | 1 block whose text is exactly one page link `[Title](hiki:page/…)` | the block's kind: text that is only a page link |
| **Image** | 1 image block `![alt](hiki:file/…)` | the block's kind (`BlockKind.Image`) |
| **Database** (C4) | 1 database block | the block's kind |
| **Connector (arrow)** | 1 block: the label (empty = no label) | `kind: "connector"` |

This keeps editor.md §1's rule: **what a block is comes from its text**. The placement adds only what the plane needs
(where, how big, which container). Embed card, page card and image are text cards whose single block has that kind;
they get their chrome from the kind.

**No sticky notes** (decided 3/11): a "sticky" was a text card with a fill and a fixed size, the same purpose under
another name. Any item but a connector can carry a `color` instead (§6.5): a coloured text card is what a sticky note
was, and an embed, page card, image or frame can be coloured the same way.

**Why the label of an arrow is a block**: labels are text people type together; as a block they get the text CRDT,
carets, comments and search for free. An arrow costs one block row; a canvas has hundreds, not millions (limits §2.7).

### 2.3 The placement (`blocks.canvas`, canonical JSON)

```kotlin
@Serializable sealed interface CanvasPlacement {
    /** The head of an item. */
    @SerialName("item") data class Item(
        val kind: ItemKind,                   // text | frame | connector
        val at: At,                           // position, one LWW field (frame + coordinates together)
        val size: Size?,                      // null = automatic (text: width 320, height fits)
        val z: FractionalIndex,               // stacking; higher draws later
        val group: GroupId? = null,           // items with the same id move and select together
        val color: ItemColor? = null,         // null = the default surface; not for connectors (decided 3/11)
        val style: Map<String, String> = emptyMap(), // textAlign, fontScale, …: a key each (no colours here)
        val connector: Connector? = null,     // kind = connector only
    ) : CanvasPlacement
    /** A later block of a multi-block text card. */
    @SerialName("in") data class Member(val head: BlockId) : CanvasPlacement
}
@Serializable data class At(val frame: BlockId?, val x: Double, val y: Double)  // relative to the frame's top-left, else the plane
@Serializable data class Size(val w: Double, val h: Double?)                     // dp at 100 %; h null = fits the content
@Serializable data class Connector(
    val from: End, val to: End,
    val route: Route = Route.Elbow,       // straight | elbow | curved
    val heads: Heads = Heads.End,         // none | end | both
    val dash: Boolean = false,
)
@Serializable sealed interface End {
    @SerialName("item") data class OnItem(val item: BlockId, val side: Side = Side.Auto, val t: Double = .5) : End
    @SerialName("point") data class Free(val x: Double, val y: Double) : End
}
enum class Side { Auto, Top, Right, Bottom, Left }
/** The callout palette's five hues (`CalloutPalette`: Note blue, Tip green, Important purple, Warning amber,
 *  Caution = the scheme's error roles) plus a neutral grey; stored by name, drawn per theme. */
@Serializable enum class ItemColor { Blue, Green, Purple, Amber, Red, Grey }
```

- Units: plane coordinates in dp at 100 % zoom, `Double`. Range ±1,000,000; sizes 24..10,000.
- **Frames**: a frame's children name it in `at.frame` and use coordinates relative to it, so **moving a frame is one
  field write** and composes with a concurrent move of a child. Frames do not nest in C1 (Q6).
- **Reading order** (export, screen readers, MCP, Tab): computed, never stored: frames by position (rows top to
  bottom, then left to right, rows = vertical overlap > 50 %), inside each frame its items the same way, then the free
  items. Block `position` is kept for *within-item* order and for embed ranges (§5) and otherwise means "creation
  order".

### 2.4 Operations

One new change kind, field-level last writer wins (the `database.set` pattern, databases.md D1.3):

| `kind` | Fields | Inverse | Precondition at undo |
|---|---|---|---|
| `canvas.set` | `blockId, field: CanvasField, value: JsonElement?` | `canvas.set(old)` | the field still holds our value |

```kotlin
@Serializable sealed interface CanvasField {
    data object Placement : CanvasField      // the whole placement: create, turn into member, remove from the plane (null)
    data object At : CanvasField; data object Size : CanvasField; data object Z : CanvasField
    data object Group : CanvasField; data object Color : CanvasField; data class Style(val key: String) : CanvasField
    data object ConnectorFrom : CanvasField; data object ConnectorTo : CanvasField; data object ConnectorRoute : CanvasField
}
```

- **Creating an item** = `block.create` (text) + `canvas.set(Placement)` in one operation. Deleting = `block.delete`
  of its blocks (and of connectors attached to it, in the same operation: one undo step restores both).
- **Apply**: validate value against the field (ranges, the frame exists on the same page and is a frame, a member's
  head is on the same page); a `canvas.set` on a block that is not on a canvas page, or a field of a placement that is
  not there (`At` on a member), is a **no-op, accepted** (as `database.set` on a non-database block: the trash never
  rejects).
- **Footprint**: Edit on the block's page. **Relayable** (A29): yes, it touches one page.
- `page.copyBlocks`, duplicate and paste copy placements with new ids (heads remapped, `at.frame`, connector ends).
- The next OPS version; additive fields read with `feedCompatibleSince`, so desktop and Android clients older than
  the release keep syncing documents (they show canvases as columns, §2.6).

### 2.5 Sync, concurrency, live dragging

- **Per-field LWW by server order.** Two people dragging the same card: the later drop wins, nothing duplicates.
  One person resizes while another moves: both survive (different fields). One drags a card into a frame (writes
  `At{frame=F, x, y}`), the other drags it elsewhere on the plane (`At{frame=null, …}`): the later `At` wins
  whole, never "frame from one, coordinates from the other" (that is why `At` is one field).
- **Z-order**: `Z` is a `FractionalIndex` between neighbours (bring forward / to front = an index above the top).
  Two "bring to front" at once get two distinct indices; ties broken by block id, the same everywhere.
- **Frame deleted while someone drops into it**: the child's `at.frame` names a deleted block. Rendering treats a
  deleted or missing frame as the plane at the frame's last known origin (kept in the deleted row), so the child stays
  where it was seen; restoring the frame re-adopts it. No healing pass needed.
- **Connector to a deleted item**: the UI deletes attached connectors with the item (one operation). A connector that
  still names a deleted item (deleted on another device, or a race) is drawn **dashed to the item's last known
  bounds** (kept in the deleted row) and offers "Reattach"; restoring the item heals it (C2).
- **Live movement (C4)**: committed ops are relayed at drop (the R3 path, ≤ 100 ms). While dragging, the dragger
  sends **ephemeral** positions in `presence` (like carets, rtc.md §5: 10/s, conflated, never stored, same privacy
  gate) so others see the card glide; on drop, the op lands. C1 ships with drop-only updates.
- **Text** inside items is ordinary block text: `block.textDelta`, carets, splits and merges as in the editor.

### 2.6 Blocks without a placement

Old clients, MCP's `append_to_page`, imports and `page.copyBlocks` from a document can put blocks on a canvas page
that have no placement. Rule (pure, every replica the same): **unplaced blocks are drawn as a column of text cards
right of the content's bounds, in block order, 40 dp apart** ("Unplaced" lane, a label above it). Moving one writes a
placement. A canvas is never broken by a client that doesn't know canvases.

### 2.7 Limits

≤ 5,000 items per canvas (heads), ≤ 20,000 blocks per canvas page, ≤ 2,000 connectors; placement JSON ≤ 4 KiB;
style keys from a fixed list. Over the limit: `malformed` like other limits.

### 2.8 Undo

- Every gesture is one operation and one undo step: a drag of 30 selected items is one `canvas.set At` per item in
  one operation; a resize, a z-order change, align/distribute, a paste.
- **Geometry is skipped silently** (decided 8): the inverse of a `canvas.set` on `At`, `Size` or `Z` carries a *soft*
  precondition; if someone else changed that field since, the undo leaves it as it is and still applies the rest of the
  group, with no dialog (their change is newer intent). Every other field (`Color`, `Group`, connector ends, the
  placement itself), text and deletions keep the existing "Changed on another device since your edit. Undo anyway?"
  dialog (operations.md §4). New: `UndoChange.softPrecondition` (a failing soft precondition drops that change from
  the group instead of raising `UndoConflict`); a group whose changes are all dropped is consumed as a no-op.
- Text typing inside an item: the editor's selective text undo (rtc.md §4.4), unchanged.
- **Viewport (pan/zoom) is not content** and not undone; it is per viewer, per device (`localStorage`/prefs), never
  synced (Q10).

## 3. Permissions

- **The canvas page's access governs its items**: View sees, Edit moves and types, as for any page. Guests and link
  holders get what the page share grants.
- **An embed card respects its source**: it renders the source range only if this device holds the source page
  (filtered sync gives a device exactly what its user may read). Otherwise the card shows "No access" and the
  **embed's stored label only** (never a fresh title), with "Request access" when the source page's workspace allows
  requests. Editing text inside an embed card needs Edit on the **source** page (the embed design's rule; a viewer of
  the canvas who may edit the source edits it in place, the change lands on the source page).
- **Page cards** show the target's live title when readable, else the link's stored label and a lock (links.md).
- **Images** follow images.md §6: the file is readable through the canvas page because a block of it names the file.
- Publishing a canvas (§7.3) publishes embed cards only where the source is published too; otherwise the card shows
  its label "Not published".

## 4. Comments (in C1), search, backlinks, notifications

### 4.1 The model: comments.md unchanged

Canvas comments use the built comment system (comments.md §7–§8, built 2026-11-28) **as it is**: threads are page
side data with a level, and every canvas item is made of blocks, so each level maps directly. No new row kind, change
kind or OPS bump.

| What the person comments on | comments.md level | Anchor |
|---|---|---|
| Selected text inside a card, a frame title or an arrow label | **text** | `TextAnchor` (Fugue character ids) in that block, exactly as in the editor; it survives typing, splits, merges and RTC (comments.md §4) |
| A whole item: card, embed card, page card, image, frame | **block** | the item's **head block** (§2.2); moving, resizing or recolouring the item never touches the anchor |
| An arrow | **block** | the connector's label block (an arrow is a block even without a label) |
| The whole canvas | **page** | the canvas page ("Canvas discussion") |

- A text thread in a multi-block card names its own block; the card shows it with the card's pin.
- **Comments inside an embed card belong to the source page** (it is the source's text, as in an embed block): they
  show there with a "From <page>" label and need comment access on the source. A block thread on the embed card itself
  (the item) belongs to the canvas.
- **Deleting an item** orphans its threads the comments.md §4.4 way: they move to "Not on the canvas" in the panel with
  the item's last text; restoring the item (undo, trash) brings them back to its pin. Deleting an item deletes no
  comments.
- Permissions are comments.md §5 unchanged: **Can comment** on a canvas can select items (not move them), sees the
  item toolbar with **Comment** only, and comments, replies and resolves; **Can view** reads threads; anonymous link
  guests read only; agents comment through MCP and never resolve.
- Not on the canvas undo stack; snackbars offer Undo for resolve and delete (comments.md §8). Not in search or
  exports (comments.md decision 9), so the canvas PNG/SVG/PDF never shows pins.

### 4.2 Adding a comment

| Way in | Level |
|---|---|
| **Item toolbar → Comment** (`add_comment`, between the colour circle and the drag handle; the only button for Can comment) | block, on the selected item |
| Select text while editing a card → the formatting bar's **Comment** | text |
| Arrow selected → its toolbar's **Comment** | block (arrow) |
| Right-click / long press an item → **Comment** | block |
| **Ctrl/⌘+Shift+M** (and Ctrl+Alt+M): text selection → text; else the selected item → block; nothing selected → page | as noted |
| Comments panel → **Canvas discussion → Add comment** | page |

Starting a comment opens the **draft thread** beside the item with its composer focused ("Add a comment…"); Enter or
Ctrl/⌘+Enter sends, Esc or Cancel drops the draft (and the text tint of a draft text thread).

### 4.3 Where threads show on an infinite plane

- **Pins on items** (decided; the editor's "Icons only" mode, made for a plane): an item with open threads shows a
  **pin** at its top-right corner: a 28 dp `tertiaryContainer` speech-bubble shape (14 dp corners, 4 dp bottom-left)
  with the latest commenter's avatar and **the number of open threads** on the item (decided: threads, not comments,
  as Notion counts). The pin is drawn at **constant screen size** (it does not scale
  with zoom) and moves with its item. Active (thread open): `tertiary` / `onTertiary`. Commented text inside a card
  keeps the editor's tint (`tertiary` at 16 %, the open thread 34 %).
- **Thread popover**: clicking a pin (or commented text) opens the item's open threads as cards **beside the item**
  (to its right, 28 dp away; left if there's no room), following the item while panning and zooming. Each card is the
  editor's thread card (comments.md §3): avatar, name, time, Markdown with @mentions, ✓ Resolve and ⋮ on the first
  comment, the reply field. Clicking the plane or Esc closes it.
- **Levels of detail**: Full — avatar + thread count. Compact — a smaller pin with a 💬 glyph and the thread count. Overview — item
  pins hide; each frame shows **one pin with its number of open threads** inside its top-right corner (click: zoom to
  the frame); free items keep a small pin.
- **Comments panel**: the top bar's 💬 (with the open-thread count) opens the app's comments panel at the right
  (Open / Resolved): **Canvas discussion** first (page threads, full cards with reply, "Add comment" as the last row of
  the segmented list), then **On the canvas** in reading order, each row with the item (kind icon, first line, frame
  chip), the quote for text threads, the latest comment, the count, and **Jump to item** (`center_focus_strong`): the
  plane animates to the item (zoom ≥ 90 %, 300 ms emphasized) beside the panel and opens its thread; then **Not on the
  canvas**. The Resolved tab lists resolved threads with **Reopen**. The floating toolbar and zoom control move left
  to stay clear of the panel.
- **Canvas discussion** lives in the panel (a canvas has no title column to put it under, unlike pages).
- **Others' activity**: a new thread or reply from someone else appears live (relay, comments.md §8): its pin pops in
  with a short `tertiary` ring; the panel marks the row unread (a dot) until opened; an @mention also shows the
  snackbar "Mia mentioned you in a comment" with **View** (jump), and reaches the Inbox as everywhere.
- **Resolved**: the pin and the tint go away; the thread stays in the panel's Resolved tab.
- **Phone**: pins and the item toolbar as on the desktop; a thread opens in a **bottom sheet** (with the item named at
  the top), the panel is a tall bottom sheet; Jump closes the sheet and pans.
- **No "beside the item" mode** (decided): the editor's `comments.inline = beside` preference does not apply on a
  canvas; a canvas always uses pins (a card beside an item would cover neighbouring items and arrows).

### 4.4 Search, backlinks, mentions

- **Search**: block text is indexed as today; placements are not. A hit in a canvas opens the canvas and zooms to the
  item (`zoomTo(blockId)`, 300 ms emphasized). The command palette gets "Canvas: Zoom to fit", "Canvas: Zoom to
  selection".
- **Backlinks**: page links in cards and page cards are links from the canvas page; embed cards add the embed
  design's reference (source page shows "Embedded in <canvas>").
- **@mentions** in cards notify as in pages.

## 5. Canvas text is embeddable

- A canvas item is a **contiguous run of blocks** of the canvas page (§2.2, kept contiguous on insert: a new block in
  an item gets a position between its neighbours in that item). So an embed of `(canvasPage, firstBlock, lastBlock)`
  is a whole card or a part of it, and "blocks later inserted inside the range" are the card's new paragraphs. **No
  change to the embed model.**
- The **Select Blocks** mode on a canvas: the `/embed` picker opened on a canvas page shows the canvas (not a column).
  Clicking a card selects the whole card (checkbox on its top-left corner, ⋮ turns into a checkbox as in pages);
  Shift+click extends to its single blocks within that card; selections across cards are not allowed (a range must
  be one card) (Q5). A frame cannot be picked as a range in C3; "Embed this frame" (a live picture of a region) is C4.
- From the canvas itself, the item menu has **Copy embed** (puts an embed of that card on the clipboard: paste into a
  page = embed block) and **Copy link to item** (`hiki:page/<id>#block=<head>`, opens the canvas zoomed to it).
- An embed card on a canvas *of* that same canvas is refused by the embed design's cycle rule.

## 6. Rendering and interaction

### 6.1 The plane in Compose

- `CanvasScreen` = a `Layout` whose children are the **visible** items only (culled against the viewport + 1 screen of
  margin) from a uniform-grid spatial index (cells of 1,024 dp; rebuilt per changed item, O(items in cell)).
- Transform: plane → screen by `offset + scale`. Items are measured **in plane units** (a 320-dp card is 320 dp wide
  at any zoom) and placed with `graphicsLayer { scaleX/scaleY/translation }` on one parent layer.
- **Crisp text**: Skia (desktop, web) replays recorded layers at the new scale, so text stays vector; Android's
  RenderNode may cache glyphs at the old size. Rule for all platforms: during a pinch or wheel-zoom the layer scales;
  **150 ms after zoom settles, items are re-laid out at the exact zoom** (text size × zoom, layer scale 1). The C0
  spike measures this on Android and iPad Safari (web) before C1 starts.
- **Text layout cache**: `TextMeasurer` results keyed by `(blockId, textVersion, width, fontScale, theme)`; only the
  active card has a real `BasicTextField` (the editor's block field, with RTC deltas and carets); all others are drawn
  from their cached layout, exactly as the document editor draws inactive blocks.
- **Levels of detail** (by on-screen size, not zoom alone):

| LOD | When | Text card | Embed card | Frame | Arrows |
|---|---|---|---|---|---|
| **Full** | zoom ≥ 60 % | text | header "From <page>" + live blocks | title + outline | route, heads, label |
| **Compact** | 25–60 % | first heading/line, other lines as rounded "greek" bars | collapses to a chip: page icon + "From <page>" + first line | title larger (stays ≥ 14 sp on screen) | route, no label |
| **Overview** | < 25 % | a filled rounded rect in its colour | chip, title only | big title over a tinted area | thin lines |

  Compact and overview draw no text layout except titles: 5,000 items at overview cost 5,000 rect draws.

### 6.2 Input

| | Desktop (mouse/trackpad) | Touch (phone, tablet) | Pencil (iPad web, C5) |
|---|---|---|---|
| Pan | wheel / two-finger scroll; Space+drag; middle-drag; Hand tool | one finger on empty plane; two fingers anywhere | — |
| Zoom | Ctrl/⌘+wheel and pinch (at pointer); Ctrl+= / Ctrl+− ; Shift+1 fit all, Shift+2 selection, Ctrl+0 100 % | pinch | — |
| Select | click; Shift+click adds; drag on empty = marquee (touching items, Alt = fully inside) | tap; long press on empty + drag = marquee | tap |
| Move | drag item (body, not text while editing) | long press + drag | drag |
| Edit text | double-click or Enter | double tap | double tap |
| Arrow | Arrow tool (A), or drag from an item's side handle | side handle | draw (C5) |

- **Snapping** (on by default, Alt/⌥ disables while dragging): to other items' edges and centres within 6 screen px,
  shown as 1 dp `tertiary` guides with equal-spacing markers; to an 8 dp grid when no guide applies (grid dots shown
  ≥ 60 % zoom). Resize snaps the same.
- **Keyboard**: V select, H hand, T text, F frame, A arrow, E embed, P page card, I image; Delete;
  Ctrl+D duplicate; Ctrl+G / Ctrl+Shift+G group/ungroup; ] / [ forward/backward, Ctrl+] / Ctrl+[ front/back; arrow keys
  nudge 1 dp (Shift: 8 dp); Enter edits, Esc leaves editing then deselects; **Tab / Shift+Tab move focus through items
  in reading order** (screen readers announce kind, text, "From <page>", connections).
- **Minimap** (C4, off by default, `M`): bottom-right, frames and item rects, the viewport as an outline, drag to pan.
- Phone: the same plane with full editing (decided 12); the toolbar shows Select · Text · Frame · Arrow · Embed and a
  "+" overflow (Page card, Image, Hand); arrows by side handle only.
- **First open** (no saved viewport on this device): fit the whole canvas, unless that would drop below the Full LOD on
  a small screen; then the first frame in reading order at 70 %, top-left aligned. Afterwards the viewport is restored
  per device (Q10).

### 6.3 Arrows

- Routes: **elbow** ★ (orthogonal, one or two bends, avoids crossing its own items), straight, curved (cubic, tangents
  normal to the sides). Heads: end ★ / both / none. Solid ★ / dashed.
- Ends attach to an item and a side; `Side.Auto` picks the sides facing each other on every render (so moving a card
  re-routes cleanly). Dropping an end on empty plane makes a free end.
- The label sits at the route's midpoint on a `surface` pill; double-click the arrow to type it.
- Selection shows both end handles (drag to reattach) and the route's mid handle (elbow: drag the middle segment).
- C2 routes are not obstacle-avoiding beyond their own two items (Q9).

### 6.4 Toolbar

**M3 Expressive floating toolbar**, vibrant (`primaryContainer`), at the bottom centre (decided 2). Items: Select ·
Hand │ Text · Frame · Arrow │ Embed · Page · Image │ (overflow on phone). No sticky note tool (decided 3/11). The selected tool is a filled toggle (shape morphs to the round, `onPrimaryContainer` → `primary`/`onPrimary`).
A zoom control sits bottom-right: − · "84 %" (menu: Fit all, Fit selection, 50/100/200 %) · +.

A **selection toolbar** (the app's formatting bar, ui-formatting-bar.md) floats above the selection: text size, align,
arrow route/heads, z-order, group, "⋮" menu (Copy embed, Copy link, Duplicate, Delete). Colour is not here: it is in
the item toolbar.

**Item toolbar** (decided 3/11): while an item (or a multi-selection) is selected **or being edited**, a small
vertical toolbar stays **8 dp left of it**, top-aligned, for every item kind except connectors (text or not: text
card, embed, page card, image, frame). Like the editor's block handle (editor.md §14) but always visible while the
item is active, not only on hover, and on touch too. `surfaceContainerHigh`, 20 dp corners, elevation 2, 40 dp
buttons:
- **Colour circle**: a 20 dp circle in the item's colour (no colour: an outlined circle with a slash). Click opens a
  palette popover to its right: **None** and the six colours as 32 dp circles in one row (two rows of four on phone),
  the current one ringed. One `canvas.set Color` per selected item, one undo step.
- **Comment** (`add_comment`): starts a block thread on the item (§4.2). For people with **Can comment** it is the
  toolbar's only button.
- **Drag handle** (`drag_indicator`): drags the item even while its text is being edited (where a drag in the text
  selects text), which also answers risk 2 on touch.
- It moves with the item, stays on screen (flips to the right edge when the item's left edge is off screen), and
  hides while dragging, at Overview LOD and for viewers.

### 6.5 Item chrome (decided 3/11)

Surfaces, from back to front, **chosen per mode** (user, 2026-12-03: second round "step at least one down", "frames
shouldn't have an outline"; third round "still way too dark in light mode, put them down 1 still, or even 2"; decided:
two steps, `surfaceContainerLow`). Frames have **no outline**: they separate from the plane by fill only, and stay opaque. Cards have **no shadow at
rest** (M3 filled card, elevation level 0); a card being dragged rises to level 3. Contrast on the baseline scheme:

| Layer | Light | Dark |
|---|---|---|
| Plane (+ dot grid) | `surfaceContainer` #f3edf7 | `surfaceContainerLowest` #0f0d13 |
| Frame | `surfaceContainerLowest` #ffffff | `surfaceContainer` #211f26 |
| Card in a frame (text, page, image, embed) | **`surfaceContainerLow` #f7f2fa** (decided) | `surfaceContainerHighest` #36343b |
| Card straight on the plane | `surfaceContainerLowest` #ffffff (as a frame) | `surfaceContainerHighest` #36343b |
| Embed header strip (only in the header-strip alternative) | `surfaceContainer` | `surfaceContainerHigh` |

| Pair | Light | Dark |
|---|---|---|
| Frame vs. plane | 1.15 : 1 | 1.19 : 1 |
| Card vs. frame | 1.10 : 1 | 1.33 : 1 |
| Card on the plane vs. plane | 1.15 : 1 | 1.57 : 1 |
| Body text on a card in a frame | 15.5 : 1 | 9.5 : 1 |
| Body text on a card on the plane | 17.1 : 1 | 9.5 : 1 |

Why per mode: in light mode lower containers are lighter, so the card goes **down** from the frame's white, two quiet
steps below High (the user: High and Container were "still way too dark"). In dark mode the steps run the other way
(higher = lighter), so the frame moves up to `surfaceContainer` and the card stays at `surfaceContainerHighest`
(1.33 : 1; `surfaceContainerHigh` would give only 1.13 : 1). **Light mode, a card straight on the plane** takes the
frame's surface (Lowest): at Low it would be only 1.04 : 1 against the `surfaceContainer` plane; a card dragged into or
out of a frame changes surface with it, which also shows where it now belongs. Dark needs no such rule.

- **Coloured item** (`color`): the colour's **container** fills the card and its **on-container** colours the text
  (`CalloutPalette`: harmonised hue, light container L 0.94 / on 0.34, dark 0.34 / 0.92; Red = `errorContainer` /
  `onErrorContainer`; Grey = `surfaceVariant` / `onSurfaceVariant`). A coloured frame takes the container at 50 %
  mixed into the frame surface (still opaque) and its title the on-container colour. A coloured embed card takes the
  container as its one surface.
- Text card: 16 dp corners and 16 dp padding.
- Frame: 28 dp corners; title above-left in Title Medium (heading-kind title: Headline Small).
- Embed card (**still open**; default = the **card look decided for embeds in pages**, so an embed looks the same in a
  page and on a canvas): one card surface, 16 dp corners, 6/16/12 dp padding; inside it a 32 dp label row with the
  `stacks` icon and "From <page>" (Label Medium, the page name in `primary`, a link), the actions (↗ Open source, Edit
  range, Unembed) on hover; then the live blocks. Alternatives kept for now: a header strip (the label on its own
  segment, code-block look), a footer caption, a left accent bar.
- Page card: icon + title in Title Medium, the page's first lines muted, its type chip.
- Selected: 2 dp `primary` outline, 8 dp square resize handles at the corners (touch: 24 dp targets), round side
  handles for arrows on hover.

### 6.6 A canvas inside a document

An embed block in a document can point at a canvas **frame** (C4): drawn as a fixed-height live picture of the frame
at the overview/compact LOD, click opens the canvas zoomed there. Until then a page link to the canvas is the way.

## 7. Export, publish, MCP

### 7.1 Export

| Format | What |
|---|---|
| **PNG** | the whole canvas or the selected frame(s), 1×/2×, transparent or `surface` background. App-side (Compose `ImageBitmap` on desktop/Android, the browser canvas on web). |
| **SVG** | vector: rects, paths, arrows; text as `<text>` with the export fonts embedded (images.md §9.1 shows Skia needs outlines for *reading* SVG text; writing is fine, browsers draw it). Core writer, pure. |
| **PDF** | one sheet sized to the canvas/frame bounds through the existing `PdfWriter` (vector, text selectable), or "Fit to A4/Letter" scaled. |
| **Markdown / HTML** | the **reading-order fallback**: `# Canvas title`, a `## Frame title` per frame, each card's blocks as Markdown (embed cards as their embed block, page cards as links), and a final "Connections" list: `- Idea A → Idea B: label`. Placements are kept in the Hiki-export ZIP only, as a `canvas.json` sidecar for re-import. |

The Export dialog gains a "Canvas" layout row (Whole canvas | Selected frames) for PNG/SVG/PDF and keeps Markdown/HTML.

### 7.2 Comments in exports

As for pages: not exported.

### 7.3 Publish

The published page is **positioned HTML**: one `<div>` per item with absolute plane coordinates inside a scaled
container, arrows as one inline `<svg>`, text as real HTML text (crawlable), plus the reading-order HTML in
`<noscript>`/print CSS. The optional script adds pan/zoom (wheel, pinch). Embed cards render their source only where
the source page is published (§3).

### 7.4 MCP

- `read_page` on a canvas returns `layout: "canvas"` and the blocks **in reading order** grouped per item:
  `{item: headId, kind, frame?, x, y, w, h, blocks: [Markdown…]}` plus `connectors: [{from, to, label}]`. An agent
  that ignores the extra fields still reads the content in a sensible order.
- `append_to_page` on a canvas puts the blocks into one new text card in the "Unplaced" lane (§2.6) unless `canvas:
  {x, y, frame?}` is given.
- New tool (C4): `update_canvas` with `add_item`, `move_item`, `connect`, `remove_item`, `set_style` (batches, one
  operation). `create_page` gains `layout: "canvas"`.

## 7.5 The mockup (`mockups/canvas.html`)

Top bar: Device (Desktop | Tablet | Phone), Theme, Role (Can edit | Can comment | Can view), Embed source (Readable |
No access), Zoom presets (Fit, 100 %, 40 % = Compact LOD, 15 % = Overview LOD), **Mia comments** (a remote comment with
an @mention arrives: pin pops in, unread row, snackbar with View), **Edit source page** (someone inserts a block inside
the embedded range: the embed card grows live), Reset. Alternatives panel (★ = recommended), only what is still open or
a preference: the embed card look (Card as in pages ★ | Header strip | Footer caption | Accent bar), snapping,
minimap. The decided choices (bottom toolbar, elbow arrows, filled cards, light cards `surfaceContainerLow`, comment
pins counting threads) are fixed.

Comments in the mockup: pins on the interview card (block thread), on Findings (a text thread on "Boards are where ideas
start") and on the "feeds" arrow; click a pin or the tinted text for the thread popover (reply with Enter, ✓ resolves
with Undo); select a card → item toolbar → Comment for a new thread; double-click a card, select text → Comment in
the small formatting bar for a text thread; 💬 in the top bar for the panel (Canvas discussion, On the canvas with Jump,
Resolved with Reopen, Not on the canvas after deleting a commented card); zoom out for compact pins and per-frame
counts; Phone for the bottom sheets; Can comment for the comment-only toolbar.

What works: pan (wheel, Space+drag, middle-drag, Hand, one finger on touch), zoom (Ctrl+wheel, pinch, ±, menu), select
(click, Shift, marquee), move with snapping guides and the 8 dp grid, drop into / out of a frame (children are
frame-relative), resize, z-order, delete with Undo snackbar, Ctrl+Z/Ctrl+Shift+Z, Ctrl+D, nudge; tools T/F/A/E/P/I;
the item toolbar left of the selected or edited item (colour circle → palette with None + six colours; drag handle
that moves the item even while editing); the sidebar (☰) with the canvas among the pages, with its own icon;
arrows by the Arrow tool or a card's side dot, arrow toolbar (route, heads, dash, label), double-click an arrow to
label it; embed dialog with the Select Blocks range (click first, Shift-click last); page card picker; LOD switching;
remote presence outline ("Mia"). Simplified: touch drags items without the long press of §6.2; text
editing is a plain contenteditable, not the block editor.

## 8. Phases and effort (one developer-agent, Hiki's pace)

| Phase | Contents | Effort |
|---|---|---|
| **C0 spike** | Compose plane with 2,000 cards on desktop, wasm (iPad Safari), Android: layer-scaled zoom + re-layout on settle, crisp text, 60 fps pan, culling. Throwaway. | 2–3 days |
| **C1 MVP** | `Page.layout`, `blocks.canvas`, `canvas.set` (apply, inverse, validation, footprint, relay, OPS bump, simulation + race tests), unplaced lane; plane, LOD, toolbar, select/marquee, move/resize/snap, z-order, text/frame/page card/image items, item colours + item toolbar, multi-block text cards, undo (soft geometry preconditions), search zoom-to, Markdown/HTML fallback export, MCP read + append; **comments** (§4: Comment in the item toolbar, text comments from the card's formatting bar, pins with LOD, thread popover, panel with Canvas discussion and Jump to item, phone sheets, Can comment role) | ~3.5 weeks |
| **C2 arrows** | connectors (elbow/straight/curved, heads, dash, labels as blocks), reattach, groups, align/distribute | 1–1.5 weeks |
| **C3 embeds** | (after Embed blocks ships) embed cards with LOD collapse and access states, Select Blocks on a canvas, Copy embed / Copy link to item | 1 week |
| **C4 polish** | PNG/SVG/PDF export of canvas/frame, publish, minimap, live drag presence, embed of a frame into documents, `update_canvas` MCP, database cards | 2 weeks |
| **C5 later** | pencil ink/freehand, templates, convert page ↔ canvas, nested frames, obstacle-avoiding routes | open |

**Why comments fit C1** (user, 2026-12-03: "adding comments needs to be implemented"): they need nothing C1 does not
already build. The backend, sync, permissions, mentions, Inbox and thread UI exist (comments.md §12); items are blocks
from C1 on, so block and text threads anchor without new code; the text field in a card is the editor's field, which
already has the formatting bar's Comment. The canvas-specific work is UI only: pins at constant screen size with LOD,
the popover that follows its item, the panel's reading order and Jump, the phone sheets (~3 days). Arrow threads come
with arrows in C2 (the label block exists from then on).
## 9. Risks

1. **Text crispness and speed of zoom in Compose** (Android RenderNode glyph caching, wasm on iPad Safari). Mitigation:
   the C0 spike before anything else; re-layout on settle; LOD keeps text layout small.
2. **Gesture conflicts** between the active text field (selection drag) and item drag/pan, especially on touch and
   web IME (ime-web-research.md). Mitigation: only one active field; drag starts from the card's padding/border or a
   long press; an editing card captures drags until Esc.
3. **Items as runs of blocks**: keeping a multi-block card contiguous in block order across concurrent inserts.
   Mitigation: positions are fractional between the item's own neighbours; reading never *relies* on contiguity (a
   member names its head), only embed ranges do, and the embed range rule handles an interleaved stray block by
   including it (acceptable, rare).
4. **Undo noise** with per-field preconditions while others move things: settled by skipping geometry silently
   (decided 8, §2.8), which needs the new soft precondition in the UndoManager.
5. **Old installed clients** see a column of blocks; they can edit text safely, and blocks they create land in the
   "Unplaced" lane. Acceptable; the release notes say so.
6. **Scope creep toward a whiteboard** (freehand, shapes library). Kept to C5 and explicitly not Excalidraw: drawings
   stay SVG images (images.md).

## 10. Questions

All answered 2026-12-03 (see **Decided** at the top): grey is the sixth colour; comments as pins; light cards in a
frame `surfaceContainerLow`; the pin counts threads. Still open:

- **Embed card look on the canvas**: the card look of page embeds ★ (default), header strip, footer caption or left
  accent bar (the mockup's Alternatives, item 1).

### The questions as they were asked

1. **Page kind or block?** Recommend: page kind (§1); a canvas inside a document = an embed of a frame (C4).
2. **Toolbar placement**: bottom-centre floating toolbar ★ vs. vertical left edge (more room for the plane's width on
   desktop; collides with the sidebar). Recommend bottom-centre, the same on phone.
3. **Card chrome**: text cards filled (`surfaceContainerLow`) ★ or borderless until hovered; embed cards with a header
   strip ★, a footer caption, or a left accent bar. Recommend filled + header strip: "From <page>" first is what tells
   an embed apart from local text.
4. **Converting a page to a canvas (and back)**: not in C1. Later: page → canvas puts the column into one tall text card
   per top-level section; canvas → page writes the reading order. Recommend later (C5) behind a confirm.
5. **Embedding from a canvas**: one card (or a block range inside one card) only ★, or allow ranges across cards in
   block order? Recommend one card: block order across cards is creation order and means nothing to a person.
6. **Nested frames**: recommend not in C1–C4 (one level keeps "move frame = one field" simple and the Markdown fallback
   flat).
7. **Default arrow route**: elbow ★ (tidy diagrams, matches M3's rectilinear look) vs. straight vs. curved. Recommend
   elbow, with straight/curved in the selection toolbar.
8. **Undo when someone else moved the item since**: the standard "Undo anyway?" dialog, or skip geometry fields that
   changed and undo the rest silently ★ (text and deletions keep the dialog). Recommend skipping silently for `At`,
   `Size`, `Z`: on a shared board, a dialog for every nudge is noise, and the other person's move is newer intent.
9. **Arrow routing quality**: simple own-items-only elbow routing in C2 ★, or obstacle-avoiding routing (A* on a
   sparse grid) later. Recommend simple first.
10. **Viewport**: per device and private ★, or shared "follow me" for presenting? Recommend private; "Follow <name>"
    from the presence avatars is a C4+ nicety on top of drag presence.
11. **Sticky colours**: the 6 callout tonal colours ★ (consistent, theme-aware) vs. a free colour picker. Recommend the
    callout palette.
12. **Phone**: full editing ★ or view + light edits? Recommend full editing with the same toolbar (overflow menu), since
    touch is needed for tablets anyway; arrows only by side handle.
13. **Should canvases show in the sidebar with their own icon** (a `dashboard_customize`-like glyph) ★ — yes,
    recommended, so people know the click opens a plane.
14. **Database cards** (a live database block on the canvas): C4 ★, fixed height, scrolls inside. Recommend C4.
