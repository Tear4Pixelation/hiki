# Presence: who else is on the open page: UI spec

> Status: **approved by the user 2026-11-18** ("Presence looks good, just the left and right padding need to be the
> same. You can directly put this in the app."): **alternative A**, with the padding fix below; every open question
> decided as recommended (see "Decisions (2026-11-18)"). **Built** (M8.9 UI): `app/.../presence/` (`facepileModel`,
> `PresenceFacepile`), in `AppShell`'s top bar before Share; see "Built" at the end. **Approved reference (frozen):
> `Protiki/presence/presence.html`**, alternative A (the other alternatives stay in it for the record). The working
> copy was **`mockups/presence.html`**, served on 18733
> (`http://192.168.0.51:18733/presence.html`, NetBird `http://100.79.14.26:18733/presence.html`). Pick an
> **Alternative** (A, B, C, or **Compare all** for the three side by side on desktop and phone), **Who is here**
> (one person, three, seven for the overflow, link guests, a long name, only you, someone joining every 2 s), the
> **Device** (Desktop, Phone, Both) and the theme. "I hide myself" is the setting turned off. Hover an avatar for the
> name; click the avatars (phone: tap) for the list. Where the mockup and this document disagree, this document wins.
>
> **Builds on:**
> - [accounts.md](accounts.md) A28 (presence; privacy proposal (53), accepted), A25 (link guests, "Visitor",
>   the typed name G-SH4), the disclosure row "Presence: only on pages the viewer can see".
> - [ui-share.md](ui-share.md): the scoped link view's top bar already reserves presence ("28 dp circles, guests with
>   the `surfaceContainerHighest` circle"), `PersonAvatar` (a circle with the first letter), the vibrant menu.
> - [ui-app-identity.md](ui-app-identity.md): people are circles, places rounded squares; the app shell with the
>   raised 28 dp content pane; [ui-settings.md](ui-settings.md) for the setting row.

## What the UI gets

`SessionSync.viewersOf(pageId): Flow<List<PresenceViewer>>`, for the page open in the editor:
`PresenceViewer(id, displayName, colorIndex, guest)`.

- **Never the user themselves**, on any device (the server leaves the user's own devices out), and nobody who hid
  themselves. An empty list shows nothing at all.
- **Order:** who came first comes first (the server sorts by arrival); a person appears once even on several devices.
- **`colorIndex`** (0–7) is the same for one person on every device: the eight presence colours below.
- **`guest`**: an anonymous link holder. `displayName` is "Visitor", or "Lukas (visitor)" when they typed a name.
- The list updates at most once a second, and someone who closes the page or loses access disappears within a
  second (a closed laptop: within 60 s).

## Common rules (every alternative)

- **Avatars** are `PersonAvatar` circles with **one letter**, the first of the display name (a named guest: of the
  name they typed, "L"). Two letters, as elsewhere at 40 dp, crowd circles of 24–28 dp that overlap. Each has a 2 dp
  ring in the surface colour so overlapping circles stay apart. An anonymous guest is the grey `onSurfaceVariant`
  circle with the `person` glyph in `surface`; a named guest the same circle with their letter (not a presence colour:
  guests are told apart from members at a glance).
- **The presence colours** (`colorIndex` → fill / letter, tone 40 / 100 in light, 80 / 20 in dark):
  0 purple `#6750a4`, 1 blue `#0b57d0`, 2 teal `#006a60`, 3 green `#146c2e`, 4 yellow `#735c00`, 5 orange `#8b5000`,
  6 red `#ba1a1a`, 7 pink `#7d5260`, all with a white letter; dark: `#d0bcff`/`#381e72`, `#a8c7fa`/`#062e6f`,
  `#80d5c8`/`#003731`, `#6dd58c`/`#0a3818`, `#e9c349`/`#3c2f00`, `#ffb68b`/`#4f2500`, `#ffb4ab`/`#690005`,
  `#efb8c8`/`#492532`. (With wallpaper colours on Android they stay fixed: they identify people, not the theme.)
  Every avatar fill keeps **>= 3:1** against every surface it sits on (top bar `surface`, the vibrant menu's
  `tertiaryContainer`, the sheet's `surfaceContainerLow` / `surfaceContainer`), light and dark: about 4.9:1 at worst.
  The letter is >= 6:1 on its fill.
- **Hover** (desktop): an M3 plain tooltip below the avatar with the display name ("Anna Novak", "Visitor",
  "Lukas (visitor)"); on "+N", the names it stands for.
- **Click / tap** opens **the list**:
  - desktop: the vibrant (tertiary) menu, anchored under the control, end-aligned. First group: the label
    "On this page · 3", then one row per person: 24 dp avatar, name, and "Viewing now" or "Visitor via a link". Rows
    are not actions (nothing to do with a person yet). Second group: one row about the user,
    **"They can see you're here"** (`visibility`, subline "Show others when I'm on a page") or **"You're hidden"**
    (`visibility_off`, "Others don't see you on pages"); choosing it flips the setting, with the snackbar "Others no
    longer see you on pages" / "Others can see you on pages again". Under it the note "Only people who can open this
    page see who's here."
  - phone, since 2026-12-23: the same groups in the top bar's ⋮ (ui-formatting-bar.md "The phone's top bar"); before that:
    a modal bottom sheet "On this page" with the same note as its lede, 56 dp rows with 40 dp avatars, and
    the setting as a switch row at the bottom ("Show others when I'm on a page", "You still see them either way").
- **Joining** scales the new avatar in (250 ms, emphasized); leaving just removes it. Reduced motion: no animation.
- **Accessibility:** the control is one button labelled "On this page: Anna Novak, Ben Hartmann, Mira Okafor"; the
  list is a menu (desktop) or dialog (phone). Avatars are not separately focusable.
- **Link guests** see the same control in the scoped view's top bar (ui-share.md §4), listing the members on the
  page; the setting row is absent for them (they have no Settings; open question 5).
- **View as** (ui-share.md §1.8): presence stays the user's own (it isn't part of what the other person would see).

## Alternative A: facepile in the top bar (recommended)

- In the content pane's top bar, **before Share** (phone: before the Share icon), the avatars at **28 dp** overlapping
  by 6 dp, in a 40 dp tall button (**8 dp start and end padding**, 20 dp corners, state layer on hover), 8 dp before
  Share. *Padding fix (the user's review, 2026-11-18):* the draft had 12 dp at the start and 6 dp at the end
  (measured in the mockup: first circle 12 px from the button's start, last circle or glyph 6 px from its end); both
  are 8 dp now, so the button is 2 dp narrower (three people: 88 dp, was 90).
- Desktop shows **up to 3**, then a "+N" circle (`surfaceContainerHighest`, `onSurfaceVariant`, 12 sp medium); four
  people show all four (a "+1" would take the same room). Phone: up to 2, then "+N" (three show all three).
- With the setting off, a 20 dp `visibility_off` glyph follows the avatars (tooltip "Others don't see you here"), so
  the one-sidedness is visible where it matters.
- Why recommended: it is where ui-share.md already put presence for link guests, it is where people look for "who's
  here" (Google Docs, Notion, Figma), it uses the colours, and it costs at most ~110 dp of the top bar.

## Alternative B: a count chip

- An outlined chip (32 dp, 8 dp corners, `outlineVariant`) before Share: the first two avatars at 24 dp and the count
  ("3"). Hover: the names; click: the same list.
- Quieter and one size for any number, but the colours almost vanish and the count needs reading.

## Alternative C: under the page title

- Under the 32/40 SemiBold title, a 32 dp line: up to three 24 dp avatars and "**Anna**, **Ben** and **Mira** are
  here" (14/20, `onSurfaceVariant`, names in `onSurface` medium; four or more: "Anna, Ben and 2 others are here";
  guests "a guest" or the typed name). Click opens the list, start-aligned.
- Reads like a sentence and leaves the top bar alone, but scrolls away with the page, shifts the page's content down
  when someone arrives, and takes a line on every shared page.

## Open questions

1. **Which alternative?** Recommendation: **A**.
2. **One letter or two?** Recommendation: one letter in presence (24–28 dp, overlapping); 40 dp avatars elsewhere
   keep two.
3. **The +N threshold**: 3 on desktop, 2 on phone, as recommended? Or fit as many as the bar has room for?
4. **The setting's place**: built as Settings → Editing → "Shared pages" → **Show others when I'm on a page** (per
   account, on by default, stored like the other editing settings until `/me/preferences` exists, so it doesn't
   follow the user to another device yet). Recommendation: keep it there, plus the shortcut in the list (above);
   move it to the account's server-side preferences when those exist so it applies on every device.
5. **Link guests hiding themselves**: they have no Settings. Recommendation: none for now (the name prompt already
   says others see their name); add the list's self row for them later if asked.
6. **Desktop and Android window visibility**: the web app withdraws presence while its tab is hidden; the desktop and
   Android apps count as visible until they report it (a minimized desktop window, an app in the background).
   Recommendation: report it with the next app-shell change (Android `onStop`/`onStart`, desktop window minimized).
7. **Several devices of one other person** are shown once; RTC (A29) will add their cursors per session later.
   Recommendation: keep one avatar per person.
8. **Sidebar dots** (who is on which page, A28 "later"): out of scope for M8; the server would need presence for
   pages that aren't open, which proposal (53) doesn't cover yet.

## Decisions (2026-11-18)

The user approved the design ("You can directly put this in the app") and took every recommendation:

1. **Alternative A**, the facepile before Share; B and C are dropped.
2. **One letter** in presence avatars (24–28 dp); 40 dp avatars elsewhere keep two.
3. **+N thresholds 3 / 2**: up to 3 avatars on desktop, 2 on a phone, then "+N" (four show all four, three on a
   phone all three).
4. **The setting** stays Settings → Editing → "Shared pages" → **Show others when I'm on a page**, per account on
   this device for now, plus the shortcut in the list; it moves to the account's server-side preferences once
   `/me/preferences` exists.
5. **Link guests can't hide themselves** (no self row for them); revisit if asked.
6. **Desktop and Android report window visibility**: desktop a minimized window, Android `onStop` / `onStart`
   (built with this change, `AppVisibility.report`).
7. **One avatar per person** across their devices.
8. **Sidebar dots** stay out of scope.

Plus the **padding fix**: the facepile's start and end insets are equal, 8 dp each (alternative A above).

## Built (2026-11-18)

- `app/src/commonMain/.../presence/PresenceModel.kt`: `facepileModel(viewers, compact, showMe)` → `FacepileModel`
  (shown avatars, `overflow`, `overflowNames`, `selfHidden`, the button's label "On this page: …", the menu label
  "On this page · 3"); null for nobody, so not even the glyph shows. One avatar per id; an anonymous guest is
  `guest` with the name "Visitor" (`linkGuestName(null)`), a named guest takes the letter of the name they typed.
- `PresenceFacepile.kt`: `PresenceFacepile` (the 40 dp button: `PresenceAvatar`s at 28 dp with the 2 dp `surface`
  ring, "+N", the `visibility_off` glyph, M3 plain tooltips below each, one merged accessible label; joiners scale in
  250 ms emphasized unless reduced motion), the desktop list as a `HikiMenu` (vibrant, the new
  `HikiMenuPlacement.BelowEndWithGap`: end-aligned 4 dp under the button, 24 dp leading slot), the phone list as a
  `ModalBottomSheet` on `surfaceContainerLow` (segmented 56 dp rows on `surfaceContainer`, the switch row at the end),
  and `PresencePalette` (the eight colours above, fixed under wallpaper colours).
- `AppShell`: the facepile before Share (or before the level tag in View as and on view-only pages) for the page in
  view; the list's setting row flips "Show others when I'm on a page" with the snackbar "Others no longer see you on
  pages" / "Others can see you on pages again".
- Tests: `FacepileModelTest` (commonTest: thresholds 3 / 2, four show four, guests, the setting off, one avatar per
  person, letters, colour index), `PresenceLayoutTest` (jvmTest: every case measured with `getUnclippedBoundsInRoot`
  against the frozen reference, desktop and phone, light and dark, incl. **start inset = end inset**; the menu and
  the sheet open and flip the setting; a joiner appears, an empty list removes the button). Table:
  `app/build/presence-layout.md`.

**Deviations from the mockup.**
- The menu's person rows use the app's menu metrics (`HikiMenuDefaults`: 48 dp rows, 12 dp side padding, 8 dp from
  the 24 dp avatar to the name) rather than the mockup's 44 dp / 16 dp / 12 dp; the setting row is a regular menu
  item with a supporting line.
- **Not built: presence in the scoped link view** (link guests seeing the members on the page, §"Common rules"): the
  scoped view has no page subscription or `viewersOf` yet; the facepile is ready for it (`onShowMeChange = null` hides
  the setting row).

**Fixed (2026-11-18, approved by the user): avatars that vanished on the menu.** A person with colour 7 (pink,
`#ffd8e4`) in the vibrant menu sat on `tertiaryContainer` (also pink in the baseline scheme) and barely stood out. In
fact every tone 90 fill (dark: tone 30) was about 1.0:1 against the menu (same tone), and about 1.2:1 against the top
bar; guests' `surfaceContainerHighest` 1.0:1 on the menu. A `surface` ring cannot fix that (tone 98 against tone 90
is about 1.2:1 too), so the presence colours moved to accent tones (tone 40 with a white letter, dark tone 80 with
tone 20) and guests to `onSurfaceVariant` / `surface`: worst case now 4.9:1 (light, blue on the menu) and 5.1:1
(dark, green on the menu). As M3 surfaces and containers sit at fixed tones, this also holds under wallpaper
colours. `PresenceContrastTest` checks all eight colours and guests on the top bar, the menu and the sheet, light
and dark. Mockup and frozen reference updated to match.
