package io.hiki.core.text

import io.hiki.core.model.DeviceId
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** Outcome of decoding untrusted bytes with [TextCodec]. */
sealed class TextDecodeResult<out T> {
    /** Decoded and validated. */
    data class Ok<T>(val value: T) : TextDecodeResult<T>()

    /** Rejected; [reason] is for logs only. */
    data class Malformed(val reason: String) : TextDecodeResult<Nothing>()

    /** The value, or null when malformed. */
    fun valueOrNull(): T? = (this as? Ok<T>)?.value
}

/**
 * Compact binary encoding of [BlockText] states and [TextDelta]s (docs/rtc.md §2.2), with base64 helpers for JSON.
 *
 * Numbers are unsigned LEB128 varints; strings are a varint length followed by one varint per UTF-16 code unit
 * (lossless for any Kotlin string, 1 byte per ASCII character).
 *
 * [encode] is canonical: replicas sorted by id, runs maximally merged, so two replicas holding the same characters
 * produce identical bytes.
 *
 * The decoders parse untrusted input: every length and count is bounded by [Limits] and by the bytes left, varints
 * must be minimal, indices and origins must refer to existing entries, nothing recurses, and any violation returns
 * [TextDecodeResult.Malformed] instead of throwing. A malformed input is rejected whole.
 */
object TextCodec {
    /** Format version written as the first byte of both encodings. */
    const val FORMAT_VERSION: Int = 1

    /** Bounds for the decoders (defaults are generous; docs/rtc.md §7's per-block limits are enforced by apply). */
    data class Limits(
        val maxBytes: Int = 16 * 1024 * 1024,
        val maxReplicas: Int = BlockText.MAX_REPLICAS,
        val maxReplicaIdLength: Int = 128,
        val maxVisibleLength: Int = 1_000_000,
        val maxTotalLength: Long = 100_000_000,
    )

    private const val FLAG_LEFT = 1
    private const val FLAG_RIGHT = 2
    private const val FLAG_DELETED = 4
    private const val FLAG_SEED = 1

    // ---------------------------------------------------------------- state

    /** Canonical bytes of [state]. */
    fun encode(state: BlockText): ByteArray {
        val runs = state.runs
        val used = BooleanArray(state.replicas.size)
        for (run in runs) used[run.replica] = true
        val sortedReplicas = state.replicas.indices.filter { used[it] }.sortedBy { state.replicas[it].value }
        val newIndex = IntArray(state.replicas.size) { -1 }
        for ((position, oldIndex) in sortedReplicas.withIndex()) newIndex[oldIndex] = position
        // Merge runs that continue each other (in-memory run boundaries depend on history).
        val merged = ArrayList<Run>()
        for (run in runs) {
            val last = merged.lastOrNull()
            if (last != null && last.canMergeWith(run)) {
                val content = last.content
                merged[merged.size - 1] = Run(
                    last.replica, last.clock, last.length + run.length, last.leftReplica, last.leftClock,
                    last.rightReplica, last.rightClock,
                    if (content == null) null else StringBuilder(content).append(run.content!!),
                )
            } else {
                merged.add(run)
            }
        }
        val writer = ByteWriter()
        writer.byte(FORMAT_VERSION)
        writer.varint(state.seedVersion)
        writer.varint(sortedReplicas.size.toLong())
        for (oldIndex in sortedReplicas) writer.string(state.replicas[oldIndex].value)
        writer.varint(merged.size.toLong())
        for (run in merged) {
            writer.varint(newIndex[run.replica].toLong())
            writer.varint(run.clock)
            writer.varint(run.length.toLong())
            var flags = 0
            if (run.leftReplica != BlockText.NONE) flags = flags or FLAG_LEFT
            if (run.rightReplica != BlockText.NONE) flags = flags or FLAG_RIGHT
            val content = run.content
            if (content == null) flags = flags or FLAG_DELETED
            writer.byte(flags)
            if (run.leftReplica != BlockText.NONE) {
                writer.varint(newIndex[run.leftReplica].toLong())
                writer.varint(run.leftClock)
            }
            if (run.rightReplica != BlockText.NONE) {
                writer.varint(newIndex[run.rightReplica].toLong())
                writer.varint(run.rightClock)
            }
            if (content != null) for (i in 0 until content.length) writer.varint(content[i].code.toLong())
        }
        return writer.toByteArray()
    }

    /** Decodes and fully validates a state from untrusted [bytes]. Never throws. */
    fun decode(bytes: ByteArray, limits: Limits = Limits()): TextDecodeResult<BlockText> =
        guarded { decodeState(bytes, limits) }

    /** [encode] as standard base64 (for JSON). */
    @OptIn(ExperimentalEncodingApi::class)
    fun encodeBase64(state: BlockText): String = Base64.encode(encode(state))

    /** [decode] from base64. Never throws. */
    fun decodeBase64(base64: String, limits: Limits = Limits()): TextDecodeResult<BlockText> =
        fromBase64(base64, limits)?.let { decode(it, limits) } ?: TextDecodeResult.Malformed("bad base64")

    private fun decodeState(bytes: ByteArray, limits: Limits): TextDecodeResult<BlockText> {
        if (bytes.size > limits.maxBytes) return TextDecodeResult.Malformed("state larger than ${limits.maxBytes} bytes")
        val reader = ByteReader(bytes)
        if (reader.byte() != FORMAT_VERSION) return TextDecodeResult.Malformed("unknown format version")
        val seedVersion = reader.varint()
        if (seedVersion > BlockText.MAX_SEED_VERSION) return TextDecodeResult.Malformed("seed version out of range")
        val replicaTable = readReplicaTable(reader, limits)
        val replicaCount = replicaTable.size
        val runCount = reader.count(minimumBytesEach = 4)
        val runs = ArrayList<Run>(runCount)
        var visibleLength = 0L
        var totalLength = 0L
        for (i in 0 until runCount) {
            val replica = reader.index(replicaCount)
            val clock = reader.varint()
            val length = reader.varint()
            if (length < 1 || length > Int.MAX_VALUE) reader.fail("run length out of range")
            if (clock > Long.MAX_VALUE - length) reader.fail("clock overflow")
            totalLength += length
            if (totalLength > limits.maxTotalLength) reader.fail("too many characters")
            val flags = reader.byte()
            if (flags and (FLAG_LEFT or FLAG_RIGHT or FLAG_DELETED).inv() != 0) reader.fail("unknown run flags")
            var leftReplica = BlockText.NONE
            var leftClock = 0L
            if (flags and FLAG_LEFT != 0) {
                leftReplica = reader.index(replicaCount)
                leftClock = reader.varint()
            }
            var rightReplica = BlockText.NONE
            var rightClock = 0L
            if (flags and FLAG_RIGHT != 0) {
                rightReplica = reader.index(replicaCount)
                rightClock = reader.varint()
            }
            var content: StringBuilder? = null
            if (flags and FLAG_DELETED == 0) {
                visibleLength += length
                if (visibleLength > limits.maxVisibleLength) reader.fail("visible text too long")
                if (length > reader.remaining) reader.fail("content past end")
                content = StringBuilder(length.toInt())
                for (unit in 0 until length.toInt()) content.append(reader.codeUnit())
            }
            runs.add(Run(replica, clock, length.toInt(), leftReplica, leftClock, rightReplica, rightClock, content))
        }
        if (reader.remaining != 0) reader.fail("trailing bytes")
        validateRuns(runs, replicaCount)?.let { return TextDecodeResult.Malformed(it) }
        val state = BlockText.empty(seedVersion, replicaTable)
        state.installRuns(runs)
        return TextDecodeResult.Ok(state)
    }

    /**
     * Semantic checks: ids unique, every origin exists, left origins lie before and right origins after their run.
     * Sorting per replica makes this O(R log R).
     */
    private fun validateRuns(runs: List<Run>, replicaCount: Int): String? {
        val byReplica = Array(replicaCount) { ArrayList<Int>() }
        for ((runIndex, run) in runs.withIndex()) byReplica[run.replica].add(runIndex)
        val sortedClocks = Array(replicaCount) { replica ->
            val indices = byReplica[replica]
            indices.sortBy { runs[it].clock }
            for (i in 1 until indices.size) {
                val previous = runs[indices[i - 1]]
                if (previous.clock + previous.length > runs[indices[i]].clock) return "duplicate character ids"
            }
            indices
        }

        fun positionOf(replica: Int, clock: Long): Long? {
            val indices = sortedClocks[replica]
            var low = 0
            var high = indices.size - 1
            while (low <= high) {
                val middle = (low + high) ushr 1
                val run = runs[indices[middle]]
                when {
                    clock < run.clock -> high = middle - 1
                    clock >= run.clock + run.length -> low = middle + 1
                    else -> return (indices[middle].toLong() shl 32) or (clock - run.clock)
                }
            }
            return null
        }
        for ((runIndex, run) in runs.withIndex()) {
            val start = runIndex.toLong() shl 32
            val end = start or (run.length - 1).toLong()
            if (run.leftReplica != BlockText.NONE) {
                val left = positionOf(run.leftReplica, run.leftClock) ?: return "unknown left origin"
                if (left >= start) return "left origin not before its run"
            }
            if (run.rightReplica != BlockText.NONE) {
                val right = positionOf(run.rightReplica, run.rightClock) ?: return "unknown right origin"
                if (right <= end) return "right origin not after its run"
            }
        }
        return null
    }

    // ---------------------------------------------------------------- delta

    /** Compact bytes of [delta] (for the socket; JSON carries the delta as an object, docs/rtc.md §2.3). */
    fun encodeDelta(delta: TextDelta): ByteArray {
        val replicaNames = LinkedHashMap<String, Int>()
        fun indexOf(replica: DeviceId): Int = replicaNames.getOrPut(replica.value) { replicaNames.size }
        for (textInsert in delta.inserts) {
            indexOf(textInsert.id.replica)
            textInsert.originLeft?.let { indexOf(it.replica) }
            textInsert.originRight?.let { indexOf(it.replica) }
        }
        for (range in delta.deletes) indexOf(range.replica)
        val writer = ByteWriter()
        writer.byte(FORMAT_VERSION)
        val seed = delta.seed
        writer.byte(if (seed != null) FLAG_SEED else 0)
        if (seed != null) writer.varint(seed)
        writer.varint(replicaNames.size.toLong())
        for (name in replicaNames.keys) writer.string(name)
        writer.varint(delta.inserts.size.toLong())
        for (textInsert in delta.inserts) {
            writer.varint(replicaNames.getValue(textInsert.id.replica.value).toLong())
            writer.varint(textInsert.id.clock)
            val left = textInsert.originLeft
            val right = textInsert.originRight
            writer.byte((if (left != null) FLAG_LEFT else 0) or (if (right != null) FLAG_RIGHT else 0))
            if (left != null) {
                writer.varint(replicaNames.getValue(left.replica.value).toLong())
                writer.varint(left.clock)
            }
            if (right != null) {
                writer.varint(replicaNames.getValue(right.replica.value).toLong())
                writer.varint(right.clock)
            }
            writer.string(textInsert.text)
        }
        writer.varint(delta.deletes.size.toLong())
        for (range in delta.deletes) {
            writer.varint(replicaNames.getValue(range.replica.value).toLong())
            writer.varint(range.clock)
            writer.varint(range.length.toLong())
        }
        return writer.toByteArray()
    }

    /**
     * Decodes a delta from untrusted [bytes]. Checks structure only (lengths, indices, overflow); whether origins
     * exist is checked by [BlockText.applyDelta]. Never throws.
     */
    fun decodeDelta(bytes: ByteArray, limits: Limits = Limits()): TextDecodeResult<TextDelta> =
        guarded { decodeDeltaBytes(bytes, limits) }

    /** [encodeDelta] as standard base64. */
    @OptIn(ExperimentalEncodingApi::class)
    fun encodeDeltaBase64(delta: TextDelta): String = Base64.encode(encodeDelta(delta))

    /** [decodeDelta] from base64. Never throws. */
    fun decodeDeltaBase64(base64: String, limits: Limits = Limits()): TextDecodeResult<TextDelta> =
        fromBase64(base64, limits)?.let { decodeDelta(it, limits) } ?: TextDecodeResult.Malformed("bad base64")

    private fun decodeDeltaBytes(bytes: ByteArray, limits: Limits): TextDecodeResult<TextDelta> {
        if (bytes.size > limits.maxBytes) return TextDecodeResult.Malformed("delta larger than ${limits.maxBytes} bytes")
        val reader = ByteReader(bytes)
        if (reader.byte() != FORMAT_VERSION) return TextDecodeResult.Malformed("unknown format version")
        val deltaFlags = reader.byte()
        if (deltaFlags and FLAG_SEED.inv() != 0) reader.fail("unknown delta flags")
        val seed = if (deltaFlags and FLAG_SEED != 0) reader.varint() else null
        val replicaTable = readReplicaTable(reader, limits)
        val insertCount = reader.count(minimumBytesEach = 4)
        val inserts = ArrayList<TextInsert>(insertCount)
        var totalLength = 0L
        for (i in 0 until insertCount) {
            val id = CharId(replicaTable[reader.index(replicaTable.size)], reader.varint())
            val flags = reader.byte()
            if (flags and (FLAG_LEFT or FLAG_RIGHT).inv() != 0) reader.fail("unknown insert flags")
            val left = if (flags and FLAG_LEFT != 0) CharId(replicaTable[reader.index(replicaTable.size)], reader.varint()) else null
            val right = if (flags and FLAG_RIGHT != 0) CharId(replicaTable[reader.index(replicaTable.size)], reader.varint()) else null
            val text = reader.string(limits.maxVisibleLength)
            if (text.isEmpty()) reader.fail("empty insert")
            if (id.clock > Long.MAX_VALUE - text.length) reader.fail("clock overflow")
            totalLength += text.length
            if (totalLength > limits.maxVisibleLength) reader.fail("inserted text too long")
            inserts.add(TextInsert(id, left, right, text))
        }
        val deleteCount = reader.count(minimumBytesEach = 3)
        val deletes = ArrayList<TextDeleteRange>(deleteCount)
        for (i in 0 until deleteCount) {
            val replica = replicaTable[reader.index(replicaTable.size)]
            val clock = reader.varint()
            val length = reader.varint()
            if (length < 1 || length > Int.MAX_VALUE) reader.fail("delete length out of range")
            if (clock > Long.MAX_VALUE - length) reader.fail("clock overflow")
            deletes.add(TextDeleteRange(replica, clock, length.toInt()))
        }
        if (reader.remaining != 0) reader.fail("trailing bytes")
        return TextDecodeResult.Ok(TextDelta(seed, inserts, deletes))
    }

    // ---------------------------------------------------------------- shared

    private fun readReplicaTable(reader: ByteReader, limits: Limits): List<DeviceId> {
        val count = reader.count(minimumBytesEach = 2)
        if (count > limits.maxReplicas) reader.fail("too many replicas")
        val table = ArrayList<DeviceId>(count)
        val seen = HashSet<String>()
        for (i in 0 until count) {
            val name = reader.string(limits.maxReplicaIdLength)
            if (name.isEmpty()) reader.fail("empty replica id")
            if (!seen.add(name)) reader.fail("duplicate replica id")
            table.add(DeviceId(name))
        }
        return table
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun fromBase64(base64: String, limits: Limits): ByteArray? {
        if (base64.length.toLong() > limits.maxBytes.toLong() / 3 * 4 + 4) return null
        return try {
            Base64.decode(base64)
        } catch (exception: IllegalArgumentException) {
            null
        }
    }

    private inline fun <T> guarded(block: () -> TextDecodeResult<T>): TextDecodeResult<T> =
        try {
            block()
        } catch (malformed: MalformedInput) {
            TextDecodeResult.Malformed(malformed.reason)
        } catch (exception: Exception) {
            // A decoder bug must not escape to callers handling untrusted input.
            TextDecodeResult.Malformed("decoder error: $exception")
        }

    private class MalformedInput(val reason: String) : Exception(reason)

    private class ByteReader(private val bytes: ByteArray) {
        private var position = 0

        val remaining: Int get() = bytes.size - position

        fun fail(reason: String): Nothing = throw MalformedInput("$reason at byte $position")

        fun byte(): Int {
            if (position >= bytes.size) fail("unexpected end")
            return bytes[position++].toInt() and 0xFF
        }

        /** A minimal unsigned LEB128 varint of at most 63 bits. */
        fun varint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                val current = byte()
                if (shift == 63) fail("varint too long")
                result = result or ((current and 0x7F).toLong() shl shift)
                if (current and 0x80 == 0) {
                    if (current == 0 && shift > 0) fail("non-minimal varint")
                    return result
                }
                shift += 7
            }
        }

        /** A count whose entries take at least [minimumBytesEach] bytes, so it can't exceed what is left. */
        fun count(minimumBytesEach: Int): Int {
            val value = varint()
            if (value > remaining / minimumBytesEach) fail("count larger than input")
            return value.toInt()
        }

        fun index(size: Int): Int {
            val value = varint()
            if (value >= size) fail("index out of range")
            return value.toInt()
        }

        fun codeUnit(): Char {
            val value = varint()
            if (value > 0xFFFF) fail("code unit out of range")
            return value.toInt().toChar()
        }

        fun string(maxLength: Int): String {
            val length = varint()
            if (length > maxLength || length > remaining) fail("string too long")
            val builder = StringBuilder(length.toInt())
            for (i in 0 until length.toInt()) builder.append(codeUnit())
            return builder.toString()
        }
    }

    private class ByteWriter {
        private var buffer = ByteArray(64)
        private var size = 0

        fun byte(value: Int) {
            if (size == buffer.size) buffer = buffer.copyOf(buffer.size * 2)
            buffer[size++] = value.toByte()
        }

        fun varint(value: Long) {
            require(value >= 0) { "negative varint $value" }
            var remainingValue = value
            while (remainingValue >= 0x80) {
                byte(((remainingValue and 0x7F) or 0x80).toInt())
                remainingValue = remainingValue ushr 7
            }
            byte(remainingValue.toInt())
        }

        fun string(value: String) {
            varint(value.length.toLong())
            for (i in 0 until value.length) varint(value[i].code.toLong())
        }

        fun toByteArray(): ByteArray = buffer.copyOf(size)
    }
}
