package io.hiki.server.crypto

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Bouncy Castle's Argon2id against the published vectors the native implementation can't take (it has one lane, a
 * 16-byte salt and no secret or associated data): RFC 9106 §5.3 and the reference implementation's `test.c`. The
 * shared vector in [IdentityCryptoTest] was computed with this implementation, so both targets are anchored to them.
 */
class Argon2JvmTest {
    @Test
    fun rfc9106Argon2idVector() {
        val tag = argon2idWithExtras(
            password = ByteArray(32) { 0x01 },
            salt = ByteArray(16) { 0x02 },
            cost = Argon2Cost(memoryKiB = 32, iterations = 3, parallelism = 4, hashBytes = 32),
            secret = ByteArray(8) { 0x03 },
            associatedData = ByteArray(12) { 0x04 },
        )
        assertEquals("0d640df58d78766c08c037a34a8b53c9d01ef0452d75b65eb52520e96b01e659", tag.toHex())
    }

    /** phc-winner-argon2 `src/test.c`, Argon2id v0x13, t=2, m=2^16, p=1, "password", "somesalt". */
    @Test
    fun referenceImplementationVector() {
        val hash = argon2id("password".encodeToByteArray(), "somesalt".encodeToByteArray(), Argon2Cost(memoryKiB = 65_536, iterations = 2))
        assertEquals("09316115d5cf24ed5a15a31a3ba326e5cf32edc24702987c02b6566f61913cf7", hash.toHex())
    }
}
