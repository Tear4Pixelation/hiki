package io.hiki.server.admin.backups

/**
 * SHA-256 (FIPS 180-4) fed in chunks, for backup files of any size (a manifest's checksums, A33) without holding a
 * file in memory: the platform `sha256()` hashes one array. Common Kotlin, so the JVM and native servers agree; checked
 * against the platform hash in `BackupArchiveTest`.
 */
internal class StreamingSha256 {
    private val state = INITIAL.copyOf()
    private val block = ByteArray(64)
    private var blockLength = 0
    private var totalBytes = 0L
    private val schedule = IntArray(64)

    fun update(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        var position = offset
        val end = offset + length
        totalBytes += length
        while (position < end) {
            val take = minOf(64 - blockLength, end - position)
            bytes.copyInto(block, blockLength, position, position + take)
            blockLength += take
            position += take
            if (blockLength == 64) {
                compress()
                blockLength = 0
            }
        }
    }

    /** The digest; the instance can't be used afterwards. */
    fun digest(): ByteArray {
        val bitLength = totalBytes * 8
        block[blockLength++] = 0x80.toByte()
        if (blockLength > 56) {
            block.fill(0, blockLength, 64)
            compress()
            blockLength = 0
        }
        block.fill(0, blockLength, 56)
        for (i in 0 until 8) block[56 + i] = (bitLength ushr (56 - 8 * i)).toByte()
        compress()
        val output = ByteArray(32)
        for (i in 0 until 8) {
            output[4 * i] = (state[i] ushr 24).toByte()
            output[4 * i + 1] = (state[i] ushr 16).toByte()
            output[4 * i + 2] = (state[i] ushr 8).toByte()
            output[4 * i + 3] = state[i].toByte()
        }
        return output
    }

    private fun compress() {
        for (i in 0 until 16) {
            schedule[i] = ((block[4 * i].toInt() and 0xff) shl 24) or ((block[4 * i + 1].toInt() and 0xff) shl 16) or
                ((block[4 * i + 2].toInt() and 0xff) shl 8) or (block[4 * i + 3].toInt() and 0xff)
        }
        for (i in 16 until 64) {
            val previous15 = schedule[i - 15]
            val previous2 = schedule[i - 2]
            val sigma0 = previous15.rotateRight(7) xor previous15.rotateRight(18) xor (previous15 ushr 3)
            val sigma1 = previous2.rotateRight(17) xor previous2.rotateRight(19) xor (previous2 ushr 10)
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
            val upperSigma1 = fifth.rotateRight(6) xor fifth.rotateRight(11) xor fifth.rotateRight(25)
            val choose = (fifth and sixth) xor (fifth.inv() and seventh)
            val temporary1 = eighth + upperSigma1 + choose + ROUND_CONSTANTS[i] + schedule[i]
            val upperSigma0 = first.rotateRight(2) xor first.rotateRight(13) xor first.rotateRight(22)
            val majority = (first and second) xor (first and third) xor (second and third)
            val temporary2 = upperSigma0 + majority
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

    private companion object {
        val INITIAL = intArrayOf(
            0x6a09e667, -0x4498517b, 0x3c6ef372, -0x5ab00ac6, 0x510e527f, -0x64fa9774, 0x1f83d9ab, 0x5be0cd19,
        )
        val ROUND_CONSTANTS = longArrayOf(
            0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
            0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
            0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
            0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
            0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
            0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
            0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
            0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
        ).map { it.toInt() }.toIntArray()
    }
}

/** Lowercase hex of [bytes]. */
internal fun hexOf(bytes: ByteArray): String = bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
