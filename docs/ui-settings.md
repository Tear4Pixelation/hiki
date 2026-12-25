# Settings dialog, and workspaces from several servers and accounts: UI spec

> Status: **draft, 2026-11-17.** Written for the build that starts now (the user reviews the built app on 2026-11-18). **Mockup: `mockups/settings.html`**, served on 18733 (`http://192.168.0.51:18733/settings.html`); where the mockup and this document disagree, this document wins. Nothing here is approved yet; the recommendations below are the build defaults.
>
> **Builds on:**
> - [ui-admin.md](ui-admin.md): the frame (sidebar with search and grouped areas, raised content pane), connected lists, tags, switch, connected button group, scrollbars, dialogs;
> - [ui-app-identity.md](ui-app-identity.md): avatars and their shapes, the workspace button, switcher, user row, account menu, workspace General page;
> - [ui-login.md](ui-login.md): server identity and image, Add server, browser sign-in, Settings → Servers and accounts, Sign out dialog;
> - [ui-sidebar.md](ui-sidebar.md): rail metrics, `HikiMenu`, local settings;
> - [accounts.md](accounts.md): A9, A36, "Built in M8.4b", "UI-facing API".
>
> **Revises [ui-app-identity.md](ui-app-identity.md) decision 5** ("the switcher lists only the current server's workspaces"). Every place that revises it is marked **[revises D5]**. It also revises "one account per server per device" (ui-login.md "Smaller proposals", accounts.md A36 "Built in M8.4b"), marked **[revises 1-per-server]**.

## The user's requests (2026-11-17)

1. "Settings are just like the admin panel just in a big dialog (sidebar with categories and search on the left, on the right the container of the page. On phone you first get the List of settings and then the page." See §1–§4.
2. Multiple workspaces from multiple servers on multiple accounts, including several accounts on the same server. See §5–§7.

**Platform scope (coordinator, 2026-11-17):** several servers and several accounts are for the **desktop and Android** apps. The **web app** is served by one server and shows only that server: no Add server, no Add account, no switching accounts; one account per browser. Each section says what the web app leaves out.

---

## 1. The dialog

### Sizes (window classes as in M3)

| Window width | Shape | Layout |
|---|---|---|
| **Expanded, ≥ 840 dp** | A **modal dialog** centred over the app: width `min(window − 2 × 40 dp, 1120 dp)`, height `min(window − 2 × 40 dp, 840 dp)`; corners **28 dp** (M3 extra large, the dialog shape); elevation level 3; scrim `scrim` at 32 % | Two panes: sidebar 304 dp + content pane |
| **Medium, 600–839 dp** | **Full-screen dialog** (no corners, no scrim) | Two panes: sidebar **280 dp** + content pane |
| **Compact, < 600 dp** (phones) | **Full-screen dialog** | **List first**: the categories fill the screen; picking one shows its page with a back arrow (§4) |

- The dialog never gets smaller than its content allows: below 760 dp of dialog width the two panes would squeeze the page, so that is the switch point to list first inside the medium class too (ui-admin.md "Narrow windows" uses 760).
- **Container:** `surfaceContainer` (the admin window tone).
- **Opening:** fade and scale from 0.95 with `defaultSpatialSpec` (the scrim fades with `fastEffectsSpec`); full-screen variants slide up. Reduced motion: fade only.
- **Opens from:** the account menu's **Settings** (Ctrl+,), the switcher's **Workspace settings** (opens at Workspace → General), and Settings links elsewhere (e.g. "Open settings" in Add server's "already connected" error). It opens at the page last shown in this app session, else at **Appearance**.
- **Closing:** the **close button**, **Escape** (one press, from anywhere in the dialog, including the search field; a menu or a nested dialog closes first), a click on the scrim. Nothing needs saving: every control applies at once.

### Close button (alternatives, switch "Close")

- **A · Top-end corner of the pane (recommended).** A 40 dp standard icon button `close`, 12 dp from the pane's top and end edges. The page head keeps 40 dp of end padding so titles never run under it. It is where people look for a dialog's close on desktop.
- **B · In the sidebar header**, trailing the "Settings" title (the full-screen dialog convention, mirrored).
- Compact always uses the full-screen dialog convention: `close` at the start of the list's top bar (§4).

### Sidebar (the admin frame)

- **Width** 304 dp (280 dp medium); padding 12 dp horizontal, 12 dp top, 16 dp bottom; background is the dialog's `surfaceContainer`.
- **Header**, 56 dp: the title **"Settings"** (the **small app title**, headlineMedium via `MaterialTheme.typography.appTitleSmall`, §2.1.1 "Big titles"; its 36 sp line box **centred both ways** in the bar; `onSurface`). The user, 2026-11-25: flush left was the wrong call, centred instead; and "we should have small and big headlines" (big = `appTitle`, headlineLarge, for dialog titles). (Alternative B adds the close button at its end.)
- **Search field** "Search settings": 48 dp, fully round, `surfaceContainerHighest`, `search` icon 20 dp at 16 dp, placeholder `onSurfaceVariant` 14 sp, 4 dp above and 8 dp below. A trailing 40 dp `close` icon button clears it when it has text. See §3.
- **Groups and items:** as ui-admin.md: group labels 14 sp medium `onSurfaceVariant`, padding 16 dp start, 16 dp top, 6 dp bottom; items are a **connected list** (2 dp gaps; 16 dp outer, 4 dp inner corners; hover 12 dp; selected `secondaryContainer`/`onSecondaryContainer`, fully round, filled icon), 48 dp, 20 dp icon at 16 dp, label 14 sp medium at 48 dp; item tone `surfaceBright`.
- **Scrolling:** the groups scroll under the header and search field (both pinned); overlay thumb flush with the sidebar's trailing edge (ui-admin.md "Scrollbars").
- **No footer.** (The admin footer's host and version live on This server and About.)

### Content pane

- A raised container: margin 8 dp top, end and bottom; **corners 20 dp**, concentric with the dialog's 28 dp at an 8 dp inset (the full-screen variants use 28 dp, as `/admin`).
- **Tones** (admin variant A): pane `surfaceContainerLowest` light / `surfaceContainerHigh` dark; items in the pane `surfaceContainerLow` light / `surfaceContainerHighest` dark.
- **Page:** content max width **720 dp**, centred; padding 32 dp top, 40 dp sides, 64 dp bottom. The pane scrolls; overlay thumb 4 dp from the pane's end, 20 dp from its top and bottom.
- **Page head:** optional breadcrumb (14 sp, `primary` medium link, then `chevron_right`), title **32/40 SemiBold**, subtitle 14/20 `onSurfaceVariant` 4 dp below, page actions at the trailing end (tonal button). 24 dp below the head the first section starts.
- **Sections:** header 14 sp medium `onSurfaceVariant` (ui-app-identity.md `ghead`; the login spec's group header), padding 0 16 dp, 6 dp below; 24 dp between sections; then a connected list.
- **One start edge (measured in the mockup):** every text starts **16 dp inside the page's content edge**: breadcrumb, title, subtitle, section headers, row headlines and row leading elements. Leading text buttons are offset 4 dp so their labels land on it.

### Rows (every page)

The pane's connected list items (ui-admin.md "Pane items"): min 56 dp, 72 dp with a 40 dp leading avatar or icon tile, padding 8 × 16 dp (12 × 16 dp tall); headline 16/24; supporting line 14/20 `onSurfaceVariant` that wraps. **Settings rows have no leading icon** (the headline sits on the start edge); link rows to other places keep the approved 40 dp tonal icon tile.

| Control | Look | Behaviour |
|---|---|---|
| **Switch** | M3 switch 52 × 32 dp with the check icon, trailing | The **whole row** toggles it (`role="switch"` on the switch; the row is its label) |
| **Connected button group** (2–4 exclusive choices) | ui-admin.md: 40 dp, 2 dp gaps, 8 dp inner corners, the selected one fully round in `secondary`/`onSecondary`, optional 18 dp leading icon | Trailing on wide panes; **below the headline, full width, equal segments** when the row is narrower than headline + group + 24 dp (always on phones) |
| **Menu field** (longer lists: languages, date formats) | Trailing text button: the current value (14 sp medium, `onSurfaceVariant`) + `arrow_drop_down` | The whole row opens a vibrant `HikiMenu` under the value, end-aligned, current item checked |
| **Slider** | M3 Expressive slider, below the headline: 16 dp track (active `primary`, inactive `secondaryContainer`, 6 dp gap at the handle), 4 × 44 dp handle; value as trailing 14 sp text | Drag, click or ←/→ (Page keys ×10); a trailing **Reset** text button shows when the value isn't the default |
| **Colour swatches** | 40 dp circles of each seed's `primary`; selected: 2 dp `onSurface` ring with a 2 dp gap and a `check` | `role="radiogroup"`; arrows move |
| **Link row** | 40 dp tonal icon tile, two lines, trailing `chevron_right` (in the dialog) or `open_in_new` (browser) | Whole row |

- **Disabled** rows (a setting that doesn't apply): 38 % content opacity and the reason as the supporting line ("Off while wallpaper colours are on").
- **Every change applies at once** (no Save), with no snackbar, except where it can't be seen (e.g. a code-block default): those show "Saved" for 2 s. Destructive actions confirm in a dialog (FilledTonal confirm, Text others; `errorContainer` for destroying).

## 2. Categories and pages

**Sidebar, top to bottom** (the approved order, ui-app-identity.md §3, with the new pages):

| Group | Item | Icon | Page | Web app |
|---|---|---|---|---|
| *the current workspace's name*, e.g. "Ontic Labs" | General | `tune` | §2.5 | ✓ |
| | Members | `group` | §2.6 | ✓ |
| **Account** | *the current server's name*, e.g. "Ontic cloud" | the server avatar, 20 dp / 6 dp corners | §2.2 This server | ✓ |
| | Servers and accounts | `switch_account` | §2.4 | **hidden** |
| **App** | Appearance | `palette` | §2.1 | ✓ |
| | Editing | `edit_note` | §2.3 | ✓ |
| | About Hiki | `info` | §2.7 | ✓ |

The server item shows the server avatar at the icon's size (20 dp, 6 dp corners, initials 9 sp 600), so its label keeps the 48 dp edge. Its label is the server's name; its search keywords include "server", "instance", "account", "devices", "admin".

**Storage legend** (details and the recommendation in §8): **Device** = the app's local settings on this device (desktop `ui-settings.properties`, web `localStorage` `hiki.…`, Android SharedPreferences), never synced. **Account** = synced per account (proposed `GET/PUT /api/v1/me/preferences`), cached locally; **built first as Device** behind the same key (TEMPORARY) until the endpoint exists. **Server** = server data over the API.

### 2.1 Appearance

Subtitle: "How Hiki looks. The font theme follows your account; the rest is per device." (was "How Hiki looks on this device." until the font theme, §2.1.1).

| Section | Setting (headline) | Control | Values (default **bold**) | Storage key | Store |
|---|---|---|---|---|---|
| Theme and colour | **Theme** | button group with icons | **System** (`brightness_auto`), Light (`light_mode`), Dark (`dark_mode`) | `ui.theme` | Device |
| | **Wallpaper colours** · "Use colours from your wallpaper" | switch | **off** | `ui.dynamicColor` | Device |
| | **Accent colour** | swatches | **Hiki** (the baseline purple), Blue, Teal, Green, Amber, Rose | `ui.accent` | Device |
| | **Contrast** | button group | **Standard**, Medium, High | `ui.contrast` | Device |
| | **Menu colours** · "Menus and the formatting bar" | button group | **Vibrant**, Standard | `ui.colorStyle` (exists, ui-sidebar.md) | Device |
| Font theme · "On all your devices" | preview card, **Choose different theme**, **Create custom theme** (§2.1.1) | link rows opening dialogs | **Default** (Google Sans Flex, JetBrains Mono), Classic, Editorial, Playful, Modern, Quantum, Readable, Expressive, Custom | `ui.fontTheme` (+ the per-account "chosen" flag) | **Account** (decided; Device until the sync change lands) |
| Text and layout | **Text size** | button group, below a **preview segment** ("Pages look like this.", 16 sp × the scale): the first segment of the group, one tone up from the rows (`surfaceContainer` on the pane's `surfaceContainerLow` rows, `surfaceBright` on dark `surfaceContainerHighest`, `surfaceContainerHigh` on the phone's `surfaceContainer`), 16 dp inset all round, the sample centred (the user's review, 2026-11-17) | Small 0.9, **Default 1.0**, Large 1.15, Larger 1.3 | `ui.textScale` | Device |
| | **Interface scale** · "Ctrl+= and Ctrl+− change it, Ctrl+0 resets it" (desktop; ⌘ on macOS; "Menus, the sidebar and pages" on web and Android) | menu field (nine steps), below its own **preview segment** like Text size's (one tone up, 16 dp inset, centred): a 24 dp `palette` icon and "Menus and buttons look like this." in `labelLarge` | 75 %, 80 %, 90 %, **100 %**, 110 %, 125 %, 150 %, 175 %, 200 % | `ui.interfaceScale` (the percentage) | Device |
| | **Density** · "Row height in lists and the sidebar" | button group | **Comfortable**, Compact | `ui.density` | Device |
| Motion | **Animations** | button group | **System** (follows the platform's reduce-motion setting), Reduced, Full | `ui.motion` | Device |

- **Wallpaper colours** shows **on Android 12+ only** (`dynamicLightColorScheme`/`dynamicDarkColorScheme`). Desktop and web hide the row. While it is on, Accent colour is disabled ("Off while wallpaper colours are on").
- **Accent colour** seeds the scheme (`dynamicColorScheme(seed)` from the M3 colour utilities, tonal spot); "Hiki" keeps today's `expressiveLightColorScheme()`/`darkColorScheme()` exactly, so nothing approved changes by default. Avatars, buttons and focus follow the accent; error, warning and success containers don't.
- **Contrast** uses M3's standard, medium and high contrast schemes.
- **Text size** scales the content's type (pages, the editor, the pane), not the chrome (sidebar, menus, the top bar), through `LocalDensity.fontScale` on the content only; the platform's own font scale multiplies with it.
- **Interface scale** (the user's roadmap "More options in appearance settings", 2026-11-25; for screens whose reported density is off) scales **everything**, chrome and content, dp and sp: `LocalDensity.density` × the scale above the whole app (`HikiTheme(interfaceScale)`), the font scale untouched, so Text size multiplies on top (a page's 16 sp at 150 % and Larger = 16 × 1.5 × 1.3). Popups, menus and dialogs take the density from their composition and scale with it. It applies live, the Settings dialog included; window classes follow the scaled width, so a large scale on a small window gives the compact layouts (as browser zoom does).
  - **Keys** (desktop only, through the window hook): Ctrl+= or Ctrl++ (numpad + too) one step up, Ctrl+− one step down, Ctrl+0 back to 100 %. They work whatever is open, Settings included (`ShellShortcuts` sends them to the app root before any overlay), so Ctrl+0 always undoes a scale too large to reach the setting. On the web the browser keeps these keys for its own zoom; Android has no window hook.
  - **Command palette** (every platform): "Appearance: Increase interface scale", "Appearance: Decrease interface scale", "Appearance: Reset interface scale"; only the steps that can be taken now (no Increase at 200 %, no Reset at 100 %); the shortcut labels only on desktop.
  - **Can't lock you out:** the Settings pane scrolls at every size, Ctrl+0 and the palette reset it, and an unknown stored value falls back to 100 %.
- **Density** Compact: sidebar rows 36 dp instead of 40 dp (48 dp on touch stays: touch targets), pane rows min 48 dp, database rows −4 dp. M3 density scale −1.
- **No Sidebar width setting** (removed in the user's review, 2026-11-17): the rail is resized by dragging its handle, as before.
- **Animations: Reduced** uses `fastEffectsSpec` fades instead of spatial springs and slides everywhere (the specs' "Reduced motion" rules); **Full** ignores the platform setting.
- **Theme** applies to the whole app at once, including this dialog (cross-fade 150 ms).

### 2.1.1 Font theme (status: fonts, themes, flow and setup **decided by the user, 2026-11-25**; mockup **`mockups/font-themes.html`** approved; **plumbing built** ("Built: font plumbing" below); **UI built** on `feature/font-theme-ui` ("Built: font theme UI" below))

The user's roadmap (2026-11-25): fonts for headings, body text, the interface ("Same as body" by default) and code, as curated **themes** plus a custom theme, with weights per role and installed system fonts. The earlier exploration (`mockups/fonts.html`: menu fields, the Inter / Google Sans Flex / Atkinson comparison, facts) is superseded by `font-themes.html`; its menu-field picker (alternative A) and preset-card row (B) are both replaced by the flow below.

**The user's decisions (2026-11-25):**
- **Fonts.** Headings only: Bricolage Grotesque, Playfair Display, Instrument Serif, Space Grotesk, Funnel Display. Every role (headings, body, interface): Inter, Raleway, Google Sans Flex, Atkinson Hyperlegible Next. Code: JetBrains Mono, IBM Plex Mono, Atkinson Hyperlegible Mono. **IBM Plex Sans and Geist are dropped completely** (Geist Mono with Geist).
- **Raleway's default weight is 500** (400 is too thin) wherever it sets body or interface text.
- **Themes** (headings / body and interface): **Default** Google Sans Flex / Google Sans Flex, the new default for everyone; **Classic** Inter / Inter (today's look, so people can go back); **Editorial** Instrument Serif / Raleway 500; **Playful** Playfair Display / Inter; **Modern** Space Grotesk / Inter; **Quantum** Funnel Display / Inter (named Techy until the user renamed it, 2026-11-25); **Readable** Atkinson Hyperlegible Next / Atkinson Hyperlegible Next; **Expressive** Bricolage Grotesque / Google Sans Flex.
- **Weights are real settings**, per role: page title, H1/H2, H3 and below, body, interface, code. Themes set the defaults.
- **Custom system fonts:** desktop now (installed families); web and Android later.
- **The flow** (the user's words, built as written): Settings → Appearance gets a "Font theme" section with a preview card and two list items, "Choose different theme" (its own dialog, a grid of cards) and "Create custom theme" (a step-by-step dialog: header font, body font, code font, summary with Interface font and Weights, Done). The font theme is also chosen **once at setup** by every user ("these are the small kinds of things that make people fall in love with UI").

#### Fonts

| Font | Roles | wght | Default weights (title / H1–H2 / H3+ ; text) | Notes |
|---|---|---|---|---|
| Google Sans Flex | all | variable 1–1000 (+ wdth, opsz, slnt, ROND) | 800 / 700 / 600 ; 400 | Default theme. Ship instanced to wght (+ opsz) and subset. No italic file: italics are synthesised (`slnt` axis on platforms that support it) |
| Inter | all | variable 100–900 (+ opsz) | 800 / 700 / 600 ; 400 | The user's heading numbers (800 / 700 / 600) |
| Raleway | all | variable 100–900 | 800 / 700 / 600 ; **500** | Old-style figures by default: tables and numbers use `lnum` |
| Atkinson Hyperlegible Next | all | variable 200–800 | 800 / 700 / 600 ; 400 | Not the 2020 Atkinson Hyperlegible (Regular and Bold only) |
| Bricolage Grotesque | headings | variable 200–800 | 800 / 700 / 600 | |
| Playfair Display | headings | variable 400–900 | 800 / 700 / 600 | |
| Instrument Serif | headings | **one weight, 400** | 400 / 400 / 400, set **12 % larger** | Its weight sliders are off with a note |
| Space Grotesk | headings | variable 300–700 | **700 / 700 / 600** (stops at 700) | |
| Funnel Display | headings | variable 300–800 | 800 / 700 / 600 | |
| JetBrains Mono | code | variable 100–800 | 400 | Ligatures (the Ligatures row) |
| IBM Plex Mono | code | **static** 100–700 | 400 | Sliders snap to its seven weights; real italics; no ligatures |
| Atkinson Hyperlegible Mono | code | variable 200–800 | 400 | No ligatures |
| *Installed (desktop)* | headings, body, interface | 400 and 700 assumed (what the platform resolves) | 700 / 700 / 700 ; 400 | Sliders snap to 400 · 700 |

Derived weights (not settings): interface labels at the interface weight **+100**, the selected item **+200** (today's 400 / 500 / 600); **bold body text +300**; all capped at the font's maximum.

#### Themes and their code fonts

| Theme | Headings | Body and interface | Code | Why that code font |
|---|---|---|---|---|
| **Default** | Google Sans Flex | Google Sans Flex | JetBrains Mono | Today's code font with ligatures and the full 100–800 range, so the Code weight slider works; its tall x-height and open forms sit well beside a rounded sans |
| **Classic** | Inter | Inter | JetBrains Mono | Today's look, unchanged |
| **Editorial** | Instrument Serif | Raleway 500 | **IBM Plex Mono** | Its slab serifs and real italics echo the serif headlines and Raleway's bookish tone; on prose-heavy pages, ligatures matter less than warmth |
| **Playful** | Playfair Display | Inter | JetBrains Mono | Inter carries the text; a neutral mono keeps the contrast to the headlines |
| **Modern** | Space Grotesk | Inter | JetBrains Mono | Geometric and neutral, like the headings; Space Mono (Space Grotesk's sibling) has only Regular and Bold and isn't in the list |
| **Quantum** | Funnel Display | Inter | JetBrains Mono | Ligatures are part of a technical look |
| **Readable** | Atkinson Hyperlegible Next | Atkinson Hyperlegible Next | **Atkinson Hyperlegible Mono** | The same legibility design (distinct Il1, O0, rn/m) in code, one family throughout |
| **Expressive** | Bricolage Grotesque | Google Sans Flex | JetBrains Mono | As Default; Bricolage brings the character |

Every theme has the interface "Same as body" and the weights from the table above. Choosing a theme resets the weights to its defaults; other weights belong to a custom theme.

#### Settings → Appearance → "Font theme"

A section after "Theme and colour". The header carries a note "On all your devices" (`cloud_done` 18 dp; see "Where it's stored"). The page subtitle becomes "How Hiki looks. The font theme follows your account; the rest is per device."

1. **Preview card:** Text size's preview segment (one tone up, 16 dp inset, centred): the theme's name (12 sp, interface font, `onSurfaceVariant`), "Reading list" in the heading font at the page-title weight (28 sp × the theme's heading scale), and one body line with inline code ("Everything I want to read this winter, with notes as I go: `books.sortedBy { it.rating }`"). On the web, while an applied font is still loading: a 16 dp progress ring and "Loading Instrument Serif…" below the line.
2. **Choose different theme**: a 72 dp link row with the 40 dp tonal tile `style`; supporting line "Editorial · Instrument Serif · Raleway · IBM Plex Mono" (the current theme and its fonts). Opens the theme dialog.
3. **Create custom theme**: the same row shape, tile `tune`, "Pick each font and its weights". Once a custom theme exists it reads **Edit custom theme** with its fonts as the supporting line, and opens the flow at Summary.

No chevrons on the two rows (they open dialogs, as Sign out does on This server).

#### Choose different theme (dialog)

- **Shape:** a modal dialog 760 dp wide (max window − 80 dp), 28 dp corners, `surfaceContainerHigh`, scrim 32 %; over Settings, Settings stays put. Headline "Font theme" (headlineLarge via `appTitle`, §2.1.1), supporting text "Fonts for your pages and for Hiki itself. A theme applies as soon as you pick it."
- **Cards** in a grid, `minmax(200 dp, 1fr)`, 8 dp gaps (three columns at 760 dp): 140 dp tall, the page tone (`surfaceContainerLowest` light, `surfaceContainerLow` dark), so each card reads as a little page. Content: the theme's name in its **heading font** at its H1/H2 weight (24 sp × heading scale), one line in its **body font** at its body weight ("Quiet serif headlines, an elegant text face.", 14/20, at most two lines), and the font names as a caption (12 sp, interface font). No code.
  - **Card shape (every card grid: this dialog, the custom flow's steps, setup; the user's review, 2026-11-25):** one inset **20 dp** on all sides (16 dp on phones) for the text, the 24 dp `secondary` check badge (top end, scales in with `fastSpatialSpec`) and the web's 20 dp progress ring (centred where the check sits; 8 dp to its start when the check shows). The corners are **concentric with the check**: radius = 12 dp (the circle's radius) + the inset = **32 dp** (28 dp on phones). Text keeps 32 dp clear of the end edge's inset for the check (24 dp + 8 dp gap).
  - The radius is **the same selected or not**, and hover doesn't change it (8 % state layer only), so nothing jumps; a press tightens it by 8 dp while held (`fastSpatialSpec`). **Selected:** `secondaryContainer` / `onSecondaryContainer` and the check; no outline.
  - In dialogs the grid spans the 24 dp content edge (cards' outer edge = the headline's start), so card text lands at 44 dp from the dialog edge (24 + 20).
  - `role="radiogroup"`, arrows move focus; the selected card has focus on opening.
  - A **Custom** card follows the eight when a custom theme exists ("Your own mix of fonts and weights.").
- **Picking applies the theme and closes the dialog (decided).** It's M3's simple dialog: a list of choices where choosing commits; it matches Settings, where every change applies at once with no Save; and the preview card the user returns to shows the result. Going back is one more pick, so no confirm step or snackbar.
- **Actions:** "Create custom theme" (or "Edit custom theme"; Text) at the start, closing this dialog and opening the flow; **Cancel** (Text) at the end. Escape and the scrim close it.

#### Create custom theme (dialog, four steps)

- **Shape:** a modal dialog 840 dp wide (max window − 80 dp); the height follows the step (below). The flow is a **draft**: it starts from the applied theme's fonts and weights, its previews show the draft, and **only Done applies it**. Close, Cancel or Escape discard it without asking (nothing was applied).
- **Header** (every step): the step label "Step 2 of 4" (12 sp medium, `primary`, the login spec's step label; M3 has no stepper), the title (headlineLarge via `appTitle`) and one line of supporting text.
- **Step 1 · Header font:** groups "For headings" (the five heading fonts), "Also for text" (the four all-role fonts) and, **on desktop**, "On this computer" (installed fonts picked before, then an **Installed fonts…** card). Cards 120 dp, `minmax(220 dp, 1fr)`: "Recipes" at the font's H1/H2 weight, 28 sp × its scale, and the font's name below, **both in that font only**.
- **Step 2 · Body font:** the four all-role fonts (+ "On this computer" on desktop). Cards 164 dp, `minmax(260 dp, 1fr)`: "Currently reading" **in the chosen header font**, then two lines of body text and the font's name in the candidate font at its default weight ("Raleway 500").
- **Step 3 · Code font:** the three code fonts; cards 120 dp: two lines of Kotlin and the name ("JetBrains Mono · ligatures"), in that font. No installed fonts here (the user's scope; they can come later with the web and Android ones).
- **Step 4 · Summary:** a full preview (a page on the card tone: title, paragraph with a link and bold, H2, H3, a code block, and an interface strip with a selected sidebar item, a tonal button and a tag), then:
  - **Fonts**: Headings, Body text, Code, each with its font (in that font) and a trailing **Change** (Text) that goes back to that step;
  - **Interface and weights**: two 72 dp link rows with tiles and `chevron_right`: **Interface font** ("Same as body (Raleway)") and **Weights** ("Theme defaults", or the six numbers). Each opens its own dialog over the flow.
- **Picking a card** selects it (and changes the draft); it doesn't advance. Choosing a different font for a role resets that role's weights to the font's defaults (the body font also resets the interface weight while the interface is "Same as body").
- **Actions** (pinned at the dialog's bottom): Step 1 **Cancel** (Text) · **Next** (FilledTonal); steps 2–3 **Back** · **Next**; step 4 **Back** · **Done** (FilledTonal). The row stays still; when its labels change they cross-fade (`fastEffectsSpec`).
- **Interface font** (dialog, 640 dp): a sticky preview (three sidebar items with the selected one, Filled / Tonal / Text buttons, a tag) in the candidate font, then a connected list of radio rows: **Same as body** (default; the body font's name as supporting text), Google Sans Flex, Inter, Raleway, Atkinson Hyperlegible Next, each name in its own font; on desktop the installed ones and **Installed fonts…**. Cancel · **Done** (FilledTonal) writes it into the draft.
- **Weights** (dialog, 640 dp): a sticky preview (page title, H1/H2, H3, a body line with bold, interface text / label / selected, code; each labelled at the end), then groups **Headings** (Page title, Headings 1 and 2, Headings 3 and below) and **Text** (Body text, Interface, Code). Each row: headline, the value trailing (tabular), the **M3 Expressive slider** below (§1 "Rows": 16 dp track, 4 × 44 dp handle), and a supporting line:
  - variable fonts slide **continuously** within the wght axis ("Raleway: variable, 100–900"); ←/→ ±10, Page keys ±100, Home/End;
  - static fonts **snap** to their weights, which show as stop dots on the track ("IBM Plex Mono: static, snaps to 100 · 200 · … · 700"; installed fonts 400 · 700); arrows move one stop;
  - single-weight fonts are **disabled** (38 %) with the note "Instrument Serif has one weight (400); headings are set 12 % larger instead";
  - Body adds "Bold text is this + 300", Interface "Labels + 100, the selected item + 200".
  - Actions: **Reset** (Text, start; back to the fonts' defaults) · Cancel · **Done** (FilledTonal).
- **Installed fonts…** (desktop only; dialog, 520 dp): a search field and a list of the installed families, each name drawn in its own family with a pangram as supporting text. Picking one adds it to the step's "On this computer" group (or the Interface font list), selects it and closes. Supporting text: "They stay on this computer; your other devices use the theme's font instead." **The web and Android builds hide every "Installed fonts…" entry** (later).
- **Done:** the draft becomes the custom theme (`ui.fontTheme = custom;…`), applies live, and the dialog closes. Settings' second row now reads "Edit custom theme". There is **one** custom theme; making a new one replaces it.

#### First-run setup (decided 2026-11-25: in the app, right after sign-up)

The font theme is chosen once per **account** (and once for "This computer" without an account): the dialog **"Pick a look"** opens **in the app** the first time it opens for an account that hasn't chosen yet:

- after creating an account and signing in (sign-up itself stays on the server's HTML pages, unchanged; it ends on the served welcome page and then opens the app), on every platform, the web included;
- for local-only use ("This computer only"), right after the desktop/Android first-run setup;
- **a second device of the same account skips it**, because the choice follows the account (see "Where it's stored").

The workspace (with the welcome pages) opens and the dialog enters over it: step label "Welcome to Hiki, Jan" (the account's first name; "Welcome to Hiki" without one), supporting text "Fonts for your pages and for Hiki itself. You can change them any time in Settings → Appearance.", the theme grid with **the account's current theme preselected** (Default for every new account; built so, see "Built: font theme UI"), actions **Customize…** (Text, start) · **Skip** (Text) · **Continue** (FilledTonal). Picking a card applies it **live**, so the welcome page behind changes as you pick. Skip keeps the preselected theme, undoing a pick made in the dialog (and marks the choice made). Customize… opens the custom flow over it; Done there finishes setup too; closing the flow returns to the grid. Continue, Skip, Escape and Done all mark the choice made, so it never shows again for that account. Nothing blocks on it.

(The mockup's alternative A, a step inside the desktop/Android login card, was not chosen.)

#### Phones (compact, < 600 dp)

- Every dialog above becomes a **full-screen dialog** (`surface`, no corners, slides up and fades): a 64 dp bar with `close` at the start, the header block (step label, title, supporting text) under it, the content scrolling, and the actions **pinned at the bottom** (8 dp top, 16 dp sides, 12 dp + the navigation inset at the bottom; the leading Text button offset so its label sits on the 16 dp edge).
- **Columns:** theme cards and header-font cards in **2 columns** (theme cards 124 dp, name 20 sp, text 13/18; every card's inset 16 dp and corners 28 dp, concentric with the check); body and code cards in **1 column**. The Interface and Weights previews stay sticky at the top of the scroll area.
- Settings → Appearance on phones is the approved list-first page (§4); the section is the same.

#### Motion

- **Opening a dialog** (all of the above, and the setup dialog): surfaces enter **one after another**: the scrim fades (`fastEffectsSpec`), then the dialog fades and scales from 0.95 (`defaultSpatialSpec`; full-screen: slides up 24 dp), then its content **staggers** in: the header lines, each card, group header and row, the action row, from 120 ms, +30 ms each (capped at 14 items), fading (`fastEffectsSpec`) and scaling from 0.88 at the top centre (`fastSpatialSpec`). The dialog has its **final size from the first frame**: cards have fixed heights, so a font arriving (web) never changes them, and nothing is measured or resized while it enters. Closing fades out (`fastEffectsSpec`).
- **Between the four steps:** the step's header block and content slide together, **the outgoing one out to the left by the dialog's width and the next one in from the right** (`defaultSpatialSpec`), clipped by the dialog; **Back** and **Change** reverse it. The outgoing step is taken out of flow, and the dialog's height goes straight from the old measured height to the new one with the same spring (as the login card: no double-height frame). Nothing else re-animates: the dialog itself, its scrim and the pinned action row stay put (labels cross-fade). Phones slide over the screen width; the height is the screen's.
  - Decided (2026-11-25): the login flow's **full slide**, not M3 shared axis X.
- **Reduced motion:** dialogs only fade; no scale, slide or stagger; steps change instantly.

#### Applies live

A theme applies **at once** to the whole app: pages, the editor, the sidebar, menus and every open dialog, Settings included (the interface font is the body font unless set). Picking in the theme dialog or the setup grid applies immediately; the custom flow applies on Done. The preview card's text cross-fades (`fastEffectsSpec`) when the theme changes. In Compose: one `FontTheme` (families and weights per role) in a `CompositionLocal` read by `HikiTypography`, so a change recomposes the text styles only.

**Big titles in the app use the heading font** (the user's decision, 2026-11-25; no setting). The rule follows the M3 type scale:
- **Display and Headline** styles (`displayLarge` … `headlineSmall`, emphasized included; about 24 sp and up) are set in the theme's **heading font** at **medium, 500**, fitted to the font's range (Instrument Serif's only weight, 400, stays 400). The user first chose normal bold (700), then found it "way too bold" with the headlineLarge size and set **500** (2026-11-25). They do **not** use the page-title weight: that weight is the editor's page title's alone (the user's decision, 2026-11-25, after 0.9.3 drew "Share" and "Settings" at 800–900). **Size:** the font size is multiplied by the heading family's **title size scale** so a family with a small x-height reads at least as large as Inter did in 0.9.2: Google Sans Flex **1.06** (x-height 51.5 % of the em against Inter's 54.5 %), Instrument Serif 1.12 (its heading scale), others 1. **Line heights are unchanged**, so layouts hold. Measured ink, dp ("Share" 24 sp / "Settings" 22 sp, w × h): 0.9.2 Inter 400 63 × 18 / 82.25 × 21.5; Classic now 66 × 18.25 / 87.5 × 21.5; Default now 70.25 × 19 / 92.5 × 23.5 (`ThemeFontsRenderTest`). Examples: dialog titles ("Font theme", "Pick a look", Share, Export, "Choose a type"), the Settings dialog's own title, empty-state and notice headlines, the account cards' titles (first run, Add server, the sign-in card in the app).
- **Title, Body and Label** styles stay in the **interface font**: Settings' page and section titles ("Appearance", "Text and layout"), list items, buttons, menus, chips, tooltips.
- **Every app title is M3 `headlineLarge`** (the user's decision, 2026-11-25: "They are in the material theme, why aren't you using them? Let's try headline large for all of them"), read through one accessor, **`MaterialTheme.typography.appTitle`** (`theme/HikiTheme.kt`). Trying another level (e.g. `headlineMedium`) is a one-line change there. Spec metrics, unchanged by the app: **32/40 sp, tracking 0**, line box centred and untrimmed (M3's default `LineHeightStyle`); with the rules above that is 700 in the heading family, 33.92 sp in Google Sans Flex. **Phones use the same level** (no compact variant: "Settings" and the account cards' titles fit a 360 dp screen at 34 sp). It replaced the hand-written styles: Share, Export, Move/Copy (and its conflict and review steps), the font theme dialogs and setup, the small share dialogs (24/32 → 32/40); the notices and the account cards (32/40 SemiBold, 28/36 on phones → headlineLarge everywhere); Settings' "Settings" (22/28 in a 56 dp bar → 32/40 in a **64 dp** bar, centred; 28/36 on phones → 32/40); "Choose a type", the template import, the database settings dialog on desktop and the full-window messages (headlineSmall 24/32 → headlineLarge). Layout measured in `SettingsLayoutTest` (the title's 40 dp line box 12 dp from the 64 dp bar's top; the search field 68 dp below it), `ShareLayoutTest` (the 40 dp line box fills the 40 dp header row, centred on close) and `ConsentLayoutTest` (the browse dialog's sections 8 dp lower than the 24/32 reference).
  - **Not app titles:** phone top bars ("Share", "Export", a Settings page's scrolled bar, the database settings on phones) are `titleLarge` (22/28, an M3 top app bar's title). Settings' page titles ("Appearance"), Groups' and a workspace's General page title stay in the interface font at SemiBold, sized from the type scale (headlineLarge, headlineMedium on phones; `IdentityText.title(headingFont = false)`): M3 has no interface-font headline role, so that one style stays hand-written.
- Built in `ThemeFonts.titleStyle()` (`titleWeight`, `titleSizeScale` from `FontFamilyInfo.titleSizeScale`; the heading family is also declared at 700, so a variable file draws it exactly) via `ThemeFonts.typography()` (so every `MaterialTheme.typography.headline*`/`display*` follows; `withThemeHeadingFamily()` is gone, no title is hand-written in the heading font). In setup, "Pick a look" re-renders in each theme's heading font as the cards are tapped, so the dialog itself is the preview.

#### Fonts are bundled; loading on the web only (coordinator, 2026-11-25)

- **Every font ships in every build** (desktop, Android, web). Nothing downloads from a server, nothing comes from Google's CDN, and **offline works** on every platform.
- **Desktop and Android** load fonts from the app's resources: **no loading state, ever**.
- **Web:** the active theme's fonts load with the app (as Inter does today, before the first frame). The other families load **lazily**, from the web app's own static files (same origin, content-hashed, cached by the browser), when the theme dialog, the custom flow or setup opens; all the cards' fonts are requested at once.
  - **A card whose font hasn't arrived** shows a 20 dp indeterminate **progress ring** at its top end (left of the check when selected), is `aria-busy`, and draws its text in the **interface font** as the fallback. When the font arrives, that text cross-fades to it (`fastEffectsSpec` out and in) and the ring goes. The card keeps its fixed height, so nothing moves.
  - **Applying a theme whose font is still loading** keeps the previous font for that role until it arrives, then swaps; the preview card shows "Loading Instrument Serif…" with a ring meanwhile.
  - Offline on the web: whatever the browser cached is there; a font that can't load leaves its card in the fallback (still pickable), and the app keeps the previous font for that role.
  - Compose (wasm): the fonts' bytes through `preloadFont(Res.font.…)` (a `State<Font?>`); `null` means "loading": fall back and show the ring.
- **Bundle size:** measured, see "Built: font plumbing" (Sizes).
- Compose: variable TTFs through `Font(resource, weight, variationSettings = FontVariation.Settings(FontVariation.weight(...)))` on skiko and Android 26+ (one file per family, every weight). Compose resources need TTF/OTF, not woff2. In the app, `PreviewFacesLoaded(faces)` is the web's "this card's fonts are here" signal, per card (always true on desktop and Android).

#### Where it's stored: follows the account (decided 2026-11-25)

- **The font theme follows the account** across devices, unlike the rest of Appearance (per device, §8.1): it's taste and identity, like Editing; setup asks once per account, and a second device doesn't ask again or look different. Theme (light/dark), accent, contrast, text size, interface scale and density stay per device.
- **Built:** see "Follows the account" under "Built: font plumbing" (`AccountFontThemeBackend`, `font.theme` and `font.chosen` per account; `ui.fontTheme` and `ui.fontThemeChosen` for local use). The one custom theme (the "Custom" card, "Edit custom theme") is kept per device (`ui.fontThemeCustom`); only the applied theme syncs.
- **Installed fonts on other devices:** a custom theme naming a family that isn't installed there falls back for that role on that device (see "Fallbacks"); the Summary and the Settings row say "Not on this device" next to it. The setting itself is unchanged, so the computer that has the font keeps it.

#### Custom system fonts per platform

- **Desktop (JVM), now:** list families with `GraphicsEnvironment.getAvailableFontFamilyNames()` and draw with `FontFamily(SystemFont(name))` (skiko's font manager); Linux, Windows and macOS. Weights: what the platform resolves (400 and 700 assumed; the sliders snap to them). Store the family name; if it's missing on a later start, fall back as above.
- **Web (wasm), later:** Compose draws on a canvas, so CSS `local()` fonts don't apply; the app needs the bytes. Chromium's Local Font Access API (`window.queryLocalFonts()`, behind a permission prompt) gives the list and the bytes; Firefox and Safari have no such API (later: "Upload a font file…").
- **Android, later:** no public API lists installed families by name; `SystemFonts.getAvailableFonts()` (API 29+) lists files that could be grouped by their name tables, but phones rarely have more than Roboto, Noto and the vendor font.

#### Licensing

Checked 2026-11-25 against google/fonts `METADATA.pb` and `OFL.txt`: all twelve are **SIL Open Font License 1.1**: Inter, Raleway, Google Sans Flex (verified: `ofl/googlesansflex`, "Copyright 2015 The Google Sans Flex Authors"; the older closed "Google Sans" is a different family), Atkinson Hyperlegible Next and Mono (Braille Institute), IBM Plex Mono, Bricolage Grotesque, Playfair Display, Instrument Serif, Space Grotesk, Funnel Display, JetBrains Mono. OFL allows bundling and redistributing in an app (commercial included) and subsetting; it requires the licence text with the fonts (an "Open-source licences" entry on About Hiki) and forbids selling the fonts alone. Reserved Font Names: a subset is a modified version, so a family that declares an RFN in its `OFL.txt` may not keep its name when subset; Raleway, Playfair Display and IBM Plex Mono declare one and ship unmodified (see "Built: font plumbing").

#### Decided

All three open choices were decided by the user on 2026-11-25: setup **in the app right after sign-up** (and after local first-run setup), the theme **follows the account**, and the steps use the login's **full slide**. Decided in the mockup and kept: picking in the theme dialog applies and closes; the custom flow is a draft applied on Done; one custom theme, shown as a "Custom" card and "Edit custom theme" (opening at Summary); picking a card doesn't advance a step; installed fonts only for headings, body and interface; weights belong to the custom theme (a preset's weights are its defaults).

#### Built: font theme UI (2026-11-25, branch `feature/font-theme-ui`)

- **Settings → Appearance → "Font theme"** (`FontThemeSection`): the header with "On all your devices", the preview card (theme name, "Reading list" in the heading font at the page-title weight, the body line with inline code; cross-fades on change; web: ring and "Loading <font>…" while the applied faces load), **Choose different theme** (`style` tile; "Editorial · Instrument Serif · Raleway · IBM Plex Mono") and **Create custom theme** / **Edit custom theme** (`tune` tile). Search finds it ("Font theme", keywords font, typeface, typography…). The page subtitle reads "How Hiki looks. The font theme follows your account; the rest is per device."
- **Dialogs** (`FontThemeDialogs`, a stack drawn by `FontThemeDialogHost` over the whole window, Settings included; `LocalFontThemeDialogs`): Choose different theme (760 dp), Create custom theme (840 dp, four steps), Interface font and Weights (640 dp), Installed fonts (520 dp, desktop only), setup "Pick a look" (760 dp). Modal over a 32 % scrim, full screen below 600 dp. Built on `FontThemeBackend` only (`LocalFontThemeBackend`, the account's).
- **Cards** (`FontCard`, `FontCardMetrics`; measured in `FontThemeDialogsUiTest`): one inset **20 dp** (16 on phones) for text, check and ring; the 24 dp check on that inset; corners **32 dp** (28) = 12 + inset, the same selected or not (a press tightens 8 dp while held); selected = `secondaryContainer` + check, no outline; the first line keeps **32 dp** clear of the check; grids on the dialog's **24 dp** content edge (16 on phones), 8 dp gaps, columns as many `min` widths as fit (200/220/260 dp; phones 2 or 1); heights 140/124 (themes), 120 (headers, code), 164 (bodies). Web: until its own fonts are loaded (`PreviewFacesLoaded`, per card) a card shows the 20 dp ring and draws in the interface font.
- **Custom flow** (`CustomThemeFlowState`): a draft from the applied theme (or the custom theme at Summary for "Edit"); picks don't advance; a new font resets that role's weights (`FontSelection.withFont`); **only Done applies** (`saveCustomTheme`), closing discards. The steps use the login's **full slide** (`fullSlide`, height straight to the new one); the action row stays, its labels cross-fade. The one custom theme is kept apart from the applied one (per device, `ui.fontThemeCustom`), so picking a preset keeps the "Custom" card.
- **Weights** (`WeightsDraftState`, `FontWeightSlider`): 16 dp track, 4 × 44 dp handle, 6 dp gaps; variable fonts continuous (←/→ ±10, Page ±100, Home/End); static fonts snap with stop dots (an installed font: 400 · 700); a single-weight font at 38 % with its note. Reset, Cancel, Done.
- **Setup**: `FontThemeSetupTrigger` in `AccountsRoot`, once the workspace is open and `needsThemeChoice()` (`AccountFontThemeBackend.themeChoiceNeeded` for accounts, so a second device skips it). The applied theme is preselected (Default on new accounts) and picks apply live; Skip restores the preselected theme; Continue, Skip, Escape, the scrim and Done in the custom flow call `markThemeChosen()`.
- **Palette**: "Appearance: Choose font theme" and "Appearance: Create custom font theme" / "Edit custom font theme"; the TEMPORARY debug commands are gone.
- **Opening motion** (`FontThemeDialogFrame`): scrim and dialog on the click (dialog fades and scales from 0.95; full screen slides up 24 dp), then header lines, cards, group headers, rows and the action row stagger in from 120 ms, +30 ms each (capped at 14), fade + scale from 0.88 at the top centre. Closing fades out. Reduced motion: fades only.
- **Not built yet:** arrow keys moving between cards (`radiogroup`), and focus on the selected card when a grid opens (the dialog takes focus; Tab reaches the cards).

#### Built: font plumbing (2026-11-25; the user's decisions of that day)

Decided: **fonts** header-only Bricolage Grotesque, Playfair Display, Instrument Serif, Space Grotesk, Funnel Display; all roles Inter, Raleway, Google Sans Flex, Atkinson Hyperlegible Next; code JetBrains Mono, IBM Plex Mono, Atkinson Hyperlegible Mono (IBM Plex Sans dropped). **Themes:** Default (Google Sans Flex / Google Sans Flex), Classic (Inter / Inter), Editorial (Instrument Serif / Raleway at 500), Playful (Playfair Display / Inter), Modern (Space Grotesk / Inter), Quantum (Funnel Display / Inter; an old stored `techy` reads as `quantum`), Readable (Atkinson Hyperlegible Next), Expressive (Bricolage Grotesque / Google Sans Flex); code JetBrains Mono in all for now. **Weights are settings** per role (page title, H1/H2, H3 and below, body, interface, code); themes set the defaults. **Every approved font is bundled** in every build (no download from the server: the theme grid shows all fonts at once, and offline and "On this computer" workspaces have no server).

- **Pipeline** (`hiki/tools/fonts`): `fonts.json` lists each family's pinned source (google/fonts commit `6ebe737e` + git blob SHA-1, or the rsms/inter v4.1 release zip + SHA-256), the axes to pin and the outputs; `build-fonts.py` (fontTools pinned in `requirements.txt`, no timestamps; `--check` proves it reproduces the committed files) downloads into `upstream/` (ignored), verifies, pins every axis but wght (opsz at the font's default text size: Compose never sets opsz, and it halves the files), subsets to Latin, Latin Extended, Greek, Cyrillic, punctuation, arrows, maths, technical symbols and geometric shapes (code fonts also box drawing), keeps all OpenType features, and writes TTF to `composeResources/font/` and the OFL to `composeResources/files/licenses/<id>-OFL.txt`. A family with `"approved": false` is skipped, nothing downloaded; approving one = flip it, run the script, add its line to `FontResources.kt`.
- **Bundled now:** Inter 4.1 variable (499 KB, replaces the four static files and adds 800), Google Sans Flex 5.000 variable (243 KB; ROND 0, slnt 0, wdth 100, opsz 18 pinned), JetBrains Mono 2.304 static Regular/Bold unchanged (538 KB, not subset). The **PDF export** embeds TrueType outlines that can't vary, so the pipeline also writes static Inter 400/600/700 instances to `files/pdf/` (736 KB; read on the first export only). The sign-in and admin pages use the variable Inter too (`font-weight: 100 900`).
- **Bundled too** (the user approved the nine others directly, 2026-11-25): Raleway, Atkinson Hyperlegible Next and Mono, Bricolage Grotesque, Playfair Display, Instrument Serif, Space Grotesk, Funnel Display, IBM Plex Mono (Regular/Medium/SemiBold/Bold), from google/fonts `6ebe737e`. **Reserved Font Names:** Raleway ("Raleway"), Playfair Display ("Playfair Display") and IBM Plex Mono ("Plex") reserve their names in their OFL; a subset or instance is a Modified Version that may not keep the name (OFL 1.1 §3), so these three are marked `"unmodified": true` and ship byte for byte as published (subsetting saved under 5 % on them anyway). The other families have no Reserved Font Name and are subset as above. Together they add 1,672 KB of font files (raw, before compression); the web loads only the active theme's at startup, the rest when the theme grid, custom flow or setup opens.
- **Sizes** (font files, raw / deflate-compressed as in the desktop jar and the APK): before 2,168 / 1,034 KB, after 2,016 / 944 KB (Inter variable + Google Sans Flex + JetBrains Mono + PDF instances). **Web startup** loads only the active theme's files: before 2,168 KB (all six), now Default 781 KB (Google Sans Flex + JetBrains Mono), Classic 1,037 KB; the rest load card by card when the font picker, theme grid or setup step shows them (`PreviewFacesLoaded`; docs/web-load-perf.md P8), the PDF instances on the first export.
- **Page title weight** (the user, 2026-11-25, after 0.9.4.1): the default page title is **750**, not 800 (headings 750/700/600); a custom theme keeps the weights it stored.
- **Registry** (`app/…/fonts/FontRegistry.kt`): families (use, wght range or static weights, pinned axes, body weight, heading size scale, ligatures, version, source, copyright, OFL), roles, `RoleWeights`, presets, `defaultWeights` (headings 750/700/600 where the family goes that far, 700/700/600 for one stopping at 700, a single-weight face at its weight; body at the family's body weight; interface = body; code 400). `FontResources.kt` maps bundled families to their files.
- **Setting** (`FontThemeSetting`, key `ui.fontTheme`, per device in the Appearance store): a preset id, or `custom;heading=…;body=…;interface=…;code=…;weights=…` (interface empty = same as body; a system font as `system:<name>`, escaped). A custom choice equal to a preset is that preset; changing a font or weight otherwise shows Custom. ~~Not synced~~: **follows the account since 2026-11-25**, see "Follows the account" below; `ui.fontTheme` is now the theme of local use only.
- **Migration** (recommendation and built): **existing installs get Classic** (today's fonts; headings now 750/700/600 as decided, so they look bolder than before), **new installs get Default**. "Existing" = any key an earlier version writes (`app.firstRun`, `accounts.registry`, `content.lastOpenedPage`, the sidebar's, Appearance's and Editing's keys); the result is stored at once, so it never changes later. An unreadable stored value falls back to Default. Previews and tests without a platform store keep Classic.
- **Applying** (`ThemeFonts`, `LocalThemeFonts`, provided by `HikiTheme(fontTheme)`; `HikiApp` passes the device's setting, live): the M3 type scale in the interface font (Display and Headline in the heading font at 700 and its title size scale, see "Applies live") with its weights shifted by the interface base (labels base +100, selected +200); `withThemeFontFamily()` likewise; editor H1/H2 and H3 in the heading font at their weights and size scale, body blocks in the body font, bold at body +300, code blocks, inline code and every monospace text (`HikiFonts.monospace`) in the code font; the page title (`pageTitleTextStyle()`) in the heading font at the page-title weight. Interface scale and Text size stay on top. Web keeps drawing the previous fonts until a new theme's files are loaded, so a switch never shows the fallback.
- **Fallbacks:** a font that can't be drawn (not bundled yet, a system font that's gone, a system font on web/Android) falls back silently: heading and interface to the body font, body to Google Sans Flex, code to JetBrains Mono. `FontThemeBackend.isFallback(role)` tells the UI ("Not on this device"). **Symbols** the theme's fonts lack (⚠ in "⚠ Conflict copy", → ← ⌀ ▸ ▾ ✓ ★, other dingbats and miscellaneous symbols) come from two bundled symbol fallbacks, Noto Sans Symbols and Noto Sans Symbols 2 subset to those blocks (`fonts.json` `ranges`, ≈ 150 KB together, `FontResources.symbolFallbacks`); the web registers them with the font resolver before the first frame (every font the resolver has loaded is a glyph fallback, but the theme's own fonts only once text uses them), desktop and Android use the system's fallbacks. Stored text never changes. **Colour emoji** on the web come from a bundled Noto Color Emoji (COLRv1 outlines, the SVG table and vertical metrics dropped, every code point; WOFF2, 2,006,676 bytes; `fonts.json` `noto-color-emoji`, written to `app/src/wasmJsMain/resources/fonts/`, served as `/fonts/noto-color-emoji.woff2`, same origin, so the CSP needs nothing new). It is **lazy**: `EmojiFallback.kt` listens to Compose's unresolved-glyph registry (`WebUnresolvedSymbolsRegistry`) and fetches the font the first time text lays out an emoji no loaded font has (a reaction, the emoji picker opening, an emoji in a page), registers it with the font resolver and has the waiting text laid out again; a failed fetch is retried with the next new emoji. The service worker does not precache it (`lazyFiles`) but caches it on first use. Compose's own glyph-fallback download from fonts.gstatic.com is **off** (`ComposeViewportConfiguration.fontFallbackUrl = null`): the CSP blocked it (it failed and retried), and the app makes no request outside its server. Other scripts without a bundled font (CJK, say) draw empty boxes on the web.
- **System fonts:** desktop lists Skia's font manager's families and loads one by name (`SystemFont`); web and Android report not supported.
- **Seam for the UI:** `FontThemeBackend` (`DeviceFontThemeBackend`): presets, families, `current`, `familiesFor(role)`, `isBundled`, `isFallback`, `applyPreset`, `setFont(role, choice)` (resets that role's weights), `setWeight`, `apply(selection)`, `systemFonts`, `weightRange`; `previewThemeFonts(selection | preset)` for previews; `PreviewFacesLoaded(faces)` per picker card; `customTheme` / `saveCustomTheme` (the one custom theme, see "Built: font theme UI"). The TEMPORARY debug palette commands are gone (replaced by "Appearance: Choose font theme" and "Appearance: Create / Edit custom font theme").
- **Follows the account** (the user's decision, 2026-11-25; built): chosen once, the same on every device of a signed-in account.
  - **Where:** `user_preferences` in `accounts.db` (schema 10) through `GET`/`PATCH /api/v1/me/preferences` (§8.2, built), keys `font.theme` (the synced form below) and `font.chosen` (`true`). App: `AccountFontThemeBackend` under `FontThemeBackend` (the UI doesn't change); `HikiApp` provides it as `LocalFontThemeBackend` and calls `useAccount` with the open workspace's account.
  - **Which account:** the account of the open workspace, when it is signed in (or remembered, signed out). Switching workspaces to another account applies that account's theme at once. Local use ("This computer only", a server without accounts) keeps the per-device `ui.fontTheme`.
  - **Cache:** per device and account in the settings store (`account/<accountKey>/font.theme`, `font.localFonts`, `font.chosen`, `preferences.pending`, `preferences.synced`), so the app starts offline in the account's theme, then syncs.
  - **Changes and conflicts:** a change applies at once, is queued and sent; offline it waits and goes with the next sync (opening the account again, its status changing, e.g. back online, or the next change). The server keeps the **last write it receives**, per key; a device with nothing queued takes the server's value on each sync. There is no live push yet: another device sees a change when it next syncs (proposal: a socket notice `me.preferencesChanged` as §8.2 planned).
  - **What syncs:** the preset id; or a custom theme with **system fonts' names left out**. A role set to an installed system font (desktop "Installed fonts…") is uploaded as `system:` with no name; the name stays in this device's `font.localFonts`. Every other part (bundled fonts of the other roles, all weights) syncs. On another device that role uses *that* device's own system font for the role if the user picked one there, else it falls back as the plumbing does (heading and interface to the body font, body to Google Sans Flex, code to JetBrains Mono; the row says "Not on this device"). Why: installed fonts differ per machine, and a font's name can say more about the machine than the user meant to share.
  - **Migration (first sync of an account on a device):** the account starts from this device's current theme (Classic on existing installs, Default on new ones). If the server has **no** `font.theme`, that theme is uploaded and becomes the account's (and `font.chosen` too if this device had chosen). If it **has** one, it is adopted. A theme changed on this device before that first sync is newer intent and is sent instead of adopted.
  - **The setup step:** `FontThemeBackend.needsThemeChoice()` / `markThemeChosen()`: per device without an account (`ui.fontThemeChosen`), **per account** with one (`font.chosen`): shown once per account, a second device skips it. Before an account's first sync the answer is unknown and `needsThemeChoice()` is false; `AccountFontThemeBackend.themeChoiceNeeded` (a `StateFlow`) turns true once the account is known not to have chosen.
- **Licences:** the OFL texts ship in `composeResources/files/licenses/` (JetBrains Mono's still at `font/JetBrainsMono-OFL.txt`); there is no "Open-source licences" screen yet (§2.7 lists the row), so nothing shows them in the app.

### 2.2 This server (the current account on the current server)

The page for the account the **current workspace** belongs to. It is the same page as Servers and accounts → that account (§2.4); only the breadcrumb differs. Title: the server's name ("Ontic cloud"); subtitle: "host · Hiki 0.8.2".

| Section | Rows | Source |
|---|---|---|
| **Server** | **Identity** row (72 dp): the 48 dp server avatar (image or initials, ui-login.md "Server image"), the name, the host, a trailing tag **Hosted** (or **Local** for the in-process server) | `GET /api/v1/health` (`name`, `mode`, `version`), `icon` (proposed in ui-login.md) |
| | **Version**: "Hiki 0.8.2", supporting "Up to date" (or "This app is newer: 0.8.3" / "Update the app to 0.9.0" from `opsVersion`/`minOpsVersion`) | health |
| | **Sync**: "Synced just now" (`cloud_done`), "Offline · 3 changes waiting" (`cloud_off`), "Sync stopped" (`sync_problem`, `error`); the row opens ui-sync.md's details dialog | `SyncClient.overview` |
| **Your account** | The account row: 40 dp user avatar, display name with tags (**Server admin** `primaryContainer`; **Owner of Ontic** `tertiaryContainer` when an organization Owner), supporting "@jan". Below it, when other accounts of this device are on the same server: "Also on this device: Jan (work)" as a link row to that account's page | `GET /api/v1/me`; local accounts registry |
| **Account & security** · "opens in your browser" | The approved summary rows: **Password** ("Changed 14 October"), **Two-step verification** (On/Off tag), **Recovery codes** ("7 of 10 left"), each `open_in_new` to its `/account/…` page | `GET /api/v1/me` (`passwordChangedAt`, `twoFactor`, `recoveryCodesLeft`) — built |
| **Your devices** | Sessions with "This device" (tag) first, others with a trailing **Sign out** text button; then the outlined button **Sign out of all other devices** | `GET /api/v1/sessions`, `DELETE …/{id}`, `POST …/revoke-others` — built |
| **Administration** (only when it applies) | **Server administration** (`admin_panel_settings`, `open_in_new`): `/admin` in the browser, for server admins. **Ontic** (organization, `tertiaryContainer` initials tile, chevron): the organization settings in the app (ui-admin.md "Organization scope"), for organization Owners and Admins; one row per such organization | `MeResponse.serverRole`; `GET /api/v1/orgs` (M8.6) |
| **On this device** | **Sign out** (the approved dialog, §7.4) and **Remove from this device** (destructive dialog) | built |

- **Signed out** (Sync stopped): the approved error banner under the head ("Signed out on 16 November at 09:12, from another device. You can keep editing; 3 changes wait here.", **Sign in**); Account & security and Your devices are hidden; On this device offers **Sign in** instead of Sign out.
- **Local mode** ("This computer only", desktop): title "This computer only", or **"On this computer"** as soon as another server or account is on the device (also in the switcher, the account menu and Servers and accounts; the user, 2026-11-17), subtitle "Built-in server · 127.0.0.1:18741"; sections Server (Local tag) and On this device (**Connect to a server**, **Move these pages to a server** tagged Later). No account sections.
- **Web app:** the same page for the serving server and the browser's account. Sign out ends the browser session; "Remove from this device" is hidden (the web app's local data is a cache).

### 2.3 Editing

Subtitle: "How pages behave while you write."

| Section | Setting | Control | Values (default **bold**) | Key | Store |
|---|---|---|---|---|---|
| Pages | **Default page width** · "For new pages. Change one page's width from its menu" | button group | **Standard** (720 dp text column), Wide (960 dp), Full | `editor.pageWidth` | Account |
| Typing | **Markdown shortcuts** · "# for headings, - for lists, ``` for code, ** for bold" | switch | **on** | `editor.markdownShortcuts` | Account |
| | **Smart quotes and dashes** · "Turns "…" into “…” and -- into –" | switch | **on** | `editor.smartQuotes` | Account |
| | **Close brackets and quotes** · "Typing a closing `)` or `**` moves past the one already there" | switch | **on** | `editor.autoPair` | Account |
| | **Spelling** | link row to its page, [ui-spelling.md](ui-spelling.md) | the languages or "Off" | | |
| Code blocks | **Default language** | menu field | **Plain text**, Last used, Kotlin, JavaScript, TypeScript, Python, Shell, SQL, JSON, Markdown | `code.defaultLanguage` | Account |
| | **Tab width** | button group | 2, **4**, 8 | `code.tabWidth` | Account |
| | **Line numbers** | switch | **on** | `code.lineNumbers` | Account |
| | **Wrap long lines** | switch | **off** | `code.wrap` | Account |
| Dates and times | **Date format** · the example uses today | menu field | **System** (the platform locale's medium date: "17 Nov 2026" in en-GB), "17 Nov 2026", "17 November 2026", "2026-11-17", "17.11.2026", "11/17/2026" | `format.date` | Account |
| | **Time format** | button group | **System**, 24-hour, 12-hour | `format.time` | Account |
| | **First day of the week** | button group | **System**, Monday, Sunday | `format.weekStart` | Account |

- **Spelling** has its own page: [ui-spelling.md](ui-spelling.md) "Settings".
- **Date and time formats** (built 2026-11-17) go through one formatter, `HikiDateTime` (`app/…/settings/DateTimeFormats.kt`): Date and Date & time property values, database cells, formula and type-editor values, the trash's "Deleted …", "Synced …" (footer, sync details, Settings), unsaved changes' times, the devices list, "Changed …" (password) and members' "since". Relative times ("3 days ago") turn into the date after a week. "System" follows the platform locale (Android: the system's 24-hour switch; web: `Intl`). Times stay in UTC. The app has no page history and no "Edited …" tooltips yet; **First day of the week** is not built (the picker starts on Monday).
- **Code-block defaults** apply to new code blocks only; a block's own language and wrap stay with the block.

### 2.4 Servers and accounts (desktop and Android; hidden on the web) **[revises 1-per-server]**

The approved page (ui-login.md "Settings → Servers and accounts") moved into the dialog, with **several accounts per server**.

- **Head:** "Servers and accounts", subtitle "Where this device syncs. You can add several accounts on one server.", page action **Add server** (tonal, `add`).
- **Alternatives** (switch "Accounts"):
  - **A · Grouped by server (recommended).** One section per server, in the order added. Its header is the server: a 24 dp server avatar (7 dp corners) at 16 dp, the name (14 sp medium `onSurfaceVariant`), then " · host" in the same style. Its connected list:
    - one row per account: 40 dp user avatar, headline the display name with tags (**Current** `primaryContainer` for the account of the open workspace, **Admin** for server admins, **Signed out** `errorContainer`), supporting "@jan.work · Synced 5 minutes ago" (or "Signed out · 3 changes waiting"), `chevron_right`; opens the account page (§2.2 with the breadcrumb "Servers and accounts ›");
    - then **Add account on Hiki at home** (`person_add` tile, chevron): the add-account flow (§7.2).
  - **B · One flat list.** Rows lead with the 40 dp server avatar; headline the display name; supporting "Hiki at home · @jan.work · Synced…". One **Add account…** row at the end opens a menu of servers.
- **This computer only** (desktop): a last section "On this device" with the local row ("Pages saved on this computer, not synced", chevron) as approved.
- **The account page** is §2.2 for that account. Its title is the server's name and its **subtitle names the account**: "Jan (work) · @jan.work" (on This server too, as soon as the server has more than one account on this device).
- **Removing** the last account of a server removes the server from the list (the dialog says so: "Hiki at home has no other account on this device, so it is removed too").

### 2.5 Workspace → General (approved, ui-app-identity.md §3)

Unchanged: the **Name** segmented field (saves on blur or Enter; errors inside the segment), the **Icon** group (upload, square crop, Remove/Replace, preview row), read-only for non-admins. **Local mode** (this computer's built-in server, a `sync.properties` server): editable by the owner, who is the Admin (the user's review, 2026-11-17; accounts.md "Local mode's name and icon"). Subtitle "Ontic Labs · workspace in Ontic" / "· personal workspace". Add one line to the subtitle when the device has several accounts: "· Jan on Ontic cloud".

### 2.6 Workspace → Members

The members of the current workspace (A9; the org-wide view stays in the organization settings, ui-admin.md).

- **Head:** "Members", subtitle "Ontic Labs · 5 members, 1 guest"; page action **Add people** (tonal, `person_add`; Admins only): a dialog with a username field and a role button group (Admin, Editor, Viewer), FilledTonal **Add**; unknown usernames show the error in the segment "No account @mira.x on Ontic cloud".
- **Members** section: rows with the 40 dp avatar, headline the name (+ tag **You**), supporting "@mira.k · Editor since 3 October"; trailing a **role button** (text button: role + `arrow_drop_down`) opening a vibrant menu: Admin, Editor, Viewer, each with its one-line description (A9), then a group with **Remove from Ontic Labs** (danger item). Implicit admins ("Admin via Ontic" for organization Owners/Admins, "Owner" for a personal workspace's owner) show the role as a disabled button with a tooltip ("Organization Owners are always admins"). Role changes snackbar with Undo; **Remove** confirms with the reach (`previewRoleChange`: "Mira loses access to 214 pages here").
- **Guests** section (Admins only): "Sam Reed · 3 pages, 1 editable", trailing **Remove** (text); the dialog lists the counts.
- **Not an admin:** role buttons are plain text (no button), no Add people, no Guests section.
- **Personal workspace with no members:** one row (you, Owner) and an empty-state line "Only you. Add people to share the whole workspace; share single pages from their Share button."
- Backend: `GET/POST/PATCH/DELETE /api/v1/w/{id}/members` (built M8.4b), `previewRoleChange` (built), `canAdminister`.

### 2.7 About Hiki

Rows: **Version** "Hiki 0.8.2 for Linux" (web: "Hiki 0.8.2 · served by Ontic cloud"), **Keyboard shortcuts** (Ctrl+/, opens the shortcuts sheet), **Open-source licences** (chevron), **Data on this device** "4 workspaces · 61 MB" (desktop and Android).

## 3. Search

- **What is searched:** each category's label and keywords, and each setting's headline, supporting line and keywords (e.g. Theme: "dark mode light night"; Wallpaper colours: "dynamic colour material you"; Sign out: "log out logout"). Case- and accent-insensitive substring match; several words must all match.
- **As you type** (no debounce; the lists are small):
  - **the sidebar filters**: categories whose label matches, or that contain a matching setting, stay; others hide; empty groups hide;
  - **matching settings show under their category** (alternative A, recommended): indented result items, 40 dp, `rail item` tone, connected to the category item, label 14 sp regular at the 48 dp label edge, the matched characters in 600 weight; at most 5 per category, then "3 more" (opens the page);
  - **the pane** keeps the open page if it has matches, else shows the first matching page;
  - **on the page**, matching rows are **highlighted**: their surface becomes `tertiaryContainer` with `onTertiaryContainer` content (colour animated with `fastEffectsSpec`), and the matched characters in the headline are 600 weight. Other rows stay as they are (nothing is hidden on the page).
- **Choosing a result** (click, or Enter on the field = the first result): opens its page, scrolls the row to the centre (`defaultSpatialSpec`) and **pulses** it once (the state layer at 16 % for 600 ms, then fades with `fastEffectsSpec`); focus moves to the row's control. Choosing a category opens it with all its matches highlighted.
- **Keyboard:** Ctrl+F (or `/`) focuses the field; ↓ from the field moves into the results; Enter opens; Escape closes the dialog (one press, the rule of every dialog). The clear button empties the field and returns focus to it.
- **No match:** the sidebar shows "No settings match “xyz”." (14 sp `onSurfaceVariant`, 24 × 16 dp padding); the pane keeps the open page without highlights.
- **Alternative B** (switch "Search results"): the sidebar only filters categories, and the pane shows a **results page** instead: title "Results for “spell”", one section per page ("Editing ›", a link), with the matching rows as live controls. Recommendation: **A**, because the user asked for the match highlighted on the page, and A keeps every setting in one place.
- **Phone:** the search field sits under the list's title; results appear as indented items under their category in the list; choosing one opens the page as above.
- **Clearing** the search keeps the page that is open.

## 4. Phone (compact): the list first, then the page

- **List screen** (full-screen dialog on `surface`):
  - top bar 64 dp with the `close` icon button at the start (its glyph on the 16 dp edge);
  - the title "Settings" (headlineLarge via `appTitle`, §2.1.1; a 40 dp line box), 16 dp below the bar, on the content edge (16 dp margin + 16 dp), the small app title (headlineMedium via `appTitleSmall`);
  - the search field (48 dp) with 16 dp side margins, 16 dp below the title;
  - the groups as in the sidebar, 16 dp side margins, items `surfaceContainer`; the selected-state isn't shown (nothing is open).
- **Page screen:** top bar with the `arrow_back` icon button (back to the list); when the page scrolls under it, the bar fills with `surfaceContainer` and shows the page title (`titleLarge`, 22/28) — the M3 small top app bar behaviour. Then the page head (title 28/36: headlineMedium's size in the interface font, §2.1.1), and the sections with 16 dp side margins; rows `surfaceContainer`; button groups below their headlines, full width.
- **Motion:** list → page slides with the shared axis X (`defaultSpatialSpec`, 30 dp shift and fade), back reverses. System back and the predictive back gesture go back to the list, then close.
- **Medium windows** keep two panes (sidebar 280 dp) while the dialog is ≥ 760 dp wide, else this flow.

## 5. Workspace switcher with several servers and accounts **[revises D5]**

**Desktop and Android only.** The web app keeps the approved switcher (ui-app-identity.md §2) for its one server and account, without **Add server…**.

The hierarchy is **server → account → personal / organization workspaces**. Whatever the alternative, the **current account's workspaces come first, one click away, exactly as approved**; other accounts are one step further. The menu is the vibrant `HikiMenu` (geometry of ui-app-identity.md §2: groups 2 dp apart, 8/16 dp corners, 44 dp items, 24 dp leading slots, max 280 dp unless noted).

**Mockup content:** "Hiki at home" (hiki.home.arpa) with the accounts **Jan** (@jan: Jan's notes, Family; server admin) and **Jan (work)** (@jan.work: Work notes); "Ontic cloud" (cloud.onticlabs.io) with **Jan** (@jan: Scratchpad; organization Ontic: Ontic Labs, Engineering, Research).

### Alternative A · Current account first, other accounts as submenus (recommended)

1. The current account's groups as approved: **Personal**; one group per **organization** (with "Browse Ontic workspaces"); **Shared with me**.
2. **One group per server**, labelled with the server's name; the current server first, then in the order added. Its items are the server's accounts on this device:
   - the **current account**: 24 dp user avatar, the display name, hint "@jan", trailing `check` (not the filled selected style: the selected workspace above keeps that);
   - **other accounts**: avatar, name, hint "@jan.work", trailing `arrow_right`; they open a **cascading submenu** (approved behaviour: beside the item, top-aligned, 4 dp gap, hover or click, flips left, over the parent on phones) holding that account's Personal, organization and Shared with me groups;
   - a **signed-out** account shows `sync_problem` in `error` before the arrow; its submenu starts with "Sync stopped · Signed out" and **Sign in again**, and its workspaces stay listed (offline editing works).
3. **Actions:** **Workspace settings**, **New workspace…** (owner: you on this account, or one of its organizations), **Add account or server** (`person_add`, `arrow_right`) → submenu: a group "Add an account on" with each server (20 dp server avatar), then **Add server…**.

Why: the everyday case (switching inside one account) stays exactly as approved; other accounts cost one hover; the menu height grows by one item per account, not by every workspace of every account.

### Alternative B · All accounts in one menu, expandable

- One group per **account**, the server's name as the label of its first account's group.
- Each group starts with the **account item** (avatar, name, hint "@jan.work", trailing `expand_more`/`expand_less`). Choosing it expands or collapses the account **in place** (the group grows with `fastSpatialSpec`; the menu stays open); expanded, the group lists the account's workspaces with inner labels ("Personal", "Ontic", 12 sp, as section labels).
- The current account is expanded when the menu opens; others remember their state per device.
- Actions as in A.
- Cost: not a standard menu pattern (expandable items); long when several accounts are expanded; but everything is reachable without submenus, which suits touch.

### Alternative C · Accounts column and workspace list

- A **two-column surface** of 360 dp: on the left a 64 dp column (`tertiaryContainer` darkened by the 8 % state colour) with, per server, a 24 dp server avatar as a non-interactive separator (tooltip: the server's name) and its accounts as 40 dp user avatars carrying a 16 dp server badge; the chosen account has a 4 dp `tertiary` indicator pill at the column's edge; at the bottom a 40 dp `add` button (Add account or server).
- On the right, the chosen account's groups with a first label "Jan (work) · Hiki at home". Hovering or focusing an avatar switches the right column (no click needed); choosing a workspace opens it.
- Cost: a new component; identical-looking avatars for the same person need the server badges; too wide for a 320 dp phone column. Like Discord's server rail; scales best to many accounts.

**Recommendation: A.** It is the approved menu plus one group per server and the approved cascading submenu; no new component, calm with 1–4 accounts (the realistic range), and the hierarchy reads server → account → workspaces.

### Shared behaviour (all alternatives)

- **Choosing a workspace of another account** switches the active account: the app opens that workspace's local database (A27) under that account's session, the header shows the workspace, the footer shows the account (§6). The previous account keeps syncing in the background (its socket stays open while the app runs, A27 "one socket per account").
- **Choosing another account itself** (account menu, or Settings) opens that account's last workspace on this device, else its first personal workspace.
- **The same workspace reachable from two accounts** (e.g. Family shared with Jan and with Jan (work)) appears under each account; each has its own local replica and its own access.
- **Keyboard:** as approved; → opens a submenu (A), Enter or Space expands (B), ↑/↓ move between avatars and Tab into the list (C).
- **Collapsed rail:** the switcher opens beside the rail, top-aligned with the icon, as approved.

## 6. Sidebar header and footer with several accounts **[revises D5]**

- **Header:** unchanged (workspace icon and name; the switcher). The header never names the account.
- **Footer user row** (approved plain row): line 1 the **active account's** display name ("Jan (work)"), avatar of that account. Line 2 alternatives (switch "User row"):
  - **A · "Organization · server" (recommended):** "Ontic · Ontic cloud", "Personal · Hiki at home". Shown only when the device has accounts on more than one server **or** more than one account on this server; otherwise the approved "Ontic" / "Personal". Ellipsizes the organization first, then the server.
  - **B · A server badge on the avatar:** a 16 dp server avatar (5 dp corners, 2 dp ring in the rail's colour) at the avatar's bottom end; line 2 stays the approved organization. Cost: small images that must be told apart.
- **Accessible label:** "Jan (work), Personal on Hiki at home. Account menu".
- **Account menu** (approved, with the active account): the status group's label is "@jan.work on Hiki at home"; **Account & security** opens that account's `/account`; **Switch account or server** (`switch_account`) now lists **accounts grouped by server**:
  - one group per server, labelled with its name: each account (24 dp avatar, name, hint "@user", the active one checked, signed-out ones with `sync_problem`), then **Add account…** (`person_add`) for that server;
  - **This computer only** (desktop);
  - **Add server…**.
  - Choosing an account opens its last workspace.
- **Sign out** signs out **the active account only** (§7.4).
- **Web app:** the approved footer and account menu; "Switch account or server" is hidden.

## 7. Adding and removing accounts **[revises 1-per-server]**

### 7.1 Add server (approved, ui-login.md §4)

Unchanged. From Settings or the menus it is a dialog over the Settings dialog (or the app). The server identity and sign-in steps are the approved ones. Its "You're already connected to Hiki at home" error now offers **Add another account** (text button) besides "Open settings".

### 7.2 Add account on a server

- **From:** Servers and accounts ("Add account on Hiki at home"), the account menu's submenu ("Add account…" under a server), the switcher's "Add account or server" (A, B: actions; C: the `add` button).
- **Dialog** (basic dialog, 28 dp corners, max 440 dp; FilledTonal confirm, Text others):
  1. **Start:** the server identity (48 dp avatar, overline "Adding an account on", name, host); title "Add an account"; text "Sign in with the other account on Hiki at home's page. If your browser is still signed in as Jan, choose “Use another account” there." Actions: Cancel · **Continue in browser** (`open_in_new`).
  2. **Waiting for your browser…** (the approved state: 48 dp circular indicator; "Sign in on the page that opened, then approve jan-thinkpad."; Cancel · Open browser again).
  3. **Done:** the dialog closes; the new account's first workspace opens; snackbar "Added Jan (work) on Hiki at home".
  - **Already on this device:** "Jan (@jan) is already on this device. Sign in with a different account." (`errorContainer` banner) with **Try again** · Cancel.
  - Cancelled / timed out: the approved states.
- **Browser side:** `/login/app?…&prompt=select_account` makes the approval page show the account in the browser with "Use another account" prominent (the approved page already has "Use another account"); `login_hint` is not sent.
- **Web app:** absent.

### 7.3 Telling accounts apart

- Accounts are named by their **display name** on their server; the **server** groups them, and "@username" is the hint wherever several accounts appear.
- When two accounts on **one** server share a display name, the app adds the username in the footer's line 1: "Jan · @jan.work".

### 7.4 Sign out and remove

- **Sign out** (approved dialog) names the account when the server has several on this device: "Sign out of Hiki at home as @jan.work?"; the checkbox "Also remove this account's pages from this device". After signing out, if the device has **another signed-in account**, the app opens that account's last workspace and shows the snackbar "Signed out of Jan (work)"; only when no signed-in account is left does it show the approved sign-in card.
- **Select account or server** (the user, 2026-11-18): when the open account is signed out (also at start; nothing switches silently) and the device has another signed-in account or workspaces of its own, a chooser shows instead of the sign-in card: every account on this device (server avatar, name, "host · @username"; signed-out ones tagged "Signed out" with a trailing delete that removes them from this device after the Settings confirmation, moving on to a signed-in account or this computer when it was the open one), "This computer" / "This phone", and "Add server". A signed-out row opens its sign-in card, whose back arrow ("All accounts") returns to the chooser. With nothing else to choose, the sign-in card shows as before.
- **Remove from this device** removes that account's local workspaces and its token; the server stays while it has other accounts here.

## 8. Backend and storage

### 8.1 Where each setting lives (recommendation)

- **Appearance → per device.** Screens, wallpapers and lighting differ per device (a dark laptop, a light phone); M3 platforms keep these locally. Already the rule for the rail width and `ui.colorStyle`. **Except the font theme** (`font.*`, §2.1.1): recommended synced per account, since it's chosen once at setup and is taste rather than screen; the G-SET1 allowlist gains `font.*`.
- **Editing and Dates → synced per account.** Writing habits travel with the person: Markdown shortcuts, smart quotes, code defaults and date formats should be the same on every device of that account. **Spelling** (§8.2a): the user's words, turned-off rules and languages are synced; the switches for spelling, grammar and the keyboard's autocorrect stay per device.
- **Workspace pages → server**, per workspace (name, icon, members), as built.
- **Build order:** build every setting now behind one app seam `AppSettings` (`StateFlow<SettingsSnapshot>`, `set(key, value)`), each key declared with its `scope = Device | Account`. Until the server endpoint exists, **Account keys are stored per device** under `account/<accountKey>/…` (so two accounts on one device already differ) — TEMPORARY. When the endpoint lands, Account keys sync and the local copy becomes a cache.

### 8.2 The proposed endpoint (gap **G-SET1**, for accounts.md)

**Built 2026-11-25 (for the font theme), differing from the proposal below:** `GET`/`PATCH /api/v1/me/preferences` → `PreferencesResponse {values: {key: string}, version}` (values are strings; `version` = the latest `updated_at`, informational); `PATCH {set, remove}` has **no `ifVersion`**: the server applies changes in arrival order, last write wins per key (an offline device's queued change is newer intent). The allowlist is explicit: `font.theme`, `font.chosen`, and Editing's keys of today (`editor.pageWidth`, `editor.smartQuotes`, `editor.inlineMenus`, `editor.autoPair`, `code.tabWidth`, `code.ligatures`, `format.date`, `format.time`; spell check has its own, §8.2a), so a new key needs a server update. Values ≤ 256 UTF-8 bytes, no control characters; ≤ 64 keys per change; 400 `unknownPreference`, `preferenceTooLarge`, `invalidPreference`, `tooManyPreferences`. Signed-in users only, always about themselves (agents, link sessions: refused; no parameter names a user); `PATCH` needs JSON and counts against the access-command limit. Storage `user_preferences(user_id, key, value, updated_at)`, **accounts.db schema 10**. No socket notice yet. Editing's settings still use their TEMPORARY per-device copy; moving them onto this endpoint is a follow-up.

- `GET /api/v1/me/preferences` → `PreferencesResponse {values: {key: JsonPrimitive}, version: Long}` with an `ETag`;
- `PATCH /api/v1/me/preferences` `{set: {key: value}, remove: [key], ifVersion}` → the new `PreferencesResponse`; 409 `versionConflict` → the app refetches, re-applies its pending keys (last writer wins per key), retries;
- keys are validated against a server-side allowlist (`editor.*`, `code.*`, `format.*`, `font.*`), values ≤ 256 bytes, at most 64 keys;
- storage: `accounts.db` table `user_preferences(user_id, key, value, updated_at)` (schema version 2);
- change notice: socket event `me.preferencesChanged {version}` (A27), so other devices refetch;
- offline: the app keeps pending changes locally and sends them on reconnect (offline is first-class).

### 8.2a Words, rules and languages of the spell checker (built 2026-12-25)

Settings → Spelling's "Your words", "Rules turned off" and "Languages" (with variants, removed languages and "Detect new languages") follow the account.

- **Design:** every word, rule and language is an entry of its own with the time of its last change (`changedAt`), and a removed one stays as an entry that says so. The server keeps the latest change of each entry. Additions on two devices are therefore different entries and never replace each other, an old addition can't undo a later removal, and a device may send a change late or twice (when an answer was lost).
- **Time:** the device's clock, but always later than the change it replaces, so a slow clock can still change what the device has seen. Only for changes to the *same* entry made while both devices were offline do wrong clocks decide wrongly. Entries nobody decided on just now have the time 1 and lose to every decision: what a device stored before its first sync, the device's own languages (which become entries with the first change), and a language found on a page.
- **API:** `GET`/`PATCH /api/v1/me/spelling`, `SpellingResponse {entries}`, `SpellingPatch {changes}` (`core/…/accounts/SpellingWire.kt`); the answer to a change is the whole set. Its own route, so the preferences' allowlist, 256-byte values and answers stay as they are and older apps never see the entries. Same access as §8.2: signed-in users, only about themselves.
- **Storage:** rows of `user_preferences` with keys `spelling/<kind>/<name>` and `changedAt` in `updated_at`; no new schema. Not served by `/me/preferences` and not part of its version. Never logged or audited; deleted with the account.
- **Limits:** 2,000 words, 200 rules, 100 languages and 100 variants; a word 100 characters, a rule's name 200, its message 500 (the app shortens it); 200 changes per request (400 `tooManySpellingChanges`). The server leaves out what it can't keep and stores the rest. The app keeps such words on the device and sends them once there is room. Of removed entries the newest 1,000 of each kind are remembered.
- **App:** `SpellingEntries` (the store on the device, under `account/<account>/spelling.entries`, also for local use) and `SpellingSync`. A change applies at once and is pending until the server has it; everything not pending is replaced by the server's answer. It syncs when a workspace opens, when the account is back online, and after each change; there is no notice of another device's change in between. An older server (404) is treated like being offline.
- **Per device:** the three switches, downloads on the web and the answers to the download question. A language from another device that this browser hasn't downloaded leads to the normal question.

### 8.3 Several accounts per server on one device **[revises 1-per-server]** (gap **G-SET2**, for accounts.md A36)

- **Local databases:** key them by account, not by server: `client-<accountKey>-<workspaceId>.db`, where `accountKey` is random per (server, user) on this device. Existing `client-<serverKey>-<workspaceId>.db` files are renamed to the first account's key at start (the account registry knows which user each `serverKey` belongs to).
- **Accounts registry** (settings store): `AccountEntry(accountKey, serverKey, userId, username, displayName, addedAt, lastWorkspaceId)`; servers stay `ServerEntry(serverKey, origin, name, iconHash)`. Tokens per `accountKey` (Keystore / `0600` file).
- **Sign-in:** the "another account is refused and its new session logged out" rule becomes: refused only when that user **is already on this device** for this server (`AlreadyOnThisDevice`); a sign-in again for a signed-out account must still be the same user (`DifferentAccount`, approved).
- **Sockets:** one per account (`SyncSocketHub` keyed by `accountKey`); a server sees one socket per session, as today.
- **`AccountBackend` changes:** `servers: StateFlow<List<ServerSummary>>` gains `accounts: List<AccountSummary(accountKey, displayName, username, status, isCurrent)>`; `switcher` sections become `SwitcherSection(server, account, personal, organizations, sharedWithMe)` (one per account); `beginAddAccount(serverKey)`; `signOut(accountKey, removeLocalData)`, `removeAccount(accountKey)`; `openWorkspace(accountKey, id)`; `switchAccount(accountKey)`.
- **Web app:** unchanged (one server, one cookie session).

### 8.4 What each page reads (all built unless noted)

| Page | Needs | Source |
|---|---|---|
| Appearance, Editing | the settings | `AppSettings` (new, app-side); `ui.colorStyle` and rail width exist |
| This server | server identity, version, mode; image | `GET /api/v1/health`; `icon` (proposed in ui-login.md) |
| | account, security summary | `GET /api/v1/me` |
| | devices | `GET/DELETE /api/v1/sessions…` |
| | organizations I administer | `GET /api/v1/orgs` (M8.6; hide the row until then) |
| Servers and accounts | servers, accounts, sync state | `AccountBackend.servers` (+ accounts, G-SET2) |
| Workspace General | name, icon | `PATCH /api/v1/w/{id}`, `PUT/DELETE …/icon` |
| Members | members, guests, roles, preview | `/api/v1/w/{id}/members`, `previewRoleChange` |
| About | app version; local data size | app build info; the local database files |

## 9. Accessibility and keyboard

- The dialog is `role="dialog"`, `aria-modal`, labelled "Settings"; focus starts in the search field on desktop, on the first category on phones; focus is trapped and returns to the opener on close.
- Sidebar items: `aria-current="page"` on the open one; result items announce "Spell check, in Editing".
- Every row with a control is one focus stop (the control); Space toggles switches, ←/→ move in button groups and sliders.
- Escape closes the topmost layer in one press (menu, nested dialog, then Settings).

## Open questions (with recommendations)

1. **Switcher layout:** A (current account first, other accounts as submenus), B (all accounts expandable in one menu) or C (accounts column + workspace list)? **Recommendation: A**: the approved menu plus one group per server; other accounts one hover away.
2. **Footer line 2:** A ("Ontic · Ontic cloud", only when there are several accounts or servers) or B (a server badge on the avatar)? **Recommendation: A**: words over a second tiny image.
3. **Where settings live:** Appearance per device; Editing and Dates synced per account (built per device first, TEMPORARY, until `GET/PATCH /api/v1/me/preferences`); spell check per device (since 2026-12-25 its words, rules and languages are synced, §8.2a). **Recommendation: as written.**
4. **Close button:** A (top-end corner of the pane) or B (sidebar header)? **Recommendation: A.**
5. **Search results:** A (matching settings under their category in the sidebar, highlighted on the page) or B (a results page in the pane)? **Recommendation: A.**
6. **Accounts in Servers and accounts:** A (grouped by server, "Add account on …" per server) or B (one flat list)? **Recommendation: A**, the same server → account hierarchy as the switcher.
7. **After signing out of one of several accounts:** open another signed-in account's last workspace (snackbar), or show the sign-in card for the signed-out one? **Recommendation: open the other account**; the sign-in card only when no signed-in account is left.
8. **Accent colour:** offer the six seeds (Hiki, Blue, Teal, Green, Amber, Rose) on every platform, or only the baseline plus wallpaper colours on Android? **Recommendation: the six seeds**, generated with the M3 colour utilities (tonal spot), "Hiki" default so nothing approved changes.
9. **Font theme** (§2.1.1 "Open"): setup as a dialog on the first open of each account (B, recommended) or a step in first run (A); synced per account (recommended) or per device; the login's full slide between steps (recommended) or shared axis X.

## Smaller proposals (no answer needed unless you disagree)

- The server's sidebar item is labelled with the server's name (like the workspace group), with a 20 dp server avatar at the icon's size.
- This server and Servers and accounts → an account are one page (one implementation).
- Settings rows carry no leading icons; only link rows keep the approved 40 dp tiles.
- Every change applies immediately; no Save buttons; snackbars only where the effect isn't visible.
- The pane's corners are 20 dp (concentric with the dialog's 28 dp at 8 dp), 28 dp in the full-screen variants.
- Text size scales the content, not the chrome; Interface scale scales both; Compact density never shrinks touch targets below 48 dp.

## Built: Interface scale (2026-11-25)

- `DevicePreferences.interfaceScale` (`ui.interfaceScale`, the percentage; `InterfaceScale.steps`), applied by `HikiTheme(interfaceScale)` through `ProvideInterfaceScale`; the page's Text size through `ProvideTextSize` on top.
- Settings → Appearance → Text and layout: Text size preview, Text size, Interface scale preview, Interface scale (one group of four segments).
- `ShellShortcut.InterfaceScaleUp/Down/Reset` (desktop window hook, AWT on Wayland too), `ShellShortcuts.registerInterfaceScale` ahead of the overlay; palette scope **Appearance**.
- Tests: `InterfaceScaleTest` (density × scale, Text size on top, the menu applies at once), `SettingsModelTest`, `ShellShortcutsTest`.

## Mockup-only behaviour

- Snackbars that stand in for navigation ("Would open …"); the add-account browser step is simulated.
- The accent palettes are approximations of the M3 tonal spot schemes for each seed.
- HTML menus approximate `HikiMenu`; the Compose component is the source of truth (ui-properties.md "Row menu").
- Every switch in the mockup bar.

## Built (app side, 2026-11-17)

In `app/…/settings/` (the dialog, pages, catalog, preferences), with small hooks in `HikiApp`, `AccountsRoot`,
`PageContent`, the editor and `identity/` (the approved Servers and accounts, server and General pages, now `internal`).
Tests: `SettingsModelTest`, `SettingsUiTest`, `EditorSettingsUiTest`, `SettingsScreenshotTest`
(build/settings-screenshots/), `SettingsLayoutTest` (build/settings-layout.md, measured against this document and
ui-admin.md).

Built as written: the sizes and window classes, the 28/20 dp corners, the close button in the pane, the sidebar without a
footer, the 720 dp page column, the 16 dp start edge, search alternative A (results under their category, the pane
follows, matching rows `tertiaryContainer`, scroll to the centre and pulse), the phone list and page screens with
predictive back (Android 13+: `OnBackInvokedDispatcher`, progress on 14+), This server as one page, Members (M8.4b API),
the storage keys, and the per-account Editing keys (TEMPORARY local, `account/<serverKey>:<username>/…`).

Differences, for review:

- **Not built (no clean support yet):**
  - Accent colour and Contrast: Compose has no public seed or contrast schemes, so they need the M3 colour utilities (a new dependency).
  - Density, and the theme cross-fade.
  - Turning Markdown shortcuts off: Markdown is the storage format.
  - Spelling languages.
  - Code blocks' Default language, Line numbers and Wrap: code blocks have no highlighting, line numbers or no-wrap yet.
  - First day of the week (the date picker starts on Monday).
  - About's rows: the app has no version constant.
  - Members: the `previewRoleChange` reach in Remove, and removing guests.
  - ~~Organization rows in Administration (M8.6).~~ Built in M8.6, different: each administered organization's row
    (initials on `tertiaryContainer`, "Organization · <role> · members, workspaces, settings") opens the organization
    scope of the admin frame (`/admin/o/{id}`) in the browser with `open_in_new`, instead of in-app screens with a
    chevron (the M8.6 brief allowed "opening the admin frame"). Members shows "Admin via <organization>" as a disabled
    role button with a tooltip.
  - **Organization workspaces' Add people (2026-11-17, TEMPORARY-for-review, no mockup):** under the role, a note
    "People outside <organization> join this workspace as guests: they see its name, not its other workspaces or
    people. Owners and Admins can make them members on <organization>'s People page." (2026-12-01: the checkbox
    "Also add to <organization> as a member" is gone; one server is one organization, and Make member / Add people on
    the People page does it). Such guests are listed with the members, "@gus · Editor · Guest"; the refusal reads
    "This organization doesn't allow guests. Add them to the organization first". A guest of the organization gets no
    Members page (404).

  - "/" to focus search, and the matched characters in 600 weight on the page (they show only in the sidebar results).
- **Different:**
  - Spelling is a page of its own ([ui-spelling.md](ui-spelling.md)), with "Keyboard autocorrect" (Android, iOS); without a
    checker only that switch is left, in Editing → Keyboard.
  - Text size scales only the page (the editor).
  - Page width applies to every page: there is no per-page width yet.
  - Two extra rows: "Slash and link menus" and code "Ligatures".
  - The theme buttons have no icons: the symbol sets lack `brightness_auto`, `light_mode` and `dark_mode`.
  - Selected sidebar icons stay outlined: the symbol sets have no filled variants.
  - The Sync row shows the status but doesn't open the details dialog.
  - On the server page, matching rows highlight as a tint over their group.

### After the user's review (2026-11-17)

- **Sidebar width** removed (Appearance, search); the rail is resized by dragging, as before.
- **Text size preview**: its own first segment above the buttons, one tone up, 16 dp inset, the sample centred
  (`SettingsLayoutTest` measures it: the segment as wide as the 720 dp column, 16 dp above and below the sample, the
  sample's left and right gaps equal, 2 dp to the Text size row).
- **Close brackets and quotes** (`editor.autoPair`, on): `editor/AutoPairs.kt` through `blockInputTransformation`. Three backtick taps give exactly ```` ``` ```` (the first pairs, the second types over the auto-closer, the third follows a backtick and never pairs), so ```` ``` ```` + Enter makes a code block (`AutoPairsTest`, `CodeBlockHeaderUiTest`, checked 2026-11-20).
  `(` `[` `{` pair before the end, whitespace or closing punctuation; `"` pairs where it stays straight (smart quotes
  off, or inside inline code and code blocks); `` ` `` pairs outside code blocks (fences type as before); a quote or
  backtick only when it opens (not after a letter, digit or the same character, not with an odd count before it on
  the line); never after `\`. The same closer after the caret is typed over while the text stays balanced; Backspace
  in an empty pair deletes both; the second `[` of `[[` and the `=` of `{=` take the closer away again, so the page
  picker and the formula field open as before. Nothing pairs while an inline menu is open.
  **Closing markers** (2026-11-17): typing `*`, `_`, `~` or `` ` `` right before (or inside) the closing marker of a
  run the inline parser recognises there (italic, bold, strikethrough, inline code; `***x***` too) moves past one
  marker character instead of doubling it, so typing `**` at the end of `**bold**` steps out. Not in code blocks,
  after `\`, inside code, links or formulas, or before a marker that closes nothing. Only the caret moves (no undo
  step), as with a formatting shortcut at the end of its run.
- **Date format** (`format.date`: System, "17 Nov 2026", "17 November 2026", "2026-11-17", "17.11.2026",
  "11/17/2026") and **Time format** (`format.time`: System, 24-hour, 12-hour), per account (TEMPORARY local like the
  other Editing keys), applied through `HikiDateTime` (see §2.3).
- **Workspace → General** is editable in local mode (§2.5).
- **The built-in server's name** is "On this computer" next to other servers or accounts (`embeddedServerLabel`), and the account menu offers **Switch account or server** whenever another server or account exists (also on this computer's workspace); "Connect to a server…" only when nothing else does.
