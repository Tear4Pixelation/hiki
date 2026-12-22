package io.hiki.server.images

/**
 * The server's own PNG encoder (deploy.md D1): pure Kotlin, no C, the same bytes on the JVM and natively. It writes only
 * IHDR (8-bit RGBA, no interlace), one IDAT and IEND, so a stored icon never carries metadata, text chunks, a colour
 * profile or animation. Each row gets the PNG filter with the smallest sum of absolute differences (the usual
 * heuristic), and the rows are compressed with [Deflate].
 *
 * It reads untrusted **pixels**, never an image file: every byte value is a valid pixel, and the loops only depend on
 * [width] and [height], which the caller fixed ([IconUploadFormat.SIZE][io.hiki.core.accounts.IconUploadFormat.SIZE]).
 */
object PngWriter {
    private const val BYTES_PER_PIXEL = 4

    /**
     * A PNG of [width] × [height] straight-alpha RGBA pixels read from [rgba] at [offset]. Fully transparent pixels are
     * written as transparent black, so nothing hides in their colour (and they compress better).
     */
    fun rgba(width: Int, height: Int, rgba: ByteArray, offset: Int = 0): ByteArray {
        require(width in 1..4096 && height in 1..4096) { "unsupported size $width × $height" }
        val stride = width * BYTES_PER_PIXEL
        require(offset >= 0 && rgba.size - offset >= stride * height) { "not enough pixels" }
        val pixels = rgba.copyOfRange(offset, offset + stride * height)
        for (index in pixels.indices step BYTES_PER_PIXEL) {
            if (pixels[index + 3] == 0.toByte()) {
                pixels[index] = 0
                pixels[index + 1] = 0
                pixels[index + 2] = 0
            }
        }
        val filtered = ByteArray((stride + 1) * height)
        val candidate = ByteArray(stride)
        val best = ByteArray(stride)
        for (row in 0 until height) {
            var bestFilter = 0
            var bestScore = Long.MAX_VALUE
            for (filter in 0..4) {
                filterRow(filter, pixels, row, stride, candidate)
                var score = 0L
                for (value in candidate) score += kotlin.math.abs(value.toInt())
                if (score < bestScore) {
                    bestScore = score
                    bestFilter = filter
                    candidate.copyInto(best)
                }
            }
            val at = row * (stride + 1)
            filtered[at] = bestFilter.toByte()
            best.copyInto(filtered, at + 1)
        }

        val output = ByteSink(filtered.size / 2 + 64)
        output.write(PNG_SIGNATURE)
        val header = ByteSink(13)
        header.int32(width)
        header.int32(height)
        header.write(byteArrayOf(8, 6, 0, 0, 0)) // 8 bits per channel, RGBA, deflate, adaptive filtering, no interlace
        output.chunk("IHDR", header.toByteArray())
        output.chunk("IDAT", Deflate.zlib(filtered))
        output.chunk("IEND", ByteArray(0))
        return output.toByteArray()
    }

    /** PNG filter [filter] (0 None, 1 Sub, 2 Up, 3 Average, 4 Paeth) of [row] into [target]. */
    private fun filterRow(filter: Int, pixels: ByteArray, row: Int, stride: Int, target: ByteArray) {
        val start = row * stride
        val previous = start - stride
        for (index in 0 until stride) {
            val current = pixels[start + index].toInt() and 0xFF
            val left = if (index >= BYTES_PER_PIXEL) pixels[start + index - BYTES_PER_PIXEL].toInt() and 0xFF else 0
            val up = if (row > 0) pixels[previous + index].toInt() and 0xFF else 0
            val upLeft = if (row > 0 && index >= BYTES_PER_PIXEL) pixels[previous + index - BYTES_PER_PIXEL].toInt() and 0xFF else 0
            val predicted = when (filter) {
                0 -> 0
                1 -> left
                2 -> up
                3 -> (left + up) / 2
                else -> paeth(left, up, upLeft)
            }
            target[index] = (current - predicted).toByte()
        }
    }

    private fun paeth(left: Int, up: Int, upLeft: Int): Int {
        val estimate = left + up - upLeft
        val distanceLeft = kotlin.math.abs(estimate - left)
        val distanceUp = kotlin.math.abs(estimate - up)
        val distanceUpLeft = kotlin.math.abs(estimate - upLeft)
        return when {
            distanceLeft <= distanceUp && distanceLeft <= distanceUpLeft -> left
            distanceUp <= distanceUpLeft -> up
            else -> upLeft
        }
    }

    private fun ByteSink.chunk(type: String, data: ByteArray) {
        val typeBytes = type.encodeToByteArray()
        int32(data.size)
        write(typeBytes)
        write(data)
        int32(crc32(typeBytes + data))
    }

    private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
}

/**
 * A zlib stream (RFC 1950) of one final deflate block with the fixed Huffman codes (RFC 1951 §3.2.6), after LZ77 matching
 * with hash chains over the 32 KB window. Smaller than zlib's dynamic blocks by a little, but a few dozen lines with no
 * dependency; inflating it is every PNG decoder's job.
 */
internal object Deflate {
    private const val WINDOW = 32_768
    private const val WINDOW_MASK = WINDOW - 1
    private const val HASH_BITS = 15
    private const val MIN_MATCH = 3
    private const val MAX_MATCH = 258
    private const val MAX_CHAIN = 128

    private val LENGTH_BASES = intArrayOf(3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258)
    private val LENGTH_EXTRA = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0)
    private val DISTANCE_BASES = intArrayOf(
        1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577,
    )
    private val DISTANCE_EXTRA = intArrayOf(0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13)

    fun zlib(data: ByteArray): ByteArray {
        val bits = BitSink(data.size / 2 + 64)
        bits.alignedByte(0x78) // deflate, 32 KB window
        bits.alignedByte(0x01) // no dictionary, fastest-level hint; (0x78 << 8 | 0x01) % 31 == 0
        bits.write(1, 1) // final block
        bits.write(1, 2) // fixed Huffman codes

        val head = IntArray(1 shl HASH_BITS) { -1 }
        val previous = IntArray(WINDOW)
        fun hashAt(position: Int): Int {
            val value = ((data[position].toInt() and 0xFF) shl 16) or ((data[position + 1].toInt() and 0xFF) shl 8) or (data[position + 2].toInt() and 0xFF)
            return (value * -0x61c88647 ushr (32 - HASH_BITS))
        }
        fun insert(position: Int) {
            if (position + MIN_MATCH > data.size) return
            val hash = hashAt(position)
            previous[position and WINDOW_MASK] = head[hash]
            head[hash] = position
        }

        var position = 0
        while (position < data.size) {
            var bestLength = 0
            var bestDistance = 0
            if (position + MIN_MATCH <= data.size) {
                val longest = minOf(MAX_MATCH, data.size - position)
                var candidate = head[hashAt(position)]
                var chain = 0
                while (candidate in 0 until position && position - candidate <= WINDOW && chain < MAX_CHAIN) {
                    if (data[candidate + bestLength] == data[position + bestLength]) {
                        var length = 0
                        while (length < longest && data[candidate + length] == data[position + length]) length++
                        if (length > bestLength) {
                            bestLength = length
                            bestDistance = position - candidate
                            if (length == longest) break
                        }
                    }
                    candidate = previous[candidate and WINDOW_MASK]
                    chain++
                }
            }
            if (bestLength >= MIN_MATCH) {
                writeLength(bits, bestLength)
                writeDistance(bits, bestDistance)
                for (offset in 0 until bestLength) insert(position + offset)
                position += bestLength
            } else {
                writeSymbol(bits, data[position].toInt() and 0xFF)
                insert(position)
                position++
            }
        }
        writeSymbol(bits, 256)
        bits.flush()
        val checksum = adler32(data)
        for (shift in intArrayOf(24, 16, 8, 0)) bits.alignedByte((checksum ushr shift) and 0xFF)
        return bits.toByteArray()
    }

    /** A literal/length symbol (0–287) in the fixed code. */
    private fun writeSymbol(bits: BitSink, symbol: Int) {
        when {
            symbol < 144 -> bits.writeCode(0x30 + symbol, 8)
            symbol < 256 -> bits.writeCode(0x190 + symbol - 144, 9)
            symbol < 280 -> bits.writeCode(symbol - 256, 7)
            else -> bits.writeCode(0xC0 + symbol - 280, 8)
        }
    }

    private fun writeLength(bits: BitSink, length: Int) {
        var index = LENGTH_BASES.size - 1
        while (LENGTH_BASES[index] > length) index--
        writeSymbol(bits, 257 + index)
        if (LENGTH_EXTRA[index] > 0) bits.write(length - LENGTH_BASES[index], LENGTH_EXTRA[index])
    }

    private fun writeDistance(bits: BitSink, distance: Int) {
        var index = DISTANCE_BASES.size - 1
        while (DISTANCE_BASES[index] > distance) index--
        bits.writeCode(index, 5)
        if (DISTANCE_EXTRA[index] > 0) bits.write(distance - DISTANCE_BASES[index], DISTANCE_EXTRA[index])
    }

    private fun adler32(data: ByteArray): Int {
        var low = 1
        var high = 0
        for (byte in data) {
            low = (low + (byte.toInt() and 0xFF)) % 65521
            high = (high + low) % 65521
        }
        return (high shl 16) or low
    }
}

/** A growing byte buffer (common Kotlin has no ByteArrayOutputStream). */
internal open class ByteSink(initialCapacity: Int) {
    protected var buffer = ByteArray(maxOf(16, initialCapacity))
    protected var length = 0

    fun byte(value: Int) {
        if (length == buffer.size) buffer = buffer.copyOf(buffer.size * 2)
        buffer[length++] = value.toByte()
    }

    fun write(bytes: ByteArray) {
        if (length + bytes.size > buffer.size) buffer = buffer.copyOf(maxOf(buffer.size * 2, length + bytes.size))
        bytes.copyInto(buffer, length)
        length += bytes.size
    }

    fun int32(value: Int) {
        byte(value ushr 24)
        byte(value ushr 16)
        byte(value ushr 8)
        byte(value)
    }

    fun toByteArray(): ByteArray = buffer.copyOf(length)
}

/** Bits, least significant first, as deflate packs them. */
internal class BitSink(initialCapacity: Int) : ByteSink(initialCapacity) {
    private var pending = 0
    private var pendingCount = 0

    /** The low [count] bits of [value], least significant first (extra bits, block header). */
    fun write(value: Int, count: Int) {
        pending = pending or ((value and ((1 shl count) - 1)) shl pendingCount)
        pendingCount += count
        while (pendingCount >= 8) {
            byte(pending and 0xFF)
            pending = pending ushr 8
            pendingCount -= 8
        }
    }

    /** A Huffman [code] of [count] bits, most significant bit first. */
    fun writeCode(code: Int, count: Int) {
        var reversed = 0
        for (bit in 0 until count) reversed = reversed or (((code shr bit) and 1) shl (count - 1 - bit))
        write(reversed, count)
    }

    /** Pads the last byte with zero bits. */
    fun flush() {
        if (pendingCount > 0) byte(pending and 0xFF)
        pending = 0
        pendingCount = 0
    }

    /** A whole byte on a byte boundary (the zlib header and trailer). */
    fun alignedByte(value: Int) {
        flush()
        byte(value)
    }
}
