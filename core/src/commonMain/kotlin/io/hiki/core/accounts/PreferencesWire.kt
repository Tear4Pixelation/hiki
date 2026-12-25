package io.hiki.core.accounts

import kotlinx.serialization.Serializable

/*
 * The signed-in user's own preferences that follow the account (ui-settings.md §8.2, gap G-SET1): the font theme now,
 * Editing's writing habits later. Kept per user in `accounts.db` (`user_preferences`), readable and writable only by
 * that user through their own session; never workspace data, never audited, never shown to anyone else.
 *
 * | Route | Answers |
 * |---|---|
 * | `GET /api/v1/me/preferences` | [PreferencesResponse] |
 * | `PATCH /api/v1/me/preferences` [PreferencesPatch] | [PreferencesResponse]; 400 [PreferenceRefusals] |
 *
 * Conflicts: the last write the server receives wins, per key (no `ifVersion`: an offline device's queued change is
 * newer intent than what it last saw).
 */

/** The user's stored preferences and the set's [version] (raised by every change; the app compares it, nothing more). */
@Serializable
data class PreferencesResponse(val values: Map<String, String> = emptyMap(), val version: Long = 0)

/** A change: [set] writes keys, [remove] deletes them (a key in both: removed). Applied in one transaction, or not at all. */
@Serializable
data class PreferencesPatch(val set: Map<String, String> = emptyMap(), val remove: List<String> = emptyList())

/** The keys and limits both sides check. */
object AccountPreferences {
    /** `/api/v1/me/preferences`. */
    const val PATH: String = "/api/v1/me/preferences"

    /**
     * The font theme (ui-settings.md §2.1.1 "Follows the account"): a preset id, or `custom;…` in its synced form (a
     * system font of this device as `system:` without a name; see `FontThemeSync` in the app).
     */
    const val FONT_THEME: String = "font.theme"

    /** `true` once the account chose a font theme (the setup step); a second device skips the step. */
    const val FONT_CHOSEN: String = "font.chosen"

    /**
     * docs/scheduler.md §2.10: the user's IANA time zone ("Europe/Berlin"), set by the apps from the device zone; all-day
     * reminders, presets and digests use it.
     */
    const val TIME_ZONE: String = "time.zone"

    /**
     * docs/scheduler.md §2.2 (Q4, 2026-12-04): the user's opaque reminder tag, `&remind=<tag>` in their reminder chips.
     * Assigned by the server on first use, stored as a `user_preferences` row that is **not** on the allowlist (never
     * served by `GET …/preferences`, a PATCH of it is refused as unknown) and handed to the apps by
     * `GET /api/v1/me/reminders`. A chip is a reminder only for the person whose tag it carries; for everyone else it is
     * a plain date.
     */
    const val REMINDER_TAG: String = "reminders.tag"

    /**
     * The allowlist. §8.2 proposed the prefixes `editor.*`, `code.*` and `format.*`; only the keys Editing has today are
     * listed (what the spell checker learned is in [SpellingAccountData]), so nothing else can be stored. A new key needs a server update.
     */
    val ALLOWED_KEYS: Set<String> = setOf(
        FONT_THEME, FONT_CHOSEN,
        "editor.pageWidth", "editor.smartQuotes", "editor.inlineMenus", "editor.autoPair",
        "code.tabWidth", "code.ligatures", "format.date", "format.time", TIME_ZONE,
    )

    /** A value's UTF-8 size limit. */
    const val MAX_VALUE_BYTES: Int = 256

    /** At most this many keys per user, and per change. */
    const val MAX_KEYS: Int = 64

    /** Why [value] can't be stored under [key], or null when it can. */
    fun refusalOf(key: String, value: String?): String? = when {
        key !in ALLOWED_KEYS -> PreferenceRefusals.UNKNOWN_KEY
        value == null -> null
        value.encodeToByteArray().size > MAX_VALUE_BYTES -> PreferenceRefusals.VALUE_TOO_LARGE
        value.any { it.code < 0x20 || it.code == 0x7F } -> PreferenceRefusals.INVALID_VALUE
        else -> null
    }
}

/** Refusal reasons of `PATCH /api/v1/me/preferences` (400). */
object PreferenceRefusals {
    const val UNKNOWN_KEY: String = "unknownPreference"
    const val VALUE_TOO_LARGE: String = "preferenceTooLarge"
    const val INVALID_VALUE: String = "invalidPreference"
    const val TOO_MANY: String = "tooManyPreferences"
}
