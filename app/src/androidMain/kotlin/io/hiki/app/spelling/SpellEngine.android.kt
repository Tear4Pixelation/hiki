package io.hiki.app.spelling

import android.content.Context
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers

/** Set when the app starts (AndroidHiki.session), as [createSpellEngine] has no parameters. */
internal object AndroidSpelling {
    @Volatile
    var applicationContext: Context? = null
}

/** Null if the app was built without the data (tools/spelling/README.md). */
internal actual fun createSpellEngine(): SpellEngine? {
    val context = AndroidSpelling.applicationContext ?: return null
    val manifest = try {
        context.assets.open("spelling/manifest.json").use { stream -> stream.readBytes().decodeToString() }
    } catch (_: IOException) {
        return null
    }
    try {
        System.loadLibrary("hiki_spelling")
    } catch (_: UnsatisfiedLinkError) {
        return null
    }
    return LocalSpellEngine(SpellingManifest.parse(manifest), JniSpellingLibrary, AndroidSpellingFiles(context), Dispatchers.IO)
}

private class AndroidSpellingFiles(private val context: Context) : SpellingFiles {
    /** Assets have no path, so the file is copied. */
    override fun withShippedFile(name: String, use: (path: String) -> Boolean): Boolean {
        val copy = File.createTempFile("spelling", "." + name.substringAfterLast('.'), context.cacheDir)
        return try {
            context.assets.open("spelling/$name").use { asset -> copy.outputStream().use { output -> asset.copyTo(output) } }
            use(copy.path)
        } catch (_: IOException) {
            false
        } finally {
            copy.delete()
        }
    }

    override fun prepareCache(version: String): String = prepareSpellingCache(File(context.cacheDir, "spelling"), version)
}
