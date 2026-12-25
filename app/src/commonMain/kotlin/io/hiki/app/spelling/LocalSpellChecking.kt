package io.hiki.app.spelling

import androidx.compose.runtime.staticCompositionLocalOf

/** The app's [SpellChecking], or null where nothing can be checked (no engine, previews, tests). */
val LocalSpellChecking = staticCompositionLocalOf<SpellChecking?> { null }
