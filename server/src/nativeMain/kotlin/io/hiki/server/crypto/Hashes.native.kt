package io.hiki.server.crypto

import io.hiki.server.sodium.crypto_hash_sha256
import io.hiki.server.sodium.crypto_pwhash
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned

/** libsodium's `crypto_hash_sha256`. */
@OptIn(ExperimentalForeignApi::class)
internal actual fun sha256(input: ByteArray): ByteArray {
    Sodium.ensureInitialized()
    val output = ByteArray(SHA256_BYTES)
    // A pinned empty array has no address: pass a one-byte stand-in with length 0.
    val message = if (input.isEmpty()) ByteArray(1) else input
    val result = output.usePinned { out ->
        message.usePinned { inputBytes ->
            crypto_hash_sha256(out.addressOf(0).reinterpret(), inputBytes.addressOf(0).reinterpret(), input.size.toULong())
        }
    }
    check(result == 0) { "libsodium SHA-256 failed" }
    return output
}

/** libsodium's `crypto_pwhash` with `crypto_pwhash_ALG_ARGON2ID13`: one lane, a 16-byte salt. */
@OptIn(ExperimentalForeignApi::class)
internal actual fun argon2id(password: ByteArray, salt: ByteArray, cost: Argon2Cost): ByteArray {
    require(cost.parallelism == 1) { "libsodium's Argon2id has exactly one lane" }
    require(salt.size == Argon2Cost.SALT_BYTES) { "libsodium's Argon2id takes a ${Argon2Cost.SALT_BYTES}-byte salt" }
    Sodium.ensureInitialized()
    val output = ByteArray(cost.hashBytes)
    val passwordBytes = if (password.isEmpty()) ByteArray(1) else password
    val result = output.usePinned { out ->
        passwordBytes.usePinned { secret ->
            salt.usePinned { saltBytes ->
                crypto_pwhash(
                    out.addressOf(0).reinterpret(), cost.hashBytes.toULong(),
                    secret.addressOf(0).reinterpret(), password.size.toULong(),
                    saltBytes.addressOf(0).reinterpret(),
                    cost.iterations.toULong(), (cost.memoryKiB.toLong() * 1024).convert(), ARGON2ID13,
                )
            }
        }
    }
    check(result == 0) { "libsodium Argon2id failed (out of memory?)" }
    return output
}

/** `crypto_pwhash_ALG_ARGON2ID13` in libsodium 1.0.22's crypto_pwhash.h. */
private const val ARGON2ID13 = 2
