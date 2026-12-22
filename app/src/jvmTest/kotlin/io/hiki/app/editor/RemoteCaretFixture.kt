package io.hiki.app.editor

import io.hiki.app.presence.CaretRefs
import io.hiki.app.presence.CharRef
import io.hiki.app.presence.PageCarets
import io.hiki.app.presence.RemoteCaret
import io.hiki.app.presence.caretPeople
import io.hiki.app.presence.shownCarets
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.BlockTexts
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.sync.PresenceViewer
import io.hiki.storage.HikiStore
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files

/**
 * A page with others' carets for the RTC R4 UI tests (ui-rtc-carets.md, the mockup's "seven people"): Anna typing at
 * the end of a paragraph, Yuki idle in it (a dot), Ben selecting "20 February" in a list item, Sam and Tomás at the
 * same spot at the end of "Timeline", Mira in the code block, Lea in a table cell, an anonymous guest idle in the
 * table. The clock is fixed, so flags and dots don't change while the test runs.
 */
internal class RemoteCaretFixture private constructor(
    private val dataDirectory: File,
    private val scope: CoroutineScope,
    private val store: HikiStore,
    val editor: PageEditorState,
) {
    val pageCarets = PageCarets().apply { clock = { NOW } }

    val viewers = listOf(
        PresenceViewer("anna", "Anna Novak", 0),
        PresenceViewer("ben", "Ben Hartmann", 1),
        PresenceViewer("sam", "Sam Okoro", 2),
        PresenceViewer("tomas", "Tomás Ruiz", 6),
        PresenceViewer("yuki", "Yuki Tanaka", 7),
        PresenceViewer("mira", "Mira Okafor", 3),
        PresenceViewer("lea", "Lea Brandt", 5),
        PresenceViewer("guest-1", "Visitor", 4, guest = true),
    )

    /** Places carets on the page ([place] calls [CaretPlacer.caret] per caret), replacing the ones shown. */
    fun setCarets(place: CaretPlacer.() -> Unit) {
        val placer = CaretPlacer()
        placer.place()
        pageCarets.carets = shownCarets(placer.carets, caretPeople(viewers))
    }

    class CaretPlacer {
        val carets = ArrayList<RemoteCaret>()

        fun caret(viewerId: String, block: Block, anchorOffset: Int, focusOffset: Int = anchorOffset, active: Boolean = true, typing: Boolean = false) {
            val state = BlockTexts.stateOf(block)!!
            val anchor = CaretRefs.refAt(state, anchorOffset, preferBefore = anchorOffset != focusOffset && anchorOffset < focusOffset)
            val focus = CaretRefs.refAt(state, focusOffset)
            val at = if (active) NOW - 500 else NOW - 10_000
            carets += RemoteCaret(viewerId, "$viewerId-session", block.id, anchor, focus, null, at, if (typing) at else null)
        }
    }

    private fun placeDefaultCarets() = setCarets {
        val blocks = editor.blocks
        val paragraph = blocks[0]
        val heading = blocks[1]
        val listItem = blocks[2]
        val code = blocks[3]
        val table = blocks[4]
        caret("anna", paragraph, paragraph.text.length, typing = true)
        caret("yuki", paragraph, 8, active = false)
        val bold = listItem.text.indexOf("20 February")
        caret("ben", listItem, bold, bold + "20 February".length)
        caret("sam", heading, heading.text.length)
        caret("tomas", heading, heading.text.length)
        caret("mira", code, code.text.indexOf("listOf") + 6)
        caret("lea", table, TableCaretMap.rawOffsetOf(table.text, 1, 0, 6)!!, typing = true)
        caret("guest-1", table, TableCaretMap.rawOffsetOf(table.text, 1, 1, 1)!!, active = false)
    }

    fun refOf(block: Block, offset: Int): CharRef = CaretRefs.refAt(BlockTexts.stateOf(block)!!, offset)

    fun close() {
        scope.cancel()
        runBlocking { runCatching { store.close() } }
        dataDirectory.deleteRecursively()
    }

    companion object {
        const val NOW: Long = 100_000

        val TEXTS = listOf(
            "Support answers go out within a day, and the status page shows every incident as it happens so that nobody has to ask twice.",
            "## Timeline",
            "- Code freeze on **20 February**; only fixes after that",
            "```kotlin\nfun team() = listOf(\"Anna\", \"Ben\")\n```",
            "| Task | Owner |\n| --- | --- |\n| Launch | Lea |",
        )

        /** The page of [texts] (one block each); with the default [TEXTS], the seven people's carets above. */
        fun open(texts: List<String> = TEXTS): RemoteCaretFixture {
            val dataDirectory = Files.createTempDirectory("hiki-rtc-carets").toFile()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val store = runBlocking { openDesktopStore(dataDirectory) }
            val editor = runBlocking {
                val pageId = PageId.generate()
                var previous: FractionalIndex? = null
                val blocks = texts.map { text ->
                    val position = FractionalIndex.between(previous, null).also { previous = it }
                    Change.BlockCreate(BlockId.generate(), pageId, position, text)
                }
                store.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Launch plan")) + blocks)
                PageEditing(HikiEditorStore(store), UndoManager(), scope, pageTitle = { "Launch plan" }).open(pageId)
            }
            return RemoteCaretFixture(dataDirectory, scope, store, editor).also { if (texts == TEXTS) it.placeDefaultCarets() }
        }

    }
}
