@file:OptIn(ExperimentalForeignApi::class)

package io.hiki.app.spelling

import io.hiki.app.spelling.nlprule.NlpruleBuffer
import io.hiki.app.spelling.nlprule.nlprule_buffer_free
import io.hiki.app.spelling.nlprule.nlprule_check
import io.hiki.app.spelling.nlprule.nlprule_detect
import io.hiki.app.spelling.nlprule.nlprule_load_stored
import io.hiki.app.spelling.nlprule.nlprule_store
import io.hiki.app.spelling.nlprule.nlprule_unload
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CValuesRef
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.convert
import kotlinx.cinterop.pointed
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.refTo
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.toLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import platform.Foundation.NSBundle
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDomainMask
import platform.Foundation.stringWithContentsOfFile

/** Null if the app has no data: Xcode's build phase copies it into the bundle (docs/ios.md). */
internal actual fun createSpellEngine(): SpellEngine? {
    val directory = NSBundle.mainBundle.resourcePath?.let { "$it/spelling" } ?: return null
    val manifest = NSString.stringWithContentsOfFile("$directory/manifest.json", NSUTF8StringEncoding, null) ?: return null
    return LocalSpellEngine(SpellingManifest.parse(manifest), IosSpellingLibrary, IosSpellingFiles(directory), Dispatchers.IO)
}

private object IosSpellingLibrary : SpellingLibrary {
    override fun store(source: String, part: Int, destination: String): Boolean {
        val sourceBytes = Utf8(source)
        val destinationBytes = Utf8(destination)
        return nlprule_store(sourceBytes.pointer, sourceBytes.length.convert(), part.convert(), destinationBytes.pointer, destinationBytes.length.convert())
    }

    override fun load(tokenizer: String, rules: String, code: String): Long {
        val tokenizerBytes = Utf8(tokenizer)
        val rulesBytes = Utf8(rules)
        val codeBytes = Utf8(code)
        return nlprule_load_stored(
            tokenizerBytes.pointer, tokenizerBytes.length.convert(),
            rulesBytes.pointer, rulesBytes.length.convert(),
            codeBytes.pointer, codeBytes.length.convert(),
        ).toLong()
    }

    override fun unload(checker: Long) = nlprule_unload(checker.toCPointer())

    override fun check(checker: Long, text: String): String? {
        val textBytes = Utf8(text)
        return take(nlprule_check(checker.toCPointer(), textBytes.pointer, textBytes.length.convert()))
    }

    override fun detect(text: String, candidates: String): String? {
        val textBytes = Utf8(text)
        val candidatesBytes = Utf8(candidates)
        return take(nlprule_detect(textBytes.pointer, textBytes.length.convert(), candidatesBytes.pointer, candidatesBytes.length.convert()))
    }

    /** The text in a buffer of the library, which is freed. */
    private fun take(buffer: CPointer<NlpruleBuffer>?): String? {
        if (buffer == null) return null
        try {
            val content = buffer.pointed
            return content.data?.readBytes(content.length.toInt())?.decodeToString().orEmpty()
        } finally {
            nlprule_buffer_free(buffer)
        }
    }
}

/** None of the texts passed to the library is empty: LocalSpellEngine leaves out blank ones. */
private class Utf8(text: String) {
    private val bytes = text.encodeToByteArray().asUByteArray()
    val length: Int = bytes.size
    val pointer: CValuesRef<UByteVar> get() = bytes.refTo(0)
}

private class IosSpellingFiles(private val directory: String) : SpellingFiles {
    private val files = NSFileManager.defaultManager

    override fun withShippedFile(name: String, use: (path: String) -> Boolean): Boolean =
        "$directory/$name".let { path -> files.fileExistsAtPath(path) && use(path) }

    override fun prepareCache(version: String): String {
        val caches = NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, true).first() as String
        val parent = "$caches/spelling"
        files.contentsOfDirectoryAtPath(parent, null).orEmpty().filter { it != version }
            .forEach { outdated -> files.removeItemAtPath("$parent/$outdated", null) }
        return "$parent/$version".also { files.createDirectoryAtPath(it, withIntermediateDirectories = true, attributes = null, error = null) }
    }
}
