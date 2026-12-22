package io.hiki.server.crypto

/**
 * XChaCha20-Poly1305 (IETF) authenticated encryption, the server's one AEAD (accounts.md A18: sealed cursors; later
 * A33's encrypted secrets). Never implemented here: the native server calls **libsodium**
 * (`crypto_aead_xchacha20poly1305_ietf_*`, linked statically), the JVM server **Google Tink**'s
 * `XChaCha20Poly1305`. Both produce the same bytes: `nonce (24) ‖ ciphertext ‖ tag (16)`, the nonce random per seal
 * (192 bits: random nonces never collide in practice, which is why the X variant is used).
 */
internal expect object XChaCha20Poly1305 {
    /** Encrypts [plaintext] under the 32-byte [key], binding [associatedData]. Returns nonce ‖ ciphertext ‖ tag. */
    fun seal(key: ByteArray, plaintext: ByteArray, associatedData: ByteArray): ByteArray

    /**
     * The plaintext of [sealed] (as [seal] returns it) under [key] and [associatedData], or null if it was not sealed
     * with exactly these (tampered, truncated, another key or other associated data).
     */
    fun open(key: ByteArray, sealed: ByteArray, associatedData: ByteArray): ByteArray?
}

/** [count] bytes from the platform's CSPRNG (libsodium's `randombytes_buf` on native, `SecureRandom` on the JVM). */
internal expect fun secureRandomBytes(count: Int): ByteArray

internal const val XCHACHA20_POLY1305_KEY_BYTES = 32
internal const val XCHACHA20_POLY1305_NONCE_BYTES = 24
internal const val XCHACHA20_POLY1305_TAG_BYTES = 16
