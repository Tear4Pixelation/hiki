package io.hiki.server

import kotlinx.serialization.Serializable

/**
 * Sync health of one workspace for the admin dashboard (accounts.md "UI-facing API: Sync", A31): how its replicas and
 * devices are doing. Served by [SyncService.health] and, as JSON, by `GET /api/v1/sync/health` (authenticated;
 * TEMPORARY: under the single access token until M8.8 moves it to `/admin` behind admin roles).
 *
 * Everything is cheap: one read of `replicas` and `devices`, plus counters kept in memory since the server started
 * ([SyncCounters], reset by a restart). Nothing here contains content (no titles, no text).
 *
 * Example (the dashboard's per-device table):
 * ```
 * val health = service.health()
 * for (replica in health.replicas.sortedByDescending { it.lagOperations }) {
 *     println("${replica.deviceId}: last seen ${replica.lastFeedAtMillis}, ${replica.lagOperations} operations behind")
 * }
 * ```
 */
@Serializable
data class SyncHealth(
    val workspaceId: String,
    /** The server's last sequence (internal; the dashboard may show it, clients never see it). */
    val latestSequence: Long,
    /** Operations below this sequence were compacted out of the log (§7). */
    val compactedBefore: Long,
    /** Rows a full feed sends (every content row, tombstones included). */
    val rowCount: Long,
    val replicas: List<ReplicaHealth>,
    val devices: List<DeviceHealth>,
    val counters: SyncCounters,
    /** R5.1 (docs/rtc-r5.md §4.3): the text-log job's last run (null: none since the start, or switched off). */
    val textLog: TextLogReport? = null,
    /** R5.2 (docs/rtc-r5.md §3, §4.3): resets, translations and fallbacks since the start; the archive's size. */
    val epochs: EpochResetMetrics? = null,
)

/**
 * One replica (a device's copy for one principal, A18). [lagOperations]: how many operations the server committed
 * after the state this replica last received (0 = up to date; a device offline for a week shows that week's
 * operations). [lastFeedAtMillis]: when it last fetched a feed ("last seen"). [scopeCount]: scopes it holds once it
 * applied its last feed (pages, types, saved views). [lastFeedRows]/[lastFeedRemovals]: the size of its last feed. [feedCount]: feeds served to
 * it since it was created.
 */
@Serializable
data class ReplicaHealth(
    val replicaId: String,
    val principalKey: String,
    val deviceId: String?,
    val mode: String,
    val createdAtMillis: Long,
    val lastFeedAtMillis: Long,
    val lastThroughSequence: Long,
    val lagOperations: Long,
    val scopeCount: Long,
    val lastFeedRows: Long,
    val lastFeedRemovals: Long,
    val feedCount: Long,
)

/**
 * One device that pushed. [lastDeviceSequence]: its last committed operation (accepted or rejected).
 * [rejectedOperations]: operations of it the server refused and keeps (a device that keeps hitting rejections needs
 * attention). [lastPushAtMillis]: its last push since the server started (null: none since then).
 */
@Serializable
data class DeviceHealth(
    val deviceId: String,
    val lastDeviceSequence: Long,
    val rejectedOperations: Long,
    val lastPushAtMillis: Long?,
)

/**
 * Counters since the server started (memory only). Failures: [feedsAborted] (a stream that broke off: the client went
 * away or the network failed), [cursorsRefused] (a cursor that didn't open or belonged to another device: that
 * replica got a whole new state), [staleCursors] (a cursor older than the 90 days of departures: every row of its
 * scopes was sent again), [pushesOutOfOrder].
 */
@Serializable
data class SyncCounters(
    val feedsServed: Long,
    val fullFeeds: Long,
    val feedRowsSent: Long,
    val feedRemovalsSent: Long,
    val feedsAborted: Long,
    val cursorsRefused: Long,
    val staleCursors: Long,
    val operationsAccepted: Long,
    val operationsDuplicate: Long,
    val operationsRejected: Long,
    val pushesOutOfOrder: Long,
    val conflictCopies: Long,
    /** Row-audit violations (A19): a footprint was too weak. Must stay 0; every test fails on one. M8.3. */
    val footprintViolations: Long = 0,
    /** Feeds read again because an access change or commit landed between the snapshot and the read (G28). M8.3. */
    val staleAccessSnapshots: Long = 0,
    /** Formula follow-ups the server planned for rename targets (A22). M8.3. */
    val renameFollowUps: Long = 0,
)
