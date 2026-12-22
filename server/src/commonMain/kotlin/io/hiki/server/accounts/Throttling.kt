package io.hiki.server.accounts

import io.hiki.server.crypto.Argon2Cost
import io.hiki.server.crypto.PhcString
import io.hiki.server.crypto.argon2id
import io.hiki.server.crypto.constantTimeEquals
import io.hiki.server.crypto.secureRandomBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.math.min
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Per-network attempt limits (accounts.md A4): token buckets per [ClientAddress.limitKey], each with [capacity]
 * attempts refilled evenly over [window]. An attempt must fit in every bucket. Kept in memory (a restart forgets them;
 * the per-account delay in `accounts.db` does not), at most [maxKeys] networks (the fullest buckets, those least
 * likely to matter, are dropped first).
 *
 * The default ([forLogins]) is A4's 10 a minute and 100 an hour, shared by `/login`, `/login/2fa`, `/reauth`,
 * `/setup/…`, `/invite/…`, `/reset/…`, `/signup` and the app token exchange (later `/s/…/unlock`).
 */
class AttemptLimiter(
    private val clock: Clock,
    private val buckets: List<Pair<Int, Duration>>,
    private val maxKeys: Int = 10_000,
) {
    private class Bucket(var tokens: Double, var refilledAt: Instant)

    private val mutex = Mutex()
    private val state = HashMap<String, List<Bucket>>()

    /**
     * Takes [cost] tokens (one attempt, or a push's operations, A35) for [key]; null if allowed, else how long until
     * they would fit (`Retry-After`, at least 1 s). Nothing is taken when refused. A [cost] above a bucket's capacity
     * counts as its capacity (it fits once the bucket is full).
     */
    suspend fun tryAcquire(key: String, cost: Int = 1): Duration? = mutex.withLock {
        val now = clock.now()
        // An IPv6 /64 key also spends from its /48 with [WIDE_FACTOR] times the room (security review 2026-11-28 O6: a
        // /48 holds 65,536 /64 buckets).
        val limits = buildList {
            add(key to buckets)
            widerKeyOf(key)?.let { wide -> add(wide to buckets.map { (capacity, window) -> capacity * WIDE_FACTOR to window }) }
        }
        val keyBuckets = limits.map { (limitKey, limitBuckets) ->
            state.getOrPut(limitKey) {
                if (state.size >= maxKeys) evictFullest()
                limitBuckets.map { (capacity, _) -> Bucket(capacity.toDouble(), now) }
            }
        }
        var wait = Duration.ZERO
        for ((which, bucketsOfKey) in keyBuckets.withIndex()) {
            for ((index, bucket) in bucketsOfKey.withIndex()) {
                val (capacity, window) = limits[which].second[index]
                val perToken = window / capacity
                val refill = (now - bucket.refilledAt) / perToken
                bucket.tokens = min(capacity.toDouble(), bucket.tokens + refill)
                bucket.refilledAt = now
                val needed = cost.coerceIn(1, capacity).toDouble()
                if (bucket.tokens < needed) wait = maxOf(wait, perToken * (needed - bucket.tokens))
            }
        }
        if (wait > Duration.ZERO) return@withLock maxOf(wait, 1.seconds)
        for ((which, bucketsOfKey) in keyBuckets.withIndex()) {
            for ((index, bucket) in bucketsOfKey.withIndex()) bucket.tokens -= cost.coerceIn(1, limits[which].second[index].first).toDouble()
        }
        null
    }

    /** `…a:b:c:d::/64` (a [ClientAddress.limitKey], maybe behind a prefix like `s:`) → `…a:b:c::/48`; else null. */
    private fun widerKeyOf(key: String): String? {
        if (!key.endsWith(IPV6_64_SUFFIX)) return null
        val base = key.removeSuffix(IPV6_64_SUFFIX)
        if (':' !in base) return null
        return base.substringBeforeLast(':') + IPV6_48_SUFFIX
    }

    private fun evictFullest() {
        val fullest = state.entries.maxByOrNull { entry -> entry.value.sumOf { it.tokens } } ?: return
        state.remove(fullest.key)
    }

    companion object {
        /** How much more an IPv6 /48 may do than one of its /64s. */
        const val WIDE_FACTOR = 4
        private const val IPV6_64_SUFFIX = "::/64"
        private const val IPV6_48_SUFFIX = "::/48"

        fun forLogins(clock: Clock) = AttemptLimiter(clock, listOf(10 to 1.minutes, 100 to 1.hours))

        /** A5: at most 5 new accounts an hour per network through open sign-up. */
        fun forSignups(clock: Clock) = AttemptLimiter(clock, listOf(5 to 1.hours))
    }
}

/**
 * The per-account delay (A4, proposal (10)): no hard lockout. From the 5th consecutive failure on, each further attempt
 * must wait 1 minute, then 2, 4, … up to 1 hour; a successful sign-in resets it. Attempts during the delay are refused
 * without checking the password, with the same answer as a wrong password.
 */
object AccountDelay {
    const val FREE_FAILURES = 5
    val FIRST_DELAY = 1.minutes
    val MAX_DELAY = 1.hours

    /** The delay after [consecutiveFailures] failures, or null if none. */
    fun after(consecutiveFailures: Int): Duration? {
        if (consecutiveFailures < FREE_FAILURES) return null
        val doublings = (consecutiveFailures - FREE_FAILURES).coerceAtMost(10)
        return minOf(FIRST_DELAY * (1 shl doublings), MAX_DELAY)
    }
}

/**
 * The client's address (A4, A35): the socket's peer, or, only when that peer is one of [trustedProxies]
 * (`HIKI_TRUSTED_PROXIES`), the right-most `X-Forwarded-For` entry that is not itself a trusted proxy (a client can
 * prepend anything; the proxy appends the real peer). IPv6 addresses are grouped by /64 for limits and stored as /48;
 * IPv4 addresses are limited per address and stored as /24.
 */
object ClientAddresses {
    fun resolve(peer: String, forwardedFor: String?, trustedProxies: Set<String>): ClientAddress {
        var address = peer.trim().removeSurrounding("[", "]")
        if (forwardedFor != null && isTrustedProxy(address, trustedProxies)) {
            val hops = forwardedFor.split(',').map { it.trim().removeSurrounding("[", "]") }.filter { it.isNotEmpty() }
            address = hops.lastOrNull { !isTrustedProxy(it, trustedProxies) } ?: address
        }
        return describe(address)
    }

    /**
     * True if [address] is one of [trustedProxies]: an entry is an address (`127.0.0.1`, `::1`; any spelling of the
     * same address matches, and an IPv4-mapped IPv6 peer matches its IPv4 entry), a network in CIDR notation
     * (`172.16.0.0/12`, `fc00::/7`: a container's bridge gateway), or any other text, compared as it is.
     */
    fun isTrustedProxy(address: String, trustedProxies: Set<String>): Boolean {
        if (trustedProxies.isEmpty()) return false
        val candidate = address.trim().removeSurrounding("[", "]")
        if (candidate in trustedProxies) return true
        val candidateBits = addressBits(candidate) ?: return false
        return trustedProxies.any { entry ->
            val network = entry.trim().removeSurrounding("[", "]")
            val networkBits = addressBits(network.substringBefore('/')) ?: return@any false
            val prefixLength = if ('/' in network) network.substringAfter('/').toIntOrNull() ?: return@any false else networkBits.size
            networkBits.size == candidateBits.size && prefixLength in 0..networkBits.size &&
                (0 until prefixLength).all { index -> networkBits[index] == candidateBits[index] }
        }
    }

    /** The address's bits, most significant first: 32 for IPv4 (also for an IPv4-mapped IPv6 address), 128 for IPv6. */
    private fun addressBits(text: String): List<Boolean>? {
        fun bitsOf(values: List<Int>, width: Int) =
            values.flatMap { value -> (width - 1 downTo 0).map { bit -> (value ushr bit) and 1 == 1 } }
        parseIpv4(text)?.let { octets -> return bitsOf(octets, 8) }
        val groups = parseIpv6(text) ?: return null
        if (groups.subList(0, 5).all { it == 0 } && groups[5] == 0xffff) {
            return bitsOf(listOf(groups[6] ushr 8, groups[6] and 0xff, groups[7] ushr 8, groups[7] and 0xff), 8)
        }
        return bitsOf(groups, 16)
    }

    fun describe(rawAddress: String): ClientAddress {
        val address = rawAddress.trim().removeSurrounding("[", "]")
        parseIpv4(address)?.let { octets ->
            return ClientAddress(octets.joinToString("."), "${octets[0]}.${octets[1]}.${octets[2]}.0/24")
        }
        parseIpv6(address)?.let { groups ->
            // An IPv4-mapped IPv6 address (::ffff:a.b.c.d) is the IPv4 client.
            if (groups.subList(0, 5).all { it == 0 } && groups[5] == 0xffff) {
                val octets = listOf(groups[6] ushr 8, groups[6] and 0xff, groups[7] ushr 8, groups[7] and 0xff)
                return ClientAddress(octets.joinToString("."), "${octets[0]}.${octets[1]}.${octets[2]}.0/24")
            }
            val prefix64 = groups.subList(0, 4).joinToString(":") { it.toString(16) }
            val prefix48 = groups.subList(0, 3).joinToString(":") { it.toString(16) }
            return ClientAddress("$prefix64::/64", "$prefix48::/48")
        }
        // Not an address (a test host's "localhost", a Unix socket): one bucket for all of them.
        return ClientAddress(address.take(64).ifEmpty { "unknown" }, "unknown")
    }

    internal fun parseIpv4(text: String): List<Int>? {
        val parts = text.split('.')
        if (parts.size != 4) return null
        val octets = parts.map { part -> part.toIntOrNull()?.takeIf { it in 0..255 && part.length in 1..3 } ?: return null }
        return octets
    }

    internal fun parseIpv6(text: String): List<Int>? {
        val address = text.substringBefore('%')
        if (':' !in address) return null
        var head = address
        var tail = ""
        if ("::" in address) {
            head = address.substringBefore("::")
            tail = address.substringAfter("::")
            if ("::" in tail) return null
        }
        fun groupsOf(part: String): List<Int>? {
            if (part.isEmpty()) return emptyList()
            val result = ArrayList<Int>()
            val pieces = part.split(':')
            for ((index, piece) in pieces.withIndex()) {
                if (index == pieces.lastIndex && '.' in piece) {
                    val octets = parseIpv4(piece) ?: return null
                    result += (octets[0] shl 8) or octets[1]
                    result += (octets[2] shl 8) or octets[3]
                } else {
                    if (piece.length !in 1..4) return null
                    result += piece.toIntOrNull(16) ?: return null
                }
            }
            return result
        }
        val headGroups = groupsOf(head) ?: return null
        val tailGroups = groupsOf(tail) ?: return null
        val missing = 8 - headGroups.size - tailGroups.size
        if ("::" in address) {
            if (missing < 1) return null
        } else if (missing != 0) {
            return null
        }
        return headGroups + List(missing) { 0 } + tailGroups
    }
}

/** More password checks are waiting than A4 allows; answer 503 at once. */
class HasherBusyException : RuntimeException("too many password checks waiting")

/**
 * Argon2id for passwords (A1): PHC strings, at most [maxConcurrent] hashes at once (shared by everything that checks a
 * password: sign-in, re-authentication, password changes, setup, invites, sign-up, resets; later link passwords),
 * further callers wait up to [maxWait], and with [maxWaiting] already waiting a new caller gets [HasherBusyException]
 * at once (503 [AuthRefusal.Busy]).
 *
 * **Uniform timing (A4):** every refusal path of a password check costs exactly one Argon2id: [verify] for a real
 * credential, [burn] (the same work on a random salt) for an unknown user, an account without a password, or one in its
 * delay. [hashesComputed] counts them, so tests can check that no path skips or doubles the work.
 */
@OptIn(ExperimentalAtomicApi::class)
class PasswordHasher(
    val cost: Argon2Cost = Argon2Cost.DEFAULT,
    maxConcurrent: Int = 2,
    private val maxWaiting: Int = 20,
    private val maxWait: Duration = 5.seconds,
) {
    private val semaphore = Semaphore(maxConcurrent)
    private val waiting = AtomicInt(0)
    private val computed = AtomicLong(0)

    /** Argon2id computations so far (tests). */
    val hashesComputed: Long get() = computed.load()

    /** A new PHC string for [password] at [cost]. */
    suspend fun hash(password: String): String {
        val salt = secureRandomBytes(Argon2Cost.SALT_BYTES)
        val hash = compute(password, salt, cost)
        return PhcString.encode(cost, salt, hash)
    }

    /** The result of checking a password against a stored PHC string. */
    data class Verification(val matches: Boolean, val needsRehash: Boolean)

    /** Checks [password] against [phc] (parameters read from it). A malformed string never matches but costs the same. */
    suspend fun verify(password: String, phc: String): Verification {
        val parsed = PhcString.parse(phc)
        if (parsed == null || parsed.salt.size != Argon2Cost.SALT_BYTES || parsed.cost.parallelism != 1) {
            burn(password)
            return Verification(matches = false, needsRehash = false)
        }
        val candidate = compute(password, parsed.salt, parsed.cost)
        val matches = constantTimeEquals(candidate, parsed.hash)
        return Verification(matches, needsRehash = matches && parsed.cost.isWeakerThan(cost))
    }

    /** One Argon2id at [cost] whose result is thrown away: the cost of a check, for paths that have nothing to check. */
    suspend fun burn(password: String) {
        compute(password, secureRandomBytes(Argon2Cost.SALT_BYTES), cost)
    }

    private suspend fun compute(password: String, salt: ByteArray, hashCost: Argon2Cost): ByteArray {
        if (waiting.incrementAndFetch() > maxWaiting) {
            waiting.decrementAndFetch()
            throw HasherBusyException()
        }
        val result = try {
            withTimeoutOrNull(maxWait) {
                semaphore.withPermit {
                    withContext(Dispatchers.Default) { argon2id(password.encodeToByteArray(), salt, hashCost) }
                }
            }
        } finally {
            waiting.decrementAndFetch()
        }
        if (result == null) throw HasherBusyException()
        computed.incrementAndFetch()
        return result
    }
}
