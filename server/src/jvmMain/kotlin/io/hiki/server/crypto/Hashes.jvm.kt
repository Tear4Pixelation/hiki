package io.hiki.server.crypto

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.security.MessageDigest

internal actual fun sha256(input: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(input)

/** Bouncy Castle's Argon2id (a vetted implementation; the same bytes as libsodium for one lane and a 16-byte salt). */
internal actual fun argon2id(password: ByteArray, salt: ByteArray, cost: Argon2Cost): ByteArray =
    argon2idWithExtras(password, salt, cost, secret = null, associatedData = null)

/** Argon2id with RFC 9106's optional secret and associated data (only the JVM test of RFC 9106's vector uses them). */
internal fun argon2idWithExtras(password: ByteArray, salt: ByteArray, cost: Argon2Cost, secret: ByteArray?, associatedData: ByteArray?): ByteArray {
    val builder = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
        .withVersion(Argon2Parameters.ARGON2_VERSION_13)
        .withIterations(cost.iterations)
        .withMemoryAsKB(cost.memoryKiB)
        .withParallelism(cost.parallelism)
        .withSalt(salt)
    if (secret != null) builder.withSecret(secret)
    if (associatedData != null) builder.withAdditional(associatedData)
    val generator = Argon2BytesGenerator()
    generator.init(builder.build())
    val output = ByteArray(cost.hashBytes)
    generator.generateBytes(password, output)
    return output
}
