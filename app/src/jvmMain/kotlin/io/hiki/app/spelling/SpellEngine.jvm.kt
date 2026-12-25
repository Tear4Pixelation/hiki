package io.hiki.app.spelling

import java.io.File
import kotlinx.coroutines.Dispatchers

/** Null if the app was built without the data (tools/spelling/README.md) or this isn't x86_64 Linux. */
internal actual fun createSpellEngine(): SpellEngine? =
    System.getProperty("compose.application.resources.dir")?.let { resources -> desktopSpellEngine(File(resources, "spelling"), desktopSpellingCache()) }

/** The engine with the files in [directory] (`libhiki_spelling.so`, `manifest.json`, `languages/`). */
internal fun desktopSpellEngine(directory: File, cache: File): SpellEngine? {
    val library = File(directory, "libhiki_spelling.so")
    val manifest = File(directory, "manifest.json")
    if (!library.exists() || !manifest.exists()) return null
    if (System.getProperty("os.name") != "Linux" || System.getProperty("os.arch") != "amd64") return null
    try {
        System.load(library.absolutePath)
    } catch (error: UnsatisfiedLinkError) {
        System.err.println("Spelling is not available: ${error.message}")
        return null
    }
    return LocalSpellEngine(SpellingManifest.parse(manifest.readText()), JniSpellingLibrary, DesktopSpellingFiles(directory, cache), Dispatchers.IO)
}

/** `$XDG_CACHE_HOME/hiki/spelling` (fallback `~/.cache/hiki/spelling`). */
private fun desktopSpellingCache(): File {
    val cacheHome = System.getenv("XDG_CACHE_HOME")?.takeIf { it.isNotBlank() }?.let(::File) ?: File(System.getProperty("user.home"), ".cache")
    return File(cacheHome, "hiki/spelling")
}

private class DesktopSpellingFiles(private val directory: File, private val cache: File) : SpellingFiles {
    override fun withShippedFile(name: String, use: (path: String) -> Boolean): Boolean =
        File(directory, name).let { file -> file.exists() && use(file.path) }

    override fun prepareCache(version: String): String = prepareSpellingCache(cache, version)
}
