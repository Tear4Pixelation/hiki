# Snackbar

The app's one snackbar: `ui/snackbar/HikiSnackbar.kt` (`HikiSnackbar`, `HikiSnackbarHost`, `HikiSnackbarDefaults`). Every snackbar of the app goes through it, so its look changes in one place.

**User decision** ([VISION.md](../../VISION.md) §3, review of the M6 backend proposals): snackbars look like a **vibrant floating toolbar**: pill shaped, compact (not the large M3 snackbar), the vibrant toolbar's colours, with an action button (Undo, or e.g. Keep separate); buttons are text-only. The M3 snackbar spec is outdated next to M3 Expressive, so the toolbar is followed instead. App-wide, one shared component.

Values marked **proposed** have not been seen by the user yet (implemented 2026-11-14, resized the same day; screenshots: `hiki/app/build/snackbar-screenshots/` from `HikiSnackbarScreenshotTest`).

## Look

**User feedback 2026-11-14** (on the first, 48 dp version with a filled action): as big as the M3 Expressive floating toolbar, and text-only buttons. Sizes therefore follow the floating toolbar spec as Compose Material3 1.5 encodes it (`FloatingToolbarTokens`, `FloatingToolbarDefaults`): container 64 dp, `CornerFull`, `ContentPadding` 8 dp on all sides, 4 dp between items, items 48 dp (icon buttons with a 48 dp touch target), 16 dp external padding. The formatting bar stays at its own 48 dp.

| Property | Value |
|---|---|
| Height | 64 dp, one or two lines (two 20 dp lines + 12 dp above and below fill it exactly) |
| Shape | full corners (32 dp): a pill at one and at two lines |
| Elevation | level 3 (6 dp shadow), as the formatting bar |
| Width | hugs the content; at most 480 dp (**proposed**), and the container's width minus 16 dp on each side |
| Message | Body Medium, 20 dp from the start (where a toolbar's first 24 dp icon sits: 8 dp padding + 4 dp touch slack + 8 dp), 12 dp above and below; at most 2 lines, then ellipsized (**proposed**) |
| Without buttons | 20 dp after the message as well |
| Button slots | 48 dp high (the toolbar's item size), 8 dp from the pill's end (content padding), 4 dp after the message and between buttons |
| State layer | 40 dp high pill (M3 small button / icon button) centred in the 48 dp slot, i.e. 12 dp inside the pill and concentric with it (32 − 12 = 20 dp radius); flat: hover 8 %, keyboard focus 10 %, press 10 %; no ripple |
| Action | **text button** (user decision 2026-11-14, also for Keep separate etc.): no container, Label Large, 16 dp horizontal padding |
| Close | only where the snackbar asks for it (`withDismissAction`): icon button, 48 dp slot with a 40 dp round state layer, Material Symbols Rounded `close` at 24 dp (the toolbar spec's icon size), description "Dismiss" |

### Colours

Always the **vibrant** colours of the formatting bar and its menus (`HikiMenuDefaults.colors(HikiColorStyle.Vibrant)`), also when `ui.colorStyle` is `standard` (**proposed**: the decision names the vibrant toolbar).

| Role | Token | Contrast on the container (baseline scheme, light / dark) |
|---|---|---|
| Container | `tertiaryContainer` | |
| Message, close icon | `onTertiaryContainer` | 7.2 / 7.2 |
| Action label | `onTertiaryContainer` (**proposed**) | 7.2 / 7.2 |
| State layers | the content's colour | |

Action colour (**proposed**): the spec's vibrant toolbar labels its unselected buttons in its container's "on" colour (`VibrantButtonUnselectedTextColor = onPrimaryContainer`), which for the app's `tertiaryContainer` bar is `onTertiaryContainer`. It has the most contrast; the label is set apart from the message by Label Large's medium weight. Alternatives rendered in `action-colours-light.png` / `-dark.png`: `tertiary` (5.0 / 5.5:1, looks faded next to the message in light) and `primary` (5.0 / 5.5:1, a different hue).

## Placement

- Bottom centre of the **content area**, 16 dp from its bottom (the toolbar spec's external padding). On wide windows that is the area right of the rail, so it never covers the rail's FAB; on narrow windows (below 600 dp) the FAB lives only in the modal sidebar, which covers the snackbar while open.
- Drawn above the page (editor, scrollbars).
- **Above the docked formatting bar** (touch): the editor reports the bar's top as `HikiSnackbarPlacement.bottomClearance` (through `LocalHikiSnackbarPlacement`, provided by the shell), and the snackbar sits 8 dp above it (**proposed**); 64 dp + 8 dp = 72 dp from the bottom with the bar's 16 dp margin. The change animates with `fastSpatialSpec`. The floating bar on pointer devices sits above the selection and is not avoided.

## Behaviour

Unchanged from before; queue and timing are Material 3's `SnackbarHostState` / `SnackbarHost`, with only the drawn snackbar replaced:

- One at a time; a new one waits until the current one is gone. The shell dismisses the current snackbar before showing an Undo or "couldn't be saved" snackbar, and on any undo/redo or trash restore, so an Undo always refers to the newest change ([ui-sidebar.md](ui-sidebar.md)).
- Durations: Short 4 s, Long 10 s, Indefinite; adjusted by the platform's accessibility timeout where there is one.
- Motion: fade with `MaterialTheme.motionScheme.fastEffectsSpec()`, scale from 0.8 with `fastSpatialSpec()` (M3's host, reading the theme's motion scheme); position changes with `fastSpatialSpec()`.
- Accessibility: polite live region, a dismiss action and the pane title (M3's host).

### Standing snackbar

A question or a progress that stays until it is answered (`HikiStandingSnackbar`) is outside the queue: `HikiSnackbarHost`
shows it only while the queue has been empty for 300 ms. An Undo that comes meanwhile takes its place at once, and it
returns afterwards. So it neither pushes a snackbar away nor makes one wait. It can have a second line (a size) under up
to two lines of message, and a progress: a 24 dp ring before the message and the percentage after it.

## Where it is used

All in `shell/AppShell.kt`:

| Snackbar | Action | Close | Duration |
|---|---|---|---|
| "“Title” moved to trash" / "… moved to trash, subpages kept" | Undo (through the undo stack, like Ctrl+Z) | — | Long |
| "1 change couldn't be saved" / "N changes …" ([ui-sync.md](ui-sync.md)) | Show (the unsaved changes dialog) | yes | Long |
| "Check spelling in English and German?" and its progress (web, [ui-spelling.md](ui-spelling.md)) | Not now, Download / Cancel / Later, Try again | — | standing |
| Storage warning at start (web without persistent storage) | — | yes | Indefinite |
| "Debug: no remote edit simulated …" (temporary) | — | — | Short |

The page properties ([ui-properties.md](ui-properties.md)) reach the same host through `LocalHikiSnackbars` (`ui/snackbar/HikiSnackbars.kt`, provided by the shell): "Removed “x”", "Removed Task. Kept 3 values as own properties." / "Removed Task and its values." / "Removed Task." with **Undo** (only if that change is still the page's newest undo step); "Re-attached 3 values from Book" with **Keep separate**; "“x” isn’t a number." without an action. Duration Long.
