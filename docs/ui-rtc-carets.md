# Live carets and selections (RTC R4): UI spec

> Status: **approved by the user 2026-11-24** ("The mockup looks good. I don't have anything to add"): **alternative A**,
> every open question decided as recommended. **Approved reference (frozen): `Protiki/rtc-carets/rtc-carets.html`.**
> Working copy: Mockup: **`mockups/rtc-carets.html`**, served on 18733
> (`http://192.168.0.51:18733/rtc-carets.html`, NetBird `http://100.79.14.26:18733/rtc-carets.html`). Pick an
> **Alternative** (A, B, C, or **Compare all** for the three side by side on desktop and phone), **Who is here** (one
> person, three, seven with a hidden editor, link guests), the **Device** (Desktop, Phone, Both), the theme,
> **Animate** (off freezes the simulation; on, Anna types, Ben selects, the others idle) and **Show my hidden state**
> ("Show others when I'm on a page" off). Hover a caret, or a face in the facepile, to light that caret up; open the
> facepile and pick a person (phone: tap) to scroll to their cursor. Deep links for review:
> `#alt=all&who=seven&device=both&theme=dark&hidden=1&t=2000` (`t` freezes the simulation at that many ms). Where the
> mockup and this document disagree, this document wins.
>
> **Builds on:**
> - [rtc.md](rtc.md) §5: `presence` gains `caret: {blockId, anchor, focus}` with **character ids and a side**
>   (before / after), throttled to 10 per second, conflated, never persisted, behind the presence privacy gate (A28);
>   drawn per block through `EditorGeometry`, in inactive blocks too.
> - [ui-presence.md](ui-presence.md) (approved 2026-11-18): the eight presence colours, the guest colour, one letter in
>   presence avatars, the facepile (alternative A) with its menu / sheet and the "Show others when I'm on a page"
>   setting. Nothing about the facepile's look changes here.
> - [editor.md](editor.md): body `bodyLarge` 16/24, headings `headlineLarge` / `headlineMedium` / `titleLarge`, code
>   blocks JetBrains Mono `bodyMedium` 14/20 on `surfaceContainer` (header on `surfaceContainerHigh`), inline code on
>   `surfaceContainerHighest`, the active block shows raw Markdown, inactive blocks the formatted text.

## What the UI gets

`SessionSync.caretsOf(pageId): Flow<List<RemoteCaret>>`, next to `viewersOf`:
`RemoteCaret(viewerId, sessionId, blockId, anchor: CharRef, focus: CharRef, lastMovedAt, lastTypedAt)`, where
`CharRef(charId, side)` is rtc.md's id with a side.

- **Same gate as presence:** never the user's own sessions, nobody who hid themselves, only for people who can see the
  page now. A person in the facepile without a caret (focus outside the page's text) is "Viewing now".
- **Per session, not per person** (rtc.md, ui-presence.md open question 7): someone with the page open on a laptop and
  a phone has two carets, both in their colour and with their name. The facepile keeps one avatar per person.
- **Resolution:** the editor maps each `CharRef` to a raw offset in the block (a deleted character resolves to its
  nearest surviving neighbour on the same side), then to the shown text through `EditorGeometry` (the same raw ↔ shown
  mapping clicks use). A position inside hidden markup in an inactive block (for example between `*` and `*`) snaps
  to the nearest shown boundary on its side.
- `lastMovedAt` / `lastTypedAt` are local receive times (the client's clock), so "idle" never depends on another
  device's clock.

## Common rules (every alternative)

### The caret

- A **2 dp** wide bar, **as tall as the line** it sits on (the layout's line box: 24 dp in body text, 36 dp in an H2,
  20 dp in a code block, 24 dp in a table cell; in a block with rendered inline math, whose formulas make lines taller,
  as tall as a line of plain text on the line's baseline, like the own caret there: `PlainCaret.spanOn`,
  `EditorGeometry.Entry.plainCaret`), 1 dp corners, in the person's **presence
  colour** (guests: `onSurfaceVariant`). Centred on the gap between characters (x − 1 dp to x + 1 dp), like the own
  caret.
- **It never blinks** (the user's own caret blinks; that is how "mine" stays distinct, see open question 6), and it
  does not animate between positions: it follows the text exactly while others type (sliding would lag behind the
  characters).
- **The side decides line ends** (rtc.md's `side`): a caret *after* the last character of a visual line stays at the
  end of that line; a caret *before* the first character of the next line sits at its start. Mockup: Yuki, end of the
  first line of the "Support answers…" paragraph.
- **Inactive blocks** show carets and selections the same way, on the formatted text (mockup: Ben selecting across
  "**20 February**; only fixes" in a list item). In the user's own active block (raw Markdown with dimmed markers) they
  sit on the raw text.
- **Code blocks:** the same bar at the code line height (20 dp); the avatar dot's ring (alternative C) takes the code
  background (`surfaceContainer`). A caret in a horizontally scrolled code line that is scrolled out of view is not
  drawn (no edge marker; see open question 4).
- **Tables:** the same, per cell (mockup: Lea typing in a cell).
- **Two or more carets at the same spot** sit **side by side**, 2 dp each, in arrival order (the later one moved
  2 dp to the end), so both colours show as one 4 dp two-tone bar. Mockup: Sam and Tomás at the end of "Timeline".
- **The user's own caret** in the same block moves with the text others insert before it and stays put for text after
  it (rtc.md: carets are character ids, not offsets). Mockup: Anna types "and the status page" before the user's
  caret at the end of the first paragraph; the blinking caret moves right with every character and back when she
  deletes.

### Selections

- A **tint of the person's colour at 24 % alpha** over the selected text, per line, as tall as the line box, 2 dp
  corners; the caret bar sits at the focus end (where the person is extending to), and the flag / dot / avatar sits on
  that caret.
- The user's own selection stays the platform's (Compose `TextSelectionColors`: `primary` at 40 %), so it is stronger
  than anyone else's.
- Selections across blocks (editor.md §4) tint every selected block's text; the caret sits in the focus block.
- Overlapping selections simply stack their tints (two 24 % tints still keep body text readable, see Colours).

### Flags, dots and avatar dots (what the alternatives vary)

- **Name flag** (alternatives A and B): **16 dp** tall, **6 dp** start and end padding, the name in **Label Small**
  (Inter 11/16, Medium 500, 0.5 tracking) in the colour's "on" tone, fill the presence colour, **max 120 dp** wide with
  an ellipsis. Its **bottom-start corner is square** (joined to the caret), the other three **4 dp** (M3 extra-small).
  It sits **on top of the caret**: its bottom edge at the caret's top, its start edge on the caret's start edge, so
  it covers part of the line above (as Google Docs; there is no free room between lines at 16/24).
  - Measured (the mockup's `measure()`, Inter at 11 px in a 16 px box): capitals start **4.00 px** below the flag's
    top and the baseline sits **4.00 px** above its bottom, so the text is optically centred with no extra offset.
  - **Name:** the first word of the display name ("Anna"); a named visitor "Lukas (visitor)"; an anonymous visitor "Visitor" (link holders without an account are "visitors", 2026-11-30).
    The full name is in the facepile tooltip and list.
  - **Near the visible top** (the flag would end within 2 dp of the pane's top edge, for example the first line on
    screen), the flag flips **below** the caret (top-start corner square).
  - **Near the pane's end** (the flag would end within 8 dp of the visible end of the pane), it grows **towards the
    start** instead: its end edge on the caret's end edge, bottom-end corner square. Mockup: Anna at the end of a line
    on the phone, Yuki at the line wrap.
  - **Never overlapping:** flags (and dots, and avatar dots) on one line are laid out in order of x; one that would
    overlap the previous one moves to the end of it plus **2 dp**, and then has all four corners at 4 dp (it is no
    longer joined to its caret; the colour still says whose it is). Mockup: Sam and Tomás.
- **Idle dot** (alternative A): a **6 dp** circle in the presence colour, centred on the caret's x, overlapping the
  caret's top by 2 dp (a pin head).
- **Avatar dot** (alternative C): a **16 dp** `PresenceAvatar` (one letter, Label Small 11/16 SemiBold 600 in the
  colour's "on" tone; an anonymous guest the filled `person` glyph at 12 dp) with a **2 dp ring** in the background it
  sits on (`surface`, `surfaceContainer` in a code block), centred on the caret's x, overlapping its top by 2 dp.
- **Hover** (pointer only): a hit area **16 dp** wide around the caret, from the top of the flag / dot / avatar to the
  caret's bottom. It never takes clicks: a click there places the user's own caret as usual.
- **Idle** means no caret movement and no typing for **3 s** (local receive time).

### The facepile links to carets (proposed)

- **Hover a face** in the facepile (desktop): that person's caret is **spotlit**: their flag shows (A, B), or the
  plain tooltip with the full name above the avatar dot (C), and a **halo** appears behind the caret: 10 dp wide,
  line height + 4 dp tall, 6 dp corners, the presence colour at 24 %, pulsing twice (1 s each). The face's own tooltip
  (the full name, approved) stays. Nothing happens if their caret is off screen (open question 4).
- **The list** (approved menu / sheet): a person row with a caret becomes an action, **"go to their cursor"**: the
  subline says where they are ("Typing in a paragraph", "Selecting in a list item", "In the code block", "In
  “Timeline”" for a heading, "In the table"; guests "Visitor via a link · …"), and choosing it closes the list,
  scrolls the page so their caret is in the vertical middle (clamped to the page's ends) and spotlights it for 2 s.
  Rows of people without a caret stay static with "Viewing now". The phone sheet's lede becomes "Tap someone to go to
  their cursor. Only people who can open this page see who's here."
- The facepile button itself keeps opening the list (one button, as approved); see open question 3 for clicking a
  face directly.

### Phone (touch)

- No hover: nothing reacts to touching a caret, flag or dot (a tap there places the user's own caret).
- **A:** flags show while the person types or moves and for 3 s after, then shrink to the dot, as on desktop.
- **B:** flags only while they type or move (+ 3 s); otherwise the bare caret.
- **C:** the avatar dot, always; names only through the facepile.
- The sheet's rows go to the cursor (above), which also spotlights it with the flag (A, B) for 2 s. In C the
  spotlight is the halo only (no tooltips on touch).

### Privacy

- **Hidden people show no caret and no selection**, anywhere: the server drops `caret` along with presence (rtc.md
  §5, A28). Their **edits still arrive** (the text is the page's), just without a caret. Mockup: in "Seven people" a
  hidden person changes "17 Mar" ↔ "18 Mar" with no caret.
- **The user hidden** ("Show my hidden state"): others see neither them nor their caret; they still see everyone
  else's. The facepile shows the approved `visibility_off` glyph, its tooltip becomes "Others don't see you or your
  cursor"; the list's self row "You're hidden" with the subline "Others don't see you or your cursor"; the snackbar
  "Others no longer see you or your cursor"; the phone switch row's subline "Includes your cursor. You still see
  theirs." No marker at the user's own caret.
- Only people who can open the page now see carets; losing access removes the caret within a second, like presence.
- **View as** (ui-share.md §1.8): carets stay the user's own view (as presence).

### Motion (M3 Expressive tokens, `MaterialTheme.motionScheme` = `MotionScheme.expressive()`)

| What | Token | Spring (damping / stiffness) | Mockup CSS |
|---|---|---|---|
| Flag appears (scale 0.6 → 1 from the joined corner) | `fastSpatialSpec` | 0.6 / 800 | `cubic-bezier(.42,1.67,.21,.9)` 350 ms |
| Flag / dot / tooltip opacity | `defaultEffectsSpec` | 1.0 / 1600 | `cubic-bezier(.34,.8,.34,1)` 200 ms |
| Flag → dot (A, after 3 s idle): flag scales to 0.6 and fades, dot scales 0 → 1 | `defaultEffectsSpec` (fade), `fastSpatialSpec` (dot scale) | as above | as above |
| Spotlight halo fade | `defaultEffectsSpec` | 1.0 / 1600 | as above |
| Spotlight halo pulse (2 ×, 1 s each, scale 1.25 × 1.08) | `slowEffectsSpec` per half | 1.0 / 800 | `cubic-bezier(.34,.8,.34,1)` |
| Scroll to a cursor | `defaultSpatialSpec` (`animateScrollBy`) | 0.8 / 380 | browser smooth scroll |
| Caret position | none: it follows the text layout each frame | | |

**Reduced motion** (`LocalReducedMotion` / `prefers-reduced-motion`): flags and dots appear and disappear without
scale (opacity only, 0 ms), no halo pulse (a static halo for 2 s), scrolling jumps.

### Colours and contrast

The eight presence colours and the guest colour of ui-presence.md, unchanged and fixed under wallpaper colours.
Ratios (WCAG 2.x relative luminance, computed from the hex values; non-text elements need >= 3:1, the 11 sp flag text
>= 4.5:1):

**Caret / dot / avatar fill against the background** (light: `surface` `#fef7ff`, code `surfaceContainer` `#f3edf7`,
code header `surfaceContainerHigh` `#ece6f0`, inline code `surfaceContainerHighest` `#e6e0e9`; dark: `#141218`,
`#211f26`, `#2b2930`, `#36343b`):

| Colour | Light: surface / code / header / inline code | Dark: surface / code / header / inline code |
|---|---|---|
| 0 purple | 6.12 / 5.60 / 5.26 / 4.97 | 10.91 / 9.56 / 8.42 / 7.20 |
| 1 blue | 6.07 / 5.56 / 5.21 / **4.93** | 10.81 / 9.48 / 8.35 / 7.14 |
| 2 teal | 6.18 / 5.65 / 5.31 / 5.02 | 10.86 / 9.52 / 8.39 / 7.17 |
| 3 green | 6.21 / 5.68 / 5.33 / 5.04 | 10.22 / 8.96 / 7.89 / **6.75** |
| 4 yellow | 6.12 / 5.60 / 5.26 / 4.97 | 10.95 / 9.60 / 8.46 / 7.23 |
| 5 orange | 6.15 / 5.63 / 5.28 / 4.99 | 10.90 / 9.56 / 8.42 / 7.20 |
| 6 red | 6.14 / 5.62 / 5.27 / 4.98 | 10.95 / 9.60 / 8.46 / 7.23 |
| 7 pink | 6.15 / 5.62 / 5.28 / 4.99 | 10.94 / 9.59 / 8.45 / 7.22 |
| guest (`onSurfaceVariant`) | 8.88 / 8.13 / 7.63 / 7.21 | 10.91 / 9.56 / 8.42 / 7.20 |

Worst case **4.93:1** (light, blue caret on inline code) and **6.75:1** (dark, green on inline code): every caret,
dot and avatar fill clears 3:1 everywhere it can sit.

**Flag label / avatar letter on its fill:** light 6.39 (blue) to 6.53 (green), guest 8.88; dark 7.25 (green) to 7.75
(pink), guest 10.91. All clear 4.5:1.

**Text over a 24 % selection tint** (`onSurface` on the tint over `surface`; over `surfaceContainer` in code): light
>= **10.72:1** (red) and >= 9.87:1 in code; dark >= **8.23:1** and >= 7.03:1 in code. `onSurfaceVariant` text on a
tint: >= 5.87:1 light, >= 6.26:1 dark. (At 28 % the worst would be 9.94 / 7.34; at 20 % 11.52 / 9.19; 24 % is the
middle of the asked 20–30 %.) The caret against its own tint (a caret at the edge of its selection): >= 4.06:1 light,
>= 6.08:1 dark.

**The tint against the page** is deliberately faint: 1.42–1.51:1 light, 1.68–1.74:1 dark (the user's own 40 %
`primary` selection: 1.84:1 / 2.72:1, so the own selection is always the strongest). A selection is never the only
signal: the caret and its flag / dot / avatar carry the identity.

### Accessibility

- Carets, flags and dots are **decorative** for screen readers (not focusable, no semantics in the text field, which
  must keep announcing only the user's own text and caret).
- The facepile's accessible label stays "On this page: Anna Novak, Ben Hartmann, Mira Okafor"; each list row with a
  caret is a menu item / button labelled "Go to Anna Novak's cursor, typing in a paragraph".
- Identity never relies on colour alone: the flag (A, B) or the letter (C) names the person, and the list says where
  everyone is.
- A polite live-region announcement when someone starts editing the block the user is in ("Anna Novak is editing
  this paragraph"), at most once per person per block per minute (open question 7).
- Reduced motion as above. Contrast as above.

## Alternative A: flag, then dot (recommended)

- The caret with the **name flag always on** while the person types or moves; after **3 s** idle the flag shrinks
  into the **6 dp dot**; it comes back when they move or type, or on hover (desktop) / spotlight.
- Why recommended: the names are there exactly when something happens (Google Docs keeps flags only while active,
  Figma always), the dot keeps an idle caret findable without covering the line above, and it works the same on touch.

## Alternative B: flag on activity

- The bare caret when idle; the flag only while they type or move (+ 3 s) or on hover.
- Quietest; but an idle caret is a 2 dp line that is easy to miss and has no name without hovering (none at all on a
  phone).

## Alternative C: avatar dot

- The caret carries a **16 dp avatar dot** (their letter) on top, always; hover shows the full name as an M3 plain
  tooltip 4 dp above the avatar.
- Matches the facepile's circles and never covers more than 16 dp of the line above; but a letter alone is ambiguous
  (two people with "M"), guests' grey circles look alike, and on a phone there are no names at all.

## Open questions

1. **Which alternative?** Recommendation: **A** (flag, then dot after 3 s).
2. **Idle time 3 s** before A's flag shrinks (B's disappears)? Recommendation: 3 s (Docs-like; long enough to read a
   name while someone types in bursts).
3. **Clicking a face** in the facepile: open the list (approved, rows go to the cursor) or scroll straight to that
   person's cursor? Recommendation: keep the one button and the list (as approved), with the go-to rows and hover
   spotlight proposed here; revisit if the extra click annoys.
4. **Carets off screen** (above / below the visible part, or in a scrolled-away code line): add edge markers (a small
   flag at the top / bottom edge of the pane, tap to scroll)? Recommendation: not now; the list's "go to" covers it.
5. **Several anonymous link guests** all look the same (grey, "Guest"). Recommendation: number them in arrival order
   in the flag and the list ("Guest 2"), keeping the grey; named guests already differ by name.
6. **The user's own caret is `primary`**, which equals presence colour 0 (purple) in both themes. Recommendation:
   keep it; the own caret blinks and has no flag, dot or avatar, while remote carets never blink.
7. **Screen reader announcement** when someone starts editing the user's block: add it (rate-limited as above), or
   leave carets entirely silent? Recommendation: add it, polite, rate-limited.
8. **Selection tint 24 %**: within the asked 20–30 %, and every text ratio stays >= 7:1. Recommendation: 24 %.
9. **Flag name**: first name ("Anna") or the full display name (ellipsized at 120 dp)? Recommendation: first name;
   two people with the same first name are still told apart by colour and the facepile.
10. **One caret per session** (a person on two devices shows two carets with the same name). Recommendation: yes,
    both (the person's active device moves; the other idles to a dot in A).

## Built (2026-11-24, branch `rtc-r4-carets`)

Alternative A with every open question as recommended. Protocol and server: rtc.md §5 "Built (R4)", accounts.md A28.

- **App, pure part** (`app/.../presence/`): `RemoteCarets.kt`: `CharRef` (wire form `"<replica>@<clock>"` + side),
  `CaretRefs` (offset → id with a side: after the character on the left, before the next one at the start of a visual
  line; this device's characters not written yet are skipped; id → offset, a deleted character where it was),
  `RemoteCaretTracker` (local receive times, arrival order), `caretPeople` (first-name flags, anonymous guests
  numbered "Guest", "Guest 2"), `whereText` / `goToLabel` (the list's sublines and labels), `CaretAnnouncer` (once per
  person, block and minute). `RemoteCaretPlacement.kt`: the spec's numbers (`CaretMetrics`) and placement (same-spot
  carets 2 dp apart in arrival order, flags on the caret with the joined corner square, flipped below within 2 dp of the
  pane's top, towards the start within 8 dp of its end, flags and dots on one line moved to the previous one's end
  + 2 dp and then detached with four round corners; the 16 dp hover area, the 10 dp halo). `PageCarets.kt`: what the
  shell, the facepile and the editor share (`LocalPageCarets`).
- **Editor** (`app/.../editor/RemoteCaretLayer.kt`): one decorative layer over the blocks (no semantics, never the
  pointer's target) draws, per frame, tints (24 %, per line, line-box tall, 2 dp corners), halos, 2 dp bars (line-box
  tall, 1 dp corners, never blinking or sliding), dots and flags (Label Small 11/16 Medium 0.5, 6 dp padding, max
  120 dp with an ellipsis) through `EditorGeometry` (`layoutOffsetOf`, the layout's lines): active blocks on the raw
  text, inactive blocks on the formatted text, code blocks (a caret in a code line scrolled sideways out of view is not
  drawn), table cells (`TableCaretMap`: raw table offsets ↔ cell text, `\|` and `<br>` as one character; drawn on the
  cell's line layouts, or on the cell field while the user edits that cell), selections across blocks. Motion as in the
  table above (`motionScheme`); reduced motion without scale or pulse. Hover (desktop) over a caret shows its flag;
  hovering a face in the facepile spotlights it (flag + halo pulsing twice); the list's go-to scrolls the caret to the
  pane's middle (`defaultSpatialSpec`, a jump with reduced motion) and spotlights it for 2 s. The polite live region
  says "Anna Novak is editing this paragraph". The user's own caret is sent from `localCaretOf` (a cell being edited, a
  selection across blocks, or the focused active block; never the title).
- **Facepile**: face hover → `PageCarets.hoveredViewer`; rows with a caret are menu items / sheet buttons labelled
  "Go to Anna Novak's cursor, typing in a paragraph" (tag `presence-goto-<id>`); the hidden-state texts, the sheet's
  lede and the switch subline as above; the snackbar "Others no longer see you or your cursor".
- **Shell**: `AppShell` joins `SessionSync.caretsOf(page)` with `viewersOf` (people not in the presence list show no
  caret) and sends the user's caret with `SessionSync.reportCaret` (the hub sends it only while announced).
- **Tests**: `RemoteCaretModelTest` (ids across concurrent edits, sides, unwritten characters, wire form, tracker,
  guest numbering, sublines, the announcement's limit), `RemoteCaretPlacementTest` (joined corner, flips, stacking,
  overlaps, dots, density), `TableCaretMapTest`, `RemoteCaretUiTest` (the layer is silent; the list's go-to spotlights;
  places), `RemoteCaretScreenshotTest` → `app/build/editor-screenshots/rtc-carets-{light,dark,phone-light}.png` and
  `rtc-carets-{light,dark}-spotlight.png`; server and hub tests in rtc.md §5.

**Deviations and notes.**
- The wire caret has two additions: `anchorBlockId` (selections across blocks) and `typing` (the receiver can't tell
  typing from moving otherwise).
- The menu's note follows the frozen reference: "Only people who can open this page see who's here and where they
  are." Rows without a caret keep the approved sublines ("Viewing now", guests "Visitor via a link").
- Anonymous guests are numbered in the list too: "Visitor 2" (open question 5).
- Tables: a selection is tinted within one cell; a selection of whole cells (the grid's own) is not sent as a caret.
- A caret whose character hasn't arrived yet (the sender's text not received) is not drawn until it arrives.
- The scoped link view still has no presence (ui-presence.md "Not built"), so link guests don't see carets there yet.
