@file:OptIn(ExperimentalForeignApi::class)

package io.hiki.app.accounts

import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.iosDataDirectory
import io.hiki.storage.openIosStore
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.Foundation.NSNumber

/** The databases in the app's data directory (`client.db`, `client-<serverKey>-<workspaceId>.db`). */
internal class IosDatabaseFiles : ClientDatabaseFiles {
    private val files = NSFileManager.defaultManager
    private val directory: String by lazy { iosDataDirectory() }

    private fun pathOf(name: String): String = "$directory/$name"

    override suspend fun exists(name: String): Boolean = withContext(Dispatchers.IO) { files.fileExistsAtPath(pathOf(name)) }

    override suspend fun delete(name: String): Boolean = withContext(Dispatchers.IO) {
        val paths = (listOf("") + JOURNAL_SUFFIXES).map { suffix -> pathOf(name + suffix) }
        for (path in paths) if (files.fileExistsAtPath(path)) files.removeItemAtPath(path, error = null)
        paths.none { path -> files.fileExistsAtPath(path) }
    }

    override suspend fun rename(from: String, to: String): Boolean = withContext(Dispatchers.IO) {
        if (files.fileExistsAtPath(pathOf(to))) return@withContext false
        for (suffix in JOURNAL_SUFFIXES) {
            if (files.fileExistsAtPath(pathOf(from + suffix)) && !move(from + suffix, to + suffix)) return@withContext false
        }
        move(from, to)
    }

    private fun move(from: String, to: String): Boolean = files.moveItemAtPath(pathOf(from), toPath = pathOf(to), error = null)

    override suspend fun hasPendingJournal(name: String): Boolean = withContext(Dispatchers.IO) {
        val attributes = files.attributesOfItemAtPath(pathOf("$name-wal"), error = null) ?: return@withContext false
        ((attributes[NSFileSize] as? NSNumber)?.longLongValue ?: 0L) > 0L
    }

    override suspend fun storedWorkspaceId(name: String): String? = readFrom(name) { store -> store.syncStorage.syncState().workspaceId }

    override suspend fun storedOwnerUserId(name: String): String? = readFrom(name) { store -> store.syncStorage.ownerUserId() }

    private suspend fun readFrom(name: String, read: suspend (SqliteHikiStore) -> String?): String? {
        val store = openIosStore(name) as? SqliteHikiStore ?: return null
        return try {
            read(store)
        } finally {
            store.close()
        }
    }

    private companion object {
        val JOURNAL_SUFFIXES = listOf("-wal", "-shm", "-journal")
    }
}
