package io.hiki.storage

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.hiki.core.model.Block
import io.hiki.core.model.Page
import io.hiki.core.operations.ApplyContext
import io.hiki.core.operations.ApplyResult
import io.hiki.core.operations.Change
import io.hiki.core.operations.Operation
import io.hiki.core.operations.StateSnapshot
import io.hiki.core.operations.applyOperation
import kotlin.time.Instant
import java.io.File
import java.nio.file.Files

/** A fresh directory under the system temp dir (never the repo); delete it with [File.deleteRecursively]. */
fun newTestDirectory(): File = Files.createTempDirectory("hiki-storage-test").toFile()

suspend fun openTestStore(directory: File, fileName: String = "client.db"): SqliteHikiStore =
    SqliteHikiStore.open(BundledSQLiteDriver(), File(directory, fileName).absolutePath)

/** The whole stored state, including deleted rows. */
suspend fun SqliteHikiStore.snapshot(): StateSnapshot {
    val registry = loadTypeRegistry()
    return StateSnapshot(
        pages = loadEveryPage().associateBy(Page::id),
        blocks = loadAllBlocks().associateBy(Block::id),
        types = registry.allTypes.associateBy { it.id },
        properties = registry.allProperties.associateBy { it.id },
        memberships = loadAllMemberships().associateBy { it.entityId },
        values = loadAllValues().associateBy { it.entityId },
        previews = loadAllPreviews().associateBy { it.entityId },
        savedViews = loadAllSavedViews().associateBy { it.id },
    )
}

/** Submits [changes] and fails the test unless they were committed. */
suspend fun SqliteHikiStore.commit(changes: List<Change>): SubmitResult.Committed {
    val result = writer.submit(changes)
    check(result is SubmitResult.Committed) { "expected Committed, got $result" }
    return result
}

/**
 * The server's part, for tests (accounts.md A18): applies [operation] to the confirmed state as the server would
 * (row-local versions) and delivers the rows it wrote like a feed does. The client itself never applies a confirmed
 * operation.
 */
suspend fun RebaseScope.applyAsFeed(
    operation: Operation,
    serverSequence: Long = 1,
    receivedAt: Instant = Instant.parse("2026-11-13T12:00:00Z"),
): ApplyResult {
    val result = applyOperation(confirmedView, operation, ApplyContext.confirmed(serverSequence, receivedAt))
    if (result is ApplyResult.Applied) applyFeedRows(result.rowWrites.map { it.after })
    return result
}
