package io.hiki.core.export.codec

/**
 * The inverse of [Deflate] (RFC 1951): stored blocks and blocks with the fixed Huffman codes, which is everything
 * [Deflate] writes. Blocks with dynamic codes (other encoders) answer null, as does any malformed input. Used for the
 * iterations' stored objects (docs/iterations.md §7.4), which only this code base writes.
 */
internal object Inflate {
    private val LENGTH_BASE = intArrayOf(3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258)
    private val LENGTH_EXTRA = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0)
    private val DISTANCE_BASE = intArrayOf(
        1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537, 2049, 3073, 4097, 6145,
        8193, 12289, 16385, 24577,
    )
    private val DISTANCE_EXTRA = intArrayOf(0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13)

    /** The data [input] (raw DEFLATE, no header) holds, at most [maxSize] bytes; null when malformed or larger. */
    fun inflate(input: ByteArray, maxSize: Int = Int.MAX_VALUE): ByteArray? = try {
        inflateOrThrow(input, maxSize)
    } catch (failure: Malformed) {
        null
    }

    private class Malformed : Exception()

    private class BitReader(private val bytes: ByteArray) {
        private var position = 0
        private var buffer = 0
        private var count = 0

        fun bit(): Int {
            if (count == 0) {
                if (position >= bytes.size) throw Malformed()
                buffer = bytes[position++].toInt() and 0xFF
                count = 8
            }
            val value = buffer and 1
            buffer = buffer ushr 1
            count--
            return value
        }

        /** [length] bits, least significant first. */
        fun bits(length: Int): Int {
            var value = 0
            for (index in 0 until length) value = value or (bit() shl index)
            return value
        }

        fun alignToByte() {
            buffer = 0
            count = 0
        }

        fun byte(): Int {
            if (position >= bytes.size) throw Malformed()
            return bytes[position++].toInt() and 0xFF
        }
    }

    private fun inflateOrThrow(input: ByteArray, maxSize: Int): ByteArray {
        val reader = BitReader(input)
        var size = 0
        var buffer = ByteArray(input.size * 3 + 16)
        fun append(value: Int) {
            if (size >= maxSize) throw Malformed()
            if (size == buffer.size) buffer = buffer.copyOf(buffer.size * 2)
            buffer[size++] = value.toByte()
        }
        do {
            val last = reader.bit()
            when (reader.bits(2)) {
                0 -> {
                    reader.alignToByte()
                    val length = reader.byte() or (reader.byte() shl 8)
                    val complement = reader.byte() or (reader.byte() shl 8)
                    if (length != complement.inv() and 0xFFFF) throw Malformed()
                    repeat(length) { append(reader.byte()) }
                }
                1 -> while (true) {
                    val symbol = literal(reader)
                    if (symbol < 256) {
                        append(symbol)
                        continue
                    }
                    if (symbol == 256) break
                    val code = symbol - 257
                    if (code >= LENGTH_BASE.size) throw Malformed()
                    val length = LENGTH_BASE[code] + reader.bits(LENGTH_EXTRA[code])
                    var distanceCode = 0
                    for (index in 0 until 5) distanceCode = (distanceCode shl 1) or reader.bit()
                    if (distanceCode >= DISTANCE_BASE.size) throw Malformed()
                    val distance = DISTANCE_BASE[distanceCode] + reader.bits(DISTANCE_EXTRA[distanceCode])
                    if (distance > size) throw Malformed()
                    repeat(length) { append(buffer[size - distance].toInt() and 0xFF) }
                }
                else -> throw Malformed()
            }
        } while (last == 0)
        return buffer.copyOf(size)
    }

    /** One literal/length symbol of the fixed code (codes are read most significant bit first). */
    private fun literal(reader: BitReader): Int {
        var code = 0
        for (index in 0 until 7) code = (code shl 1) or reader.bit()
        if (code <= 23) return 256 + code
        code = (code shl 1) or reader.bit()
        if (code in 48..191) return code - 48
        if (code in 192..199) return 280 + code - 192
        code = (code shl 1) or reader.bit()
        if (code in 400..511) return 144 + code - 400
        throw Malformed()
    }
}
