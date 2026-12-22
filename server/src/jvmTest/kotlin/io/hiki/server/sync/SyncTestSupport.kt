package io.hiki.server.sync

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.hiki.core.model.Block
import io.hiki.core.model.Page
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.SavedView
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeMembership
import io.hiki.core.operations.Change
import io.hiki.core.model.DeviceId
import io.hiki.server.SERVER_DATABASE_FILE
import io.hiki.server.SyncService
import io.hiki.server.feedOf
import io.hiki.server.newServerSecret
import io.hiki.server.openSqlDriver
import io.hiki.server.startNewIncarnation
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.SubmitResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.io.File

/** Every row as sets, including deleted rows: the state two replicas must agree on (property rows too, M6). */
data class ReplicaState(
    val pages: Set<Page>,
    val blocks: Set<Block>,
    val types: Set<TypeDefinition> = emptySet(),
    val properties: Set<PropertyDefinition> = emptySet(),
    val memberships: Set<TypeMembership> = emptySet(),
    val values: Set<PropertyValueRow> = emptySet(),
    val previews: Set<PagePreviewOverride> = emptySet(),
    val savedViews: Set<SavedView> = emptySet(),
    val commentThreads: Set<io.hiki.core.model.CommentThreadRow> = emptySet(),
    val comments: Set<io.hiki.core.model.CommentRow> = emptySet(),
)

suspend fun SqliteHikiStore.replicaState(): ReplicaState {
    val registry = loadTypeRegistry()
    return ReplicaState(
        loadEveryPage().toSet(),
        loadAllBlocks().toSet(),
        registry.allTypes.toSet(),
        registry.allProperties.toSet(),
        loadAllMemberships().toSet(),
        loadAllValues().toSet(),
        loadAllPreviews().toSet(),
        loadAllSavedViews().toSet(),
        loadAllComments().first.toSet(),
        loadAllComments().second.toSet(),
    )
}

/** The server's materialized state, read as a fresh device's first (whole-state) feed. */
suspend fun SyncService.replicaState(principalKey: String = io.hiki.server.LOCAL_OWNER_PRINCIPAL): ReplicaState {
    val lines = feedOf(DeviceId.generate(), principalKey = principalKey).lines
    return ReplicaState(
        lines.mapNotNull { it.page }.toSet(),
        lines.mapNotNull { it.block }.toSet(),
        lines.mapNotNull { it.type }.toSet(),
        lines.mapNotNull { it.property }.toSet(),
        lines.mapNotNull { it.membership }.toSet(),
        lines.mapNotNull { it.value }.toSet(),
        lines.mapNotNull { it.preview }.toSet(),
        lines.mapNotNull { it.savedView }.toSet(),
        lines.mapNotNull { it.commentThread }.toSet(),
        lines.mapNotNull { it.comment }.toSet(),
    )
}

/**
 * A server on a file in [directory] that can be closed and reopened (a restart). Its secret survives restarts, like
 * `server-secret.key`, so cursors stay valid.
 */
class RestartableServer(
    private val directory: File,
    /** Who principal keys are (M8.6: the filtered simulation runs some seeds as an organization workspace). */
    private val principals: io.hiki.server.PrincipalDirectory = io.hiki.server.PrincipalDirectory.LOCAL,
    /** Who conflict copies name (docs/rtc.md §2.5); set again on every (re)opened service. */
    private val authorNames: io.hiki.server.ConflictAuthorNames = io.hiki.server.ConflictAuthorNames.NONE,
    /** The epoch reset's settings of every (re)opened service (docs/rtc-r5.md §9: the simulations force tiny ones). */
    private val reseedSettings: io.hiki.server.ReseedSettings? = null,
) : AutoCloseable {
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val secret = newServerSecret()
    var service: SyncService = open()
        private set

    private fun open(): SyncService =
        SyncService.open(openSqlDriver(directory.absolutePath, SERVER_DATABASE_FILE), scope, secret = secret, principals = principals)
            .also { opened ->
                opened.conflictAuthorNames = authorNames
                reseedSettings?.let { opened.reseedSettings = it }
            }

    /** Closes and reopens the server; with [wipe] its database is deleted in between (a reset: new workspace). */
    fun restart(wipe: Boolean = false) {
        close()
        if (wipe) directory.listFiles().orEmpty().forEach { it.deleteRecursively() }
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        service = open()
    }

    /** A copy of the closed database: what a backup holds (A33). The server is restarted to take it. */
    fun backup(): File {
        close()
        val copy = File(directory.parentFile, "${directory.name}-backup-${System.nanoTime()}.db")
        File(directory, SERVER_DATABASE_FILE).copyTo(copy)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        service = open()
        return copy
    }

    /**
     * Restores [backup] (A33): the server stops, its database is replaced by the backup, a new incarnation starts
     * (every cursor of before is refused), and the server starts again. The workspace id stays.
     */
    fun restore(backup: File) {
        close()
        for (suffix in listOf("", "-wal", "-shm")) File(directory, SERVER_DATABASE_FILE + suffix).delete()
        backup.copyTo(File(directory, SERVER_DATABASE_FILE))
        val driver = openSqlDriver(directory.absolutePath, SERVER_DATABASE_FILE)
        startNewIncarnation(driver)
        driver.close()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        service = open()
    }

    override fun close() {
        service.close()
        scope.cancel()
    }
}

suspend fun openClientStore(file: File): SqliteHikiStore = SqliteHikiStore.open(BundledSQLiteDriver(), file.absolutePath)

suspend fun SqliteHikiStore.commit(vararg changes: Change): SubmitResult.Committed {
    val result = writer.submit(changes.toList())
    check(result is SubmitResult.Committed) { "expected Committed, got $result" }
    return result
}
