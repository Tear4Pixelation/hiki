package io.hiki.server.sync

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValuePath
import io.hiki.core.operations.Change
import io.hiki.core.sync.PushResult
import io.hiki.core.operations.isConflictCopyText
import io.hiki.server.ConflictAuthorNames
import io.hiki.server.TestDevice
import io.hiki.server.createBlock
import io.hiki.server.createPage
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * docs/rtc.md §2.5 "Labels" on the server's writer: a copy names the author of the text inside it, found from the
 * text's device (the block's last text writer, the value's writer): the principal that device pushed as, remembered
 * in memory or, after a restart, read from the log. A copy of text no principal wrote stays unnamed.
 */
class ConflictCopyAuthorTest {
    private val directory: File = Files.createTempDirectory("hiki-copy-author").toFile()
    private val names = ConflictAuthorNames { principalKey, _ -> mapOf("u:anna" to "Anna Novak", "u:ben" to "Ben")[principalKey] }
    // Anna and Ben are both admins of the workspace, so their pushes apply.
    private val everyoneAdmin = io.hiki.server.PrincipalDirectory { principalKey, _, settings ->
        io.hiki.core.access.PrincipalFacts(
            setOf(io.hiki.core.access.Subject.User(io.hiki.core.access.UserId(principalKey.removePrefix("u:")))),
            io.hiki.core.access.WorkspaceRole.Admin,
            settings,
        )
    }
    private val server = RestartableServer(File(directory, "server").apply { mkdirs() }, everyoneAdmin, names)

    @AfterTest
    fun cleanUp() {
        server.close()
        directory.deleteRecursively()
    }

    private suspend fun push(device: TestDevice, principalKey: String, vararg changes: Change) =
        assertEquals(PushResult.Accepted, server.service.push(listOf(device.operation(*changes)), principalKey).single())

    @Test
    fun copiesNameTheCopiedTextsAuthorAlsoAfterARestart() = runBlocking {
        val anna = TestDevice()
        val ben = TestDevice()
        val pageId = PageId.generate()
        val first = BlockId.generate()
        val second = BlockId.generate()
        val note = ValuePath.of(PathSegment.Name("note"))
        push(anna, "u:anna", createPage(pageId), createBlock(first, pageId, "draft", "a1"), createBlock(second, pageId, "plan", "a2"))
        push(anna, "u:anna", Change.BlockEditText(first, "Anna's text", 1), Change.ValueSet(pageId, note, PropertyValue.Text("Anna's note")))
        // Ben's stale writes overwrite Anna's newer text and value: the copies hold Anna's, so they name Anna.
        push(ben, "u:ben", Change.BlockEditText(first, "Ben's text", 1), Change.ValueSet(pageId, note, PropertyValue.Text("Ben's note"), baseVersion = 0))
        val state = server.service.replicaState("u:anna")
        assertEquals(listOf("⚠ Conflict copy from Anna Novak: Anna's text"), copies(state.blocks))
        assertEquals(
            listOf("⚠ Conflict copy from Anna Novak: note"),
            state.values.filter { !it.deleted && isConflictCopyText((it.path.last as? PathSegment.Name)?.name.orEmpty()) }.map { (it.path.last as PathSegment.Name).name },
        )

        // Ben's newer text, then a restart: the writer has forgotten who pushed with Ben's device, the log's author_id
        // still says. Anna's stale write copies Ben's text under his name.
        push(anna, "u:anna", Change.BlockEditText(second, "Anna's draft", 1))
        push(ben, "u:ben", Change.BlockEditText(second, "Ben's plan", 2))
        server.restart()
        push(anna, "u:anna", Change.BlockEditText(second, "Anna's plan", 2))
        assertEquals(
            listOf("⚠ Conflict copy from Anna Novak: Anna's text", "⚠ Conflict copy from Ben: Ben's plan"),
            copies(server.service.replicaState("u:anna").blocks),
        )
    }

    private fun copies(blocks: Set<Block>): List<String> = blocks.filter { !it.deleted && isConflictCopyText(it.text) }.sortedBy { it.position }.map { it.text }
}
