package io.hiki.server

/**
 * Limits on untrusted JSON (accounts.md A35, docs/deploy.md "Security findings" S1). kotlinx.serialization decodes
 * nested arrays and objects recursively, and on Kotlin/Native a stack overflow is not an exception but a crash of the
 * whole server: a 20 KB push nested 10,000 deep took the linuxX64 server down with SIGSEGV. Every body or socket message
 * from a client is therefore checked by [exceedsJsonDepth] before anything decodes it.
 */
object JsonLimits {
    /**
     * The deepest nesting accepted. Real bodies stay far below: an operation envelope is 4 levels, property values nest at
     * most 8 groups (`PropertyLimits.MAX_VALUE_TYPE_DEPTH`) and paths 32, formulas are strings (their own parser stops
     * at 64 levels, `LanguageLimits.MAX_NESTING`).
     */
    const val MAX_DEPTH: Int = 64

    /**
     * True if [text] nests arrays or objects deeper than [maxDepth]. One linear pass that skips strings (with escapes); it
     * does not validate the JSON (the decoder does that afterwards).
     */
    fun exceedsJsonDepth(text: String, maxDepth: Int = MAX_DEPTH): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (character in text) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    character == '\\' -> escaped = true
                    character == '"' -> inString = false
                }
                continue
            }
            when (character) {
                '"' -> inString = true
                '[', '{' -> if (++depth > maxDepth) return true
                ']', '}' -> if (depth > 0) depth--
            }
        }
        return false
    }
}
