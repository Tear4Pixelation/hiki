# Formatting bar

The editor's selection toolbar. Approved mockup: [mockups/formatting-bar.html](../../mockups/formatting-bar.html) (default settings). First implemented in the prototype: `Protiki/app/.../editor/FormattingBar.kt`. Ported to the real app in M5 (`hiki/app/.../editor/FormattingBar.kt`); "Turn into" there lists all M5 block kinds ([editor.md](editor.md)).

## Look

Two **floating toolbars** (M3 Expressive floating toolbar, [spec](https://m3.material.io/components/toolbars/specs)), joined like a split button.

| Property | Value |
|---|---|
| Toolbar height | 48 dp (lower than the spec's 64 dp, on purpose) |
| Toolbar padding | 8 dp leading and trailing (spec), 4 dp above and below the buttons (48 dp height); 4 dp between buttons |
| Outer corners | full (24 dp) |
| Where the two toolbars meet | 2 dp gap; inner corners 8 dp, 12 dp while the toolbar is hovered |
| Container | the menus' container colour (see Colours), elevation level 3 |
| Buttons | 40 dp, no container |
| Format that is on | round fill in the menus' selected colours |
| State layers | hover 8 %, press 10 %; no ripple |
| Icons | Material Symbols Rounded, 20 dp |
| Menus | M3 Expressive vertical menu (see Menus) |

### Colours

**User decision 2026-11-14:** the toolbar has the same colours as its menus, and both come in the two M3 styles, **vibrant** (default) and **standard**. The style is a local setting, `ui.colorStyle` = `vibrant` | `standard` (no settings UI yet; desktop: the properties file in the data directory; web: localStorage key `hiki.ui.colorStyle`; read at start). It applies to every menu of the app (page tree too) and to the bar.

| Role | Vibrant | Standard |
|---|---|---|
| Container (bar and menus) | `tertiaryContainer` | `surfaceContainerLow` |
| Content | `onTertiaryContainer` | `onSurface` (menu icons and trailing text `onSurfaceVariant`) |
| Selected (format on, current item) | `tertiary` fill, `onTertiary` | `tertiaryContainer` fill, `onTertiaryContainer` |
| State layer | `onTertiaryContainer` | `onSurface` |

Deviation from the toolbar spec, on purpose (the user's rule that the bar matches its menus wins): the spec's vibrant toolbar is `primaryContainer` with `surfaceContainer` / `onSurface` toggles, its standard toolbar `surfaceContainer` with `secondaryContainer` toggles. The menu colours above are the menu spec's.

### Menus

"Turn into", the link picker and More are `HikiMenu` (`ui/menu/HikiMenu.kt`), the one menu implementation of the app, following the [M3 vertical menu spec](https://m3.material.io/components/menus/specs) (user decision 2026-11-14; supersedes the earlier 8 dp padding on all sides and the `primaryContainer` colours):

| Property | Value |
|---|---|
| Group padding | 4 dp on all sides (user decision 2026-11-14; the spec diagram has 4 dp left/right, 2 dp top/bottom, which looked thinner at the top and bottom) |
| Groups | separate containers 2 dp apart, 16 dp outer corners, 8 dp corners where two groups meet; no dividers between groups |
| Items | 48 dp high, 12 dp padding, 2 dp apart; corners 4 dp; at the group's ends concentric with the group (its corner minus the 4 dp padding): 12 dp at the menu's top and bottom, 4 dp next to another group; selected, hovered, focused and pressed 12 dp |
| Icon | 20 dp, 8 dp to the label; trailing text (shortcut, Markdown prefix) 8 dp after the label |
| Width | 112–280 dp; the link picker is 280 dp |
| State layer | flat (no ripple): hover 8 %, focus 10 %, press 10 % |
| Elevation | level 2 |
| Danger items | destructive items (`danger = true`: "Move to trash", "Remove property", "Delete type…") draw their label, leading icon and state layers (same 8 % / 10 %) in `error`, in both styles; trailing and supporting text keep the icon colour; never shown selected (user decision 2026-11-15). Contrast of `error` on the container: vibrant 5.04:1 light / 5.47:1 dark, standard 5.93:1 light / 10.00:1 dark |

More has three groups (in compact mode four): Strikethrough / Select block / Copy; Cut / Clear formatting / Delete; Undo / Redo. The link picker's first group holds the search field and the matching pages (the highlighted page shows selected; ↑/↓ move it, Enter links); "Remove link" is a group of its own.

### Context menu

Proposed — for user review (2026-11-14). Right-click, Shift+F10 or the context-menu key shows Hiki's own menu (`HikiMenu` visuals, current colour style) instead of Compose's default text menu (on desktop a plain white AWT-like list, on the web Compose's own menu); the browser's native menu never shows over the app (Compose cancels it on its canvas).

- **Text fields** (page title, rename dialog, link picker search): Cut, Copy, Paste, Select all, one group, 20 dp icons, the shortcut as trailing text (Ctrl+X / ⌘X …). Items that do not apply are shown disabled (38 %): Cut and Copy without a selection, Select all when everything is selected, Paste when the clipboard holds no text (desktop and Android; on the web Paste stays enabled, since reading the clipboard needs the browser's permission prompt, which Paste then triggers).
- **Editor**, three groups (user decision 2026-11-14), every action the formatting bar's own command:
  - **Edit:** the same group (Copy is Markdown across blocks, Select all widens from the block to the page like Ctrl+A).
  - **Format**, while a block is being edited: Bold, Italic, Strikethrough, Inline code with their shortcuts; **Link…** (enabled with a selection or inside a link) opens the bar's page picker where the context menu was; **Remove link** when the selection is inside a link; **Clear formatting** (enabled with a selection, as in the bar's More menu).
  - **Block**, while a block is edited or blocks are selected: **Turn into ▸**, a cascading submenu with the bar's block kinds (icons, Markdown prefix as trailing text), the current kind selected; for a mixed selection none is selected and the item's trailing text says "Mixed" (else the current kind, like the bar's label).
  - A right-click outside the selection first moves the caret there (as a click would); inside it keeps the selection. On the web Paste is always enabled.
- **Placement (user decision 2026-11-14): never on top of the clicked line**, so its text stays visible. In text fields (editor blocks, page title, rename dialog, link picker search) the menu opens **below the line** that was right-clicked (its top 4 dp under the line's bottom; the 4 dp proposed), horizontally starting at the pointer (flipped to the left when it does not fit, kept inside the window), or **above the line** (its bottom 4 dp over the line's top) when there is not enough room below. Only when neither side fits does it take the side with more room, as far from the line as the window allows. Shift+F10 / the context-menu key: the same around the caret's line, starting at the caret; a selection across blocks: around the selected rows. One-line fields (dialogs, link picker) treat the whole field as the line. The formatting bar sits above the selection, so the menu normally opens on the other side; when it has to go above and the bar is there, the menu simply **overlaps the bar** (decision: it never covers the text, and stays next to the pointer rather than jumping above the bar; the bar is not usable while the menu is open anyway). Sidebar rows keep opening their menu at the pointer. Rule: `contextMenuPosition` in `ui/menu/HikiContextMenu.kt` (pure, `ContextMenuPositionTest`).
- **The formatting bar stays** (user decision 2026-11-14): a right-click inside the selection, Shift+F10 and the context-menu key leave the bar exactly where and as it is; the menu opens over it. A right-click outside the selection moves the caret (above), the selection collapses and the bar fades out once, as for any collapse. (The flicker before: the editor counted a right press as "pointer down", which hides the bar until release; only the primary button counts now.)
- The first enabled item is highlighted when opened from the keyboard. The field keeps focus and its selection (the menu does not take focus): ↑/↓ move the highlight, Enter/Space choose, Esc/Tab close, any other key closes it and goes to the field (←/→ are menu keys). A click outside closes it. The keyboard highlight is drawn as M3's focus state (10 % state layer, 12 dp corners), so "selected" only marks a current choice.
- **Submenus** (shared `HikiMenu`, `submenu(...)`): the item has a trailing `arrow_right` (20 dp) and stays in the active state while its submenu is open; the submenu opens beside it (2 dp past the group's padding, its first item level with the item), on the other side when it does not fit. Hover or click opens it, hovering another item closes it; → or Enter opens it with its selected (else first) item highlighted, ↑/↓ move inside it, Enter chooses, ← or Esc close only the submenu. The submenu's popup never takes focus either.
- Implementation: `ui/menu/HikiContextMenu.kt` (state, popup, the right-press catcher: it consumes the secondary press in the Initial pass, before the field, so Compose's own right-click detectors never fire), `ui/menu/TextFieldContextMenu.kt` (plain fields), `editor/EditorContextMenu.kt`. Desktop also draws any other Compose context menu (`LocalContextMenuRepresentation`, e.g. a future field without the wrapper) as a Hiki menu (`platform/DesktopContextMenu.kt`).
- Sidebar rows: a right-click opens the row's "More" menu at the pointer ([ui-sidebar.md](ui-sidebar.md) "Menus").

**Press spring:** a pressed button grows 12 dp wider (corners 20 → 14 dp) with `fastSpatialSpec`, and springs back on release. The wide state is held at least 120 ms so a quick tap still shows it. The bar is anchored at its centre, so it grows equally to both sides.

## Content

1. Formatting toolbar:
   - **Text ▾**: "Turn into" Text / Heading 1–3 / Bulleted list. The label shows the current kind, or "Mixed".
   - Bold, Italic, Strikethrough, Inline code. Toggling a format that shows "on" removes it.
2. Actions toolbar:
   - **Link**: page search. "Remove link" appears when the selection is already a link.
   - **Select block**.
   - **Copy as Markdown**.
   - **More**: Cut, Clear formatting, Delete, Undo, Redo.

Below 600 dp of width, Strikethrough, Select block and Copy move into More, "Text ▾" becomes a "T" icon, and **Outdent** and **Indent** buttons take their place (Shift+Tab and Tab: list levels, out of and into quotes and callouts, docs/callouts.md §3). Phones have no Tab key; the compact bar is chosen by width alone, so a narrow desktop or web window shows the two buttons too. That is intentional (approved 2026-11-27): the width decides the layout, not the device, and the buttons are harmless with a keyboard.

## Docked on touch

Approved by the user 2026-12-23, mockup [mockups/phone-bars.html](../../mockups/phone-bars.html) (V1, "Insert first"). Code: `editor/DockedFormattingBar.kt`, `editor/InsertMenu.kt`.

**Phones** (editor narrower than 680 dp): the first segment has two pages in one place and at one width (232 dp inside); › and ‹ slide between them (no motion with reduced motion). The second segment never moves.

| Segment | Buttons |
|---|---|
| Page one | Turn into (T ▾), Bold, Italic, Link, › |
| Page two | ‹, Indent, Undo, Comment (icon only; Inline code where the page has no comments), ⋮ |
| Second segment | **+** (Insert), **Hide keyboard** at the very end |

**Tablets** (680 dp and wider): one bar without pages: Turn into (its label), Bold, Italic, Strikethrough, Inline code, Link, Indent, Comment, ⋮, then + and Hide keyboard.

- **Margins:** 8 dp at the sides on phones (16 dp on tablets); 8 dp above the keyboard, 16 dp from the bottom without it.
- **Indent** indents with one tap while the block isn't indented. Once it is (a list level, or inside a quote or callout), the button has a ▾ and opens Outdent and Indent; that menu stays open for several levels in a row. The button is 56 dp wide in both states, so nothing moves.
- **⋮:** Inline code, Strikethrough (phones only), Clear formatting / Select block, Copy as Markdown, Cut, Delete. Redo is in the top bar.
- **Hide keyboard** hides it and keeps the caret; while it is hidden the button is **Show keyboard**.
- **Menus** open 4 dp above the bar, never under the keyboard.
- **Insert (+):** the slash menu's commands above the bar, 240 dp wide, at most 400 dp of list, "Insert" first with Image at its top. The keyboard stays up and what is typed filters the list, in a field at the menu's bottom: **nothing is written into the page** until an entry is chosen, which then goes to where the caret was. An entry is highlighted (Enter chooses it) only once something is typed. A tap elsewhere, on + again or Esc closes it. It is drawn in the editor, not in a popup, so the focus moves between two fields of one window. Off in code and math blocks, as `/` is.
- **Canvas cards** on phones use the same bar without +.

### The phone's top bar

Menu, the page's title, Sync and ⋮ (`shell/PhonePageMenu.kt`). ⋮ holds Share, Comments (the number of open threads as trailing text), Iterations / Undo, Redo / the people on the page with "Show others when I'm on a page". View only and View as show their level there as a disabled first entry.

## Behaviour

- **Mouse / keyboard (desktop, web):** the bar floats 8 dp above the selection's first line, or below the selection if there is no room above.
  - It shows once the pointer is released, or after a keyboard selection has been still for 150 ms.
  - Typing replaces the selection and hides the bar.
  - Esc hides the bar for the current selection.
  - Bar buttons never take focus, so the text selection stays.
  - **The bar stays put while it is up** (proposed — for user review, 2026-11-14; the user: unless it would move by a lot, the bar does not move when a format is applied). Applying a format adds or removes markers (`**`, `` ` ``…) and shifts the selection, so its centre moves a little; the bar keeps its horizontal position and moves only when one of these holds: the centred place is **more than 48 dp** away (proposed threshold), the selection's **first line changes** (another block, or another wrapped line), or the bar at its kept place would no longer be on screen (16 dp margins, e.g. after a window resize). A kept bar is therefore always within 48 dp of its centred place, over the selection. The same rule holds while the selection is extended with the keyboard. Real moves animate horizontally with `fastSpatialSpec`; vertically the bar always follows its line at once (scrolling, a heading's taller line). Each new showing (a new selection after the bar hid, e.g. the user selects elsewhere with the mouse) is placed centred as before. The kept position is the bar's centre, so the press spring still grows the bar to both sides. Rule: `editor/FormattingBarPlacement.kt` (pure, tested in `FormattingBarPlacementTest`); placement: `PageEditor.kt` (`FloatingBarPosition`, `placeAboveSelection`).
- **Touch (Android, iOS; any device once a touch pointer is used):** the bar is **docked above the keyboard and always shown**, centred, with its own layout (next section).
- **Markers:** they stay visible while the bar is up. Selections live in the active block, which shows raw Markdown.
- **Link shortcut:** Ctrl+K is not bound to Link, because Ctrl+K opens search.
