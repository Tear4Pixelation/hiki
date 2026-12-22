package io.hiki.server.crypto

import io.hiki.server.sodium.crypto_aead_xchacha20poly1305_ietf_decrypt
import io.hiki.server.sodium.crypto_aead_xchacha20poly1305_ietf_encrypt
import io.hiki.server.sodium.randombytes_buf
import io.hiki.server.sodium.sodium_init
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value

/**
 * libsodium's `crypto_aead_xchacha20poly1305_ietf_*`, linked statically into the native executables (see
 * `server/build.gradle.kts`, `buildLibsodiumStaticLibrary…`).
 */
@OptIn(ExperimentalForeignApi::class)
internal actual object XChaCha20Poly1305 {
    actual fun seal(key: ByteArray, plaintext: ByteArray, associatedData: ByteArray): ByteArray {
        require(key.size == XCHACHA20_POLY1305_KEY_BYTES) { "the key must be 32 bytes" }
        Sodium.ensureInitialized()
        val nonce = secureRandomBytes(XCHACHA20_POLY1305_NONCE_BYTES)
        val ciphertext = ByteArray(plaintext.size + XCHACHA20_POLY1305_TAG_BYTES)
        // A pinned empty array has no address: pass a one-byte stand-in with length 0.
        val message = plaintext.orStandIn()
        val associated = associatedData.orStandIn()
        memScoped {
            val written = alloc<ULongVar>()
            val result = ciphertext.usePinned { output ->
                message.usePinned { input ->
                    associated.usePinned { extra ->
                        nonce.usePinned { publicNonce ->
                            key.usePinned { secret ->
                                crypto_aead_xchacha20poly1305_ietf_encrypt(
                                    output.addressOf(0).reinterpret(), written.ptr,
                                    input.addressOf(0).reinterpret(), plaintext.size.toULong(),
                                    extra.addressOf(0).reinterpret(), associatedData.size.toULong(),
                                    null, publicNonce.addressOf(0).reinterpret(), secret.addressOf(0).reinterpret(),
                                )
                            }
                        }
                    }
                }
            }
            check(result == 0 && written.value == ciphertext.size.toULong()) { "libsodium encryption failed" }
        }
        return nonce + ciphertext
    }

    actual fun open(key: ByteArray, sealed: ByteArray, associatedData: ByteArray): ByteArray? {
        require(key.size == XCHACHA20_POLY1305_KEY_BYTES) { "the key must be 32 bytes" }
        if (sealed.size < XCHACHA20_POLY1305_NONCE_BYTES + XCHACHA20_POLY1305_TAG_BYTES) return null
        Sodium.ensureInitialized()
        val nonce = sealed.copyOfRange(0, XCHACHA20_POLY1305_NONCE_BYTES)
        val ciphertext = sealed.copyOfRange(XCHACHA20_POLY1305_NONCE_BYTES, sealed.size)
        val plaintextSize = ciphertext.size - XCHACHA20_POLY1305_TAG_BYTES
        val plaintext = ByteArray(maxOf(plaintextSize, 1))
        val associated = associatedData.orStandIn()
        val result = memScoped {
            val written = alloc<ULongVar>()
            plaintext.usePinned { output ->
                ciphertext.usePinned { input ->
                    associated.usePinned { extra ->
                        nonce.usePinned { publicNonce ->
                            key.usePinned { secret ->
                                crypto_aead_xchacha20poly1305_ietf_decrypt(
                                    output.addressOf(0).reinterpret(), written.ptr, null,
                                    input.addressOf(0).reinterpret(), ciphertext.size.toULong(),
                                    extra.addressOf(0).reinterpret(), associatedData.size.toULong(),
                                    publicNonce.addressOf(0).reinterpret(), secret.addressOf(0).reinterpret(),
                                )
                            }
                        }
                    }
                }
            }
        }
        return if (result == 0) plaintext.copyOf(plaintextSize) else null
    }

    private fun ByteArray.orStandIn(): ByteArray = if (isEmpty()) ByteArray(1) else this
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun secureRandomBytes(count: Int): ByteArray {
    Sodium.ensureInitialized()
    val bytes = ByteArray(count)
    if (count == 0) return bytes
    bytes.usePinned { pinned -> randombytes_buf(pinned.addressOf(0), count.toULong()) }
    return bytes
}

@OptIn(ExperimentalForeignApi::class)
internal object Sodium {
    // sodium_init is idempotent and thread-safe; 1 means "already initialized".
    private val initialized: Boolean = sodium_init() >= 0

    fun ensureInitialized() = check(initialized) { "libsodium could not be initialized" }
}
