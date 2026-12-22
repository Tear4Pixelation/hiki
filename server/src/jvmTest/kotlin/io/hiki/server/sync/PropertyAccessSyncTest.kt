package io.hiki.server.sync

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AccessState
import io.hiki.core.access.PropertyAccess
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.access.WorkspaceSettings
import io.hiki.core.access.isTags
import io.hiki.core.model.ElementId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.RejectionReason
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.ReservedProperties
import io.hiki.server.AccessCommandResult
import io.hiki.server.LOCAL_OWNER_PRINCIPAL
import io.hiki.server.LocalPrincipals
import io.hiki.server.PrincipalDirectory
import io.hiki.storage.SyncClient
import io.hiki.storage.SyncCycleOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Property access per share (docs/accounts.md A16, decided by the user 2026-11-21), end to end through the feed and the
 * writer: a Hidden guest receives the page, its type memberships and its tags but no value row and no preview override;
 * Read brings the values, Hidden again purges them; value writes without Edit and type changes by non-members are refused.
 */
class PropertyAccessSyncTest {
    private val position = FractionalIndex.nBetween(null, null, 1).single()
    private val guest = Subject.User(UserId("guest"))

    private class Fixture : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val directory: File = Files.createTempDirectory("hiki-property-access").toFile()
        private val local = LocalPrincipals()
        private val principals = object : PrincipalDirectory {
            override fun factsOf(principalKey: String, access: AccessState, settings: WorkspaceSettings) = local.factsOf(principalKey, access, settings)
        }
        val server = RestartableServer(File(directory, "server").apply { mkdirs() }, principals)
        private var deviceCount = 0

        inner class Device(principalKey: String) {
            val store = runBlocking { openClientStore(File(directory, "device-${deviceCount++}.db")) }
            val sync = SyncClient(store, InProcessTransport({ server.service }, principalKey = principalKey), scope)

            suspend fun synced() = assertIs<SyncCycleOutcome.Synced>(sync.syncOnce())
        }

        suspend fun command(command: AccessCommand) =
            assertEquals(AccessCommandResult.Applied, server.service.applyAccessCommand(LOCAL_OWNER_PRINCIPAL, command))

        override fun close() {
            server.close()
            scope.cancel()
            directory.deleteRecursively()
        }
    }

    /** The owner's page with a type, a typed value, an own value, tags and a preview override. */
    private suspend fun Fixture.sharedPage(owner: Fixture.Device): Triple<PageId, TypeId, PropertyId> {
        val page = PageId.generate()
        val book = TypeId.generate()
        val title = PropertyId.generate()
        val element = ElementId.generate()
        owner.store.commit(
            Change.PageCreate(page, null, position, "Budget"),
            Change.TypeCreate(book, "Book"),
            Change.PropertyCreate(title, book, "Price", ValueType.Text, position = position),
            Change.PageAddType(page, book),
            Change.ValueSet(page, ValuePath.of(PathSegment.Property(title)), PropertyValue.Text("secret price")),
            Change.ValueSet(page, ValuePath.of(PathSegment.Name("note")), PropertyValue.Text("secret note")),
            Change.ValueSet(page, ReservedProperties.TAGS_PATH, PropertyValue.ListValue),
            Change.ValueSet(page, ReservedProperties.TAGS_PATH.child(PathSegment.Element(element)), PropertyValue.Text("finance"), position = position),
            Change.PageSetPreview(page, ValuePath.of(PathSegment.Property(title)), true),
        )
        owner.synced()
        return Triple(page, book, title)
    }

    @Test
    fun aHiddenGuestGetsTypesAndTagsButNoValuesUntilRead() = runBlocking {
        withTimeout(60_000) {
            Fixture().use { fixture ->
                val owner = fixture.Device(LOCAL_OWNER_PRINCIPAL)
                val (page, book, _) = fixture.sharedPage(owner)
                fixture.command(AccessCommand.SetEntry(page, guest, AccessLevel.Edit, PropertyAccess.Hidden))

                val device = fixture.Device("u:guest")
                device.synced()
                val hidden = device.store.replicaState()
                assertTrue(hidden.pages.any { it.id == page })
                assertEquals(setOf(book), hidden.memberships.filter { !it.deleted }.map { it.typeId }.toSet(), "type memberships are visible")
                assertTrue(hidden.types.any { it.id == book }, "the type's definition (schema closure)")
                assertTrue(hidden.values.isNotEmpty() && hidden.values.all { it.path.isTags }, "only the tags: ${hidden.values}")
                assertTrue(hidden.values.any { it.value == PropertyValue.Text("finance") })
                assertTrue(hidden.previews.isEmpty(), "no preview overrides")

                fixture.command(AccessCommand.SetEntry(page, guest, AccessLevel.Edit, PropertyAccess.Read))
                device.synced()
                val read = device.store.replicaState()
                assertTrue(read.values.any { it.value == PropertyValue.Text("secret price") })
                assertTrue(read.values.any { it.value == PropertyValue.Text("secret note") })
                assertEquals(1, read.previews.size)

                fixture.command(AccessCommand.SetEntry(page, guest, AccessLevel.Edit, PropertyAccess.Hidden))
                device.synced()
                val again = device.store.replicaState()
                assertTrue(again.values.all { it.path.isTags } && again.values.isNotEmpty(), "values purged, tags kept: ${again.values}")
                assertTrue(again.previews.isEmpty())
                assertTrue(again.pages.any { it.id == page }, "the page itself stays")
            }
        }
    }

    @Test
    fun valueWritesNeedEditAndTypeChangesNeedWorkspaceAccess() = runBlocking {
        withTimeout(60_000) {
            Fixture().use { fixture ->
                val owner = fixture.Device(LOCAL_OWNER_PRINCIPAL)
                val (page, book, title) = fixture.sharedPage(owner)
                val other = TypeId.generate()
                owner.store.commit(Change.TypeCreate(other, "Vendor"))
                owner.synced()
                fixture.command(AccessCommand.SetEntry(page, guest, AccessLevel.Edit, PropertyAccess.Read))

                val device = fixture.Device("u:guest")
                device.synced()
                device.store.commit(Change.ValueSet(page, ValuePath.of(PathSegment.Property(title)), PropertyValue.Text("changed")))
                device.store.commit(Change.PageRemoveType(page, book))
                device.synced()
                device.synced()
                val rejected = device.store.syncStorage.rejectedOperations()
                assertEquals(listOf(RejectionReason.ReadOnly, RejectionReason.ReadOnly), rejected.map { it.reason })
                val server = fixture.server.service.replicaState()
                assertTrue(server.values.any { it.value == PropertyValue.Text("secret price") }, "the value is unchanged")
                assertTrue(server.memberships.any { it.typeId == book && !it.deleted }, "the type stays")

                // With Edit: values and tags may change, but still no types and no new own properties.
                for (operation in rejected) device.store.syncStorage.discardRejected(operation.operation.operationId)
                fixture.command(AccessCommand.SetEntry(page, guest, AccessLevel.Edit, PropertyAccess.Edit))
                device.synced()
                device.store.commit(Change.ValueSet(page, ValuePath.of(PathSegment.Property(title)), PropertyValue.Text("changed")))
                device.store.commit(Change.PageMoveType(page, book, null))
                device.store.commit(Change.ValueSet(page, ValuePath.of(PathSegment.Name("fresh")), PropertyValue.Text("own")))
                device.synced()
                device.synced()
                assertEquals(listOf(RejectionReason.ReadOnly, RejectionReason.ReadOnly), device.store.syncStorage.rejectedOperations().map { it.reason })
                val after = fixture.server.service.replicaState()
                assertTrue(after.values.any { it.value == PropertyValue.Text("changed") }, "the value write went through")
                assertTrue(after.memberships.none { it.typeId == other }, "no type changed")
                assertTrue(after.values.none { it.value == PropertyValue.Text("own") }, "no own property created")
            }
        }
    }
}
