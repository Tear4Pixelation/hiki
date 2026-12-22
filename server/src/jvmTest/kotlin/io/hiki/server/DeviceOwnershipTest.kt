package io.hiki.server

import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.RejectionReason
import io.hiki.core.sync.PushResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Security review S1: a device belongs to the principal that first pushed with it. Another principal who learned the
 * device id (from a live operation or a row's text replica) and pushes with it is refused without moving the device's
 * sequence, so the owner's next operations are still accepted in order; its feed shows nothing of the device.
 */
class DeviceOwnershipTest {
    private fun <Result> withService(body: suspend (SyncService) -> Result): Result = runBlocking {
        val dataDirectory = freshDataDirectory()
        SystemFileSystem.createDirectories(Path(dataDirectory))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val service = SyncService.open(openSqlDriver(dataDirectory, SERVER_DATABASE_FILE), scope, secret = newServerSecret())
        try {
            body(service)
        } finally {
            service.close()
            scope.cancel()
        }
    }

    @Test
    fun anotherPrincipalCantPushWithSomeoneElsesDevice() = withService { service ->
        val victim = TestDevice()
        val page = PageId.generate()
        assertEquals(listOf<PushResult>(PushResult.Accepted), service.push(listOf(victim.operation(createPage(page, "Notes")))))
        // A rejected operation of the owner's still binds and advances the device (its rejection is the owner's to read).
        val refusedForOwner = victim.operation(createBlock(BlockId.generate(), PageId.generate(), "nowhere"))
        assertTrue(service.push(listOf(refusedForOwner)).single() is PushResult.Rejected)

        // The attacker copies the device id and pushes far ahead of the owner's sequence, as an unrelated principal.
        val attacker = "u:attacker"
        val forged = (3L..102L).map { sequence ->
            val template = victim.operation(createBlock(BlockId.generate(), page, "forged $sequence"))
            victim.nextDeviceSequence--
            template.copy(deviceSequence = sequence)
        }
        val answers = service.push(forged, principalKey = attacker)
        assertTrue(answers.all { it == PushResult.Rejected(RejectionReason.Malformed, SyncService.FOREIGN_DEVICE) }, "$answers")
        // Resending the owner's own operation id as the attacker learns nothing either.
        assertEquals(
            listOf<PushResult>(PushResult.Rejected(RejectionReason.Malformed, SyncService.FOREIGN_DEVICE)),
            service.push(listOf(refusedForOwner), principalKey = attacker),
        )

        // The owner's next operation is accepted in order: the sequence didn't move.
        assertEquals(listOf<PushResult>(PushResult.Accepted), service.push(listOf(victim.operation(createBlock(BlockId.generate(), page, "mine")))))
        assertEquals(3L, service.feedOf(victim.deviceId).end.confirmedDeviceSequence)

        // The attacker's feed with the owner's device shows neither its sequence nor its rejections.
        val foreignFeed = service.feedOf(victim.deviceId, principalKey = attacker)
        assertEquals(0L, foreignFeed.end.confirmedDeviceSequence)
        assertTrue(foreignFeed.end.rejected.isEmpty(), "${foreignFeed.end.rejected}")

        // A fresh device of the attacker's own works as usual (bound to the attacker on its first push).
        val own = TestDevice()
        assertTrue(service.push(listOf(own.operation(createPage(PageId.generate(), "Mine"))), principalKey = attacker).single() !is PushResult.OutOfOrder)
        assertEquals(
            listOf<PushResult>(PushResult.Rejected(RejectionReason.Malformed, SyncService.FOREIGN_DEVICE)),
            service.push(listOf(own.operation(createPage(PageId.generate(), "Taken")))),
        )
    }
}
