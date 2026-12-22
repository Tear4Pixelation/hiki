package io.hiki.app.accounts

import kotlin.io.encoding.Base64

/**
 * PKCE for the app sign-in through the system browser (A36, RFC 7636, method `S256`): the app keeps [verifier] and
 * sends only [challenge] (`base64url(SHA-256(verifier))`, no padding) to `/login/app`; the token exchange proves it is
 * the same app by sending the verifier. Never logged.
 */
class Pkce private constructor(val verifier: String, val challenge: String) {
    override fun toString(): String = "Pkce(…)"

    companion object {
        /** Bytes of randomness in a verifier: 32 gives the 43-character verifier RFC 7636 §4.1 recommends. */
        const val VERIFIER_BYTES = 32

        /** A verifier from [randomBytes] (at least 32 bytes from a CSPRNG) and its challenge. */
        fun create(randomBytes: ByteArray): Pkce {
            require(randomBytes.size >= VERIFIER_BYTES) { "a PKCE verifier needs at least $VERIFIER_BYTES random bytes" }
            val verifier = base64Url.encode(randomBytes)
            return Pkce(verifier, challengeOf(verifier))
        }

        /** The `S256` challenge of [verifier]. */
        fun challengeOf(verifier: String): String = base64Url.encode(Sha256.digest(verifier.encodeToByteArray()))

        /** base64url without padding (RFC 4648 §5, as RFC 7636 requires). */
        internal val base64Url: Base64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
    }
}

/**
 * SHA-256 (FIPS 180-4) in plain Kotlin, for the PKCE challenge on every platform without a crypto dependency (the
 * web's SubtleCrypto is asynchronous and the JVM's `MessageDigest` isn't common code). Tested against the FIPS
 * vectors and RFC 7636's example.
 */
object Sha256 {
    private val roundConstants: IntArray = words(
        "428a2f98 71374491 b5c0fbcf e9b5dba5 3956c25b 59f111f1 923f82a4 ab1c5ed5 " +
            "d807aa98 12835b01 243185be 550c7dc3 72be5d74 80deb1fe 9bdc06a7 c19bf174 " +
            "e49b69c1 efbe4786 0fc19dc6 240ca1cc 2de92c6f 4a7484aa 5cb0a9dc 76f988da " +
            "983e5152 a831c66d b00327c8 bf597fc7 c6e00bf3 d5a79147 06ca6351 14292967 " +
            "27b70a85 2e1b2138 4d2c6dfc 53380d13 650a7354 766a0abb 81c2c92e 92722c85 " +
            "a2bfe8a1 a81a664b c24b8b70 c76c51a3 d192e819 d6990624 f40e3585 106aa070 " +
            "19a4c116 1e376c08 2748774c 34b0bcb5 391c0cb3 4ed8aa4a 5b9cca4f 682e6ff3 " +
            "748f82ee 78a5636f 84c87814 8cc70208 90befffa a4506ceb bef9a3f7 c67178f2",
    )
    private val initialState: IntArray = words("6a09e667 bb67ae85 3c6ef372 a54ff53a 510e527f 9b05688c 1f83d9ab 5be0cd19")

    private fun words(hex: String): IntArray = hex.split(' ').map { it.toLong(16).toInt() }.toIntArray()

    fun digest(message: ByteArray): ByteArray {
        val state = initialState.copyOf()
        val bitLength = message.size.toLong() * 8
        val paddedLength = ((message.size + 9 + 63) / 64) * 64
        val padded = ByteArray(paddedLength)
        message.copyInto(padded)
        padded[message.size] = 0x80.toByte()
        for (i in 0 until 8) padded[paddedLength - 1 - i] = (bitLength ushr (8 * i)).toByte()
        val schedule = IntArray(64)
        for (blockStart in 0 until paddedLength step 64) {
            for (i in 0 until 16) {
                val offset = blockStart + i * 4
                schedule[i] = ((padded[offset].toInt() and 0xff) shl 24) or ((padded[offset + 1].toInt() and 0xff) shl 16) or
                    ((padded[offset + 2].toInt() and 0xff) shl 8) or (padded[offset + 3].toInt() and 0xff)
            }
            for (i in 16 until 64) {
                val earlier = schedule[i - 15]
                val recent = schedule[i - 2]
                val sigma0 = earlier.rotateRight(7) xor earlier.rotateRight(18) xor (earlier ushr 3)
                val sigma1 = recent.rotateRight(17) xor recent.rotateRight(19) xor (recent ushr 10)
                schedule[i] = schedule[i - 16] + sigma0 + schedule[i - 7] + sigma1
            }
            // The eight working variables (FIPS 180-4's a…h) as working[0]…working[7].
            val working = state.copyOf()
            for (i in 0 until 64) {
                val fifth = working[4]
                val first = working[0]
                val bigSigma1 = fifth.rotateRight(6) xor fifth.rotateRight(11) xor fifth.rotateRight(25)
                val choice = (fifth and working[5]) xor (fifth.inv() and working[6])
                val temporary1 = working[7] + bigSigma1 + choice + roundConstants[i] + schedule[i]
                val bigSigma0 = first.rotateRight(2) xor first.rotateRight(13) xor first.rotateRight(22)
                val majority = (first and working[1]) xor (first and working[2]) xor (working[1] and working[2])
                val temporary2 = bigSigma0 + majority
                for (slot in 7 downTo 1) working[slot] = working[slot - 1]
                working[4] += temporary1
                working[0] = temporary1 + temporary2
            }
            for (slot in 0 until 8) state[slot] += working[slot]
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
}
