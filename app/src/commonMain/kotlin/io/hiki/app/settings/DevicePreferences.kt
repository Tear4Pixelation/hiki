package io.hiki.app.settings

import androidx.compose.runtime.staticCompositionLocalOf
import io.hiki.app.data.KeyValueStorage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// Settings of this device (hiki/docs/ui-settings.md §8.1): Appearance lives in the app's local key-value storage
// (desktop: the properties file in the data directory; Android: SharedPreferences; web: localStorage), never synced.
// Editing is per account ([EditorPreferences]). Each value is a StateFlow, so whatever reads it changes at once.

/** The colour theme: follow the system, or always light or dark. */
enum class ThemeMode(val label: String) {
    System("System"),
    Light("Light"),
    Dark("Dark"),
}

/** Text size (ui-settings.md §2.1): a factor on the platform's font scale for the content (pages), not the chrome. */
enum class TextSize(val label: String, val scale: Float) {
    Small("Small", 0.9f),
    Default("Default", 1f),
    Large("Large", 1.15f),
    Larger("Larger", 1.3f),
}

/**
 * Interface scale (ui-settings.md §2.1): a factor on the platform's density for the whole app (dp and sp, chrome and
 * content), for screens whose reported density is off. Text size multiplies on top of it. Stored as a percentage.
 */
object InterfaceScale {
    /** The steps, in per cent; the menu offers these and the shortcuts step through them. */
    val steps: List<Int> = listOf(75, 80, 90, 100, 110, 125, 150, 175, 200)

    const val DEFAULT: Int = 100

    /** "125 %" (a no-break space, the specs' style). */
    fun label(percent: Int): String = "$percent %"

    /** The factor on the density: 1.25 for 125. */
    fun factor(percent: Int): Float = percent / 100f

    /** The next larger step, or [percent] at the largest. */
    fun larger(percent: Int): Int = steps.firstOrNull { it > percent } ?: steps.last()

    /** The next smaller step, or [percent] at the smallest. */
    fun smaller(percent: Int): Int = steps.lastOrNull { it < percent } ?: steps.first()

    /** A stored value as a step: anything else (old, edited by hand, missing) is the default. */
    fun decode(text: String?): Int = text?.trim()?.toIntOrNull()?.takeIf { it in steps } ?: DEFAULT
}

/** Animations (ui-settings.md §2.1): follow the platform's reduce-motion setting, or force reduced or full motion. */
enum class MotionPreference(val label: String) {
    System("System"),
    Reduced("Reduced"),
    Full("Full"),
}

/** The keys of the device preferences (ui-settings.md §2.1); stable, they are persisted. */
internal object PreferenceKeys {
    const val THEME = "ui.theme"
    const val DYNAMIC_COLOR = "ui.dynamicColor"
    const val TEXT_SCALE = "ui.textScale"
    const val INTERFACE_SCALE = "ui.interfaceScale"
    const val MOTION = "ui.motion"
    const val FONT_THEME = "ui.fontTheme"

    /** `true` once a font theme was chosen on this device without an account (the setup step's per-device flag). */
    const val FONT_THEME_CHOSEN = "ui.fontThemeChosen"

    /** The one custom font theme (the stored form of a custom [io.hiki.app.fonts.FontThemeSetting]), kept while a preset is applied. */
    const val FONT_THEME_CUSTOM = "ui.fontThemeCustom"

    /**
     * "vibrant" or "standard": Menu colours, the M3 colour style of the formatting bar and the menus
     * (docs/ui-formatting-bar.md). The key the open workspace's local settings used before ui-settings-split.md; every
     * workspace's settings were in this same device store, so the stored value carries over as it is.
     */
    const val COLOR_STYLE = "ui.colorStyle"

    /** Find & replace's "Search in" (docs/ui-find-replace.md §3.2, Q17): the flags that are on, [io.hiki.core.find.FindScope.encode]. */
    const val FIND_SCOPE = "ui.findScope"

    /** "beside" or "icons": Inline comments (docs/comments.md §3), formerly read through the workspace's local settings. */
    const val COMMENTS_INLINE = "comments.inline"
}

internal inline fun <reified Value : Enum<Value>> decodeEnum(text: String?, fallback: Value): Value =
    enumValues<Value>().firstOrNull { it.name.equals(text, ignoreCase = true) } ?: fallback

/**
 * The device's preferences: Appearance (theme, wallpaper colours, text size, animations) and the editor's
 * ([editor], per account). The theme, colours and motion apply above the whole app ([io.hiki.app.HikiApp]); dynamic
 * colour only where [supportsDynamicColor] (Android 12 and later).
 */
class DevicePreferences(
    /** The platform's settings store; the account font themes keep their per-account cache in it too. */
    internal val storage: KeyValueStorage,
) : io.hiki.app.comments.InlineCommentsPreference {
    private val mutableColorStyle = MutableStateFlow(decodeEnum(storage.read(PreferenceKeys.COLOR_STYLE), io.hiki.app.ui.menu.HikiColorStyle.Vibrant))
    private val mutableInlineComments = MutableStateFlow(io.hiki.app.comments.InlineComments.ofKey(storage.read(PreferenceKeys.COMMENTS_INLINE)))

    /**
     * Menu colours (ui-settings-split.md #3): vibrant or standard for the formatting bar and every menu, once per device
     * (it used to follow the open workspace's settings object). Default vibrant.
     */
    val colorStyle: StateFlow<io.hiki.app.ui.menu.HikiColorStyle> = mutableColorStyle.asStateFlow()

    fun setColorStyle(style: io.hiki.app.ui.menu.HikiColorStyle) = update(mutableColorStyle, style, PreferenceKeys.COLOR_STYLE, style.name.lowercase())

    private val mutableFindScope = MutableStateFlow(io.hiki.core.find.FindScope.decode(storage.read(PreferenceKeys.FIND_SCOPE)))

    /** Find & replace's "Search in" (ui-find-replace.md §3.2, approved Q17): personal, kept across sessions, per device. */
    val findScope: StateFlow<io.hiki.core.find.FindScope> = mutableFindScope.asStateFlow()

    fun setFindScope(scope: io.hiki.core.find.FindScope) = update(mutableFindScope, scope, PreferenceKeys.FIND_SCOPE, scope.encode())

    /** Inline comments (comments.md §3; Settings → Editing → Comments and the comments sidebar's ⋮ menu), per device. */
    override val inline: StateFlow<io.hiki.app.comments.InlineComments> = mutableInlineComments.asStateFlow()

    override fun setInline(inline: io.hiki.app.comments.InlineComments) = update(mutableInlineComments, inline, PreferenceKeys.COMMENTS_INLINE, inline.key)

    private val mutableTheme = MutableStateFlow(decodeEnum(storage.read(PreferenceKeys.THEME), ThemeMode.System))
    private val mutableDynamicColor = MutableStateFlow(storage.read(PreferenceKeys.DYNAMIC_COLOR)?.toBooleanStrictOrNull() ?: false)
    private val mutableTextSize = MutableStateFlow(decodeEnum(storage.read(PreferenceKeys.TEXT_SCALE), TextSize.Default))
    private val mutableInterfaceScale = MutableStateFlow(InterfaceScale.decode(storage.read(PreferenceKeys.INTERFACE_SCALE)))
    private val mutableMotion = MutableStateFlow(decodeEnum(storage.read(PreferenceKeys.MOTION), MotionPreference.System))
    private val mutableFontTheme = MutableStateFlow(readFontTheme())
    private val mutableCustomFontTheme = MutableStateFlow(io.hiki.app.fonts.FontThemeSetting.decode(storage.read(PreferenceKeys.FONT_THEME_CUSTOM))?.selection)

    val theme: StateFlow<ThemeMode> = mutableTheme.asStateFlow()

    /** "Wallpaper colours" (Android 12+): the wallpaper's scheme instead of the baseline one; off by default. */
    val dynamicColor: StateFlow<Boolean> = mutableDynamicColor.asStateFlow()

    val textSize: StateFlow<TextSize> = mutableTextSize.asStateFlow()

    /** Interface scale in per cent, one of [InterfaceScale.steps]; applied above the whole app ([io.hiki.app.HikiApp]). */
    val interfaceScale: StateFlow<Int> = mutableInterfaceScale.asStateFlow()

    val motion: StateFlow<MotionPreference> = mutableMotion.asStateFlow()

    /**
     * The font theme (ui-settings.md §2.1.1): a preset or a custom choice of fonts and weights, applied above the whole
     * app ([io.hiki.app.HikiApp] → `HikiTheme`) for **local use** (no account); a signed-in account's theme is the
     * account's ([io.hiki.app.fonts.AccountFontThemeBackend]), and this one seeds it on the account's first sync. Change it
     * through [io.hiki.app.fonts.FontThemeBackend].
     */
    val fontTheme: StateFlow<io.hiki.app.fonts.FontThemeSetting> = mutableFontTheme.asStateFlow()

    /** The one custom font theme, or null before one was made (kept while a preset is applied). */
    val customFontTheme: StateFlow<io.hiki.app.fonts.FontSelection?> = mutableCustomFontTheme.asStateFlow()

    /** Settings → Editing, in the same storage (per account; see [EditorPreferences]). */
    val editor: EditorPreferences = EditorPreferences(storage)

    /** Spelling and grammar checking with [engine], its settings and words in the same storage; [scope] is the app's. */
    fun spellChecking(engine: io.hiki.app.spelling.SpellEngine, scope: kotlinx.coroutines.CoroutineScope): io.hiki.app.spelling.SpellChecking =
        io.hiki.app.spelling.SpellChecking(engine, editor, storage, scope)

    /** The Export dialog's last used format and options. */
    val export: ExportPreferences = ExportPreferences(storage)

    /** The choice pickers' recent emoji and custom colours (ui-select.md "Recent"), per device. */
    val choiceRecents: io.hiki.app.select.ChoiceRecents = io.hiki.app.select.ChoiceRecents(storage)

    /** The database block's one-time tips (how often they were shown), per device. */
    val databaseTips: io.hiki.app.databases.DatabaseTips = io.hiki.app.databases.DatabaseTips(storage)

    /** The editor's Ctrl/Cmd+Click tip after a link's Open ("Don't show again"), per device. */
    val linkTips: io.hiki.app.editor.LinkTips = io.hiki.app.editor.LinkTips(storage)

    /** Each canvas's last pan and zoom on this device (docs/canvas.md §2.8, decided 10: never synced). */
    val canvasViewports: io.hiki.app.canvas.CanvasViewportMemory = io.hiki.app.canvas.CanvasViewportMemory(storage)

    fun setTheme(mode: ThemeMode) = update(mutableTheme, mode, PreferenceKeys.THEME, mode.name.lowercase())

    fun setDynamicColor(enabled: Boolean) = update(mutableDynamicColor, enabled, PreferenceKeys.DYNAMIC_COLOR, enabled.toString())

    fun setTextSize(size: TextSize) = update(mutableTextSize, size, PreferenceKeys.TEXT_SCALE, size.name.lowercase())

    /** Sets the interface scale; a value between the steps snaps to the nearest one. */
    fun setInterfaceScale(percent: Int) {
        val step = InterfaceScale.steps.minBy { kotlin.math.abs(it - percent) }
        update(mutableInterfaceScale, step, PreferenceKeys.INTERFACE_SCALE, step.toString())
    }

    fun increaseInterfaceScale() = setInterfaceScale(InterfaceScale.larger(interfaceScale.value))

    fun decreaseInterfaceScale() = setInterfaceScale(InterfaceScale.smaller(interfaceScale.value))

    fun resetInterfaceScale() = setInterfaceScale(InterfaceScale.DEFAULT)

    fun setMotion(motion: MotionPreference) = update(mutableMotion, motion, PreferenceKeys.MOTION, motion.name.lowercase())

    fun setFontTheme(setting: io.hiki.app.fonts.FontThemeSetting) =
        update(mutableFontTheme, setting, PreferenceKeys.FONT_THEME, io.hiki.app.fonts.FontThemeSetting.encode(setting))

    /** Whether a font theme was chosen on this device (local use, no account); see `FontThemeBackend.needsThemeChoice`. */
    val fontThemeChosen: Boolean get() = storage.read(PreferenceKeys.FONT_THEME_CHOSEN) == "true"

    fun setFontThemeChosen() = storage.write(PreferenceKeys.FONT_THEME_CHOSEN, "true")

    fun setCustomFontTheme(selection: io.hiki.app.fonts.FontSelection) {
        mutableCustomFontTheme.value = selection
        storage.write(PreferenceKeys.FONT_THEME_CUSTOM, io.hiki.app.fonts.FontThemeSetting.encode(io.hiki.app.fonts.FontThemeSetting(null, selection)))
    }

    /**
     * The stored font theme; without one (the first start of this version) the migration picks Classic for an existing
     * install and Default for a new one, and stores it at once so the choice never changes later.
     */
    private fun readFontTheme(): io.hiki.app.fonts.FontThemeSetting {
        val stored = storage.read(PreferenceKeys.FONT_THEME)
        io.hiki.app.fonts.FontThemeSetting.decode(stored)?.let { return it }
        val initial = if (stored != null) {
            io.hiki.app.fonts.FontThemeSetting.Default // unreadable (edited by hand, or from a newer version): the default
        } else {
            io.hiki.app.fonts.FontThemeSetting.initial { key -> storage.read(key) != null }
        }
        storage.write(PreferenceKeys.FONT_THEME, io.hiki.app.fonts.FontThemeSetting.encode(initial))
        return initial
    }

    private fun <Value> update(flow: MutableStateFlow<Value>, value: Value, key: String, stored: String) {
        if (flow.value == value) return
        flow.value = value
        storage.write(key, stored)
    }
}

/**
 * [content] at the interface scale [percent] (ui-settings.md §2.1): the density times the scale, so every dp and sp
 * grows or shrinks; the font scale stays the platform's, so Text size still multiplies on top of it. Popups and dialogs
 * take the density from their composition, so they scale too.
 */
@androidx.compose.runtime.Composable
fun ProvideInterfaceScale(percent: Int, content: @androidx.compose.runtime.Composable () -> Unit) {
    val base = androidx.compose.ui.platform.LocalDensity.current
    val scaled = androidx.compose.runtime.remember(base, percent) {
        if (percent == InterfaceScale.DEFAULT) base else androidx.compose.ui.unit.Density(base.density * InterfaceScale.factor(percent), base.fontScale)
    }
    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides scaled, content = content)
}

/**
 * [content] at the text size [scale] (ui-settings.md §2.1, the page only): the font scale times [scale], so every sp
 * grows and dp sizes stay; it multiplies with the interface scale above ([ProvideInterfaceScale]) and the platform's.
 */
@androidx.compose.runtime.Composable
fun ProvideTextSize(scale: Float, content: @androidx.compose.runtime.Composable () -> Unit) {
    val base = androidx.compose.ui.platform.LocalDensity.current
    val scaled = androidx.compose.runtime.remember(base, scale) { androidx.compose.ui.unit.Density(base.density, base.fontScale * scale) }
    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides scaled, content = content)
}

/** The device preferences of the running app, for the screens that read them (the editor, Settings). */
val LocalDevicePreferences = staticCompositionLocalOf<DevicePreferences?> { null }
