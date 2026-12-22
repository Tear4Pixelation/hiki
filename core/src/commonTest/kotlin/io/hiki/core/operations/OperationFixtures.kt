package io.hiki.core.operations

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.OperationId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.ordering.FractionalIndex
import kotlin.time.Instant

/** Deterministic ids and envelopes for operation tests. */
class OperationFixtures(val deviceId: DeviceId = DeviceId(uuid(0xD1))) {
    private var nextId = 1L
    private var nextDeviceSequence = 1L

    fun pageId(): PageId = PageId(uuid(nextId++))
    fun blockId(): BlockId = BlockId(uuid(nextId++))
    fun operationId(): OperationId = OperationId(uuid(nextId++))

    fun operation(vararg changes: Change): Operation = operation(changes.toList())

    fun operation(changes: List<Change>, device: DeviceId = deviceId): Operation = Operation(
        operationId = operationId(),
        deviceId = device,
        deviceSequence = nextDeviceSequence++,
        createdAt = CREATED_AT,
        changes = changes,
    )

    companion object {
        val CREATED_AT: Instant = Instant.parse("2026-11-13T10:00:00Z")
        val RECEIVED_AT: Instant = Instant.parse("2026-11-13T10:00:05Z")

        /** A valid lowercase UUID whose last group is [number]. */
        fun uuid(number: Long): String = "00000000-0000-7000-8000-" + number.toString(16).padStart(12, '0')

        fun position(key: String): FractionalIndex = FractionalIndex(key)

        fun page(id: PageId, parentId: PageId? = null, key: String = "a0", title: String = "Page", deleted: Boolean = false) =
            Page(id, parentId, FractionalIndex(key), title, deleted)

        fun block(id: BlockId, pageId: PageId, key: String = "a0", text: String = "text") =
            Block(id, pageId, FractionalIndex(key), text)
    }
}
