# PDF export: more options (research + proposal)

Roadmap item "PDF Export Enhancement & More Options" (Medium). Status: **decided 2026-12-02 and built** (see "As decided" at the
end; the research below is kept as it was written; the built behaviour is in export.md "PDF options").
Mockup: `mockups/pdf-export.html`. The base feature and the approved dialog are in `export.md`.

## 1. How the PDF is made today

### One renderer on every platform

Desktop, web (wasm) and Android produce **byte-identical PDFs**.

- **Layout and writer**: the whole thing is pure Kotlin in `core/src/commonMain/kotlin/io/hiki/core/export/`:
  - `PdfExport.kt`: the layout, about 830 lines;
  - `pdf/PdfWriter.kt`: objects, streams, outlines, links;
  - `pdf/TrueTypeFont.kt`: the glyf subsetter;
  - `codec/Deflate.kt`.
  - No PDFBox, no browser print.
- **What the app does** (`app/.../export/PageExporter.kt`):
  - builds the `ExportPage`;
  - renders the math offscreen;
  - decodes the images (at most 2,400 px wide);
  - loads the fonts;
  - hands the bytes to the platform `FileSaver`. Only this last step differs per platform: `DesktopFileSaver` is a
    save dialog, `AndroidFileSaver` uses SAF, and web starts a download.
- **The dialog preview** (`ExportPreview.kt`) is **not** the PDF. It is a Compose approximation of the start of the first
  sheet, drawn from the export model, plus "1 / N" from a background export. Every new option therefore needs a second
  implementation in the preview, unless the preview starts drawing the real layout (§3.10).

### Current defaults

| Setting | Today | Where |
|---|---|---|
| Fonts | **Inter** 400/600/700 for title, headings and body (static instances, `files/pdf/inter-*.ttf`, about 250 KB each); **JetBrains Mono** 400/700 for code. Italic is a synthetic slant. This is the "Classic" theme's set, so "Inter + Inter" is right. | `ExportFonts.kt` |
| Properties | **On**: `ExportPreferences.properties ?: true` | `ExportDialogState.kt:74` |
| Paper | A4, or Letter | |
| Margins | 60 pt at the sides and top, 64 pt at the bottom | `Metrics` |
| Body | 10.5 pt, leading 1.45 | |
| Headings | 19, 15.5 and 12.5 pt SemiBold | |
| Title | 24 pt | |
| Page numbers | "n / N", centred at the bottom, only with more than one sheet | `decorateSheets()` |
| Running header | Supported by the core (`PdfDecorations.runningHeader`, continuation sheets only). The dialog **never sets it**, so it is never used. | |
| Bookmarks | Each page, with its headings under it | `outline()` |

### Pagination

Pagination is a single streaming pass. `ensure(height)` starts a new sheet when the next piece doesn't fit above the
bottom margin.

| Piece | Splits across sheets? |
|---|---|
| Paragraph, list item | **yes**, line by line; no widow or orphan control (one lonely line can end or start a sheet) |
| Code block | **yes**, line by line (the background continues) |
| Quote, callout | **yes**; the bar runs to the bottom margin and continues on the next sheet |
| Table | between rows only; a row never splits; the header row repeats |
| Image, math block | **never** (an image is capped at 600 pt tall) |
| Heading | kept with **2 body lines** (`ensure(heading + 2 × 15.2 pt)`). It is not kept with the whole next block, and nothing is pushed for short blocks. |
| Database title | kept with 40 pt of its table |
| Subpage | always starts a new sheet |

So the user's guess ("no splitting blocks probably exists already") is **partly true**: images, math and table rows
don't split. Paragraphs, lists, code and callouts do.

### Images today

- **Size**: the block's `{height=N}` (dp, read as CSS px, so N × 0.75 pt) sets the size, and the width follows the
  ratio. The size is capped to the column (475 pt on A4) and to 600 pt tall. **The user-set size is already respected**
  (tested in `ExportImagesTest`).
  - The editor's column is wider than the PDF's (about 760 dp against 633 dp). A big image therefore gets capped sooner,
    and a mid-size image takes a larger share of the column. See Q9.
- **Alignment**: images are drawn at the left edge. The editor **centres** narrower images and gives them **12 dp
  corners** (`ImageBlock.kt`, `ImageCorner`). The PDF does neither.
- **Alt text**: the editor shows it as the caption. The PDF uses it only for a missing image ("Image: alt").
- **Clipping**: `PdfPageContent` has rounded `fillRect` and `strokeRect` but no clip operator. Rounded images need
  `q … re/curves W n … Do Q`, about 15 lines.

## 2. Font themes and the PDF (the hard part)

- **The theme's fonts are variable TTFs**: one file per family (`font/google_sans_flex.ttf`, `raleway.ttf`, and so on).
  JetBrains Mono, IBM Plex Mono and Instrument Serif are static.
- **A PDF embeds fixed outlines**, so the subsetter can only take each glyph's *default instance*. That is wght 400 for
  most families: headings would come out regular, and Raleway 500 or any custom weight would be lost. This is why Inter
  has separate static files in `files/pdf/`.

| Way | How | Cost | Verdict |
|---|---|---|---|
| A. Bundle static instances | `build-fonts.py` already supports `staticInstances` (Inter). Add 400/600/700 (+ the body weight) per family. | About 10 families × 3–4 weights × 100–300 KB, so **6–9 MB of resources** (web: fetched only on the first export; desktop and Android installers grow). Custom weights (any 1–1000) snap to the nearest instance. | Simple, heavy, inexact |
| **B. Instance at export time** (recommended) | A small Kotlin instancer in `core/export/pdf/`. For the glyphs in the subset only, it applies `gvar` deltas at the wanted `wght` (via `fvar`/`avar`, shared tuples, packed points and deltas, IUP for untouched points, component offsets of composites). Advances come from the phantom points or `HVAR`. Bounding boxes are recomputed and hinting dropped. The build has already pinned every other axis, so only `wght` is left. | **No added weight**. It can even drop the three static Inter files (−750 KB) and instance `inter_variable.ttf`. Any weight is exact. About 500 lines plus tests. | **Recommended** |

- **Other font details**:
  - The theme's `sizeScale` (Instrument Serif 1.12) and per-role weights carry over to the PDF.
  - Characters missing from a theme font fall back to Inter, then to the mono font, as today.
  - **System fonts** (`FontChoice.System`, in custom themes) have no readable file on web and no file path in Compose. In
    the export they fall back to Inter for that role, and the menu says so (Q3).
- **Licence**: every catalogue font is OFL 1.1. Embedding subsets is allowed.

## 3. Feasibility and effort per option

Effort: S ≤ 1 day, M 2–3 days, L ~1 week (one agent, including tests).

| # | Option | How | Effort |
|---|---|---|---|
| 1 | Properties off by default | `?: false` in `ExportPreferences.properties`. A stored choice stays. | XS |
| 2 | Font: Default (Inter) / Editor (theme) / Custom | `PdfFonts` grows from one fixed set to roles (title/heading, body, code), each with a family and weight. Instancer (§2 B). Font item, menu and Custom submenu in the dialog. | L (instancer M, UI M) |
| 3 | Smart reflow (on by default) | See §3.3. | M |
| 4 | No page breaks | See §3.4. | S–M |
| 5 | Table of contents | See §3.5. | M |
| 6 | Header and footer (submenu) | `decorateSheets()` already runs after the layout and knows N. It grows to slots: date, text, organization, page number. The organization icon is drawn as an image, or as an initials badge (a rounded rect plus text). The date uses the user's date-format setting. | M |
| 7 | Image alt text as caption | Under the image: 8.5 pt muted, centred, wrapped to the image's width, kept on the image's sheet (it never splits from it). | S |
| 8 | Images centred, rounded | x = left + (column − w) / 2; clip path with radius 9 pt (the editor's 12 dp). | S |
| 9 | Respect the image size | Already done. Optional: scale by PDF column / editor column, so an image keeps its share of the width (Q9). | XS |
| 10 | Submenu slide in the dialog | `AnimatedContent` on the options pane with `slideInHorizontally` / `slideOutHorizontally` (full width) using the motion scheme's default spatial spec. The preview and actions stay. | S |
| 11 | Accurate preview (recommended with 3–6) | See §3.10. | M |

### 3.3 Smart reflow

The layout gains a **measure-before-draw** step. `block()` gets a dry-run mode that returns a block's height and line
count without drawing; cells already have `measureOnly`. The rules, with reflow on:

1. **Keep with next.**
   - A heading never ends a sheet. It moves to the next sheet together with the following block when that block is
     short (≤ 4 lines, or an image, math or table row).
   - Otherwise it moves together with at least 3 lines of that block.
   - Consecutive headings chain (an H2 directly under an H1 moves along).
2. **Unsplit blocks.** These move whole to the next sheet instead of splitting: paragraphs and list items of ≤ 4 lines,
   code of ≤ 12 lines, quotes and callouts of ≤ ⅓ sheet, database titles with the first rows. A block taller than a sheet
   still splits.
3. **Widows and orphans.** A block that does split leaves at least 2 lines on each side.
4. **List runs.** Not kept together as a whole, which would leave too much white. Item 1 is never alone at a sheet's
   bottom.

With reflow off, today's rules apply (headings + 2 lines). Cost: one measuring pass per block, which is negligible.

### 3.4 No page breaks

- **Shape**: one sheet as wide as the chosen paper and as tall as the content. A two-pass layout: a dry run with an
  infinite sheet measures the height, then the real layout runs.
- **Size limit**: the PDF limit is **14,400 pt per side** (Acrobat; pdf.js and Chrome accept more, but not safely). That
  is about 5 m, roughly 20 A4 sheets of text.
  - Beyond that, the content splits **at block boundaries** into several tall sheets of up to 14,400 pt.
  - `UserUnit` (PDF 1.6) would lift the limit, but viewers handle it unevenly.
- **Subpages**: they follow in the same sheet after a divider, with no new sheet.
- **Decorations**: the header goes once at the top and the footer once at the bottom. Page numbers are meaningless, so
  they are off. The ToC has links but no numbers.

### 3.5 Table of contents

- **Entries**: the outline already lists the headings per page and subpage. The ToC is laid out **first**, after the
  title and properties, and the content then flows on a **new sheet**.
- **Page numbers**:
  - Its length depends only on the number of entries, not on the page numbers, so it can be laid out before the content.
  - The numbers are drawn in the post-pass, from `writer.destinations`, the same way as the page numbers.
  - They are right-aligned with dot leaders; every entry is a link (`PdfLink`).
- **Levels**: H1–H2 by default (Q6). Subpage titles are entries at their level.
- **Without page breaks**: links only, no numbers.

### 3.10 Accurate preview

- **The problem**: today the preview is a second, approximate renderer. Reflow, the ToC with numbers, header and footer
  and fonts can't be shown honestly that way.
- **The fix**: `Layout` additionally records a **display list** (text runs with font bytes and glyphs, rects, lines,
  images) per sheet. The dialog draws sheet *k* in a Compose `Canvas`, with real page flipping ("2 / 5" with arrows).
  - This replaces most of `ExportPreview.kt`'s PDF part.
  - Fonts for the canvas come from the same bytes (`Font(bytes)` with variation settings).
- **Why it's worth it**: it costs about the same as adding every new option to the approximation, and it stays correct
  from then on.

## 4. Proposed defaults

| Option | Default |
|---|---|
| Properties | **off** |
| Font | **Default (Inter)**: unchanged output |
| Smart reflow | **on** |
| Page breaks | **on** (Paper A4 or Letter as today) |
| Table of contents | **off** |
| Header | **off** |
| Footer | **page number** (as today: "n / N", centred, only with more than one sheet) |
| Image alt text | **on** as the caption (the editor shows it too); images without alt get none |
| Images | **centred, 9 pt corners**, always (as the editor) |
| Image size | as set in the editor (already) |

Per device, like the existing choices (`DevicePreferences.export`): font choice, reflow, page breaks, ToC, the header and
footer contents, and alt text. The custom header text and Custom fonts are kept too. Only the title text isn't kept, as
today.

## 5. Dialog structure (mockup)

The options pane (left, 360 dp) keeps its groups:

- **Format**;
- **Header**: Title, Title text;
- **Content**: Properties, Subpages, Formulas as values, and for PDF **Table of contents** and **Image descriptions**;
- **Layout** (PDF only, new):
  - **Font** (`text_fields`, menu): Default (Inter), Editor (Classic: Inter), Custom…;
  - **Paper**: A4, Letter, One long page;
  - **Smart page breaks**;
  - **Header & footer** (`chevron_right`): opens the submenu.

**Submenus** replace the pane's content:

- **Motion**: the old content slides out to the left and the new one slides in from the right, full pane width. Back
  reverses it. Spatial easing is the app's `MotionScheme.defaultSpatialSpec()`. The expressive scheme's spring is damping
  0.8 and stiffness 380 (in the mockup, CSS `cubic-bezier(.38,1.21,.22,1)` at 500 ms, a slight overshoot). The mockup's
  Alternatives also offer the standard scheme (damping 0.9, stiffness 700, no overshoot). The incoming pane fades in over
  the first 150 ms (fast effects). Only the pane moves: the preview and actions
  stay put, and the dialog doesn't re-animate.
- **Header**: a 48 dp ← icon button and the submenu's title in Title Medium, in the pane's top row.
- **Custom font**: rows Headings, Body and Code. Each opens a further submenu with the family list in its own face
  (the custom-theme dialog's list), and a Weight slider for the selected family.
- **Header & footer**: see Q4 for the two layouts.
- **The Font menu**: an M3 Expressive vertical menu anchored to the row. It is vibrant (tertiary container), with the
  selected item in tertiary. Custom… opens the submenu.

## 6. Open questions (recommendation first)

1. **"Default (Inter)" vs the app's "Default" theme.**
   - The editor's *Default* theme is Google Sans Flex, and only *Classic* is Inter. So "Default (Inter)" next to "Editor
     (Default)" reads oddly.
   - **Rec**: label the item **Standard · Inter**, and show the editor item with its fonts: "Editor · Default (Google
     Sans Flex)".
   - Alternative: keep the user's "Default (Inter)" wording, with the editor item as "Editor · Google Sans Flex".
2. **How to make theme fonts embeddable.** **Rec: B, the export-time instancer** (0 KB, exact weights). A (static
   instances) adds 6–9 MB.
3. **System fonts in a custom theme.** **Rec**: fall back to Inter for that role, with a note in the menu ("Your
   system font isn't embeddable; Inter is used"). Alternative: read system font files on desktop only (inconsistent
   across platforms).
4. **Header & footer layout.**
   - **A (rec)**: fixed places with switches.
     - Header: left, the organization icon and name; right, the text (default: the page title).
     - Footer: left, the date; right, the page number.
   - **B**: Word-style slots. Header and footer each have left, centre and right slots; each slot has a menu (None,
     Organization, Text, Date, Page number).
   - A is 6 rows; B is flexible but 6 menus.
5. **Header on the first sheet.** **Rec: yes**: branding wants it, and the title is no longer the only identification.
   Today's running header skips first sheets.
6. **ToC contents.**
   - **Rec**: H1–H2 plus subpage titles, with page numbers and dot leaders, on its own sheet after the title and
     properties.
   - Alternative: all heading levels, flowing straight into the content.
7. **No page breaks: where?**
   - **Rec**: a third Paper choice, "One long page", using A4 width.
   - Alternative: a separate "Page breaks" switch that keeps A4 or Letter for the width.
   - Smart page breaks are hidden when there are no breaks.
8. **Images: option or always?**
   - **Rec**: always centred and rounded, like the editor (no switch).
   - The alt text caption is a switch, "Image descriptions", on by default.
   - Alternative: an "Images" group with Centred/Left and Rounded switches.
9. **Image size scale.**
   - **Rec**: keep today's absolute mapping (dp → CSS px → pt), which matches the HTML export.
   - Alternative: scale by the column ratio (633/760), so images keep their share of the width.
10. **Organization in the header.**
    - Is "organization" the **server's organization** (name and image, ui-app-identity.md, org images still a backend
      gap) or the **workspace** (name and icon)?
    - **Rec**: the organization when the user is a full member. Otherwise the row is hidden, and personal workspaces
      have no organization row at all.
    - Until org images exist, show the workspace icon or initials badge.
11. **Accurate preview.** **Rec: yes**: a display list recorded by `Layout`, drawn in Compose, with sheet flipping
    (§3.10). Without it, the preview can't show reflow, the ToC numbers or the header and footer honestly.
12. **Slide motion.** **Rec**: the expressive default spatial spring (slight overshoot, as the rest of the app). The
    alternative is the standard spring (no overshoot), which may read calmer for a full-pane slide. Both are in the
    mockup.
13. **HTML export.** Font, ToC, alt text and centred images also make sense for HTML.
    - **Rec**: Font and ToC for HTML too, later. Header, footer, page breaks and reflow stay PDF-only.
    - In the mockup the PDF-only rows are hidden for MD and HTML.

## 7. Suggested order

1. Properties off, alt text, centred and rounded images: XS–S, can ship alone.
2. Smart reflow, plus the accurate preview.
3. Header & footer, ToC, no page breaks.
4. Font: the instancer, then the Font menu and Custom submenu.

## As decided (the user, 2026-12-02)

1–3. As recommended: the export-time font instancer (no bundled static files per weight); system fonts fall back to
   Inter, with a note.
4. **B, full customization**: header and footer each have left / centre / right slots, each a menu (None, Date, Text…,
   Organization, Page number) — "it costs us very little".
5. Header on the first page: yes, with a switch.
6. ToC as recommended, but the **depth is configurable**: Levels H1 / H1–H2 / H1–H3 / All, default H1–H2; subpage
   titles included (linked page titles too).
7. One long page is a third Paper choice (A4 width).
8. Images always centred and rounded; the caption (alt text) is a switch, on.
9. Today's sizing stays.
10. "Organization" = **the server** (its name and icon), shown to full members only, never guests (nor local use).
11. The real-layout preview; 12. the expressive spring; 13. HTML options later.

**Font menu, revised by the user**: exactly three items — **Default** (Inter), **Editor theme** (the current theme's
name), **Custom**. Custom opens the submenu (sliding as specified) with two buttons at the top: **Choose theme** (the
font theme presets) and **Custom theme** (Headings / Body / Code and the weights, as the custom font dialog).

**Subpages and linked pages** (the user): subpages never interrupt the reading flow — the page comes first and
complete, then its subpages depth first, each on a new sheet (this was already so: `allPages` order, one page after
another). New Content option **Linked pages** (off): the pages the page links to, readable ones only, appended after
the subpages, each once, one level deep; links to them become internal; other links stay as they are. HTML and the
Markdown ZIP follow the same order (it was cheap).

**Properties** are off by default.

Built on branch `pdf-export-options`: see export.md "PDF options in detail" and "PDF options in the dialog".
