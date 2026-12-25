package io.hiki.app.spelling

internal const val ZERO_WIDTH_JOINER = '\u200D'

internal fun Char.isCombiningMark(): Boolean =
    category == CharCategory.NON_SPACING_MARK || category == CharCategory.COMBINING_SPACING_MARK || category == CharCategory.ENCLOSING_MARK

/** Characters nobody sees but which would split a word: soft hyphen, zero-width space, word joiner, byte order mark. */
internal fun Char.isInvisible(): Boolean = this == '\u00AD' || this == '\u200B' || this == '\u2060' || this == '\uFEFF'

/** A character inside a word. The parts of "HTML-Seite" are words of their own. */
internal fun Char.isWordCharacter(): Boolean = isLetterOrDigit() || isCombiningMark() || this == '\'' || this == '’'

/** Base letters and their composed forms by combining mark, for the letters European languages use. */
private val COMPOSED_LETTERS: Map<Char, Pair<String, String>> = mapOf(
    '\u0300' to ("aeiouAEIOU" to "àèìòùÀÈÌÒÙ"),
    '\u0301' to ("aeiouycnszlrAEIOUYCNSZLR" to "áéíóúýćńśźĺŕÁÉÍÓÚÝĆŃŚŹĹŔ"),
    '\u0302' to ("aeiouAEIOU" to "âêîôûÂÊÎÔÛ"),
    '\u0303' to ("anoANO" to "ãñõÃÑÕ"),
    '\u0306' to ("agAGиИ" to "ăğĂĞйЙ"),
    '\u0307' to ("zZ" to "żŻ"),
    '\u0308' to ("aeiouyAEIOUYеЕіІ" to "äëïöüÿÄËÏÖÜŸёЁїЇ"),
    '\u030A' to ("auAU" to "åůÅŮ"),
    '\u030B' to ("ouOU" to "őűŐŰ"),
    '\u030C' to ("cdenrstzCDENRSTZ" to "čďěňřšťžČĎĚŇŘŠŤŽ"),
    '\u0327' to ("csCS" to "çşÇŞ"),
    '\u0328' to ("aeAE" to "ąęĄĘ"),
)

/** [base] with the combining [mark] as one letter (text from macOS and iOS is often decomposed), or null. */
internal fun composedLetter(base: Char, mark: Char): Char? {
    val (bases, composed) = COMPOSED_LETTERS[mark] ?: return null
    return composed.getOrNull(bases.indexOf(base).takeIf { it >= 0 } ?: return null)
}

internal fun composedText(text: String): String {
    if (text.none { it in COMPOSED_LETTERS }) return text
    val result = StringBuilder(text.length)
    for (character in text) {
        val composed = result.lastOrNull()?.let { composedLetter(it, character) }
        if (composed != null) result[result.length - 1] = composed else result.append(character)
    }
    return result.toString()
}
