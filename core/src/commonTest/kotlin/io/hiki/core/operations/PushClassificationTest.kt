package io.hiki.core.operations

import io.hiki.core.model.PageId
import kotlin.test.Test
import kotlin.test.assertEquals

/** The server's dedupe and per-device order rules (docs/operations.md §2, §6.1). */
class PushClassificationTest {
    private val fixtures = OperationFixtures()

    private fun operationAt(deviceSequence: Long): Operation =
        fixtures.operation(Change.PageRename(PageId(OperationFixtures.uuid(1)), "x")).copy(deviceSequence = deviceSequence)

    @Test
    fun knownOperationIdIsADuplicateWhateverItsSequence() {
        assertEquals(PushClassification.Duplicate(42), classifyPushedOperation(operationAt(7), 42, DeviceProgress(3)))
        assertEquals(PushClassification.Duplicate(42), classifyPushedOperation(operationAt(1), 42, null))
    }

    @Test
    fun nextSequenceIsNew() {
        assertEquals(PushClassification.New, classifyPushedOperation(operationAt(4), null, DeviceProgress(3)))
    }

    @Test
    fun firstContactMayStartAnywhere() {
        assertEquals(PushClassification.New, classifyPushedOperation(operationAt(1), null, null))
        assertEquals(PushClassification.New, classifyPushedOperation(operationAt(57), null, null))
    }

    @Test
    fun gapsAndReplaysOfUnknownIdsAreOutOfOrder() {
        assertEquals(PushClassification.OutOfOrder(4), classifyPushedOperation(operationAt(6), null, DeviceProgress(3)))
        assertEquals(PushClassification.OutOfOrder(4), classifyPushedOperation(operationAt(2), null, DeviceProgress(3, 1)))
    }

    @Test
    fun compactedSequencesAreDuplicatesWithoutASequence() {
        assertEquals(PushClassification.Duplicate(0), classifyPushedOperation(operationAt(2), null, DeviceProgress(9, 5)))
        assertEquals(PushClassification.Duplicate(0), classifyPushedOperation(operationAt(5), null, DeviceProgress(9, 5)))
    }
}
