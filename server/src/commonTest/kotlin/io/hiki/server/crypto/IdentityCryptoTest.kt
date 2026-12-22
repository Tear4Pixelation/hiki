package io.hiki.server.crypto

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The identity crypto of accounts.md §11.4 "Crypto" on every target (libsodium on native, the JVM's libraries there):
 * SHA-256, HMAC, SHA-1, TOTP (RFC 6238, window, replay), base32, Argon2id and its PHC strings.
 */
class IdentityCryptoTest {
    private fun hex(text: String): ByteArray = text.hexToBytesOrNull()!!

    @Test
    fun sha256MatchesFips180Vectors() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", sha256("abc".encodeToByteArray()).toHex())
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", sha256(ByteArray(0)).toHex())
    }

    @Test
    fun sha1MatchesFips180Vectors() {
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", Sha1.digest("abc".encodeToByteArray()).toHex())
        assertEquals("da39a3ee5e6b4b0d3255bfef95601890afd80709", Sha1.digest(ByteArray(0)).toHex())
        assertEquals(
            "84983e441c3bd26ebaae4aa1f95129e5e54670f1",
            Sha1.digest("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq".encodeToByteArray()).toHex(),
        )
        assertEquals("34aa973cd4c4daa4f61eeb2bdbad27316534016f", Sha1.digest(ByteArray(1_000_000) { 'a'.code.toByte() }).toHex())
    }

    @Test
    fun hmacMatchesRfc2202AndRfc4231() {
        assertEquals("b617318655057264e28bc0b6fb378c8ef146be00", hmacSha1(ByteArray(20) { 0x0b }, "Hi There".encodeToByteArray()).toHex())
        assertEquals(
            "effcdf6ae5eb2fa2d27416d5f184df9c259a7c79",
            hmacSha1("Jefe".encodeToByteArray(), "what do ya want for nothing?".encodeToByteArray()).toHex(),
        )
        assertEquals(
            "aa4ae5e15272d00e95705637ce8a3b55ed402112",
            hmacSha1(ByteArray(80) { 0xaa.toByte() }, "Test Using Larger Than Block-Size Key - Hash Key First".encodeToByteArray()).toHex(),
        )
        assertEquals(
            "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
            hmacSha256("Jefe".encodeToByteArray(), "what do ya want for nothing?".encodeToByteArray()).toHex(),
        )
    }

    @Test
    fun constantTimeEqualsComparesContentAndLength() {
        assertTrue(constantTimeEquals(byteArrayOf(1, 2, 3), byteArrayOf(1, 2, 3)))
        assertFalse(constantTimeEquals(byteArrayOf(1, 2, 3), byteArrayOf(1, 2, 4)))
        assertFalse(constantTimeEquals(byteArrayOf(1, 2, 3), byteArrayOf(1, 2, 3, 0)))
        assertFalse(constantTimeEquals(ByteArray(0), byteArrayOf(0)))
    }

    /** RFC 4226 Appendix D: HOTP values for counters 0–9 (TOTP is HOTP of the step). */
    @Test
    fun hotpMatchesRfc4226() {
        val secret = "12345678901234567890".encodeToByteArray()
        val expected = listOf("755224", "287082", "359152", "969429", "338314", "254676", "287922", "162583", "399871", "520489")
        for ((counter, code) in expected.withIndex()) assertEquals(code, Totp.codeAt(secret, counter.toLong()), "counter $counter")
    }

    /** RFC 6238 Appendix B, SHA-1, 8 digits. */
    @Test
    fun totpMatchesRfc6238() {
        val secret = "12345678901234567890".encodeToByteArray()
        val vectors = listOf(
            59L to "94287082", 1_111_111_109L to "07081804", 1_111_111_111L to "14050471",
            1_234_567_890L to "89005924", 2_000_000_000L to "69279037", 20_000_000_000L to "65353130",
        )
        for ((time, code) in vectors) assertEquals(code, Totp.codeAt(secret, Totp.stepAt(time), digits = 8), "T=$time")
    }

    @Test
    fun totpAcceptsTheWindowAndRefusesReplays() {
        val secret = ByteArray(Totp.SECRET_BYTES) { it.toByte() }
        val now = 1_700_000_000L
        val step = Totp.stepAt(now)
        assertEquals(step, Totp.verify(secret, Totp.codeAt(secret, step), now, lastAcceptedStep = null))
        assertEquals(step - 1, Totp.verify(secret, Totp.codeAt(secret, step - 1), now, null), "previous step")
        assertEquals(step + 1, Totp.verify(secret, Totp.codeAt(secret, step + 1), now, null), "next step")
        assertNull(Totp.verify(secret, Totp.codeAt(secret, step - 2), now, null), "two steps old")
        assertNull(Totp.verify(secret, Totp.codeAt(secret, step + 2), now, null), "two steps ahead")
        // Replay: a code for the last accepted step, or an earlier one, is refused even inside the window.
        assertNull(Totp.verify(secret, Totp.codeAt(secret, step), now, lastAcceptedStep = step))
        assertNull(Totp.verify(secret, Totp.codeAt(secret, step - 1), now, lastAcceptedStep = step))
        assertEquals(step + 1, Totp.verify(secret, Totp.codeAt(secret, step + 1), now, lastAcceptedStep = step))
        assertNull(Totp.verify(secret, "12345", now, null), "too short")
        assertNull(Totp.verify(secret, "abcdef", now, null), "not digits")
        assertEquals(step, Totp.verify(secret, Totp.codeAt(secret, step).chunked(3).joinToString(" "), now, null), "spaces are ignored")
    }

    @Test
    fun keyUriNamesIssuerAccountAndSecret() {
        val uri = Totp.keyUri(ByteArray(20) { 0 }, "Hiki hiki.example.com", "ada")
        assertEquals(
            "otpauth://totp/Hiki%20hiki.example.com%3Aada?secret=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&issuer=Hiki%20hiki.example.com" +
                "&algorithm=SHA1&digits=6&period=30",
            uri,
        )
    }

    /** RFC 4648 §10 (without padding). */
    @Test
    fun base32MatchesRfc4648() {
        val vectors = listOf("" to "", "f" to "MY", "fo" to "MZXQ", "foo" to "MZXW6", "foob" to "MZXW6YQ", "fooba" to "MZXW6YTB", "foobar" to "MZXW6YTBOI")
        for ((plain, encoded) in vectors) {
            assertEquals(encoded, Base32.encode(plain.encodeToByteArray()))
            assertEquals(plain, Base32.decode(encoded)!!.decodeToString())
            assertEquals(plain, Base32.decode(encoded.lowercase())!!.decodeToString(), "case is ignored")
        }
        assertEquals("foobar", Base32.decode("MZXW-6YTB OI")!!.decodeToString(), "dashes and spaces are ignored")
        assertNull(Base32.decode("MZXW1"), "1 is not in the alphabet")
    }

    /**
     * Argon2id with the server's real parameters (m = 19 MiB, t = 2, p = 1) and a 16-byte salt: the same bytes on every
     * target. The expected value was computed with Bouncy Castle on the JVM, which `Argon2JvmTest` checks against RFC
     * 9106's vector; libsodium on native must agree.
     */
    @Test
    fun argon2idGivesTheSameBytesOnEveryTarget() {
        val salt = ByteArray(Argon2Cost.SALT_BYTES) { (it + 1).toByte() }
        val hash = argon2id("correct horse battery staple".encodeToByteArray(), salt, Argon2Cost.DEFAULT)
        assertEquals(ARGON2ID_SHARED_VECTOR, hash.toHex())
        val cheap = argon2id("password".encodeToByteArray(), ByteArray(16) { 0x02 }, Argon2Cost(memoryKiB = 64, iterations = 1))
        assertEquals(ARGON2ID_CHEAP_VECTOR, cheap.toHex())
    }

    @Test
    fun phcStringsRoundTripAndRefuseNonsense() {
        val salt = ByteArray(16) { it.toByte() }
        val hash = ByteArray(32) { (255 - it).toByte() }
        val encoded = PhcString.encode(Argon2Cost.DEFAULT, salt, hash)
        assertTrue(encoded.startsWith("\$argon2id\$v=19\$m=19456,t=2,p=1\$"), encoded)
        assertFalse('=' in encoded.substringAfterLast("p=1"), "no base64 padding")
        val parsed = assertNotNull(PhcString.parse(encoded))
        assertEquals(Argon2Cost.DEFAULT, parsed.cost)
        assertContentEquals(salt, parsed.salt)
        assertContentEquals(hash, parsed.hash)
        for (bad in listOf(
            "", "plain", "\$argon2i\$v=19\$m=19456,t=2,p=1\$AAAAAAAAAAAAAAAAAAAAAA\$AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "\$argon2id\$v=16\$m=19456,t=2,p=1\$AAAAAAAAAAAAAAAAAAAAAA\$AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "\$argon2id\$v=19\$m=99999999,t=2,p=1\$AAAAAAAAAAAAAAAAAAAAAA\$AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "\$argon2id\$v=19\$m=19456,t=2\$AAAAAAAAAAAAAAAAAAAAAA\$AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "\$argon2id\$v=19\$m=19456,t=2,p=1\$!!!\$AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
        )) {
            assertNull(PhcString.parse(bad), bad)
        }
        assertTrue(Argon2Cost(memoryKiB = 64, iterations = 1).isWeakerThan(Argon2Cost.DEFAULT))
        assertFalse(Argon2Cost.DEFAULT.isWeakerThan(Argon2Cost.DEFAULT))
    }

    companion object {
        /** Bouncy Castle 1.87, Argon2id v19, m=19456, t=2, p=1, salt 01…10, "correct horse battery staple". */
        const val ARGON2ID_SHARED_VECTOR = "bbb1e441cf0d144c88d5f19af607ebec32149ef8bf50cfec691757726b1b90c0"

        /** Bouncy Castle 1.87, Argon2id v19, m=64, t=1, p=1, salt 16 × 0x02, "password". */
        const val ARGON2ID_CHEAP_VECTOR = "74918277366de18108628ffd064a70ba7976d61e72c89c22a835fc81897567e0"
    }
}
