package io.hiki.app.embeds

import androidx.compose.ui.text.TextRange
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.editor.AppSlashCommand
import io.hiki.app.editor.CaretPlacement
import io.hiki.app.editor.InlineMenuEntry
import io.hiki.app.editor.PageEditorState
import io.hiki.app.sync.ServerCapabilities
import io.hiki.app.sync.SyncTarget
import io.hiki.core.sync.ServerFeatures
import io.hiki.storage.SyncCredentials
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** `/embed` and the other embed-making actions only against a server that checks View on the source (embeds.md §7). */
class EmbedCapabilityTest {
    private val fixture = EmbedFixture("embed-capability")

    @AfterTest
    fun cleanUp() = fixture.close()

    private fun PageEditorState.typeSlash(query: String) {
        val selection = blockField.selection
        blockField.edit {
            replace(selection.min, selection.max, query)
            this.selection = TextRange(selection.min + query.length)
        }
        syncFromField()
    }

    private fun offersEmbed(editor: PageEditorState): Boolean =
        editor.inlineMenuEntries.any { entry -> entry is InlineMenuEntry.AppCommand && entry.command == AppSlashCommand.Embed }

    @Test
    fun slashEmbedIsOfferedOnlyWhenTheServerHasTheFeature() {
        val editor = fixture.open { listOf("") }
        runBlocking { editor.activate(editor.blocks[0].id, CaretPlacement.AtOffset(0)) }
        editor.typeSlash("/embed")
        assertTrue(offersEmbed(editor), "every feature by default (no server, or this build's)")
        fixture.editing.serverFeatures = emptySet()
        assertFalse(editor.embeds!!.canCreateEmbeds)
        assertFalse(offersEmbed(editor), "an older server: no /embed")
        fixture.editing.serverFeatures = setOf(ServerFeatures.EMBEDS)
        assertTrue(offersEmbed(editor))
    }

    private val remote = SyncTarget("https://hiki.example", SyncCredentials.Bearer("token"))

    @Test
    fun noServerOrTheEmbeddedServerSupportsEverything() {
        val storage = InMemoryKeyValueStorage()
        assertEquals(ServerCapabilities.ALL, ServerCapabilities.initial(null, storage))
        val embedded = remote.copy(knownFeatures = ServerCapabilities.ALL)
        assertEquals(ServerCapabilities.ALL, ServerCapabilities.initial(embedded, storage))
        // Nothing is asked of a known server.
        runBlocking { ServerCapabilities.refresh(embedded, storage, onFeatures = { error("asked") }, fetch = { error("fetched") }) }
    }

    @Test
    fun aRemoteServerIsAskedRetriedAndRemembered() = runTest {
        val storage = InMemoryKeyValueStorage()
        assertEquals(emptySet(), ServerCapabilities.initial(remote, storage), "unknown before the first answer")
        var calls = 0
        var answered: Set<String>? = null
        ServerCapabilities.refresh(remote, storage, onFeatures = { answered = it }, firstRetry = 10.milliseconds, fetch = {
            calls++
            if (calls < 3) null else listOf(ServerFeatures.EMBEDS)
        })
        assertEquals(3, calls)
        assertEquals(setOf(ServerFeatures.EMBEDS), answered)
        // The next start (offline) offers what the server offered last.
        assertEquals(setOf(ServerFeatures.EMBEDS), ServerCapabilities.initial(remote, storage))
        // An older server answers without the field: nothing.
        ServerCapabilities.refresh(remote, storage, onFeatures = { answered = it }, fetch = { emptyList() })
        assertEquals(emptySet(), answered)
        assertEquals(emptySet(), ServerCapabilities.initial(remote, storage))
    }
}
