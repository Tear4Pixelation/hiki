@file:OptIn(ExperimentalWasmJsInterop::class)

package io.hiki.storage

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.w3c.dom.Worker

@Serializable
private class FileNamesReply(val names: List<String> = emptyList())

@Serializable
private class DeleteReply(val removed: Boolean = false)

private val replyJson = Json { ignoreUnknownKeys = true }

/**
 * The web's OPFS databases of one tab slot's SAH pool ([poolName], [TabSlots.poolName]; M8.4b: one database per server
 * and workspace), through a SQLite worker of that pool (the tab's parked one when there is one, [withPoolWorker]).
 * Call only while no tab has a database of that pool open (the SAH pool is exclusive): for the own slot at start or
 * after closing the session; for another slot only while holding its lock ([StaleSlotCleanup]).
 */
class WebDatabaseFiles(private val poolName: String) {
    /** The databases in the pool (`hiki-client.db`, `client-web-<workspaceId>.db`, journals). */
    suspend fun fileNames(): List<String> = withWorker { worker ->
        replyJson.decodeFromString(FileNamesReply.serializer(), sendWorkerCommand(worker, "hikiFileNames")).names
    }

    /** Deletes [fileName] and its journals; true if anything was removed. */
    suspend fun delete(fileName: String): Boolean = withWorker { worker ->
        replyJson.decodeFromString(DeleteReply.serializer(), sendWorkerCommand(worker, "hikiDeleteFile", fileName)).removed
    }

    /** Reads the workspace id [fileName] synced with (null: never synced), opening and closing it. */
    suspend fun storedWorkspaceId(fileName: String): String? {
        val store = openWebStore(fileName, poolName = poolName) as? SqliteHikiStore ?: return null
        return try {
            store.syncStorage.syncState().workspaceId
        } finally {
            store.close()
        }
    }

    /** The user [fileName] belongs to ([SyncStorage.ownerUserId]), opening and closing it. */
    suspend fun storedOwnerUserId(fileName: String): String? {
        val store = openWebStore(fileName, poolName = poolName) as? SqliteHikiStore ?: return null
        return try {
            store.syncStorage.ownerUserId()
        } finally {
            store.close()
        }
    }

    /**
     * Everything not on the server in this pool: the outbox plus the refused operations ("Export my changes") of every
     * database, opening and closing each. Throws if a database can't be read (the caller then keeps the pool).
     */
    suspend fun unsyncedCount(): Int = fileNames().filter { it.endsWith(".db") }.sumOf { unsyncedCount(it) }

    /** What isn't on the server in the database [fileName] (outbox plus refused operations), opening and closing it. */
    suspend fun unsyncedCount(fileName: String): Int {
        val store = openWebStore(fileName, poolName = poolName) as? SqliteHikiStore
            ?: error("$fileName did not open as a SQLite database")
        return try {
            store.syncStorage.pendingCount() + store.syncStorage.rejectedOperations().size
        } finally {
            store.close()
        }
    }

    /** Deletes the whole pool: its OPFS directory with every database (a stale tab slot, [StaleSlotCleanup]). */
    suspend fun removePool(): Boolean = withWorker { worker ->
        replyJson.decodeFromString(DeleteReply.serializer(), sendWorkerCommand(worker, "hikiRemovePool")).removed
    }

    /** A worker on this pool for one of Hiki's own commands: the tab's parked one when it is this pool's ([withPoolWorker]). */
    private suspend fun <Result> withWorker(block: suspend (Worker) -> Result): Result = withPoolWorker(poolName, block)
}
