# Typing with the on-screen keyboard on the web (iPad): research

Roadmap item "Typing with Onscreen Keyboard on Web" (High). Research 2026-11-27; fixes built 2026-11-28 (see "Status of the fixes" and the "iPad test checklist" at the end).

Reported on iPad, in Safari and in Firefox (both use WebKit on iPadOS), with the on-screen keyboard:

1. Enter (new line) scrolls the view up, and it scrolls back down once typing continues.
2. The keyboard does not always appear after tapping into text.
3. The formatting bar is often hidden below the keyboard. ui-formatting-bar.md says it should be docked above the keyboard on touch.

Setup: Kotlin 2.4.21, Compose Multiplatform **1.13.0-beta02** (`gradle/libs.versions.toml:9`). The web build is **wasmJs only** (`app/build.gradle.kts:24`) and uses `ComposeViewport` (`app/src/wasmJsMain/kotlin/io/hiki/app/Main.kt`). Compose sources quoted below come from `org.jetbrains.compose.ui:ui:1.13.0-beta02-sources.jar` (`webMain/…`) in the Gradle cache. I compared them with `1.13.0-rc01-sources.jar` from Maven Central.

## Summary

| # | Symptom | Root cause | Confidence | Proposed fix | Effort |
|---|---|---|---|---|---|
| 3 | Formatting bar hidden below the keyboard | iOS does not resize the layout viewport, so the canvas keeps its full height and part of it sits under the keyboard. The docked bar is placed at the canvas bottom with `padding(16.dp)` only and never reads `WindowInsets.ime`. Compose 1.13 already provides that inset on Safari through `visualViewport`. The bar is visible only when Safari happens to pan the page up, which is why it is hidden "often" and not always. | **High** | Add `windowInsetsPadding(WindowInsets.ime)` to the docked bar. Add the bottom inset plus the bar's height to the list's bottom padding. Optionally use Hiki's own inset that also listens to `visualViewport` `scroll` (see F3b). | **S** (F3a), S–M (F3b) |
| 1 | Enter scrolls up, then back down | Enter makes another block active. Hiki then builds a **new** `BasicTextField` in another list item. Compose web ends the old text-input session: it focuses the canvas and removes the hidden input element. It then creates a **new** hidden element, sets its position to **(0, 0)** and focuses it at once. The element is kept opaque on purpose so Safari can keep it visible, so Safari scrolls the page toward the top-left. The real caret position arrives a frame later, and the next keystroke makes Safari scroll back to it. A related open Compose issue, CMP-10568, says the keyboard closes and opens again when focus moves to another field from code, which moves the viewport too. | **Medium-high** (the mechanism is in the source; the device check is still to do) | F1a: keep one text-input session across block changes (one persistent field). F1b (cheaper workaround): small JS shim that sets the new hidden element's position before Safari scrolls to it, or focuses it with `preventScroll`. F1c: report upstream. | F1a **L**, F1b **S–M** |
| 2 | Keyboard does not always appear after a tap | (a) Tapping a block that is not being edited only sets `activeBlockId`. Its text field is created in the **next frame**, so `focus()` on the hidden element runs after the tap has ended, outside a user gesture. iOS WebKit shows the keyboard only for focus calls made during a user gesture, or when focus moves directly from one input to another. Whether it works depends on timing, which explains "not always". (b) Our Compose version is affected by **CMP-10971**: tapping a field that already has focus (for example after the keyboard-hide key) never shows the keyboard. It is fixed in **1.13.0-rc01**. Hiki's own tap path only calls `requestFocus()`, which does nothing on a field that already has focus. | (a) **Medium-high**, (b) **High** | F2a: upgrade to 1.13.0-rc01. F2b: on a touch tap on the active block, call `SoftwareKeyboardController.show()` synchronously. F2c: a JS focus target that is focused synchronously during the tap and keeps the keyboard open until Compose's element takes over. F1a fixes (a) as well. | F2a **S**, F2b **S**, F2c **M** |

Suggested order: F3a and F2a+F2b first (small, high confidence). Then the on-device test plan (below) with the debug overlay, to confirm #1 and #2a. Then F1b+F2c as one JS shim, or F1a if the shim turns out to be fragile.

## How Compose web text input works in 1.13.0-beta02

- **One hidden element per session.** `WebTextInputService.startInput` (`platform/WebTextInputService.kt:74-102`) creates a new `BackingDomInput` every time. The setter at `:48-52` disposes the previous one. `stopInput` (`:118-122`) disposes it, and `BackingDomInput.dispose` removes the element from the DOM (`platform/BackingDomInput.kt:115-118`). The element is a `contenteditable` `<div>`, or a `<span>` for single-line fields, with class `compose-backing-field` (`platform/DomInputStrategy.kt:259-306`). It is added to the canvas's layer root inside the shadow root (`window/ComposeWindowInternal.web.kt:362-363`).
- **Session lifetime = focus.** `WebTextInputSession.startInputMethod` (`window/WebTextInputSession.kt:35-62`) starts the input in a cancellable coroutine and calls `stopInput()` when it is cancelled. When a text field loses focus or leaves composition, its session is cancelled and its element removed. Before the removal, the window's override focuses the **canvas** so focus does not fall back to `<body>` (`window/ComposeWindowInternal.web.kt:378-387`).
- **Position at focus time.** `register()` sets the box to `(0, 0, 0, 0)` (`BackingDomInput.kt:59-62`). `startInput` then calls `showSoftwareKeyboard()`, which calls `focus()`, synchronously (`WebTextInputService.kt:92-101`). The only exception: when `currentTouchOffset` is known, the box is first moved to the touch point (`:94-100`). That offset is set only while a touch event is being dispatched (`ComposeWindowInternal.web.kt:949` set, `:1000` cleared). The real caret rectangle arrives later, through a `snapshotFlow` on `focusedRectInRoot` (`WebTextInputSession.kt:44-51`), and is applied with `updateHtmlInputBox` (`BackingDomInput.kt:101-108`). The CSS places the box with `position:absolute; left/top: min(var(--compose-internal-web-backing-input-*) …)` (`window/ComposeWindow.web.kt:133-139`).
- **Opaque so Safari keeps it visible.** For a plain caret the element stays `opacity: 1` (transparent text and caret colour). Compose does this on purpose so that Safari's keyboard avoidance scrolls the caret above the keyboard (`DomInputStrategy.kt:86-91`, the workaround for CMP-8611). That avoidance is also what scrolls the page toward the element when it sits at (0, 0).
- **Focus and iOS.** `BackingDomInput.focus()` (`BackingDomInput.kt:64-95`) calls `focus()` immediately and again in `requestAnimationFrame`. The code comment says Safari ignores focus calls made outside user interaction. It also cites WebKit commit `64ee64b`: since Safari 27 a newer focus request replaces the earlier one, and a request made in rAF counts as non-interactive. In beta02 the immediate `focus()` is skipped when the element is already focused (`:70`). **rc01 removes that condition** (the only web text-input change between beta02 and rc01, from a full `diff -r webMain`). That change is the CMP-10971 fix.
- **Tap handling.** Pointer events are passed to the scene synchronously inside the DOM handler, and `preventDefault()` is called when Compose consumed the change (`ComposeWindowInternal.web.kt:1010-1011`). Code that runs while Compose handles a pointer event (a `clickable`, a `pointerInput` block) therefore runs **inside** the browser's user gesture. Code in a later frame (`LaunchedEffect`, a newly composed node's `DisposableEffect`, `coroutineScope.launch`) runs outside it.
- **Insets.** `WebWindowInsetsManager` (`platform/WebWindowInsetsManager.kt`) provides `WindowInsets.ime`. It uses the VirtualKeyboard API in Chromium. On Safari and Firefox it uses `visualViewport` as a fallback (`:107-120`), and the height is `innerHeight - vv.height - vv.offsetTop` (`:225-229`), limited to the part that overlaps the canvas (`:140-152`). It listens only to the `visualViewport` **`resize`** event, not `scroll`. On iOS, Safari also pans the page while the keyboard is open (`offsetTop` changes, `scroll` fires), so the value can lag by the pan distance until the next resize.

Hiki's side:

- `index.html:5`: `<meta name="viewport" content="width=device-width, initial-scale=1.0">`. No `interactive-widget`, which Safari ignores anyway (see "Platform constraints").
- `hiki.css:1`: `html, body { width:100%; height:100%; overflow:hidden }`. The page cannot be scrolled by the user, but iOS still pans the visual viewport to keep a focused editable visible.
- **One text field, created only for the active block.** `PageEditor.kt:883-884` composes `ActiveBlock(…)` only for `block.id == editor.activeBlockId`. The `BasicTextField` inside (`PageEditor.kt:1592-1600`) is keyed per block (`remember(blockId)`, `DisposableEffect(blockId)`), and it lives in that block's `LazyColumn` item. `editor.blockField` (the `TextFieldState`) is shared, but the field node and therefore the Compose text-input session change whenever the active block changes.
- **Focus moves after composition.** `PageEditorState.activate` (`PageEditorState.kt:381-411`) sets `activeBlockId` and calls `focusTarget?.focusBlockField()`. If the new field is not composed yet, that only records a wish (`PageEditor.kt:357-363`). The new field asks for focus in its own `DisposableEffect` when it is composed (`PageEditor.kt:1438-1442`), and `requestAfterPointerEvent` asks again in a launched coroutine (`:385-390`). Both run after the tap or key event has finished.
- **Enter** → `handleFieldKey` → `editor.enter()` (`PageEditor.kt:1552-1560`, `PageEditorState.kt:896-905`) → `CompoundEdits.enter(…)` with a new block id. The new block becomes active, so the steps above happen again.
- **Touch tap on a block that is not being edited:** `awaitTouchDoubleTap` (`PageEditor.kt:1376-1418`) leaves single taps to the block's own handler. The block is activated during the tap, but its field appears one frame later.
- **Docked formatting bar** (`PageEditor.kt:980-993`): `FormattingBar(… modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp) …)`. No IME inset. The only use of `imePadding()` in the app is on the account screens (`identity/AccountLayouts.kt:373`). `touchMode` starts from `matchMedia('(pointer: coarse)')` (`platform/Platform.wasmJs.kt:8-11`) and then follows the type of the last pointer press (`PageEditor.kt:733-735`).

## Evidence per symptom

### 3. Formatting bar below the keyboard (high confidence)

- When the keyboard opens, iOS Safari does not resize the layout viewport. Only the visual viewport shrinks, and Safari may pan it. The canvas (`100%` of an `overflow:hidden` body) keeps its height, so its bottom strip is under the keyboard. Upstream issues: **CMP-6782** "Web [iOS]: Resize Canvas when open keyboard on iOS" (Open) and **CMP-8611** "TextField is covered by virtual keyboard" (Open, Major).
- Hiki docks the bar at that canvas bottom (`PageEditor.kt:982-993`) and never applies `WindowInsets.ime`. Compose 1.13 computes that inset from `visualViewport` on Safari and Firefox (`WebWindowInsetsManager.kt:115-117, 225-229`), so the value is there but nothing reads it.
- **Why "often" and not "always":** when the caret is low on the screen, Safari pans the page up to keep the opaque hidden element visible (`DomInputStrategy.kt:86-91`). That pan also lifts the canvas bottom, and with it the bar, partly or fully above the keyboard. When the caret is high, there is no pan and the bar stays hidden.
- The snackbar clearance (`PageEditor.kt:995-1003`) and the slash-menu `bottomLimit` (`:1038`) use `dockedBarTop`. Once the bar is lifted they follow automatically.

### 1. Enter: scroll up, then back down (medium-high)

What happens, step by step, from the source:

1. The Enter keydown reaches Compose through the hidden element (`DomInputStrategy.kt:116`). Hiki runs `editor.enter()`, which changes `activeBlockId`.
2. Next frame: the old `ActiveBlock` leaves composition, so the old field loses focus and its session is cancelled. `stopInput` focuses the **canvas** and removes the old element (`ComposeWindowInternal.web.kt:378-387`, `BackingDomInput.kt:115-118`).
3. The new `ActiveBlock` is composed and its `DisposableEffect` requests focus (`PageEditor.kt:1438-1442`). The new session's `startInput` appends a **new** element with box `(0, 0, 0, 0)` and calls `focus()` on it immediately (`BackingDomInput.kt:59-62, 77`). There is no touch in progress, so `currentTouchOffset` is unspecified and the box is not moved first (`WebTextInputService.kt:94-100`).
4. The keyboard is open and the new element is opaque (`DomInputStrategy.kt:91`), so Safari scrolls to show the newly focused editable. It sits at the **top-left** of the canvas, so the page moves **up**. Firefox on iPadOS uses the same engine and behaves the same.
5. A frame later the focused-rect flow moves the element to the real caret (`WebTextInputSession.kt:44-51` → `updateHtmlInputBox`). Safari does not scroll for a style change. On the next keystroke it shows the caret again, so the page moves **back down**. That matches "scrolls back down when typing continues".

Supporting points:

- **CMP-10568** "[Web] Mobile. The virtual keyboard jumps on programmatic TextField refocus" (Open, affects 1.12.0-beta03; assignee O. Karpovich). Moving focus from one field to another from code closes and reopens the keyboard. That makes the visual viewport resize twice, which is a second source of jumping.
- **CMP-7836** "Compose 1.8.0-beta01 weird scroll behavior" (Verified). It is the issue cited next to the double `focus()` in `BackingDomInput.kt:66-67`, so scroll problems tied to focus are known upstream.
- **CMP-7831** "[Web] Adopt PlatformTextInputService2" (Open, still a TODO in `WebTextInputSession.kt:38`). The input design upstream is still the old one: one element per session.
- Not the cause: Hiki's own `scrollBlockIntoView` (`PageEditor.kt:418-421, 1959-1972`). It only scrolls when the new block is outside the list viewport, and it scrolls the `LazyColumn`, not the page. Because the list does not know about the keyboard, it treats a block under the keyboard as visible. That leaves it to Safari's pan to bring the block into view, which adds to #1 and #3.

### 2. Keyboard does not always appear (medium-high, two causes)

**(a) Focus outside the user gesture when a block is activated by a tap.** The tap is handled inside the DOM `pointerup` (a gesture), but Hiki only sets state there. The field that should take focus is created in the next frame, and its `focus()` runs from `DisposableEffect` or `coroutineScope.launch` (`PageEditor.kt:357-363, 385-390, 1438-1442`). Compose's own comment says Safari ignores such calls (`BackingDomInput.kt:68, 85-89`). WebKit's rule (from Apple engineers, quoted in upstream discussions) is that programmatic focus without a user gesture does not raise the keyboard. The exception is a direct move from one focused editable to another while the keyboard is up. Outcomes:

- With no keyboard up (the first tap on a page, or after hiding it), the tap fails or works depending on timing. That is the "not always".
- With the keyboard up, the old element is replaced by the canvas first (step 2 above) and the new element is focused one or more frames later. If WebKit has already processed the blur, it starts closing the keyboard, and the later non-interactive focus can be ignored. That can also explain occasional keyboard loss after Enter.
- Related upstream: **CMP-8013** "Virtual keyboard doesn't open when focusing" (Verified), **CMP-7322** "Virtual keyboard doesn't open when using autofocus" (Submitted, still open), and **CMP-10294** "keyboard flashes open then dismisses — hidden input focus() race" (Verified in 1.12.0-beta03).

**(b) CMP-10971: tapping a field that already has focus never opens the keyboard.** "[Web] Mobile. iOS. Virtual keyboard doesn't open when using autofocus even with repeated taps". Affected versions: **1.13.0-beta01, 1.13.0-beta02**, 1.12.2. Target: **1.13.0-rc01** (Verified). Hiki hits this whenever the iPad's keyboard-hide key was used and the user taps back into the same block: the field still has focus, so beta02's `focus()` skips the native call (`BackingDomInput.kt:70`). Hiki's own touch path does not help. A tap on the active block leaves `awaitTouchDoubleTap` early (`PageEditor.kt:1406`), and `requestFieldFocus` → `blockFocus.requestFocus()` does nothing on a field that already has focus.

Other iOS issues fixed before our version and not relevant: CMP-10467 / CMP-10825 (iOS 27 keyboard does not open, fixed in 1.12.0-beta03 / 1.12.2 / 1.13.0-alpha02), CMP-10978 (fixed in 1.13.0-beta02), CMP-10519, CMP-10438.

### Related upstream risk

**CMP-10242** "(mobile) keyboard immediately closes when touching a clickable element" (Open, 1.11.0 to 1.12.0-beta03). If it shows up on the iPad, tapping a formatting-bar button could close the keyboard. Watch for it in the test plan.

## Fixes in detail

### F3a: lift the docked bar by the IME inset (S, high)

In `PageEditor.kt`, on the docked `FormattingBar` modifier: `.windowInsetsPadding(WindowInsets.ime.only(WindowInsetsSides.Bottom))` before `.padding(16.dp)`. Also add `WindowInsets.ime` bottom + bar height to the `LazyColumn` bottom padding while `touchMode`, so the last lines and the caret can be scrolled above the keyboard instead of relying on Safari's pan. This works on Android as well. Check that the editor's parent does not already consume the inset.

### F3b: Hiki's own inset that follows the pan (S–M)

Compose updates `ime` only on `visualViewport` `resize` (`WebWindowInsetsManager.kt:117`). If the device check shows the bar lagging after Safari pans, add a wasmJs `expect/actual` composable that listens to `visualViewport` `resize` **and** `scroll` and returns `max(0, innerHeight - vv.height - vv.offsetTop)` in dp. Use it instead of `WindowInsets.ime` on web. With F3a in place, the caret is normally above the keyboard already, so Safari pans less often.

### F2a: upgrade Compose to 1.13.0-rc01 (S, high for 2b)

Released 2026-11-18 on Maven Central and GitHub. The only web text-input change is the CMP-10971 fix (unconditional `focus()` in `BackingDomInput.focus`). It is a beta → rc step on the same line. Check the Material3 artifact pairing per `libs.versions.toml`. It does **not** change the per-session elements, the (0, 0) placement or the insets, so it fixes neither #1 nor #3.

### F2b: show the keyboard synchronously when the active block is tapped (S)

In the touch path, when the tap lands on the already-active block (`PageEditor.kt:1406`), call `LocalSoftwareKeyboardController.current?.show()` during the pointer handling. That calls `showSoftwareKeyboard` → `focus()` inside the gesture. With rc01 this is redundant with Compose's own fix. With beta02 it does nothing, because of the `isInputActive()` check, so do F2a first.

### F2c and F1b: a small JS shim (S–M, medium)

A `wasmJsMain` script, like `BackspaceInterceptor.wasmJs.kt` or a new file loaded from index.html (the CSP allows external scripts), that:

1. **Keeps the keyboard up during the frame between tap and field.** It provides one persistent, visually hidden `contenteditable` in the document. Hiki calls a `holdKeyboard()` function from code that runs while the tap is being handled: on web touch, in the code path that activates a block, synchronously. Focusing that element inside the gesture opens the keyboard. When Compose's element is focused a frame later, it is a direct editable-to-editable move while the keyboard is up, which iOS allows. Use `focus({preventScroll:true})` and place the holder where the caret will be, so it does not cause its own pan.
2. **Stops the jump to (0, 0).** It watches for `.compose-backing-field` elements added to the shadow root (a `focusin` listener in the capture phase on the canvas host, or a wrapper around `HTMLElement.prototype.focus` limited to that class). It stops the scroll on the first `focus()` of a new element: call the original with `{preventScroll:true}`, and/or copy the previous element's `--compose-internal-web-backing-input-*` values back before focusing, which is close to where the next block's caret will be.

This depends on Compose internals (class name, CSS variable names, shadow-root layout). Guard it with a version check and an "if not found, do nothing" path, and remove it once upstream fixes CMP-10568 or CMP-8611. The device test plan should confirm the mechanism first.

### F1a: one text-input session across block changes (L, high for #1 and #2a)

The thorough fix is to never end the session while the user is editing. Two options:

- A single `BasicTextField` placed **over** the active block's slot, outside the `LazyColumn`. The block item keeps a spacer of the same height. Switching blocks then only replaces the `TextFieldState` content, and Compose updates the same element (`DomInputStrategy.updateState`). Then:
  - focus never leaves the field, so the keyboard never closes or reopens;
  - no new element is created, so there is no jump to (0, 0);
  - a tap on another block can call `requestFocus()` synchronously on a field that already exists, which fixes #2a.
- `movableContentOf` for the field across items is cheaper, but it probably still detaches the focus node. It needs a short spike before anyone relies on it.

Cost: layout, scroll and IME-rect synchronisation in the most complex part of the editor, and desktop and Android are affected too. Do this only if F1b+F2c prove fragile.

### F1c: report upstream

File a minimal repro with CMP: two `BasicTextField`s in a `LazyColumn`, Enter moves focus to a newly composed one, iPad Safari. Point to CMP-10568, CMP-8611 and CMP-7831. The (0, 0) `register()` → `focus()` order is an upstream bug on its own. Compose could pass the last focused rect, or set the box before `focus()`.

## Does upgrading Compose help?

- **1.13.0-rc01 (available now): partly.** It fixes #2b (CMP-10971) and is low-risk. Nothing else in web text input changed between beta02 and rc01 (`diff -r webMain`).
- **Later versions: unknown.** The relevant issues are all **Open** with no target version: CMP-10568 (refocus jump), CMP-8611 (field covered by the keyboard; a comment says it "works … a bit off for large TF" on jb-main after 1.13.0-beta01), CMP-6782 (resize canvas on iOS), CMP-7831 (PlatformTextInputService2), CMP-10242. Do not wait for them. Hiki's own changes (F3a, F2b, F1b/F2c) are needed either way.
- Floating iPad keyboard inset (CMP-11095, fixed in 1.14.0-alpha01) applies to **iOS native**, not web.

## Platform constraints (iOS WebKit)

- **Focus and the keyboard:** a programmatic `focus()` shows the keyboard only during a user gesture (a touch or key handler), or when focus moves directly from one focused editable to another while the keyboard is up. Calls from rAF, a timer or a coroutine a frame later count as non-interactive. Compose's comment `BackingDomInput.kt:85-89` says that since Safari 27 such a request also **replaces** a pending interactive one.
- **Layout and visual viewport:** the keyboard shrinks and pans only `window.visualViewport` (`resize` and `scroll` events). `innerHeight`, `100vh` and `position:fixed` stay the same size, so anything at the bottom of a full-height canvas sits under the keyboard.
- **`interactive-widget=resizes-content`:** supported by Chromium and Firefox on Android only, not by WebKit, so it does nothing on the iPad. The **VirtualKeyboard API** (`navigator.virtualKeyboard`) is Chromium-only. Compose falls back to `visualViewport` on Safari and Firefox.
- **Safari scrolls the focused editable into view** when focus moves and when typing ("keyboard avoidance"). `focus({preventScroll:true})` stops the scroll caused by the focus call. The caret is still revealed when typing.
- **Firefox on iPadOS** uses WebKit (an Apple requirement), so it behaves like Safari. Both browsers showing the same symptoms fits this.

## On-device test plan (iPad, about 10 minutes)

Without a hardware keyboard, in Safari. Then repeat steps 1-3 in Firefox. Ideally with the debug overlay (next section) turned on; otherwise watch by eye.

1. **Bar (#3).** Open a long page. Tap a paragraph near the **top** of the screen, then one near the **bottom**.
   - Watch: is the formatting bar above the keyboard? Expected now: hidden for the top paragraph, visible for the bottom one (Safari pans). That confirms #3 and the pan explanation.
2. **Enter (#1).** Tap at the end of a paragraph in the middle of the screen and press Enter on the on-screen keyboard. Wait a second, then type one letter.
   - Watch: does the page move up right after Enter (towards the top of the page) and back down on the letter?
   - Does the keyboard stay up, or does it close and reopen briefly (CMP-10568)? Is the keyboard ever gone after Enter?
   - Repeat with the caret near the bottom of the screen.
3. **Tap into text (#2).**
   - (a) Keyboard hidden: tap a paragraph that is not being edited, ten times on different paragraphs (hide the keyboard between taps with the keyboard-hide key). Count how often the keyboard opens.
   - (b) Tap a paragraph, hide the keyboard with the hide key, then tap **the same** paragraph again. Expected on beta02: the keyboard never opens (CMP-10971).
   - (c) With the keyboard up, tap another paragraph: does the keyboard stay, or close and reopen?
4. **Bar buttons (CMP-10242).** With the keyboard up and the bar visible (bottom paragraph), tap Bold. Does the keyboard stay?
5. **Optional, with a Mac:** Safari ▸ Develop ▸ iPad ▸ the Hiki tab, Web Inspector console. Run `document.querySelector('canvas').parentNode` and inspect the shadow root's `.compose-backing-field` while pressing Enter, to see the element being replaced.

Report per step: Safari or Firefox, iPadOS version, and what happened. Step 3b decides F2a. Steps 2 and 3a decide whether F1b/F2c are enough.

## Debug instrumentation worth adding (described, not built)

A **dev-only keyboard overlay** on web, turned on with a query flag like the existing `?debugPropertyAccess=` (`Main.kt`), e.g. `?debugIme=1`. A small fixed HTML `<pre>` outside the canvas, top-right, semi-transparent, showing the last ~15 events with millisecond timestamps:

- `focusin` / `focusout` on `document` and on the canvas host's **shadow root** (capture phase): target tag and class (`canvas`, `compose-backing-field`), `relatedTarget`, and whether it happened inside a gesture (`navigator.userActivation.isActive`).
- `.compose-backing-field` elements added or removed (a `MutationObserver` on the shadow root), with the container's `--compose-internal-web-backing-input-left/top` at focus time. This shows the (0, 0) focus directly.
- `visualViewport` `resize` and `scroll`: `height`, `offsetTop`, `pageTop`; plus `window.innerHeight` and `document.scrollingElement.scrollTop`.
- `pointerdown` / `pointerup` and `keydown` (key only, never the text) on the canvas.
- From Kotlin, through a small `external` hook: `editor.activeBlockId` changes, `focusBlockField` calls, and the value of `WindowInsets.ime` bottom as Compose sees it.

Also a "copy log" button so the user can paste the log into an issue. One overlay of this kind would settle #1 and #2a on the device, and it is reusable for RTC and selection work on touch.

Not done: a Playwright WebKit iPad-emulation run. The dev server was not running on 18731, and emulation shows no on-screen keyboard, so it could not confirm the keyboard or scroll behaviour. The source walk-through above already shows the element being replaced and focused at (0, 0).

## Status of the fixes (2026-11-28)

Built without an iPad, by reasoning from the Compose sources; the `?debugIme=1` overlay (now built) is there to confirm or refute each step on the device.

| # | Fix | Where |
|---|---|---|
| 3 | F3a+F3b: the docked bar is padded by the keyboard's inset (the larger of Compose's `WindowInsets.ime` and Hiki's own `visualViewport` value, which also follows Safari's pan), minus any app chrome below the editor. The list's bottom padding grows by the bar plus keyboard, so `scrollBlockIntoView` keeps the caret's block above both. When the keyboard opens, the active block is scrolled above it. | `OnScreenKeyboard.wasmJs.kt` `onScreenKeyboardBottomInset`, `PageEditor.kt` (`keyboardInset`, `dockedBarClearance`, `listPadding`) |
| 2 | F2a: Compose 1.13.0-rc01 (CMP-10971). F2b: a tap on the block being edited calls `SoftwareKeyboardController.show()` inside the tap. F2c: a tap that activates another block focuses a hidden "holder" textarea inside the tap (a user gesture); Compose's new input takes the focus from it a frame later (editable to editable). | `PageEditor.kt` `awaitTouchDoubleTap`, `holdKeyboardForTap` |
| 1 | F1b, in the keyboard bridge installed at start: (a) when a block's field ends its session while the keyboard is up (Enter, Backspace into the previous block, arrows), Compose's `canvas.focus()` focuses the holder instead (at the old caret), so the keyboard does not close; keys typed in between go through TypingHold. (b) On touch devices every focus of a Compose input uses `preventScroll`, and a new input still at (0, 0) is first placed where the old caret was: no jump to the top-left. (c) `scrollBlockIntoView` waits one frame for a block made this frame (Enter) instead of jumping it a third down the viewport. | `OnScreenKeyboard.wasmJs.kt` `installKeyboardBridgeInBrowser`, `PageEditor.kt` `scrollBlockIntoView` |

Limits: the bridge only acts when the keyboard covers more than 120 CSS px (not for the floating iPad keyboard, which does not shrink the visual viewport, nor with a hardware keyboard). It relies on Compose internals (`compose-backing-field` class, the `--compose-internal-web-backing-input-*` variables, `canvas.focus()` in `stopInput`); if they change, it does nothing rather than break. Remove it once CMP-10568/CMP-8611 are fixed upstream. F1a (one persistent field) stays the fallback if the device test shows the bridge failing.

## iPad test checklist (Safari, then Firefox)

Open the dev URL with `?debugIme=1` (e.g. `http://<LAN IP>:<port>/?debugIme=1`), on-screen keyboard (no hardware keyboard). Use a page with 30+ paragraphs. If something fails, tap "copy" in the overlay and paste the log into the roadmap item, with iPadOS version and browser. To compare with the old behaviour, add `&keyboardBridge=0` (turns the bridge off; the bar and tap fixes stay). The dev server keeps pages in memory only: each reload starts from the welcome page, so paste some text into it first.

Seen in a desktop browser with phone emulation (no on-screen keyboard there, so the bridge's hold stays off): on Enter the overlay shows `focusout(shadow) field → canvas`, `- field`, `focusin(shadow) field(div)@0,0 from canvas`, exactly the sequence described above; typing across Enter and taps into blocks worked.

1. **Bar above the keyboard (#3).** Tap a paragraph near the top of the screen, then one near the bottom.
   - Pass: the keyboard opens both times; the formatting bar sits right above the keyboard (not under it, no gap of more than ~16 px); the tapped paragraph is above the bar. The overlay's `inset` line shows `vv=` roughly equal to the keyboard height.
2. **Enter (#1).** Tap the end of a paragraph in the middle of the screen, press Enter five times, then type a word.
   - Pass: the page does not move up after Enter and does not move back on typing; the keyboard never closes or flickers; the word lands in the last new block. Overlay: per Enter a `hold: field switch …`, then `input: placed at …` and `hold: released (blur)`; no `hold: released (timeout)`.
   - Repeat with the caret near the bottom of the screen: the new blocks stay above the bar (the list scrolls up by a line, smoothly).
3. **Fast typing across Enter.** Type "abc", Enter, "def" quickly without pause.
   - Pass: "abc" and "def" in two blocks, no letter lost, doubled, or in the wrong block.
4. **Backspace / arrows across blocks.** At the start of a block press Backspace (merges with the previous). If the on-screen keyboard offers arrow keys (or the trackpad gesture on the space bar), move the caret into the next block.
   - Pass: the keyboard stays, no jump.
5. **Tap into text (#2).**
   - (a) Hide the keyboard with the hide key; tap another paragraph. Do this 10 times. Pass: the keyboard opens every time (overlay: `hold: tap … focused=true`).
   - (b) Tap a paragraph, hide the keyboard, tap the same paragraph again. Pass: the keyboard opens (`tap on active block: show keyboard`).
   - (c) With the keyboard up, tap another paragraph. Pass: the keyboard stays up, the caret goes where tapped.
6. **Formatting bar buttons (CMP-10242).** With the keyboard up, select a word and tap Bold. Pass: the keyboard stays, the word is bold.
7. **Leaving the editor.** With the keyboard up, tap the page title, then the sidebar / another page. Pass: the keyboard closes (at most ~0.4 s late) and nothing is typed into the wrong place.
8. **Japanese/Chinese or dictation** (if you use one): compose a word across Enter. Pass: the composition is committed once, not doubled.
9. **Rotate** the iPad with the keyboard up. Pass: the bar follows the keyboard's top.
10. **Firefox:** repeat 1, 2, 5a and 5c.

## Sources

- Compose Multiplatform `ui` 1.13.0-beta02 sources (Gradle cache) and 1.13.0-rc01 sources (Maven Central): `webMain/androidx/compose/ui/platform/{BackingDomInput,WebTextInputService,DomInputStrategy,WebWindowInsetsManager}.kt`, `webMain/androidx/compose/ui/window/{WebTextInputSession,ComposeWindow.web,ComposeWindowInternal.web}.kt`.
- YouTrack (state as of 2026-11-27): [CMP-10971](https://youtrack.jetbrains.com/issue/CMP-10971), [CMP-10568](https://youtrack.jetbrains.com/issue/CMP-10568), [CMP-8611](https://youtrack.jetbrains.com/issue/CMP-8611), [CMP-6782](https://youtrack.jetbrains.com/issue/CMP-6782), [CMP-7831](https://youtrack.jetbrains.com/issue/CMP-7831), [CMP-10242](https://youtrack.jetbrains.com/issue/CMP-10242), [CMP-10294](https://youtrack.jetbrains.com/issue/CMP-10294), [CMP-8013](https://youtrack.jetbrains.com/issue/CMP-8013), [CMP-7322](https://youtrack.jetbrains.com/issue/CMP-7322), [CMP-7836](https://youtrack.jetbrains.com/issue/CMP-7836), [CMP-10825](https://youtrack.jetbrains.com/issue/CMP-10825), [CMP-10467](https://youtrack.jetbrains.com/issue/CMP-10467), [CMP-10978](https://youtrack.jetbrains.com/issue/CMP-10978), [CMP-10164 (web text input epic)](https://youtrack.jetbrains.com/issue/CMP-10164).
- [Kotlin Slack: keyboard overlapping content on iOS Safari](https://slack-chats.kotlinlang.org/t/27547443/hi-there-seem-to-be-an-issue-with-keyboard-overlapping-conte), [Kotlin Slack: CMP-10467 timeline](https://slack-chats.kotlinlang.org/t/34194102/is-there-a-timeline-for-a-fix-on-https-youtrack-jetbrains-co), [WebKit bug 195884 (programmatic focus and the keyboard)](https://bugs.webkit.org/show_bug.cgi?id=195884).
