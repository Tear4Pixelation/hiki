package io.hiki.core.files

/**
 * SHA-256 (FIPS 180-4) in plain Kotlin, for file ids ([FileIds]) and content addresses on every platform (the server's
 * own `crypto.sha256` is server-only). Not constant-time; it hashes public data only.
 */
object Sha256 {
    private val ROUND_CONSTANTS: IntArray = longArrayOf(
        0x428a2f98L, 0x71374491L, 0xb5c0fbcfL, 0xe9b5dba5L, 0x3956c25bL, 0x59f111f1L, 0x923f82a4L, 0xab1c5ed5L,
        0xd807aa98L, 0x12835b01L, 0x243185beL, 0x550c7dc3L, 0x72be5d74L, 0x80deb1feL, 0x9bdc06a7L, 0xc19bf174L,
        0xe49b69c1L, 0xefbe4786L, 0x0fc19dc6L, 0x240ca1ccL, 0x2de92c6fL, 0x4a7484aaL, 0x5cb0a9dcL, 0x76f988daL,
        0x983e5152L, 0xa831c66dL, 0xb00327c8L, 0xbf597fc7L, 0xc6e00bf3L, 0xd5a79147L, 0x06ca6351L, 0x14292967L,
        0x27b70a85L, 0x2e1b2138L, 0x4d2c6dfcL, 0x53380d13L, 0x650a7354L, 0x766a0abbL, 0x81c2c92eL, 0x92722c85L,
        0xa2bfe8a1L, 0xa81a664bL, 0xc24b8b70L, 0xc76c51a3L, 0xd192e819L, 0xd6990624L, 0xf40e3585L, 0x106aa070L,
        0x19a4c116L, 0x1e376c08L, 0x2748774cL, 0x34b0bcb5L, 0x391c0cb3L, 0x4ed8aa4aL, 0x5b9cca4fL, 0x682e6ff3L,
        0x748f82eeL, 0x78a5636fL, 0x84c87814L, 0x8cc70208L, 0x90befffaL, 0xa4506cebL, 0xbef9a3f7L, 0xc67178f2L,
    ).map { it.toInt() }.toIntArray()

    /** The 32-byte digest of [input]. */
    fun digest(input: ByteArray): ByteArray {
        val state = longArrayOf(
            0x6a09e667L, 0xbb67ae85L, 0x3c6ef372L, 0xa54ff53aL, 0x510e527fL, 0x9b05688cL, 0x1f83d9abL, 0x5be0cd19L,
        ).map { it.toInt() }.toIntArray()
        val bitLength = input.size.toLong() * 8
        val paddedLength = ((input.size + 9 + 63) / 64) * 64
        val padded = ByteArray(paddedLength)
        input.copyInto(padded)
        padded[input.size] = 0x80.toByte()
        for (i in 0 until 8) padded[paddedLength - 1 - i] = (bitLength ushr (8 * i)).toByte()
        val schedule = IntArray(64)
        for (chunkStart in 0 until paddedLength step 64) {
            for (i in 0 until 16) {
                val at = chunkStart + i * 4
                schedule[i] = ((padded[at].toInt() and 0xFF) shl 24) or ((padded[at + 1].toInt() and 0xFF) shl 16) or
                    ((padded[at + 2].toInt() and 0xFF) shl 8) or (padded[at + 3].toInt() and 0xFF)
            }
            for (i in 16 until 64) {
                val early = schedule[i - 15]
                val late = schedule[i - 2]
                val sigma0 = early.rotateRight(7) xor early.rotateRight(18) xor (early ushr 3)
                val sigma1 = late.rotateRight(17) xor late.rotateRight(19) xor (late ushr 10)
                schedule[i] = schedule[i - 16] + sigma0 + schedule[i - 7] + sigma1
            }
            var first = state[0]
            var second = state[1]
            var third = state[2]
            var fourth = state[3]
            var fifth = state[4]
            var sixth = state[5]
            var seventh = state[6]
            var eighth = state[7]
            for (i in 0 until 64) {
                val sum1 = fifth.rotateRight(6) xor fifth.rotateRight(11) xor fifth.rotateRight(25)
                val choice = (fifth and sixth) xor (fifth.inv() and seventh)
                val temporary1 = eighth + sum1 + choice + ROUND_CONSTANTS[i] + schedule[i]
                val sum0 = first.rotateRight(2) xor first.rotateRight(13) xor first.rotateRight(22)
                val majority = (first and second) xor (first and third) xor (second and third)
                val temporary2 = sum0 + majority
                eighth = seventh
                seventh = sixth
                sixth = fifth
                fifth = fourth + temporary1
                fourth = third
                third = second
                second = first
                first = temporary1 + temporary2
            }
            state[0] += first
            state[1] += second
            state[2] += third
            state[3] += fourth
            state[4] += fifth
            state[5] += sixth
            state[6] += seventh
            state[7] += eighth
        }
        val digest = ByteArray(32)
        for (i in 0 until 8) {
            digest[i * 4] = (state[i] ushr 24).toByte()
            digest[i * 4 + 1] = (state[i] ushr 16).toByte()
            digest[i * 4 + 2] = (state[i] ushr 8).toByte()
            digest[i * 4 + 3] = state[i].toByte()
        }
        return digest
    }

    /** [digest] as 64 lowercase hex digits. */
    fun hex(input: ByteArray): String = digest(input).toHexString()
}

/** Lowercase hex of these bytes. */
internal fun ByteArray.toHexString(): String {
    val digits = "0123456789abcdef"
    val builder = StringBuilder(size * 2)
    for (byte in this) {
        builder.append(digits[(byte.toInt() ushr 4) and 0xF])
        builder.append(digits[byte.toInt() and 0xF])
    }
    return builder.toString()
}

/** The bytes of [hex] (lowercase or uppercase digits, even length), or null if it isn't hex. */
internal fun bytesOfHex(hex: String): ByteArray? {
    if (hex.length % 2 != 0) return null
    val bytes = ByteArray(hex.length / 2)
    for (i in bytes.indices) {
        val high = hex[i * 2].digitToIntOrNull(16) ?: return null
        val low = hex[i * 2 + 1].digitToIntOrNull(16) ?: return null
        bytes[i] = ((high shl 4) or low).toByte()
    }
    return bytes
}
