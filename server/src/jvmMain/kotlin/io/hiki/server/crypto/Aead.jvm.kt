package io.hiki.server.crypto

import java.security.GeneralSecurityException
import java.security.SecureRandom

/** Google Tink's XChaCha20-Poly1305 (a vetted implementation; output `nonce ‖ ciphertext ‖ tag`, like libsodium's). */
internal actual object XChaCha20Poly1305 {
    actual fun seal(key: ByteArray, plaintext: ByteArray, associatedData: ByteArray): ByteArray {
        require(key.size == XCHACHA20_POLY1305_KEY_BYTES) { "the key must be 32 bytes" }
        return com.google.crypto.tink.subtle.XChaCha20Poly1305(key).encrypt(plaintext, associatedData)
    }

    actual fun open(key: ByteArray, sealed: ByteArray, associatedData: ByteArray): ByteArray? {
        require(key.size == XCHACHA20_POLY1305_KEY_BYTES) { "the key must be 32 bytes" }
        if (sealed.size < XCHACHA20_POLY1305_NONCE_BYTES + XCHACHA20_POLY1305_TAG_BYTES) return null
        return try {
            com.google.crypto.tink.subtle.XChaCha20Poly1305(key).decrypt(sealed, associatedData)
        } catch (failure: GeneralSecurityException) {
            null
        }
    }
}

private val secureRandom = SecureRandom()

internal actual fun secureRandomBytes(count: Int): ByteArray = ByteArray(count).also(secureRandom::nextBytes)
