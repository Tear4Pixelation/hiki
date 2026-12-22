package io.hiki.server.access

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.LinkId
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.access.WorkspaceRole
import io.hiki.core.model.DeviceId
import io.hiki.core.operations.Change
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.Operation
import io.hiki.core.sync.FeedLine
import io.hiki.core.sync.PushResult
import io.hiki.server.AccessCommandResult
import io.hiki.server.LOCAL_OWNER_PRINCIPAL
import io.hiki.server.LocalPrincipals
import io.hiki.server.SERVER_DATABASE_FILE
import io.hiki.server.SyncService
import io.hiki.server.FeedRequest
import io.hiki.server.TestDevice
import io.hiki.server.newServerSecret
import io.hiki.server.openSqlDriver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * A server for the M8.3 access tests: a [SyncService] on a temporary file with the local principal rules, where user
 * `signedIn` also holds the link `shared-link` (a signed-in link holder, A25). Every principal kind of the leak suite
 * (A35 suite 2) has a key here.
 */
internal class AccessTestServer(
    val directory: File = Files.createTempDirectory("hiki-access").toFile(),
    private val clock: kotlin.time.Clock = kotlin.time.Clock.System,
    internal val owner: TestDevice = TestDevice(),
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val secret = newServerSecret()
    var service: SyncService = open()
        private set

    private fun open(): SyncService = SyncService.open(
        openSqlDriver(directory.absolutePath, SERVER_DATABASE_FILE), scope, secret = secret, clock = clock,
        principals = LocalPrincipals { userId -> if (userId == UserId(SIGNED_IN_LINK_USER)) setOf(LinkId(SHARED_LINK)) else emptySet() },
    )

    /** Closes and reopens on the same file (the in-memory access state is rebuilt from the tables). */
    fun restart() {
        service.close()
        service = open()
    }


    /** Pushes [changes] as one operation of the owner's device; it must be accepted. */
    suspend fun ownerCommits(vararg changes: Change) {
        val result = service.push(listOf(owner.operation(*changes)), LOCAL_OWNER_PRINCIPAL).single()
        if (result != PushResult.Accepted) fail("owner's operation refused: $result ${changes.toList()}")
    }

    /** Applies [command] as the owner; it must take effect. */
    suspend fun grant(command: AccessCommand) {
        assertEquals(AccessCommandResult.Applied, service.applyAccessCommand(LOCAL_OWNER_PRINCIPAL, command), "$command")
    }

    suspend fun share(pageId: io.hiki.core.model.PageId, subject: Subject, level: AccessLevel?) =
        grant(AccessCommand.SetEntry(pageId, subject, level))

    override fun close() {
        closeKeepingFiles()
        directory.deleteRecursively()
    }

    /** Stops the service but keeps [directory], for a test that starts another server on the same data (A12's upgrade). */
    fun closeKeepingFiles() {
        service.close()
        scope.cancel()
    }

    companion object {
        const val SIGNED_IN_LINK_USER = "linkuser"
        const val SHARED_LINK = "shared-link"
    }
}

/** A device of one principal, reading its own feeds with its own cursor. */
internal class PrincipalDevice(private val server: AccessTestServer, val principalKey: String, val deviceId: DeviceId = DeviceId.generate()) {
    var cursor: String? = null
    internal val device = TestDevice(deviceId)

    /** Every byte of the last feeds, as received. */
    val received = StringBuilder()

    /** The ids of every row and scope this device was ever sent: the only ids a removal may name. */
    val heldIds = HashSet<String>()

    /** Removal lines that named something this device was never sent (each one is a leak of an id). */
    val unheldRemovals = ArrayList<String>()

    /**
     * Reads the next feed, keeps its cursor, returns its raw text **without the removal lines**: those are checked here
     * instead ([unheldRemovals]), since they legitimately name what the device held and no longer may see.
     */
    suspend fun feed(cursor: String? = this.cursor, keepCursor: Boolean = true, withRemovals: Boolean = true): String {
        val bytes = StringBuilder()
        server.service.streamFeed(FeedRequest(cursor, deviceId, principalKey)) { chunk -> bytes.append(chunk.decodeToString()) }
        val text = bytes.toString()
        received.append(text)
        val parsed = lines(text)
        for (line in parsed) {
            line.remove?.let { if (it.scope.id !in heldIds) unheldRemovals += it.toString() }
            line.removeRow?.let { if (it.entityId !in heldIds) unheldRemovals += it.toString() }
        }
        for (line in parsed) {
            line.row?.let { heldIds += it.entityId }
            line.level?.let { heldIds += it.scope.id }
        }
        if (keepCursor) this.cursor = parsed.last().end?.cursor ?: error("feed without end")
        if (withRemovals) return text
        return text.lineSequence().filterNot { it.startsWith("{\"remove\"") || it.startsWith("{\"removeRow\"") }.joinToString("\n")
    }

    suspend fun push(vararg changes: Change): PushResult {
        val result = server.service.push(listOf(device.operation(*changes)), principalKey).single()
        received.append(server.service.gateFor(principalKey).pushResponse(listOf(result)).text)
        return result
    }

    /** Pushes a raw operation (crafted ids) and records the answer bytes. */
    suspend fun pushOperation(operation: Operation): PushResult {
        val result = server.service.push(listOf(operation), principalKey).single()
        received.append(server.service.gateFor(principalKey).pushResponse(listOf(result)).text)
        return result
    }

    companion object {
        fun lines(text: String): List<FeedLine> =
            text.lineSequence().filter { it.isNotEmpty() }.map { HikiJson.client.decodeFromString(FeedLine.serializer(), it) }.toList()
    }
}

/**
 * Runs a test body with a bound: a hang (an await that never completes, a mutation that breaks a notification) fails
 * within [seconds] instead of blocking the build.
 */
fun timedTest(seconds: Int = 90, body: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) {
    kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(seconds * 1_000L) { body() } }
}

/** The principals of the leak suite (A35 suite 2) as principal keys of [AccessTestServer]. */
object LeakPrincipals {
    const val RESTRICTED_MEMBER = "u:restricted"
    const val GUEST_VIEW = "u:guestview"
    const val GUEST_EDIT = "u:guestedit"
    const val LINK_HOLDER = "l:anon-link"
    const val PASSWORD_LINK_HOLDER = "l:password-link"
    const val SIGNED_IN_LINK_HOLDER = "u:${AccessTestServer.SIGNED_IN_LINK_USER}"
    const val OTHER_ORGANIZATION_ADMIN = "u:other-org-admin"
    const val SERVER_ADMIN = "u:server-admin"

    val all: List<String> = listOf(
        RESTRICTED_MEMBER, GUEST_VIEW, GUEST_EDIT, LINK_HOLDER, PASSWORD_LINK_HOLDER, SIGNED_IN_LINK_HOLDER, OTHER_ORGANIZATION_ADMIN, SERVER_ADMIN,
    )

    fun user(key: String): Subject = Subject.User(UserId(key.removePrefix("u:")))
    fun link(key: String): Subject = Subject.Link(LinkId(key.removePrefix("l:")))
    val sharedLink: Subject = Subject.Link(LinkId(AccessTestServer.SHARED_LINK))

    /** The restricted member's membership (a Viewer whose baseline is capped on parts of the tree). */
    val restrictedMembership = AccessCommand.SetMember(UserId("restricted"), WorkspaceRole.Viewer)
}
