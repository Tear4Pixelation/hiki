package io.hiki.core.text

import io.hiki.core.model.DeviceId
import io.hiki.core.text.BlockTextConvergenceTest.Companion.randomText
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TextCodecTest {
    private val devices = listOf(DeviceId("alice"), DeviceId("bob"), DeviceId("carol"))

    /** A state with several replicas, tombstones, split runs and non-ASCII text. */
    private fun randomState(random: Random): Pair<BlockText, List<TextDelta>> {
        val state = BlockText.seed(randomText(random, random.nextInt(8)) + "é😀", random.nextLong(0, 100))
        val deltas = ArrayList<TextDelta>()
        repeat(random.nextInt(40)) {
            val device = devices.random(random)
            deltas += if (state.length > 0 && random.nextInt(3) == 0) {
                val index = random.nextInt(state.length)
                state.delete(index, 1 + random.nextInt(minOf(3, state.length - index)))
            } else {
                state.insert(device, random.nextInt(state.length + 1), randomText(random, 1 + random.nextInt(4)))
            }
        }
        return state to deltas
    }

    @Test
    fun stateRoundTrips() {
        for (seed in 0 until 200) {
            val (state, _) = randomState(Random(seed))
            val bytes = TextCodec.encode(state)
            val decoded = assertIs<TextDecodeResult.Ok<BlockText>>(TextCodec.decode(bytes)).value
            assertEquals(state.text, decoded.text)
            assertEquals(state.seedVersion, decoded.seedVersion)
            assertContentEquals(bytes, TextCodec.encode(decoded))
            val viaBase64 = TextCodec.decodeBase64(TextCodec.encodeBase64(state)).valueOrNull()
            assertEquals(state.text, viaBase64?.text)
            // The decoded state keeps editing like the original.
            val edit = state.copy().insert(devices[0], 0, "z")
            assertTrue(decoded.applyDelta(edit) is TextDeltaResult.Applied)
            assertEquals("z" + state.text, decoded.text)
        }
    }

    @Test
    fun deltaRoundTrips() {
        for (seed in 0 until 100) {
            val (_, deltas) = randomState(Random(seed))
            for (delta in deltas) {
                assertEquals(delta, TextCodec.decodeDelta(TextCodec.encodeDelta(delta)).valueOrNull())
                assertEquals(delta, TextCodec.decodeDeltaBase64(TextCodec.encodeDeltaBase64(delta)).valueOrNull())
            }
        }
        val unseeded = TextDelta(null, deletes = listOf(TextDeleteRange(devices[1], 1L shl 40, 3)))
        assertEquals(unseeded, TextCodec.decodeDelta(TextCodec.encodeDelta(unseeded)).valueOrNull())
    }

    @Test
    fun decoderSurvivesRandomAndMutatedBytes() {
        for (seed in 0 until 300) {
            val random = Random(seed)
            val (state, deltas) = randomState(random)
            val validState = TextCodec.encode(state)
            val validDelta = TextCodec.encodeDelta(deltas.firstOrNull() ?: TextDelta(1))
            repeat(30) {
                for (valid in listOf(validState, validDelta)) {
                    val input = when (random.nextInt(4)) {
                        0 -> random.nextBytes(random.nextInt(64))
                        1 -> valid.copyOf(random.nextInt(valid.size + 1))
                        2 -> valid.copyOf().also { bytes ->
                            repeat(1 + random.nextInt(3)) {
                                if (bytes.isNotEmpty()) bytes[random.nextInt(bytes.size)] = random.nextInt(256).toByte()
                            }
                        }
                        else -> {
                            val position = random.nextInt(valid.size + 1)
                            valid.copyOfRange(0, position) + random.nextBytes(1 + random.nextInt(4)) +
                                valid.copyOfRange(position, valid.size)
                        }
                    }
                    exercise(input, random)
                }
            }
        }
    }

    /** Decoding must never throw; whatever decodes must be usable without throwing. */
    private fun exercise(input: ByteArray, random: Random) {
        val decodedState = TextCodec.decode(input).valueOrNull()
        if (decodedState != null) {
            val text = decodedState.text
            assertEquals(text.length, decodedState.length)
            assertContentEquals(TextCodec.encode(decodedState), TextCodec.encode(TextCodec.decode(TextCodec.encode(decodedState)).valueOrNull()!!))
            decodedState.insert(DeviceId("fuzz"), random.nextInt(decodedState.length + 1), "q")
            if (decodedState.length > 1) decodedState.delete(0, 1)
        }
        val decodedDelta = TextCodec.decodeDelta(input).valueOrNull()
        if (decodedDelta != null) {
            val target = BlockText.seed("abc", 1)
            target.applyDelta(decodedDelta) // Applied or Rejected; must not throw.
        }
    }

    @Test
    fun malformedInputsAreRejected() {
        val state = BlockText.seed("hello", 1)
        state.insert(devices[0], 5, "!")
        val bytes = TextCodec.encode(state)
        assertIs<TextDecodeResult.Malformed>(TextCodec.decode(ByteArray(0)))
        assertIs<TextDecodeResult.Malformed>(TextCodec.decode(bytes + byteArrayOf(0)), "trailing bytes")
        assertIs<TextDecodeResult.Malformed>(TextCodec.decode(bytes.copyOf(bytes.size - 1)), "truncated")
        assertIs<TextDecodeResult.Malformed>(TextCodec.decode(byteArrayOf(2) + bytes.copyOfRange(1, bytes.size)), "version")
        assertIs<TextDecodeResult.Malformed>(TextCodec.decode(bytes, TextCodec.Limits(maxBytes = 4)), "size limit")
        assertIs<TextDecodeResult.Malformed>(TextCodec.decode(bytes, TextCodec.Limits(maxVisibleLength = 3)), "text limit")
        assertIs<TextDecodeResult.Malformed>(TextCodec.decodeBase64("not base64!"))
        // A run count claiming far more runs than bytes left.
        assertIs<TextDecodeResult.Malformed>(TextCodec.decode(byteArrayOf(1, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 0x7F)))
        // Non-minimal varint (seed version 0 as 0x80 0x00).
        assertIs<TextDecodeResult.Malformed>(TextCodec.decode(byteArrayOf(1, 0x80.toByte(), 0, 0, 0)))
        // Too many replicas.
        val manyReplicas = BlockText.seed("", 0)
        for (i in 0 until 20) manyReplicas.insert(DeviceId("device-$i"), 0, "x")
        assertIs<TextDecodeResult.Malformed>(TextCodec.decode(TextCodec.encode(manyReplicas), TextCodec.Limits(maxReplicas = 10)))
    }

    @Test
    fun encodingIsCanonicalAcrossHistories() {
        // Same characters, different run boundaries in memory (split by a later-deleted insert).
        val split = BlockText.seed("abcdef", 2)
        split.delete(3, 1)
        val direct = BlockText.seed("abcdef", 2)
        direct.delete(3, 1)
        val inserted = split.insert(devices[0], 2, "X")
        split.undoInsert(inserted)
        direct.applyDelta(inserted)
        direct.undoInsert(inserted)
        assertContentEquals(TextCodec.encode(split), TextCodec.encode(direct))
    }
}
