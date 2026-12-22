# Sign-in, setup and accounts in the app: UI spec

> Status: **approved by the user 2026-11-16** ("this has my green light"; the phone bottom column was the last fix, verified). Revision 11. **Reference HTML: `Protiki/login/login.html`** (with `login.css`, `login.js`), a frozen copy of the approved mockup; `mockups/login.html` may keep changing. Where this document and the HTML disagree, this document wins.
>
> **Mockup:** `mockups/login.html` (with `login.css`, `login.js`), served on 18733. The bar at the top switches:
> - screen and state;
> - width (desktop or phone) and theme;
> - "Opened from" (Add server from first run or from Settings; a context, not an alternative);
> - "Mark script enhancements", which outlines what the served pages' one script adds.
>
> Once approved, a frozen copy goes to `Protiki/login/` and this document becomes the contract; where it and the HTML disagree, this document wins.
>
> **Backend:** [accounts.md](accounts.md) A1–A7, A12, A31 (re-authentication), A33 (backups on by default), A36 (local and hosted modes, app sign-in), §11.3 (routes). **Visual language:** [ui-admin.md](ui-admin.md).

**Decided in the first review (the user, 2026-11-16):**

1. **No supporting text under fields.** Only an error shows under a field, as one short line. Guidance moves into one intro line per group, or into a trailing info icon with a tooltip.
2. **Repeat password everywhere** a new password is set: setup, invite, sign-up, reset and change password.
3. **The login pages may run the same single first-party script as `/admin`.** It is served by the server and allowed by hash, and every form still works without it.
4. **Segmented groups:** fields and options sit in connected groups, as everywhere else in Hiki.
5. **"A login page for the app that names the server"**: both readings were mocked; the fourth review chose the browser flow with the server identity on every step.

**Decided in the second review (the user, 2026-11-16):**

6. **One start edge for all text** (title, intro, group headers, intro lines, the text inside fields and rows). See "Page layout".
7. **Split layout on wide windows:** the server and the heading on one side, the fields on the other.
8. ~~**The card is back**~~ superseded in the third review (below).

**Decided in the third review (the user, 2026-11-16):**

9. ~~**Two full-height panes**~~ superseded in the fourth review (below).
10. **Motion:** fields and rows enter like the search results; reduced motion respected. The step transition was revised in the fourth review.
11. **Error banners** use `errorContainer`/`onErrorContainer`.
12. **No "opened at another address" state in setup:** the server refuses other Host headers, so it can never show.
13. **Field indicator:** the full-width line is wrong inside segments; options were mocked (decided in the fourth review).

**Decided in the fourth review (the user, 2026-11-16):**

14. **Field indicator (a)**, and **sign-in through the browser**. The other indicator options, the in-app sign-in and its notes are removed.
15. **"Yes to all"** on the earlier recommendations: summary rows, circular progress, the Sync stopped banner, `http://` on private addresses only, the session-ended reason, first run as rows.
16. **One fixed-width card, centred, split into two connected zones**: no full-window panes, no big primary colour. See "Page layout".
17. **Steps slide fully:** the current step slides out to the left, the next one slides in from the right. See "Motion".

**Decided in the fifth review (the user, 2026-11-16):**

18. **Left zone:** the server identity stays at the top; only the step, title and intro block is centred (in the space below the identity).
19. **Card height:** it animates straight from the old to the new height; the outgoing step is out of flow (fixes the brief jump to a taller card).
20. **Phone:** no card and no zones, one plain page, top-down: identity row, then the header block, then the form and the actions. The field groups stay segmented.
21. **Phone step motion:** the identity stays; the step content slides as one unit over the screen width (the shared axis X is behind a switch for comparison).

**Decided in the sixth review (the user, 2026-11-16):**

22. **Desktop left zone:** the header block is centred on the zone's full height; the server identity is out of the flow (at the bottom since the seventh review).

**Decided in the seventh review (the user, 2026-11-16):**

23. **The server identity goes below the content, everywhere:**
    - at the bottom of the left zone on desktop (Bottom is fixed; the switch is gone);
    - below the card on medium widths;
    - at the end of the page, after the form and actions, on phones.
    - This applies to every page and state, including the app's full-window Add server.
24. **The switch's check icon** is centred exactly in its handle (M3 switch: 24 dp handle when selected, 16 dp icon).
25. **Server image:** an uploaded image can replace the initials wherever the server identity appears; it is uploaded in setup step 3 (see "Server image").

**Decided after the eighth review (the user, 2026-11-16):**

26. **Right zone motion:** the search entrance on every step (see "Motion").
27. **The server container is on phones only** (final): one lone segment; desktop and medium keep the plain identity of the approved version. The On/Off switch is gone.
28. **Phone: a pinned bottom column** holds the server container and, below it, the step's action row; it is always visible and never scrolls. Only the content above it scrolls. It stays above the on-screen keyboard and is never hidden.

## Delivery

- **Served pages** (setup, sign-in, 2FA, re-authentication, invite, sign-up, reset, `/account`, `/login/app`) are HTML rendered by the server, like `/admin` (A31). They look exactly like the app: Material 3 Expressive, Inter, the app's colour tokens in light and dark (`prefers-color-scheme`), the same components as ui-admin.md.
- **App screens** (first run, Add server, Settings → Servers and accounts, the signed-out state) are Compose. The mockup draws them in HTML.
- **Fonts and icons** on served pages are self-hosted (Inter, JetBrains Mono, a Material Symbols subset), never from a CDN.

### Script (decided)

The served pages load **one first-party script**, the same file as `/admin`, served by the server and allowed by hash in the CSP (`script-src 'sha256-…'`). It only **enhances**: every page is a plain `<form method="post">` with a CSRF token, one step per page, and works with the script blocked.

**What works without the script:**

- floating labels (CSS `:placeholder-shown`);
- switches and checkboxes (native inputs). **The switch** follows M3: track 52 × 32 dp; handle 16 dp unselected, 24 dp selected, 28 dp pressed; the check icon 16 dp, **centred in the handle** in every state. It moves with the handle (fast spatial) and fades in when selected. Measured: icon centre minus handle centre = 0.00 px horizontally and vertically, selected and unselected, light and dark;
- the info tooltips (CSS `:hover`/`:focus-within`);
- the QR code (inline SVG from the server);
- "Download as text" (an `<a download>` with a `data:` URL);
- "Use a recovery code instead" (a link to `/login/2fa?method=recovery`);
- the rate-limit wait as an absolute time;
- the required "I saved these codes" checkbox (native `required`).

**What the script adds** (outlined by "Mark script enhancements"), with the fallback when it is blocked:

| Enhancement | Without the script |
|---|---|
| Show/hide password (eye button) | Hidden. The repeat field catches typos. |
| Strength line under the password group (bar + "8 more characters", "Good", "Strong", "Too common") | Nothing shown; the server refuses short, common or username-equal passwords after the post, as an error under the field. |
| Live "The passwords don't match" on the repeat field | The server returns the same error after the post. |
| Copy (setup key, recovery codes, CLI command) | The text is `user-select: all`, so one tap selects it. |
| Print recovery codes | The browser's own print. |
| Live countdown on the rate-limit wait | The absolute time only. |
| Later: passkeys (WebAuthn, A7) | Password sign-in. |

**Headers on every served page:**

- CSP `default-src 'none'; script-src 'sha256-<hash>'; style-src 'self'; font-src 'self'; img-src 'self'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'`.
- `Referrer-Policy: same-origin` (header and meta), `Cache-Control: no-store`. Not `no-referrer`: under it browsers send `Origin: null` with form posts, which the server's Origin check (accounts.md A35) refuses; `same-origin` still sends no Referer to any other site, so token paths never leave the server.
- Token paths (`/setup/`, `/invite/`, `/reset/`) are never logged (A6).
- `frame-ancestors 'none'` matters most on `/login/app` (clickjacking of Approve).

**`/login/app` and `form-action`:** Chrome applies `form-action` to the redirect that follows a form post. The confirm page's CSP therefore adds exactly the app's callback origin: `http://127.0.0.1:<port>` (port from the validated request), or the App Link origin, or `io.hiki:` on Android.

**Mockup-only behaviour** (not part of the design): the automatic step from Checking to the next state; links marked "Mockup: …"; snackbars that stand in for navigation ("Would open …"); every switch in the mockup bar.

## Text fields and groups

Checked against M3's text field guidelines:

- Supporting text is optional.
- An error message replaces the supporting text, together with a trailing error icon.
- Text under a field should be a single line.

Hiki uses **no supporting text** (decision 1) and **error messages of one line, without a full stop**. Labels are short nouns ("Username", "Repeat password"). Placeholders show only while the field is focused and empty ("hiki.example.com", "000000").

- **Groups:**
  - a **header** (14 sp medium, `onSurfaceVariant`, padding 16 dp start, 6 dp bottom: the ui-admin.md group header);
  - an optional **intro line** (12/16 sp, `onSurfaceVariant`, one line), for example "At least 8 characters. A few random words work well." (the number is the server's current minimum for this account: people's setting, default 8; 12 or more for the admin account);
  - then the fields or rows.
- **Notes** after a group ("Forgot your password? Ask an admin of this server for a reset link.", the strength line, "Checking hiki.home.arpa…") are 12/16 sp, 8 dp below the group, 16 dp in.
- **Trailing info icon:** where a rule is useful but would clutter, a 40 dp icon button `info` with an M3 **plain tooltip** (inverse surface, 4 dp corners, 12 sp). Examples: the username rule "3–32 characters: a–z, 0–9, dot, dash, underscore", "Chosen by Jan with the invite", "Set with HIKI_PUBLIC_ORIGIN". **Open check:** M3 recommends plain tooltips for labelling icon buttons and rich tooltips for longer explanations. These texts are one short line, so plain fits, but confirm.
- **Optional fields:** none. All fields on these pages are required, so none carries a marker (M3: mark the minority).

### The field: an M3 filled text field shaped as a segment

M3 has no segmented form component, so this is a Hiki composition. The values below follow m3.material.io → Text fields → Specs (filled) and Compose `TextFieldDefaults`.

| | M3 filled text field | Hiki |
|---|---|---|
| Container colour | `surfaceContainerHighest` | same |
| Container shape | 4 dp top corners, square bottom | **the segment's shape** (16 dp at the group's ends, 4 dp between items) — deviation |
| Height, padding | 56 dp; 8 dp top and bottom; 16 dp sides, 12 dp on a side with an icon, 16 dp between icon and text | same: input 16 sp with 24 dp top (under the floating label) and 8 dp bottom; trailing icon button glyph 12 dp from the edge; text stops 16 dp before it |
| Label | `onSurfaceVariant` at rest, vertically centred when empty; `primary` when focused; floats to 12 sp, 8 dp from the top | same |
| Input text, caret | `onSurface`; caret `primary` | same (caret `error` in the error state) |
| Active indicator | 1 dp `onSurfaceVariant` at rest (`onSurface` on hover), 2 dp `primary` when focused, `error` in the error state | **decided (a):** none at rest; 2 dp `primary` on focus, inset to the segment's straight bottom edge (below) — deviation |
| Hover | `onSurface` state layer 8 % | same |
| Icons | `onSurfaceVariant`; trailing error icon in `error` | same (eye, info, error) |
| Error message | replaces the supporting text **below** the container, 4 dp top padding, 16 dp sides, `error` | **inside the segment**, under the input: 4 dp below the input text, 16 dp sides, 8 dp bottom; the segment grows by one line — deviation (decided): below would break the group's 2 dp gaps |
| Supporting text | optional | none (decision 1) |

**Field indicator (decided: a).** The full-width M3 line ran into the 16 dp corners.

- **At rest:** no line, so a group reads as one surface.
- **On focus:** a 2 dp `primary` line along the segment's **straight** bottom edge, 4 dp in on middle items and 16 dp in on the group's last item. It grows from the centre (fast spatial).
- **Error:** the same line in `error`, shown at rest.
- **Unchanged:** the label colour and the caret.

**How to build it in Compose.** `TextField` draws the indicator through `TextFieldDefaults.Container` with `Modifier.indicatorLine(...)`. That modifier draws a straight line across the full width at the bottom, inside `drawWithContent`, and is not clipped to the container's `shape`.

So: keep `TextField` with `shape = segmentShape(position)` and indicator colours `Transparent`, and pass a custom `container` to `TextFieldDefaults.DecorationBox`: a `Box(Modifier.background(containerColor, shape).drawBehind { drawLine(start = Offset(inset, h - t/2), end = Offset(w - inset, h - t/2), strokeWidth = t) })`.

- `inset` is the segment's bottom corner radius.
- The visible length grows from 0 with `fastSpatialSpec`, and its colour follows focus and error (`collectIsFocusedAsState`, `fastEffectsSpec`).

**Remaining deviations:** the container shape (the segment), the indicator (no line at rest, inset on focus) and the error-message placement. Read-only fields (the fixed username, the public address) are not an M3 state: their input is `onSurfaceVariant` and they have no hover.

**Rows** in a group (switches, choices, sessions, next steps) are ui-admin.md's connected-list items in the pane item tone (`surfaceContainerLow` light, `surfaceContainerHighest` dark). Fields use `surfaceContainerHighest`, as M3 specifies, so they read as inputs.

## Page layout

### One card, two connected zones (decided in the fourth review)

"It should just be a card that is split into two zones with a connected shape." The full-window panes, the big primary colour and the decorative shape are gone.

- **Window:** `surfaceContainer`, as `/admin`.
- **The card** is centred horizontally and vertically in the window. When it is taller than the window, it starts 24 dp from the top and the window scrolls; scrollbars never reserve space (ui-admin.md).
- **Expanded (≥ 840 dp): two zones side by side**, drawn as a connected shape:
  - widths **left 360 dp, gap 2 dp, right 440 dp = 802 dp**;
  - both zones the same height (the taller content decides; at least 480 dp);
  - **right zone:** the form is vertically centred;
  - **left zone** (sixth review): the step label, title and intro block is centred on the **zone's full height**; its midpoint is the zone's midpoint. The server identity is **outside the centring flow**, pinned **40 dp from the bottom** (decided in the seventh review; the Top/Bottom switch is gone). The column has the same padding at the top and the bottom, 128 dp (40 dp edge + 64 dp identity + 24 dp gap), so the centring can't shift and the block can never touch the identity; a taller header grows the card instead.
  - **Measured** (desktop, both positions, `getBoundingClientRect`): block midpoint minus zone midpoint = **0 px** on sign in, sign in (error), 2FA, setup step 1, recovery codes, account overview, turn on 2FA, `/login/app` approve, password changed and not found. Identity 40 px from its edge on all of them. Gap between the identity and the block: smallest 52 px (`/login/app` approve, the longest header in the 480 dp minimum card), 66 px (setup step 1), 75 px (recovery codes), 116 px (sign in), 265 px (account overview, 818 px card). The guaranteed minimum is 24 dp;
  - corners **28 dp outside** (M3 shape scale extra large, the admin pane's corner) and **8 dp inside** where the zones meet (M3 small, the inner corner of the connected button group). The 2 dp gap matches connected lists and button groups.
- **Medium (600–839 dp): the zones stack** in the same card, 440 dp wide, centred in the window.
  - Identity zone on top: 28 dp corners at the top, 8 dp at the bottom.
  - Form zone below: 8 dp corners at the top, 28 dp at the bottom.
  - 2 dp gap.
  - Natural top-down order inside, no vertical centring of the header block. **The server identity follows the card**, 24 dp below it, on the window, with its text on the card's text edge; card and identity are centred in the window together.
- **Compact (< 600 dp, phone; fifth review: "drop the segmentation"):**
  - **No card and no zones:** one plain full-screen page on `surface`, top-aligned, scrolling.
  - From the top:
    - the step label, title (headlineLarge via `appTitle`, as on wider screens; ui-settings.md §2.1.1) and intro, 16 dp from the top (a back arrow above them in the app's Add server);
    - the form groups;
    - (the actions and the server container are in the pinned bottom column, see "Phone: the pinned bottom column").
  - 16 dp side margins.
  - **The field groups stay segmented:** they are the app's standard list and field style; only the two-zone split goes. Rows use `surfaceContainer`, fields `surfaceContainerHighest`.
  - **Actions:** superseded (final): they sit in the pinned bottom column under the server container, always visible.
- **Tones** (calm, from the admin pane's variant A; `primary` only as an accent: avatar, buttons, focus, links):

  | | Light | Dark |
  |---|---|---|
  | Window | `surfaceContainer` | `surfaceContainer` |
  | Left zone (identity) | `surfaceContainerLow` | `surfaceContainerHighest` |
  | Right zone (form) | `surfaceContainerLowest` | `surfaceContainerHigh` |
  | Rows in the form | `surfaceContainerLow` | `surfaceContainerHighest` |
  | Fields | `surfaceContainerHighest` | `surfaceContainerHighest` |

- **Padding:** 24 dp on the sides and 40 dp at the top and bottom (desktop); 24 dp when stacked; 16 dp on phones (no card).
- **Left zone contents:**
  - the step label; the title at **headlineLarge** (via `MaterialTheme.typography.appTitle`, every width; ui-settings.md §2.1.1 "Big titles", 2026-11-25), the app's title; the intro at 14 sp (the block is centred, above);
  - the server identity at the bottom: a 48 dp avatar with 14 dp corners, showing the **server image** (below) or the initials in `primaryContainer`; an overline (12 sp medium, `onSurfaceVariant`: "Signing in to", "Setting up", "Joining", "Creating an account on", "Your account on", "Signed in to", "Server"); the name at 22/28; the host at 14 sp; in the app a trailing **Change**;
- **Right zone:** banners, groups, notes and actions. On status pages (link doesn't work, timed out, password changed, waiting for approval, approved), the 56 dp status icon tile and any actions.
- **The full-window Add server and app sign-in** use the same card; on Android a back arrow sits above the title. The Add server flow shows the server identity (with its image) at the bottom like every other page. The Settings dialog form stays a dialog.

### Phone: the pinned bottom column (final)

User: "The server thing should be above the next and back buttons and that entire column should always be visible."

- **Desktop and medium:** the plain identity of the approved version, without a container. On desktop it sits at the bottom of the left zone (header block centred on the full height, measured 0 px off; gap to the block at least 52 px). On medium it sits below the card. The actions stay at the end of the form.
- **Phone:** the screen is split into a **scroll area** and a **pinned bottom column**.
  - **The scroll area** holds the title block, banners, field groups and notes. It scrolls on its own and ends at the column.
  - **The bottom column** is on `surface`, with padding 8 dp at the top, 16 dp at the sides and `12 dp + env(safe-area-inset-bottom)` at the bottom. It holds:
    1. **the server container**: one lone segment, 16 dp corners, `surfaceContainerLow`, padding 12 × 16 dp, **88 dp** (M3 three-line list item: 48 dp avatar; overline, name 22/28, address). It spans the column's content edge and its avatar sits 16 dp inside, on the shared text edge (measured 0 px off the form's text edge). It is not clickable on served pages; in the app, with a Change action, the whole container is the clickable row.
    2. **the step's action row**, 12 dp below: Back/Cancel (text) at the start, the primary action (filled) at the end. These are the same buttons as at the end of the form on wider windows. Submit buttons carry `form="stepform"`, so they post without script.
  - **Status pages** with no actions show only the server container.
  - **Step changes:** the column stays still (measured: one y value across all frames; no animation on the container). If the action labels change, the row cross-fades (`fastEffectsSpec`); it never slides. The scroll area's content moves as in "Motion".
  - **Keyboard:** the whole column sits **above** the keyboard and is never hidden.
    - The page ends at the top of the keyboard: on the web, `interactive-widget=resizes-content` in the viewport meta, with a `visualViewport` fallback (`--kb` = `innerHeight − visualViewport.height`) for browsers that keep the layout viewport.
    - The focused field is scrolled into view inside the scroll area, above the column (`scrollIntoView({block: 'nearest'})` on focus).
- **Measured** with the longest page (setup step 1 with errors), light and dark:

  | Viewport | Column | Scroll area at the bottom | Simulated keyboard (300 px) |
  |---|---|---|---|
  | 360 × 640 | 160 px tall (container 328 × 88, Continue), fully visible at scroll top and bottom | scrolls 156 px; the last field ends **24 px above the column** | screen 340 px: column fully visible above the keyboard; the focused field (Repeat password) scrolled into view directly above the column |
  | 412 × 915 | fully visible (container 380 × 88) | fits without scrolling; last field 191 px above the column | screen 615 px: column visible, focused field visible |

- **In Compose:**
  - phone: a `Scaffold` whose `bottomBar` is a `Column` (server container, then the action row) with `Modifier.windowInsetsPadding(WindowInsets.navigationBars).imePadding()`, so it rides on top of the keyboard;
  - the content is a `verticalScroll` `Column` in the `Scaffold`'s content slot, with `contentPadding` from the `Scaffold`;
  - focused fields use `Modifier.bringIntoViewRequester` (the default `BringIntoViewSpec` of text fields does this) so they scroll above the bar;
  - the bar is never hidden;
  - the action row's labels cross-fade with `Crossfade(fastEffects)`.

### One start edge (measured)

- **The rule:** every text starts **16 dp inside its column's content edge**, which is where the text and leading elements inside segments start. Titles, intro lines, group headers, intro lines of groups and notes get 16 dp start and end padding. Surfaces (segments, the server card, banners, the setup key row, the code grid, the QR tile) span the full column. Their leading element (field text, label, row avatar or icon, banner icon, server avatar) is at 16 dp.
- **Text buttons:** a leading text button ("Cancel", "Back", "Sign in instead", "Use a recovery code instead") is offset 4 dp, so its label (12 dp inside the button) lands on the same edge. The checkbox row is offset so the 18 dp box sits on the edge. The status icon tile has a 16 dp start margin.
- **Measured** in the mockup with `measureAlignment()` (left edges in CSS px from each zone's content edge) on login (error), setup step 1 (errors), `/login/app` approve, `/account`, "password changed" and Add server, in light and dark:
  - **Left zone:** server avatar, step, title, intro and the back arrow's glyph all measure **16**.
  - **Right zone:** group header, group intro, note, field text, field label, row avatar or icon, banner icon, status icon and leading text-button label all measure **16**.
  - **Phone:** the identity row's and the form's text edges are at the same x (480 and 480 in the mockup's coordinates).
  - **Side by side (desktop):** each zone has its own edge (279 and 641).
  - **Centring:** the card is equally far from the window's left and right edges (239 and 239 px on a 1280 px window) and from its top and bottom.
- **Trimmed:**
  - the "Hiki 0.8.2" footer;
  - the duplicate lede "to Hiki at home" (the server card says it);
  - the "admins without 2FA" note;
  - the "first backup tonight" note (folded into the lede);
  - the pill "who" chip (now a one-row group whose avatar is on the edge);
  - the long setup-link and invite texts, shortened.

### Common

- **Server identity at the top of every page** (served and app sign-in), as described under "One card, two connected zones". The server's **initials** ("HH" for "Hiki at home") stand in for a server icon until one exists.
- **Step label:** "Step 1 of 3", 12 sp medium, `onSurfaceVariant` (M3 has no stepper).
- **Actions** at the end of the form column, 24 dp above: the main action **filled** at the trailing end; Back, Cancel or "Sign in instead" as a **text** button at the start. Buttons are 40 dp (ui-admin.md).
- **Banners:** 16 dp corners; errors in **`errorContainer`/`onErrorContainer`** (decided; never solid `error`); the warning container for waits and warnings; `secondaryContainer` for information.

## Motion

Compose **`MotionScheme.expressive()`**. Its springs (`ExpressiveMotionTokens`, damping ratio and stiffness) and the settle times the mockup measures when it samples them:

| Token | Spring | Settles in |
|---|---|---|
| `fastSpatialSpec` | damping 0.6, stiffness 800 | ≈ 400 ms (overshoot) |
| `defaultSpatialSpec` | damping 0.8, stiffness 380 | ≈ 480 ms |
| `slowSpatialSpec` | damping 0.8, stiffness 200 | ≈ 650 ms |
| `fastEffectsSpec` | damping 1.0, stiffness 3800 | ≈ 190 ms |
| `defaultEffectsSpec` | damping 1.0, stiffness 1600 | ≈ 270 ms |
| `slowEffectsSpec` | damping 1.0, stiffness 800 | ≈ 370 ms |

The mockup plays these as CSS `linear()` curves sampled from the springs. On browsers without `linear()` it falls back to the cubic approximations of the search reference.

**Between steps: a full horizontal slide** (decided in the fourth review: "the current step slide out to the left and the next one slide in from the right"). It covers password → 2FA, the setup steps, the invite steps, `/login/app` (sign in → approve → approved), sign-up → 2FA and Add server.

- **What moves:** the step's header block (step label, title, intro) and its form. **The server identity never moves.**
- **Left zone, desktop and medium (the header block):** the outgoing block slides out to the left **by the zone's full width** (360 dp), and at the same time the incoming one slides in from the right by the same distance. Both use **`defaultSpatialSpec`** (damping 0.8, stiffness 380; settles in about 480 ms), clipped by the zone's shape, with no fade.
- **Right zone (the form), decided in the eighth review: "the content of the right side should still be the search one":**
  - It does **not** slide.
  - The outgoing form fades out in place (`fastEffectsSpec`, about 190 ms), out of flow.
  - The incoming form's items enter with the **search-result entrance** (below) on **every** step change. Items are the status icon, banners, group headers and intro lines, each segment and row, the key row, code grid, QR row, notes, the checkbox row and the action row.
  - Alternative, behind the switch "Right zone motion: Slide + search entrance": the form also slides like the header block, and its items stagger in as well.
- **The card's height (desktop and medium)** goes **straight from the old measured height to the new one** with the same spring.
  - The outgoing step is taken **out of flow** (absolutely positioned, pinned to its old box) for the whole slide, so the layout never holds both steps.
  - The fifth-review bug ("becomes very high for a short sec") was exactly that: the outgoing copy stayed in flow.
  - The only movement past the target is the spring's overshoot, **about 1.5 % of the height change** (damping 0.8: e^(−0.8π/√(1−0.64)) ≈ 1.5 %). When shrinking to the 480 dp minimum there is none.
- **Phone:** the header block slides out to the left and in from the right **over the screen width**, with `defaultSpatialSpec`. The form behaves as in the right zone: the old one fades out and the new items enter with the search entrance (or slide with the header block, under the alternative switch). The bottom column (server container and actions) is pinned and stays completely still; the action row cross-fades if its labels change. There is no other height animation (the page scrolls).
  - Compared in the mockup with the M3 shared axis X (30 dp and a fade; switch "Phone step motion").
  - **Recommendation: the full slide.** It is the same gesture as on desktop and in the user's words. Shared axis is M3's documented pattern for sibling steps, but at 30 dp it reads as a fade (third review).
- **Back** (Back, Cancel, Change, "Sign in instead", "Use another account", the back arrow) reverses the direction.
- **No motion** when the same step comes back with an error (a re-posted form) or a rate-limit wait: only the error appears.
- **In Compose:**
  - **Left zone:** `AnimatedContent(targetState = step)` with `transitionSpec = { slideInHorizontally(defaultSpatial) { it * direction } togetherWith slideOutHorizontally(defaultSpatial) { -it * direction } using SizeTransform(clip = true) { _, _ -> defaultSpatial } }`.
  - **Right zone:** its own `AnimatedContent(targetState = step)` with `transitionSpec = { EnterTransition.None togetherWith fadeOut(fastEffects) using SizeTransform(clip = true) { _, _ -> defaultSpatial } }`. Inside the content, each item gets `Modifier.animateEnterExit(enter = fadeIn(fastEffects, delay = 120 + 30 * index) + scaleIn(fastSpatial, initialScale = 0.88f, transformOrigin = TransformOrigin(0.5f, 0f), delay = …), exit = ExitTransition.None)`. The delays use `tween`-free spring specs wrapped in `delayed(…)`, or an `AnimatedVisibility` per item driven by a `LaunchedEffect` stagger.
  - The alternative adds the same `slideInHorizontally`/`slideOutHorizontally` pair to the right zone's `transitionSpec`. `SizeTransform` animates the content size **between the two measured sizes**; the outgoing content is drawn but no longer measured. The zone's `Modifier.clip(zoneShape)` clips the slide. The card is a `Row`/`Column` of the two zones with `Modifier.height(IntrinsicSize.Max)`.
  - Phone: one `AnimatedContent` around the header block and form, `SizeTransform(clip = false)` with a `snap()` size spec, inside the scrolling column; the identity row sits outside it.

**Measured** in the mockup by stepping every animation's `currentTime` frame by frame (16.7 ms) and reading the card height. Heights are in CSS px per frame:

| Case | From → to | Frames |
|---|---|---|
| Desktop, shorter → taller (2FA offer → recovery codes) | 480 → 552 | 480 483 491 500 510 520 528 535 540 544 547 550 551 552 553 553 … 552 (peak 553, +1.4 %) |
| Desktop, taller → shorter (recovery codes → server) | 552 → 496 | 552 549 543 536 528 521 515 510 505 502 500 498 497 496 495 495 … 496 (low 495, 1.5 %) |
| Desktop, back, shorter → taller (password → account overview) | 480 → 818 | 480 496 531 576 623 666 704 736 762 781 796 807 814 818 821 822 823 823 822 … 818 (peak 823, +1.4 %) |
| Desktop, back, taller → shorter (account overview → password) | 818 → 480 | 818 802 767 722 675 632 594 562 536 517 502 491 484 480 … 480 (no overshoot: the 480 minimum) |
| Medium 720 px (sign in → 2FA code) | 472 → 534 | 472 475 481 490 498 506 513 519 524 527 530 532 533 534 535 535 … 534 (+1.5 %) |
| Phone 384 px, full slide (sign in → 2FA code) | offset of the incoming step | 384 366 326 275 222 173 130 93 64 42 25 13 5 −1 −4 −5 −6 −5 … 0. The identity row stays at the same x and y in every frame; the header block and form move by identical amounts; the outgoing copy keeps its y. |
| Phone, shared axis | offset | 30 29 25 22 17 14 10 7 5 3 2 1 0 …, with the fade |

In every case the height moves monotonically from the old value toward the new one, never above the start or past the target by more than the overshoot.

**Phone, bottom column:** pinned; during a step change its y stays the same in every frame (no animation on it); the action row only cross-fades when its labels change.

**Entrance of the right zone's items: the same as the search results** (search_spec.md "Motion"), **on the first load and on every step change**.

- The status icon, banners, group headers and intro lines, segments, rows, the key row, code grid, QR row, notes, the checkbox row and the action row start at **120 ms, then +30 ms per item** from the top.
- Each fades in (`fastEffectsSpec`) and **scales from 0.88**, origin top centre (`fastSpatialSpec`).
- The fade-out of the old form (about 190 ms) overlaps the first items by about 70 ms, so there is never an empty zone and never two forms at full opacity.

**Measured** (frames stepped every 16.7 ms):

| Case | Right zone x | Old form opacity (every 2nd frame) | New items | Card height |
|---|---|---|---|---|
| Desktop, 2FA offer → recovery codes | constant (601) | 1 → 0.37 → 0.08 → 0.01 → 0 | first and last item 0 until 120 ms, then 0.37, 0.93, 1 | 480 → 505, monotonic, +0.4 px |
| Desktop, back, account overview → password | constant | same | first item from 120 ms, last item from about 330 ms (stagger) | 818 → 480, monotonic, no overshoot |
| Phone, sign in → 2FA code | constant (448) | same | from 120 ms | identity row 464 → 527 → 526, gliding |
| Slide variant, desktop | 1041 → 601 (slides in) | stays 1 while sliding out | stagger as above | 480 → 505, monotonic |

Nothing jumps: the right zone's x stays constant under the default, the old form stays pinned while it fades, and the card height moves monotonically (overshoot at most 1.5 %).

**Reduced motion:** with `prefers-reduced-motion: reduce` (or the platform's "remove animations"), nothing slides, scales or staggers; steps change instantly.

**Served pages animate only through the hashed script.** Without it, every page is static and each step is a plain page load.

The mockup has **Replay entrance** in its bar; the step slide plays when you use the buttons on the page, not the State menu.

## Server image (seventh review)

An admin can upload an image for the server; it replaces the initials in the server avatar wherever the server identity appears:

- the served pages (desktop left zone, medium and phone identity rows);
- the app's Add server flow and app sign-in screens;
- Settings → Servers and accounts (the list row's 40 dp avatar and the dialogs).

Without an image, the initials in `primaryContainer` stand in. The image is always shown **square**, cropped by the avatar's shape (48 dp with 14 dp corners, 40 dp with 12 dp, 64 dp with 16 dp in the upload row).

**Setup step 3: group "Server image"** (intro "PNG, JPEG or WebP, up to 1 MB."):

- **No image:** a 64 dp avatar with the initials, "No image / The initials stand in", and **Upload image** (tonal, a file input with `accept="image/png,image/jpeg,image/webp"`; the form posts `multipart/form-data`).
- **Image chosen:**
  - the 64 dp avatar shows it, with the file name and "412 KB · shown as a square";
  - below it a **square crop preview**: the whole image with the square that will be used outlined, outside dimmed;
  - then **Remove** (text) and **Replace** (tonal).
  - **Without the script** the server uses the centre square. **With the script** the square can be dragged before posting (the crop is sent as `x, y, size`). The preview of a chosen file uses a `blob:` URL, so the setup page's CSP needs `img-src 'self' blob:`.
- **Errors** (one line below the group): "That file is 2.4 MB. Use an image up to 1 MB"; "Use a PNG, JPEG or WebP image (that was an SVG)".

**The admin panel needs the same control** (server settings, e.g. "About this server" or Access rules). ui-admin.md is the approved admin design and is not edited here. **Follow-up:** add "Server image" (the same row, crop preview, Remove/Replace, re-authentication) to ui-admin.md and `/admin`.

**Backend needs** (for accounts.md; not yet in A31 or §11.3):

- **`GET /server-icon`**: public (it shows on the sign-in pages before anyone signs in). It reveals nothing beyond the image; 404 when none is set.
  - `Content-Type: image/png` (or `image/webp`), `X-Content-Type-Options: nosniff`.
  - `Cache-Control: public, max-age=31536000, immutable` when requested as `/server-icon?v=<hash>`; otherwise `max-age=300` with an `ETag` (the SHA-256 of the stored file).
- **Upload: `POST /setup/{token}/icon`** during setup, and **`POST /admin/server-icon`** afterwards (re-authentication, an audit event `server.iconChanged`); **`DELETE /admin/server-icon`** removes it.
- **Validation:**
  - at most **1 MB** (refused before decoding);
  - the type is sniffed from the magic bytes, PNG, JPEG or WebP only, never from the name or the declared type;
  - **no SVG**, no animated images (first frame only), at most 8000 × 8000 px before decoding (decompression bombs).
- **Re-encoding on the server:** decode, crop the square (centre, or the posted crop), scale to 256 × 256, and **re-encode as PNG**. No original bytes are kept, so **no metadata (EXIF, GPS, ICC comments) and no scripts pass through**.
- **Storage:** `server-icon.png` in the data directory, included in backups (A33).
- **`GET /api/v1/health`** adds `icon: {url: "/server-icon?v=<hash>", hash: "<sha256>"}` or `icon: null`, so the apps fetch it once and cache it by hash (Settings → Servers, Add server).

## 1. Initial setup `/setup/{token}` (A12)

The server prints this link once on its first start in hosted mode; `hiki-server admin setup-link` prints a new one. The route is a **path**, as in accounts.md §11.3 and A6 (paths under `/setup/` are never logged). Until setup is done, every API answers 503 `setupRequired`, and `/login` shows "This server isn't set up yet". The identity reads "New Hiki server" until step 3 names it.

| Step | Contents | Errors |
|---|---|---|
| **1 · Create the admin account** | Lede: "This account runs the server and holds your own pages." Group **Your account** (intro "Others type your username to share pages with you."): Display name; Username (info: the rule). Group **Password** (intro "At least 12 characters. A few random words work well."): Password, Repeat password; the strength line with script. On an upgraded M7 server, an info banner: "This server already holds a workspace, **Notes** (1,284 pages). It becomes this account's personal workspace." (A12, proposed (21)). | "Use lowercase letters, digits, dot, dash or underscore"; "Too common. Pick something less guessable"; "The passwords don't match" |
| **2 · Two-step verification** | Optional (decided). Two rows: "Set up now" and "Skip for now". Note: admins without 2FA show as a warning in Administration (A2). | — |
| 2 · Scan the code | The QR code (on white), three numbered steps, the base32 key in a copy row, a code field (`000000` placeholder). | "That code didn't match. Check your phone's clock" |
| 2 · Recovery codes | Ten codes, 4×4 base32 (A2), in a connected grid; Download as text, Copy, Print; the required checkbox "I saved these codes somewhere safe". | — |
| **3 · Your server** | Group **Server** (intro "The name shows on sign-in pages and in the apps."): Server name; Public address, read-only (info "Set with HIKI_PUBLIC_ORIGIN"). Group **Server image** (see "Server image"). Group **Defaults**: switch rows **Open sign-up, off** (A5) and **Daily backups, on** ("At 03:00, keeping 7 daily and 4 weekly", A33). | Image: "That file is 2.4 MB. Use an image up to 1 MB"; "Use a PNG, JPEG or WebP image (that was an SVG)". (No address mismatch: the server refuses other Host headers.) |
| **Done** | "Hiki at home is ready". Group **Next steps**: Open Hiki, Connect your apps (the host in mono), Invite people, Administration. "The first backup runs tonight at 03:00." On an upgraded server, a banner: the workspace moved and the old token stopped working (A12, proposed (22)). | — |
| **Link used or replaced** | "This setup link doesn't work", the CLI command in a copy row, and Sign in. | — |

**Backend:**

- `GET/POST /setup/{token}`: a `one_time_links` row of kind `setup`, valid until used.
- It creates the user as `Admin` (A1), optionally `totp` and `recovery` credentials (A2), and `server_settings` (name, `openSignup = false`, the backup schedule, A33).
- After step 1 the browser holds an admin session; steps 2 and 3 are ordinary authenticated posts.

## 2. Sign-in pages

### `/login` (A3, A4)

- **Contents:** the server card ("Signing in to"), "Sign in"; one group of Username and Password; the note "Forgot your password? Ask an admin of this server for a reset link." (no self-service reset, A6); Sign in (filled). "Create account" (text) shows only when open sign-up is on.
- **States:**
  - wrong username or password: the error banner "Username or password is incorrect." It is one message for an unknown user, a wrong password and a throttled account (A4). The username is kept and the password cleared.
  - too many attempts (429): the warning banner "…Try again after 14:32", with a live countdown from the script;
  - "You signed out."; "Your session ended. Sign in again to continue.";
  - server not set up.
- **Backend:** `POST /login`, then 303 to `/login/2fa` when TOTP is enrolled, else to `next` (same-origin paths only). Sets `__Host-hiki_session`.

### `/login/2fa` (A2, A7)

- **Contents:**
  - "Two-step verification" and the account row;
  - the intro "Enter the code from your authenticator app." (or "…one of the recovery codes you saved.");
  - one field;
  - the text button "Use a recovery code instead" (or back to the app);
  - Cancel and Verify.
- **Errors:** "That code didn't work. Type the newest one"; "That code didn't work. Each code works once".
- **Timed out or too many tries** (5 minutes, 5 attempts): a status page.
- **After a recovery code with 3 or fewer left:** "2 recovery codes left", with Later or Create new codes.

### `/reauth` (A31 proposed (55), A32)

- **Contents:**
  - "Confirm it's you"; the lede names the action and says "You won't be asked again for 10 minutes.";
  - the account row;
  - Password, plus a code field when TOTP is enrolled;
  - Cancel and Continue.
- **Error:** "That password isn't right".
- **From the app** (`reauthRequired`): the lede names the app action, and the page ends with "Confirmed. Return to Hiki to finish…".

### `/invite/{token}` (A5)

- **Contents:**
  - "Join Hiki at home". The lede: "**Jan** invited you. You'll join the workspace **Recipes** as an editor. The link works once, until 23 November."
  - The groups **Your account** and **Password** as in setup. When the invite fixed the username, the field is read-only with the info "Chosen by Jan with the invite".
  - "Sign in instead" and Create account.
- **Errors:** "That username is taken" (A4 allows it here, rate-limited per IP); the password errors.
- **Then:** the 2FA offer, the scan and the codes, then "Welcome, Felix" with next steps.
- **Invalid link:** one page for expired, used and withdrawn.

### `/signup` (A5)

- **When on:** "Create your account / on Hiki at home", with the same two groups.
- **Approval mode** (proposed (12)): an info banner up front, then "Waiting for approval".
- **Per-IP limit:** "Too many new accounts from your network. Try again in an hour."
- **When off:** the generic 404 page (below), as for every hidden route (A4).

### `/reset/{token}` (A6, proposed (13))

- **Contents:**
  - "Set a new password" and the account row;
  - the lede "Jan created this link for you. A new password signs you out on all your devices; two-step verification stays as it is.";
  - the group **New password** (New password, Repeat password);
  - Set password.
- **Done:** "Password changed…". **Invalid:** "…Ask a server admin for a new one."

### The generic 404 "Not found" (A4)

Every hidden route (sign-up while off, admin-only pages such as `/admin` for a non-admin, unknown ids, dead links) answers the same page, so it never confirms that an address exists.

- **Text:** "Not found" / "There's nothing here, or you don't have access to it."; the `search_off` tile; identity overline "Server".
- **Signed in in this browser:** the account group **Signed in as** (display name, @username), **Go to Hiki** (Text, `/`) and **Switch account** (Filled): a form post to `/logout` (session CSRF token and Origin check as every form) with `next` = the page's path, so `/logout` ends this session and sends the browser to `/login?next=<path>`; signing in as an admin lands on `/admin` again. `next` must be a same-site path (`/…`, not `//…`, no `\`, no controls); anything else falls back to `/login?m=signedOut`.
- **Not signed in:** **Go to sign-in** to `/login?next=<path>` (no `next` when unknown).
- `next` is only set on a GET and never echoes ids or tokens: `/admin` for every admin-panel 404, the fixed path for `/setup/…`, none for token paths (`/s/…`, `/invite/…`, `/join/…`, A6) and the rest.

### `/account` (§11.3)

- **Groups:**
  - **Sign-in:** Password ("Changed 14 October"), Two-step verification (On/Off tag; Turn off), Recovery codes ("7 of 10 left").
  - **Where you're signed in:** sessions with "This browser", and Sign out per row.
- **Then:** "Sign out everywhere else" and Sign out.
- **Change password:** the group **Current password**, then **New password** (intro "At least N characters. Signs you out on your other devices.", N the account's minimum).

## 3. App sign-in in the browser `/login/app` (A36; variant "Browser")

The app opens `https://<host>/login/app?challenge=<S256>&redirect=<…>&device=<name>` in the system browser (desktop) or a Custom Tab (Android). Every page starts with the **server card** ("Signing in to · Hiki at home · hiki.home.arpa").

- **Not signed in in this browser:** "Sign in / to continue to **Hiki on jan-thinkpad**" with the `/login` fields, then `/login/2fa` if enrolled.
- **"Sign in to Hiki on jan-thinkpad?":**
  - the lede: "Approve only if you just started signing in from the Hiki app. It can then read and change everything your account can, until you sign it out.";
  - group **Account** (Jan, @jan, "Use another account");
  - group **Device** (jan-thinkpad, "Hiki for Linux · asked just now");
  - Cancel and **Approve**.
  - The code goes only to a redirect the server accepts: loopback, the App Link or `io.hiki:`.
- **Approved:**
  - Desktop: "You're signed in on jan-thinkpad. Go back to the Hiki app. You can close this tab."
  - Android: the App Link reopens the app; the page shows only if that fails, with "Open Hiki".
- **Other outcomes:** cancelled; request expired (10 minutes, proposed); invalid request (no detail).
- **Backend:** `GET /login/app`, then `POST /login/app/confirm` (CSRF), then 303 to the redirect with `code` and `state`. The app calls `POST /api/v1/auth/app/token`.

## 4. App screens (Compose)

### First run

- "Welcome to Hiki", "Where should your pages live?". The two choices:
  - "Use Hiki on this computer only": "Your pages stay on this computer. You can connect to a server later." Android says "phone".
  - "Connect to a server": "Sync between your devices and work with others."
- **Decided:** two connected rows (72 dp, leading icon, chevron) that act on tap. Cards and Continue are dropped.

### Add server and sign in

Opened from first run (full window, main action filled) or from Settings (a dialog, FilledTonalButton plus TextButtons). The full-window form uses the page layout above: the two-zone card, stacked below 840 dp; on Android a back arrow sits above the title. The Add server flow shows the server identity (with its image) at the bottom like every other page. The dialog stays one column.

1. **Address:**
   - intro "Your server's admin gives you its address."; field "Server address" (placeholder "hiki.example.com"); `https://` is assumed when no scheme is typed.
   - **Checking:** `GET /api/v1/health`, with an M3 indeterminate linear indicator and the note "Checking hiki.home.arpa…".
   - **Errors** (one line in the field):
     - "Can't reach hiki.home.arpa. Check the address and your connection"
     - "This isn't a Hiki server"
     - "This server isn't set up yet. Ask its admin"
     - "This server has no accounts (local mode)"
     - "The server runs Hiki 0.7.4, too old for this app"
     - "This app is too old for the server (Hiki 0.9.1). Update it"
     - "The server's certificate isn't trusted"
     - "You're already connected to Hiki at home" (plus "Open settings")
   - **`http://`** (decided): allowed only to private addresses (RFC 1918, `100.64.0.0/10` for NetBird or Tailscale, `.local`, `.home.arpa`, loopback), with a warning banner and "Continue anyway". Public `http://` addresses are refused: "Use https for servers on the internet".
2. **Sign in with the browser** (decided: decision 64 stands; there is no in-app password form):
   - **Server found:** the server identity with Change, the title "Sign in with your browser", and "You sign in on the server's own page, where your password manager works. Hiki never sees your password." Back, and Continue in browser.
   - **Waiting for your browser…:** the server identity, the M3 **indeterminate circular progress indicator** (decided; 48 dp, 4 dp track), "Sign in on the page that opened, then approve jan-thinkpad.", Cancel and "Open browser again".
   - **Sign-in cancelled** and **Sign-in timed out** (10 minutes), with Try again.
3. **Signed in:** the server identity ("Signed in to"), the account row, "Getting your workspaces: 412 of 1,284 pages" with a determinate linear indicator, and Done.

**Health gap:** `GET /api/v1/health` returns `{mode, name}` today. It must also return the server version and the protocol version, for the two "too old" texts.

### Settings → Servers and accounts

The settings use **ui-admin.md's frame** and its segmented lists (the sidebar of grouped areas; the pane with section headers and connected groups, 16/4 corners, 2 dp gaps).

- **Areas:** Servers and accounts; General (Appearance, Editor, Keyboard); About.
- **Servers and accounts:**
  - "Add server" (tonal);
  - rows with the server's initials avatar, name, "host · @username · sync state", and a tag (Admin, Signed out);
  - "This computer only" on desktop.
- **A server:**
  - **Account:** name, Server admin tag, @username.
  - **Account & security · opens in your browser** (decided: summary rows): Password ("Changed 14 October"), Two-step verification (On tag) and Recovery codes ("7 of 10 left"), each with `open_in_new` to the matching `/account/…` page. This needs `GET /me` to return `passwordChangedAt`, `twoFactor` and `recoveryCodesLeft`.
  - **Your devices** (`GET /sessions`): Sign out per device (`DELETE /sessions/{id}`); "Sign out of all other devices" (`POST /sessions/revoke-others`).
  - **Administration** (admins only): `/admin` in the browser.
  - **On this device:**
    - **Sign out:** a dialog with the checkbox "Also remove Hiki at home's pages from this device". When ticked, a banner says the unsynced changes will be lost, and the button becomes "Sign out and remove" in `errorContainer`. `POST /api/v1/session/logout`.
    - **Remove from this device:** a destructive dialog.
- **A signed-out server:** an error banner ("Signed out on 16 November at 09:12, from another device. You can keep editing; 3 changes wait here.") with Sign in. Devices and security are hidden.
- **This computer only:** Connect to a server; "Move these pages to a server" (**Later**).

### Signed out or session revoked

401 `sessionRevoked` (A3) puts sync into ui-sync.md's **Sync stopped** state (`sync_problem`, `error`). **Offline editing keeps working:** pages stay editable, changes wait and sync after signing in again.

- **Reasons** (decided: 401 `sessionRevoked` carries `expired | revokedByUser | passwordChanged | disabled`, plus the revoking device's name for `revokedByUser`, to the session's holder only): revoked from another device (with its name and time); expired after 90 idle days; password changed elsewhere; account disabled (Sign in hidden; nothing syncs).
- **Notice** (decided: the banner, for Sync stopped only):
  - a banner under the content's top bar with the reason, "3 changes are waiting.", Details and Sign in;
  - Details opens the indicator's dialog (reason, "You can keep editing…", Server, Account, Last synced, Waiting to sync; Sign in and Done).
  - All other sync states stay indicator-only (ui-sync.md).
- **Sign in again:**
  - The browser waiting dialog with the server identity. The app passes `login_hint=jan`.
  - A different account gets "That's a different account… Sign in as @jan to keep syncing them."
  - Then the snackbar "Signed in to Hiki at home. 3 changes synced."

## Questions: all closed (the user, 2026-11-16)

1. **App sign-in:** through the **browser** (decision 64 stands), with the server identity shown on every step. The in-app form is dropped.
2. **The segmented field:** indicator **(a)**, and the error line **inside** the segment.
3. **Account & security in the app:** **summary rows** (needs the `GET /me` fields above).
4. **Waiting indicator:** **circular progress**.
5. **Signed-out notice:** **the banner**, for Sync stopped only.
6. **`http://` servers:** **private addresses only**, with the warning; public ones refused.
7. **Why a session ended:** **yes**, the coarse reason and, for `revokedByUser`, the device name, to the session's holder only.
8. **First run:** **rows**.

No open questions remain; the spec waits for the user's approval of the layout.r wants it quieter.

## Smaller proposals (no answer needed unless you disagree)

- `/setup/{token}` is a path, as in §11.3. Setup links don't expire; they are "used or replaced".
- The public address in setup is read-only from `HIKI_PUBLIC_ORIGIN`; the server refuses requests for any other host, so no mismatch can be shown.
- `/login/app` requests live 10 minutes; `redirect` is accepted only as loopback, `https://<host>/app-callback` or `io.hiki:/callback`.
- Sign out keeps the local copy by default, with an explicit "Also remove".
- One account per server per device; signing back in as someone else is refused.
- Moving a local-only workspace to a server is **Later**.
- Server avatars show **initials** until a server icon setting exists (later).
