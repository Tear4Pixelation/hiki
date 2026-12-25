package io.hiki.app.spelling

/** Used instead of src/iosSpelling if the engine's library is missing (tools/spelling/README.md): without it, the app can't be linked. */
internal actual fun createSpellEngine(): SpellEngine? = null
