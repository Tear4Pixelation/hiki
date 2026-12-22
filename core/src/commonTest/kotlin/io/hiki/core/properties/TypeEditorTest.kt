package io.hiki.core.properties

import io.hiki.core.model.DeviceId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.model.blockOrder
import io.hiki.core.model.copiedBlockIdOf
import io.hiki.core.model.descriptionPageIdOf
import io.hiki.core.model.isValidUuid
import io.hiki.core.operations.ApplyResult
import io.hiki.core.operations.Change
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import io.hiki.core.operations.OperationLimits
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.UndoPlan
import io.hiki.core.operations.logicalState
import io.hiki.core.operations.planUndo
import io.hiki.core.ordering.FractionalIndex
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The type editor's backend (ui-types.md T1–T6). */
class TypeEditorTest {
    private val otherDevice = DeviceId(uuid(0xD2))

    private suspend fun PropertyWorld.block(pageId: PageId, text: String, position: FractionalIndex = position()): Change.BlockCreate =
        Change.BlockCreate(fixtures.blockId(), pageId, position, text)

    private suspend fun PropertyWorld.liveBlocks(pageId: PageId): List<String> =
        state.blocksOfPage(pageId).filter { !it.deleted }.sortedWith(blockOrder).map { it.text }

    /** Runs [inverse] (an undo or a redo) in chunks of the operation limit, as the undo manager does. */
    private suspend fun PropertyWorld.run(inverse: ApplyResult.Applied): List<ApplyResult.Applied> {
        val plan = assertIs<UndoPlan.Ready>(planUndo(inverse.inverse, state, force = false))
        return plan.changes.chunked(OperationLimits.MAX_CHANGES_PER_OPERATION).map { apply(it) }
    }

    // ---- T1 ----

    @Test
    fun theDescriptionIsAHiddenPageCreatedWithItsFirstBlock() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val pageId = descriptionPageIdOf(book)
        assertTrue(isValidUuid(pageId.value))
        assertEquals(pageId, descriptionPageIdOf(book), "derived: the same on every device")
        assertNotEquals(pageId, descriptionPageIdOf(world.type("Task")))

        val before = world.state.snapshot()
        val first = world.block(pageId, "A book is something with pages.")
        val created = world.apply(planDescriptionPage(book, world.state.page(pageId)) + first)
        val page = world.state.page(pageId)!!
        assertEquals(book, page.descriptionOf)
        assertTrue(page.isTypeDescription)
        assertNull(page.parentId)
        assertEquals("", page.title)
        assertEquals(listOf("A book is something with pages."), world.liveBlocks(pageId))
        assertEquals(emptyList(), planDescriptionPage(book, page), "created once")

        // Ordinary block operations on it, one undo step each.
        val edited = world.apply(Change.BlockEditText(first.blockId, "Books have pages.", 0))
        world.run(edited)
        assertEquals(listOf("A book is something with pages."), world.liveBlocks(pageId))

        // Undo of the first edit: the block and the page go (soft), and the state is as before; redo brings both back.
        val undone = world.run(created).single()
        assertEquals(logicalState(before, before), logicalState(world.state.snapshot(), before))
        assertEquals(listOf(Change.TypeCreateDescription(book, pageId)), planDescriptionPage(book, world.state.page(pageId)))
        world.run(undone)
        assertFalse(world.state.page(pageId)!!.deleted)
        assertEquals(listOf("A book is something with pages."), world.liveBlocks(pageId))
    }

    @Test
    fun twoDevicesStartingTheSameDescriptionShareOnePage() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val pageId = descriptionPageIdOf(book)
        // Both planned while the page did not exist; server order applies one after the other, neither is rejected.
        val mine = planDescriptionPage(book, null) + world.block(pageId, "mine")
        val theirs = planDescriptionPage(book, null) + world.block(pageId, "theirs")
        world.applyConfirmed(1, DeviceId(uuid(0xD1)), *mine.toTypedArray())
        val second = world.applyConfirmed(2, otherDevice, *theirs.toTypedArray())
        assertEquals(1, second.rowWrites.size, "the page already exists: only the block is written")
        assertEquals(setOf("mine", "theirs"), world.liveBlocks(pageId).toSet())
        assertEquals(1, world.state.allPages.count { it.descriptionOf == book })
    }

    @Test
    fun anotherDevicesUndoNeverHidesTheDescription() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val pageId = descriptionPageIdOf(book)
        val created = world.apply(planDescriptionPage(book, null) + world.block(pageId, "first"))
        world.run(created)
        assertTrue(world.state.page(pageId)!!.deleted, "the creation was undone")
        // Another device wrote its first block before it saw the undo: its create brings the page back.
        val revived = world.apply(planDescriptionPage(book, null) + world.block(pageId, "second"))
        assertFalse(world.state.page(pageId)!!.deleted)
        assertEquals(listOf("second"), world.liveBlocks(pageId))
        world.run(revived)
        assertTrue(world.state.page(pageId)!!.deleted)
    }

    @Test
    fun theDescriptionPageHasNoPlaceInTheTree() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val pageId = descriptionPageIdOf(book)
        world.apply(planDescriptionPage(book, null))
        val ordinary = world.page("Ordinary")
        val fixtures = world.fixtures
        assertEquals(RejectionReason.Malformed, world.rejection(Change.PageCreate(fixtures.pageId(), pageId, world.position(), "Sub")).reason)
        assertEquals(RejectionReason.Malformed, world.rejection(Change.PageMove(ordinary, pageId, world.position())).reason)
        assertEquals(RejectionReason.Malformed, world.rejection(Change.PageMove(pageId, null, world.position())).reason)
        assertEquals(RejectionReason.Malformed, world.rejection(Change.PageMove(pageId, ordinary, world.position())).reason)
        assertEquals(RejectionReason.Malformed, world.rejection(Change.PageRestore(pageId, null, world.position())).reason)
        // Wrong page id, unknown type, an ordinary page with the derived id.
        assertEquals(RejectionReason.Malformed, world.rejection(Change.TypeCreateDescription(book, ordinary)).reason)
        val unknown = world.typeId()
        assertEquals(RejectionReason.NotFound, world.rejection(Change.TypeCreateDescription(unknown, descriptionPageIdOf(unknown))).reason)
        val task = world.type("Task")
        world.apply(Change.PageCreate(descriptionPageIdOf(task), null, world.position(), "squatter"))
        assertEquals(RejectionReason.AlreadyExists, world.rejection(Change.TypeCreateDescription(task, descriptionPageIdOf(task))).reason)
        // Blocks may move between description pages and ordinary pages (no reason to reject).
        val block = world.block(pageId, "moving")
        world.apply(block)
        world.apply(Change.BlockMove(block.blockId, ordinary, world.position()))
    }

    @Test
    fun deletingATypeAndRestoringItBringsTheDescriptionBack() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        world.property(book, "author")
        val pageId = descriptionPageIdOf(book)
        world.apply(planDescriptionPage(book, null) + world.block(pageId, "About books"))
        val reader = world.page("Reader")
        world.apply(Change.PageAddType(reader, book))

        val preview = previewTypeDeletion(world.state, world.registry(), book)
        val deleted = world.apply(planDeleteType(book, OrphanedValues.Keep, preview.dependentProperties))
        assertTrue(world.state.type(book)!!.deleted)
        assertEquals(listOf("About books"), world.liveBlocks(pageId), "kept, reachable only through the type")
        world.run(deleted)
        assertFalse(world.state.type(book)!!.deleted)
        assertFalse(world.state.page(pageId)!!.deleted)
        assertEquals(listOf("About books"), world.liveBlocks(pageId))
        // Restoring by type.restore (e.g. a later "Undo anyway") works the same.
        world.apply(Change.TypeDelete(book))
        world.apply(Change.TypeRestore(book))
        assertEquals(listOf("About books"), world.liveBlocks(pageId))
    }

    /** The derivations are part of the protocol (every replica must compute the same ids): pinned. */
    @Test
    fun derivedIdsAreFrozen() {
        assertEquals("9355fc16-775e-8abe-8793-74ffa54b4d09", descriptionPageIdOf(TypeId(uuid(4))).value)
        assertEquals(
            "630e45fa-67a7-856f-a428-2d49cd0afc7e",
            copiedBlockIdOf(PageId(uuid(2)), io.hiki.core.model.BlockId(uuid(3))).value,
        )
    }

    @Test
    fun aPageSerializesWithoutTheMarkerUnlessItIsADescription() {
        val ordinary = Page(PageId(uuid(1)), null, FractionalIndex("a0"), "Page")
        assertEquals(
            """{"id":"${uuid(1)}","parentId":null,"position":"a0","title":"Page","deleted":false,"deletedAt":null}""",
            HikiJson.server.encodeToString(Page.serializer(), ordinary),
        )
        val description = ordinary.copy(descriptionOf = TypeId(uuid(4)))
        val json = HikiJson.server.encodeToString(Page.serializer(), description)
        assertTrue(json.endsWith(""","descriptionOf":"${uuid(4)}"}"""), json)
        assertEquals(description, HikiJson.server.decodeFromString(Page.serializer(), json))
    }

    // ---- T4 ----

    @Test
    fun theRemoveDryRunCountsWhatDeleteDeletes() = runTest {
        val world = PropertyWorld()
        val deadline = world.type("Deadline")
        val due = world.property(deadline, "due", ValueType.Date)
        val book = world.type("Book")
        val series = world.property(book, "series")
        val note = world.property(book, "note", shareable = true)
        val task = world.type("Task")
        world.property(task, "note", shareable = true)
        world.property(task, "deadline", ValueType.TypeRef(deadline))
        val pages = List(3) { world.page("Book $it") }
        pages.forEach { world.apply(Change.PageAddType(it, book)) }
        world.set(pages[0], byId(series), text("Dune"))
        world.set(pages[1], byId(series), text("Foundation"))
        // A shared note: page 2 also implements Task, whose note reads the same slot, so it stays.
        world.set(pages[0], byShared("note", ValueType.Text), text("mine"))
        world.apply(Change.PageAddType(pages[2], task))
        world.set(pages[2], byShared("note", ValueType.Text), text("shared"))
        // Embedded instances count per instance.
        val taskPage = world.page("Task")
        world.apply(Change.PageAddType(taskPage, task))
        world.set(taskPage, byId(world.registry().liveProperties(task).last().id), PropertyValue.Instance(deadline))
        world.set(taskPage, byId(world.registry().liveProperties(task).last().id).property(due), PropertyValue.Date("2026-12-01"))

        assertEquals(RemovePropertyPreview(listOf(pages[0], pages[1]).sortedBy { it.value }, 2), previewRemoveProperty(world.state, series))
        assertEquals(RemovePropertyPreview(listOf(pages[0]), 1), previewRemoveProperty(world.state, note))
        assertEquals(RemovePropertyPreview(listOf(taskPage), 1), previewRemoveProperty(world.state, due))
        assertEquals(RemovePropertyPreview(emptyList(), 0), previewRemoveProperty(world.state, world.propertyId()))

        val removed = world.apply(planRemoveProperty(note, OrphanedValues.Delete))
        assertTrue(world.value(pages[0], byShared("note", ValueType.Text))!!.deleted)
        assertFalse(world.value(pages[2], byShared("note", ValueType.Text))!!.deleted, "shared: not counted, not deleted")
        world.run(removed)
    }

    // ---- T5 ----

    private class Source(val world: PropertyWorld, val book: TypeId, val descriptionPage: PageId)

    /** Book with an icon, four properties (a select with choices, a preview flag, a default, a shareable one), a description. */
    private suspend fun source(descriptionBlocks: Int = 2): Source {
        val world = PropertyWorld()
        val book = world.type("Book")
        world.apply(Change.TypeSetIcon(book, "menu_book"))
        val author = world.property(book, "author")
        world.apply(Change.PropertySetPreview(author, true))
        val choices = listOf(SelectChoice(world.choiceId(), "Paper"), SelectChoice(world.choiceId(), "Ebook"))
        world.property(book, "format", ValueType.Select(choices), mayBeEmpty = true)
        world.property(book, "pages", ValueType.Number, defaultValue = PropertyValue.Number("0"))
        world.property(book, "due", ValueType.Date, shareable = true)
        val removed = world.property(book, "removed")
        world.apply(Change.PropertyDelete(removed))
        val reader = world.page("Reader")
        world.apply(Change.PageAddType(reader, book))
        val pageId = descriptionPageIdOf(book)
        val positions = FractionalIndex.nBetween(null, null, descriptionBlocks)
        val blocks = List(descriptionBlocks) { world.block(pageId, "Line $it", positions[it]) }
        world.apply(planDescriptionPage(book, null) + blocks.take(OperationLimits.MAX_CHANGES_PER_OPERATION - 1))
        blocks.drop(OperationLimits.MAX_CHANGES_PER_OPERATION - 1).chunked(OperationLimits.MAX_CHANGES_PER_OPERATION).forEach { world.apply(it) }
        if (descriptionBlocks > 0) world.apply(Change.BlockDelete(blocks.first().blockId))
        return Source(world, book, pageId)
    }

    @Test
    fun duplicatingATypeCopiesEverythingButItsPagesInOneUndoStep() = runTest {
        val source = source(descriptionBlocks = 3)
        val world = source.world
        val before = world.state.snapshot()
        val registry = world.registry()
        val name = registry.duplicateTypeName("Book")
        assertEquals("Book copy", name)
        val plan = assertNotNull(planDuplicateType(registry, source.book, name, world.state.page(source.descriptionPage), world.typeId(), world::propertyId))
        val duplicated = world.apply(plan.changes)

        val copy = world.state.type(plan.typeId)!!
        assertEquals("Book copy", copy.name)
        assertEquals("menu_book", copy.icon)
        val after = world.registry()
        val originals = after.liveProperties(source.book)
        val copies = after.liveProperties(plan.typeId)
        assertEquals(4, copies.size, "the deleted property is not copied")
        for ((original, copied) in originals.zip(copies)) {
            assertNotEquals(original.id, copied.id)
            assertEquals(original.copy(id = copied.id, typeId = plan.typeId), copied)
        }
        assertTrue(world.state.allMemberships.none { it.typeId == plan.typeId }, "no page implements the copy")
        val copyPage = world.state.page(descriptionPageIdOf(plan.typeId))!!
        assertEquals(plan.typeId, copyPage.descriptionOf)
        assertEquals(listOf("Line 1", "Line 2"), world.liveBlocks(copyPage.id), "the live blocks, in order")
        assertEquals(listOf("Line 1", "Line 2"), world.liveBlocks(source.descriptionPage), "the source is untouched")
        assertEquals("Book copy 2", world.registry().duplicateTypeName("Book"))

        val undone = world.run(duplicated).single()
        assertEquals(logicalState(before, before), logicalState(world.state.snapshot(), before))
        world.run(undone)
        assertFalse(world.state.type(plan.typeId)!!.deleted)
        assertEquals(listOf("Line 1", "Line 2"), world.liveBlocks(copyPage.id))
    }

    @Test
    fun aLongDescriptionIsOneChange() = runTest {
        val source = source(descriptionBlocks = 700)
        val world = source.world
        val before = world.state.snapshot()
        val plan = assertNotNull(planDuplicateType(world.registry(), source.book, "Copy", world.state.page(source.descriptionPage)))
        assertEquals(1, plan.changes.count { it is Change.PageCopyBlocks })
        assertTrue(plan.changes.size < 10)
        val duplicated = world.apply(plan.changes)
        assertEquals(699, world.liveBlocks(descriptionPageIdOf(plan.typeId)).size)
        assertTrue(duplicated.inverse.size > OperationLimits.MAX_CHANGES_PER_OPERATION, "the undo is chunked")
        world.run(duplicated)
        assertEquals(logicalState(before, before), logicalState(world.state.snapshot(), before))
    }

    @Test
    fun copiedBlocksAreNamedAlikeOnEveryReplica() = runTest {
        val world = PropertyWorld()
        val from = world.page("From")
        val to = world.page("To")
        val block = world.block(from, "text")
        world.apply(block)
        world.apply(Change.PageCopyBlocks(from, to))
        assertEquals("text", world.state.block(copiedBlockIdOf(to, block.blockId))!!.text)
        assertEquals(RejectionReason.AlreadyExists, world.rejection(Change.PageCopyBlocks(from, to)).reason, "copied twice")
        assertEquals(RejectionReason.NotFound, world.rejection(Change.PageCopyBlocks(from, world.fixtures.pageId())).reason)
        assertEquals(RejectionReason.Malformed, world.rejection(Change.PageCopyBlocks(PageId("x"), to)).reason)
        world.apply(Change.PageCopyBlocks(from, from))
        assertEquals(listOf("text", "text"), world.liveBlocks(from), "a page onto itself copies each block once")
    }

    @Test
    fun aTypeWithTooManyPropertiesCannotBeDuplicated() = runTest {
        val world = PropertyWorld()
        val big = world.type("Big")
        val positions = FractionalIndex.nBetween(null, null, 500)
        world.apply(List(500) { Change.PropertyCreate(world.propertyId(), big, "p$it", ValueType.Text, position = positions[it]) })
        assertNull(planDuplicateType(world.registry(), big, "Big copy", null))
        world.apply(Change.PropertyDelete(world.registry().liveProperties(big).first().id))
        assertEquals(500, planDuplicateType(world.registry(), big, "Big copy", null)!!.changes.size)
    }

    // ---- T6 ----

    @Test
    fun namesForNewTypesAndCopies() = runTest {
        val world = PropertyWorld()
        assertEquals(UNTITLED_TYPE_NAME, world.registry().nextFreeTypeName(UNTITLED_TYPE_NAME))
        world.type(UNTITLED_TYPE_NAME)
        world.type("untitled TYPE 2")
        assertEquals("Untitled type 3", world.registry().nextFreeTypeName(UNTITLED_TYPE_NAME), "case-insensitive")
        val zeta = world.type("zeta")
        world.type("Alpha")
        world.apply(Change.TypeDelete(zeta))
        assertEquals(listOf("Alpha", UNTITLED_TYPE_NAME, "untitled TYPE 2"), world.registry().liveTypeNames())
        assertEquals("zeta", world.registry().nextFreeTypeName("zeta"), "a deleted type's name is free")
    }
}
