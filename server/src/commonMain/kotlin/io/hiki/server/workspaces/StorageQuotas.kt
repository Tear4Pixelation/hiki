package io.hiki.server.workspaces

import io.hiki.core.operations.Operation
import io.hiki.core.sync.FullWorkspaceRules
import io.hiki.core.sync.SyncErrors
import io.hiki.server.SyncService
import io.hiki.server.accounts.Accounts
import io.hiki.server.respondError
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.util.AttributeKey
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.audit
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import io.hiki.server.MonotonicClock

/**
 * A35's storage quota per workspace (deploy.md D2): **1 GB** by default (`HIKI_WORKSPACE_QUOTA_MB`, until a server admin
 * sets another default in `/admin/storage`), and a workspace's own quota set there (`workspaces.quota_bytes`). 0 means
 * no quota.
 *
 * **Usage** is what the workspace takes: its database's used pages ([io.hiki.server.SyncService.storedBytes]; the file
 * size while it is closed) plus its uploads (today the icon). A workspace at or over its quota is **full**
 * ([QuotaState.Full]): it refuses uploads and every push with an operation that could grow it, with 413
 * `quotaExceeded` and a constant body (the refusal names no size, since members who see only some pages must not learn
 * how much the rest holds), and still takes pushes whose operations only delete ([FullWorkspaceRules]), so its members
 * can make room. Those deletes add only the server's bookkeeping (a log line, row versions); past [graceOf] above the
 * quota ([QuotaState.OverGrace]) even they are refused, so a stream of deletes can't grow a full workspace without
 * bound. Usage is measured at most every [measureEvery] per workspace (cheap counters, but not on every push).
 *
 * **The switch** ([limitsOn]): with storage limits off (the admin's setting, else `HIKI_STORAGE_LIMITS`) no workspace is
 * full, whatever its quota; usage is still measured and shown. A workspace's own quota 0 is "No limit" for it alone.
 */
class StorageQuotas(
    private val accounts: Accounts,
    private val files: WorkspaceFiles,
    /** The configured default ([io.hiki.server.ServerLimits.workspaceQuotaBytes]). */
    private val configuredDefault: Long,
    private val measureEvery: Duration = 10.seconds,
    /** The configured switch ([io.hiki.server.ServerLimits.storageLimitsOn]), until the admin sets it. */
    private val configuredLimitsOn: Boolean = true,
) {
    /** Where a workspace stands against its quota. */
    enum class QuotaState {
        /** Below its quota, or no quota applies: everything is accepted. */
        Room,

        /** At or over its quota: only deletes are accepted ([FullWorkspaceRules.mayPushWhenFull]); no uploads. */
        Full,

        /** More than [graceOf] over its quota: nothing that writes is accepted. */
        OverGrace,
    }

    /** One measurement; [purges] is [SyncService.purgesCommitted] when it was taken (a later purge makes it stale). */
    /** [at]: a MonotonicClock reading (not a TimeMark: see MonotonicClock). */
    private class Measured(val bytes: Long, val at: Duration, val purges: Long = -1)

    /** The least grace above a quota ([graceOf]); tests lower it to reach [QuotaState.OverGrace] with a small file. */
    internal var minimumGraceBytes: Long = MINIMUM_GRACE_BYTES

    /** How far over [quota] a full workspace still takes deletes: 1 % of it, at least [minimumGraceBytes]. */
    fun graceOf(quota: Long): Long = graceOf(quota, minimumGraceBytes)

    private val mutex = Mutex()
    private val measured = HashMap<String, Measured>()

    /** The default quota in bytes: the admin's setting, else the configured one (0: none). */
    suspend fun defaultQuota(): Long =
        accounts.database.transaction { setting(DEFAULT_QUOTA_SETTING) }?.toLongOrNull()?.takeIf { it >= 0 } ?: configuredDefault

    /** [workspaceId]'s quota in bytes: its own, else the default (0: none). */
    suspend fun quotaOf(workspaceId: String): Long = accounts.workspaces.quotaOf(workspaceId) ?: defaultQuota()

    /** The bytes open workspace [service] takes now (measured afresh, and remembered for [isFull]). */
    suspend fun usageOf(service: SyncService): Long {
        val purges = service.purgesCommitted
        val bytes = service.storedBytes() + iconBytes(service.workspaceId) + publishedBytes(service.workspaceId)
        mutex.withLock { measured[service.workspaceId] = Measured(bytes, MonotonicClock.now(), purges) }
        return bytes
    }

    /**
     * The bytes workspace [workspaceId] takes, for the admin panel: the last measurement of an open workspace when it is
     * recent, else its files on disk (database, write-ahead log and icon).
     */
    suspend fun usageOf(workspaceId: String): Long {
        mutex.withLock { measured[workspaceId]?.takeIf { MonotonicClock.since(it.at) < measureEvery } }?.let { return it.bytes }
        return listOf(files.fileName(workspaceId), files.fileName(workspaceId) + "-wal").sumOf { name -> sizeOf(Path(files.directory, name)) } +
            iconBytes(workspaceId) + publishedBytes(workspaceId)
    }

    /** Forgets every remembered measurement (after a restore replaced the files and `accounts.db`): the next one is fresh. */
    suspend fun forgetMeasurements() {
        mutex.withLock { measured.clear() }
    }

    /** The workspace's published versions (docs/publish.md §2.3: they count by the bytes they don't share). */
    private suspend fun publishedBytes(workspaceId: String): Long =
        accounts.database.transaction { with(io.hiki.server.publish.PublishStore) { workspaceBytes(workspaceId) } }

    /** True unless a server admin (or `HIKI_STORAGE_LIMITS=off`) turned storage limits off: then no workspace is full. */
    suspend fun limitsOn(): Boolean =
        accounts.database.transaction { setting(LIMITS_ON_SETTING) }?.toBooleanStrictOrNull() ?: configuredLimitsOn

    /** Turns storage limits on or off server-wide, audited `settings.changed` (undoable in the panel). */
    suspend fun setLimitsOn(on: Boolean, actor: Actor) {
        accounts.database.transaction {
            val before = setting(LIMITS_ON_SETTING)
            setSetting(LIMITS_ON_SETTING, on.toString())
            audit(actor, "settings.changed", accounts.clock.now(), "setting", LIMITS_ON_SETTING, detail = mapOf("from" to (before ?: configuredLimitsOn.toString()), "to" to on.toString()))
        }
    }

    /** The quota that applies to [workspaceId] now: 0 (none) while limits are off. */
    suspend fun effectiveQuotaOf(workspaceId: String): Long = if (limitsOn()) quotaOf(workspaceId) else 0L

    /** Where open workspace [service] stands against its quota (see [QuotaState]). */
    suspend fun stateOf(service: SyncService): QuotaState {
        val quota = effectiveQuotaOf(service.workspaceId)
        if (quota <= 0) return QuotaState.Room
        // A purge since the last measurement freed pages: measure again at once, so "Empty trash" lifts the limit.
        val recent = mutex.withLock {
            measured[service.workspaceId]?.takeIf { MonotonicClock.since(it.at) < measureEvery &&it.purges == service.purgesCommitted }
        }
        val used = recent?.bytes ?: usageOf(service)
        return when {
            used < quota -> QuotaState.Room
            used < quota + graceOf(quota) -> QuotaState.Full
            else -> QuotaState.OverGrace
        }
    }

    /** True if open workspace [service] is at or over its quota (uploads and growing pushes are refused). */
    suspend fun isFull(service: SyncService): Boolean = stateOf(service) != QuotaState.Room

    /**
     * True if open workspace [service] takes a push of [operations] now: always when there is room, only deletes when
     * full ([FullWorkspaceRules.mayPushWhenFull] for every operation; a mixed push is refused as a whole), past the
     * grace only purges ([FullWorkspaceRules.shrinksStorage]: they free space, the way out).
     */
    suspend fun admitsPush(service: SyncService, operations: List<Operation>): Boolean = when (stateOf(service)) {
        QuotaState.Room -> true
        QuotaState.Full -> operations.all(FullWorkspaceRules::mayPushWhenFull)
        QuotaState.OverGrace -> operations.all(FullWorkspaceRules::shrinksStorage)
    }

    /** Sets [workspaceId]'s own quota (null: the default again); false for an unknown workspace. */
    suspend fun setQuota(workspaceId: String, bytes: Long?, actor: Actor): Boolean {
        require(bytes == null || bytes >= 0)
        return accounts.workspaces.setQuota(workspaceId, bytes, actor)
    }

    /** Sets the server's default quota (null: back to the configured one), audited `settings.changed`. */
    suspend fun setDefaultQuota(bytes: Long?, actor: Actor) {
        require(bytes == null || bytes >= 0)
        accounts.database.transaction {
            val before = setting(DEFAULT_QUOTA_SETTING)
            if (bytes == null) execute("DELETE FROM server_settings WHERE key = ?", DEFAULT_QUOTA_SETTING) else setSetting(DEFAULT_QUOTA_SETTING, bytes.toString())
            audit(actor, "settings.changed", accounts.clock.now(), "setting", DEFAULT_QUOTA_SETTING, detail = mapOf("from" to (before ?: ""), "to" to (bytes?.toString() ?: "")))
        }
    }

    private fun iconBytes(workspaceId: String): Long = sizeOf(files.iconPath(workspaceId))

    private fun sizeOf(path: Path): Long = SystemFileSystem.metadataOrNull(path)?.size ?: 0L

    companion object {
        /** `server_settings` key of the admin's default quota (bytes). */
        const val DEFAULT_QUOTA_SETTING: String = "storage.defaultQuotaBytes"

        /** `server_settings` key of the admin's storage limit switch (`true` / `false`). */
        const val LIMITS_ON_SETTING: String = "storage.limitsOn"

        /** The least grace above a quota in which a full workspace still takes deletes. */
        const val MINIMUM_GRACE_BYTES: Long = 1_000_000

        /**
         * How far over [quota] a full workspace still takes deletes: 1 % of it, at least [minimum]. A delete
         * costs the server a few hundred bytes of bookkeeping, so 1 % of 1 GB (10 MB) is tens of thousands of them.
         */
        fun graceOf(quota: Long, minimum: Long = MINIMUM_GRACE_BYTES): Long = maxOf(quota / 100, minimum)
    }
}

/** Hosted mode's [StorageQuotas] (absent in local mode). */
val StorageQuotasKey: AttributeKey<StorageQuotas> = AttributeKey("HikiStorageQuotas")

/**
 * The upload and push boundary's quota check (A35): answers 413 `quotaExceeded` (a constant body) and returns true when
 * open workspace [service] is full and the request could grow it: an upload ([operations] null), or a push of
 * [operations] that aren't all deletes ([StorageQuotas.admitsPush]). False in local mode, with limits off, or when there
 * is room.
 */
internal suspend fun ApplicationCall.refuseOverQuota(service: SyncService, operations: List<Operation>? = null): Boolean {
    val quotas = application.attributes.getOrNull(StorageQuotasKey) ?: return false
    val admitted = if (operations == null) !quotas.isFull(service) else quotas.admitsPush(service, operations)
    if (admitted) return false
    respondError(HttpStatusCode.PayloadTooLarge, SyncErrors.QUOTA_EXCEEDED)
    return true
}
