package io.hiki.server.crypto

import io.hiki.server.FeedCursor
import io.hiki.server.FeedCursorSealer
import io.hiki.server.newServerSecret
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/**
 * The AEAD behind sealed cursors (accounts.md §11.4 "Crypto": AEAD round trip and tamper; cursor sealing), on every
 * target: Tink on the JVM, libsodium on native, the same bytes.
 */
class XChaCha20Poly1305Test {
    private fun hex(text: String): ByteArray = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    /** draft-irtf-cfrg-xchacha-03, A.3.1: the AEAD_XChaCha20_Poly1305 test vector, opened. */
    @Test
    fun theStandardTestVectorOpens() {
        val key = hex("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f")
        val nonce = hex("404142434445464748494a4b4c4d4e4f5051525354555657")
        val associatedData = hex("50515253c0c1c2c3c4c5c6c7")
        val plaintext = "Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it."
        val ciphertext = hex(
            "bd6d179d3e83d43b9576579493c0e939572a1700252bfaccbed2902c21396cbb731c7f1b0b4aa6440bf3a82f4eda7e39ae64c6708c54c216cb96b72e1213b452" +
                "2f8c9ba40db5d945b11b69b982c1bb9e3f3fac2bc369488f76b2383565d3fff921f9664c97637da9768812f615c68b13b52e",
        )
        val tag = hex("c0875924c1c7987947deafd8780acf49")
        val opened = XChaCha20Poly1305.open(key, nonce + ciphertext + tag, associatedData)
        assertEquals(plaintext, opened?.decodeToString())
    }

    @Test
    fun sealThenOpenAndTamperingFails() {
        val key = secureRandomBytes(XCHACHA20_POLY1305_KEY_BYTES)
        val message = "cursor".encodeToByteArray()
        val sealed = XChaCha20Poly1305.seal(key, message, "ad".encodeToByteArray())
        assertEquals(XCHACHA20_POLY1305_NONCE_BYTES + message.size + XCHACHA20_POLY1305_TAG_BYTES, sealed.size)
        assertContentEquals(message, XChaCha20Poly1305.open(key, sealed, "ad".encodeToByteArray()))
        assertNotEquals(sealed.toList(), XChaCha20Poly1305.seal(key, message, "ad".encodeToByteArray()).toList(), "a fresh nonce each time")
        val tampered = sealed.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertNull(XChaCha20Poly1305.open(key, tampered, "ad".encodeToByteArray()))
        assertNull(XChaCha20Poly1305.open(key, sealed, "other".encodeToByteArray()), "bound to its associated data")
        assertNull(XChaCha20Poly1305.open(secureRandomBytes(32), sealed, "ad".encodeToByteArray()), "bound to its key")
        assertNull(XChaCha20Poly1305.open(key, sealed.copyOf(10), "ad".encodeToByteArray()))
        assertContentEquals(ByteArray(0), XChaCha20Poly1305.open(key, XChaCha20Poly1305.seal(key, ByteArray(0), ByteArray(0)), ByteArray(0)))
    }

    @Test
    fun cursorsAreFixedLengthAndBoundToWorkspaceAndIncarnation() {
        val secret = newServerSecret()
        val sealer = FeedCursorSealer(secret, "workspace", "incarnation-1")
        val cursor = FeedCursor("01890a5d-ac96-7a3b-8c4d-0123456789ab", generation = 3, throughSequence = 41, confirmedDeviceSequence = 7)
        val sealed = sealer.seal(cursor)
        assertEquals(108, sealed.length)
        assertEquals(sealed.length, sealer.seal(cursor.copy(throughSequence = Long.MAX_VALUE)).length)
        assertEquals(cursor, sealer.open(sealed))
        assertNull(FeedCursorSealer(secret, "workspace", "incarnation-2").open(sealed), "a restore refuses every older cursor")
        assertNull(FeedCursorSealer(secret, "another", "incarnation-1").open(sealed))
        assertNull(FeedCursorSealer(newServerSecret(), "workspace", "incarnation-1").open(sealed))
        assertNull(sealer.open("not a cursor"))
        assertNull(sealer.open(""))
        assertNull(sealer.open(null))
    }
}
