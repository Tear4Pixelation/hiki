# Canvas C1 gaps + C2 + C3: progress (resume notes)

Branch: `worktree-agent-a94203ae78404dd37` (from C1 `worktree-agent-ad8e948b776ab3caa` + master 677534a9). Not merged.
What is built and the decisions taken: docs/canvas.md, "Built: C1 gaps and C2" and "Built: C3 and the C2 follow-ups".

## Done (committed)
1. Merge master (710502c6); icons (b3311044).
2. C1 gaps + C2 (4fde9ea0, 16a0e0f6, 509081da, 6574f657, 646c1561).
3. C3 + follow-ups (7048179b, d9c7bdd7, 4c81d470, 2a0ed9b9): embed cards (seam `CanvasEmbedCards`), Embed tool,
   `/embed` in a card, Edit range, Copy embed, canvas source picker (seam `LocalCanvasSourcePicker`), arrows behind
   cards with labels on uncovered stretches, one-line labels, Reattach for deleted ends (`connectorMid`, OPS 26),
   bend handle. Tests `CanvasC3UiTest`; screenshots `CanvasC3ScreenshotTest`.

4. Review round 1, batch A (77891b5c): #5 snackbars above the toolbar (`canvasToolbarClearance`), #1 a new card
   focused (the page editor reloads created/deleted blocks; `beginAndFocus`), #2 display = edit layout (`blockDisplay`:
   the editor's `blockPadding`, 24 dp list gutter, no block gap; cache forgotten on leaving), #3 double-click caret
   (`caretAt` via `DisplayText.displayToRaw`), #4 `CanvasWheel` (web pixels / desktop lines → notches, ≈11 % a notch),
   #4.1 Zoom to fit button, #7 drag handle (toolbar pinned while dragging), #7.1 no grey, default swatch, #8 equal
   gaps (36 dp with side handles, else 12 dp), #9 side toolbar centred on the visible part. Tests `CanvasReviewUiTest`.
5. Review round 1, batch B (8b5c9079): #10 side handles on frames, #11 `arrowTargetAt` (never the start's own frame),
   #12 `CanvasRouting.connectionPoints` (3 a side, 12) and snapping in `dragEnd`, #13 `ConnectionPointsOverlay`
   (Arrow tool hover, drawing, end drag). #6 sizing: design only, `mockups/canvas-sizing.html` served on :18747
   (Alternatives: how the size is chosen, overflow of a fixed card, handles; ★ Fit content by default + toolbar
   toggle + bottom handle makes it fixed, overflow fades with "+N lines"; no format change: size.h null = fit).

6. Sizing as approved + middle pan + adaptive connection points (111dfb3b): see canvas.md "Built: review round 1".
   Tests `CanvasSizingUiTest`, core `CanvasConnectorsTest`; screenshots canvas-fixed-card*, canvas-card-dialog*.

7. Pie menu (design only, not built): `mockups/canvas-pie.html` on :18747. Hold C (press-drag-release, dead-zone
   cancels) or double-click (stays open: click, flick past the ring, letter T/P/E/F/I, x / Esc / click outside).
   Text N, Image NE, Page E, Frame S, Embed W. Alternatives: pills vs round icons, wedge+line / line / needle,
   flick radius 90/130/off, phone list menu vs long-press pie (always round icons). The double-click Add list stays.
8. Pie menu built with the ★ choices (app/.../canvas/CanvasPie.kt): Blender-like pills, wedge + line, needle dot,
   22 dp dead-zone, 45° sectors, 8° hysteresis, click-mode flick 130 dp. Hold C (auto-repeat ignored, release
   debounced 60 ms) or a desktop double-click; touch / phone double-tap keeps the Add list. Built once per opening,
   the pointer read only while drawing; reduced motion snaps. Tests CanvasPieUiTest; screenshots canvas-pie-*.

## Left (not built)
- Formatting bar over an edited embed card; Shift+click single blocks inside a card in the canvas source picker.
- Live drag presence, canvas image export, publish, minimap, `update_canvas` MCP, database cards (C4).
