# Sharing: the Share dialog (pages and types), the link password gate, the scoped link view and access-change notices: UI spec

> **Changes decided 2026-11-19 (accounts.md "Decided" 14–18); the screens are approved in [ui-agents.md](ui-agents.md), which wins where they differ from this spec:** one server is one
> organization; in a personal workspace there is no "Everyone in …" row and the header reads "Personal · only the
> people you share with"; the server's groups can be picked there; an **Add agent** button segmented to the people
> field; agent rows with an **Agent** tag; an **Agents** row like the members row.

> Status: **approved by the user 2026-11-17** ("looks good", after four review rounds); every open question below is decided as recommended. **Mockup: `mockups/share.html`**, served on 18733 (`http://192.168.0.51:18733/share.html`). Round 1: the three-zone card on desktop, People | Links on phone (§1.1, §1.2). Round 2: the card fits the window height (§1.1a). Round 3: pinned parts never squash. Round 4: the gaps belong to the pinned parts. Pick a screen, a state, the alternatives (purple selects), Desktop, Medium (760 dp, the stacked card) or Phone, a window **Height** (Fill, Tall 900, Short 640, Tiny 480), and the theme in the bar. **Measure** reports the start edges, the window fit, and the gaps above every scroll area. Where the mockup and this document disagree, this document wins. **Reference HTML: `Protiki/share/share.html`** (frozen copy of the approved mockup, revision `?v=15`).
>
> **Builds on:**
> - [accounts.md](accounts.md): "Decided" 1, 3, 8 and 10; A9 (roles, capabilities); A13–A16 (subjects, levels, inheritance, the members cap, type grants, the schema closure); A21 (purge, Export my changes); A23 (cross-boundary references, View as); A24–A26 (links, link-holder sessions, the share dialog, type shares); "UI-facing API" sections "Share dialog", "Scoped link view" and "Access-change dialogs"; §12's mockup list.
> - [ui-admin.md](ui-admin.md): the connected list, tags, switch, connected button group, banners, dialogs, menus, scrollbars.
> - [ui-settings.md](ui-settings.md): pane tones, rows, the one start edge, the close button, the phone flow.
> - [ui-login.md](ui-login.md): segmented filled fields (indicator on focus only, error inside the segment), the two-zone card, the phone's pinned bottom column, the generic 404.
> - [ui-app-identity.md](ui-app-identity.md): shapes (places are rounded squares, people are circles), the rail header and the user row.
> - [ui-sidebar.md](ui-sidebar.md): the rail, `HikiMenu`.

## Common rules

- **Levels** are always written as the share dialog says them: **Full access**, **Can edit**, **Can view**, **Can comment** ("Read and comment"; on since 2026-12-02, comments.md §5) and **No access**. Links offer Can edit, Can comment and Can view; they never get Full access (A24). Anonymous link holders only read comments. The members cap and type grants still show Can comment greyed ("Later").
- **Inherited** rows say **"via <page>"** ("via Projects"), the wording of the UI-facing API. A26 says "From <page>"; this spec uses "via" everywhere, matching "Admin via Ontic". A parent the caller can't see reads "via a parent page".
- **Changed here:** changing an inherited row writes an explicit entry on this page (`SetEntry`). The row then says "changed here" and its menu offers **Restore <level> via <page>** (`SetEntry(page, subject, null)`).
- **Every change is an access command, applied at once** (A13). There is no Save. Raising access shows a snackbar; lowering it shows a snackbar with **Undo** (the inverse `SetEntry`). Changes that take access from more than the subject you picked, or from yourself, first show **What changes** (§1.6).
- **Top zone exception (the user, 2026-11-25):** the title "Share" and the page row (tile, title, path) sit **on the 24 dp content edge** itself, so the top zone's left inset equals the zones below (their fields and rows start on the same 24 dp edge); before, they were 16 dp further in.
- **One start edge** (measured): every text and every leading element sits **16 dp inside the content edge**: titles, the path line, section headers, field icons, row avatars and tiles, note icons, banner icons, and the label of a leading text or level button (offset −12 dp). The mockup's Measure reads 16 for every element on the share dialog, the small dialogs and both gate zones (desktop, light and dark).
- **Whole rows are clickable** (Enter or Space): a person, group or admin row opens its **why** explanation; a link row opens its settings. The trailing level button opens the level menu and stops the row's click.
- **Menus** are the vibrant M3 Expressive vertical menu (`HikiMenu`, ui-properties.md "Row menu"): tertiary container, groups with 2 dp gaps, 44 dp items, the selected item in `tertiary`. A group label says where a level comes from ("Shared on Projects"). Dangerous items (No access, Remove, Revoke, Exclude) use `error` text. HTML menus only approximate the Compose component.
- **Dialog buttons:** the confirming action is a **FilledTonalButton**, the others are TextButtons. Destructive confirmations use `errorContainer` (Discard). A destructive alternative next to a safe confirm is an error-coloured TextButton at the start ("Restrict anyway", "Discard").
- **No supporting text under fields.** Fields show only an error, inside the segment (ui-login.md). The rule lines for groups ("Guests see the types this page uses", "Counts only pages you can see") are 12/16 notes 8 dp below a group, with a 16 dp icon on the start edge.
- **No italic** anywhere.

## 1. The Share dialog for a page

Opens from the page's **Share** button: a 40 dp tonal button in the content top bar, before the sync and More icons, and the `person_add` icon button in the phone's top bar. Shortcut: Ctrl+Shift+S. The button shows only when `capabilitiesOn(page).view` is true. Callers without Full access get the read-only version (§1.9).

### 1.1 The card: three connected zones (the user, round 1)

The user (2026-11-17): "I don't like it that you have to scroll down past the possibly long list of users and roles with access to get to links." So the dialog is a **card split into connected zones**, the approved shape of the login card and the settings dialog: **2 dp gaps**, **28 dp** outer corners, **8 dp** inner corners where zones meet. There is no single container behind the zones; the scrim (32 %) shows through the gaps, and the zones together cast elevation 3.

| Window width | Layout | Sizes |
|---|---|---|
| **≥ 882 dp: split** | **Top zone** across the full width; below it **People** (left) and **Links** (right), side by side and the **same height** | Card width `min(window − 2 × 40 dp, 960 dp)`; columns **people `minmax(400 dp, 1fr)` + 2 dp + links 400 dp**, so at most 558 + 2 + 400 = 960 dp and at least 802 dp; height per §1.1a |
| **600–881 dp: stacked** | A **560 dp** card: the top zone ends with the **People \| Links** button group; one bottom zone shows the chosen view | 560 dp wide; height per §1.1a |
| **< 600 dp: compact** | **Full-screen dialog**: top bar, top section, **People \| Links** button group, one view (§1.2) | 16 dp side margins |

- **Why 882:** two 400 dp columns, the gap and the 40 dp window margins (400 + 2 + 400 + 2 × 40). It sits just above M3's expanded class (840 dp); between 840 and 881 dp the stacked card is used.
- **Corners:**
  - split: top zone 28/28/8/8; people 8/8/8/28 (bottom start outer); links 8/8/28/8;
  - stacked: top zone 28/28/8/8, bottom zone 8/8/28/28.
- **Tones** (the login card's calm pair, admin variant A):

  | | Light | Dark |
  |---|---|---|
  | Top zone | `surfaceContainerLow` | `surfaceContainerHighest` |
  | People and Links zones | `surfaceContainerLowest` | `surfaceContainerHigh` |
  | Rows in them | `surfaceContainerLow` | `surfaceContainerHighest` |
  | Fields | `surfaceContainerHighest` | `surfaceContainerHighest` |
  | Unselected button-group segments in the top zone | `surfaceContainerLowest` | `surfaceContainerHigh` (the zone tone below, so they stay visible on the top zone) |

  This deviates from M3's dialog container (`surfaceContainerHigh`) so the rows read exactly like the settings pane. Small dialogs over the card keep M3's `surfaceContainerHigh`, with rows `surfaceContainerLowest` / `surfaceContainerHighest`.
- **Top zone** (padding 24 dp all round; the bottom 24 dp is the "comfortable bottom padding"):
  - **Row 1**, 40 dp:
    - the title **"Share"**: **headlineLarge** (via `MaterialTheme.typography.appTitle`, ui-settings.md §2.1.1 "Big titles"; 32/40, its 40 sp line box fills the 40 dp row, centred on the close button);
    - at the end, **View as** (a TextButton with `visibility`) and the 40 dp **close** icon button, its edge 12 dp from the zone's end (ui-settings.md close button A).
  - **The page being shared**, 16 dp below:
    - a 40 dp rounded-square tile (12 dp corners, `secondaryContainer`) with the page's icon (places are rounded squares, ui-app-identity.md);
    - the page title at 22/28;
    - the path at 14/20 `onSurfaceVariant`: "Ontic Labs › Projects". Ancestors the caller can't see are left out; the root reads the workspace name.
  - Stacked only: the **People | Links** button group, 24 dp below, full width.
- **People zone** (left): the **picker pinned** at the top (padding 24 dp; it grows while people are picked), then **Who has access** scrolling on its own (padding 16 dp top, 24 dp sides and bottom; overlay thumb 4 dp from the zone's end).
- **Links zone** (right): a pinned 40 dp **zone header**: "Links" (16/24 medium) and a trailing **Create link** TextButton (`add_link`). Below it, the link list, which scrolls on its own. The link editor opens **inside this zone** (§1.7) with a pinned action row at the bottom.
- **Measured** (split, light and dark, 1440 × 900, before round 2): top zone 152 dp; people 558 dp and links 400 dp wide, the **same height**. Every text and leading element is at **16** from each zone's content edge (24 dp in): the title, page tile, zone title, section headers, field icon, row leads, note and banner icons, and the link editor's back glyph.
- **Opening (the user, 2026-11-21):** the card's top edge is fixed where a 640 dp card would be centred (at least 40 dp from the top), so nothing moves as it fills. The top zone enters on the click (fade + scale from 0.95); People and Links wait for the data and enter one after another at their final height (60 ms apart), then each zone's rows from the top, staggered like the Ctrl+K results (from 120 ms, +30 ms each; fade + scale from 0.88; fast effects/spatial). The card's height animation is off while opening. Rows added later appear at once. The compact variant staggers its rows the same way. Reduced motion: everything at once.
- **The side sheet is dropped.** Three zones don't fit 400 dp: it would be the stacked layout in a narrower frame, with the page hidden anyway by the scrim. The Container switch is gone.

### 1.1a Height (the user, round 2: "the dialog has to adapt to screen height and scroll")

- **The card is as tall as its content, at most the window minus 40 dp at the top and at the bottom:** `height = min(content, window − 2 × 40 dp)`. It never passes the window's edges, at any window height. It is centred vertically, so when the content is shorter it sits with equal space above and below. In the mockup's terms: the scrim is a flex box with 40 dp padding, and the card is a flex column with `max-height: 100%`.
- **The top zone keeps its natural height.** On short windows it compacts first, before anything scrolls:
  - **below 720 dp of window height:** 16 dp top and bottom padding instead of 24; the page tile becomes 32 dp (10 dp corners, 18 dp glyph); the page title becomes 16/24 medium; 8 dp between the title row and the page; 12 dp above the stacked button group;
  - **below 560 dp:** the path line hides (the tile and title stay; the path is in the app's breadcrumb anyway).
  - Measured top zone: 152 dp (tall), 112 dp (≤ 640 and 480 dp windows).
- **The bottom row takes the remaining height.** The People and Links zones are always the same height (the taller content decides).
- **Pinned parts are never squashed** (the user, round 3: "add people is squashed. It always needs enough height"):
  - the people picker (the field, its chips, the guest note and the level row), the Links zone header, and the link editor's header and actions **always keep their natural height**;
  - measured at every height and width: the picker is 56 dp of field plus the zone's 24 dp top padding = **80 dp**, 128/152 dp with a chip, about 206 dp with the guest note, 76/100 dp with the error line; never less than its content.
- **Making room, in this order:**
  1. **the top zone compacts** (below 720 dp and 560 dp, above);
  2. **the list between the pinned parts shrinks**, down to a minimum of **two rows plus 24 dp of the third**, so the cut row shows that more exist (with fewer than three rows, the list keeps its full height). It scrolls inside, with the overlay thumb;
  3. **the whole zone scrolls as one** once even that doesn't fit (`zone height < pinned parts + list minimum`). The picker then scrolls away with the list instead of being squeezed. The link editor's actions stay reachable: they become **sticky** at the zone's bottom, on the zone's tone.
  - The rule is evaluated per zone, whenever the window or the content changes. In the mockup, 45 of the 348 renders at the four heights switch a zone to whole-zone scrolling (for example 480 dp with a picked guest, or any link editor at 480 dp); all others shrink only the list.
  - **Stacked:** the one bottom zone follows the same order.
- **The picker's results** open below the field when they fit. Otherwise they open on the side with more room, capped to that space so they never cover the field; the dropdown scrolls itself. Measured on the phone at 480 dp: field 192–248, dropdown 260–375, inside the window.
- **Content-driven height** means the card grows when the content grows (opening the link editor, adding people), up to the cap. In Compose, animate the height change with `defaultSpatialSpec` (`animateContentSize`); the mockup jumps.
- **Nothing in the card scrolls the page behind it**; the scrim takes the wheel. Each scroll area has the **overlay thumb** of ui-admin.md: 6 dp, 4 dp from the zone's end, 12 dp from the scroll area's top and bottom, never reserving space.
- **Small dialogs** (why, What changes, the name prompt, Export my changes, Discard, the lost-access dialog) cap at the window minus 24 dp at the top and bottom. Their **headline (and icon) and actions stay pinned**, and the body scrolls between them, with the overlay thumb inside it.
  - While the body scrolls, 1 dp `outlineVariant` dividers show on the pinned parts: under the headline and over the actions (the M3 scrolling dialog).
- **The gaps belong to the pinned parts** (the user, round 4: "the spacing between add people and the thing below is in the scrollable container, so on scroll there is no spacing there"):
  - **The scroll area starts exactly at the clip edge.** Its content clips there, and its overlay thumb's track starts there (2 dp in). The space above the first row is never padding inside the scroll area.
  - **Zones:** the pinned picker and the Links header carry their **16 dp bottom gap** (`padding-bottom` of the pinned part), and the scroll area has no top padding. The link editor's actions carry their **16 dp top gap** (their own top padding); a scroll area followed by actions has no bottom padding.
  - **Phone:** the same inside each view. The full-screen link editor keeps a fixed 16 dp gap under the top bar (a margin outside the scroll area).
  - **Small dialogs:** the headline carries its 16 dp. While the body scrolls, the divider sits under that gap and a fixed 8 dp gap separates it from the body's clip edge; the actions mirror it (8 dp, divider, 16 dp, the buttons).
  - **No pinned part above** (a zone whose content starts at the zone's top, such as the template's Included column, or a step's two choice rows): the scroll area is the whole zone, and its 24 dp top padding scrolls with the content, as in the settings pane.
  - **Whole-zone scrolling** (§1.1a, step 3): the picker, its gap and the list scroll together, which is intended.
  - **Measured** (Measure prints it): the gap from the pinned part's bottom to the first visible content, at scroll 0 and scrolled 37 dp, over every page and type state, desktop, medium and phone, four heights (412 pairs, 146 of them scrolling). It is always the same at both: **16 dp** for the people and Links zones and the phone editor; **16 dp** for dialogs that don't scroll; **25 dp** (16 + divider + 8) for dialogs that scroll. There were no differences.
- **Compact** is full screen, so nothing changes: the top bar, page section and button group are fixed and the view scrolls. With the keyboard open (the mockup's Tiny 480 on Phone), the picker stays pinned above the list and the list scrolls in what's left.
- **Measured** with the mockup's height switch (Fill, Tall 900, Short 640, Tiny 480), on desktop, medium and phone, with every state of the page and type dialogs, the gate, the scoped view and the notices (576 renders):
  - the card is always **≥ 40 dp** from the window's top and bottom; small dialogs are always **≥ 24 dp** from them; the full-screen dialog always equals the window;
  - round 3: no pinned part is ever shorter than its content or clipped, no list is below its minimum unless its zone scrolls as one, actions are always inside the zone, and the picker's dropdown stays inside the window and off the field;
  - no bottom zone and no small dialog overflows its box.
  - At 480 dp: card 960 × 400 (40 / 40), top zone 112 dp, bottom zones 286 / 286 dp; the lockout "What changes" dialog is 432 dp (24 / 24) with its body scrolling. Start edges stay 16 in every zone and dialog.

### 1.2 Phone and stacked: People | Links (the user, round 1)

- **Compact (< 600 dp):** a full-screen dialog on `surface` (rows `surfaceContainer`), with no zones. From the top:
  1. a 64 dp top bar: `close` at the start (its glyph on the 16 dp screen edge), the title "Share" (`titleLarge`, 22/28: an M3 top app bar's title), and a trailing `visibility` icon button (View as);
  2. the **top section** on the content edge: the page tile, title and path, as on desktop;
  3. a **connected button group** 16 dp below it, full width (16 dp side margins), with two equal segments: **People** (`group`) and **Links · 2** (`link`);
  4. the chosen view. People has the picker pinned and Who has access scrolling; Links has the "Links" header with Create link pinned and the list scrolling.
- **The button group** follows the approved connected button group (ui-admin.md; M3 Expressive): 40 dp, 2 dp gaps, 8 dp inner corners, 20 dp outer ends. The selected segment is fully round in `secondary`/`onSecondary`, and the shape morphs on press (12 dp, `fastSpatialSpec`). `role="radiogroup"`; ← → move between the segments.
- **Each view scrolls on its own** and keeps its scroll position. The chosen view is **remembered while the dialog is open** (it opens on People). Switching cross-fades (`fastEffectsSpec`), without a slide, because the group stays put.
- **The link editor** on compact replaces the whole screen: a back arrow, the title ("New link", "Anyone", "Link created"), and **Create** as a FilledTonal in the top bar's trailing slot (M3's full-screen dialog confirm). Back returns to the Links view.
- **Stacked (600–881 dp)** uses the same group, in the top zone, with the chosen view as the bottom zone.

### 1.2a Where each secondary view lives (one rule)

- **Edits that belong to a zone happen in that zone.** The link editor (create, settings, created) slides in **inside the Links zone** on the shared axis X, with a back arrow on the zone header and Cancel / **Create link** (FilledTonal) pinned at the zone's bottom. The people list stays visible beside it.
- **Explanations and confirmations are small dialogs over the card:** why (§1.5), What changes (§1.6), and Discard. They are M3 dialogs (`surfaceContainerHigh`, 28 dp, max 440 dp; What changes is 560 dp), with their own scrim over the card. Escape closes them first.
- **Pickers and menus are dropdowns** anchored to their control: the people picker's results, level menus, link menus, and the View as menu (anchored to View as in the top zone).
- **View as** leaves the dialog and shows the app as the subject (§1.8); Exit comes back to the dialog.

### 1.3 Add people (the picker)

- **One segmented filled field**, 56 dp. It has a `person_add` icon on the start edge and the floating label "Add people"; when focused and empty, the placeholder reads "Name or username".
- **Typing** opens a dropdown (`HikiMenu`) under the field, as wide as the field:
  - group **Members of Ontic Labs**: matches by name or username prefix (avatar 24 dp, name, "@mira.k · Editor");
  - group **On Ontic cloud**: someone outside the workspace, only on an **exact username** ("@sam.reed"; no prefix search of all users, A26 proposed (49));
  - the subject **Everyone in Ontic** (the organization's members, the `OrgMembers` subject).
  - With no match, a disabled item reads "No member matches", with the hint "Others: type their exact username".
  - Enter picks the first match or looks up the exact username.
- **Picked:** each person becomes an M3 **input chip** in the field: 32 dp, 8 dp corners, a 24 dp avatar and a remove ×. Backspace in the empty input removes the last chip.
  - A second segment holds the **level button** on the start edge (Full access / Can edit / Can comment / Can view), then **Cancel** (Text) and **Share** (FilledTonal) at the end.
  - The default level is **Can edit** for members and **Can view** for guests.
  - **Phone width** (decided 2026-11-28; the spec didn't say, the M3-correct behaviour was picked): the level button's label is one line and is never cut to make room, and **Cancel** and **Share** never shrink. When the level button and the two buttons don't fit on one line (a guest picked at "Can edit, properties read-only" on a 360–402 dp phone), Cancel and Share **wrap to a line of their own, 8 dp below, on the end edge** (M3: button labels don't wrap or truncate; actions that don't fit stack). Only a label wider than the whole line would be ellipsized, keeping its arrow. Before, the row squeezed Share into an empty pill at 402 dp. Test: `SharePickerPhoneScreenshotTest` (360 and 402 dp, light and dark).
- **Someone outside Ontic:** an info segment (`secondaryContainer`) between the field and the action row reads "Sam Reed isn't in Ontic and becomes a guest of Ontic Labs. Guests see this page, its subpages and the types they use." A workspace where guests are off shows the error in the field instead: "Guests are off for Ontic".
- **Unknown username:** the field's error line reads "No account @sam.r on Ontic cloud" (a red indicator and label). Typing again clears it.
- **After Share:** the snackbar "Shared with Mira Kovač. They'll see it in Shared with me", and the rows appear in the list.

### 1.4 Who has access (rows)

Connected list, rows 56 dp (min) with a 40 dp leading element; headline 16/24, supporting line 14/20 that wraps; trailing level button.

| Row | Leading | Headline · support | Trailing |
|---|---|---|---|
| **You** (first) | your avatar | "Jan" + tag **You** · "Admin via Ontic" / "Editor in Ontic Labs" / "@anna.n" with tag **Guest** | your level, static, with a tooltip saying why ("Organization admins always have full access") |
| **Admins via Ontic** | the organization's 40 dp rounded-square avatar (`tertiaryContainer`) | · "Owners and admins of the organization" (a personal workspace: "Owner") | **Full access**, static, tooltip "Can't be restricted" |
| **Everyone in Ontic Labs** (the members cap) | the workspace's 40 dp rounded-square avatar | · "6 members", "· via Projects" or "· changed here" | level button with the **cap**: **By role**, Can edit, Can view, No access |
| **People** (members first, then guests) | 40 dp avatar | name (+ tag **Guest**) · "@ben.h · via Projects" | level button |
| Groups (later) | group avatar | name · member count | level button |

- **The members cap menu** (A13 proposed (24): a cap, not a grant):
  - group label "Members of Ontic Labs, at most" (or "Limit set on Projects");
  - items:
    - **By role** ("Admins and editors: full · viewers: view", from `editorsMayShare`);
    - **Can edit** ("Editors can't share here");
    - **Can view** ("Editors can only read here");
    - **Can comment** (Later);
    - then, in its own group, **No access** ("Only the people and links listed", error text).
  - Lowering the cap always goes through **What changes** (§1.6).
- **A person's menu:**
  - group label "Shared on Projects" (inherited) or "Changed here · Can edit via Projects";
  - Full access ("Edit and share"), Can edit ("Edit, but not share"), Can comment ("Read and comment"), Can view ("Read only");
  - a second group:
    - **Restore Can edit via Projects** (when changed here);
    - **No access** for inherited rows ("Restricts Ben here and in subpages");
    - **Remove** for rows set on this page ("Back to their role" for members; "Removes this guest's access here" for guests).
- **Lowering yourself** asks first (A13: "lowering oneself asks first"), through What changes.
- **The schema note** under the list: "Guests see the types this page uses: **Budget line**, **Vendor**" (`ShareDialogModel.typesSharedAlong`; A16's closure). It shows when the page has guests or links, or when you are adding someone outside the organization.
- **Access through type shares** (`ShareDialogModel.typeShares`) gets its own rows after the people: "Anna Novak · via the type Budget line", with a static level (changed on the type's dialog, §2).

### 1.5 Why (explanations)

- A click on a row (or on your own row) opens a small dialog.
  - Title: "Why Ben can edit", "Why you have full access".
  - A connected list of **reasons** from `explainAccess` / `AccessExplanation`. Each reason has a 40 dp tonal icon tile, a headline ("Can edit via Projects"), a support line ("Shared with Ben on Projects by Jan, 3 October") and the tag **Decides** (`primaryContainer`) on the decisive reason.
  - A note follows: "The highest level wins. Limiting Everyone in Ontic Labs doesn't change what's shared with Ben."
  - Action: **Done** (FilledTonal).
- Kinds of reasons:
  - the role baseline, with the members cap and the page that sets it;
  - entries, on this page or "via <page>";
  - type shares ("via the type Budget line");
  - Admin via the organization;
  - a guest's reach ("Sees 3 pages: this page and its 2 subpages", `reachOf`);
  - a link's conditions.
- For an inherited link row the dialog says where it's set ("Can edit via Projects · created on Projects by Jan; covers its subpages") and how to change it.

### 1.6 What changes (preview before a restriction)

- **When:**
  - a change lowers access for **more than the one subject you picked**: the members cap, Everyone in Ontic, a link's audience narrowed, No access on a group;
  - or it lowers **your own** level or share right (`AccessChangePreview.lowersOwnAccess`, `losesOwnShareRight`).
- **Not then:** lowering or removing one person, changing a link's level, revoking a link. These apply at once with Undo (open question 4).
- **Content** (`previewCommand(command, actor, tree, affected)`):
  - Title: "Let members only view?", "Stop members from sharing?", "Restrict Everyone in Ontic Labs?".
  - Lede: "Only the people and links listed will have access to **Budget** and its 2 subpages."
  - Section **What changes**: one row per affected principal, You first, with the avatar and "Full access → no access · 3 pages" (`PrincipalImpact.pageBefore/pageAfter`, `pagesLost` / `pagesChanged`).
  - Section **No change**: the people whose own grants keep them in ("Ben Hartmann · Keeps can edit, shared via Projects") and "Admins via Ontic · Keep full access".
  - Note: "Counts only pages you can see" (the counts are bounded by the actor's visibility).
  - Actions: **Cancel** (Text), **Restrict** or **Limit** (FilledTonal).
- **Locking yourself out:**
  - Your row is drawn in `errorContainer`.
  - An error banner reads "You'll lose access to **Budget** and its 2 subpages. Your access comes from your role, so only an admin can give it back." Losing only the share right shows a warning banner: "You'll no longer be able to change who has access to Budget".
  - The lede adds "**Keep my access** adds you with full access first."
  - Actions:
    - **Restrict anyway** (error TextButton, start);
    - **Cancel** (Text);
    - **Keep my access** (FilledTonal; two commands applied as one: `SetEntry(page, User(me), Full)` then the restriction; gap G-SH3).
- Wide variant: 560 dp.

### 1.7 Links

- **Rows:**
  - leading: a 40 dp circle in `tertiaryContainer` with the audience icon (`public`, `login`, `groups`, `admin_panel_settings`);
  - headline: the audience, short because the zone header already says "Links" ("Anyone", "Signed-in users", "Members of Ontic", "Admins of Ontic"; menus and why dialogs use the long form, "Anyone with the link");
  - support: "Password · Until 1 December", "via Projects" or "Created by Jan";
  - trailing: the level button, then the **⋮** icon button (40 dp, a 20 dp `more_vert`) right after it.
- **Row menus** (the user, 2026-12-02; the same on every link row: the page dialog, the type dialog, Workspace settings → Sharing → Share links §7):
  - The **level button** holds only access. An own link: Can edit, Can comment, Can view, with the Properties panel beside them (§1.10). An inherited link (on a subpage): group label "Set on Budget", the levels (overriding them writes `Link(id) → level` here), then **Exclude from this link** ("Its holders don't see Q3 forecast or its subpages", `Link(id) → None`), with Undo; once excluded, **Include again**.
  - The **⋮** holds everything else, in this order, each where it applies: **Link settings**, **Copy link**, **Open page**, **Open sharing of <page>**, **Reset link** ("New address; the old one stops working"), and **Revoke** (error, its own last group). In the page dialog an own link has Link settings, Copy link, Reset link and Revoke (Open page is the dialog's own page); an inherited link has Copy link and Open sharing of Budget. A template link has no level: its row ends with the ⋮ alone.
  - **The row's own Copy icon is gone** (2026-12-02): with the ⋮ beside the level button, three trailing buttons left the 400 dp Links zone's headline a few letters wide. Copy link is the ⋮'s second item; copying any time (alternative A, G-SH1) is unchanged.
  - Revoke and Reset apply at once with Undo. An undone revoke brings the link back, but its anonymous sessions stay signed out (A25 revokes them), so holders open the address again.
  - An excluded inherited row says "Excluded from this page" and its level reads No access.
- **Create link / Link settings:** opens **inside the Links zone** (compact: the whole screen). It slides in on the shared axis X (30 dp, `defaultSpatialSpec`). The zone header becomes a back arrow (its glyph on the start edge, measured 16) and the title: "New link", the audience ("Anyone"), or "Link created". The people zone stays as it was.
  1. **Link** (shown when an address is available): a URL segment (`surfaceContainerHighest`, mono 14 sp, `cloud.onticlabs.io/s/Rf8sW2kq0VnD`) with a trailing tonal **Copy**.
  2. **Who can open it:** a radio list of the four audiences, each with a description ("No account needed"; "Anyone with an account on Ontic cloud"; "Members of the organization Ontic"; "Owners and admins of Ontic") and a trailing audience icon.
     - Audiences not allowed are disabled rows whose reason is the support line: "Public links are off for this server" (server, organization or workspace setting); "Only in organization workspaces" for Members; guests never get Anyone.
     - Changing the audience of an existing link applies at once ("Saved. People without the new audience lose access at once").
  3. **Access:** a connected list of three rows (user, 2026-12-02): **Link holders** with the button group **Can view | Can edit**; for page links **Properties** and **Comments**, each with a level button and menu like a person's level. Properties: Can edit (only while Link holders is Can edit, else disabled with "Needs Can edit"), Can view, Hidden; a link at Can view shows stored edit as Can view. Comments: Can comment ("Read and comment") or Can view ("Read only"); it is the link's level (Can view + Can comment = level `comment`), so at Can edit it reads Can comment, disabled, with "Included in Can edit". With Anyone and Can comment the row says "Only holders who are signed in" (anonymous holders only read, comments.md §5). Picking Can view in Link holders from Can edit drops commenting. The compact (full-screen) editor shows the same rows.
     - **Untouched follows the audience, touched sticks.** Until the user changes a checkbox, the rows show the audience's default (§1.10 "Defaults") and follow audience changes live; Create sends no `propertyAccess`. Once changed, the value is explicit: Create sends it, an existing link applies it at once (`updateLink` with `propertyAccess`), and later audience changes keep it. An existing link opens explicit when its value is stored (`LinkSummary.propertyAccessExplicit`), else it follows its audience. The link's level-menu Properties panel shows the same effective value, and a change there makes it explicit too.
     - There is no way back to "follows the audience" once touched (the user didn't ask for one; the server would need a "clear" field in `UpdateLinkRequest`).
  4. **Conditions:**
     - **Password**: a switch row; when on, **Password** (with a show toggle) and **Repeat password** fields. Errors: "Use at least 8 characters", "The passwords don't match".
     - **Expires**: a switch row; when on, a full-width button group **1 day | 7 days | 30 days | Pick a date**. The date picker is the M3 one, bounded by the server's longest link lifetime. The row's support line shows the date. On a server with a longest link lifetime (`linkRules.maxLifetimeDays` in the dialog's response), a link that would last longer (no expiry when created or switched off, or a later choice) isn't saved: a small dialog **"Links expire on this server"** says "This server lets links last at most N days." with **Cancel** (Text: nothing saved, the link unchanged) and **Expire on <date>** (FilledTonal; the latest allowed day in the account's date format), which saves the link expiring then (the user, 2026-11-30). A limit set after the dialog loaded comes back as the server's `expiryTooLate` refusal; the dialog reloads its rules and shows the same prompt.
     - **Show the title in link previews**: a switch; only for Anyone (A25 proposed (48)).
  5. **Manage** (existing links):
     - **Reset link** ("The old address stops working. People who aren't signed in need the new one; people who saved the page keep it." Decided by the user 2026-11-30: anonymous sessions and their unlocks end, signed-in people's kept links stay);
     - **Revoke link** ("Stops working at once, for everyone who has it", `errorContainer` tile);
     - the note "Created by Jan · last used 2 hours ago".
- **Actions,** pinned at the bottom of the Links zone: Cancel and **Create link** (FilledTonal) while creating; **Done** afterwards; none for an existing link, whose changes apply at once (back returns to the list). After Create, the page becomes "Link created" with the URL segment on top and the snackbar "Link created".
- At most 10 links per page (A24 proposed (44)). The 11th Create shows the error banner "A page can have at most 10 links".
- **Copying later (alternatives: switch "Copy link"):**
  - **A · Any time (recommended):** Copy on every row (since 2026-12-02 in the row's ⋮), the URL on the settings page. The server keeps the token **sealed** (encrypted with the server key) next to its hash and returns it only to Full holders (gap G-SH1).
  - **B · Shown once:** A24 as written stores only the hash, so the address can be copied only right after Create or Reset. The settings page says "Address shown when the link was created · Reset the link to get a new address", and a note under the list says the same.

### 1.8 View as

- **View as** (a TextButton in the top zone, next to close; on compact the top bar's `visibility` icon) opens a menu "See this page as":
  - **Anna Novak** (Guest · can view) and **Ben Hartmann** (Member · can edit): the people with access;
  - **A viewer in Ontic Labs** (the members baseline at the Viewer role);
  - each link ("Anyone with the link · Can view · password").
- Picking one closes the dialog and shows the app **as that subject, within the caller's own visibility** (`viewAs(subjectFacts, callerPolicy)`, API `GET …/access/preview?subject=`):
  - a `tertiaryContainer` banner (16 dp corners, as the sync banner) under the top bar: "Viewing as **Anna Novak** · can view · 3 pages", with **Exit**;
  - the rail shows only their tree, under "Shared with Anna";
  - the editor is read-only at their level, with their level tag;
  - computed values are recalculated over their pages (Total 58,900 € instead of 67,900 €, with "Calculated from pages you can see");
  - hidden references are labels only (§4).
- Nothing is sent as the subject. Exit, Escape or Share return to the dialog.

### 1.9 Without full access

- The People zone lists **Who has access** read-only: your row first, then the people and groups with static levels. The note reads "Only people with full access change who has access".
- The Links zone keeps its place, so the card's shape doesn't change. It shows only the line "Only people with full access see and manage links" (A26: no links for them).
- On compact the button group is hidden; only the People view shows.
- There is no picker, no View as, no Create link and no level menus. Rows still open their why.

### 1.9a Offline (UI nitpicks, 2026-12-01)

- When the dialog can't load (offline: "You're offline. Sharing needs a connection.", supporting text in `error`), the
  message is **centred in its zone**, vertically and horizontally, with 24 dp above and below it: the People zone on
  the card (whose height follows the Links zone next to it) and on the phone, and the Publish tab's status zone the
  same way. It no longer sits at the top of a mostly empty zone.

### 1.10 Property access for people outside the workspace

> Status: **approved by the user 2026-11-21** (round 3). **Reference HTML: `Protiki/property-access/property-access.html`** (frozen copy of `mockups/property-access.html`). Properties side: [ui-properties.md](ui-properties.md) "Restricted viewers".

Applies to every subject **without workspace access** to the page: guests, link holders, organization members not in this workspace. Workspace members: menus and rows exactly as before.

- **Per share:** *Can view properties* (off: only types and tags show) and *Can edit properties* (only with Can edit; needs Can view properties). Wire: `propertyAccess` `hidden` | `read` | `edit` on each row and link, with `outsideWorkspace` and `fromOrg`; set with the same call as the level.
- **Level menu = two connected panels** (`HikiPanelMenu`), for person rows, the picker's level button with such people picked, and every link:
  - Left: the levels and actions as before (Full access / Can edit / Can comment / Can view; Restore, Remove or No access; the link actions).
  - Right: the group label **Properties**, then plain checkbox items: an M3 checkbox (18 dp box in a 40 dp state layer, in the 20 dp icon slot, so labels share the items' start edge), checked in the menu's selected colours (`tertiary` / `onTertiary` vibrant), no fill on the row, label in the item style. The whole row toggles; the menu stays open.
    - *Can view properties* · "Off: only types and tags show".
    - *Can edit properties* (Can edit only) · "Off: values are read-only"; disabled (M3 38 %, `onSurface` box) with "Needs Can view properties" while view is off. View off turns edit off; view on again leaves edit off.
    - Full access: both checked and disabled, "Included in Full access". No access: no right panel.
  - **Side by side** (280 dp | 264 dp, top-aligned, 2 dp apart); **stacked** below 600 dp windows (both min(320 dp, window − 16 dp)).
  - **Corners** (measured from the panels' heights): every corner along the shared edge is 8 dp, the shorter panel's bottom corner there included; 16 dp only on free outer corners (the menu's outer corners and the taller panel's bottom corner on the shared side). Either panel may be the taller. Stacked: 16 dp on top of the levels and at the bottom of Properties.
  - A level pick keeps the menu open (Escape or a click outside closes it; Remove and No access close it as before); only the right panel's content changes and its height animates (fast spatial).
- **Rows:** the supporting line appends "Properties hidden" or "Properties read-only" when restricted (nothing when all is allowed): "@anna.n · Properties read-only · via Projects". Links put it first: "Properties hidden · Password · Until 1 December". The picker's level button names it too: "Can edit, properties read-only". Organization members outside the workspace get the tag **From <organization>** ("From Ontic") instead of Guest.
- **Defaults** for a new share: guests Can view properties on, Can edit off (guests start at Can view); organization members outside the workspace Can edit with both on; with both kinds picked, the guests'. Workspace members: Can edit as before.
- **Link defaults depend on the audience** (decided by the user 2026-11-21): Anyone with the link and Signed-in users → properties **hidden**; Members of <organization> and Admins of <organization> → **Can view properties**. Edit is never on by default. A link whose property access was never set explicitly (stored null) keeps following its audience; once set (link editor §1.7 section 3, or the level menu's panel) it is stored and kept.
- **Note** under the people list (`tune`), while the page has guests, links or people outside the workspace: "Guests, links and people outside this workspace see and change properties as set in their level menu".
- Snackbars: "Anna Novak: Can edit, properties read-only", "Anyone: Can view, properties hidden"; Undo when something is taken away.
- **Changed here / Restore** name the inherited property summary when it differs: "Restore Can edit, properties read-only via Projects". A "changed here" override sends both level and property access; a plain level change keeps the stored value.
- **Groups and Everyone in <organization>** without a workspace role (the server's `outsideWorkspace`) get the panel and the row text too, behind `PROPERTY_PANEL_FOR_GROUPS` (on; user decision pending).
- **Implementation (2026-11-21):** wired to the share API (accounts.md A16): rows' `propertyAccess`, `inheritedPropertyAccess`, `outsideWorkspace`, `fromOrganization`; links' `propertyAccess` / `propertyAccessHere` / `propertyAccessExplicit` (2026-11-21); `setEntry`, `createLink` (only when touched) and `updateLink` carry `propertyAccess`. The picker sends what its level button shows for people outside the workspace.

## 2. Share on a type (A26 "Type shares")

- **Opens from:** the type's Share action (type editor header, a database's type menu). Only workspace Admins may share types (A24, A13); others see the dialog with a lock banner ("Only admins of Ontic Labs share types. Ask Jan to share Budget line.") and disabled choices.
- **Frame:** the card of §1.1 with the same breakpoints. The top zone shows "Share" and the **type**: a 40 dp tile with `category`, "Budget line" at 22/28, and "Type · 24 pages".
- **The choice:**
  - **Split (≥ 882 dp):** a connected button group **Its pages | As a template** (`table_view`, `content_copy`) at the end of the type's row in the top zone. It opens on Its pages. The two zones below change with it:

    | | People zone (left, `minmax(400, 1fr)`) | Links zone (right, 400 dp) |
    |---|---|---|
    | **Its pages** | picker pinned; the warning banner, **Who sees every Budget line**, notes | "Links" + Create link; type links ("Anyone · Opens as a table · Until 1 December") |
    | **As a template** | the info banner, **Included**, **Types it uses** | "Links" + Create link; template links. The editor: the URL after creation, **Who can import**, **Conditions**; its actions pinned at the bottom |

  - **Stacked and compact:** the choice is a **first step**, because a second button group stacked on People | Links would be one level too many. Two 72 dp link rows with 40 dp tiles and chevrons: **Share a view of its pages** ("Every Budget line page, live, as a table") and **Share the type as a template** ("Its properties, formulas and views, to copy. No pages"). The chosen one slides in (shared axis X) with a back arrow, and the path then reads "Type · its 24 pages" or "Type · as a template".
    - **Its pages** gets the **People | Links · 1** button group, as a page does.
    - **As a template** is one scrolling view: Included, then the Links header and list; a new link's editor has Create at the bottom (compact: in the top bar).
  - This replaces round 0's "Type choice" switch: the button group where there is room, the steps where there isn't.
- **Its pages:**
  - the warning banner "Shares whole pages, including properties of other types" (A26, G10);
  - the people picker (as §1.3; Everyone in Ontic offered);
  - **Who sees every Budget line**: you, then a row per type grant with a level button.
    - The menu has a group **Every Budget line page** (Can edit, Can view, Can comment Later), a group **The type itself** with the checkable item **Can change the type** ("Properties, choices and formulas", the schema facet: `SetTypeGrant(type, subject, schema = Edit, pages)`), and **Remove**.
    - The row's support says "· can change the type" when that is on.
  - Note: "Members already see every Budget line they can reach in the page tree".
  - **Links** (type links, `LinkTarget.TypePages`, "Opens as a table"), with the link editor of §1.7;
  - the schema note.
- **As a template** (`LinkTarget.TypeTemplate`):
  - the info banner "People import a copy into a workspace of their own. Nothing stays connected.";
  - **Included**: Properties and formulas (always on, a disabled switch; "8 properties, 2 formulas"), Description page, Saved views ("Table, By category, This quarter");
  - **Types it uses** (`dependsOn`): Vendor ("Used by the property Supplier"), Project, as switches;
  - **Who can import**: the audience radio list;
  - **Conditions**: Password, Expires;
  - footer Cancel and **Create link** (FilledTonal). After creation, the URL segment with Copy.
  - **Opens on the list** (the user, 2026-12-02; was straight into a new link's editor, which hid the existing links): the zone is the page dialog's Links zone, its header "Links" with **Create link** on its right, over the type's template links (audience, conditions, and the ⋮ with Link settings, Copy link, Reset link, Revoke; "No template links yet."). Create link opens a new editor; in it, as in an existing link's settings, the header has the back arrow and the editor's title, and Cancel, Done and Escape return to the list.
  - **Add to workspace** (the user, 2026-11-24): pinned at the bottom of the Included zone, always visible (stacked and compact: the foot, above the editor's actions): the workspace as a level button (its text on the rows' 16 dp inset; a menu "Add a copy to" when there are several) and **Add to workspace** (FilledTonal, its end on the 24 dp content edge). Measured at 1440 × 900: bar bottom = zone bottom − 24, button end = zone end − 24, workspace text = the Included heading's text. **Anyone who can see the type** (the user, 2026-11-24; was Admins only), into any of their workspaces where they may create types: for non-admins "As a template" is enabled, the link zone stays read-only (template **links** still need Admin) and the Included zone with Add to workspace works. The same import as a template link (`POST …/types/{typeId}/template/import`), with the chosen Types it uses, the description page and saved views per the switches; the server keeps it to what the caller may see. Snackbar "Added Budget line to Personal".
  - **Description page** (the user, 2026-11-24): a working switch, on by default when the type has one ("Copied to the new type"); without one, disabled: "This type has no description". Its blocks are copied onto the new type's description page; database blocks in it are left out.
  - **Saved views** (the user, 2026-11-24): only **self-contained** views travel: the query and Custom… footer formulas must work with the template's types alone (type and property ids rewritten to the imported ones, a renamed type "Book 2" rewritten in the formulas, columns of properties left out dropped). A view that needs a Type it uses travels only while that type is switched on. Supporting text: the included names, then "· 2 views use other types" for the rest. On by default when any view can travel; disabled when none can. A target workspace without the saved-views right gets the types without the views.
- **Opening a template link** (A26): the gate needs a signed-in holder (also for Anyone), never keeps the link, and opens `/s/l/<linkId>` on the **import screen**: an M3 dialog card (28 dp, 24 dp padding) with "Add Budget line to a workspace", **Included** (a row per type: "8 properties, 2 formulas"; a note for properties left out), **Add to** (the holder's workspaces where they may create types, radio rows; personal first), Cancel and **Add to workspace**; then "Added to Personal" with Done.

## 3. Link password gate (served HTML; the approved login design)

- **Route:** `GET /s/<token>` → the gate when the link has a password this session hasn't unlocked (A25 step 3); `POST /s/<token>/unlock` with the CSRF token. It is server-rendered, works without script, and may use the one hashed first-party script, as `/login`.
- **Layout:** ui-login.md's card on `surfaceContainer`: left zone 360 dp (`surfaceContainerLow` / `surfaceContainerHighest`), 2 dp gap, right zone 440 dp (`surfaceContainerLowest` / `surfaceContainerHigh`), 28 dp outer and 8 dp inner corners, at least 480 dp tall, centred.
  - Left zone: the title block centred on the zone's full height; the server identity pinned 40 dp from the bottom. Measured: card 802 × 480, equal side gaps; title, lede and server avatar at 16, field and note at 16.
- **Phone:** one plain page on `surface` and the pinned bottom column: the server container (88 dp, `surfaceContainerLow`) and the action row above the keyboard.

| State | Left zone | Right zone |
|---|---|---|
| **Enter the password** | "Enter the password" (headlineLarge via `appTitle`), lede "The page shared with you is protected."; identity "Shared from · Ontic cloud · cloud.onticlabs.io" | One segmented field **Password** with a show toggle, focused; note "Ask whoever sent you the link for the password."; **Open** (filled) at the end |
| **Wrong password** | same | The field in error: red indicator, trailing error icon, error line "Wrong password" in the segment; the field cleared and focused |
| **Too many attempts** | same | Warning banner "Too many attempts. Try again after **14:32**" (live countdown with the script); field and Open disabled (A4's per-IP and per-link throttle; `/s/*` 60 per minute) |
| **Not found** (unknown, revoked, expired, trashed target, audience not met, public links off) | "Not found", "There's nothing here, or you don't have access to it."; identity overline "Server" | The 56 dp `search_off` tile and **Go to sign-in** (Text), or for a signed-in browser the account and **Switch account**. **Exactly** the generic 404 of ui-login.md, so nothing distinguishes the cases |
| **Sign-in needed** (audience Signed-in users, Members, Admins; signed out) | The normal `/login` with the lede "Sign in to open the page shared with you." | Username, Password, the reset note, **Sign in**. After sign-in the pending link (the `__Host-hiki_pending` cookie) continues; no token in the URL |

- The gate never shows the page title, the workspace or who shared it. A wrong password and an unknown token cost the same (Argon2id on a dummy hash).

## 4. The scoped link view (the web app for a link holder)

- **What it is:** the real web app in **scoped mode** (A25 step 5): the address becomes `/s/l/<linkId>`, and the app shows only the link's pages at the link's level.
- **Rail (desktop):**
  - **Header:** the workspace's 32 dp avatar and name ("Ontic Labs"), **not a button**: no switcher, no unfold icon (guests see the workspace's name and icon, Decided 10). Then the search icon button: search runs over the in-memory replica.
  - **Section "Shared with you"**: the link's tree only (`reachOf(Link).roots`: Budget › Q3 forecast, Vendors). There is no Trash and no New page; subpages can be created only with Can edit, under the link's pages.
  - **Footer** (anonymous): a 40 dp circle in `surfaceContainerHighest` with a `person` glyph, the name "Visitor" (or "Lukas (visitor)"; people using a link without an account are "visitors", "Guest" is someone with an account, decided 2026-11-30), the line "Not signed in", and a trailing **Sign in** TextButton. Signing in continues to the same link; it then becomes a kept link in **Shared with me** (A25 proposed (45)).
- **Top bar:**
  - the crumbs start at the link's root ("Budget"; hidden ancestors are never shown);
  - **presence**: 28 dp circles, guests with the `surfaceContainerHighest` circle;
  - the **level tag**: 24 dp, 8 dp corners, an icon and **Can view** (neutral) or **Can edit** (`primaryContainer`);
  - the sync icon and More.
  - No Share button (links never have Full).
- **Content:**
  - the normal editor at the link's level. Can view is read-only; Can edit is the value-only editor of A16 (schema menus disabled, "Only people who can edit the type Budget line can add choices").
  - **Hidden references** (A23): links to pages outside the link show the author's label in `onSurfaceVariant` with a dotted underline and a 16 dp `link_off` glyph, tooltip "Unavailable page", never the target's title.
  - Formulas over hidden pages show "–" with the tooltip "Unavailable page".
  - Totals are computed over the visible items, with an `info` marker whose tooltip says "Calculated from pages you can see". The marker shows for every principal who isn't complete, whether or not something was cut.
  - Database blocks show only visible items.
- **Name prompt** (Can edit links, anonymous):
  - title "Your name", lede "Others on this page see it. It's kept until you close this tab.", one field **Name**;
  - actions **Stay "Visitor"** (Text) and **Continue** (FilledTonal).
  - The name is stored in the session only (A25 proposed (47); gap G-SH4) and shown in presence and history as "Lukas (visitor)". When it asks is open question 7.
- **Not connected** (anonymous holders have no offline copy, A25 proposed (46)):
  - a warning banner under the top bar: `cloud_off`, "Not connected. Changes will be lost if you close this tab.", **Retry**;
  - the sync icon becomes `cloud_off` in `error`;
  - closing the tab while changes are pending asks first (`beforeunload`).
  - Editing still works into the in-memory outbox.
- **Phone:**
  - top bar: menu, the page title, presence, the level tag, sync;
  - the rail as the approved modal drawer, with the same header, section and footer;
  - the banner under the bar.
- **Signed-in holder:** the normal app with the user's own workspaces. The link appears in the rail's **Shared with me** section ("Budget" with an "Ontic Labs" tag), opens with the level tag, and is kept offline like any of the user's pages (A25 signed-in, A21 purge on loss).

## 5. Access-change notices (A21)

| Notice | Where and how | Actions |
|---|---|---|
| **You lost access to a page** (alternatives: switch "Lost access") | **A · In the pane (recommended):** the open editor closes; the pane shows the 56 dp `lock` tile, "You no longer have access to Budget" (headlineLarge via `appTitle`) and the lede "Someone changed who can see it. Ask whoever shared it with you if you need it again." The rail drops the page at once. **B · Dialog:** the app moves to the parent page and shows a small dialog with the same text | **Go to Projects** (tonal) (A) · **OK** (B) |
| **Lost access, with unsaved changes** | As above, plus a warning banner "3 of your changes on this page weren't saved." with **Export my changes** and **Discard** | Export my changes · Discard (B: Discard as an error TextButton at the start, Export my changes as FilledTonal) |
| **This page is now view-only** | The editor turns read-only; the level tag **View only** in the top bar; a warning banner under it: "This page is now view-only. 3 of your changes couldn't be saved." | **Export my changes** · **Discard** |
| **Export my changes** | A wide dialog: lede "3 changes to **Budget** couldn't be saved because this page is now view-only. They're only on this device." A mono 13 sp preview (16 dp corners, `surfaceContainerLowest`/`Highest`, max 180 dp, scrolls) of `recoverableChangesMarkdown` | **Discard** (error Text, start) · **Copy** (Text) · **Save as file** (FilledTonal, `download`; "Budget (not saved).md") |
| **Discard: confirm** | "Discard 3 changes?" / "They were never saved and can't be recovered." | Cancel · **Discard** (`errorContainer`) |
| **Refused after reconnecting** | A snackbar that stays until acted on: "3 changes couldn't be saved because you no longer have access" | **Export** (opens Export my changes) |
| **The page moved to another workspace** (only when the server says the user can view it there; move-across-workspaces.md §2.6) | As A: the editor closes; the pane shows the 56 dp `drive_file_move` tile, "This page was moved to Ontic Labs" (headlineLarge via `appTitle`) and the lede "“Budget” now lives in Ontic Labs. Links to it keep working." The workspace name comes from the account's list, else "another workspace". Unsaved changes add the warning banner as above. A moved page that isn't open: snackbar "“Budget” was moved to Ontic Labs" (several: "3 pages were moved to Ontic Labs"), Long, not on the device that moved it | **Open** (tonal; switches workspace and opens the page) · snackbar **Open** |
| **Lost the whole workspace** | The app opens another workspace; its pane shows the `domain_disabled` tile, "You no longer have access to Ontic Labs", "You were removed from the workspace. This device deleted its copy.", and the unsaved-changes banner | Export my changes · Discard · **Open Jan's notes** (tonal) |

- Saving the export keeps the changes until Discard (`discardRejected`). Nothing typed is lost silently.
- The notices merge: several pages lost at once read "You no longer have access to 3 pages" (`AccessNotice.lostPages`), with the list in the export.
- A link holder whose link was revoked gets the generic 404 on the next request. The open tab shows the pane notice "This link no longer works", with Export my changes when the in-memory outbox isn't empty.

### 1.11 "May add agents" on a share (decided 2026-11-30)

> Status: **built** (backend: branch `page-agents`; UI: branch `guest-invites-members`, 2026-11-30). The user chose
> alternative A of `mockups/guest-accounts.html`: **its own dropdown**, not a switch in the level menu.

- People and groups (never links or the members rows) may be allowed to add **their own agents** on this page and its
  subpages, like the grant; mostly for guests and others without the workspace-level permission.
- **Person rows:** an **agents dropdown** ("No agents" / "May add agents", the level button's look; menu items with
  "Their agents can't be added here" / "Their own agents can be added here and in subpages") **before the level**, so
  the levels stay aligned on the row's end. Only for callers with the share right (`canSetAgentFlags`) where agents
  exist; people allowed agents in the whole workspace (`mayAddAgentsInWorkspace`) show static "May add agents"
  (tooltip "Allowed in the whole workspace"); read-only callers see it only where it is on. Narrow rows (phone) put the
  two dropdowns on a line of their own under the name, on the end edge.
- **Add-person flow** (the user's layout): row 1 the people field | Agent (joined, always the field's height); row 2
  **Can edit | Agents | Cancel | Share** (the agents dropdown right of the level). It shows once a person or group is
  picked; the choice is sent with each `setEntry` (missing when not chosen keeps the inherited flag).
- **Guest invite** (guest-accounts.md Q2): the invite's page share row has the same two dropdowns.
- **Call:** `setEntry` with `mayAddAgents` true / false (missing keeps it), with the row's current level (an inherited
  row becomes "changed here"); "Anna can add their agents here", taking it away offers Undo.

### 1.12 Invite a new guest (guest-accounts.md Q2, decided 2026-11-30)

- Typing a name no account has and pressing Enter: with `mayInviteGuests`, the picker shows a segment **No account named
  “lukas.g”** · "Invite them to Ontic as a guest" · **Invite as guest** (text button) instead of the field error;
  without it, the error adds why (`guestInviteRefusal`: "Only owners and admins invite guests in Ontic", "You've invited
  20 guests, the most members may").
- **Invite a guest** replaces the People zone's content (cross-fade; the card doesn't re-animate): back + title; the
  lede "**lukas.g** isn't on Ontic. A guest account sees only what's shared with it…"; **Username** (prefilled from a
  typed username, empty for an email: they choose one); **Access**: the page row "This page and its subpages" with the
  agents and level dropdowns (Can edit / Can comment / Can view, never Full). The level button opens the two-panel
  level menu (levels | **Properties**, as the picker's for people outside the workspace, §1.10; 2026-12-02): "Can view
  properties" / "Can edit properties" start at the guest default (Can view properties), a level pick keeps the menu
  open, and the button names the result like the picker's (`accessSummary`: "Can edit, properties read-only"). The
  choice is sent as the share's `propertyAccess` (`hidden` | `read` | `edit`); **Remove the account** Never | In 30 days | In 90 days;
  **Link expires** In 1 day | In 7 days | In 30 days; foot Cancel · **Create invite link** (tonal).
- Created: **Invite link ready** with the link and Copy, the warning "Shown once…", and the facts ("Single use · guest
  account · expires on … When they join: Can view on **Budget**", the level with its property restriction); foot **Done**. Refusals: the username's on the field,
  others in an error banner.

## 7. Workspace links (Workspace settings → Sharing → Share links)

> Roadmap "View Workspace Links", approved 2026-12-02 with every recommendation of `mockups/workspace-links.html` (Q1–Q8): "An option to view public links in the current workspace. Admins get all links, their own first, and users get links they have created."

- **Where:** Workspace settings → **Sharing** starts with a **Links** group: one tall row **Share links** (`link` in a tertiary tile; "Every link in Ontic Labs, yours first" for Admins, "The links you created in Ontic Labs" otherwise; a chevron) that opens the page one level deeper, as a group under Members & Groups (shared axis X; back and the "Sharing ›" crumb return). Sharing's subtitle reads "Ontic Labs · links, publishing and agents". The command palette has **Workspace: Links**. Shown where the workspace has members (hosted servers), as Members & Groups.
- **The page:** the page head "Share links" with the crumb "Sharing ›" and the subtitle "Ontic Labs · 9 links, 4 yours" (Admins) or "Ontic Labs · the links you created"; a 48 dp search field (full corners, `surfaceContainerHighest`, "Search pages and people" for Admins, "Search pages" otherwise) that filters by page title, type name, creator and audience as you type.
- **Sections:** **Your links · n** first; for Admins then **one section per person** ("Mira Kovač · 2") in the server's order. In each, working links first, then expired and switched-off ones with their tag (§1.7's order). Revoked links are not in these sections.
- **Rows** are §1.7's link rows, with the page in front: the audience tile; the headline is the **page's title** (a type's name with a **Type** or **Template** tag; "A page you can't open" when the caller can't see it); the support line "Anyone · Password · Until 15 December · Used 2 hours ago" (the short audience, as §1.7) ("Never used", "Opens as a table" for type links); trailing the level button (levels and Properties) and the ⋮ (Link settings, Copy link, Open page, Open sharing of <page>, Reset link, Revoke). On phones the trailing part goes under the text when the row is too narrow. A click opens Link settings.
- **Read-only rows:** a creator who lost Full on the page since sees the link with "Read-only: you no longer have full access" first in its support line, the level as plain text, and a ⋮ with Open page, Open sharing of <page> and Revoke only (the server lets a link's creator revoke it, accounts.md A24).
- **Revoked · n:** a collapsed section at the end (a 40 dp header row with a chevron that turns over); open, the revoked links dimmed, "Revoked 25 November" and (Admins) "by Mira Kovač", with a **Restore** text button where the caller may manage the link, and the note "Revoked links stop working at once. Restore brings the same address back; after 30 days they're gone." Revoked links are kept 30 days (accounts.md A24).
- **Link settings:** the share dialog's own link editor (§1.7 steps 1–5, the same component and state) in a 560 dp dialog over Settings, titled with the page's title, with **Done**; on phones full screen with a back arrow. A revoke inside the editor closes it; the list reloads after every change.
- **Empty:** a 64 dp `link` tile, "No links yet" (`titleLarge`) and "Nobody has shared a page of Ontic Labs with a link yet. Links people create in a page's Share → Links show up here." (members: "You haven't created any links in Ontic Labs. …").
- **Motion:** none beyond the page's slide in and out, the rows' hover and the Revoked chevron (the user, 2026-12-01: "animate as little as possible").
- **Backend:** `GET /api/v1/w/{id}/links/overview` (accounts.md A24 "The workspace's links"); the row actions use the link routes of §6.

## 6. Backend: what each screen reads and calls

| Screen element | Function (accounts.md "UI-facing API") | Milestone |
|---|---|---|
| Share button shown, read-only dialog | `AccessPolicy.capabilitiesOn(page)` → `PageCapabilities(view, share, …)` | M8.1 |
| Rows: you, members cap, people, inherited "via", changed here | `shareDialog(page, policy)` → `ShareDialogModel(yourAccess, members, people, typeShares, typesSharedAlong, canShare)`; raw `effectiveEntries(page, tree)` | M8.1 |
| Level menus enabled, why a row is locked | `ShareRow.editable: CommandVerdict` (`NeedsFullAccess`, `LinkCannotHaveFull`, `DescriptionPage`, `TooManyEntries`, `NotVisible`) | M8.1 |
| Change a level, restrict, remove, restore inherited, exclude a link | `AccessCommand.SetEntry(page, subject, level?)`, checked with `AccessPolicy.authorize`, applied by the server's `applyAccessCommand` (JSON API with M8.4/M8.5) | M8.1, M8.3 |
| Why | `explainAccess(facts, page, tree)` → `AccessExplanation(level, reasons, decisive)` | M8.1 |
| What changes, lock-yourself-out | `previewCommand(command, actor, tree, affected)` → `AccessChangePreview(verdict, actor, affected: PrincipalImpact…, lowersOwnAccess, losesOwnShareRight)` | M8.1 |
| Guest reach ("Sees 3 pages") | `reachOf(facts, tree)` → `AccessReach` | M8.1 |
| People picker | `GET /api/v1/w/{id}/people?query=` → `PeopleResponse(PersonSummary(userId, username, name, kind))` (members by prefix, plus the exact username) | built M8.4b |
| Links: list, create, change, reset, revoke | `LinkSummary(linkId, pageId, level, audience, hasPassword, expiresAt, createdBy, lastUsedAt)`; `POST/PATCH/DELETE …/links` | M8.5 |
| Workspace links (§7) | `GET …/links/overview` → `WorkspaceLinksResponse(links, seesAll, you)`, `LinkSummary.targetTitle`, `mayManage`, `revokedAt`; `POST …/links/{id}/restore` | 2026-12-02 |
| View as | `viewAs(subjectFacts, callerPolicy)` → `AccessMap`; `GET …/access/preview?subject=` | M8.1, M8.5 |
| Type share: pages, schema facet, type links, template | `AccessCommand.SetTypeGrant(type, subject, schema, pages)`; `LinkTarget.TypePages`, `TypeTemplate`; `GET /api/v1/templates/{linkId}`; `planImportTemplate` | M8.1, M8.6 |
| Gate | `GET /s/<token>`, `POST /s/<token>/unlock`; `link_unlocks`; A4 throttle | M8.5 |
| Scoped view | `GET /api/v1/session` → `{kind, workspaceId, rootPageId, level}`; `reachOf(Link).roots`, `AccessReach.schemaTypes`; `capabilitiesOn` | M8.1, M8.5 |
| Notices | `SessionSync.accessNotice` (`lostPages`, `nowViewOnly`), `consumeAccessNotice`; `explainRefusedChange`; `recoverableChangesMarkdown`, `SyncStorage.rejectedOperations()`, `discardRejected` | M8.2, M8.3 |

**Gaps (for accounts.md):** all seven closed in M8.5 (accounts.md "Built in M8.5"): G-SH1 sealed tokens and `GET …/links/{id}/address`; G-SH2 `AccessReasonRow.setByName/setAt`; G-SH3 `POST …/access/commands` applies a batch as one; G-SH4 `PATCH /api/v1/link-session`; G-SH5 `TemplateOptions`; G-SH6 `role:viewer|editor` through core `syntheticMemberFacts`; G-SH7 `GET …/types/{typeId}/share` → `TypeShareDialogResponse`.

- **G-SH1:** **Copy link later** needs the token kept sealed (server-key AEAD) beside `tokenHash`, returned only to Full holders (`GET …/links/{id}/address`). Without it, alternative B.
- **G-SH2:** **Why** quotes who set an entry and when ("by Jan, 3 October"). `AccessEntry` has neither; derive them from `access_log` or store `set_by`, `set_at` on `access_entries`.
- **G-SH3:** **Keep my access** applies two commands with no window between them: an `AccessCommand.Batch` (or `SetEntries`), authorized against the state after the first.
- **G-SH4:** the anonymous holder's display name: `PATCH /api/v1/session {displayName}` (≤ 40 characters, session only), carried into presence and `author_link_id` history labels.
- **G-SH5:** `TypeTemplate(typeId, options)`: define `options` as `{description: Boolean, savedViews: Boolean, dependencies: Set<TypeId>}`.
- **G-SH6:** View as for "a viewer in Ontic Labs" needs a synthetic subject (the members baseline at a role) in `GET …/access/preview?subject=role:viewer`.
- **G-SH7:** the type share dialog lists type grants per subject: a `typeShareDialog(type, policy)` model alongside `shareDialog`.

## Decided (the user, 2026-11-17: all recommendations accepted with the approval)

The questions as they were asked, each decided as recommended:

1. **Column widths of the split:** people flexible (`minmax(400 dp, 1fr)`, up to 558 dp) and links fixed at 400 dp, or two fixed widths (for example 480 + 400)? **Decided: flexible people, fixed links**: the people list holds the longer names and the level buttons; link rows need a fixed width so their audience, copy and level button never wrap differently between windows.
2. **The phone's starting view:** always People, or the view last used on any page? **Decided: always People**, remembered only while the dialog is open (as asked): most visits add someone.
3. **Copy link:** A (any time, the token kept sealed, G-SH1) or B (shown once, hash only, as A24 is written)? **Decided: A**: copying an existing link is the most common sharing action, and the sealed token is readable only by Full holders, under the same key as the cursors.
4. **When What changes asks:** only for changes that take access from more than the picked subject or from yourself (members cap, groups, audience narrowing), with Undo for the rest; or for every lowering? **Decided: as written**: a dialog for every lowered person would train people to click through it.
5. **The link editor on wide windows:** inside the Links zone (people stay visible beside it) or as a small dialog over the card? **Decided: inside the zone**: one rule, edits live in their zone and explanations are dialogs (§1.2a).
6. **Lost access:** A (in the pane, where the editor was) or B (a dialog)? **Decided: A**: it stays until you navigate away, holds the export banner, and doesn't interrupt typing elsewhere.
7. **Name prompt for edit-link holders:** ask on the first edit, before the first change is sent, or on opening the link? **Decided: on the first edit**; view links never ask, and "Stay 'Visitor'" is always one click.
8. **Default link audience:** **Members of Ontic** in organization workspaces and **Signed-in users** in personal ones, never Anyone by default? **Decided: yes**: a public link should be a deliberate choice.

## Smaller proposals (no answer needed unless you disagree)

- "via <page>" instead of A26's "From <page>", matching "Admin via Ontic".
- The members cap reads **By role** when unset, and its menu says what each role then gets.
- Link passwords: at least 8 characters, with a repeat field (ui-login.md: new passwords get one), hashed with A1's Argon2id parameters.
- Expiry choices: 1 day, 7 days, 30 days or a date, never beyond the server's longest link lifetime (ui-admin.md Access rules).
- Revoke and Reset apply at once with Undo, as in the admin panel's Share links.
- The schema note appears only when guests or links exist, or when someone outside the organization is being added.
- Ctrl+Shift+S opens Share; Escape closes the topmost menu, then a small dialog, then the link editor (back), then the dialog.

## Mockup-only behaviour

- People, pages, counts and tokens are fixed; levels resolve with a small in-page `effectiveFor` that mirrors A14 for the six members.
- "Would open …" snackbars stand in for navigation (Projects' sharing, the date picker, sign-in).
- Menus approximate `HikiMenu`; the Compose component is the source of truth.
- Every state is reachable from the bar; **Reset state** re-applies it after you've clicked around.
