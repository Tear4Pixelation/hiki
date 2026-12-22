package io.hiki.app.fonts

import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.settings.DevicePreferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The catalogue, the presets' defaults, the stored form and the migration (ui-settings.md §2.1.1). */
class FontThemeSettingTest {
    @Test
    fun catalogueIsConsistent() {
        assertEquals(FontRegistry.families.size, FontRegistry.families.map { it.id }.toSet().size, "family ids are unique")
        assertEquals(
            listOf("default", "classic", "editorial", "playful", "modern", "quantum", "readable", "expressive"),
            FontRegistry.presets.map { it.id },
        )
        for (preset in FontRegistry.presets) {
            val heading = assertNotNull(FontRegistry.family(preset.headingFamily), preset.id)
            val body = assertNotNull(FontRegistry.family(preset.bodyFamily), preset.id)
            assertEquals(FontUse.Code, FontRegistry.family(preset.codeFamily)?.use, preset.id)
            assertTrue(heading.use != FontUse.Code && body.use == FontUse.AllRoles, preset.id)
        }
        assertTrue(FontRegistry.familiesFor(FontRole.Heading).first().use == FontUse.HeadingsOnly, "display faces first")
        assertTrue(FontRegistry.families.all { it.licence == FontFamilyInfo.OFL })
    }

    @Test
    fun presetsMatchTheUsersDecisions() {
        fun preset(id: String) = assertNotNull(FontRegistry.preset(id))
        assertEquals("google-sans-flex", preset("default").headingFamily)
        assertEquals("google-sans-flex", preset("default").bodyFamily)
        assertEquals("jetbrains-mono", preset("default").codeFamily)
        // Inter headings 750/700/600 (the user's numbers; the page title was 800 until 2026-11-25), body and interface 400, code 400.
        assertEquals(RoleWeights(750, 700, 600, 400, 400, 400), preset("classic").weights)
        assertEquals(RoleWeights(750, 700, 600, 400, 400, 400), preset("default").weights)
        // Editorial: Instrument Serif has one weight; Raleway reads at 500.
        assertEquals(RoleWeights(400, 400, 400, 500, 500, 400), preset("editorial").weights)
        // Space Grotesk stops at 700.
        assertEquals(RoleWeights(700, 700, 600, 400, 400, 400), preset("modern").weights)
        assertEquals("playfair-display" to "inter", preset("playful").headingFamily to preset("playful").bodyFamily)
        assertEquals("funnel-display" to "inter", preset("quantum").headingFamily to preset("quantum").bodyFamily)
        assertEquals("atkinson-hyperlegible-next" to "atkinson-hyperlegible-next", preset("readable").headingFamily to preset("readable").bodyFamily)
        assertEquals("bricolage-grotesque" to "google-sans-flex", preset("expressive").headingFamily to preset("expressive").bodyFamily)
        assertEquals(1.12f, FontRegistry.family("instrument-serif")?.sizeScale)
    }

    @Test
    fun storedFormRoundTrips() {
        assertEquals("classic", FontThemeSetting.encode(FontThemeSetting.Classic))
        assertEquals(FontThemeSetting.Classic, FontThemeSetting.decode("classic"))
        val custom = FontThemeSetting.custom(
            FontSelection(
                heading = FontChoice.Catalog("playfair-display"),
                body = FontChoice.System("Noto Sans; Display=Pro"),
                interfaceFont = null,
                code = FontChoice.Catalog("ibm-plex-mono"),
                weights = RoleWeights(750, 650, 550, 420, 400, 500),
            ),
        )
        assertNull(custom.presetId)
        assertEquals(custom, FontThemeSetting.decode(FontThemeSetting.encode(custom)), "a system font's name with ; and = survives")
        val withInterface = custom.copy(selection = custom.selection.copy(interfaceFont = FontChoice.Catalog("inter")))
        assertEquals(withInterface, FontThemeSetting.decode(FontThemeSetting.encode(withInterface)))
        // A custom choice equal to a preset is that preset.
        assertEquals("modern", FontThemeSetting.custom(FontSelection.of(FontRegistry.preset("modern")!!)).presetId)
        assertNull(FontThemeSetting.decode("no-such-theme"))
    }

    @Test
    fun existingInstallKeepsClassicAndNewInstallGetsDefault() {
        val existing = InMemoryKeyValueStorage(mapOf("content.lastOpenedPage" to "p1", "ui.theme" to "dark"))
        assertEquals(FontThemeSetting.Classic, DevicePreferences(existing).fontTheme.value)
        assertEquals("classic", existing.read("ui.fontTheme"), "stored at once, so it never changes later")

        val fresh = InMemoryKeyValueStorage()
        assertEquals(FontThemeSetting.Default, DevicePreferences(fresh).fontTheme.value)
        assertEquals("default", fresh.read("ui.fontTheme"))
        // A later start of the new install, now with other keys written, stays on Default.
        fresh.write("ui.theme", "light")
        assertEquals(FontThemeSetting.Default, DevicePreferences(fresh).fontTheme.value)

        assertEquals(FontThemeSetting.Default, DevicePreferences(InMemoryKeyValueStorage(mapOf("ui.fontTheme" to "garbage", "ui.theme" to "dark"))).fontTheme.value)
    }

    @Test
    fun settingAThemePersistsIt() {
        val storage = InMemoryKeyValueStorage()
        val backend = DeviceFontThemeBackend(DevicePreferences(storage))
        backend.applyPreset("modern")
        assertEquals("modern", DevicePreferences(storage).fontTheme.value.presetId)
        backend.setWeight(WeightRole.PageTitle, 950)
        assertEquals("modern", backend.current.value.presetId, "950 snaps to Space Grotesk's 700: still the preset")
        backend.setWeight(WeightRole.PageTitle, 650)
        val reloaded = DevicePreferences(storage).fontTheme.value
        assertNull(reloaded.presetId, "a changed weight is Custom")
        assertEquals(650, reloaded.selection.weights.pageTitle)
        backend.setFont(FontRole.Heading, FontChoice.Catalog("inter"))
        assertEquals(750, backend.current.value.selection.weights.pageTitle, "choosing a font resets its weights")
    }

    @Test
    fun missingFontsFallBack() {
        val playful = FontSelection.of(FontRegistry.preset("playful")!!)
        val bundled = setOf("inter", "google-sans-flex", "jetbrains-mono")
        val isAvailable = { choice: FontChoice -> choice is FontChoice.Catalog && choice.id in bundled }
        assertEquals(FontChoice.Catalog("inter"), resolvedChoice(playful, FontRole.Heading, isAvailable), "a missing heading font falls back to the body font")
        val custom = playful.copy(body = FontChoice.System("Gone"), code = FontChoice.Catalog("ibm-plex-mono"))
        assertEquals(FontChoice.Catalog("google-sans-flex"), resolvedChoice(custom, FontRole.Body, isAvailable))
        assertEquals(FontChoice.Catalog("jetbrains-mono"), resolvedChoice(custom, FontRole.Code, isAvailable))
    }
}
