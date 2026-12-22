package io.hiki.server.crypto

import kotlin.io.encoding.Base64

/**
 * The cost of one Argon2id hash (accounts.md A1). [DEFAULT] is the OWASP minimum the spec proposes (4): 19 MiB,
 * 2 passes, 1 lane, 32-byte hash; about 40–80 ms on one VPS core.
 */
data class Argon2Cost(
    val memoryKiB: Int,
    val iterations: Int,
    val parallelism: Int = 1,
    val hashBytes: Int = 32,
) {
    init {
        require(memoryKiB >= 8 * parallelism) { "Argon2 needs at least 8 KiB per lane" }
        require(iterations >= 1 && parallelism >= 1 && hashBytes >= 16)
    }

    /** True if a hash made with this cost is weaker than [target] in any dimension (then a login rehashes, A1). */
    fun isWeakerThan(target: Argon2Cost): Boolean =
        memoryKiB < target.memoryKiB || iterations < target.iterations || hashBytes < target.hashBytes

    companion object {
        val DEFAULT = Argon2Cost(memoryKiB = 19_456, iterations = 2, parallelism = 1, hashBytes = 32)

        /** Salt length (libsodium's `crypto_pwhash_SALTBYTES`; the native implementation accepts exactly this). */
        const val SALT_BYTES = 16
    }
}

/**
 * Raw Argon2id (RFC 9106, version 0x13) of [password] with [salt], no secret and no associated data. Never
 * implemented here: libsodium's `crypto_pwhash` (`crypto_pwhash_ALG_ARGON2ID13`) on native, which supports exactly one
 * lane and a 16-byte salt; Bouncy Castle's `Argon2BytesGenerator` on the JVM. Both give the same bytes (tested with a
 * shared vector, and the JVM with RFC 9106's).
 *
 * CPU- and memory-bound for tens of milliseconds: call it through the accounts' `PasswordHasher`, which limits how
 * many run at once (A1: at most 2).
 */
internal expect fun argon2id(password: ByteArray, salt: ByteArray, cost: Argon2Cost): ByteArray

/** A decoded PHC string (`$argon2id$v=19$m=…,t=…,p=…$<salt>$<hash>`). */
internal class PhcArgon2id(val cost: Argon2Cost, val salt: ByteArray, val hash: ByteArray)

/**
 * The PHC string format of Argon2id hashes as stored in `credentials` (kind `password`, A1): standard base64 without
 * padding, version 19 (0x13) only.
 */
internal object PhcString {
    private val base64 = Base64.Default.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)

    fun encode(cost: Argon2Cost, salt: ByteArray, hash: ByteArray): String =
        "\$argon2id\$v=19\$m=${cost.memoryKiB},t=${cost.iterations},p=${cost.parallelism}\$${base64.encode(salt)}\$${base64.encode(hash)}"

    /** Null for anything that is not a well-formed version-19 Argon2id PHC string with sane parameters. */
    fun parse(text: String): PhcArgon2id? {
        val parts = text.split('$')
        // "", "argon2id", "v=19", "m=…,t=…,p=…", salt, hash
        if (parts.size != 6 || parts[0].isNotEmpty() || parts[1] != "argon2id" || parts[2] != "v=19") return null
        val parameters = parts[3].split(',').associate { entry ->
            val name = entry.substringBefore('=', "")
            val value = entry.substringAfter('=', "").toIntOrNull()
            name to value
        }
        val memory = parameters["m"] ?: return null
        val iterations = parameters["t"] ?: return null
        val parallelism = parameters["p"] ?: return null
        if (parameters.size != 3 || memory > MAX_MEMORY_KIB || iterations > MAX_ITERATIONS || parallelism > MAX_PARALLELISM) return null
        val salt = try { base64.decode(parts[4]) } catch (failure: IllegalArgumentException) { return null }
        val hash = try { base64.decode(parts[5]) } catch (failure: IllegalArgumentException) { return null }
        if (salt.size < 8 || hash.size < 16) return null
        val cost = try {
            Argon2Cost(memory, iterations, parallelism, hash.size)
        } catch (failure: IllegalArgumentException) {
            return null
        }
        return PhcArgon2id(cost, salt, hash)
    }

    /** Bounds on parameters read from a stored string, so a corrupted row cannot make a login allocate gigabytes. */
    private const val MAX_MEMORY_KIB = 1 shl 20
    private const val MAX_ITERATIONS = 64
    private const val MAX_PARALLELISM = 16
}
