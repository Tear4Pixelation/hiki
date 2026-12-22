package io.hiki.server.images

import io.hiki.core.accounts.IconUploadFormat

/** Prepared uploads ([IconUploadFormat]), as the apps and the served pages' scripts send them (deploy.md D1). */
internal object IconFixtures {
    const val SIZE: Int = IconUploadFormat.SIZE
    const val RED: Int = 0xFFFF0000.toInt()
    const val BLUE: Int = 0xFF0000FF.toInt()

    /** Red on the left half, blue on the right. */
    val halves: ByteArray by lazy { IconUploadFormat.encode(IntArray(SIZE * SIZE) { index -> if (index % SIZE < SIZE / 2) RED else BLUE }) }

    /** Any pixels, by position. */
    fun upload(paint: (x: Int, y: Int) -> Int): ByteArray = IconUploadFormat.encode(IntArray(SIZE * SIZE) { index -> paint(index % SIZE, index / SIZE) })

    /** The 12-byte header with [width] and [height], then [pixelBytes] zero bytes. */
    fun withHeader(width: Int, height: Int, pixelBytes: Int = width * height * 4): ByteArray {
        val bytes = ByteArray(IconUploadFormat.HEADER_BYTES + pixelBytes)
        IconUploadFormat.MAGIC.copyInto(bytes)
        bytes[8] = (width shr 8).toByte()
        bytes[9] = width.toByte()
        bytes[10] = (height shr 8).toByte()
        bytes[11] = height.toByte()
        return bytes
    }

    private fun int32(bytes: ByteArray, at: Int) =
        ((bytes[at].toInt() and 0xFF) shl 24) or ((bytes[at + 1].toInt() and 0xFF) shl 16) or ((bytes[at + 2].toInt() and 0xFF) shl 8) or (bytes[at + 3].toInt() and 0xFF)

    /** The PNG's chunks as (name, data, stored CRC), in order; stops at a chunk that runs past the end. */
    fun chunks(png: ByteArray): List<Triple<String, ByteArray, Int>> {
        val result = ArrayList<Triple<String, ByteArray, Int>>()
        var index = 8
        while (index + 12 <= png.size) {
            val length = int32(png, index)
            if (length < 0 || index + 12L + length > png.size) break
            result += Triple(png.copyOfRange(index + 4, index + 8).decodeToString(), png.copyOfRange(index + 8, index + 8 + length), int32(png, index + 8 + length))
            index += 12 + length
        }
        return result
    }

    fun width(png: ByteArray): Int = int32(png, 16)

    fun height(png: ByteArray): Int = int32(png, 20)
}
