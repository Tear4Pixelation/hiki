package io.hiki.server.accounts

/**
 * Usernames (accounts.md A1): 3–32 characters of `[a-z0-9._-]`, compared and stored lowercased. What people type to
 * sign in and to share with you, shown to other users.
 *
 * **Decided in M8.4a** (accounts.md "Built in M8.4a"): ASCII letters are lowercased; anything outside the alphabet is
 * refused rather than NFKC-folded. Kotlin/Native has no Unicode normalization without ICU, and refusing is the safe
 * end of folding: no confusables, and full-width input gets a clear message instead of a silent change.
 */
object Usernames {
    const val MIN_LENGTH = 3
    const val MAX_LENGTH = 32

    /** [input] trimmed and with A–Z lowercased (what is stored and compared), or null if it is not a valid username. */
    fun normalize(input: String): String? {
        val lowered = input.trim().map { if (it in 'A'..'Z') it + ('a' - 'A') else it }.joinToString("")
        if (lowered.length !in MIN_LENGTH..MAX_LENGTH) return null
        if (!lowered.all { it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '_' || it == '-' }) return null
        return lowered
    }
}

/** Display names (A1): trimmed, 1–64 characters, no control characters. */
object DisplayNames {
    const val MAX_LENGTH = 64

    fun normalize(input: String): String? {
        val trimmed = input.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_LENGTH) return null
        if (trimmed.any { it.isISOControl() }) return null
        return trimmed
    }
}

/** Device names of app sessions (A3, A36): trimmed, at most 64 characters, control characters dropped. */
object DeviceNames {
    const val MAX_LENGTH = 64

    fun normalize(input: String?, fallback: String): String {
        val cleaned = input.orEmpty().filter { !it.isISOControl() }.trim().take(MAX_LENGTH)
        return cleaned.ifEmpty { fallback }
    }

    /**
     * "Hiki on jan-thinkpad" for an app device: apps already send that form (it is also the devices list's label), so
     * a name that starts with "Hiki" is kept as is instead of becoming "Hiki on Hiki on jan-thinkpad".
     */
    fun appLabel(deviceName: String): String = if (deviceName.startsWith("Hiki")) deviceName else "Hiki on $deviceName"

    /** "Firefox on Linux": the browser family and system from a User-Agent, coarse on purpose (A3). */
    fun fromUserAgent(userAgent: String?): String {
        val agent = userAgent.orEmpty()
        val browser = when {
            "Firefox/" in agent -> "Firefox"
            "Edg/" in agent -> "Edge"
            "OPR/" in agent -> "Opera"
            "Chrome/" in agent || "Chromium/" in agent -> "Chrome"
            "Safari/" in agent -> "Safari"
            else -> "Browser"
        }
        val system = when {
            "Android" in agent -> "Android"
            "iPhone" in agent || "iPad" in agent -> "iOS"
            "Windows" in agent -> "Windows"
            "Mac OS X" in agent || "Macintosh" in agent -> "macOS"
            "CrOS" in agent -> "ChromeOS"
            "Linux" in agent -> "Linux"
            else -> null
        }
        return if (system == null) browser else "$browser on $system"
    }
}

/**
 * Password rules (A1, NIST SP 800-63B): a minimum length up to 256 characters, no composition rules, not a common
 * password, not the username.
 *
 * **The minimum (user decision of 2026-12-01):** people's accounts (members and guest accounts) need
 * [DEFAULT_MIN_LENGTH] characters unless an admin picks another of [MIN_LENGTH_CHOICES] (`/admin/security`, the setting
 * [AccountSettings.PASSWORD_MIN_LENGTH]); **the admin account** always needs at least [ADMIN_ACCOUNT_MIN_LENGTH], or the
 * people's minimum if that is higher ([minLengthFor]). The rule applies whenever a password is set; existing passwords
 * keep signing in.
 *
 * **Decided in M8.4a:** passwords are hashed as the UTF-8 bytes of what was typed, without NFKC (no Unicode
 * normalization on Kotlin/Native without ICU, and the JVM and native servers must produce the same hashes for the same
 * data directory). Browsers submit what the keyboard produced; a password with characters that have several Unicode
 * forms could fail if typed on a system that composes them differently (rare; recorded in accounts.md).
 */
object PasswordPolicy {
    /** People's accounts without the setting. */
    const val DEFAULT_MIN_LENGTH = 8

    /** The admin account's floor: not configurable lower (it is the most powerful account). */
    const val ADMIN_ACCOUNT_MIN_LENGTH = 12
    const val MAX_LENGTH = 256

    /** What `/admin/security` offers for people's accounts. */
    val MIN_LENGTH_CHOICES: List<Int> = listOf(8, 10, 12, 14, 16)

    /** The stored setting as a minimum: [DEFAULT_MIN_LENGTH] when unset or not one of [MIN_LENGTH_CHOICES]. */
    fun minLengthOf(setting: String?): Int = setting?.toIntOrNull()?.takeIf { it in MIN_LENGTH_CHOICES } ?: DEFAULT_MIN_LENGTH

    /** The minimum for an account: [peopleMinLength] for a person's, at least [ADMIN_ACCOUNT_MIN_LENGTH] for the admin account. */
    fun minLengthFor(adminAccount: Boolean, peopleMinLength: Int): Int =
        if (adminAccount) maxOf(ADMIN_ACCOUNT_MIN_LENGTH, peopleMinLength) else peopleMinLength

    /** The first rule [password] breaks for [normalizedUsername] with at least [minLength] characters, or null if it is acceptable. */
    fun check(password: String, normalizedUsername: String?, minLength: Int): AuthRefusal? = when {
        password.length < minLength -> AuthRefusal.PasswordTooShort
        password.length > MAX_LENGTH -> AuthRefusal.PasswordTooLong
        normalizedUsername != null && password.trim().lowercase() == normalizedUsername -> AuthRefusal.PasswordIsUsername
        password.lowercase() in COMMON_PASSWORDS -> AuthRefusal.PasswordTooCommon
        else -> null
    }

    /**
     * The published list (G37, decided by the user 2026-11-16): the 8-or-more-character entries of the NCSC's 100,000
     * most used passwords, as SecLists publishes them (MIT; source, commit and hashes in
     * `src/commonMain/data/common-passwords.SOURCE.txt`). 1,197 entries, lowercased into a hash set on first use.
     */
    private val COMMON_PASSWORDS: Set<String> by lazy {
        val text = kotlin.io.encoding.Base64.decode(requireNotNull(GeneratedAuthAssets.base64("common-passwords.txt")).joinToString("")).decodeToString()
        text.lineSequence().filter { it.isNotEmpty() }.map { it.lowercase() }.toHashSet()
    }

    /** How many passwords the list holds (tests). */
    internal val commonPasswordCount: Int get() = COMMON_PASSWORDS.size
}
