package io.hiki.server.sync

import io.hiki.core.model.ElementId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.model.shareKey
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.ExistingInstances
import io.hiki.core.properties.OrphanedValues
import io.hiki.core.properties.RejectionCause
import io.hiki.core.properties.ToGroupValues
import io.hiki.core.properties.classifyRejection
import io.hiki.core.properties.planAddSubproperty
import io.hiki.core.properties.planRegroup
import io.hiki.core.properties.dependentProperties
import io.hiki.core.properties.planAddType
import io.hiki.core.properties.planDeleteType
import io.hiki.core.properties.planRemoveType
import io.hiki.core.properties.planRenameProperty
import io.hiki.core.properties.planRetype
import io.hiki.core.properties.planSetTags
import io.hiki.core.properties.previewAddType
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.SyncClient
import io.hiki.storage.SyncCycleOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Two devices racing on the review's changes (docs/properties.md §4.3): type deletion vs. a page gaining the type,
 * re-attaching, retyping or renaming a shared property, tags. Both server orders, through the real sync client and
 * server; the replicas must converge and no value may be lost. (The random convergence simulation rarely lines these up.)
 */
class PropertyRaceTest {
    private val directory: File = Files.createTempDirectory("hiki-property-race").toFile()
    private val server = RestartableServer(File(directory, "server").apply { mkdirs() })
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val stores = ArrayList<SqliteHikiStore>()

    @AfterTest
    fun cleanUp() = runBlocking<Unit> {
        stores.forEach { it.close() }
        server.close()
        scope.cancel()
        directory.deleteRecursively()
        Unit
    }

    private inner class Device(name: String) {
        val store: SqliteHikiStore = runBlocking { openClientStore(File(directory, "$name.db")) }.also(stores::add)
        private val sync = SyncClient(store, InProcessTransport({ server.service }), scope)

        suspend fun syncOnce() {
            assertIs<SyncCycleOutcome.Synced>(sync.syncOnce())
        }

        suspend fun rows(pageId: PageId) = store.stateView.valuesOfPage(pageId)

        suspend fun live(pageId: PageId, path: ValuePath): PropertyValue? =
            store.stateView.value(pageId, path)?.takeIf { !it.deleted }?.value
    }

    private suspend fun converge(vararg devices: Device) {
        repeat(2) { for (device in devices) device.syncOnce() }
        val serverState = server.service.replicaState()
        for (device in devices) assertEquals(serverState, device.store.replicaState())
    }

    private fun byId(propertyId: PropertyId) = ValuePath.of(PathSegment.Property(propertyId))

    private fun byName(name: String) = ValuePath.of(PathSegment.Name(name))

    private class Setup(val deadline: TypeId, val due: PropertyId, val first: PageId, val second: PageId)

    private suspend fun deadlineSetup(laptop: Device, phone: Device): Setup {
        val deadline = TypeId.generate()
        val due = PropertyId.generate()
        val first = PageId.generate()
        val second = PageId.generate()
        laptop.store.commit(
            Change.PageCreate(first, null, FractionalIndex("a0"), "First"),
            Change.PageCreate(second, null, FractionalIndex("a1"), "Second"),
            Change.TypeCreate(deadline, "Deadline"),
            Change.PropertyCreate(due, deadline, "due", ValueType.Text, position = FractionalIndex("a0")),
            Change.PageAddType(first, deadline),
            Change.ValueSet(first, byId(due), PropertyValue.Text("Friday")),
        )
        converge(laptop, phone)
        return Setup(deadline, due, first, second)
    }

    @Test
    fun aTypeDeletedWhileAnotherDeviceAddsItLosesNothingInEitherOrder() = runBlocking<Unit> {
        for (deletionFirst in listOf(false, true)) {
            val laptop = Device("laptop-$deletionFirst")
            val phone = Device("phone-$deletionFirst")
            val setup = deadlineSetup(laptop, phone)
            // Offline: the laptop deletes Deadline (keeping values); the phone adds it to the second page and edits.
            val registry = laptop.store.loadTypeRegistry()
            laptop.store.commit(*planDeleteType(setup.deadline, OrphanedValues.Keep, dependentProperties(registry, setup.deadline)).toTypedArray())
            phone.store.commit(*planAddType(setup.second, setup.deadline, phone.store.loadTypeRegistry(), phone.rows(setup.second)).toTypedArray())
            phone.store.commit(Change.ValueSet(setup.second, byId(setup.due), PropertyValue.Text("Monday")))
            phone.store.commit(Change.ValueSet(setup.first, byId(setup.due), PropertyValue.Text("Saturday")))

            if (deletionFirst) laptop.syncOnce() else phone.syncOnce()
            converge(laptop, phone)

            val texts = listOf(setup.first, setup.second).flatMap { pageId ->
                laptop.rows(pageId).filter { !it.deleted }.mapNotNull { (it.value as? PropertyValue.Text)?.text }
            }.toSet()
            assertTrue(texts.containsAll(setOf("Monday", "Saturday")), "deletionFirst=$deletionFirst: $texts")
            val properties = laptop.store.loadPageProperties(setup.second)
            assertTrue(properties.completeness.isEmpty(), "no warnings from a deleted type")
            assertTrue(properties.entries.all { it.isAdHoc }, "everything shows as the page's own")
        }
    }

    @Test
    fun reattachingAfterAConcurrentEditKeepsTheEditAndIsReported() = runBlocking<Unit> {
        val laptop = Device("laptop")
        val phone = Device("phone")
        val setup = deadlineSetup(laptop, phone)
        // Offline: the laptop removes Deadline from the page keeping its values; the phone edits the value.
        val laptopRegistry = laptop.store.loadTypeRegistry()
        laptop.store.commit(
            *planRemoveType(setup.first, setup.deadline, OrphanedValues.Keep, laptopRegistry, laptop.store.loadAllMemberships(), laptop.rows(setup.first)).toTypedArray(),
        )
        phone.store.commit(Change.ValueSet(setup.first, byId(setup.due), PropertyValue.Text("Sunday")))
        converge(laptop, phone)
        assertEquals(PropertyValue.Text("Sunday"), laptop.live(setup.first, byId(setup.due)), "kept, detached")

        // The laptop adds the type back: re-attached automatically, and reported for the snackbar.
        val report = previewAddType(setup.first, setup.deadline, laptop.store.loadTypeRegistry(), laptop.store.loadAllMemberships(), laptop.rows(setup.first))
        assertEquals(listOf(setup.due), report.reattached.map { it.property.id })
        laptop.store.commit(*planAddType(setup.first, setup.deadline, laptop.store.loadTypeRegistry(), laptop.rows(setup.first)).toTypedArray())
        converge(laptop, phone)
        assertTrue(phone.store.loadPageProperties(setup.first).isComplete)
    }

    @Test
    fun retypingASharedPropertyWhileTheOtherDeviceEditsItLosesNothing() = runBlocking<Unit> {
        for (retypeFirst in listOf(false, true)) {
            val laptop = Device("laptop-$retypeFirst")
            val phone = Device("phone-$retypeFirst")
            val book = TypeId.generate()
            val task = TypeId.generate()
            val bookDue = PropertyId.generate()
            val pageId = PageId.generate()
            val textSlot = ValuePath.of(PathSegment.Shared("due", ValueType.Text.shareKey))
            val dateSlot = ValuePath.of(PathSegment.Shared("due", ValueType.Date.shareKey))
            laptop.store.commit(
                Change.PageCreate(pageId, null, FractionalIndex("a0"), "Both"),
                Change.TypeCreate(book, "Book"),
                Change.TypeCreate(task, "Task"),
                Change.PropertyCreate(bookDue, book, "due", ValueType.Text, shareable = true, position = FractionalIndex("a0")),
                Change.PropertyCreate(PropertyId.generate(), task, "due", ValueType.Text, shareable = true, position = FractionalIndex("a0")),
                Change.PageAddType(pageId, book),
                Change.PageAddType(pageId, task),
                Change.ValueSet(pageId, textSlot, PropertyValue.Text("2026-03-01")),
            )
            converge(laptop, phone)
            val plan = laptop.store.writer.inTransaction { view, _ -> planRetype(view, bookDue, ValueType.Date) }
            laptop.store.commit(*plan.changes.toTypedArray())
            val base = phone.store.stateView.value(pageId, textSlot)!!.version
            phone.store.commit(Change.ValueSet(pageId, textSlot, PropertyValue.Text("2026-04-01"), baseVersion = base))

            if (retypeFirst) laptop.syncOnce() else phone.syncOnce()
            converge(laptop, phone)
            assertEquals(PropertyValue.Text("2026-04-01"), laptop.live(pageId, textSlot), "Task keeps the edit")
            val bookValue = laptop.live(pageId, dateSlot)
            val expected = if (retypeFirst) PropertyValue.Date("2026-03-01") else PropertyValue.Date("2026-04-01")
            assertEquals(expected, bookValue, "Book has its converted copy (retypeFirst=$retypeFirst)")
        }
    }

    /**
     * Proposal 30: the laptop renames Book's shared `due` to `deadline` while the phone, offline, edits `due` and sets a
     * preview choice on it. Edit first: the rename carries the edit and the choice along (copied on the page where Task
     * still reads `due`). Rename first: the edit lands on the old key, Task's value or a detached own value. Never lost.
     */
    @Test
    fun aSharedValueEditedWhileItsPropertyIsRenamedIsCarriedOrKeptInEitherOrder() = runBlocking<Unit> {
        for (renameFirst in listOf(false, true)) {
            val laptop = Device("laptop-rename-$renameFirst")
            val phone = Device("phone-rename-$renameFirst")
            val book = TypeId.generate()
            val task = TypeId.generate()
            val bookDue = PropertyId.generate()
            val both = PageId.generate()
            val bookOnly = PageId.generate()
            val oldSlot = ValuePath.of(PathSegment.Shared("due", ValueType.Text.shareKey))
            val newSlot = ValuePath.of(PathSegment.Shared("deadline", ValueType.Text.shareKey))
            laptop.store.commit(
                Change.PageCreate(both, null, FractionalIndex("a0"), "Both"),
                Change.PageCreate(bookOnly, null, FractionalIndex("a1"), "Book only"),
                Change.TypeCreate(book, "Book"),
                Change.TypeCreate(task, "Task"),
                Change.PropertyCreate(bookDue, book, "due", ValueType.Text, shareable = true, position = FractionalIndex("a0")),
                Change.PropertyCreate(PropertyId.generate(), task, "due", ValueType.Text, shareable = true, position = FractionalIndex("a0")),
                Change.PageAddType(both, book),
                Change.PageAddType(both, task),
                Change.PageAddType(bookOnly, book),
                Change.ValueSet(both, oldSlot, PropertyValue.Text("old both")),
                Change.ValueSet(bookOnly, oldSlot, PropertyValue.Text("old book")),
            )
            converge(laptop, phone)
            laptop.store.commit(*planRenameProperty(bookDue, "deadline").toTypedArray())
            for (pageId in listOf(both, bookOnly)) {
                val base = phone.store.stateView.value(pageId, oldSlot)!!.version
                phone.store.commit(Change.ValueSet(pageId, oldSlot, PropertyValue.Text("new"), baseVersion = base))
            }
            phone.store.commit(Change.PageSetPreview(bookOnly, oldSlot, show = true))

            if (renameFirst) laptop.syncOnce() else phone.syncOnce()
            converge(laptop, phone)

            val newText = PropertyValue.Text("new")
            assertEquals(newText, laptop.live(both, oldSlot), "Task keeps the edit (renameFirst=$renameFirst)")
            for (pageId in listOf(both, bookOnly)) {
                assertTrue(laptop.rows(pageId).any { !it.deleted && it.value == newText }, "the edit is never lost (renameFirst=$renameFirst)")
            }
            val preview = laptop.store.stateView.previewOverride(bookOnly, if (renameFirst) oldSlot else newSlot)?.show
            assertEquals(true, preview, "the preview choice is kept (renameFirst=$renameFirst)")
            if (renameFirst) {
                assertEquals(PropertyValue.Text("old both"), laptop.live(both, newSlot), "Book has its copy")
                assertEquals(PropertyValue.Text("old book"), laptop.live(bookOnly, newSlot))
                val detached = laptop.store.loadPageProperties(bookOnly).entries.single { it.isAdHoc }
                assertEquals(newText, detached.row?.value, "the late edit is the page's own, not lost")
            } else {
                assertEquals(newText, laptop.live(both, newSlot), "the rename copied the edit")
                assertEquals(newText, laptop.live(bookOnly, newSlot), "the rename moved the edit")
                assertEquals(null, laptop.live(bookOnly, oldSlot))
                assertTrue(laptop.store.loadPageProperties(bookOnly).entries.none { it.isAdHoc })
            }
        }
    }

    /**
     * A subproperty added on one device while the other deletes its Group parent or retypes it away from Group
     * (docs/properties.md §1.8, §4.3), in both server orders. A deleted parent is accepted (the trash never rejects):
     * the subproperty is dormant and its value kept, and restoring the parent brings both back. A parent that is not a
     * group when the creation applies rejects it (malformed, kept in the device's rejected operations, like an
     * embedding cycle); created first, it becomes dormant with the retype, its value kept inside the old group.
     */
    @Test
    fun aSubpropertyAddedWhileItsParentIsDeletedOrRetypedIsKeptOrVisiblyRejected() = runBlocking<Unit> {
        for (scenario in listOf("delete, then add", "add, then delete", "retype, then add", "add, then retype")) {
            val tag = scenario.replace(", ", "-").replace(" ", "")
            val laptop = Device("laptop-$tag")
            val phone = Device("phone-$tag")
            val book = TypeId.generate()
            val ka = PropertyId.generate()
            val num = PropertyId.generate()
            val pageId = PageId.generate()
            val kaPath = byId(ka)
            val numPath = kaPath.child(PathSegment.Property(num))
            laptop.store.commit(
                Change.PageCreate(pageId, null, FractionalIndex("a0"), "Book"),
                Change.TypeCreate(book, "Book"),
                Change.PropertyCreate(ka, book, "ka", ValueType.Group, position = FractionalIndex("a0")),
                Change.PageAddType(pageId, book),
                Change.ValueSet(pageId, kaPath, PropertyValue.Group),
            )
            converge(laptop, phone)

            // Offline: the laptop deletes or retypes ka; the phone adds ka.num with a value.
            if (scenario.contains("delete")) {
                laptop.store.commit(Change.PropertyDelete(ka))
            } else {
                val plan = laptop.store.writer.inTransaction { view, _ -> planRetype(view, ka, ValueType.Text) }
                assertEquals(listOf(kaPath), plan.preview.fails.map { it.path }, "$scenario: the group doesn't convert")
                laptop.store.commit(*plan.changes.toTypedArray())
            }
            phone.store.commit(
                Change.PropertyCreateChild(num, ka, "num", ValueType.Text, position = FractionalIndex("a0")),
                Change.ValueSet(pageId, numPath, PropertyValue.Text("17")),
            )
            if (scenario.startsWith("add")) phone.syncOnce() else laptop.syncOnce()
            converge(laptop, phone)

            val registry = laptop.store.loadTypeRegistry()
            when (scenario) {
                "retype, then add" -> {
                    assertEquals(1, phone.store.syncStorage.rejectedOperations().size, "$scenario: rejected, kept on the phone")
                    assertEquals(null, registry.property(num))
                    assertEquals(null, laptop.live(pageId, numPath))
                }
                else -> {
                    assertEquals(ka, registry.property(num)!!.parentId, scenario)
                    assertTrue(!registry.isApplying(num), "$scenario: dormant")
                    assertEquals(PropertyValue.Text("17"), laptop.live(pageId, numPath), "$scenario: the value is kept")
                    val properties = laptop.store.loadPageProperties(pageId)
                    if (scenario.contains("delete")) {
                        val kept = properties.entries.single { it.path == kaPath }
                        assertEquals(ka, kept.detachedFrom?.id, "$scenario: the group shows as the page's own")
                        assertEquals(num, kept.children.single().detachedFrom?.id, "$scenario: and its field too")
                        laptop.store.commit(Change.PropertyRestore(ka))
                        converge(laptop, phone)
                        assertTrue(phone.store.loadTypeRegistry().isApplying(num), "$scenario: back with its parent")
                        assertTrue(phone.store.loadPageProperties(pageId).isComplete)
                    } else {
                        assertEquals(1, properties.completeness.getValue(book).issues.size, "$scenario: only the group's mismatch")
                    }
                }
            }
        }
    }

    /**
     * The sync conflict of VISION.md §3 ("Groups are containers"): the phone adds ka.num (filling "?") while the laptop
     * changes ka to Text and a page gets a Text value. Retype first: the phone's operation is rejected; the app
     * classifies it ([classifyRejection]) and either discards it or makes ka a Group again ([planRegroup], moving the
     * page's new value into "code"). Add first: accepted, num dormant after the retype; converting ka back to Group the
     * same way ends in the same shape. Every order converges and loses nothing.
     */
    @Test
    fun aSubpropertyAddedWhileItsParentBecomesTextIsRejectedAndCanBeRegrouped() = runBlocking<Unit> {
        for (scenario in listOf("retype, then add: regroup", "retype, then add: discard", "add, then retype")) {
            val tag = scenario.replace(Regex("[^a-z]"), "")
            val laptop = Device("laptop-$tag")
            val phone = Device("phone-$tag")
            val book = TypeId.generate()
            val ka = PropertyId.generate()
            val num = PropertyId.generate()
            val code = PropertyId.generate()
            val grouped = PageId.generate()
            val texted = PageId.generate()
            val kaPath = byId(ka)
            laptop.store.commit(
                Change.PageCreate(grouped, null, FractionalIndex("a0"), "Grouped"),
                Change.PageCreate(texted, null, FractionalIndex("a1"), "Texted"),
                Change.TypeCreate(book, "Book"),
                Change.PropertyCreate(ka, book, "ka", ValueType.Group, position = FractionalIndex("a0")),
                Change.PageAddType(grouped, book),
                Change.PageAddType(texted, book),
                Change.ValueSet(grouped, kaPath, PropertyValue.Group),
            )
            converge(laptop, phone)

            // Offline: the phone adds ka.num; the laptop retypes ka to Text and gives a page a Text value.
            val create = Change.PropertyCreateChild(num, ka, "num", ValueType.Text, position = FractionalIndex("a0"))
            phone.store.commit(*planAddSubproperty(create, ExistingInstances.SetValue(PropertyValue.Text("?"))).toTypedArray())
            val retype = laptop.store.writer.inTransaction { view, _ -> planRetype(view, ka, ValueType.Text) }
            laptop.store.commit(*retype.changes.toTypedArray())
            laptop.store.commit(Change.ValueSet(texted, kaPath, PropertyValue.Text("K-9")))
            if (scenario.startsWith("add")) phone.syncOnce() else laptop.syncOnce()
            converge(laptop, phone)

            val toGroup = ToGroupValues.MoveIntoSubproperty(code, "code")
            if (scenario.startsWith("retype")) {
                val rejected = phone.store.syncStorage.rejectedOperations().single()
                val cause = assertIs<RejectionCause.RejectedSubproperty>(
                    classifyRejection(rejected.operation, rejected.reason, rejected.detail, phone.store.loadTypeRegistry()),
                    scenario,
                )
                assertEquals(ka, cause.parentId)
                assertEquals("ka", cause.parentName)
                assertEquals(ValueType.Text, cause.parentValueType)
                assertEquals(null, phone.store.loadTypeRegistry().property(num), "$scenario: nothing of it was applied")
                if (scenario.endsWith("discard")) {
                    assertTrue(phone.store.syncStorage.discardRejected(rejected.operation.operationId))
                    assertTrue(phone.store.syncStorage.rejectedOperations().isEmpty())
                    converge(laptop, phone)
                    assertEquals(ValueType.Text, laptop.store.loadTypeRegistry().property(ka)!!.valueType)
                    assertEquals(PropertyValue.Text("K-9"), laptop.live(texted, kaPath), "$scenario: nothing else changes")
                    continue
                }
                val regroup = phone.store.writer.inTransaction { view, _ -> planRegroup(view, cause, toGroup) }
                phone.store.commit(*regroup.toTypedArray())
                phone.store.syncStorage.discardRejected(rejected.operation.operationId)
            } else {
                assertTrue(phone.store.syncStorage.rejectedOperations().isEmpty(), scenario)
                assertTrue(!laptop.store.loadTypeRegistry().isApplying(num), "$scenario: dormant after the retype")
                val back = laptop.store.writer.inTransaction { view, _ -> planRetype(view, ka, ValueType.Group, toGroup) }
                assertEquals(listOf(texted), back.toGroup!!.values.map { it.pageId }, "$scenario: the dialog lists the new value")
                laptop.store.commit(*back.changes.toTypedArray())
            }
            converge(laptop, phone)

            // The same shape in every order: ka is a Group with code and num, the Text value moved into code.
            val registry = phone.store.loadTypeRegistry()
            assertEquals(ValueType.Group, registry.property(ka)!!.valueType, scenario)
            assertEquals(setOf(code, num), registry.liveChildren(ka).map { it.id }.toSet(), scenario)
            assertEquals(PropertyValue.Group, laptop.live(texted, kaPath), scenario)
            assertEquals(PropertyValue.Text("K-9"), laptop.live(texted, kaPath.child(PathSegment.Property(code))), scenario)
            assertEquals(PropertyValue.Text("?"), laptop.live(grouped, kaPath.child(PathSegment.Property(num))), scenario)
            assertTrue(phone.store.syncStorage.rejectedOperations().isEmpty(), scenario)
        }
    }

    @Test
    fun oldKindWritesRacingAConversionToGroupEndUpInTheSubpropertyInEitherOrder() = runBlocking<Unit> {
        for (conversionFirst in listOf(true, false)) {
            val tag = if (conversionFirst) "conversionfirst" else "writesfirst"
            val laptop = Device("laptop-$tag")
            val phone = Device("phone-$tag")
            val book = TypeId.generate()
            val ka = PropertyId.generate()
            val num = PropertyId.generate()
            val edited = PageId.generate()
            val fresh = PageId.generate()
            val kaPath = byId(ka)
            val numPath = kaPath.child(PathSegment.Property(num))
            laptop.store.commit(
                Change.PageCreate(edited, null, FractionalIndex("a0"), "Edited"),
                Change.PageCreate(fresh, null, FractionalIndex("a1"), "Fresh"),
                Change.TypeCreate(book, "Book"),
                Change.PropertyCreate(ka, book, "ka", ValueType.Text, position = FractionalIndex("a0")),
                Change.PageAddType(edited, book),
                Change.PageAddType(fresh, book),
                Change.ValueSet(edited, kaPath, PropertyValue.Text("A-1")),
            )
            converge(laptop, phone)

            // Offline: the laptop converts ka to Group, moving the values into num; the phone, still seeing Text, edits
            // one page's ka and gives the other page one.
            val convert = laptop.store.writer.inTransaction { view, _ ->
                planRetype(view, ka, ValueType.Group, ToGroupValues.MoveIntoSubproperty(num, "num"))
            }
            laptop.store.commit(*convert.changes.toTypedArray())
            val editedVersion = phone.store.stateView.value(edited, kaPath)!!.version
            phone.store.commit(Change.ValueSet(edited, kaPath, PropertyValue.Text("A-2"), baseVersion = editedVersion))
            phone.store.commit(Change.ValueSet(fresh, kaPath, PropertyValue.Text("B-1")))
            if (conversionFirst) laptop.syncOnce() else phone.syncOnce()
            converge(laptop, phone)

            // Either way: ka is the group on both pages, the phone's values are in num, no page is incomplete.
            for (device in listOf(laptop, phone)) {
                assertEquals(ValueType.Group, device.store.loadTypeRegistry().property(ka)!!.valueType, tag)
                assertEquals(PropertyValue.Group, device.live(edited, kaPath), tag)
                assertEquals(PropertyValue.Group, device.live(fresh, kaPath), tag)
                assertEquals(PropertyValue.Text("A-2"), device.live(edited, numPath), tag)
                assertEquals(PropertyValue.Text("B-1"), device.live(fresh, numPath), tag)
                for (pageId in listOf(edited, fresh)) {
                    assertTrue(device.store.loadPageProperties(pageId).completeness.getValue(book).issues.isEmpty(), tag)
                }
                assertTrue(device.store.syncStorage.rejectedOperations().isEmpty(), tag)
                assertTrue(device.rows(edited).none { (it.value as? PropertyValue.Text)?.text == "A-1" && !it.deleted }, "$tag: no conflict copy")
            }
        }
    }

    @Test
    fun tagsAddedOnTwoDevicesConvergeAndShowOnce() = runBlocking<Unit> {
        val laptop = Device("laptop")
        val phone = Device("phone")
        val setup = deadlineSetup(laptop, phone)
        laptop.store.commit(*planSetTags(setup.first, listOf("sea", "war"), laptop.rows(setup.first)) { ElementId.generate() }.toTypedArray())
        phone.store.commit(*planSetTags(setup.first, listOf("Sea", "peace"), phone.rows(setup.first)) { ElementId.generate() }.toTypedArray())
        converge(laptop, phone)
        val tags = phone.store.loadPageProperties(setup.first).tags
        assertEquals(setOf("sea", "war", "peace"), tags.map { it.lowercase() }.toSet())
        assertEquals(3, tags.size)
        assertEquals(tags, laptop.store.loadPageProperties(setup.first).tags)
    }
}
