# Math (LaTeX) in the editor

How `$inline$` math and `$$` math blocks look and behave. Syntax and parsing: [editor.md](editor.md) §15 (core, built).

**User decision 2026-11-18:** approved with the recommended alternatives: source + floating preview while the caret is
inside `$…$`; display blocks without a container; a live preview below the source while a math block is edited;
inline math at 1.1 em. **Reference: `Protiki/math/math.html`** (the mockup with those defaults; the other alternatives
are still switchable there). Where this document and the file disagree, this document wins. Values marked
**proposed** were not shown in the mockup.

Renderer: `io.github.huarangmeng:latex-renderer` with `latex-fonts-katex` (pure Compose, KaTeX fonts and metrics).
Measured on the production web build: +164 KB gzip code, +307 KB gzip fonts, fetched on the first formula only.

## Inline math `$…$`

| State | Shown |
|---|---|
| Inactive block | The rendered formula, atomic (one unit for selection and hit testing). |
| Active block, caret outside the span | The rendered formula, atomic, like inline-formula chips (`InlineFormulaChips.kt`). Hover: `onSurface` 8 % state layer, 4 dp corners. |
| Active block, caret inside the span (between or on the `$` markers) | The raw `$…$`: markers in the marker style, the LaTeX in JetBrains Mono at the code size (`bodyMedium`, 14 sp). Plus the **preview bubble**. |
| Invalid LaTeX (caret outside) | The raw `$…$` in JetBrains Mono 14 sp, `error` colour, error-coloured underline (the mockup's wavy line; a straight 1 dp line is acceptable if wavy costs much, **proposed**). Desktop hover: tooltip with the parser's message (**proposed**). |

- **Size:** KaTeX at **1.1 ×** the block's font size (body 16 sp → 17.6 sp; headings scale with their style).
- **Colour:** the span's text colour from the Hiki theme (`onSurface`, muted/struck for a ticked checkbox item like
  the rest of its text). Never `LatexTheme.auto()`, which follows the OS instead of the app theme.
- **Line height:** a line with ordinary inline math (`$v_0$`, `$x^2$`, `$\alpha$`) is as tall as a line of plain text:
  a formula may reach up to 0.2 × the text size into the line spacing. Only a taller formula (a fraction, a big
  operator) makes its own line taller; other lines keep 24 sp.
- **Entering the span:** click on a rendered formula → the block becomes active, caret at the end of the LaTeX.
  Arrow keys step into the span from either side (Left from after it → before the closing `$`; Right from before
  it → after the opening `$`). Shift-selection across a rendered formula selects it whole.
- **Preview bubble:** 8 dp above the source, centred on it horizontally (kept inside the page column), not
  interactive. `surfaceContainerHigh`, 8 dp corners, padding 8 dp vertical / 12 dp horizontal, elevation level 2.
  Content: the rendered formula, updated live while typing; for invalid LaTeX the message in 12 sp `error`. Hidden
  when the LaTeX is empty.
- Copy copies the raw text (`$…$` included), also Ctrl/⌘+C and X inside the active block (the field's own copy took the
  one-space placeholders). Screen readers get the renderer's MathSpeak description (**proposed**).

## Math blocks `$$`

| State | Shown |
|---|---|
| Inactive | The rendered display formula, centred in the column, **no container**. 8 dp vertical padding inside the block's 6 dp row padding. Wider than the column: scrolls horizontally. Hover: `onSurface` 4 % background, 8 dp corners. Click → active, caret at the end of the LaTeX. |
| Active | A **source box** like the code block (`surfaceContainerHighest`, 8 dp corners, padding 12 dp top / bottom, 12 dp start, 16 dp end, JetBrains Mono 14 / 20 sp) holding only the LaTeX: the `$$` fences are hidden (as a code block's). Below it the **live preview**: the rendered formula centred, 12 dp above, 4 dp below. |
| Invalid, inactive | The source with its fences in JetBrains Mono 14 / 20 sp, `error` colour, no container, aligned to the text start edge; under it the error line. |
| Invalid, active | The source box as above; the error line under it instead of the preview. |

- **Error line** (as the code field's): 16 dp `error` icon, 6 dp gap, 12 / 16 sp `error` text, one line with an
  ellipsis; start padding 12 dp under the source box, 0 under an inactive block.
- A single-line `$$x$$` block looks the same as the fenced form.
- Editing the LaTeX never alters the stored fences (`$$⏎…⏎$$` stays, a one-line `$$x$$` stays one line). The caret
  stays between them; Backspace at the start of an empty block turns it into an empty paragraph, as before.
- `$$` is a fence, never LaTeX: one typed or pasted into the body is dropped (pasting `$$⏎x⏎$$` or `$$x$$` inserts just
  `x`; a `$$` alone on its line goes with the line). A one-line block whose LaTeX gets a line break (paste) or becomes
  empty takes the fenced form, since `$$a⏎b$$` and `$$$$` would not be math blocks.
- Display formulas use the same 1.1 × scale against the body size.
- **Between lines** (2026-12-23): the renderer's fixed 0.2 em is too tight, most of all for fractions in `aligned`.
  `MathLineSpacing` gives it empty rows between lines: 0.4 em between plain lines, 0.8 em beside a line with something tall
  (a fraction, integral, sum, matrix). On screen and in PDF export; matrices and `cases` are unchanged.

## Highlighting

User request 2026-12-02 ("LaTeX syntax highlight", "and bracket colors"). LaTeX source is highlighted wherever it shows
as source: an active math block's source box, inline `$…$` while the caret is inside it (its `$` markers keep the
marker style), and ```` ```latex ```` / `tex` / `katex` / `math` code blocks. Invalid inline math with the caret outside
stays all `error`; inactive blocks show the rendered formula. Only colour spans: caret, selection, IME, undo and remote
carets are untouched; nothing animates.

Tokenizer: core `LatexHighlighting` (one linear pass, no library, never throws; source over 50,000 characters stays
plain), tokens cached by source (`LatexTokenCache`). Colours are the code field's roles (`HikiCodeFieldColors.ofLatex`),
so both read as one family:

| LaTeX | Role (code field kind) |
|---|---|
| Commands `\frac`, `\alpha`, control symbols `\\`, `\,`, `\%` | `primary` (keyword) |
| `\text{…}`, `\mathrm{…}`, `\operatorname{…}` … argument | `tertiary` (string) |
| Environment name in `\begin{…}` / `\end{…}` | `onTertiaryContainer` (type) |
| Numbers `2`, `3.14` | `secondary` (number) |
| `% comment` | `outline` (comment) |
| `^ _ & $ $$` | `onSurfaceVariant` (operator) |
| Brackets `{ } ( ) [ ] \{ \}`, `\left( … \right)` (with its delimiter) | by depth, cycling `tertiary`, `onPrimaryContainer`, `onTertiaryContainer`; unmatched `error` |

Bracket pairing (core `BracketNesting`): `{ }` must match; `\left…\right` pair with each other whatever their
delimiters; `( [ ) ]` pair with each other (half-open `[0, 1)` is fine). A `}` closes over a stray `(` or `\left`
inside its group (they turn `error`), a `)` or `\right` never closes over an open `{`. The code field colours its
`( ) { }` by depth the same way. No matching-pair highlight at the caret (the code field has none either).

Known limit: the baseline scheme has three accent hues, so depth 0 (`tertiary`) and depth 2 (`onTertiaryContainer`)
are related, depth 1 (`onPrimaryContainer`) is near the command colour in light and near the text colour in dark;
`\text{…}` arguments share depth 0's `tertiary`. Review screenshots: `LatexHighlightScreenshotTest`
(`build/latex-highlight-screenshots/`).

## Inserting

- Slash menu, *Basic blocks*, after Code block: **Math block**, icon `function`, trailing text `$$`. Creates the
  fenced form with the caret on the empty line (**proposed**). "Turn into" uses the same label and icon.
- Typing `$$` then Enter in an empty block opens the fences (core, built).
- While the block is only `$$`, a `keyboard_return` icon (18 dp, `onSurface` 60 %) at the source box's end says Enter
  starts it. Typing a character instead (not a blank, not a third `$`) starts it too: `$$x` becomes `$$⏎x⏎$$`, the
  fences hidden at once (user request 2026-12-12).

## Fonts and loading

- The KaTeX fonts load on the first formula, not at startup (they are not in `WhenFontsLoaded`). Until they arrive
  (web only, one-time) formulas render with system fonts and re-lay out once (**proposed**: accepted, no placeholder).
- Offline web: the fonts are Compose resources under `composeResources/com.hrm.latex.fonts.katex.resources/font/`;
  any service-worker precache of `composeResources/**` covers them.

## Status

Built 2026-11-18 (`MathRendering.kt`, `InlineMath.kt`, `PageEditor.kt`): math blocks (inactive, active with live
preview, invalid states), the slash entry and "Turn into", inline math rendered in inactive and active blocks with the
source and preview bubble while the caret is inside, arrow keys and clicks stepping into the source, Shift-selection
taking a rendered formula whole. Tests: `MathUiTest`, review screenshots `MathScreenshotTest`
(`build/editor-screenshots/math-*.png`).

How inline math fits in a text field: the raw `$…$` is replaced in the shown text by one no-break space (the inline
formula chips' `OffsetMap`), whose letter spacing makes it as wide as the formula's ink box and whose font size and
baseline shift make its line as tall and deep as the formula where it reaches beyond plain text (unshifted when it
fits, InlineMathLineHeightTest); the formula is drawn under the text at that place.

Trailing space while typing (2026-12-21, roadmap "Math Trailing Space Handling while Typing"): as for `*italic*`
(editor.md §1, "The breaking space shown"), a space typed at the caret next to a `$` (`$x |$`, `$ |x$`) keeps the span
math while the caret is there: source styling and the preview bubble stay, and the space shows the `tertiary` dot.
When the caret leaves, `$x $` is plain text (Pandoc). Tests: `InlineParserTest`, `InlineMathTest`.

Table cells (2026-12-13, ui-tables.md "Markdown in cells"): inline math renders in cells as in text blocks, inactive
and while the cell is edited (rendered unless the caret is in it, then the source and the preview bubble, the same card
in a popup); exported from cells like from text blocks.

Not built yet (all **proposed** items): the desktop hover tooltip with the parser's message on invalid inline math (the
message shows in the preview bubble and the block error line); the MathSpeak description for screen readers.

## Known issues

- The line of a tall inline formula is at least as tall as the formula, sometimes a little taller (one font size
  fits ascent and depth together); the extra room goes above the text.
- Bold around inline math (`**see $x$**`) widens the placeholder by the bold space's extra width (a pixel or so).
- A ticked checkbox item's strike-through line runs through its rendered formulas.
- An empty math block (`$$` / `$$`) shows nothing when inactive, only its padding; a click on an inactive invalid math
  block puts the caret at the end of its LaTeX, not where clicked.
- The rendered inline formulas follow the text's layout one frame later (placed from the last layout).

- The renderer sets some superscripts tight against their base (`b^2`); check against KaTeX and report upstream or
  patch if it shows in practice.
- Built against Compose 1.12.2; verified rendering on our 1.13.0-beta02 on web only (desktop and Android pending).
