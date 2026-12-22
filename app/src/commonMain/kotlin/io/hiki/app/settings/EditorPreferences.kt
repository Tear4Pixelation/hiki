package io.hiki.app.settings

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.data.KeyValueStorage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The width of the page column (ui-settings.md §2.3); null [maxWidth]: the whole content area. */
enum class PageWidth(val label: String, val maxWidth: Dp?) {
    Standard("Standard", 720.dp),
    Wide("Wide", 960.dp),
    Full("Full", null),
}

/** "Tab width" in code blocks: the spaces Tab inserts. */
enum class CodeTabWidth(val label: String, val spaces: Int) {
    Two("2", 2),
    Four("4", 4),
    Eight("8", 8),
    ;

    val text: String get() = " ".repeat(spaces)
}

/** One immutable snapshot of the editor's preferences, read by the editor ([io.hiki.app.editor.PageEditorState]). */
data class EditorSettings(
    val pageWidth: PageWidth = PageWidth.Standard,
    /** "Smart quotes and dashes": straight quotes typed outside code become curly ones, `--` an en dash. */
    val smartQuotes: Boolean = true,
    /** "Check spelling": the soft keyboard's corrections and suggestions (Android; never in code blocks). Per device. */
    val spellCheck: Boolean = true,
    /** "/" and "[[" open their menus while typing. */
    val inlineMenus: Boolean = true,
    /**
     * "Close brackets and quotes": `(`, `[`, `{`, `"` and `` ` `` insert their closer, and typing a closer or a run's
     * closing marker (`*`, `**`, `~~`, …) that is already there moves past it ([io.hiki.app.editor.AutoPairs]).
     */
    val autoPair: Boolean = true,
    val codeTabWidth: CodeTabWidth = CodeTabWidth.Four,
    /** Programming ligatures (`->`, `!=`) in code blocks and inline code. */
    val codeLigatures: Boolean = true,
    /** "Date format" (Dates and times): how dates are written everywhere ([HikiDateTime]). */
    val dateFormat: DateFormat = DateFormat.System,
    /** "Time format": 24- or 12-hour times, or the platform's. */
    val timeFormat: TimeFormat = TimeFormat.System,
    /**
     * "Show others when I'm on a page" (accounts.md A28): off, the app never announces the user on a page (one-sided:
     * they still see who else is there). Per account, on by default.
     */
    val showPresence: Boolean = true,
) {
    companion object {
        /**
         * The editor without Settings around it (previews, tests, an editor state before its first composition): the
         * behaviour from before Settings existed (no smart punctuation, 2-space Tab, full width).
         */
        val Plain = EditorSettings(pageWidth = PageWidth.Full, smartQuotes = false, autoPair = false, codeTabWidth = CodeTabWidth.Two)
    }
}

/** The keys (ui-settings.md §2.3). Account-scoped keys get the account's prefix ([EditorPreferences.useAccount]). */
internal object EditorKeys {
    const val PAGE_WIDTH = "editor.pageWidth"
    const val SMART_QUOTES = "editor.smartQuotes"
    const val INLINE_MENUS = "editor.inlineMenus"
    const val AUTO_PAIR = "editor.autoPair"
    const val TAB_WIDTH = "code.tabWidth"
    const val CODE_LIGATURES = "code.ligatures"
    const val DATE_FORMAT = "format.date"
    const val TIME_FORMAT = "format.time"
    const val SHOW_PRESENCE = "presence.showMe"

    /** Per device: the platform's dictionaries (§8.1). */
    const val SPELL_CHECK = "editor.spellCheck"
}

/**
 * Settings → Editing. Writing habits belong to the person, so these keys are **per account** (ui-settings.md §8.1):
 * until `GET/PATCH /api/v1/me/preferences` exists they are stored on this device under `account/<accountKey>/…`
 * (TEMPORARY), so two accounts on one device already differ; without an account (local mode) under the plain key.
 * Spell check stays per device. [settings] is the live snapshot for the current account; its date and time formats go
 * to the app's one formatter, [HikiDateTime], whenever they change.
 */
class EditorPreferences(private val storage: KeyValueStorage) {
    private var accountKey: String? = null
    private val mutableSettings = MutableStateFlow(load())

    val settings: StateFlow<EditorSettings> = mutableSettings.asStateFlow()

    init {
        applyFormats()
    }

    /** Switches to [accountKey]'s values (the open workspace's account; null: no account). */
    fun useAccount(accountKey: String?) {
        if (this.accountKey == accountKey) return
        this.accountKey = accountKey
        mutableSettings.value = load()
        applyFormats()
    }

    fun setDateFormat(format: DateFormat) = update(accountScoped(EditorKeys.DATE_FORMAT), format.key) { it.copy(dateFormat = format) }

    fun setTimeFormat(format: TimeFormat) = update(accountScoped(EditorKeys.TIME_FORMAT), format.key) { it.copy(timeFormat = format) }

    private fun applyFormats() = HikiDateTime.use(mutableSettings.value.dateFormat, mutableSettings.value.timeFormat)

    fun setPageWidth(width: PageWidth) = update(accountScoped(EditorKeys.PAGE_WIDTH), width.name.lowercase()) { it.copy(pageWidth = width) }

    fun setSmartQuotes(enabled: Boolean) = update(accountScoped(EditorKeys.SMART_QUOTES), enabled.toString()) { it.copy(smartQuotes = enabled) }

    fun setSpellCheck(enabled: Boolean) = update(EditorKeys.SPELL_CHECK, enabled.toString()) { it.copy(spellCheck = enabled) }

    fun setInlineMenus(enabled: Boolean) = update(accountScoped(EditorKeys.INLINE_MENUS), enabled.toString()) { it.copy(inlineMenus = enabled) }

    fun setAutoPair(enabled: Boolean) = update(accountScoped(EditorKeys.AUTO_PAIR), enabled.toString()) { it.copy(autoPair = enabled) }

    fun setCodeTabWidth(width: CodeTabWidth) = update(accountScoped(EditorKeys.TAB_WIDTH), width.spaces.toString()) { it.copy(codeTabWidth = width) }

    fun setShowPresence(enabled: Boolean) = update(accountScoped(EditorKeys.SHOW_PRESENCE), enabled.toString()) { it.copy(showPresence = enabled) }

    fun setCodeLigatures(enabled: Boolean) = update(accountScoped(EditorKeys.CODE_LIGATURES), enabled.toString()) { it.copy(codeLigatures = enabled) }

    /** The stored key of an account-scoped setting for the current account. */
    internal fun accountScoped(key: String): String = accountKey?.let { "account/$it/$key" } ?: key

    private fun load(): EditorSettings {
        val defaults = EditorSettings()
        fun flag(key: String, fallback: Boolean) = storage.read(key)?.toBooleanStrictOrNull() ?: fallback
        return EditorSettings(
            pageWidth = decodeEnum(storage.read(accountScoped(EditorKeys.PAGE_WIDTH)), defaults.pageWidth),
            smartQuotes = flag(accountScoped(EditorKeys.SMART_QUOTES), defaults.smartQuotes),
            spellCheck = flag(EditorKeys.SPELL_CHECK, defaults.spellCheck),
            inlineMenus = flag(accountScoped(EditorKeys.INLINE_MENUS), defaults.inlineMenus),
            autoPair = flag(accountScoped(EditorKeys.AUTO_PAIR), defaults.autoPair),
            codeTabWidth = storage.read(accountScoped(EditorKeys.TAB_WIDTH))?.toIntOrNull()?.let { spaces -> CodeTabWidth.entries.firstOrNull { it.spaces == spaces } }
                ?: defaults.codeTabWidth,
            codeLigatures = flag(accountScoped(EditorKeys.CODE_LIGATURES), defaults.codeLigatures),
            dateFormat = DateFormat.ofKey(storage.read(accountScoped(EditorKeys.DATE_FORMAT))),
            timeFormat = TimeFormat.ofKey(storage.read(accountScoped(EditorKeys.TIME_FORMAT))),
            showPresence = flag(accountScoped(EditorKeys.SHOW_PRESENCE), defaults.showPresence),
        )
    }

    private fun update(key: String, stored: String, change: (EditorSettings) -> EditorSettings) {
        val next = change(mutableSettings.value)
        if (next == mutableSettings.value) return
        mutableSettings.value = next
        storage.write(key, stored)
        applyFormats()
    }
}
