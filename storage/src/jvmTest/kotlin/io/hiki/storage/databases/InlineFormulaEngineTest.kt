package io.hiki.storage.databases

import io.hiki.core.embeds.InlineFormulas
import io.hiki.core.lang.LangValue
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.query.CellState
import io.hiki.core.query.InlineFormulaRequest
import io.hiki.core.query.InlineFormulaResult
import io.hiki.core.query.InlineFormulaState
import io.hiki.storage.commit
import io.hiki.storage.newTestDirectory
import io.hiki.storage.openTestStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** D9.2 "Live values": an inline formula's chip follows what it reads through the engine (D4). */
class InlineFormulaEngineTest {
    private val directory = newTestDirectory()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun cleanUp() {
        scope.cancel()
        directory.deleteRecursively()
    }

    @Test
    fun aChipUpdatesWhenItsSourceValueOrTitleChanges() = runBlocking {
        withTimeout(60_000) {
            val store = openTestStore(directory)
            val subject = TypeId.generate()
            val grade = PropertyId.generate()
            val physics = PageId.generate()
            val notes = PageId.generate()
            val slot = ValuePath.of(PathSegment.Property(grade))
            store.commit(
                listOf(
                    Change.TypeCreate(subject, "Subject"),
                    Change.PropertyCreate(grade, subject, "grade", ValueType.Number, position = FractionalIndex("a0")),
                    Change.PageCreate(physics, null, FractionalIndex("a0"), "Physics"),
                    Change.PageAddType(physics, subject),
                    Change.ValueSet(physics, slot, PropertyValue.Number("2.3")),
                    Change.PageCreate(notes, null, FractionalIndex("a1"), "Notes"),
                ),
            )
            val engine = DatabaseEngine(store, scope, { "2026-11-15" })
            val results = Channel<InlineFormulaResult>(Channel.UNLIMITED)
            val code = InlineFormulas.linkPropertyCode("Physics grade: ", physics, listOf(grade))
            scope.launch { engine.observeInlineFormula(InlineFormulaRequest(notes, code)).collect { results.send(it) } }
            suspend fun next() = withTimeout(5_000) { results.receive() }

            val first = next()
            assertEquals("Physics grade: 2.3", (first.state as InlineFormulaState.Value).display)
            assertEquals(CellState.Present(LangValue.Number(2.3)), first.linked!!.state)
            assertEquals("Physics", first.linked!!.pageTitle)

            store.commit(listOf(Change.ValueSet(physics, slot, PropertyValue.Number("1.7"))))
            assertEquals("Physics grade: 1.7", (next().state as InlineFormulaState.Value).display)

            store.commit(listOf(Change.PageRename(physics, "Physik"), Change.PropertyRename(grade, "Note")))
            val renamed = next().linked!!
            assertEquals("Physik" to "Note", renamed.pageTitle to renamed.propertyName)

            val counted = engine.evaluateInlineFormula(InlineFormulaRequest(notes, "pages(Subject).count()"))
            assertEquals("1", (counted.state as InlineFormulaState.Value).display)
            engine.close()
            store.close()
        }
    }
}
