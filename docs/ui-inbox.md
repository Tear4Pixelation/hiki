# Inbox (notifications) — UI spec

> Status: **approved by the user 2026-11-27** ("looks very good, all of it") via `mockups/inbox.html`; reference copy
> frozen at `Protiki/inbox/inbox.html`. The remaining Alternatives are on their recommendations: search field always
> shown, sidebar count = all unread, list by page then thread, no Reminders in v1, phone entry = drawer row. Last change:
> the search field has no focus outline. The mockup is the visual reference; this document is the contract. Data, events
> and sync: [notifications-api.md](notifications-api.md). Open: the welcome page called "Inbox" (see the end).

## Entry point

- **Sidebar row "Inbox"** (`inbox` icon, `FILL` 1 while open) directly under the rail's top row, above Pinned. Same
  shape and metrics as the Trash row (ui-sidebar.md): full pill, 40 dp (48 dp touch), 12 dp start padding, 20 dp icon,
  labelLarge. Selected (`secondaryContainer`) while the inbox is open.
- **Count:** unread items over **all workspaces** (independent of the panel's scope and filters), as trailing text like
  an M3 navigation drawer badge label: labelLarge, `primary`; "99+" above 99; nothing at 0. Semantics: button,
  "Inbox, N unread".
- **Collapsed rail / medium:** a rail item "Inbox" with an M3 large badge (error / onError, labelSmall) on the 56 × 32 dp
  indicator.
- **Phone:** the row is in the modal drawer; the top app bar's menu button carries an M3 **small** badge (6 dp) while
  anything is unread; its label adds ", N unread in Inbox".

## Panel (default) and Expand

- The row opens a **panel beside the sidebar**: a second pane, 420 dp wide, 8 dp top and bottom margin, 28 dp corners, the
  content pane's tone (`ContentPaneTheme`). On expanded windows it **pushes** the content pane (its start margin grows by
  428 dp, default spatial spring) so a page opened from the inbox stays fully visible. Medium (< 840 dp): it floats over
  the content (elevation 3, `surfaceContainerLow`). It stays open while the user opens items; the row or ✕ closes it.
- **Header:** "Inbox" (titleLarge, 22/28) · Mark all as read (`done_all`, disabled when nothing visible is unread) ·
  ⋯ menu · **Expand** (`open_in_full`, tooltip "Expand to full width") · Close (`close`).
- **Expand** turns the inbox into the full content area, for **this time only**: the content pane shows the inbox as a page
  (title "Inbox" 32/40 SemiBold, the same search, filters and list, max width 760 dp), the sidebar row stays selected. The
  Expand button becomes **Collapse** (`close_fullscreen`, tooltip "Collapse to the panel (Esc)"). Nothing is persisted:
  the next open is the panel again.
- **Leaving expanded:** Collapse or Esc → the panel; opening an item → collapses to the panel and opens the page beside
  it (so the list and the target are both visible); the sidebar row or opening any page from the sidebar → closes.
- **Esc, one layer per press:** suggestion menu → search text and chips → expanded → panel → closed. Focus returns to the
  sidebar row on close.
- **Phone:** the inbox is a full-screen destination (top app bar: back, "Inbox", Mark all as read, ⋯); no Expand.

## Search

- A field under the header, always shown (alternative "behind a search button" not chosen): M3 search-bar look scaled to
  the panel, 48 dp, full corners, `surfaceContainerHigh`, leading `search`, bodyLarge text, placeholder
  "Search · @person · in:page"; trailing clear (`close`) while anything is entered. **Always solid** (user decision
  2026-11-27): the same filled container focused or not, no outline, ring or indicator; the `primary` caret shows focus.
  Ctrl/Cmd+F inside the inbox focuses it; ↓ from the field moves to the first row.
- **Words** match the excerpt, the commented text, the page title, the actor's name and the workspace name; all words
  must match, in any order; case and accents ignored. Results update as you type (no submit).
- **`@`** opens a suggestion menu of people (the vertical menu, avatar 24 dp, name; people with items in your inbox
  first, then other members; agents with "Anna Novak’s agent" as trailing text). Enter/Tab/click turns the choice into an
  **input chip** "@Anna Novak" (avatar, ✕) and filters to items from that actor. Several @ chips = any of them.
- **`in:`** does the same for pages (page icon, title, workspace as trailing text when not the current one): chip
  "in: Budget 2027". Kept because it is the one thing words can't express precisely (a title word also matches excerpts).
  Clicking a group heading opens the page instead; no "filter by this page" item.
- Backspace in an empty field removes the last chip. Chips and words combine with each other and with the filters
  (`@Anna budget` + Unread).
- **Archived:** a search in the inbox also searches archived items; their matches follow the results under a label
  "Archived · N" (labelMedium, `onSurfaceVariant`), as ordinary rows with "Move to inbox". In the Archive view the field
  searches only the archive ("Search the archive").
- **No results:** `search_off` disc, "No notifications match", "Archived notifications were searched too.", text button
  "Clear search".

## Filters

**M3 filter chips** (32 dp, 8 dp corners; selected: `secondaryContainer` with a leading `check`), in one row under the
search field. Chips, not a connected button group: in M3 Expressive a button group is a single-select control, filter
chips are the multi-select one, and Unread and Mentions combine.

- **Scope chip** with a trailing `arrow_drop_down`: "All workspaces" (default, unselected look) or the current workspace's
  name (selected look). It opens the vertical menu with two radio items: All workspaces · This workspace · <name>.
  The choice is remembered per device for the session; the sidebar count ignores it.
- **Unread** toggle, with the number of unread items in scope as trailing text.
- **Mentions** toggle: MentionInComment and MentionInPage (and Reminder, if ever).
- Neither toggle = everything; both = unread mentions. There is no "All" chip.
- **Archived** is a view, not a filter: ⋯ → "Archived"; its bar shows ← and "Archived"; the Unread chip is hidden there.
- Empty states per case: nothing at all ("You’re all caught up"), Unread ("No unread notifications" + Show all), Mentions
  ("No mentions"), both ("No unread mentions" + Clear filters), archive ("Nothing archived", kept 90 days).

## List

- Grouped by page, most recent first; group heading = page icon + title (titleSmall) + the workspace name (labelMedium)
  when it isn't the current workspace; the heading opens the page. Items without a page group under "Account" or
  "Invitations".
- Inside a page, items of one thread are **one row** (latest two comments, "N earlier"). Rows of a group are an
  M3 Expressive segmented list: 2 dp gaps, 16 dp outer and 4 dp inner corners, `surfaceContainer`; unread rows tinted
  8 % `primary`.
- Row: avatar 32 dp (two overlapping for several actors; an agent's is rounded-square with `smart_toy`); **unread**
  rows draw the leading avatar or icon in `primary` with its initials or icon in `onPrimary` (no unread dot; UI
  nitpicks 2026-12-01). A row with nothing under its first line (no quote, excerpt, "N earlier" or invitation note)
  centres the text and the avatar vertically in the row; taller rows align them at the top; first line bodyMedium "**Name** mentioned you in a
  comment" + relative time (labelSmall, `primary`/`error` while unread); the commented text for text-level comments
  (bodySmall, 3 dp `tertiary` bar, one line); the excerpt (bodyMedium, up to 3 lines, `@Jan` as the mention chip). No
  italic anywhere.
- The **whole row** is the target: click/Enter marks it and its thread read and opens
  `hiki:page/<pageId>?thread=…&comment=…` (or `?block=…&mention=…`); the page scrolls the target to the centre and
  highlights it for 2 s (comments.md). New sign-in opens Settings › Sessions; an invitation opens a "Join <workspace>?"
  dialog (Not now / **Join**, FilledTonalButton).
- Hover/focus shows a small toolbar at the row's top end: Archive (`archive`) and ⋯. Right-click and long-press open
  the same menu: Mark as read/unread (U) · Archive (E) | Mute this thread · Unfollow “<page>”.
- Mark all as read and Archive show the snackbar (ui-snackbar.md) with Undo. Mark all as read sends the ids currently
  shown, so it respects the filters and the search.
- Keys in the list: ↑/↓ move, Enter/Space open, E archive (focus moves to the next row), U toggle read, Esc as above.

## Phone

Full-screen inbox from the drawer row (or the bell alternative, not chosen): the same search field (16 dp side margins),
the chip row (wraps), the grouped list with 8 dp side margins; long-press for the row menu; opening an item closes the
inbox and shows the page scrolled and highlighted.

## Not decided here

- The welcome tree's page called "Inbox" (ui-sidebar.md "Welcome pages") clashes with the row's name: rename it or keep
  both. **Open, for the user.**
- Reminders (@remind), email/push digests: not in v1 (notifications-api.md §9).
