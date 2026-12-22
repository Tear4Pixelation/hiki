# Canvas C0 spike: results

> Status: **done 2026-12-04** (desktop and web measured; Android compiled, not measured; iPad Safari not testable
> here, checklist below). Phase C0 of `canvas.md` §8. The spike is **throwaway** and isolated so it can be deleted in
> one go (see "Removing the spike").

## 1. Answer

**Yes, Compose can do a smooth, sharp infinite canvas on desktop and web**, but not with the C1 plan exactly as
written in `canvas.md` §6.1. Three changes:

1. **Zoom: scale the layer only and never re-lay out per zoom (strategy C).** On Skia (desktop, web) a scaled
   `graphicsLayer` replays recorded vector drawing, so text is as sharp mid-gesture as after a re-layout (screenshots
   in §4). Re-laying out at the exact zoom after 150 ms (strategy A, the plan) buys no sharpness, costs a 33–58 ms
   hitch at every settle, and **reflows text**: at 60 % zoom 12 % of cards break lines differently, 3 % change their
   line count (§5). Re-laying out every frame (strategy B) is unusable (p50 27–74 ms per frame).
2. **Draw inactive cards from cached text layouts in one draw pass ("draw cache"); compose only the card being
   edited.** One composable per visible card (the `Layout` children of §6.1) costs 2–6× more per frame while panning
   and hits 70–100 ms frames on web at 50 % zoom; the draw cache stays at p95 ≤ 16 ms everywhere with LOD on.
3. **Time-slice text measuring.** The remaining hitches (100–440 ms) are frames where hundreds of cards enter the
   Full/Compact level at once (zooming in from overview) and all measure their text in that frame. Measure at most a
   few ms per frame, draw greek bars until a card's layout is ready, and pre-warm in idle frames.

LOD is essential (20 % zoom with LOD off: 18–60 ms per frame on desktop, up to 2.5 s frames on web) and the
thresholds 60 % / 25 % work. Android is very likely fine with strategy C as well (§6), but needs one run on a real
device before C1's zoom code is final; iPad Safari needs the checklist in §8.

## 2. What was built

`io.hiki.app.spike.canvas` (common), plus three debug-only entry points; nothing in the app's navigation reaches it.

- **Plane**: 2,000 cards in 50 masonry columns (widths 240–400 dp; 50 % short, 35 % medium, 15 % long paragraphs;
  30 % coloured), 6 frames, 200 arrows (70 % elbow). Real `HikiTheme` (Default font theme, M3 type scale:
  `titleSmall` titles, `bodyMedium` text).
- **Transform**: one `graphicsLayer` (translation = pan, scale = zoom / layoutZoom) over the plane; items laid out at
  `layoutZoom` (text size × layoutZoom).
- **Culling**: uniform grid (1,024 dp cells, `canvas.md` §6.1), query rect = viewport + 0.5 screen margin, quantised to
  256 dp so the visible set changes only every 256 dp of panning.
- **LOD**: Full ≥ 60 %, Compact 25–60 % (title + greek bars), Overview < 25 % (one draw pass of 2,000 rounded rects,
  no composables). Frame titles grow 2.2× / 6× at Compact / Overview.
- **Strategies**: A = layer during gesture + re-layout 150 ms after the last zoom change; B = re-layout every zoom
  change; C = layer only, items always in plane units.
- **Renderers**: *Composables* = one `Column { BasicText; BasicText }` per visible card in a `Layout`; *DrawCache* =
  one `drawBehind` over the visible cards drawing cached `TextLayoutResult`s (`TextMeasurer`), the edited card as the
  only composable.
- **Input**: wheel pans, Ctrl/⌘+wheel and pinch zoom around the pointer/centroid, drag on a card moves it, drag on
  empty plane pans, double-click/tap edits (a real `BasicTextField`), Esc stops editing. HUD with chips to switch
  renderer / strategy / LOD.
- **Bench** (`bench=1`): drives the camera per frame (no input latency in the numbers) through 3 s pans at 100 / 50 /
  20 %, a 5 s zoom sweep inside Full (100→62→160→100 %), a 6 s sweep through all LODs (100→15→100 %) and a settle
  probe (100→150 % in 0.6 s, then idle), for each strategy and renderer; plus a line-break check (§5).
- **Measured per frame**: interval (frame clock to frame clock; 60 Hz displays here, so 16.7 ms is the floor) and
  **work** = UI-thread time from the frame's start to the end of drawing (animation, composition, layout, draw
  recording; not the GPU flush). Counters: card compositions, card measures, plane layout passes, composed/drawn cards.

## 3. Numbers

Machines: Ryzen 12 cores, RTX 3070, 60 Hz. **Desktop**: JDK 21, Compose Multiplatform 1.13.0-rc01, X11 (XWayland),
1590×970 px at density 1.0. **Web**: production build (`:app:wasmJsBrowserDistribution`, Binaryen-optimised),
Chromium 158, WebGL2 on **hardware** (ANGLE Vulkan, NVIDIA RTX 3070, checked with a `WEBGL_debug_renderer_info`
probe), 1600×1000 at 1×. Web numbers are the headless run (`--headless=new --use-angle=vulkan`) unless marked
"headed" (an earlier run in a visible Chromium on the same GPU, ANGLE OpenGL ES; numbers kept from that run's log).

Cells: **work p50 / p95 / max (ms)**; interval p95 in brackets where it shows dropped frames. Raw lines:
`build/canvas-c0/desktop-results.txt`, `build/canvas-c0/web-chromium-headless-results.txt`.

### 3.1 Pan (camera moves 1,000 px/s with a vertical wobble; strategy irrelevant)

| Zoom | Desktop, composables | Desktop, draw cache | Web, composables | Web, draw cache |
|---|---|---|---|---|
| 100 % (Full) | 1.8 / 18.6 / 36.1 [26.8] | 0.6 / 7.2 / 18.3 | 1.2 / 14.4 / 19.9 (headed) | 0.7 / 11.4 / 27.4 |
| 50 % (Compact) | 1.8 / 20.1 / 30.8 [25.9] | 0.7 / 10.8 / 15.3 | 4.2 / **71.4** / 98.8 [83] (headed) | 0.8 / 15.6 / 27.2 |
| 20 % (Overview) | 2.3 / 4.7 / 6.4 | 1.9 / 3.8 / 4.5 | 3.2 / 10.7 / 15.0 (headed) | 3.7 / 7.1 / 7.7 |
| 20 %, **LOD off** | 61 / 152 / 157 (32 frames in 3 s) | 18 / 30 / 32 [62] | 82 / 936 / 2,504 | 24 / 51 / 56 [83] |

Composition: at 100 % the composables renderer composed up to 89 cards (98 card compositions in 3 s, 33 plane
layout passes); at 50 % up to 294 cards (407 compositions). The draw cache composes nothing while panning.

Note: the headless web run's first scenarios (composables pan at 100/50/20 %) were 5–10× slower than the headed run
(e.g. pan 100 % p95 136 ms): they run in the first ~15 s after start, while V8 still tiers the 18 MB Wasm module up.
The draw cache scenarios run later and match the headed run. **First-seconds jank after opening a canvas on web is
real** (C1: open canvases at a Full-level viewport and pre-warm).

### 3.2 Zoom

| Scenario | Strategy | Desktop, composables | Desktop, draw cache | Web, composables | Web, draw cache |
|---|---|---|---|---|---|
| 100→62→160→100 % (Full only) | A | 1.5 / 6.4 / 21.7 | 1.0 / 5.4 / 14.5 | 1.9 / 33.0 / 145 (headed 2.0 / 12.7 / 22.3) | 1.4 / 7.2 / 15.2 |
| | B | **42.9 / 97 / 127** | **27.5 / 56 / 145** | **74 / 171 / 231** | **42 / 94 / 105** |
| | C | 1.2 / 6.2 / 11.8 | 1.0 / 5.2 / 13.2 | 1.8 / 11.1 / 25.8 | 1.5 / 7.3 / 21.6 |
| 100→15→100 % (all LODs) | A | 2.4 / 16.4 / **243** | 1.8 / 8.8 / **107** | 4.3 / 71 / **437** | 3.2 / 15.3 / **208** |
| | B | 7.2 / 134 / 195 | 7.4 / 87 / 131 | 13.7 / 353 / 618 | 9.1 / 112 / 186 |
| | C | 2.3 / 15.5 / **239** | 1.7 / 9.1 / **137** | 4.2 / 28.2 / **372** | 3.7 / 16.5 / **184** |

The max values in the all-LOD sweep are the Overview → Compact → Full transitions while zooming in: up to 843 cards
become visible-with-text in one frame (1,981 card compositions in the composables case). Strategy B recomposes or
re-measures every visible card every frame (6,536 compositions in 5 s on desktop).

### 3.3 Settle (strategy A): time to sharp text after zoom stops

| | Desktop, composables | Desktop, draw cache | Web, composables | Web, draw cache |
|---|---|---|---|---|
| Last zoom change → first re-laid-out frame drawn | 240 ms | 226 ms | 226 ms | 192 ms |
| Cost of that frame (75 visible cards re-measured) | **56 ms** | **42.5 ms** | **58 ms** | **33 ms** |
| Strategy C, worst frame in the same probe | 5.8 ms | 5.0 ms | 9.6 ms | 10.9 ms |

150 ms idle + one or two frames; the re-layout frame always drops 2–3 frames. Strategy C has nothing to settle.

### 3.4 Memory

- Desktop: JVM heap 20–240 MB (GC-dependent, no growth trend); process RSS 370 MB at start → 565 MB after the first
  pans → ~1.3 GB after the whole bench. The jumps follow strategy B (+330 MB): every zoom step creates text at a new
  font size, and Skia keeps glyph strikes and paragraph caches per size. Strategy C keeps one size per style.
- Web (Chromium `performance.memory`): JS heap (includes the WasmGC objects) 25 MB at start, 45–190 MB during the
  bench, back to ~45 MB after GC; no leak trend.

## 4. Sharpness

- **Desktop (Skia, offscreen `ImageComposeScene` renders, 1× and 2×)**: the same card layer-scaled from 100 % to 160 %
  and 250 % is visually identical to the re-laid-out card; 70 % likewise. Files:
  `build/canvas-c0/desktop-{100,200}dpi-z160-l100-layer.png` vs `…-z160-l160-settled.png` (and z250, z70, compact,
  overview).
- **Web (Chromium, hardware WebGL)**: same result. `web-chromium-z250-layer-crop.png` vs
  `web-chromium-z250-settled-crop.png`: both crisp; the pixel difference (mean 3–22 of 255) is a 1–2 px vertical offset
  from rounding padding/positions in different units, not blur.
- **Why**: Compose's Skia `GraphicsLayer` records an `SkPicture` and replays it under the layer's matrix, so glyphs are
  rasterised at the final on-screen size every frame. There is no texture being stretched.
- **Not checked here**: Safari's WebGL (Metal via ANGLE) is the same Skia path, so the same is expected; check on the
  iPad (§8).

## 5. Re-layout changes line breaks (a new risk for strategy A)

Measuring a card's text at `size × z` in `width × z` does **not** break lines like the plane-unit layout scaled by z
(400 cards, identical on desktop and web, so it is in Skia's shaping/metrics, not the platform):

| Zoom | Cards with different line breaks | Cards with a different line count | Worst line-width error |
|---|---|---|---|
| 60 % | 49 (12 %) | 13 (3 %) | 124 px (a word moved) |
| 80 % | 28 (7 %) | 7 (2 %) | 124 px |
| 125 %, 150 % | 0 | 0 | 0 |
| 200 % | 1 | 0 | 38 px |

Font metrics are not linear in size at small pixel sizes (hinting, rounded advances), so with strategy A a card
**visibly reflows at every settle below 100 %**, and auto-height cards would change height and push arrows. Strategy
C never re-measures, so a card looks the same at every zoom.

## 6. Android

- **Built** (`:androidApp:assembleDebug` with the debug-only `CanvasSpikeActivity`, FrameMetrics hooked to the
  bench), **not measured**: the only emulator (Pixel 9 AVD, Play Store image) showed an "Allow USB debugging?" prompt
  for this machine's key; granting debugging access is a security setting the agent does not approve on the user's
  behalf. No physical device was connected.
- **From Compose 1.13.0-rc01's own code** (`ui-graphics-android`, `GraphicsLayerV29` bytecode): a `graphicsLayer`
  scale is `RenderNode.setScaleX/Y`, a property of the node's display list; an offscreen compositing layer
  (`setUseCompositingLayer`) is created only for `CompositingStrategy.Offscreen` or, under `Auto`, for alpha < 1 or a
  render effect. So the plane layer is **re-drawn from its display list with the new matrix every frame**, and HWUI's
  Skia rasterises glyphs at the on-screen size, like desktop. The `canvas.md` worry ("RenderNode may cache glyphs at
  the old size") applies to texture layers, which the plane must therefore never become.
- **Remaining Android risks** (to confirm on a device): (1) any alpha animation, `Offscreen` strategy or blur/shadow
  effect on the plane or an ancestor turns it into a texture → blurry while scaling; C1 must not fade the plane.
  (2) Skia caches glyph masks per strike size: a pinch creates a new strike every frame (atlas uploads, more GPU
  memory); very large glyphs (> ~256 px) switch to paths (sharp, slower). (3) API 26–28 use `GraphicsLayerV23`
  (RenderNode through the hidden API), same model. (4) Touch: long press vs. text selection handles (§7).
- **How to run** (one command each, results in logcat): `./gradlew :androidApp:installDebug`, then
  `adb shell am start -n io.hiki/io.hiki.android.CanvasSpikeActivity -e query "bench=1"` and
  `adb logcat -s System.out | grep CANVAS_SPIKE`. The bench lines then carry `platformFrame` (FrameMetrics total
  duration: UI thread + RenderThread + GPU wait). For sharpness: `-e query "card=1313&hud=0&zoom=1.6&layoutZoom=1&freeze=1"`
  vs `…&layoutZoom=1.6…`, `adb exec-out screencap -p > shot.png`.

## 7. Gesture conflicts (edited card inside a zoomed plane)

Web, Chromium, real mouse events, plane at 160 % **layer-scaled** (layout at 100 %), card 1313 in edit mode
(`BasicTextField`). Screenshots `build/canvas-c0/gesture-0-start.png` … `gesture-4-…`.

| Gesture | Result |
|---|---|
| Drag inside the text | Selects text; the card does not move (the field consumes the drag, the plane's handler stands back) |
| Drag starting on the card's padding (12 dp) | Moves the card; the selection stays |
| Drag on empty plane | Pans |
| Double-click another card | That card becomes the edited one |

Hit testing and selection under the scaled layer are exact. **Not tested**: touch (one-finger drag on a card's text
while editing vs. moving it; selection handles under scale), iPad Pencil, the web IME bridge. The spike's touch
rules (drag on card = move, two fingers = pinch) are simpler than `canvas.md` §6.2 (long press + drag); C1 should
keep §6.2's long press on touch, because a plain drag on a non-edited card's text would otherwise fight scrolling
gestures on phones.

## 8. iPad Safari: how to open and what to try

The web app normally needs a secure context (OPFS, `crypto.subtle`), so a plain-http LAN address shows "Hiki needs
a secure connection". **The spike needs no storage**, so `browser-check.js` lets `?canvasSpike` start over plain http:

1. On this computer: `./gradlew :app:wasmJsBrowserDistribution`, then serve the build:
   `cd hiki/app/build/dist/wasmJs/productionExecutable && python3 -m http.server 18749 --bind 0.0.0.0`.
2. On the iPad (iPadOS 18.2 or newer: WasmGC): **http://192.168.0.51:18749/?canvasSpike=1&renderer=draw&strategy=C**
   (the recommended setup). Other variants: `strategy=A`, `renderer=composables` (the default without parameters),
   or switch with the HUD chips.

Try, with the HUD's live numbers (`interval p50/p95`, `work`):

1. It starts at all (WebGL 2, WasmGC); time from tap to first frame.
2. **Pinch zooms the canvas, not the Safari page**, and two-finger drag pans; one finger on empty plane pans, on a card
   moves it. If Safari zooms the page instead, C1 needs `touch-action`/`gesturestart` handling.
3. Text during and after a pinch at ~150–250 % and ~70 %: sharp, or soft until you lift the fingers? (Strategy C: there
   is no re-layout, so it must be sharp throughout.)
4. Pan at 100 %, ~50 % and ~20 % for a few seconds each: HUD interval p95 (16.7 ms = 60 Hz; 8.3 ms on a 120 Hz iPad
   Pro). Compare `Renderer: DrawCache` vs `Composables`.
5. Pinch from far out (overview) back in to 100 %: how long is the hitch when text appears?
6. Strategy A (chip "Zoom: A layer+settle"), zoom to ~70 % and stop: do lines visibly reflow when it settles?
7. Double-tap a card: does it enter editing, does the keyboard appear, can you select text by dragging inside it, and
   does dragging its padding still move the card?
8. Zoom in and out for a minute: does Safari reload the tab (memory pressure)?

The bench (`&bench=1`) also runs on the iPad, but its results go to the console (Web Inspector over a Mac only); the
HUD shows only its progress.

## 9. Recommendation for C1 (changes to `canvas.md`)

1. **§6.1 Transform**: one `graphicsLayer` (scale + translation) for the plane; **items measured once in plane units
   and never re-laid out for zoom** (strategy C) on desktop and web. Drop "150 ms after zoom settles, items are re-laid
   out at the exact zoom" as the default; keep it only as a per-platform fallback if Android or iPad show blur, and
   then it must keep plane-unit line breaks (draw the plane-unit layout at a scaled font), never re-break lines.
2. **§6.1 Rendering**: replace "a `Layout` whose children are the visible items" by **one draw pass per visible
   spatial cell (or one for the viewport) over cached `TextLayoutResult`s**, as §6.1 already says for inactive text.
   Composables only for: the active (edited) card's field, the selected items' chrome/handles, the item toolbar, comment
   pins, embed cards with live content. The text cache key drops the zoom: `(blockId, textVersion, width, fontScale,
   theme)`.
3. **Measuring budget**: measure text lazily with a per-frame budget (~4 ms), greek bars until ready; pre-warm the
   cells around the viewport in idle frames; open a canvas at a Full-level viewport (§6.2 "First open" already does).
4. **LOD**: keep Full ≥ 60 % / Compact 25–60 % / Overview < 25 %; add ±5 % hysteresis so a pinch near a threshold does
   not flap; Overview stays a single draw pass of rects (2,000 rects: 2–4 ms per frame).
5. **Culling margin**: 0.5 screen (not 1) is enough with quantised queries; larger margins only add measuring work.
6. **Plane never offscreen**: no alpha/fade/blur on the plane layer or its ancestors (Android texture-layer blur).
7. **Touch** stays as §6.2 (long press + drag to move); desktop padding-drag-moves-the-edited-card works as designed.
8. Effort: no change to C1's estimate; the draw-cache renderer replaces the per-item `Layout` rather than adding work.

**Risks left**: Android numbers and text under pinch on a real device (§6); iPad Safari performance, pinch ownership
and memory (§8); first-seconds Wasm warm-up on web; IME and selection handles on touch while the plane is scaled.

## 10. Running and removing the spike

- Desktop: `./gradlew :app:runCanvasSpike` (window; `-PspikeArgs="bench=1"` runs the bench and exits,
  `-PspikeArgs="snapshots=1"` renders the sharpness PNGs **offscreen**, no window). Output in `hiki/build/canvas-c0/`.
- Web: `/?canvasSpike=1[&bench=1][&renderer=draw][&strategy=A|B|C][&zoom=…&layoutZoom=…&freeze=1&card=…&hud=0]`.
- Android: `CanvasSpikeActivity` (debug builds only), §6.
- **Removing**: delete `app/src/commonMain/kotlin/io/hiki/app/spike/`, `app/src/jvmMain/kotlin/io/hiki/app/spike/`,
  `app/src/wasmJsMain/kotlin/io/hiki/app/spike/`, `androidApp/src/debug/`, the `runCanvasSpike` task in
  `app/build.gradle.kts`, the `canvasSpike` lines in `wasmJsMain/.../Main.kt` and `browser-check.js`.
