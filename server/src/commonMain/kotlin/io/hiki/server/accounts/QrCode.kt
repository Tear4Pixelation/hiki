/*
 * A port of Project Nayuki's QR Code generator library (https://www.nayuki.io/page/qr-code-generator-library), reduced to
 * byte mode and error correction level M: the capacity tables, the Reed–Solomon divisor and remainder, block
 * interleaving, function patterns, the codeword zigzag, the masks and the penalty rules follow its Java version.
 * Chosen over io.github.g0dkar:qrcode-kotlin 4.5.0 (MIT), which publishes no linuxX64 or mingwX64 artifacts.
 *
 * Copyright (c) Project Nayuki. (MIT License)
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated
 * documentation files (the "Software"), to deal in the Software without restriction, including without limitation the
 * rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit
 * persons to whom the Software is furnished to do so, subject to the following conditions:
 * - The above copyright notice and this permission notice shall be included in all copies or substantial portions of
 *   the Software.
 * - The Software is provided "as is", without warranty of any kind, express or implied, including but not limited to the
 *   warranties of merchantability, fitness for a particular purpose and noninfringement. In no event shall the authors
 *   or copyright holders be liable for any claim, damages or other liability, whether in an action of contract, tort or
 *   otherwise, arising from, out of or in connection with the Software or the use or other dealings in the Software.
 */
package io.hiki.server.accounts

import kotlin.math.abs

/**
 * A QR code encoder (ISO/IEC 18004) for the TOTP enrolment page (ui-login.md §1, accounts.md G38): **byte mode, error
 * correction level M**, the smallest version (1–40) that fits, and the mask with the lowest penalty score. Common
 * Kotlin, no dependency. It only ever encodes the server's own `otpauth://` URI, and [toSvg] draws our own markup.
 *
 * ```
 * val code = QrCode.encode("otpauth://totp/Hiki:jan?secret=JBSWY3DPEHPK3PXP&issuer=Hiki")
 * code.size        // 41 or so modules a side
 * code.isDark(x, y)
 * code.toSvg()     // <svg viewBox="0 0 41 41" …><path d="M0 0h7v1h-7z…"/></svg>
 * ```
 */
class QrCode private constructor(val version: Int, val mask: Int, private val modules: Array<BooleanArray>) {
    /** Modules a side: 17 + 4 × version. */
    val size: Int get() = modules.size

    /** True for a dark module; [x] is the column, [y] the row, both from the top left. */
    fun isDark(x: Int, y: Int): Boolean = modules[y][x]

    /**
     * The code as inline SVG markup: one path of dark modules (a horizontal run per rectangle), black on transparent,
     * in a `0 0 size size` viewBox. The page puts it on white with a quiet zone (`.qr`, ui-login.md "Scan the code").
     */
    fun toSvg(label: String = "QR code for the authenticator app"): String {
        val path = StringBuilder()
        for (y in 0 until size) {
            var x = 0
            while (x < size) {
                if (!modules[y][x]) {
                    x++
                    continue
                }
                var run = 1
                while (x + run < size && modules[y][x + run]) run++
                path.append("M").append(x).append(' ').append(y).append("h").append(run).append("v1h-").append(run).append('z')
                x += run
            }
        }
        return """<svg viewBox="0 0 $size $size" shape-rendering="crispEdges" role="img" aria-label="${AuthPages.escape(label)}">""" +
            """<path fill="#000" d="$path"/></svg>"""
    }

    companion object {
        /** Encodes [text] as UTF-8 bytes. Throws [IllegalArgumentException] when it doesn't fit in version 40-M (2,331 bytes). */
        fun encode(text: String): QrCode = encodeBytes(text.encodeToByteArray())

        fun encodeBytes(data: ByteArray): QrCode {
            val version = (1..40).firstOrNull { candidate -> 4 + characterCountBits(candidate) + data.size * 8 <= dataCodewords(candidate) * 8 }
                ?: throw IllegalArgumentException("QR data too long: ${data.size} bytes")
            val codewords = dataWithPadding(version, data)
            val builder = MatrixBuilder(version)
            builder.drawFunctionPatterns()
            builder.drawCodewords(withErrorCorrection(version, codewords))
            var bestMask = 0
            var bestPenalty = Int.MAX_VALUE
            for (mask in 0 until 8) {
                builder.applyMask(mask)
                builder.drawFormatBits(mask)
                val penalty = builder.penaltyScore()
                if (penalty < bestPenalty) {
                    bestMask = mask
                    bestPenalty = penalty
                }
                builder.applyMask(mask) // undo (XOR)
            }
            builder.applyMask(bestMask)
            builder.drawFormatBits(bestMask)
            return QrCode(version, bestMask, builder.modules)
        }

        // Level M: error correction codewords per block and the number of blocks, by version (index 0 unused).
        private val ECC_PER_BLOCK = intArrayOf(
            -1, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26, 30, 22, 22, 24, 24, 28, 28, 26, 26, 26,
            26, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28,
        )
        private val BLOCKS = intArrayOf(
            -1, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5, 5, 8, 9, 9, 10, 10, 11, 13, 14, 16,
            17, 17, 18, 20, 21, 23, 25, 26, 28, 29, 31, 33, 35, 37, 38, 40, 43, 45, 47, 49,
        )

        /** Format information bits of level M (its 2-bit indicator is 00). */
        private const val LEVEL_M_FORMAT_BITS = 0

        private fun characterCountBits(version: Int): Int = if (version <= 9) 8 else 16

        /** Modules that carry data or error correction (everything but the function patterns). */
        internal fun rawDataModules(version: Int): Int {
            var result = (16 * version + 128) * version + 64
            if (version >= 2) {
                val alignments = version / 7 + 2
                result -= (25 * alignments - 10) * alignments - 55
                if (version >= 7) result -= 36
            }
            return result
        }

        internal fun dataCodewords(version: Int): Int = rawDataModules(version) / 8 - ECC_PER_BLOCK[version] * BLOCKS[version]

        /** Mode (byte), count, data, terminator, bit padding and the alternating pad bytes 0xEC 0x11. */
        private fun dataWithPadding(version: Int, data: ByteArray): ByteArray {
            val capacityBits = dataCodewords(version) * 8
            val bits = BitWriter()
            bits.append(0b0100, 4)
            bits.append(data.size, characterCountBits(version))
            for (byte in data) bits.append(byte.toInt() and 0xFF, 8)
            bits.append(0, minOf(4, capacityBits - bits.length))
            bits.append(0, (8 - bits.length % 8) % 8)
            var pad = 0xEC
            while (bits.length < capacityBits) {
                bits.append(pad, 8)
                pad = pad xor 0xEC xor 0x11
            }
            return bits.toBytes()
        }

        /** Splits into blocks, appends Reed–Solomon codewords to each, and interleaves (ISO/IEC 18004 §7.6). */
        private fun withErrorCorrection(version: Int, data: ByteArray): ByteArray {
            val blockCount = BLOCKS[version]
            val eccLength = ECC_PER_BLOCK[version]
            val rawCodewords = rawDataModules(version) / 8
            val shortBlocks = blockCount - rawCodewords % blockCount
            val shortBlockLength = rawCodewords / blockCount
            val divisor = reedSolomonDivisor(eccLength)
            val blocks = ArrayList<ByteArray>(blockCount)
            var offset = 0
            for (index in 0 until blockCount) {
                val dataLength = shortBlockLength - eccLength + if (index < shortBlocks) 0 else 1
                val blockData = data.copyOfRange(offset, offset + dataLength)
                offset += dataLength
                val ecc = reedSolomonRemainder(blockData, divisor)
                // Short blocks get a placeholder byte so every block has the same length; it's skipped below.
                val block = ByteArray(shortBlockLength + 1)
                blockData.copyInto(block, 0)
                ecc.copyInto(block, shortBlockLength + 1 - eccLength)
                blocks += block
            }
            val result = ByteArray(rawCodewords)
            var position = 0
            for (column in 0..shortBlockLength) {
                for ((index, block) in blocks.withIndex()) {
                    if (column != shortBlockLength - eccLength || index >= shortBlocks) result[position++] = block[column]
                }
            }
            check(position == rawCodewords)
            return result
        }

        private fun reedSolomonDivisor(degree: Int): IntArray {
            val result = IntArray(degree)
            result[degree - 1] = 1
            var root = 1
            for (step in 0 until degree) {
                for (index in result.indices) {
                    result[index] = gfMultiply(result[index], root)
                    if (index + 1 < result.size) result[index] = result[index] xor result[index + 1]
                }
                root = gfMultiply(root, 0x02)
            }
            return result
        }

        private fun reedSolomonRemainder(data: ByteArray, divisor: IntArray): ByteArray {
            val result = IntArray(divisor.size)
            for (byte in data) {
                val factor = (byte.toInt() and 0xFF) xor result[0]
                for (index in 0 until result.size - 1) result[index] = result[index + 1]
                result[result.size - 1] = 0
                for (index in result.indices) result[index] = result[index] xor gfMultiply(divisor[index], factor)
            }
            return ByteArray(result.size) { result[it].toByte() }
        }

        /** Multiplication in GF(2^8) modulo x^8 + x^4 + x^3 + x^2 + 1 (0x11D). */
        private fun gfMultiply(left: Int, right: Int): Int {
            var product = 0
            for (bit in 7 downTo 0) {
                product = (product shl 1) xor ((product ushr 7) * 0x11D)
                product = product xor (((right ushr bit) and 1) * left)
            }
            return product
        }

        private class BitWriter {
            private val bits = ArrayList<Boolean>()
            val length: Int get() = bits.size

            fun append(value: Int, count: Int) {
                for (bit in count - 1 downTo 0) bits += ((value ushr bit) and 1) != 0
            }

            fun toBytes(): ByteArray = ByteArray(bits.size / 8) { index ->
                var byte = 0
                for (bit in 0 until 8) if (bits[index * 8 + bit]) byte = byte or (0x80 ushr bit)
                byte.toByte()
            }
        }

        /** The module matrix while it is built: dark modules and which ones belong to function patterns. */
        private class MatrixBuilder(val version: Int) {
            val size = 17 + 4 * version
            val modules = Array(size) { BooleanArray(size) }
            private val isFunction = Array(size) { BooleanArray(size) }

            private fun setFunction(x: Int, y: Int, dark: Boolean) {
                modules[y][x] = dark
                isFunction[y][x] = true
            }

            fun drawFunctionPatterns() {
                for (index in 0 until size) {
                    setFunction(6, index, index % 2 == 0)
                    setFunction(index, 6, index % 2 == 0)
                }
                drawFinder(3, 3)
                drawFinder(size - 4, 3)
                drawFinder(3, size - 4)
                val positions = alignmentPositions()
                val last = positions.size - 1
                for (row in positions.indices) {
                    for (column in positions.indices) {
                        val overlapsFinder = (row == 0 && column == 0) || (row == 0 && column == last) || (row == last && column == 0)
                        if (!overlapsFinder) drawAlignment(positions[column], positions[row])
                    }
                }
                drawFormatBits(0) // reserves the format areas; the real mask's bits are drawn later
                drawVersion()
            }

            private fun alignmentPositions(): List<Int> {
                if (version == 1) return emptyList()
                val count = version / 7 + 2
                val step = if (version == 32) 26 else (version * 4 + count * 2 + 1) / (count * 2 - 2) * 2
                val result = ArrayList<Int>()
                var position = size - 7
                while (result.size < count - 1) {
                    result.add(0, position)
                    position -= step
                }
                result.add(0, 6)
                return result
            }

            private fun drawFinder(centreX: Int, centreY: Int) {
                for (deltaY in -4..4) {
                    for (deltaX in -4..4) {
                        val distance = maxOf(abs(deltaX), abs(deltaY))
                        val x = centreX + deltaX
                        val y = centreY + deltaY
                        if (x in 0 until size && y in 0 until size) setFunction(x, y, distance != 2 && distance != 4)
                    }
                }
            }

            private fun drawAlignment(centreX: Int, centreY: Int) {
                for (deltaY in -2..2) {
                    for (deltaX in -2..2) setFunction(centreX + deltaX, centreY + deltaY, maxOf(abs(deltaX), abs(deltaY)) != 1)
                }
            }

            fun drawFormatBits(mask: Int) {
                val data = (LEVEL_M_FORMAT_BITS shl 3) or mask
                var remainder = data
                repeat(10) { remainder = (remainder shl 1) xor ((remainder ushr 9) * 0x537) }
                val bits = ((data shl 10) or remainder) xor 0x5412
                fun bit(index: Int) = ((bits ushr index) and 1) != 0
                for (index in 0..5) setFunction(8, index, bit(index))
                setFunction(8, 7, bit(6))
                setFunction(8, 8, bit(7))
                setFunction(7, 8, bit(8))
                for (index in 9 until 15) setFunction(14 - index, 8, bit(index))
                for (index in 0 until 8) setFunction(size - 1 - index, 8, bit(index))
                for (index in 8 until 15) setFunction(8, size - 15 + index, bit(index))
                setFunction(8, size - 8, true) // the dark module
            }

            private fun drawVersion() {
                if (version < 7) return
                var remainder = version
                repeat(12) { remainder = (remainder shl 1) xor ((remainder ushr 11) * 0x1F25) }
                val bits = (version shl 12) or remainder
                for (index in 0 until 18) {
                    val dark = ((bits ushr index) and 1) != 0
                    val near = size - 11 + index % 3
                    val far = index / 3
                    setFunction(near, far, dark)
                    setFunction(far, near, dark)
                }
            }

            /** Places the codewords in the zigzag order (two columns at a time, upwards and downwards, skipping column 6). */
            fun drawCodewords(codewords: ByteArray) {
                var bitIndex = 0
                var right = size - 1
                while (right >= 1) {
                    if (right == 6) right = 5
                    for (vertical in 0 until size) {
                        for (offset in 0..1) {
                            val x = right - offset
                            val upward = ((right + 1) and 2) == 0
                            val y = if (upward) size - 1 - vertical else vertical
                            if (!isFunction[y][x] && bitIndex < codewords.size * 8) {
                                modules[y][x] = ((codewords[bitIndex ushr 3].toInt() ushr (7 - (bitIndex and 7))) and 1) != 0
                                bitIndex++
                            }
                        }
                    }
                    right -= 2
                }
                check(bitIndex == codewords.size * 8)
            }

            fun applyMask(mask: Int) {
                for (y in 0 until size) {
                    for (x in 0 until size) {
                        val invert = when (mask) {
                            0 -> (x + y) % 2 == 0
                            1 -> y % 2 == 0
                            2 -> x % 3 == 0
                            3 -> (x + y) % 3 == 0
                            4 -> (x / 3 + y / 2) % 2 == 0
                            5 -> x * y % 2 + x * y % 3 == 0
                            6 -> (x * y % 2 + x * y % 3) % 2 == 0
                            else -> ((x + y) % 2 + x * y % 3) % 2 == 0
                        }
                        if (invert && !isFunction[y][x]) modules[y][x] = !modules[y][x]
                    }
                }
            }

            /** The mask penalty of ISO/IEC 18004 §7.8.3 (N1 = 3, N2 = 3, N3 = 40, N4 = 10). */
            fun penaltyScore(): Int {
                var result = 0
                for (horizontal in listOf(true, false)) {
                    for (line in 0 until size) {
                        var runDark = false
                        var runLength = 0
                        val history = IntArray(7)
                        for (position in 0 until size) {
                            val dark = if (horizontal) modules[line][position] else modules[position][line]
                            if (dark == runDark) {
                                runLength++
                                if (runLength == 5) result += 3 else if (runLength > 5) result++
                            } else {
                                addHistory(runLength, history)
                                if (!runDark) result += finderLikePatterns(history) * 40
                                runDark = dark
                                runLength = 1
                            }
                        }
                        result += terminateAndCount(runDark, runLength, history) * 40
                    }
                }
                for (y in 0 until size - 1) {
                    for (x in 0 until size - 1) {
                        val dark = modules[y][x]
                        if (dark == modules[y][x + 1] && dark == modules[y + 1][x] && dark == modules[y + 1][x + 1]) result += 3
                    }
                }
                val darkCount = modules.sumOf { row -> row.count { it } }
                val total = size * size
                val steps = (abs(darkCount * 20 - total * 10) + total - 1) / total - 1
                result += steps * 10
                return result
            }

            private fun finderLikePatterns(history: IntArray): Int {
                val unit = history[1]
                val core = unit > 0 && history[2] == unit && history[3] == unit * 3 && history[4] == unit && history[5] == unit
                return (if (core && history[0] >= unit * 4 && history[6] >= unit) 1 else 0) +
                    (if (core && history[6] >= unit * 4 && history[0] >= unit) 1 else 0)
            }

            private fun terminateAndCount(runDark: Boolean, runLength: Int, history: IntArray): Int {
                var length = runLength
                if (runDark) {
                    addHistory(length, history)
                    length = 0
                }
                length += size // the light border after the line
                addHistory(length, history)
                return finderLikePatterns(history)
            }

            private fun addHistory(runLength: Int, history: IntArray) {
                var length = runLength
                if (history[0] == 0) length += size // the light border before the line
                for (index in history.size - 1 downTo 1) history[index] = history[index - 1]
                history[0] = length
            }
        }
    }
}
