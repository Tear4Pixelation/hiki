package io.hiki.server.crypto

/**
 * Hashes and MACs of the identity code (accounts.md A1–A3, A6): SHA-256 for stored secrets (session secrets, one-time
 * link tokens, recovery codes, app codes), HMAC-SHA256 for key derivation and pre-session CSRF tokens, HMAC-SHA1 for
 * TOTP (RFC 6238 fixes SHA-1 for the authenticator apps everyone has).
 *
 * SHA-256 is never implemented here: libsodium's `crypto_hash_sha256` on native, `MessageDigest` on the JVM. SHA-1 is
 * pure Kotlin (libsodium has none), tested with the FIPS 180 and RFC 2202 vectors; it is only ever used inside HMAC for
 * TOTP, where SHA-1's collision weakness does not matter.
 */
internal expect fun sha256(input: ByteArray): ByteArray

internal const val SHA256_BYTES = 32

/** HMAC (RFC 2104) over SHA-256. */
internal fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray = hmac(key, message, ::sha256)

/** HMAC (RFC 2104) over SHA-1 (TOTP, RFC 6238). */
internal fun hmacSha1(key: ByteArray, message: ByteArray): ByteArray = hmac(key, message, Sha1::digest)

private const val HMAC_BLOCK_BYTES = 64

private fun hmac(key: ByteArray, message: ByteArray, hash: (ByteArray) -> ByteArray): ByteArray {
    val blockKey = (if (key.size > HMAC_BLOCK_BYTES) hash(key) else key).copyOf(HMAC_BLOCK_BYTES)
    val innerPad = ByteArray(HMAC_BLOCK_BYTES) { (blockKey[it].toInt() xor 0x36).toByte() }
    val outerPad = ByteArray(HMAC_BLOCK_BYTES) { (blockKey[it].toInt() xor 0x5c).toByte() }
    return hash(outerPad + hash(innerPad + message))
}

/** Compares in time independent of where the arrays differ (their lengths are not secret). */
internal fun constantTimeEquals(left: ByteArray, right: ByteArray): Boolean {
    var difference = left.size xor right.size
    for (i in 0 until maxOf(left.size, right.size)) {
        difference = difference or (left.getOrElse(i) { 0 }.toInt() xor right.getOrElse(i) { 0 }.toInt())
    }
    return difference == 0
}

/** Lowercase hexadecimal, two characters per byte. */
internal fun ByteArray.toHex(): String {
    val digits = "0123456789abcdef"
    val builder = StringBuilder(size * 2)
    for (byte in this) {
        val value = byte.toInt() and 0xff
        builder.append(digits[value ushr 4]).append(digits[value and 0x0f])
    }
    return builder.toString()
}

/** The bytes of a hexadecimal string ([toHex]'s inverse); null if it is not one. */
internal fun String.hexToBytesOrNull(): ByteArray? {
    if (length % 2 != 0) return null
    val bytes = ByteArray(length / 2)
    for (i in bytes.indices) {
        val high = this[2 * i].digitToIntOrNull(16) ?: return null
        val low = this[2 * i + 1].digitToIntOrNull(16) ?: return null
        bytes[i] = ((high shl 4) or low).toByte()
    }
    return bytes
}

/** SHA-1 (FIPS 180-4), for HMAC-SHA1 in TOTP only. */
internal object Sha1 {
    fun digest(input: ByteArray): ByteArray {
        var h0 = 0x67452301
        var h1 = 0xEFCDAB89.toInt()
        var h2 = 0x98BADCFE.toInt()
        var h3 = 0x10325476
        var h4 = 0xC3D2E1F0.toInt()
        val bitLength = input.size.toLong() * 8
        val paddedLength = ((input.size + 8) / 64 + 1) * 64
        val message = input.copyOf(paddedLength)
        message[input.size] = 0x80.toByte()
        for (i in 0 until 8) message[paddedLength - 1 - i] = (bitLength ushr (8 * i)).toByte()
        val words = IntArray(80)
        for (blockStart in 0 until paddedLength step 64) {
            for (i in 0 until 16) {
                val offset = blockStart + 4 * i
                words[i] = ((message[offset].toInt() and 0xff) shl 24) or ((message[offset + 1].toInt() and 0xff) shl 16) or
                    ((message[offset + 2].toInt() and 0xff) shl 8) or (message[offset + 3].toInt() and 0xff)
            }
            for (i in 16 until 80) words[i] = (words[i - 3] xor words[i - 8] xor words[i - 14] xor words[i - 16]).rotateLeft(1)
            var a = h0
            var b = h1
            var c = h2
            var d = h3
            var e = h4
            for (i in 0 until 80) {
                val (mix, constant) = when (i / 20) {
                    0 -> ((b and c) or (b.inv() and d)) to 0x5A827999
                    1 -> (b xor c xor d) to 0x6ED9EBA1
                    2 -> ((b and c) or (b and d) or (c and d)) to 0x8F1BBCDC.toInt()
                    else -> (b xor c xor d) to 0xCA62C1D6.toInt()
                }
                val next = a.rotateLeft(5) + mix + e + constant + words[i]
                e = d
                d = c
                c = b.rotateLeft(30)
                b = a
                a = next
            }
            h0 += a
            h1 += b
            h2 += c
            h3 += d
            h4 += e
        }
        val output = ByteArray(20)
        for ((index, word) in intArrayOf(h0, h1, h2, h3, h4).withIndex()) {
            for (i in 0 until 4) output[4 * index + i] = (word ushr (24 - 8 * i)).toByte()
        }
        return output
    }
}
