package io.hiki.app.fonts

import androidx.compose.runtime.staticCompositionLocalOf
import io.hiki.app.accounts.AccountBackend
import io.hiki.app.accounts.AccountCallResult
import io.hiki.app.settings.DevicePreferences
import io.hiki.core.accounts.AccountPreferences
import io.hiki.core.accounts.PreferencesPatch
import io.hiki.core.accounts.PreferencesResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The font theme backend the app root provides (an [AccountFontThemeBackend] with accounts); null in bare previews. */
val LocalFontThemeBackend = staticCompositionLocalOf<FontThemeBackend?> { null }

/** The answer of the account preferences API, as [AccountFontThemeBackend] needs it. */
sealed interface PreferencesAnswer {
    data class Done(val response: PreferencesResponse) : PreferencesAnswer

    /** Offline, the server failed, or the session ended: try again later. */
    data object Unavailable : PreferencesAnswer

    /** The server refused the change (a value it won't store): don't send it again. */
    data object Refused : PreferencesAnswer
}

/** The account preferences endpoint (`GET`/`PATCH /api/v1/me/preferences`), per account on this device. */
interface AccountPreferencesRemote {
    suspend fun fetch(accountKey: String): PreferencesAnswer

    suspend fun change(accountKey: String, patch: PreferencesPatch): PreferencesAnswer
}

/** [AccountBackend]'s preference calls as an [AccountPreferencesRemote]. */
fun AccountBackend.preferencesRemote(): AccountPreferencesRemote = object : AccountPreferencesRemote {
    override suspend fun fetch(accountKey: String): PreferencesAnswer = answerOf(preferences(accountKey))

    override suspend fun change(accountKey: String, patch: PreferencesPatch): PreferencesAnswer = answerOf(changePreferences(accountKey, patch))

    private fun answerOf(result: AccountCallResult<PreferencesResponse>): PreferencesAnswer = when (result) {
        is AccountCallResult.Done -> PreferencesAnswer.Done(result.value)
        is AccountCallResult.Refused -> PreferencesAnswer.Refused
        else -> PreferencesAnswer.Unavailable
    }
}

/**
 * The synced form of a font theme (ui-settings.md §2.1.1 "Follows the account"): a preset's id as it is, or the custom
 * form with every **system font's name left out** (`system:` alone). The name stays on the device that installed it
 * ([localFontsOf]); another device fills that role with its own system font for it, if it has one, or falls back as the
 * plumbing does (`resolvedChoice`: heading and interface to the body font, body to Google Sans Flex, code to JetBrains
 * Mono).
 */
internal object FontThemeSync {
    private const val SYSTEM_PLACEHOLDER = "system:"

    /** [setting] as it is uploaded: system font names removed. */
    fun toSynced(setting: FontThemeSetting): String {
        setting.presetId?.let { return it }
        val selection = setting.selection
        fun withoutName(choice: FontChoice): FontChoice = if (choice is FontChoice.System) FontChoice.System("") else choice
        return FontThemeSetting.encode(
            FontThemeSetting(
                null,
                selection.copy(
                    heading = withoutName(selection.heading),
                    body = withoutName(selection.body),
                    interfaceFont = selection.interfaceFont?.let(::withoutName),
                    code = withoutName(selection.code),
                ),
            ),
        )
    }

    /**
     * The synced [text] on this device: each `system:` role takes this device's own system font for that role
     * ([localFonts]), or an unnamed system font, which isn't installed anywhere and so falls back. Null if unreadable.
     */
    fun fromSynced(text: String?, localFonts: Map<FontRole, String>): FontThemeSetting? {
        val decoded = FontThemeSetting.decode(text) ?: return null
        if (decoded.presetId != null || text == null) return decoded
        val fields = text.removePrefix("custom;").split(';').mapNotNull { field ->
            val separator = field.indexOf('=')
            if (separator < 0) null else field.substring(0, separator) to field.substring(separator + 1)
        }.toMap()
        fun placeholder(field: String) = fields[field] == SYSTEM_PLACEHOLDER
        fun local(role: FontRole) = FontChoice.System(localFonts[role].orEmpty())
        val selection = decoded.selection
        return FontThemeSetting(
            null,
            selection.copy(
                heading = if (placeholder("heading")) local(FontRole.Heading) else selection.heading,
                body = if (placeholder("body")) local(FontRole.Body) else selection.body,
                interfaceFont = if (placeholder("interface")) local(FontRole.Interface) else selection.interfaceFont,
                code = if (placeholder("code")) local(FontRole.Code) else selection.code,
            ),
        )
    }

    /** This device's system fonts per role after [setting] was chosen here: named ones recorded, catalogue roles cleared. */
    fun localFontsAfter(previous: Map<FontRole, String>, setting: FontThemeSetting): Map<FontRole, String> {
        val selection = setting.selection
        val result = previous.toMutableMap()
        val choices = listOf(FontRole.Heading to selection.heading, FontRole.Body to selection.body, FontRole.Interface to selection.interfaceFont, FontRole.Code to selection.code)
        for ((role, choice) in choices) {
            when {
                choice is FontChoice.System && choice.familyName.isNotBlank() -> result[role] = choice.familyName
                // An unnamed one (another device's system font): this device's own for the role, if any, stays.
                choice is FontChoice.System -> Unit
                else -> result.remove(role)
            }
        }
        return result
    }

    fun encodeLocalFonts(fonts: Map<FontRole, String>): String =
        fonts.entries.sortedBy { it.key.ordinal }.joinToString(";") { (role, name) -> "${role.name}=${escape(name)}" }

    fun decodeLocalFonts(text: String?): Map<FontRole, String> = text.orEmpty().split(';').mapNotNull { field ->
        val separator = field.indexOf('=')
        if (separator < 0) return@mapNotNull null
        val role = FontRole.entries.firstOrNull { it.name == field.substring(0, separator) } ?: return@mapNotNull null
        role to unescape(field.substring(separator + 1))
    }.toMap()

    private fun escape(value: String): String = value.replace("%", "%25").replace(";", "%3B").replace("=", "%3D")

    private fun unescape(value: String): String = value.replace("%3D", "=").replace("%3B", ";").replace("%25", "%")
}

/**
 * **The font theme follows the account** (the user's decision, 2026-11-25; ui-settings.md §2.1.1 "Follows the
 * account"): chosen once, the same on every device of a signed-in account. Local use (no account, or a server without
 * accounts) stays per device ([DeviceFontThemeBackend]). [useAccount] follows the open workspace's account: switching
 * applies that account's theme at once, from this device's cache, then syncs.
 *
 * - **Cache** per device and account in the settings store (`account/<accountKey>/font.*`), so the app starts offline in
 *   the right theme. The theme is cached in its synced form; this device's system fonts per role next to it.
 * - **Changes** apply at once, are queued (`preferences.pending`) and sent; offline they wait and go with the next sync
 *   ([useAccount] again, a later change). The server keeps the **last write it receives**.
 * - **First sync** of an account on this device: if the account has no theme yet, this device's current one (Classic on
 *   existing installs, Default on new ones) is uploaded and becomes the account's; if it has one, it is adopted. A
 *   theme changed on this device before that first sync is newer intent and is sent instead of adopting.
 * - **Setup step** ([needsThemeChoice]): per account (`font.chosen`); unknown until the first sync, and false meanwhile
 *   ([themeChoiceNeeded] turns true once the account is known not to have chosen).
 */
class AccountFontThemeBackend(
    private val preferences: DevicePreferences,
    private val remote: AccountPreferencesRemote,
    private val scope: CoroutineScope,
) : DeviceFontThemeBackend(preferences) {
    private val storage get() = preferences.storage
    private val syncLock = Mutex()

    /** The open workspace's account, null for local use. */
    var activeAccount: String? = null
        private set

    private val mutableCurrent = MutableStateFlow(preferences.fontTheme.value)
    override val current: StateFlow<FontThemeSetting> = mutableCurrent.asStateFlow()

    private val mutableChoiceNeeded = MutableStateFlow(!preferences.fontThemeChosen)

    /** [needsThemeChoice], live: the setup step can wait for the first sync. */
    val themeChoiceNeeded: StateFlow<Boolean> = mutableChoiceNeeded.asStateFlow()

    /**
     * Follows [accountKey] (the open workspace's signed-in account; null: local use). Applies its cached theme now and
     * syncs in [scope]. Call it again (same key) to retry a sync, e.g. when the account is back online.
     */
    fun useAccount(accountKey: String?) {
        activeAccount = accountKey
        if (accountKey != null) seed(accountKey)
        refresh()
        if (accountKey != null) scope.launch { sync(accountKey) }
    }

    override fun store(setting: FontThemeSetting) {
        val accountKey = activeAccount ?: return super.store(setting).also { refresh() }
        storage.write(key(accountKey, THEME), FontThemeSync.toSynced(setting))
        val localFonts = FontThemeSync.localFontsAfter(localFontsOf(accountKey), setting)
        storage.write(key(accountKey, LOCAL_FONTS), FontThemeSync.encodeLocalFonts(localFonts).ifEmpty { null })
        addPending(accountKey, AccountPreferences.FONT_THEME)
        refresh()
        scope.launch { sync(accountKey) }
    }

    override fun needsThemeChoice(): Boolean {
        val accountKey = activeAccount ?: return super.needsThemeChoice()
        return when {
            storage.read(key(accountKey, CHOSEN)) == "true" -> false
            storage.read(key(accountKey, SYNCED)) == "true" -> true
            else -> false
        }
    }

    override fun markThemeChosen() {
        val accountKey = activeAccount ?: return super.markThemeChosen().also { refresh() }
        storage.write(key(accountKey, CHOSEN), "true")
        addPending(accountKey, AccountPreferences.FONT_CHOSEN)
        refresh()
        scope.launch { sync(accountKey) }
    }

    /**
     * Brings [accountKey]'s cache and the server together: the first sync's migration, then the queued changes (or, with
     * none, the server's current values). Returns false if the server couldn't be reached (the queue stays).
     */
    suspend fun sync(accountKey: String): Boolean = syncLock.withLock {
        seed(accountKey)
        var fetched = false
        if (storage.read(key(accountKey, SYNCED)) != "true") {
            val answer = remote.fetch(accountKey) as? PreferencesAnswer.Done ?: return@withLock false
            adopt(accountKey, answer.response)
            // The migration: what the account doesn't have yet, this device's value becomes.
            if (AccountPreferences.FONT_THEME !in answer.response.values) addPending(accountKey, AccountPreferences.FONT_THEME)
            if (AccountPreferences.FONT_CHOSEN !in answer.response.values && storage.read(key(accountKey, CHOSEN)) == "true") {
                addPending(accountKey, AccountPreferences.FONT_CHOSEN)
            }
            storage.write(key(accountKey, SYNCED), "true")
            fetched = true
        }
        val pending = pendingOf(accountKey)
        if (pending.isNotEmpty()) {
            val sent = pending.associateWith { valueOf(accountKey, it) }
            val patch = PreferencesPatch(
                set = sent.mapNotNull { (name, value) -> value?.let { name to it } }.toMap(),
                remove = sent.filterValues { it == null }.keys.toList(),
            )
            when (val answer = remote.change(accountKey, patch)) {
                PreferencesAnswer.Unavailable -> return@withLock false
                // A value the server won't keep stays on this device only; it isn't sent again.
                PreferencesAnswer.Refused -> writePending(accountKey, pendingOf(accountKey) - sent.keys)
                is PreferencesAnswer.Done -> {
                    // Only what is unchanged since it was sent leaves the queue (a change made meanwhile goes next time).
                    writePending(accountKey, pendingOf(accountKey).filter { it !in sent || valueOf(accountKey, it) != sent[it] }.toSet())
                    adopt(accountKey, answer.response)
                }
            }
        } else if (!fetched) {
            val answer = remote.fetch(accountKey) as? PreferencesAnswer.Done ?: return@withLock false
            adopt(accountKey, answer.response)
        }
        refresh()
        true
    }

    /** Takes the server's values for the keys this device has no change waiting for. */
    private fun adopt(accountKey: String, response: PreferencesResponse) {
        val pending = pendingOf(accountKey)
        val theme = response.values[AccountPreferences.FONT_THEME]
        if (theme != null && AccountPreferences.FONT_THEME !in pending && FontThemeSync.fromSynced(theme, emptyMap()) != null) {
            storage.write(key(accountKey, THEME), theme)
        }
        if (response.values[AccountPreferences.FONT_CHOSEN] == "true" && AccountPreferences.FONT_CHOSEN !in pending) {
            storage.write(key(accountKey, CHOSEN), "true")
        }
        if (accountKey == activeAccount) refresh()
    }

    /** An account new to this device starts from this device's theme (and its chosen flag), until the first sync. */
    private fun seed(accountKey: String) {
        if (storage.read(key(accountKey, THEME)) != null) return
        val deviceTheme = preferences.fontTheme.value
        storage.write(key(accountKey, THEME), FontThemeSync.toSynced(deviceTheme))
        storage.write(key(accountKey, LOCAL_FONTS), FontThemeSync.encodeLocalFonts(FontThemeSync.localFontsAfter(emptyMap(), deviceTheme)).ifEmpty { null })
        if (preferences.fontThemeChosen && storage.read(key(accountKey, CHOSEN)) == null) storage.write(key(accountKey, CHOSEN), "true")
    }

    private fun refresh() {
        val accountKey = activeAccount
        mutableCurrent.value = if (accountKey == null) {
            preferences.fontTheme.value
        } else {
            FontThemeSync.fromSynced(storage.read(key(accountKey, THEME)), localFontsOf(accountKey)) ?: preferences.fontTheme.value
        }
        mutableChoiceNeeded.value = needsThemeChoice()
    }

    private fun localFontsOf(accountKey: String): Map<FontRole, String> = FontThemeSync.decodeLocalFonts(storage.read(key(accountKey, LOCAL_FONTS)))

    private fun valueOf(accountKey: String, preference: String): String? = when (preference) {
        AccountPreferences.FONT_THEME -> storage.read(key(accountKey, THEME))
        AccountPreferences.FONT_CHOSEN -> storage.read(key(accountKey, CHOSEN))
        else -> null
    }

    private fun pendingOf(accountKey: String): Set<String> =
        storage.read(key(accountKey, PENDING)).orEmpty().split(',').filter { it in AccountPreferences.ALLOWED_KEYS }.toSet()

    private fun addPending(accountKey: String, preference: String) = writePending(accountKey, pendingOf(accountKey) + preference)

    private fun writePending(accountKey: String, pending: Set<String>) =
        storage.write(key(accountKey, PENDING), pending.sorted().joinToString(",").ifEmpty { null })

    private fun key(accountKey: String, name: String): String = "account/$accountKey/$name"

    internal companion object {
        /** The synced form of the account's theme ([FontThemeSync]). */
        const val THEME = "font.theme"

        /** This device's system fonts per role for that account ([FontThemeSync.encodeLocalFonts]); never uploaded. */
        const val LOCAL_FONTS = "font.localFonts"
        const val CHOSEN = "font.chosen"

        /** The preference keys changed here and not yet confirmed by the server, comma-separated. */
        const val PENDING = "preferences.pending"

        /** `true` once this device synced the account at least once (the first-sync migration ran). */
        const val SYNCED = "preferences.synced"
    }
}
