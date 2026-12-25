package io.hiki.app.spelling

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import kotlin.math.roundToLong

/** "English", "English and German", "English, French and German". */
fun spellLanguageNames(languages: List<SpellLanguage>): String {
    val names = languages.map { it.englishName }
    return if (names.size < 2) names.joinToString() else names.dropLast(1).joinToString(", ") + " and " + names.last()
}

/** "3.8 MB", "4 MB": the size of a download, at least 0.1 MB. */
fun spellDownloadSize(bytes: Long): String {
    val tenths = (bytes / 100_000.0).roundToLong().coerceAtLeast(1)
    return if (tenths % 10 == 0L) "${tenths / 10} MB" else "${tenths / 10}.${tenths % 10} MB"
}

/** [LocalSpellChecking], but null as long as there are no languages (the web learns them only after the start). */
@Composable
fun currentSpellChecking(): SpellChecking? {
    val checking = LocalSpellChecking.current ?: return null
    val states by checking.engine.states.collectAsState()
    return checking.takeIf { states.isNotEmpty() }
}
