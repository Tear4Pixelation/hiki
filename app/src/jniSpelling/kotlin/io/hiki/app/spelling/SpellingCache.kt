package io.hiki.app.spelling

import java.io.File

/** Creates [version]'s directory in [directory], which is only for this, and deletes everything else in it. */
internal fun prepareSpellingCache(directory: File, version: String): String {
    directory.listFiles().orEmpty().filter { it.name != version }.forEach { outdated -> outdated.deleteRecursively() }
    return File(directory, version).apply { mkdirs() }.path
}
