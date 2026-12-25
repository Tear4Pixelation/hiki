package io.hiki.core.files

/** What the file picker finds for a typed text (docs/files.md §7). */
data class FileMatches<Entry>(val good: List<Entry>, val weak: List<Entry>) {
    /** "Upload as …" comes first unless a file matches well; Enter takes the first row. */
    val uploadFirst: Boolean get() = good.isEmpty()
}

object FileSearch {
    /**
     * Splits [entries] (their order kept) by [query]. **Good**: every typed word starts a word of the name. **Weak**:
     * every typed word is somewhere in the name or in [alsoIn] (type, uploader, page titles). A blank query matches
     * all well.
     */
    fun <Entry> match(query: String, entries: List<Entry>, nameOf: (Entry) -> String, alsoIn: (Entry) -> List<String> = { emptyList() }): FileMatches<Entry> {
        val words = query.trim().lowercase().split(SPACES).filter { it.isNotEmpty() }
        if (words.isEmpty()) return FileMatches(entries, emptyList())
        val good = ArrayList<Entry>()
        val weak = ArrayList<Entry>()
        for (entry in entries) {
            val name = nameOf(entry).lowercase()
            when {
                words.all { word -> startsAWord(name, word) } -> good.add(entry)
                else -> {
                    val haystack = (listOf(name) + alsoIn(entry).map { it.lowercase() }).joinToString("\n")
                    if (words.all { it in haystack }) weak.add(entry)
                }
            }
        }
        return FileMatches(good, weak)
    }

    private fun startsAWord(name: String, word: String): Boolean {
        var found = name.indexOf(word)
        while (found >= 0) {
            if (found == 0 || (word[0].isLetterOrDigit() && !name[found - 1].isLetterOrDigit())) return true
            found = name.indexOf(word, found + 1)
        }
        return false
    }

    private val SPACES = Regex("\\s+")
}
