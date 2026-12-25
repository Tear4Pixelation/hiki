# Spelling: UI spec

> Status: mockup approved by the user 2026-12-25, `Protiki/spelling/spelling.html` (its ★ options). The engine and why:
> [spellcheck.md](spellcheck.md). Code: `app/.../spelling/`.

One `SpellChecking` per app (`LocalSpellChecking`, null where there is no engine: then nothing below exists). The open
page has one `SpellCheckSession`. The web's `engine.languages` starts empty: read it again on every `states` emission,
and show nothing of this page's UI while it is empty.

## In the page

- **Marks:** a wavy line under the text, 1.4 dp stroke, 8 dp wave, 4 dp high; `error` for spelling, `primary` for
  grammar. In the edited block, in the others, in table cells, in the page's
  title and in image captions. They appear and go without moving anything. The mistake
  whose corrections are open, or which is selected in the sidebar, also has a 14 % tint of its colour, 4 dp corners.
- Nothing in read-only pages.

## The Fixes chip

- Shown while the caret is in a marked word, but **not directly after typing it** (`caretIssue`).
- 24 dp high, 8 dp corners, `tertiaryContainer`, elevation 2, labelMedium: `spellcheck` 16 dp, "Fixes", and the shortcut
  at 80 %. **Centred to the word**, 6 dp under it, kept inside the editor's width. A mistake over two lines: its first line.
- Without a hardware keyboard the shortcut is left out. A click or tap opens the corrections. It never takes the focus.

## Corrections

- Opened by the chip, **Ctrl+.**, or a click or tap on a marked word. **Ctrl+.** (Ctrl on Apple too: ⌘. is Escape on
  iPadOS) works in any marked word, also just typed; elsewhere it goes to the next mistake on the page, wrapping, and
  opens it. **Tab** is not used for this: it indents, wherever the caret is.
- Only a menu, the app's vibrant `HikiMenu`, start-aligned with the word, where the chip was. First group: the reason
  (grammar only; bodySmall), then up to five corrections, the first bold. Second group: spelling "Add to dictionary",
  "Ignore on this page"; grammar "Ignore on this page", "Turn off this rule".
- The first correction is highlighted at once. ↑/↓ and Tab/Shift+Tab move, Enter accepts, Esc closes. The caret stays in
  the text; typing closes the menu and goes into the text.
- A correction is one edit and one undo step, the caret goes to its end.
- **Captions:** a click on a marked word, or Ctrl+. reaching it, starts editing the caption. A correction there is saved
  with the caption; one from the sidebar at once.
- The title has its own context menu, without corrections.
- Right-click and long press: the same groups above Cut, Copy, Paste in the editor's context menu.

## Sidebar

- **Top bar:** `spellcheck` with the number of mistakes on the whole page, nothing at 0; toggles the sidebar, as does
  **F7** and "Page: Spelling" in the command palette. Selected: `secondaryContainer`. Hidden while both switches are off
  and in read-only pages. On **phones** it is an item in ⋮ with the number.
- **Wide windows:** docked at the pane's end, 320 dp, `surfaceContainerLow`, 20 dp corners, 8 dp margins; it floats over
  the page (elevation 3) when the page would get too narrow. Only one of the comments panel and this is open.
- **Phones:** a bottom sheet without scrim, 46 % high, so the text stays visible above it.
- Head 56 dp: "Spelling" (titleMedium), settings (opens Settings → Spelling), close.
- **List** in page order, connected (2 dp gaps, 12 dp outer and 4 dp inner corners), 48 dp rows: the wrong text with its
  wavy line, an arrow, the first correction (medium), and ✓ which takes it.
- A click opens the row (`surfaceContainerHighest`): the reason, all corrections as chips, "Add to dictionary" or "Turn
  off rule", "Ignore". One is open at a time; the page scrolls to it. After any of these the next one opens.
- Keys in the list: ↑/↓, Enter takes the first correction, Esc closes.
- Empty: `done_all`, "No mistakes". Languages which are not downloaded (web): their names and a Download button with the
  size, under the list or instead of it.

## The question (web)

- In the app's snackbar (ui-snackbar.md), at the **first typing** in a session, never for someone who only reads: "Check
  spelling in English and German?" and the size on the second line; "Not now", "Download". On phones "Check spelling?".
- It asks for the user's languages which are not downloaded. A new language found in the text: "Check Dutch too?". That
  takes three paragraphs or 300 characters in it, or one sentence of 40 characters if it is most of the page and nothing
  is in the user's languages. Clearly foreign text is never checked in another language.
- A click on it leaves the caret in the page.
- Each language is asked about once per device, also after "Not now". Afterwards: the sidebar or Settings.
- While downloading: a ring, "Downloading English and German", the percentage, "Cancel". It goes when done. Failed:
  "Couldn't download …", "Later", "Try again".
- It waits for Undo and every other snackbar and gives way to them (ui-snackbar.md "Standing snackbar"). Ignored counts as
  "Not now" once it was on the screen.
- **Updates:** nothing is updated without being asked. "Update spelling for German?" and the size ("Update spelling?" on
  phones), "Not now", "Update"; once per version. Until the update is complete, the stored version keeps checking.
- The apps never ask: a language found in the text is added.

## Settings

- **Spelling** is its own page under Editing in the sidebar (`spellcheck`). **Editing** → Typing ends with a link row
  "Spelling", supporting text the user's languages, "No languages" or "Off". Without a checker there is neither; "Keyboard autocorrect"
  is then in Editing.
- **Checking** (this device): Spelling, Grammar; Keyboard autocorrect where the platform has it.
- **Languages** (account): one row per language with its variant as a menu field and a remove button. Web: the size when
  it is stored; "Not downloaded" with a tonal button "4.4 MB ⤓"; "Downloading, 45 %" with a ring; "The download failed"
  (error) with "Try again"; an update: "Update 4.4 MB" (on phones on its own line), "Updating, 45 %", "The update failed".
  The variant shows once the language is there. Then "Add language" (dialog with search; name, own name, on the web the size) and the switch
  "Detect new languages" ("Asks before it downloads one" on the web, "Adds a language when you write in it" in the apps).
- **Your words** (account): input chips with a remove button, then the field "Add word" (Enter adds).
- **Rules turned off** (account), only if there are any: the reason and "Turn on".
- "Account" is synced (ui-settings.md §8.2a). A language from another device that this browser doesn't have is asked about
  like any other, never downloaded by itself.
