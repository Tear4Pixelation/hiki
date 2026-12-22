package io.hiki.app.fonts

import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.settings.DevicePreferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** "Create custom theme" (ui-settings.md §2.1.1): step order, the draft (discarded on close, applied on Done), weights. */
class CustomThemeFlowStateTest {
    private fun backend() = DeviceFontThemeBackend(DevicePreferences(InMemoryKeyValueStorage()))

    private val classic = FontSelection.of(FontRegistry.preset(FontRegistry.CLASSIC)!!)

    @Test
    fun stepsGoInOrderAndBackAndChangeJumps() {
        val flow = CustomThemeFlowState(classic)
        assertEquals(CustomThemeStep.Header, flow.step)
        assertEquals("Step 1 of 4", flow.step.label)
        assertTrue(flow.isFirst)
        flow.back()
        assertEquals(CustomThemeStep.Header, flow.step, "Back on the first step does nothing (it reads Cancel)")
        val seen = mutableListOf(flow.step)
        repeat(5) {
            flow.next()
            seen += flow.step
        }
        assertEquals(listOf(CustomThemeStep.Header, CustomThemeStep.Body, CustomThemeStep.Code, CustomThemeStep.Summary, CustomThemeStep.Summary, CustomThemeStep.Summary), seen)
        assertTrue(flow.isLast)
        assertTrue(flow.forward)
        flow.goTo(CustomThemeStep.Body)
        assertEquals(CustomThemeStep.Body, flow.step)
        assertFalse(flow.forward, "Change goes back, so the slide reverses")
        flow.back()
        assertEquals(CustomThemeStep.Header, flow.step)
    }

    @Test
    fun editingStartsAtSummary() {
        assertEquals(CustomThemeStep.Summary, CustomThemeFlowState(classic, startAtSummary = true).step)
    }

    @Test
    fun pickingSelectsWithoutAdvancingAndResetsThatRolesWeights() {
        val flow = CustomThemeFlowState(classic.copy(weights = classic.weights.copy(pageTitle = 900, body = 450)))
        flow.pick(FontRole.Heading, FontChoice.Catalog("space-grotesk"))
        assertEquals(CustomThemeStep.Header, flow.step, "a pick doesn't advance")
        assertEquals(FontChoice.Catalog("space-grotesk"), flow.draft.heading)
        assertEquals(Triple(700, 700, 600), with(flow.draft.weights) { Triple(pageTitle, headingLarge, headingSmall) }, "Space Grotesk stops at 700")
        assertEquals(450, flow.draft.weights.body, "the body's weight is untouched")
        flow.pick(FontRole.Body, FontChoice.Catalog("raleway"))
        assertEquals(500, flow.draft.weights.body, "Raleway's body weight is 500")
        assertEquals(500, flow.draft.weights.interfaceBase, "Same as body: the interface follows")
    }

    @Test
    fun closingDiscardsTheDraftAndDoneAppliesIt() {
        val backend = backend()
        val before = backend.current.value
        val flow = CustomThemeFlowState(backend.current.value.selection)
        flow.pick(FontRole.Heading, FontChoice.Catalog("instrument-serif"))
        flow.pick(FontRole.Code, FontChoice.Catalog("ibm-plex-mono"))
        flow.setInterface(FontChoice.Catalog("inter"))
        assertEquals(before, backend.current.value, "nothing applies before Done (closing just drops the flow)")
        assertNull(backend.customTheme.value)

        flow.done(backend)
        val applied = backend.current.value
        assertNull(applied.presetId, "a custom mix")
        assertEquals(flow.draft, applied.selection)
        assertEquals(flow.draft, backend.customTheme.value, "kept as the one custom theme")

        backend.applyPreset("modern")
        assertEquals("modern", backend.current.value.presetId)
        assertEquals(flow.draft, backend.customTheme.value, "picking a preset keeps the custom theme")
    }

    @Test
    fun weightsSlideSnapOrStay() {
        val selection = FontSelection.of(FontRegistry.preset("editorial")!!).withFont(FontRole.Interface, FontChoice.System("Noto Sans"))
        val weights = WeightsDraftState(selection)

        // Raleway (body): variable, continuous, ±10 per arrow, ±100 per page.
        weights.set(WeightRole.Body, 537.4f)
        assertEquals(537, weights.weights.body)
        weights.step(WeightRole.Body, 1, large = false)
        assertEquals(547, weights.weights.body)
        weights.step(WeightRole.Body, -1, large = true)
        assertEquals(447, weights.weights.body)
        weights.set(WeightRole.Body, 2000f)
        assertEquals(900, weights.weights.body, "clamped to the axis")

        // IBM Plex Mono (code): static, snaps to 400 · 500 · 600 · 700.
        assertEquals(FontWeightOptions.Stops(listOf(400, 500, 600, 700)), weights.options(WeightRole.Code))
        weights.set(WeightRole.Code, 640f)
        assertEquals(600, weights.weights.code)
        weights.step(WeightRole.Code, 1, large = false)
        assertEquals(700, weights.weights.code)
        weights.toEnd(WeightRole.Code, max = false)
        assertEquals(400, weights.weights.code)

        // An installed font: 400 · 700.
        weights.set(WeightRole.Interface, 520f)
        assertEquals(400, weights.weights.interfaceBase)

        // Instrument Serif (headings): one weight, the slider doesn't move.
        assertEquals(FontWeightOptions.Single(400), weights.options(WeightRole.PageTitle))
        weights.set(WeightRole.PageTitle, 800f)
        weights.step(WeightRole.PageTitle, 1, large = true)
        assertEquals(400, weights.weights.pageTitle)

        weights.reset()
        assertEquals(selection.defaultWeights, weights.weights)
    }

    @Test
    fun summaryLines() {
        val editorial = FontSelection.of(FontRegistry.preset("editorial")!!)
        assertEquals("Editorial · Instrument Serif · Raleway · IBM Plex Mono", fontsLine("Editorial", editorial))
        assertEquals("Theme defaults", weightsLine(editorial))
        assertEquals(
            "Title 400 · H1/H2 400 · H3 400 · body 600 · interface 500 · code 400",
            weightsLine(editorial.copy(weights = editorial.weights.copy(body = 600))),
        )
        assertEquals("Raleway 500", FontChoice.Catalog("raleway").nameWithBodyWeight())
    }

    @Test
    fun quantumIsTechyRenamed() {
        assertEquals("Quantum", FontRegistry.preset("techy")?.name, "an old stored id reads as the new one")
        assertEquals("quantum", FontThemeSetting.decode("techy")?.presetId)
    }
}
