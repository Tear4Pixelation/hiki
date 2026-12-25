package io.hiki.core.accounts

import kotlinx.serialization.Serializable

/*
 * What a user taught the spelling and grammar checker, the same on all their devices (ui-settings.md §8.2a). Kept per
 * user in `accounts.db` beside the preferences, readable and writable only by that user through their own session. The
 * words are private: never logged, never audited.
 *
 * | Route | Answers |
 * |---|---|
 * | `GET /api/v1/me/spelling` | [SpellingResponse] |
 * | `PATCH /api/v1/me/spelling` [SpellingPatch] | [SpellingResponse]; 400 [SpellingAccountData.TOO_MANY_CHANGES] |
 *
 * Every word, rule and language is an entry of its own, and a removed one stays as an entry that says so. Per entry the
 * latest [SpellingEntry.changedAt] wins, so devices can send their changes in any order and more than once.
 */

/**
 * One entry, identified by [kind] ([SpellingAccountData]'s constants) and [name]. [changedAt] is when the user changed
 * it, by their device's clock in milliseconds, but always later than the change it replaces.
 */
@Serializable
data class SpellingEntry(
    val kind: String,
    val name: String,
    val value: String = "",
    val removed: Boolean = false,
    val changedAt: Long,
) {
    /** The entry's identity in one string; a [kind] has no slash. */
    val key: String get() = "$kind/$name"
}

/** All of the user's entries, removed ones included. */
@Serializable
data class SpellingResponse(val entries: List<SpellingEntry>)

/** At most [SpellingAccountData.MAX_CHANGES]. What the server can't keep is missing from its answer; the rest is stored. */
@Serializable
data class SpellingPatch(val changes: List<SpellingEntry> = emptyList())

/** The kinds and limits both sides check. */
object SpellingAccountData {
    /** `/api/v1/me/spelling`. */
    const val PATH: String = "/api/v1/me/spelling"

    /** A word the user added. */
    const val WORD: String = "word"

    /** A rule the user turned off; the value is the message it was turned off at. */
    const val RULE: String = "rule"

    /** One of the user's languages; the value is its place in the list. Removed: never added again by itself. */
    const val LANGUAGE: String = "language"

    /** The variant a language is checked as ("en" to "en-GB"). */
    const val VARIANT: String = "variant"

    /** "Detect new languages", as `true` or `false`; the name is [DETECT]. */
    const val SWITCH: String = "switch"

    const val DETECT: String = "detect"

    /**
     * The [SpellingEntry.changedAt] of what nobody decided just now: entries from before the first sync, languages
     * taken from the device or found on a page. It loses against every decision of the user, on whatever device.
     */
    const val UNDATED: Long = 1

    /** Entries of each kind which are not removed. */
    val MAX_ENTRIES: Map<String, Int> = mapOf(WORD to 2_000, RULE to 200, LANGUAGE to 100, VARIANT to 100, SWITCH to 1)

    /** Removed entries of each kind; the oldest ones are forgotten first. */
    const val MAX_REMOVED: Int = 1_000

    /** Entries in one [SpellingPatch]. */
    const val MAX_CHANGES: Int = 200

    const val MAX_WORD_LENGTH: Int = 100
    const val MAX_RULE_LENGTH: Int = 200
    const val MAX_MESSAGE_LENGTH: Int = 500
    private const val MAX_CODE_LENGTH: Int = 20

    /** `PATCH` with more than [MAX_CHANGES] (400). */
    const val TOO_MANY_CHANGES: String = "tooManySpellingChanges"

    /** Whether the server keeps [entry], apart from the limits on the number of entries. */
    fun isValid(entry: SpellingEntry): Boolean {
        if (entry.changedAt < UNDATED || !isText(entry.name) || !isText(entry.value)) return false
        return when (entry.kind) {
            WORD -> entry.name.length in 1..MAX_WORD_LENGTH && entry.value.isEmpty()
            RULE -> entry.name.length in 1..MAX_RULE_LENGTH && entry.value.length <= MAX_MESSAGE_LENGTH
            LANGUAGE -> isCode(entry.name) && (entry.value.isEmpty() || entry.value.toIntOrNull() != null)
            VARIANT -> isCode(entry.name) && isCode(entry.value)
            SWITCH -> entry.name == DETECT && entry.value.toBooleanStrictOrNull() != null
            else -> false
        }
    }

    /** No control characters, and nothing that UTF-8 can't carry (half a surrogate pair). */
    private fun isText(text: String): Boolean =
        text.none { it.code < 0x20 || it.code == 0x7F } && text.encodeToByteArray().decodeToString() == text

    private fun isCode(text: String): Boolean =
        text.length in 1..MAX_CODE_LENGTH && text.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }
}
