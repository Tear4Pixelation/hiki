package io.hiki.server.favicons

import io.hiki.core.sync.SyncApi
import io.hiki.server.Principal
import io.hiki.server.accounts.AttemptLimiter
import io.hiki.server.crypto.sha256
import io.hiki.server.crypto.toHex
import io.hiki.server.hikiPrincipal
import io.hiki.server.refuseTooManyRequests
import io.hiki.server.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** A cached answer: the icon, or a miss ([image] null), fetched at [fetchedAt]. */
internal class CachedFavicon(val image: FaviconImage?, val fetchedAt: Instant)

/**
 * The favicon disk cache (docs/links.md §3.4): `<data>/favicons/<sha256(host)>`, so no host name is a file name. A file is
 * the magic `HFV1`, the fetch time (epoch seconds, 8 bytes big-endian), the [FaviconFormat.code] (0: a miss) and the
 * icon's bytes as fetched. A file whose bytes no longer sniff as its format is ignored (fetched again). Not
 * backed up (backups copy only the databases); the directory can be deleted any time. At most [maxEntries] files: above
 * that the oldest tenth is deleted.
 */
internal class FaviconCache(dataDirectory: String, private val maxEntries: Int = 5_000) {
    private val directory = Path(dataDirectory, DIRECTORY_NAME)
    private var writesSinceSweep = 0

    fun read(host: String): CachedFavicon? {
        val path = pathOf(host)
        return try {
            if (!SystemFileSystem.exists(path)) return null
            parse(SystemFileSystem.source(path).buffered().use { it.readByteArray() })
        } catch (failure: Exception) {
            null
        }
    }

    fun write(host: String, entry: CachedFavicon) {
        try {
            if (!SystemFileSystem.exists(directory)) SystemFileSystem.createDirectories(directory)
            val path = pathOf(host)
            val temporary = Path(directory, "${path.name}.${Random.nextLong().toULong().toString(16)}.tmp")
            SystemFileSystem.sink(temporary).buffered().use { it.write(serialize(entry)) }
            SystemFileSystem.atomicMove(temporary, path)
            if (++writesSinceSweep >= SWEEP_EVERY) {
                writesSinceSweep = 0
                sweep()
            }
        } catch (failure: Exception) {
            // A cache that can't be written only costs a fetch next time.
        }
    }

    /** Deletes the oldest tenth when there are more than [maxEntries] files (and any stray temporary file). */
    fun sweep() {
        if (!SystemFileSystem.exists(directory)) return
        val files = SystemFileSystem.list(directory)
        for (file in files) if (file.name.endsWith(".tmp")) runCatching { SystemFileSystem.delete(file) }
        val entries = files.filter { !it.name.endsWith(".tmp") }
        if (entries.size <= maxEntries) return
        val ages = entries.map { file ->
            val fetchedAt = runCatching { parse(SystemFileSystem.source(file).buffered().use { it.readByteArray() })?.fetchedAt }.getOrNull()
            file to (fetchedAt ?: Instant.DISTANT_PAST)
        }
        ages.sortedBy { it.second }.take(entries.size - maxEntries + maxEntries / 10).forEach { (file, _) ->
            runCatching { SystemFileSystem.delete(file) }
        }
    }

    private fun pathOf(host: String): Path = Path(directory, sha256(host.encodeToByteArray()).toHex())

    private fun serialize(entry: CachedFavicon): ByteArray {
        val bytes = entry.image?.bytes ?: ByteArray(0)
        val out = ByteArray(HEADER_BYTES + bytes.size)
        MAGIC.encodeToByteArray().copyInto(out)
        val seconds = entry.fetchedAt.epochSeconds
        for (i in 0 until 8) out[4 + i] = (seconds ushr (56 - 8 * i)).toByte()
        out[12] = (entry.image?.format?.code ?: 0).toByte()
        bytes.copyInto(out, HEADER_BYTES)
        return out
    }

    private fun parse(bytes: ByteArray): CachedFavicon? {
        if (bytes.size < HEADER_BYTES || bytes.copyOfRange(0, 4).decodeToString() != MAGIC) return null
        var seconds = 0L
        for (i in 0 until 8) seconds = (seconds shl 8) or (bytes[4 + i].toLong() and 0xFF)
        val fetchedAt = Instant.fromEpochSeconds(seconds)
        val code = bytes[12].toInt()
        if (code == 0) return CachedFavicon(null, fetchedAt)
        val format = FaviconFormat.ofCode(code) ?: return null
        val icon = bytes.copyOfRange(HEADER_BYTES, bytes.size)
        if (FaviconFormat.sniff(icon) != format) return null
        return CachedFavicon(FaviconImage(format, icon), fetchedAt)
    }

    companion object {
        const val DIRECTORY_NAME = "favicons"
        private const val MAGIC = "HFV1"
        private const val HEADER_BYTES = 13
        private const val SWEEP_EVERY = 100
    }
}

/** The outcome of [FaviconService.favicon]. */
sealed interface FaviconAnswer {
    class Icon(val image: FaviconImage) : FaviconAnswer
    data object None : FaviconAnswer
    data object InvalidHost : FaviconAnswer
    data class RateLimited(val wait: Duration) : FaviconAnswer
    data object Off : FaviconAnswer
}

/**
 * The favicon proxy (docs/links.md §3): validates the host, answers from [FaviconCache] (icons for [iconTtl], misses for
 * [missTtl]), else fetches through [FaviconFetcher]. Concurrent requests for one host share one fetch; at most
 * [maxConcurrentFetches] run at once. A fetch costs the requester one attempt in [limiter] (cache hits are free).
 * [transport] null: the feature is off (`HIKI_FAVICONS=off`, or no TLS client on this platform).
 */
class FaviconService internal constructor(
    dataDirectory: String,
    transport: FaviconTransport?,
    private val clock: Clock,
    limits: FaviconFetchLimits,
    private val iconTtl: Duration,
    private val missTtl: Duration,
    maxConcurrentFetches: Int,
    private val limiter: AttemptLimiter,
) {
    constructor(dataDirectory: String, transport: FaviconTransport?, clock: Clock) : this(
        dataDirectory, transport, clock, FaviconFetchLimits(), iconTtl = 7.days, missTtl = 1.days, maxConcurrentFetches = 4,
        limiter = AttemptLimiter(clock, listOf(60 to 1.minutes, 600 to 24.hours)),
    )

    private val cache = FaviconCache(dataDirectory)
    private val fetcher = transport?.let { FaviconFetcher(it, limits) }
    private val fetchPermits = Semaphore(maxConcurrentFetches)
    private val inFlightLock = Mutex()
    private val inFlight = HashMap<String, CompletableDeferred<FaviconImage?>>()

    /** The favicon of [requestedHost] for [requesterKey] (a principal key: the rate limit's bucket). */
    suspend fun favicon(requestedHost: String, requesterKey: String): FaviconAnswer {
        val activeFetcher = fetcher ?: return FaviconAnswer.Off
        val host = FaviconHosts.normalize(requestedHost) ?: return FaviconAnswer.InvalidHost
        val now = clock.now()
        cache.read(host)?.let { cached ->
            val ttl = if (cached.image != null) iconTtl else missTtl
            if (now - cached.fetchedAt < ttl && cached.fetchedAt <= now) return answerOf(cached.image)
        }
        val (shared, isOwner) = inFlightLock.withLock {
            val existing = inFlight[host]
            if (existing != null) existing to false else CompletableDeferred<FaviconImage?>().also { inFlight[host] = it } to true
        }
        if (!isOwner) return answerOf(shared.await())
        try {
            limiter.tryAcquire(requesterKey)?.let { wait ->
                shared.complete(null)
                return FaviconAnswer.RateLimited(wait)
            }
            val image = fetchPermits.withPermit { activeFetcher.fetch(host) }
            cache.write(host, CachedFavicon(image, clock.now()))
            shared.complete(image)
            return answerOf(image)
        } finally {
            shared.complete(null)
            inFlightLock.withLock { inFlight.remove(host) }
        }
    }

    private fun answerOf(image: FaviconImage?): FaviconAnswer = if (image != null) FaviconAnswer.Icon(image) else FaviconAnswer.None

    companion object {
        /** `GET /api/v1/favicon?host=<host>`. */
        const val PATH = SyncApi.PREFIX + "/favicon"
    }
}

/**
 * `GET /api/v1/favicon?host=<host>` (docs/links.md §3.1), registered inside `authenticated` in hosted mode: signed-in
 * users only (agents and link holders are refused by their route allowlists before this; anyone else gets 404).
 *
 * | Answer | When |
 * |---|---|
 * | 200 `image/png`, `image/x-icon`, `image/gif`, `image/jpeg`, `image/webp` or `image/bmp` | the site's icon as fetched (at most 100 KB), typed by its sniffed format; `nosniff`, a sandboxed CSP, `private, max-age=86400` |
 * | 404 `noFavicon` | no usable icon (cached as a miss) |
 * | 400 `invalidHost` | not a host we fetch for (URL, port, special-use address, local name …) |
 * | 429 `rateLimited` + `Retry-After` | the requester's fetch budget is used up |
 * | 503 `faviconsOff` | `HIKI_FAVICONS=off`, or no TLS client on this platform |
 */
internal fun Route.faviconRoutes(service: FaviconService) {
    get(FaviconService.PATH) {
        val user = call.hikiPrincipal as? Principal.User
        if (user == null) {
            call.respondError(HttpStatusCode.NotFound, io.hiki.core.sync.SyncErrors.NOT_FOUND)
            return@get
        }
        val host = call.request.queryParameters.getAll("host")?.singleOrNull()
        if (host == null) {
            call.respondError(HttpStatusCode.BadRequest, INVALID_HOST)
            return@get
        }
        when (val answer = service.favicon(host, user.principalKey)) {
            is FaviconAnswer.Icon -> {
                call.response.header("X-Content-Type-Options", "nosniff")
                call.response.header("Content-Security-Policy", "default-src 'none'; sandbox")
                call.response.header(HttpHeaders.ContentDisposition, "inline; filename=\"favicon\"")
                call.response.header(HttpHeaders.CacheControl, "private, max-age=86400")
                call.respondBytes(answer.image.bytes, ContentType.parse(answer.image.format.mediaType))
            }
            FaviconAnswer.None -> {
                call.response.header(HttpHeaders.CacheControl, "private, max-age=86400")
                call.respondError(HttpStatusCode.NotFound, NO_FAVICON)
            }
            FaviconAnswer.InvalidHost -> call.respondError(HttpStatusCode.BadRequest, INVALID_HOST)
            is FaviconAnswer.RateLimited -> call.refuseTooManyRequests(answer.wait)
            FaviconAnswer.Off -> call.respondError(HttpStatusCode.ServiceUnavailable, FAVICONS_OFF)
        }
    }
}

internal const val NO_FAVICON = "noFavicon"
internal const val INVALID_HOST = "invalidHost"
internal const val FAVICONS_OFF = "faviconsOff"
