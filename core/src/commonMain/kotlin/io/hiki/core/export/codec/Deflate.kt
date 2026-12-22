package io.hiki.core.export.codec

/**
 * A small DEFLATE compressor (RFC 1951) for the exporters: PDF streams (FlateDecode), ZIP entries and PNG data. LZ77
 * with hash chains, one block with the fixed Huffman codes. That trades a few percent of size against a dynamic-code
 * encoder for code that fits on one screen; text and font data still shrink to about half. Compression only: nothing
 * in the app needs to inflate.
 */
internal object Deflate {
    private const val WINDOW = 32_768
    private const val MIN_MATCH = 3
    private const val MAX_MATCH = 258
    private const val HASH_BITS = 15
    private const val HASH_SIZE = 1 shl HASH_BITS
    private const val MAX_CHAIN = 64
    private const val NO_POSITION = -1

    private val LENGTH_BASE = intArrayOf(3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258)
    private val LENGTH_EXTRA = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0)
    private val DISTANCE_BASE = intArrayOf(
        1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537, 2049, 3073, 4097, 6145,
        8193, 12289, 16385, 24577,
    )
    private val DISTANCE_EXTRA = intArrayOf(0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13)

    /** Raw DEFLATE data of [input] (no header). */
    fun deflate(input: ByteArray): ByteArray {
        val bits = BitWriter(input.size / 2 + 64)
        bits.write(1, 1) // final block
        bits.write(1, 2) // fixed Huffman codes
        val head = IntArray(HASH_SIZE) { NO_POSITION }
        val previous = IntArray(WINDOW)
        fun hash(position: Int): Int {
            val value = ((input[position].toInt() and 0xFF) shl 16) or ((input[position + 1].toInt() and 0xFF) shl 8) or (input[position + 2].toInt() and 0xFF)
            return (value * -0x61c88647 ushr (32 - HASH_BITS))
        }
        fun insert(position: Int) {
            if (position + MIN_MATCH > input.size) return
            val key = hash(position)
            previous[position % WINDOW] = head[key]
            head[key] = position
        }
        var position = 0
        while (position < input.size) {
            var bestLength = 0
            var bestDistance = 0
            if (position + MIN_MATCH <= input.size) {
                var candidate = head[hash(position)]
                var chain = MAX_CHAIN
                val limit = minOf(MAX_MATCH, input.size - position)
                while (candidate != NO_POSITION && position - candidate <= WINDOW && chain-- > 0) {
                    if (input[candidate + bestLength] == input[position + bestLength]) {
                        var length = 0
                        while (length < limit && input[candidate + length] == input[position + length]) length++
                        if (length > bestLength) {
                            bestLength = length
                            bestDistance = position - candidate
                            if (length == limit) break
                        }
                    }
                    val next = previous[candidate % WINDOW]
                    if (next >= candidate) break
                    candidate = next
                }
            }
            if (bestLength >= MIN_MATCH) {
                writeLength(bits, bestLength)
                writeDistance(bits, bestDistance)
                for (offset in 0 until bestLength) insert(position + offset)
                position += bestLength
            } else {
                writeLiteral(bits, input[position].toInt() and 0xFF)
                insert(position)
                position++
            }
        }
        writeLiteral(bits, 256) // end of block
        return bits.toByteArray()
    }

    /** [input] in the zlib format (RFC 1950): what PDF's FlateDecode and PNG's IDAT expect. */
    fun zlib(input: ByteArray): ByteArray {
        val deflated = deflate(input)
        val adler = Checksums.adler32(input)
        val output = ByteArray(deflated.size + 6)
        output[0] = 0x78
        output[1] = 0x01
        deflated.copyInto(output, 2)
        for (shift in 0..3) output[deflated.size + 2 + shift] = (adler ushr (24 - 8 * shift)).toByte()
        return output
    }

    /** A literal or length symbol (0–287) with the fixed code. */
    private fun writeLiteral(bits: BitWriter, symbol: Int) {
        when {
            symbol < 144 -> bits.writeReversed(0x30 + symbol, 8)
            symbol < 256 -> bits.writeReversed(0x190 + symbol - 144, 9)
            symbol < 280 -> bits.writeReversed(symbol - 256, 7)
            else -> bits.writeReversed(0xC0 + symbol - 280, 8)
        }
    }

    private fun writeLength(bits: BitWriter, length: Int) {
        var code = LENGTH_BASE.size - 1
        while (LENGTH_BASE[code] > length) code--
        writeLiteral(bits, 257 + code)
        if (LENGTH_EXTRA[code] > 0) bits.write(length - LENGTH_BASE[code], LENGTH_EXTRA[code])
    }

    private fun writeDistance(bits: BitWriter, distance: Int) {
        var code = DISTANCE_BASE.size - 1
        while (DISTANCE_BASE[code] > distance) code--
        bits.writeReversed(code, 5)
        if (DISTANCE_EXTRA[code] > 0) bits.write(distance - DISTANCE_BASE[code], DISTANCE_EXTRA[code])
    }

    /** DEFLATE's bit order: values least significant bit first, Huffman codes most significant bit first. */
    private class BitWriter(capacity: Int) {
        private val bytes = ByteBuilder(capacity)
        private var buffer = 0
        private var count = 0

        fun write(value: Int, length: Int) {
            buffer = buffer or (value shl count)
            count += length
            while (count >= 8) {
                bytes.append(buffer.toByte())
                buffer = buffer ushr 8
                count -= 8
            }
        }

        fun writeReversed(code: Int, length: Int) {
            var reversed = 0
            for (bit in 0 until length) reversed = reversed or (((code shr bit) and 1) shl (length - 1 - bit))
            write(reversed, length)
        }

        fun toByteArray(): ByteArray {
            if (count > 0) bytes.append(buffer.toByte())
            buffer = 0
            count = 0
            return bytes.toByteArray()
        }
    }
}

internal object Checksums {
    private val CRC_TABLE = IntArray(256) { index ->
        var value = index
        repeat(8) { value = if (value and 1 != 0) (value ushr 1) xor 0xEDB88320.toInt() else value ushr 1 }
        value
    }

    fun crc32(bytes: ByteArray, from: Int = 0, to: Int = bytes.size): Int {
        var crc = -1
        for (index in from until to) crc = CRC_TABLE[(crc xor bytes[index].toInt()) and 0xFF] xor (crc ushr 8)
        return crc.inv()
    }

    fun adler32(bytes: ByteArray): Int {
        var low = 1
        var high = 0
        for (byte in bytes) {
            low = (low + (byte.toInt() and 0xFF)) % 65521
            high = (high + low) % 65521
        }
        return (high shl 16) or low
    }
}

/** A growable byte buffer (common Kotlin has no ByteArrayOutputStream). */
internal class ByteBuilder(capacity: Int = 1024) {
    private var bytes = ByteArray(maxOf(capacity, 16))
    var size: Int = 0
        private set

    private fun ensure(extra: Int) {
        if (size + extra <= bytes.size) return
        bytes = bytes.copyOf(maxOf(bytes.size * 2, size + extra))
    }

    fun append(byte: Byte): ByteBuilder {
        ensure(1)
        bytes[size++] = byte
        return this
    }

    fun append(data: ByteArray, from: Int = 0, to: Int = data.size): ByteBuilder {
        ensure(to - from)
        data.copyInto(bytes, size, from, to)
        size += to - from
        return this
    }

    /** ASCII or UTF-8 text. */
    fun append(text: String): ByteBuilder = append(text.encodeToByteArray())

    fun int16(value: Int): ByteBuilder = append((value ushr 8).toByte()).append(value.toByte())

    fun int32(value: Int): ByteBuilder = int16(value ushr 16).int16(value)

    fun int16LittleEndian(value: Int): ByteBuilder = append(value.toByte()).append((value ushr 8).toByte())

    fun int32LittleEndian(value: Int): ByteBuilder = int16LittleEndian(value).int16LittleEndian(value ushr 16)

    fun toByteArray(): ByteArray = bytes.copyOf(size)
}
