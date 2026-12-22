# Code field

The app's one editor for code in the query/formula language ([VISION.md](../../VISION.md) §4, "Computation, reuse and embedding"). Every place that takes a formula or a query as text goes through it, so its behaviour, its look and the language's syntax each change in one place.

**User decision 2026-11-15:** the code field is **one common component**, with **autocomplete** (important for quality of life), built so the **syntax can change while it is being tested** and the **look can change later**.

**User decision 2026-11-15 (syntax):** Kotlin-like method chains (VISION §4 "Syntax"): `val` / `let` / plain `x = …` name values; `if (…) a else b` and `{ … }` blocks are expressions; `it` is the element inside `where(…)`, `avg(…)` etc. and a bare name there is shorthand for `it.name`; `this` is the page the formula belongs to; `&&` = `and`, `||` = `or`, `!` = `not` with the same precedence; `null` = `empty`; `x in list`; `a ?: b`; lambdas in brackets only; `==` for comparison (`=` alone is an error with a hint).

> Status: mockup built and approved with the databases mockup (2026-11-15); not built in the app. **Reference: `Protiki/databases/code-field.js`** (component), **`code-field.css`** (look), **`hiki-lang.js`** (language definition), used by `Protiki/databases/types.html` (computed properties) and `databases.html` (Edit as text, footer Custom…, read-only formulas). This document is the hiki-side contract; where it and the files disagree, this document wins. Values marked **proposed** have not been confirmed by the user. Backend: D3 (language core) in [databases.md](databases.md); UI specs using it: [ui-databases.md](ui-databases.md), [ui-types.md](ui-types.md) "Computed properties".

## Where it is used

| Place | Mode | Context (`this`, scope) | Extras |
|---|---|---|---|
| Type editor: computed property's formula | multi-line, 4 lines, no inner label, placeholder `e.g. pages(Task).where(done).count()` | `this` = a page of the type being edited; `editing` = this property | Returns line, live preview on a chosen page, error note "Pages keep the last working formula.", Functions sheet |
| Database settings: "Edit as text" | multi-line, 4 lines, label "Query" | `this` = the page holding the block; `expect: pages`; `groupNames` (e.g. `subject`) | status line under it (applied / not applied / text-only) |
| Database footer cell: "Custom…" | single-line, label "Formula" | `rows` = the view's (or group's) rows; `this` = the host page | label field above it, live result in the preview slot |
| Inline formula in page text (`{= … }`) | single-line | `this` = the page holding the text | result as a value chip when not editing (**proposed** editing flow, ui-databases.md) |
| Read-only display (formula popover, "edit in a dialog" alternative) | `highlight()` only | as the place's | no field |
| Later: link-property target conditions | single-line | the target types | |

The editor's fenced code blocks are not this component: they are plain editor text with their own highlighting and a header (language field, copy button), see editor.md §1 "Code block header" (2026-11-20). They borrow this field's colour roles for highlighting only.

## Three separate layers

1. **The component** (`HikiCodeField`, **proposed** name): text editing, colouring, the autocomplete menu, the error display, the result-type line and an optional preview slot. **It knows nothing about the language**; everything comes from the language definition.
2. **The language definition** (`HikiLanguage`, one implementation in the core module, D3): everything syntax-specific. Keywords, operators and function names are **data tables** (not scattered through a parser), so testing a different syntax is a table edit; the parser, error messages, colouring, completion, the Functions reference and the text the app generates (Edit as text, footer examples) all read them.
3. **The look** (`HikiCodeFieldDefaults`, **proposed**): one place with every colour, the font and the metrics.

## Component API (from `code-field.js`)

`CodeField.create(host, options) → field`.

| Option | Meaning |
|---|---|
| `language` | required: the language definition |
| `context` | passed to every language call (shape below) |
| `value` | initial text |
| `multiline` | default true; false = one logical line: Enter submits, pasted newlines become spaces; it still wraps visually |
| `rows` | minimum height in lines (default 4 multi-line, 1 single-line) |
| `label` | M3 filled-field label inside the container (optional) |
| `ariaLabel`, `placeholder` | accessibility label, placeholder |
| `lineNumbers` | default false |
| `showResultType` | default true: "Returns ‹type›" under the field |
| `preview(analysis, field)` | the caller's live preview content, shown after Returns |
| `errorNote` | text after the error message (e.g. "Pages keep the last working formula.") |
| `onChange(value, analysis, field)` | after every edit (the caller decides whether to apply) |
| `onSubmit(value, analysis, field)` | Ctrl+Enter, and Enter in single-line; default: leave the field |
| `onEscape(field)` | Esc with no suggestions open (after leaving the field) |
| `onFocus`, `onBlur`, `autofocus`, `className` | |

| Field member | Meaning |
|---|---|
| `value` (get / set) | the text; setting re-analyses without `onChange` |
| `analysis` | the last `check` result plus `error` (its first error or null) |
| `focus(where = 'end' \| 'start')` | focus with the caret at the end/start |
| `setContext(context)`, `getContext()` | e.g. when the host page changes |
| `insert(text, from?, to?)` | insert / replace at the caret (or a range) through the text field's own edit history, so Ctrl+Z inside the field undoes it (used by the Functions sheet) |
| `refresh()` | re-analyse and redraw (e.g. after the preview page changed) |
| `suggest(manual)` | open the suggestions now |
| `destroy()` | remove, closing its menu |

Static: `CodeField.highlight(text, language, context, errors) → coloured lines` for read-only display (same colours, same error underline); `closeMenu()`, `isMenuOpen()`.

In Compose (**proposed**): `HikiCodeField(state: HikiCodeFieldState, language: HikiLanguage, context: LanguageContext, modifier, multiline, minLines, label, placeholder, lineNumbers, showResultType, preview: @Composable (Analysis) -> Unit, errorNote, onSubmit, onEscape, colors = HikiCodeFieldDefaults.colors(), metrics = HikiCodeFieldDefaults.metrics())`, where `HikiCodeFieldState` holds the `TextFieldState`, the current `analysis` and an `insert(text, range)`; plus `HikiCode(text, language, context)` for read-only display. Implementation: `BasicTextField` with an output transformation (or `AnnotatedString` styles from the tokens) for colouring, the error underline drawn from the `TextLayoutResult`, the menu anchored at `getCursorRect(caret)`; check IME and selection on web, as for the main editor.

## Language definition API (from `hiki-lang.js`)

| Member | Shape |
|---|---|
| `tokenize(text, context)` | `[{from, to, kind}]`; `kind` ∈ `keyword`, `string`, `number`, `comment`, `invalid`, `operator`, `punctuation` (`( ) , . { }`), `type` (a type name of the context), `function` (a name followed by `(`), `property` (a name after `.`), `variable` (a context var such as `rows`), `identifier`. Whitespace is not reported; the lexer never throws |
| `check(text, context)` | `{empty, errors:[{from, to, message}], resultType, ast}`; at most one error (the first); empty text: `{empty:true}` |
| `evaluate(ast, context, page = context.page)` | a value; reads data only through `context.data`; throws `{unsupported:true}` when it can't (mockup) |
| `complete(text, caret, context, {manual})` | `{from, to, prefix, items:[{section, label, insert, detail, icon, match?}]}` or null; `from`–`to` is the range the accepted `insert` replaces (the name under the caret); `prefix` is the typed part (shown bold); `match` is the text compared with the prefix when it differs from `label` (e.g. label `where(…)`, match `where`) |
| `typeLabel(type)` | "Number", "Text" (also selects), "Checkbox", "Date", "List of Text", "List of Assessment pages", "Subject page", "Assessment page", "Group", "Type", "Empty", "Value" |
| `format(value)` | display of a result: numbers to at most 2 decimals, Yes / No, “text” in quotes, "3 pages", lists joined, "Empty" |
| `kw(name)`, `op(name)`, `spellings(name)` | the written form of a keyword / operator (the first spelling), all spellings |
| `reference()` | the Functions reference: `[[section, [[code, description, insert?]]]]`; `insert` null = not clickable, absent = insert the code |
| `syntax`, `functions`, `methods` | the data tables (below) |

**Context** (all optional):

```
{
  types:      { Name: { icon, count, props: [{ name, type, icon, detail }] } },  // the schema; type = a language type
  thisType:   'Subject' | null,      // `this` is a page of this type (null: a page without a type; absent: no `this`)
  editing:    { typeName, name },    // the computed property being written (it can't use itself)
  vars:       { rows: { type, value, detail, icon } },   // predefined names
  groupNames: { subject: 'detail' }, // extra names .group(…) accepts
  expect:     'pages' | null,        // what the whole expression must give (queries: pages)
  data:       { pages(typeNames), children(page, typeNames | null), value(page, name, ownerType) },  // for evaluate
  page,                              // the page `this` is, for evaluate
  today:      '2026-11-15',
}
```

Language types: `{k:'num'}`, `{k:'text'}`, `{k:'select', choices, prop}` (text with known choices), `{k:'bool'}`, `{k:'date'}`, `{k:'list', of}`, `{k:'pages', types}`, `{k:'page', type}` (`this`), `{k:'item', types}` (`it`), `{k:'inst', type}`, `{k:'group'}`, `{k:'typeRef', type}`, `{k:'null'}`, `{k:'any'}`. Built-ins on every page are **methods** (decided 2026-11-15, VISION §4): `.id()` (stable id), `.title()`, `.tags()`, and `page(id).getProperty(propertyId, …)` (one id per nesting level, e.g. `getProperty("<reviewId>", "<dueId>")`). The mockup still uses the fields `title` and `tags`; this doc wins.

## Syntax tables (as implemented)

| Table | Content |
|---|---|
| Keywords (synonyms; the first is written) | `val`: `val`, `let` · `if`, `else` · `and`: `&&`, `and` · `or`: `\|\|`, `or` · `not`: `!`, `not` · `in` · `notIn`: `!in` · `null`: `null`, `empty` · `it`, `this`, `true`, `false` |
| Operators | `==` `!=` `<=` `>=` `<` `>` · `+` `-` `*` `/` · `?:` (elvis) · `=` (naming) `.` `,` `(` `)` `{` `}` |
| Strings | `"…"` on one line, no escapes |
| Comments | `//` to the end of the line |
| Lexing | symbols longest first; a symbol ending in a letter (`!in`) doesn't run into a name (`!inside` is `!` + `inside`) |

### Grammar (EBNF-ish)

```
program        = { binding } expression EOF ;
binding        = [ "val" | "let" ] NAME "=" expression ;      (* plain `x = …` too; nothing can be reassigned *)
expression     = ifExpr | orExpr ;
ifExpr         = "if" "(" expression ")" expression "else" expression ;
orExpr         = andExpr { ( "||" | "or" ) andExpr } ;
andExpr        = notExpr { ( "&&" | "and" ) notExpr } ;
notExpr        = ( "!" | "not" ) notExpr | comparison ;
comparison     = elvis [ ( "==" | "!=" | "<" | "<=" | ">" | ">=" | "in" | "!in" ) elvis ] ;   (* not chained *)
elvis          = additive { "?:" additive } ;
additive       = multiplicative { ( "+" | "-" ) multiplicative } ;
multiplicative = unary { ( "*" | "/" ) unary } ;
unary          = "-" unary | postfix ;
postfix        = primary { "." NAME [ "(" [ arguments ] ")" ] } ;   (* member, or method call *)
arguments      = expression { "," expression } ;
primary        = NUMBER | STRING | "true" | "false" | ( "null" | "empty" ) | "this" | "it"
               | NAME [ "(" [ arguments ] ")" ]                     (* name, or function call *)
               | "(" expression ")"
               | "{" { binding } expression "}" ;                    (* block: its value is its last line *)
NUMBER         = digit { digit } [ "." digit { digit } ] ;
NAME           = ( letter | "_" ) { letter | digit | "_" } ;
```

Precedence, lowest first: `if … else`, `||`/`or`, `&&`/`and`, `!`/`not`, comparisons and `in`, `?:`, `+ -`, `* /`, unary `-`, `.` member / call. `if` starts an expression only where an expression starts (a line, an argument, brackets). A lone `=` after a value is the error "Did you mean “==”? A single “=” only names a value".

### Names and scope

- **Bindings** (`val x = …`) are visible on the following lines and in nested blocks; defining a name twice, or a context var's name, is an error ("“x” is already defined"). The last line must be the value ("The last line must be the value to compute, not a “val”").
- **`it`** exists only inside a method call on a list of pages; **a bare name there is `it.name`**. A bare name that is both a property of `it` and a binding is an error naming both ("“grade” is both a property of each Assessment and a val: write it.grade or rename the val").
- **`this`** is the context's page; absent: "There is no “this” page here". A bare name outside `it` that is a property of `this`: "Unknown name “x”. Did you mean “this.x”?".
- **Ambiguous properties** (the same name on several of the queried types): `it.Book.due` (**proposed**); a bare `due` is an error "“due” is on Book and Task: write it.Book.due".
- **Types** are only arguments of `pages(…)` / `children(…)`; a bare type name elsewhere: "“Subject” is a type: use pages(Subject)".
- Unknown names, properties, functions and types get **"Did you mean …?"** for the closest name within two edits.

### Functions and methods

| Function | Meaning |
|---|---|
| `pages(Type, …)` | all pages of one or more types (pages implementing them and, per VISION §3, instances) → List of pages |
| `children(Type)` / `children()` | this page's subpages of a type (one type) / all subpages (no type: only `.title()`, `.id()` and `tags`) |
| `avg(list)`, `sum(list)`, `min(list)`, `max(list)` | over a list of numbers, e.g. `avg(pages(Subject).grade)` |
| `count(list)` | items that aren't empty; of a list of pages: how many |
| `round(x, digits)` | `digits` optional (0) |
| `today()` | today's date |
| `date("2026-12-31")` | a date literal (`YYYY-MM-DD`) |
| `asc(x)`, `desc(x)` | only inside `.sort(…)` (**proposed** form) |

| Method (on a list of pages) | Meaning |
|---|---|
| `.where(condition)` | keeps the pages where the condition is true; needs a yes/no condition |
| `.sort(key, …)` | order by keys, each `x` or `asc(x)` / `desc(x)`; empty values last (**proposed** form) |
| `.group(key)` | grouping for a database view (a property, or a name from `groupNames`); a no-op in formulas (**proposed**) |
| `.avg(x)`, `.sum(x)`, `.min(x)`, `.max(x)` | aggregate a numeric expression per page |
| `.count()` | how many pages |
| `.name` (member) | the list of each page's value, e.g. `pages(Subject).grade` |

On a list of values (`pages(Subject).grade`): `.avg()`, `.sum()`, `.min()`, `.max()`, `.count()` without arguments.

### Checking and evaluating

- Arithmetic needs numbers (`+` also joins two texts); `&&`/`||`/`!` and `where`/`if` conditions need yes/no ("For a fallback when a value is empty, use “?:”"); `==`/`!=` need compatible kinds, and a string compared with a select must be one of its choices ("“wirtten” isn’t a choice of kind (written, oral)"); `< <= > >=` compare numbers or dates; `x in list` needs a compatible list; `"x" in text` is "contains" (case-insensitive) (**proposed**); `if` branches and `a ?: b` must give the same kind.
- **Empty** is `null`, `""` or an empty list. `a ?: b` gives `b` when `a` is empty; `==` treats two empties as equal; comparisons with an empty value are false; arithmetic with an empty value is empty; division by zero is empty; aggregates skip empty and non-numeric values; `avg` / `min` / `max` of nothing is empty.
- A query (`expect: pages`) must give pages: "A query must give pages, e.g. pages(Book).where(…); this gives Number".
- Sandboxing (VISION §4, §6): expression-only, no side effects, no loops, no user functions; the core evaluator also needs a work bound (D3).

## Behaviour

- **Colouring** from the token kinds, recomputed on every edit; colour only, so text widths never change.
- **Errors:** the first error's range gets a **wavy underline** in `error` (1.5 dp, 4 dp offset; at the end of the text a small hook mark); the field switches to its error state (indicator, label and caret in `error`); the message shows under the field with `error` 16 dp, followed by the caller's `errorNote` in `onSurfaceVariant`. Messages come from the language (with "Did you mean …?").
- **Status line** under the field: "Returns" + a chip with the result type ("—" while there is none), then the caller's preview slot.
- **Autocomplete** opens while typing a name, after `.` and after `(`, and on **Ctrl+Space** anywhere; never inside a string or a comment or right after a digit. It doesn't open by itself when the only match is exactly what was typed. Matches: names starting with the typed prefix first, then names containing it; at most 40. Sections:

| Where the caret is | Sections |
|---|---|
| after `this.` | "This Subject": its properties, `tags`, `.title()`, `.id()` |
| after `it.` | "Each Assessment": properties of the element (ambiguous ones as `Book.due`) |
| after a list of pages + `.` | "Functions": the methods (`where(…)`, `avg(…)`, `count()`, …), then "Values of each Assessment": its properties |
| after a list of values + `.` | "Functions": `avg() sum() min() max() count()` |
| inside `pages(` / `children(` | "Types": every type (icon, "6 pages"); inserts the name and `)` unless one follows |
| inside a method call on pages | "Each Assessment": `it` and the properties inserted as `it.name`; in `.group(…)` also "Group by" names; in `.sort(…)` "Order" (`asc`, `desc`) first |
| elsewhere | "Values" (bindings and context vars such as `rows`), "This page" (`this.`), "Functions", and with a prefix "Keywords" (`val if else in null and or not`) |

- **Accepting** replaces `from`–`to` with `insert`; an insert ending in `(` skips its `(` when one already follows; after an insert ending in a symbol (`this.`, `where(`) suggestions open again. A computed property's own name is never suggested in its formula.
- **Single-line mode:** no line breaks (Enter submits), wraps visually, same autocomplete and errors.
- **Saving** is the caller's: the type editor applies a working formula as you type and keeps the last working one while the text has an error; the footer popover and the settings dialog apply with their own Done.
- **Undo:** inside the field, text undo is the field's own (Ctrl+Z while focused); the change it produces in the document (formula saved, footer set) is one app-level undo step.

## Keys

| Key | Effect |
|---|---|
| typing a name, `.`, `(` | suggest |
| Ctrl+Space | suggest anywhere |
| ↑ / ↓ (menu open) | move; wraps |
| Enter or Tab (menu open) | accept |
| Esc (menu open) | **closes only the menu** |
| ← → Home End (menu open) | close the menu and move |
| Ctrl/Cmd+Enter | `onSubmit` (default: leave the field) |
| Enter (single-line) | `onSubmit` |
| Esc (no menu) | leave the field, then `onEscape`. The mockup lets the key go on to the page (closing the popover or dialog around the field); **proposed:** the field consumes it, so leaving and closing are two presses (see ui-databases.md "Keyboard and Esc") |
| click in the field (menu open) | re-suggest at the new caret |

## Suggestions menu

The vibrant `HikiMenu` look (ui-sidebar.md "Menus"), anchored at the caret: its start 16 dp left of the caret, 6 dp below the line; flipped above when there is no room; kept inside the window (8 dp). It follows the caret and closes when something around the field scrolls or the window resizes. Pressing it doesn't take the focus from the field.

| Part | Value |
|---|---|
| Menu | min 240 dp, max 380 dp wide, max height min(320 dp, 60 % of the window), scrolls; groups per section, 2 dp apart, 16 / 8 dp corners, 2 / 4 dp padding; `tertiaryContainer` / `onTertiaryContainer`; drop shadow as level 2 |
| Section label | 12 / 16 sp medium, 0.5 tracking, padding 10 / 16 / 6 dp, 80 % opacity |
| Item | min **40 dp**, 16 dp sides, 12 dp gaps, 4 dp corners (12 dp at a group's ends); 20 dp icon; label in the code font 13 sp with the typed prefix **bold**; detail at the end, 12 sp, 75 % opacity, max 180 dp, ellipsized; active / hover `onTertiaryContainer` 8 % |
| Motion | scale from 0.92 + fade, fast spatial |

## Look (`HikiCodeFieldDefaults`)

The mockup's CSS tokens (`code-field.css`, first block) and their Compose mapping (**proposed** names). Colours come from the colour scheme (light, dark and dynamic colour work), never hard-coded.

| CSS token | Value in the mockup | `HikiCodeFieldDefaults` |
|---|---|---|
| `--cf-font` | Roboto Mono | `fontFamily` = the app's monospace (JetBrains Mono, ui-sidebar.md "Typography") (**proposed**) |
| `--cf-font-size` / `--cf-line-height` | 13 px / 20 px | `fontSize` 13.sp, `lineHeight` 20.sp |
| `--cf-keyword` | `primary` | `colors.keyword` |
| `--cf-string` | `tertiary` | `colors.string` |
| `--cf-number` | `secondary` | `colors.number` |
| `--cf-type` | `onTertiaryContainer` | `colors.type` |
| `--cf-function`, `--cf-property`, `--cf-variable`, `--cf-identifier`, `--cf-text` | `onSurface` | `colors.function`, `.property`, `.variable`, `.identifier`, `.text` |
| `--cf-operator`, `--cf-punctuation` | `onSurfaceVariant` | `colors.operator`, `.punctuation` |
| `--cf-comment` | `outline` | `colors.comment` |
| (brackets by depth, user request 2026-12-02) | `tertiary`, `onPrimaryContainer`, `onTertiaryContainer`, cycling; unmatched `error` | `colors.brackets`, `colors.bracket(depth)`: `( ) { }` punctuation paired by shape (`styleBrackets`, core `BracketNesting`); a closer of the wrong shape stays unmatched and closes nothing |
| `--cf-invalid`, `--cf-error` | `error` | `colors.invalid`, `.error` |
| `--cf-container` | `surfaceContainerHighest` | `colors.container` |
| `--cf-container-hover` | `onSurface` 8 % over the container | `colors.containerHover` |
| `--cf-indicator` / `--cf-focus` | `onSurfaceVariant` (1 dp) / `primary` (2 dp) | `colors.indicator`, `.focusedIndicator` |
| `--cf-caret` | `primary` (`error` while invalid) | `colors.caret` |
| `--cf-selection` | `primary` 26 % | `colors.selection` |
| `--cf-label`, `--cf-placeholder` | `onSurfaceVariant` (label `primary` focused, `error` invalid) | `colors.label`, `.placeholder` |
| `--cf-radius` | 4 dp top corners | `shape` |
| `--cf-gutter`, `--cf-line-number` | `onSurface` 4 %, `outline` | `colors.gutter`, `.lineNumber` |
| `--cf-status` | `onSurfaceVariant` | `colors.status` |
| `--cf-chip`, `--cf-on-chip` | `surfaceContainerHighest`, `onSurface` | `colors.resultChip`, `.onResultChip` |
| `--cf-menu-container`, `--cf-menu-on`, `--cf-menu-active` | `tertiaryContainer`, `onTertiaryContainer`, 8 % | from `HikiMenuDefaults.colors(Vibrant)` |

Metrics (`metrics`):

| Part | Value |
|---|---|
| Padding | multi-line 12 dp top / bottom, 12 dp start, 16 dp end; single-line 8 dp top / bottom |
| With a label | the label at 16 dp start, 6 dp top, 12 / 16 sp, 0.4 tracking (Inter); the text below it: 24 dp + 2 dp top, 16 dp start; single-line 6 dp bottom |
| Line numbers | 44 dp start padding; numbers 12 sp `outline` end-aligned in a 22 dp column; a 34 dp gutter in `onSurface` 4 % (off by default) |
| Min height | `rows` × line height + padding |
| Error line | 12 / 16 sp, padding 0 16 0 12 dp, 6 dp after the 16 dp icon |
| Status line | 14 / 20 sp (13 sp single-line), 6 dp above (2 dp single-line), gaps 6 / 16 dp; result chip 24 dp, 8 dp padding, 6 dp corners, 12 sp medium 0.5 tracking, 4 dp after "Returns" |
| Spacing | 4 dp between field, error line and status line |
| Read-only (`highlight`) | same font, size and colours; wraps; tab size 2; no ligatures |

## Multi-line editing (built 2026-11-18)

Auto-indent while typing in a multi-line field, 4 spaces per level (`io.hiki.core.lang.AutoIndent`, applied in the
field's input transformation, so it is part of the same edit and one Ctrl+Z):

- **Enter** keeps the line's indent; one level more after an unclosed `(`, `{` or `[` on that line. Between a bracket
  and its closer (`where(|)`) the closer moves to its own line at the opener's indent. Spaces after the caret move
  into the new indent.
- **`.` first on a line** (`pages(Book)⏎.where(…)`) indents the chained call one level under the line above, or to
  the same indent when that line is already a chained call.
- **`)`, `}` or `]` first on a line** goes back to its opener's line's indent.
- **Backspace with only indent to its left** removes the indent and the line break before it, joining the line onto
  the one above (`pages(Book)⏎    |.where(…)` → `pages(Book)|.where(…)`); on the first line only the indent goes.
- Brackets inside text, quoted names and `//` comments don't count. No full "Format" command yet.

## Open

- Syntax decided 2026-11-15 (Kotlin-like, VISION §4 "Syntax"); details marked **proposed** above (sort wrappers, `it.Type.name`, text `in`, `.group(…)`) still need the user's confirmation. The layer split lets them change while the UI is tested.
- Editor implementation in Compose: `BasicTextField` with an output transformation for colouring is the first candidate; check IME and selection behaviour on web, as for the main editor.
- Bracket matching (highlighting the pair) is not built; a full "Format" command is not built.
