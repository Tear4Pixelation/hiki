package io.hiki.app.fonts

import androidx.compose.runtime.Composable
import io.hiki.app.settings.DevicePreferences
import kotlinx.coroutines.flow.StateFlow

/**
 * The seam for Settings → Appearance → Fonts and the theme grid (ui-settings.md §2.1.1). The UI builds against this
 * interface only; [DeviceFontThemeBackend] is the real one (per device, through [DevicePreferences]). Everything applies
 * live: the whole app re-sets in the new fonts, interface scale and text size stay on top.
 */
interface FontThemeBackend {
    /** The presets, in the picker's order ([FontRegistry.presets]). */
    val presets: List<FontThemePreset>

    /** The catalogue ([FontRegistry.families]); [isBundled] tells which can be drawn. */
    val families: List<FontFamilyInfo>

    /** The current setting (a preset id, or null for Custom, and the full selection). */
    val current: StateFlow<FontThemeSetting>

    /** The families a row offers (headings: display faces first, then "Also for text"; code: the mono families). */
    fun familiesFor(role: FontRole): List<FontFamilyInfo>

    /** Whether [familyId] ships with this app (false: not approved yet; choosing it falls back, see [resolvedChoice]). */
    fun isBundled(familyId: String): Boolean

    /** Whether the font chosen for [role] is drawn right now, or a fallback is (missing system font, unbundled family). */
    fun isFallback(role: FontRole): Boolean

    /** Applies a preset: its fonts and default weights, interface "Same as body". */
    fun applyPreset(presetId: String)

    /**
     * Sets [role]'s font. Resets that role's weights to the family's defaults ("choosing a font resets its roles to the
     * defaults"). For [FontRole.Interface], null is "Same as body". The style shows as Custom unless the result equals a preset.
     */
    fun setFont(role: FontRole, choice: FontChoice?)

    /** Sets one weight; snapped to what the role's family can draw (a static family's nearest weight). */
    fun setWeight(role: WeightRole, weight: Int)

    /** Applies a whole selection at once (e.g. the theme grid's "Customize" result). */
    fun apply(selection: FontSelection)

    /** Fonts installed on this device: [SystemFontsState.Supported] with their names (desktop), or not supported. */
    val systemFonts: SystemFontsState

    /** The weight range a weight slider offers for [role] in the current selection (a single-weight family: one value). */
    fun weightRange(role: WeightRole): IntRange

    /**
     * The one custom theme (ui-settings.md §2.1.1 "Create custom theme"), or null before one was made. Kept apart from
     * [current], so picking a preset keeps it (the theme grid's "Custom" card, "Edit custom theme").
     */
    val customTheme: StateFlow<FontSelection?>

    /** The custom flow's Done: [selection] becomes the custom theme (replacing the old one) and is applied. */
    fun saveCustomTheme(selection: FontSelection)

    /**
     * Whether the in-app setup step ("choose a font theme") should show: true until a theme was chosen. Per device
     * without an account; **per account** with one ([AccountFontThemeBackend]: `font.chosen`, so a second device of the
     * same account skips the step; false while the account's state isn't known yet, see its `themeChoiceNeeded`).
     */
    fun needsThemeChoice(): Boolean

    /** Records that a theme was chosen (the setup step's confirm, or its skip): [needsThemeChoice] answers false from now on. */
    fun markThemeChosen()
}

/** Installed fonts on this platform. */
sealed interface SystemFontsState {
    data class Supported(val families: List<String>) : SystemFontsState

    /** Web and Android for now (ui-settings.md §2.1.1). */
    data object NotSupported : SystemFontsState
}

/**
 * The fonts of a preset or a custom choice, for previews (preset cards, the preview segment, menu items set in their
 * own font). Provide it with `CompositionLocalProvider(LocalThemeFonts provides …)` or read its families directly.
 * Works for any selection, applied or not.
 */
@Composable
fun previewThemeFonts(selection: FontSelection): ThemeFonts = rememberThemeFonts(selection)

/** [previewThemeFonts] of a preset. */
@Composable
fun previewThemeFonts(preset: FontThemePreset): ThemeFonts = rememberThemeFonts(FontSelection.of(preset))

/**
 * The per-device backend: the device's preferences ([DevicePreferences.fontTheme]), for local use ("This computer
 * only", no account). [AccountFontThemeBackend] extends it with the account's theme for signed-in accounts; it overrides
 * [current] and [store], so every editing operation below works on whichever theme is active.
 */
open class DeviceFontThemeBackend(private val preferences: DevicePreferences) : FontThemeBackend {
    override val presets: List<FontThemePreset> get() = FontRegistry.presets

    override val families: List<FontFamilyInfo> get() = FontRegistry.families

    override val current: StateFlow<FontThemeSetting> get() = preferences.fontTheme

    /** Stores and applies [setting] (every change goes through here). */
    protected open fun store(setting: FontThemeSetting) = preferences.setFontTheme(setting)

    override fun needsThemeChoice(): Boolean = !preferences.fontThemeChosen

    override fun markThemeChosen() = preferences.setFontThemeChosen()

    override fun familiesFor(role: FontRole): List<FontFamilyInfo> = FontRegistry.familiesFor(role)

    override fun isBundled(familyId: String): Boolean = FontResources.isBundled(familyId)

    override fun isFallback(role: FontRole): Boolean {
        val selection = current.value.selection
        return resolvedChoice(selection, role) != selection.choiceFor(role)
    }

    override fun applyPreset(presetId: String) {
        if (FontRegistry.preset(presetId) != null) store(FontThemeSetting.preset(presetId))
    }

    override fun setFont(role: FontRole, choice: FontChoice?) = apply(current.value.selection.withFont(role, choice))

    override fun setWeight(role: WeightRole, weight: Int) {
        val selection = current.value.selection
        apply(selection.copy(weights = selection.weights.with(role, selection.choiceFor(role.font).weightOptions().snap(weight.toFloat()))))
    }

    override fun apply(selection: FontSelection) = store(FontThemeSetting.custom(selection))

    override val systemFonts: SystemFontsState
        get() = if (SystemFonts.supported) SystemFontsState.Supported(SystemFonts.families()) else SystemFontsState.NotSupported

    override fun weightRange(role: WeightRole): IntRange =
        current.value.selection.choiceFor(role.font).weightOptions().let { options -> options.min..options.max }

    /** The custom theme is kept per device (TEMPORARY): the account syncs the applied theme, not this spare one. */
    override val customTheme: StateFlow<FontSelection?> get() = preferences.customFontTheme

    override fun saveCustomTheme(selection: FontSelection) {
        preferences.setCustomFontTheme(selection)
        apply(selection)
    }
}
