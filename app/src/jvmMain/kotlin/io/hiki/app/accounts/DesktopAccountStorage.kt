package io.hiki.app.accounts

import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.openDesktopStore
import io.hiki.storage.accounts.AppSessionPersistence
import io.hiki.storage.accounts.AppSessionRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * The desktop's app-session tokens (A3): one `0600` JSON file per server in `<data>/accounts/` (a `0700` directory).
 *
 * Why a file and not the OS keystore: the JDK has no access to the Secret Service (Linux), the Keychain (macOS) or the
 * Credential Manager (Windows) without a native library or a new dependency, which M8.4b doesn't add. The file is
 * readable by the user's own processes only (POSIX permissions; on Windows the profile's ACLs, plus owner-only flags),
 * written atomically (a `0600` temporary file moved into place), and the token never appears in a log or a URL.
 * Proposal: a keystore backend (libsecret / Keychain / DPAPI) once a dependency for it is accepted.
 */
class FileTokenStore(dataDirectory: File) : SecureTokenStore {
    private val directory = File(dataDirectory, "accounts")
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun read(serverKey: String): AppSessionRecord? = withContext(Dispatchers.IO) {
        val file = fileOf(serverKey)
        if (!file.isFile) return@withContext null
        try {
            json.decodeFromString(AppSessionRecord.serializer(), file.readText())
        } catch (failure: IOException) {
            null
        } catch (failure: SerializationException) {
            null
        } catch (failure: IllegalArgumentException) {
            null
        }
    }

    override fun persistenceFor(serverKey: String): AppSessionPersistence = object : AppSessionPersistence {
        override suspend fun save(record: AppSessionRecord) = withContext(Dispatchers.IO) { write(serverKey, record) }

        override suspend fun clear() = withContext(Dispatchers.IO) {
            Files.deleteIfExists(fileOf(serverKey).toPath())
            Unit
        }
    }

    private fun write(serverKey: String, record: AppSessionRecord) {
        ensurePrivateDirectory()
        val target = fileOf(serverKey).toPath()
        val temporary = createPrivateFile(File(directory, "$serverKey.json.tmp"))
        Files.writeString(temporary.toPath(), json.encodeToString(AppSessionRecord.serializer(), record))
        try {
            Files.move(temporary.toPath(), target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (unsupported: AtomicMoveNotSupportedException) {
            Files.move(temporary.toPath(), target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun fileOf(serverKey: String): File {
        require(ClientDatabaseNames.isSafePart(serverKey)) { "unsafe server key" }
        return File(directory, "$serverKey.json")
    }

    private fun ensurePrivateDirectory() {
        if (directory.isDirectory) return
        try {
            Files.createDirectories(directory.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        } catch (unsupported: UnsupportedOperationException) {
            directory.mkdirs()
            ownerOnly(directory, executable = true)
        }
    }

    /** A new empty file readable and writable by the owner only, created with those permissions (no window). */
    private fun createPrivateFile(file: File): File {
        Files.deleteIfExists(file.toPath())
        try {
            Files.createFile(file.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        } catch (unsupported: UnsupportedOperationException) {
            try {
                Files.createFile(file.toPath())
            } catch (exists: FileAlreadyExistsException) {
                // Raced with another writer; permissions are set below.
            }
            ownerOnly(file, executable = false)
        }
        return file
    }

    private fun ownerOnly(file: File, executable: Boolean) {
        file.setReadable(false, false)
        file.setWritable(false, false)
        file.setExecutable(false, false)
        file.setReadable(true, true)
        file.setWritable(true, true)
        if (executable) file.setExecutable(true, true)
    }
}

/**
 * Workspace icons on the desktop: `<directory>/<serverKey>/<hash>.png`. A hash names one image for good (a new upload
 * has a new hash), so entries never go stale; a removed server's folder goes with "Remove from this device" (later).
 */
class FileIconCache(private val directory: File) : IconCache {
    private fun fileOf(serverKey: String, hash: String): File? {
        if (!ClientDatabaseNames.isSafePart(serverKey) || !ClientDatabaseNames.isSafePart(hash)) return null
        return File(File(directory, serverKey), "$hash.png")
    }

    override suspend fun get(serverKey: String, hash: String): ByteArray? = withContext(Dispatchers.IO) {
        fileOf(serverKey, hash)?.takeIf { it.isFile }?.let { file ->
            try {
                file.readBytes()
            } catch (failure: IOException) {
                null
            }
        }
    }

    override suspend fun put(serverKey: String, hash: String, png: ByteArray) = withContext(Dispatchers.IO) {
        val file = fileOf(serverKey, hash) ?: return@withContext
        try {
            file.parentFile.mkdirs()
            val temporary = File(file.parentFile, "${file.name}.tmp")
            temporary.writeBytes(png)
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (failure: IOException) {
            // A cache: the icon is fetched again next time.
        }
    }
}

/**
 * The desktop's (and the JVM tests') database files in [directory]: `client.db` and `client-<serverKey>-<workspaceId>.db`
 * with their `-wal`, `-shm` and `-journal` files.
 */
class DirectoryDatabaseFiles(private val directory: File) : ClientDatabaseFiles {
    override suspend fun exists(name: String): Boolean = withContext(Dispatchers.IO) { File(directory, name).isFile }

    override suspend fun delete(name: String): Boolean = withContext(Dispatchers.IO) {
        for (suffix in JOURNAL_SUFFIXES) File(directory, name + suffix).delete()
        File(directory, name).delete()
        (listOf("") + JOURNAL_SUFFIXES).none { File(directory, name + it).exists() }
    }

    override suspend fun rename(from: String, to: String): Boolean = withContext(Dispatchers.IO) {
        if (File(directory, to).exists()) return@withContext false
        try {
            // Journal files first, the database last: an interruption leaves the database under its old name.
            for (suffix in JOURNAL_SUFFIXES) {
                val journal = File(directory, from + suffix)
                if (journal.exists()) Files.move(journal.toPath(), File(directory, to + suffix).toPath())
            }
            Files.move(File(directory, from).toPath(), File(directory, to).toPath())
            true
        } catch (failure: IOException) {
            false
        }
    }

    override suspend fun hasPendingJournal(name: String): Boolean = withContext(Dispatchers.IO) {
        File(directory, "$name-wal").let { it.isFile && it.length() > 0 }
    }

    override suspend fun storedWorkspaceId(name: String): String? {
        val store = openDesktopStore(directory, name) as? SqliteHikiStore ?: return null
        return try {
            store.syncStorage.syncState().workspaceId
        } finally {
            store.close()
        }
    }

    override suspend fun storedOwnerUserId(name: String): String? {
        val store = openDesktopStore(directory, name) as? SqliteHikiStore ?: return null
        return try {
            store.syncStorage.ownerUserId()
        } finally {
            store.close()
        }
    }

    override suspend fun unsyncedChanges(name: String): Pair<Int, String>? {
        if (!File(directory, name).exists()) return 0 to ""
        val store = openDesktopStore(directory, name) as? SqliteHikiStore ?: return null
        return try {
            val syncStorage = store.syncStorage
            val pending = syncStorage.outboxAfter(0, Int.MAX_VALUE).mapNotNull { entry ->
                try {
                    io.hiki.core.operations.HikiJson.client.decodeFromString(io.hiki.core.operations.Operation.serializer(), entry.operationJson)
                } catch (failure: SerializationException) {
                    null
                } catch (failure: IllegalArgumentException) {
                    null
                }
            }
            val rejected = syncStorage.rejectedOperations().map { it.operation }
            val count = syncStorage.pendingCount() + rejected.size
            count to if (count > 0) io.hiki.core.sync.recoverableChangesMarkdown(rejected + pending, { null }) else ""
        } finally {
            store.close()
        }
    }

    private companion object {
        val JOURNAL_SUFFIXES = listOf("-wal", "-shm", "-journal")
    }
}
