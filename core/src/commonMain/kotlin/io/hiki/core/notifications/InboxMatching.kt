package io.hiki.core.notifications

/**
 * The Inbox's word search (docs/notifications-api.md §8 "Search semantics"), shared by the device and the server's
 * `/query` so both match the same way: every word must occur (any order) in one of the item's texts, ignoring case
 * and accents. Pure.
 */
object InboxMatching {
    /** The folded words of [query], blanks dropped. `"Ünïcode  Budget"` → `["unicode", "budget"]`. */
    fun words(query: String): List<String> = fold(query).split(' ', '\t', '\n').filter { it.isNotEmpty() }

    /** True when every one of [words] (already folded) occurs in one of [texts]. No words match everything. */
    fun matches(words: List<String>, texts: List<String?>): Boolean {
        if (words.isEmpty()) return true
        val folded = texts.mapNotNull { text -> text?.let(::fold) }
        return words.all { word -> folded.any { it.contains(word) } }
    }

    /** [text] lowercased with Latin diacritics removed (`"Ångström"` → `"angstrom"`, `"Straße"` → `"strasse"`). */
    fun fold(text: String): String {
        val lower = text.lowercase()
        val builder = StringBuilder(lower.length)
        for (character in lower) {
            if (character.code < 0x80) {
                builder.append(character)
                continue
            }
            val index = ACCENTED.indexOf(character)
            when {
                index >= 0 -> builder.append(PLAIN[index])
                character == 'ß' -> builder.append("ss")
                character == 'æ' -> builder.append("ae")
                character == 'œ' -> builder.append("oe")
                // Combining marks (a decomposed "é" is "e" + U+0301) are dropped.
                character.code in 0x0300..0x036F -> Unit
                else -> builder.append(character)
            }
        }
        return builder.toString()
    }

    private const val ACCENTED = "àáâãäåāăąçćĉċčďđèéêëēĕėęěĝğġģĥħìíîïĩīĭįıĵķĺļľŀłñńņňòóôõöøōŏőŕŗřśŝşšţťŧùúûüũūŭůűųŵýÿŷźżžðþ"
    private const val PLAIN = "aaaaaaaaacccccddeeeeeeeeegggghhiiiiiiiiijklllllnnnnooooooooorrrssssttttuuuuuuuuuuwyyyzzzdt"
}
