package io.hiki.app.comments

import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.notifications.CommentLevel
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The comments data layer over a real local store (docs/comments.md): actions write rows, threads read them back. */
class StoreCommentsRepositoryTest {
    private val directory: File = Files.createTempDirectory("hiki-comments-test").toFile()

    @AfterTest
    fun deleteDirectory() {
        directory.deleteRecursively()
    }

    @Test
    fun aTextThreadIsWrittenReadPlacedDeletedAndRestored() = runTest {
        val store = openDesktopStore(directory)
        val pageId = PageId.generate()
        val blockId = BlockId.generate()
        store.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex("a0"), "Trip"), Change.BlockCreate(blockId, pageId, FractionalIndex("a0"), "Meet at the station")))
        val repository = StoreCommentsRepository(store, CommentIdentity.LOCAL, accessPolicy = { null })

        val created = assertIs<CommentCall.Ok<io.hiki.core.comments.ThreadId>>(repository.createThread(pageId, CommentTarget.Text(blockId, 12, 19), "Which one?"))
        val thread = repository.threads(pageId).first().single()
        assertEquals(created.value, thread.id)
        assertEquals(CommentLevel.Text, thread.level)
        assertEquals(ThreadPlacement.OnText(blockId, 12, 19), thread.placement)
        assertEquals("station", thread.quote)
        assertEquals("You", thread.comments.single().author.displayName)

        val rights = repository.rights(pageId).first()
        assertTrue(rights.canComment && rights.fullAccess)

        val commentId = thread.comments.single().id
        assertIs<CommentCall.Ok<Unit>>(repository.delete(commentId))
        assertEquals(emptyList(), repository.threads(pageId).first(), "the only comment took its thread with it")
        assertIs<CommentCall.Ok<Unit>>(repository.restore(commentId))
        assertEquals("Which one?", repository.threads(pageId).first().single().comments.single().body)

        assertIs<CommentCall.Ok<Unit>>(repository.react(commentId, "+1", on = true))
        assertTrue(repository.threads(pageId).first().single().comments.single().reactions.single().mine)
        assertIs<CommentCall.Ok<Unit>>(repository.setResolved(thread.id, true))
        assertTrue(repository.threads(pageId).first().single().resolved)
        store.close()
    }

    /**
     * guest-accounts.md §8 (the app gap): other people's comments show their names without the @ menu having been
     * opened: members from the workspace's members list, everyone else (a deleted account) from the names lookup, asked
     * once; someone neither knows stays "Someone".
     */
    @Test
    fun otherPeoplesCommentsShowNamesFromTheMembersListThenTheNamesLookup() = runTest {
        val store = openDesktopStore(directory)
        val pageId = PageId.generate()
        store.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex("a0"), "Trip")))
        val authors = listOf("u-lukas", "u-ben", "u-nobody")
        for (author in authors) {
            store.writer.submit(
                listOf(
                    Change.CommentCreate(
                        io.hiki.core.comments.ThreadId.generate(), pageId, CommentLevel.Page, io.hiki.core.comments.CommentId.generate(),
                        io.hiki.core.comments.CommentAuthorRef.Person(author), "From $author",
                    ),
                ),
            )
        }
        val lookups = ArrayList<Set<String>>()
        val share = object : io.hiki.app.sharing.ShareBackend by io.hiki.app.sharing.StubShareBackend() {
            override suspend fun userNames(userIds: Collection<String>): io.hiki.app.sharing.ShareCall<io.hiki.core.accounts.UserNamesResponse> {
                lookups += userIds.toSet()
                return io.hiki.app.sharing.ShareCall.Ok(io.hiki.core.accounts.UserNamesResponse(mapOf("u-ben" to "Ben Hartmann (deleted)")))
            }
        }
        val repository = StoreCommentsRepository(
            store, CommentIdentity(io.hiki.core.access.UserId("u-mira"), "Mira"), accessPolicy = { null }, share = share,
            memberNames = { userId -> if (userId == "u-lukas") "Lukas Gruber" else null },
        )

        val names = repository.threads(pageId).first().associate { it.comments.single().body to it.comments.single().author.displayName }
        assertEquals(mapOf("From u-lukas" to "Lukas Gruber", "From u-ben" to "Ben Hartmann (deleted)", "From u-nobody" to "Someone"), names)
        assertEquals(listOf(setOf("u-ben", "u-nobody")), lookups, "only the people the members list doesn't name are looked up")

        repository.threads(pageId).first()
        assertEquals(1, lookups.size, "names already answered aren't asked again")
        store.close()
    }
}
