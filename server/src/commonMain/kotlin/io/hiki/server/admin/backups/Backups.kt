package io.hiki.server.admin.backups

import io.hiki.core.sql.SqlValue
import io.hiki.server.DriverSqlExecutor
import io.hiki.server.JsonLimits
import io.hiki.server.NewerServerDatabaseException
import io.hiki.server.SERVER_VERSION
import io.hiki.server.ServerSchema
import io.hiki.server.SyncSockets
import io.hiki.server.accounts.ACCOUNTS_DATABASE_FILE
import io.hiki.server.accounts.AccountAdmin
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.AccountsDatabase
import io.hiki.server.accounts.AccountsSchema
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.ClientAddress
import io.hiki.server.accounts.NewerAccountsDatabaseException
import io.hiki.server.accounts.SERVER_ICON_FILE_NAME
import io.hiki.server.accounts.audit
import io.hiki.server.admin.CivilTime
import io.hiki.server.crypto.secureRandomBytes
import io.hiki.server.openSqlDriver
import io.hiki.server.prepareServerDatabase
import io.hiki.server.restrictToOwner
import io.hiki.server.startNewIncarnation
import io.hiki.server.publish.PublishedBlobs
import io.hiki.server.workspaces.StorageQuotas
import io.hiki.server.workspaces.WorkspaceRegistry
import io.hiki.server.workspaces.Workspaces
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlinx.io.readString
import kotlinx.io.writeString
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** What a backup is: the schedule's (A33: daily, and weekly on Sundays), the admin's, a restore's safety copy, or an upload. */
enum class BackupKind(val wireName: String, val label: String) {
    Daily("daily", "Daily"),
    Weekly("weekly", "Weekly"),
    Manual("manual", "Manual"),
    Safety("safety", "Safety"),
    Uploaded("uploaded", "Uploaded"),

    /** Written automatically at startup before a database migration ([backUpBeforeMigration]); the newest 3 stay. */
    PreUpdate("preupdate", "Before update"),
    ;

    companion object {
        fun of(wireName: String): BackupKind? = entries.firstOrNull { it.wireName == wireName }
    }
}

/** `manifest.json` of a backup (A33): versions, and per file its size and SHA-256 (workspace files with id and name). */
@Serializable
internal data class BackupManifest(
    val format: String,
    val formatVersion: Int,
    /** Epoch milliseconds when the snapshots were taken (an upload keeps the original time). */
    val createdAt: Long,
    val kind: String,
    val note: String? = null,
    val serverVersion: String,
    /** The workspace files' server schema ([ServerSchema.VERSION]) and `accounts.db`'s ([AccountsSchema.VERSION]). */
    val workspaceSchema: Int,
    val accountsSchema: Int? = null,
    val files: List<BackupFile>,
) {
    companion object {
        const val FORMAT: String = "hiki-backup"

        /** 2: may list the published sites' blobs (`published/…`); an older server says "made by a newer Hiki". 1 is still read. */
        const val FORMAT_VERSION: Int = 2
    }
}

@Serializable
internal data class BackupFile(
    val path: String,
    val bytes: Long,
    val sha256: String,
    val workspaceId: String? = null,
    /** The workspace's name when the backup was made (admins see names, never titles or text, A30). */
    val workspaceName: String? = null,
    @SerialName("kind") val fileKind: String? = null,
)

/** One backup on this server, as `/admin/backups` lists it. */
class BackupInfo internal constructor(val id: String, internal val manifest: BackupManifest) {
    val createdAt: Instant get() = Instant.fromEpochMilliseconds(manifest.createdAt)
    val kind: BackupKind get() = BackupKind.of(manifest.kind) ?: BackupKind.Manual
    val note: String? get() = manifest.note
    val totalBytes: Long get() = manifest.files.sumOf { it.bytes }
    val hasAccounts: Boolean get() = manifest.files.any { it.path == BackupNames.ACCOUNTS }
    val hasServerKey: Boolean get() = manifest.files.any { it.path == BackupNames.SERVER_KEY }

    /** Whether it holds published sites' files (docs/publish.md §10). */
    val hasPublished: Boolean get() = manifest.files.any { BackupNames.publishedHashOf(it.path) != null }
    val serverVersion: String get() = manifest.serverVersion

    /** The workspaces in the backup: id, name, size. */
    val workspaces: List<Triple<String, String, Long>>
        get() = manifest.files.mapNotNull { file -> file.workspaceId?.takeIf { file.path == BackupNames.workspace(it) }?.let { Triple(it, file.workspaceName ?: it, file.bytes) } }
}

/** The schedule and retention (A33: on by default, daily at 03:00 server time, keep 7 daily and 4 weekly). */
data class BackupSchedule(val enabled: Boolean, val hour: Int, val keepDaily: Int, val keepWeekly: Int, val includeServerKey: Boolean)

/** A restore's outcome. [restartNeeded]: the backup's server key differs and was written; it takes effect on restart. */
sealed interface RestoreResult {
    data class Done(val safetyBackupId: String, val restartNeeded: Boolean = false) : RestoreResult

    data class Refused(val message: String) : RestoreResult
}

/** An upload's outcome: the new backup (kind Uploaded), or why the file was refused (nothing was replaced). */
sealed interface ImportResult {
    data class Imported(val backup: BackupInfo) : ImportResult

    data class Refused(val message: String) : ImportResult
}

/** The panel's view of a running backup ("Writing snapshots…") and of the last failure. */
class RunningBackup(val kind: BackupKind, val startedAt: Instant)

/**
 * **Built-in backups** (accounts.md A33; decided by the user 2026-11-16: "built in backups that are not this difficult").
 * Everything happens from `/admin/backups`; nothing needs the command line.
 *
 * - **Create:** each workspace file and `accounts.db` is copied with `VACUUM INTO` over its own connection (a consistent,
 *   compacted snapshot; writers don't pause) into `backups/.incomplete-<id>/`, with the icons, the server image, and the
 *   server key only if the admin chose it; with `accounts.db`, the published sites' blobs its snapshot lists
 *   ([copyPublishedBlobs]); `manifest.json` lists every file's size and SHA-256; one rename makes the
 *   backup `backups/<id>/` (a crash never leaves a half backup in the list).
 * - **Schedule:** on by default, daily at [BackupSchedule.hour] server time (Sundays' is the weekly one); retention keeps
 *   the newest [BackupSchedule.keepDaily] daily and [BackupSchedule.keepWeekly] weekly backups. Manual, safety and
 *   uploaded backups stay until deleted.
 * - **Download:** one `.tar` ([writeArchive]), streamed.
 * - **Upload:** streamed to disk (at most [uploadLimit]), read by [extractTar] (regular files with known names only),
 *   then validated like a restore before it is listed: manifest (JSON depth limit, strict decoding), sizes and SHA-256,
 *   each database opened in a scratch directory with `trusted_schema = OFF`, `PRAGMA quick_check`, the schema version
 *   (a newer one is refused: "made by a newer Hiki"), and a workspace file must hold its own id.
 * - **Restore:** from a copy in a scratch directory, checked again, migrated if older and given a **new incarnation**
 *   ([startNewIncarnation]: every device's cursor is refused, so the apps ask "Use the server's workspace?"), after an
 *   automatic **safety backup** of what is replaced. One workspace: closed for writes during the swap
 *   ([WorkspaceRegistry.replacing]), its sockets closed. The whole server: **maintenance mode** (503), every socket
 *   closed, `accounts.db` reopened ([AccountsDatabase.reopenAfter]), `<data>/published/` made to match it
 *   ([restorePublished]), caches forgotten.
 *
 * Every action writes an audit event (A34). Never reads page content: databases are copied and checked as files.
 */
@OptIn(ExperimentalAtomicApi::class)
class Backups(
    private val dataDirectory: String,
    private val registry: WorkspaceRegistry,
    private val workspaces: Workspaces,
    private val accounts: Accounts,
    private val sockets: SyncSockets?,
    val maintenance: Maintenance,
    private val clock: Clock = Clock.System,
    private val log: (String) -> Unit = {},
    /** The largest backup upload accepted (bytes); `HIKI_BACKUP_UPLOAD_LIMIT_MB`, default 4 GB. */
    val uploadLimit: Long = DEFAULT_UPLOAD_LIMIT,
    /** Its remembered usage is forgotten after a restore, so the quota reads the restored files at once. */
    private val quotas: StorageQuotas? = null,
) {
    val directory: String = "$dataDirectory/$BACKUPS_DIRECTORY"
    private val operations = Mutex()
    private val running = AtomicReference<RunningBackup?>(null)
    private val failure = AtomicReference<Pair<Instant, String>?>(null)
    private var lastScheduledAttemptDay: Long? = null
    private val json = backupManifestJson

    /** The backup being written, if any. */
    val current: RunningBackup? get() = running.load()

    /** The last failed backup (time, reason), until one succeeds. */
    val lastFailure: Pair<Instant, String>? get() = failure.load()

    /** Creates `backups/` (owner-only). */
    fun prepare() {
        val root = Path(directory)
        if (!SystemFileSystem.exists(root)) SystemFileSystem.createDirectories(root)
        restrictToOwner(directory, isDirectory = true)
    }

    /** At startup only: removes what a crash left behind (incomplete backups, scratch copies, uploads). */
    fun removeLeftovers() {
        prepare()
        for (entry in SystemFileSystem.list(Path(directory))) if (entry.name.startsWith(".")) deleteRecursively(entry)
    }

    // ---- Settings ----

    suspend fun schedule(): BackupSchedule = accounts.database.transaction {
        BackupSchedule(
            enabled = setting(AccountAdmin.DAILY_BACKUPS) != "false",
            hour = setting(HOUR)?.toIntOrNull()?.takeIf { it in 0..23 } ?: DEFAULT_HOUR,
            keepDaily = setting(KEEP_DAILY)?.toIntOrNull()?.takeIf { it in 1..MAX_KEEP } ?: DEFAULT_KEEP_DAILY,
            keepWeekly = setting(KEEP_WEEKLY)?.toIntOrNull()?.takeIf { it in 0..MAX_KEEP } ?: DEFAULT_KEEP_WEEKLY,
            includeServerKey = setting(INCLUDE_KEY) == "true",
        )
    }

    /** Changes the schedule; each changed key writes `settings.changed` (A34). Values are clamped to their ranges. */
    suspend fun updateSchedule(actor: Actor, client: ClientAddress?, enabled: Boolean? = null, hour: Int? = null, keepDaily: Int? = null, keepWeekly: Int? = null, includeServerKey: Boolean? = null) {
        val now = clock.now()
        accounts.database.transaction {
            val changes = listOfNotNull(
                enabled?.let { AccountAdmin.DAILY_BACKUPS to it.toString() },
                hour?.let { HOUR to it.coerceIn(0, 23).toString() },
                keepDaily?.let { KEEP_DAILY to it.coerceIn(1, MAX_KEEP).toString() },
                keepWeekly?.let { KEEP_WEEKLY to it.coerceIn(0, MAX_KEEP).toString() },
                includeServerKey?.let { INCLUDE_KEY to it.toString() },
            )
            for ((key, value) in changes) {
                if (setting(key) == value) continue
                setSetting(key, value)
                audit(actor, "settings.changed", now, "setting", key, client?.coarse, mapOf("value" to value))
            }
        }
    }

    // ---- Listing ----

    /** Every complete backup, newest first. */
    fun list(): List<BackupInfo> {
        val root = Path(directory)
        if (!SystemFileSystem.exists(root)) return emptyList()
        return SystemFileSystem.list(root).filter { ID.matches(it.name) }.mapNotNull { readInfo(it.name) }.sortedByDescending { it.manifest.createdAt }
    }

    /** Backup [id], or null (an id that isn't one never touches the disk). */
    fun find(id: String): BackupInfo? = if (ID.matches(id)) readInfo(id) else null

    private fun readInfo(id: String): BackupInfo? = runCatching {
        val manifestPath = Path(directory, id, BackupNames.MANIFEST)
        if (!SystemFileSystem.exists(manifestPath)) return null
        BackupInfo(id, decodeManifest(SystemFileSystem.source(manifestPath).buffered().use { it.readString() }))
    }.getOrNull()

    /** Bytes used by `backups/`. */
    fun totalBytes(): Long = list().sumOf { info -> info.manifest.files.sumOf { it.bytes } }

    // ---- Create ----

    /**
     * Starts a backup in [scope] and returns at once ("Back up now"); false if a backup or restore is running. The list
     * shows it as running until it is done.
     */
    fun start(scope: CoroutineScope, kind: BackupKind, actor: Actor, client: ClientAddress?, workspaceIds: List<String>? = null): Boolean {
        if (!operations.tryLock()) return false
        scope.launch {
            try {
                createLocked(kind, note = null, workspaceIds, includeAccounts = workspaceIds == null, actor, client)
            } catch (failure: Throwable) {
                // createLocked recorded it.
            } finally {
                operations.unlock()
            }
        }
        return true
    }

    /** Creates a backup and waits for it (the schedule, tests). */
    suspend fun backUp(kind: BackupKind, actor: Actor, client: ClientAddress? = null, workspaceIds: List<String>? = null, note: String? = null): BackupInfo =
        operations.withLock { createLocked(kind, note, workspaceIds, includeAccounts = workspaceIds == null, actor, client) }

    private suspend fun createLocked(kind: BackupKind, note: String?, workspaceIds: List<String>?, includeAccounts: Boolean, actor: Actor, client: ClientAddress?): BackupInfo {
        val now = clock.now()
        running.store(RunningBackup(kind, now))
        try {
            val includeKey = schedule().includeServerKey && includeAccounts
            val registered = accounts.workspaces.allRegistered().filter { workspaceIds == null || it.id in workspaceIds }
            val info = withContext(Dispatchers.IO) {
                prepare()
                val id = newId(now, kind)
                val incomplete = Path(directory, ".incomplete-$id")
                SystemFileSystem.createDirectories(Path(incomplete, BackupNames.WORKSPACES))
                restrictToOwner(incomplete.toString(), isDirectory = true)
                restrictToOwner(Path(incomplete, BackupNames.WORKSPACES).toString(), isDirectory = true)
                val files = ArrayList<BackupFile>()
                for (workspace in registered) {
                    if (!registry.files.exists(workspace.id)) continue
                    val target = Path(incomplete, BackupNames.workspace(workspace.id))
                    vacuumInto(registry.files.directory, registry.files.fileName(workspace.id), target)
                    files += describe(incomplete, BackupNames.workspace(workspace.id), workspace.id, workspace.name, "workspace")
                    val icon = Path(registry.files.directory, "${workspace.id}.icon.png")
                    if (SystemFileSystem.exists(icon)) {
                        copyFile(icon, Path(incomplete, BackupNames.workspaceIcon(workspace.id)))
                        files += describe(incomplete, BackupNames.workspaceIcon(workspace.id), workspace.id, workspace.name, "icon")
                    }
                }
                if (includeAccounts) {
                    vacuumInto(dataDirectory, ACCOUNTS_DATABASE_FILE, Path(incomplete, BackupNames.ACCOUNTS))
                    // Before the snapshot is described: reading its list of blobs opens it.
                    files += copyPublishedBlobs(dataDirectory, incomplete, log)
                    files += describe(incomplete, BackupNames.ACCOUNTS, null, null, "accounts")
                    val serverIcon = Path(dataDirectory, SERVER_ICON_FILE_NAME)
                    if (SystemFileSystem.exists(serverIcon)) {
                        copyFile(serverIcon, Path(incomplete, BackupNames.SERVER_ICON))
                        files += describe(incomplete, BackupNames.SERVER_ICON, null, null, "serverIcon")
                    }
                    if (includeKey) {
                        copyFile(Path(dataDirectory, SERVER_KEY_FILE), Path(incomplete, BackupNames.SERVER_KEY))
                        files += describe(incomplete, BackupNames.SERVER_KEY, null, null, "serverKey")
                    }
                }
                val manifest = BackupManifest(
                    BackupManifest.FORMAT, BackupManifest.FORMAT_VERSION, now.toEpochMilliseconds(), kind.wireName, note, SERVER_VERSION,
                    ServerSchema.VERSION, if (includeAccounts) AccountsSchema.VERSION else null, files,
                )
                writeManifest(incomplete, manifest)
                SystemFileSystem.atomicMove(incomplete, Path(directory, id))
                BackupInfo(id, manifest)
            }
            failure.store(null)
            accounts.database.transaction {
                audit(actor, "backup.created", clock.now(), "backup", info.id, client?.coarse, mapOf("kind" to kind.wireName, "workspaces" to info.workspaces.size.toString(), "bytes" to info.totalBytes.toString()))
            }
            log("Backup ${info.id} done: ${info.manifest.files.size} files, ${info.totalBytes} bytes")
            return info
        } catch (problem: Throwable) {
            val reason = problem.message?.take(200) ?: problem::class.simpleName ?: "unknown"
            failure.store(clock.now() to reason)
            log("Backup failed: ${problem::class.simpleName}")
            runCatching { accounts.database.transaction { audit(actor, "backup.failed", clock.now(), "backup", null, client?.coarse, mapOf("kind" to kind.wireName)) } }
            throw problem
        } finally {
            running.store(null)
        }
    }

    private fun newId(now: Instant, kind: BackupKind): String = newBackupId(directory, now, kind)

    /** Deletes backup [id] (audited). False if there is none. */
    suspend fun delete(id: String, actor: Actor, client: ClientAddress?): Boolean = operations.withLock {
        val info = find(id) ?: return false
        withContext(Dispatchers.IO) { deleteRecursively(Path(directory, info.id)) }
        accounts.database.transaction { audit(actor, "backup.deleted", clock.now(), "backup", info.id, client?.coarse) }
        true
    }

    // ---- Schedule ----

    /** Runs the schedule in [scope]: every 30 s, the day's backup once its hour has come; then retention. */
    fun startScheduler(scope: CoroutineScope): Job = scope.launch {
        runCatching { withContext(Dispatchers.IO) { removeLeftovers() } }
        while (isActive) {
            delay(30.seconds)
            runCatching { runScheduled() }
        }
    }

    /** One tick of the schedule (tests call it with a moved clock): the day's backup if due, then retention. */
    suspend fun runScheduled(): BackupInfo? {
        val schedule = schedule()
        if (!schedule.enabled) return null
        val now = clock.now()
        val local = CivilTime.local(now)
        if (local.hour < schedule.hour) return null
        val today = local.epochDay
        val scheduledKinds = setOf(BackupKind.Daily, BackupKind.Weekly)
        if (list().any { it.kind in scheduledKinds && CivilTime.local(it.createdAt).epochDay == today }) return null
        if (lastScheduledAttemptDay == today) return null
        lastScheduledAttemptDay = today
        val kind = if (local.dayOfWeek == 7) BackupKind.Weekly else BackupKind.Daily
        val created = runCatching { backUp(kind, Actor.System) }.getOrNull()
        prune(schedule)
        return created
    }

    /** Retention: the newest [BackupSchedule.keepDaily] daily and [BackupSchedule.keepWeekly] weekly backups stay. */
    suspend fun prune(schedule: BackupSchedule? = null) {
        val rules = schedule ?: schedule()
        operations.withLock {
            val all = list()
            val surplus = all.filter { it.kind == BackupKind.Daily }.drop(rules.keepDaily) + all.filter { it.kind == BackupKind.Weekly }.drop(rules.keepWeekly)
            for (backup in surplus) {
                withContext(Dispatchers.IO) { deleteRecursively(Path(directory, backup.id)) }
                accounts.database.transaction { audit(Actor.System, "backup.expired", clock.now(), "backup", backup.id) }
                log("Backup ${backup.id} removed by retention")
            }
        }
    }

    /** When the next scheduled backup runs (server time), or null when the schedule is off. */
    suspend fun nextRun(): Instant? {
        val schedule = schedule()
        if (!schedule.enabled) return null
        val now = clock.now()
        val local = CivilTime.local(now)
        val doneToday = list().any { (it.kind == BackupKind.Daily || it.kind == BackupKind.Weekly) && CivilTime.local(it.createdAt).epochDay == local.epochDay }
        val secondsIntoDay = local.hour * 3600 + local.minute * 60 + local.second
        val startOfToday = now - secondsIntoDay.seconds
        val todayAt = startOfToday + (schedule.hour * 3600).seconds
        return if (!doneToday && now < todayAt) todayAt else if (!doneToday && now >= todayAt) now else todayAt + 1.days
    }

    // ---- Download ----

    /** The `.tar` of [backup]: manifest first, then its files; [size] bytes. */
    fun archiveSize(backup: BackupInfo): Long =
        Tar.archiveSize(listOf(manifestBytes(backup).size.toLong()) + backup.manifest.files.map { it.bytes })

    /** Streams [backup]'s `.tar` to [write] in chunks of at most 64 KB (the download, A33). */
    suspend fun writeArchive(backup: BackupInfo, write: suspend (ByteArray, Int) -> Unit) {
        val modified = backup.manifest.createdAt / 1000
        val manifest = manifestBytes(backup)
        write(Tar.header(BackupNames.MANIFEST, manifest.size.toLong(), modified), Tar.BLOCK)
        write(manifest, manifest.size)
        write(ByteArray(Tar.padding(manifest.size.toLong())), Tar.padding(manifest.size.toLong()))
        val chunk = ByteArray(64 * 1024)
        for (file in backup.manifest.files) {
            write(Tar.header(file.path, file.bytes, modified), Tar.BLOCK)
            val source = withContext(Dispatchers.IO) { SystemFileSystem.source(Path(directory, backup.id, file.path)).buffered() }
            source.use {
                var left = file.bytes
                while (left > 0) {
                    val read = withContext(Dispatchers.IO) { it.readAtMostTo(chunk, 0, minOf(left, chunk.size.toLong()).toInt()) }
                    check(read > 0) { "backup file ${file.path} is shorter than its manifest says" }
                    write(chunk, read)
                    left -= read
                }
            }
            val padding = Tar.padding(file.bytes)
            if (padding > 0) write(ByteArray(padding), padding)
        }
        write(Tar.END, Tar.END.size)
    }

    private fun manifestBytes(backup: BackupInfo): ByteArray =
        SystemFileSystem.source(Path(directory, backup.id, BackupNames.MANIFEST)).buffered().use { it.readByteArray() }

    /** Writes `backup.downloaded` (A33: downloads are audited). */
    suspend fun auditDownload(backup: BackupInfo, actor: Actor, client: ClientAddress?) {
        accounts.database.transaction { audit(actor, "backup.downloaded", clock.now(), "backup", backup.id, client?.coarse) }
    }

    // ---- Upload ----

    /**
     * Reads an uploaded `.tar` from [channel] to disk (refused above [uploadLimit]), then validates and lists it (kind
     * Uploaded). Nothing on the server is replaced here: restoring it is a separate, confirmed step.
     */
    suspend fun import(channel: ByteReadChannel, actor: Actor, client: ClientAddress?): ImportResult = operations.withLock {
        val upload = Path(directory, ".upload-${randomName()}.tar")
        try {
            withContext(Dispatchers.IO) { prepare() }
            var total = 0L
            val chunk = ByteArray(64 * 1024)
            SystemFileSystem.sink(upload).buffered().use { sink ->
                while (true) {
                    val read = channel.readAvailable(chunk, 0, chunk.size)
                    if (read < 0) break
                    if (read == 0) continue
                    total += read
                    if (total > uploadLimit) return@withLock ImportResult.Refused("The file is larger than this server accepts (${uploadLimit / 1_000_000} MB).")
                    sink.write(chunk, 0, read)
                }
            }
            if (total == 0L) return@withLock ImportResult.Refused("Choose a backup file (.tar) first.")
            val info = try {
                withContext(Dispatchers.IO) { importArchive(upload) }
            } catch (refused: BackupRefusedException) {
                accounts.database.transaction { audit(actor, "backup.uploadRefused", clock.now(), "backup", null, client?.coarse) }
                return@withLock ImportResult.Refused(refused.message ?: "This file can't be restored.")
            }
            accounts.database.transaction { audit(actor, "backup.uploaded", clock.now(), "backup", info.id, client?.coarse, mapOf("bytes" to total.toString())) }
            log("Backup ${info.id} uploaded and checked")
            ImportResult.Imported(info)
        } finally {
            withContext(Dispatchers.IO) { if (SystemFileSystem.exists(upload)) SystemFileSystem.delete(upload) }
        }
    }

    /** Extracts and validates [archive] into a new backup of kind Uploaded. Throws [BackupRefusedException]. */
    internal fun importArchive(archive: Path): BackupInfo {
        val scratch = Path(directory, ".scratch-${randomName()}")
        try {
            val extracted = SystemFileSystem.source(archive).buffered().use { extractTar(it, scratch, uploadLimit) }
            val manifestFile = extracted.firstOrNull { it.name == BackupNames.MANIFEST } ?: throw BackupRefusedException("This isn't a Hiki backup (it has no manifest.json).")
            val manifest = readManifestFile(scratch)
            val listed = manifest.files.associateBy { it.path }
            val present = extracted.filter { it !== manifestFile }.associateBy { it.name }
            if (listed.keys != present.keys) throw BackupRefusedException("The backup's files don't match its manifest.")
            for ((path, file) in listed) {
                val actual = present.getValue(path)
                if (actual.bytes != file.bytes || actual.sha256 != file.sha256) throw BackupRefusedException("A file in the backup is damaged (its checksum doesn't match).")
            }
            checkDatabases(scratch, manifest, migrate = false)
            // The checks opened the copies (WAL mode, `quick_check`): describe the files again so the manifest stays exact.
            val now = clock.now()
            val files = manifest.files.map { file -> describe(scratch, file.path, file.workspaceId, file.workspaceName, file.fileKind) }
            val original = CivilTime.local(Instant.fromEpochMilliseconds(manifest.createdAt))
            val rewritten = manifest.copy(
                kind = BackupKind.Uploaded.wireName,
                note = "Made ${original.date} ${original.clock} by Hiki ${manifest.serverVersion}",
                files = files,
            )
            writeManifest(scratch, rewritten)
            val id = newId(now, BackupKind.Uploaded)
            SystemFileSystem.atomicMove(scratch, Path(directory, id))
            return BackupInfo(id, rewritten)
        } finally {
            if (SystemFileSystem.exists(scratch)) deleteRecursively(scratch)
        }
    }

    private fun readManifestFile(directoryPath: Path): BackupManifest {
        val text = SystemFileSystem.source(Path(directoryPath, BackupNames.MANIFEST)).buffered().use { it.readString() }
        val manifest = decodeManifest(text)
        if (manifest.files.any { !BackupNames.isAllowed(it.path) || it.path == BackupNames.MANIFEST }) throw BackupRefusedException("The backup's manifest lists a file a Hiki backup doesn't have.")
        if (manifest.files.map { it.path }.toSet().size != manifest.files.size) throw BackupRefusedException("The backup's manifest lists a file twice.")
        for (file in manifest.files) {
            val workspaceId = BackupNames.workspaceIdOf(file.path)
            if (workspaceId != null && file.workspaceId != workspaceId) throw BackupRefusedException("The backup's manifest is inconsistent.")
            // A published file is named by its content: another content under that name would be served for it.
            val blobHash = BackupNames.publishedHashOf(file.path)
            if (blobHash != null && (file.sha256 != blobHash || file.workspaceId != null)) throw BackupRefusedException("The backup's manifest is inconsistent.")
        }
        return manifest
    }

    /** The manifest in [text]: depth-limited (JsonLimits), strictly decoded, of a format this server reads. */
    private fun decodeManifest(text: String): BackupManifest {
        if (text.length > MAX_MANIFEST_BYTES || JsonLimits.exceedsJsonDepth(text)) throw BackupRefusedException("The backup's manifest can't be read.")
        val manifest = try {
            json.decodeFromString(BackupManifest.serializer(), text)
        } catch (problem: SerializationException) {
            throw BackupRefusedException("The backup's manifest can't be read.")
        } catch (problem: IllegalArgumentException) {
            throw BackupRefusedException("The backup's manifest can't be read.")
        }
        if (manifest.format != BackupManifest.FORMAT) throw BackupRefusedException("This isn't a Hiki backup.")
        if (manifest.formatVersion > BackupManifest.FORMAT_VERSION) throw BackupRefusedException("This backup was made by a newer Hiki. Update this server first.")
        if (manifest.files.size > MAX_ENTRIES) throw BackupRefusedException("The backup's manifest lists too many files.")
        return manifest
    }

    // ---- Checks ----

    /**
     * Opens every database of the backup in [scratch] (a copy) and checks it: SQLite's header, `trusted_schema = OFF`
     * before anything else runs, `PRAGMA quick_check`, the schema version (newer: "made by a newer Hiki"), a workspace
     * file's own id. With [migrate], older schemas are migrated on the copy and every workspace gets a new incarnation.
     */
    private fun checkDatabases(scratch: Path, manifest: BackupManifest, migrate: Boolean) {
        for (file in manifest.files) {
            when {
                file.path == BackupNames.ACCOUNTS -> checkDatabase(scratch.toString(), BackupNames.ACCOUNTS, expectedWorkspaceId = null, migrate)
                BackupNames.workspaceIdOf(file.path) != null ->
                    checkDatabase(Path(scratch, BackupNames.WORKSPACES).toString(), "${file.workspaceId}.db", file.workspaceId, migrate)
            }
        }
    }

    private fun checkDatabase(directoryPath: String, fileName: String, expectedWorkspaceId: String?, migrate: Boolean) {
        val what = if (expectedWorkspaceId == null) "accounts.db" else "a workspace file"
        val path = Path(directoryPath, fileName)
        val header = SystemFileSystem.source(path).buffered().use { source -> ByteArray(16).also { var filled = 0; while (filled < 16) { val read = source.readAtMostTo(it, filled, 16); if (read <= 0) break; filled += read } } }
        if (!header.contentEquals("SQLite format 3\u0000".encodeToByteArray())) throw BackupRefusedException("In this backup, $what isn't a database.")
        val driver = try {
            openSqlDriver(directoryPath, fileName)
        } catch (problem: Throwable) {
            throw BackupRefusedException("In this backup, $what can't be opened.")
        }
        try {
            val executor = DriverSqlExecutor(driver)
            // Before anything reads the schema: functions in views, triggers and defaults run only if innocuous.
            executor.executeBlocking("PRAGMA trusted_schema = OFF")
            val check = executor.queryBlocking("PRAGMA quick_check") { it.text(0) }
            if (check != listOf("ok")) throw BackupRefusedException("In this backup, $what is damaged.")
            val tables = executor.queryBlocking("SELECT name FROM sqlite_master WHERE type = 'table'") { it.text(0) }.toSet()
            if ("meta" !in tables) throw BackupRefusedException("In this backup, $what isn't a Hiki database.")
            val version = executor.queryBlocking("SELECT value FROM meta WHERE key = 'schema_version'") { it.text(0) }.firstOrNull()?.toIntOrNull()
                ?: throw BackupRefusedException("In this backup, $what isn't a Hiki database.")
            if (expectedWorkspaceId == null) {
                if (version > AccountsSchema.VERSION) throw BackupRefusedException("This backup was made by a newer Hiki (accounts schema $version). Update this server first.")
                if (migrate) AccountsDatabase.prepare(driver)
            } else {
                if (version > ServerSchema.VERSION) throw BackupRefusedException("This backup was made by a newer Hiki (workspace schema $version). Update this server first.")
                val storedId = executor.queryBlocking("SELECT value FROM meta WHERE key = 'workspace_id'") { it.text(0) }.firstOrNull()
                if (storedId != expectedWorkspaceId) throw BackupRefusedException("In this backup, a workspace file holds another workspace.")
                if (migrate) {
                    prepareServerDatabase(driver, expectedWorkspaceId)
                    startNewIncarnation(driver)
                }
            }
            executor.queryBlocking("PRAGMA wal_checkpoint(TRUNCATE)") { it.long(0) }
        } catch (refused: BackupRefusedException) {
            throw refused
        } catch (problem: NewerServerDatabaseException) {
            throw BackupRefusedException("This backup was made by a newer Hiki. Update this server first.")
        } catch (problem: NewerAccountsDatabaseException) {
            throw BackupRefusedException("This backup was made by a newer Hiki. Update this server first.")
        } catch (problem: Throwable) {
            throw BackupRefusedException("In this backup, $what can't be read.")
        } finally {
            runCatching { driver.close() }
            deleteCompanions(directoryPath, fileName)
        }
    }

    /** Validates backup [id] on the server as an upload is validated (checksums, then the databases on a scratch copy). */
    suspend fun verify(id: String): String? = operations.withLock {
        val info = find(id) ?: return@withLock "This backup doesn't exist."
        withContext(Dispatchers.IO) {
            val scratch = Path(directory, ".scratch-${randomName()}")
            try {
                copyVerified(info, scratch, info.manifest.files)
                checkDatabases(scratch, info.manifest, migrate = false)
                null
            } catch (refused: BackupRefusedException) {
                refused.message
            } finally {
                if (SystemFileSystem.exists(scratch)) deleteRecursively(scratch)
            }
        }
    }

    // ---- Restore ----

    /**
     * Restores workspace [workspaceId] from backup [backupId] (A33 "One workspace"): a checked, migrated copy with a new
     * incarnation replaces the file after a safety backup of the current one; the workspace is closed for writes only
     * during the swap, its sockets are closed, `workspace_index` is rebuilt when it opens again.
     */
    suspend fun restoreWorkspace(backupId: String, workspaceId: String, actor: Actor, client: ClientAddress?): RestoreResult = operations.withLock {
        val info = find(backupId) ?: return@withLock RestoreResult.Refused("This backup doesn't exist.")
        val file = info.manifest.files.firstOrNull { it.path == BackupNames.workspace(workspaceId) }
            ?: return@withLock RestoreResult.Refused("This backup doesn't hold that workspace.")
        val registered = accounts.workspaces.registered(workspaceId)
            ?: return@withLock RestoreResult.Refused("That workspace isn't on this server any more. Restore the whole server to bring it back.")
        val scratch = Path(directory, ".scratch-${randomName()}")
        try {
            val icon = info.manifest.files.firstOrNull { it.path == BackupNames.workspaceIcon(workspaceId) }
            try {
                withContext(Dispatchers.IO) {
                    copyVerified(info, scratch, listOfNotNull(file, icon))
                    checkDatabase(Path(scratch, BackupNames.WORKSPACES).toString(), "$workspaceId.db", workspaceId, migrate = true)
                }
            } catch (refused: BackupRefusedException) {
                return@withLock RestoreResult.Refused(refused.message ?: "This backup can't be restored.")
            }
            val safety = createLocked(BackupKind.Safety, "Before restoring ${registered.name}", listOf(workspaceId), includeAccounts = false, Actor.System, null)
            val iconBytes = icon?.let { withContext(Dispatchers.IO) { SystemFileSystem.source(Path(scratch, it.path)).buffered().use { source -> source.readByteArray() } } }
            registry.replacing(setOf(workspaceId)) {
                sockets?.closeForRestore(workspaceId)
                withContext(Dispatchers.IO) { swapInto(Path(scratch, BackupNames.workspace(workspaceId)), registry.files.directory, registry.files.fileName(workspaceId)) }
                workspaces.setIcon(workspaceId, iconBytes, icon?.sha256)
            }
            // Opening it again rebuilds workspace_index from the restored file (A11).
            registry.withWorkspace(workspaceId) {}
            quotas?.forgetMeasurements()
            accounts.database.transaction {
                audit(actor, "backup.restored", clock.now(), "workspace", workspaceId, client?.coarse, mapOf("backup" to info.id, "safetyBackup" to safety.id, "scope" to "workspace"))
            }
            log("Restored workspace $workspaceId from backup ${info.id} (safety backup ${safety.id})")
            RestoreResult.Done(safety.id)
        } finally {
            withContext(Dispatchers.IO) { if (SystemFileSystem.exists(scratch)) deleteRecursively(scratch) }
        }
    }

    /**
     * Restores the whole server from backup [backupId] (A33 "The whole server"): every file is checked on a copy first;
     * then a safety backup, maintenance mode (503, every socket closed), `accounts.db` and every workspace file swapped
     * (workspaces the backup doesn't have are removed: they are in the safety backup), the published sites' blobs put
     * back and the unused ones removed, caches forgotten (the storage quota's measurements too), maintenance mode off. The admin's session survives only if the restored `accounts.db` has it.
     */
    suspend fun restoreServer(backupId: String, actor: Actor, client: ClientAddress?): RestoreResult = operations.withLock {
        val info = find(backupId) ?: return@withLock RestoreResult.Refused("This backup doesn't exist.")
        if (!info.hasAccounts) return@withLock RestoreResult.Refused("This backup holds one workspace only. Restore that workspace instead.")
        val scratch = Path(directory, ".scratch-${randomName()}")
        try {
            try {
                withContext(Dispatchers.IO) {
                    copyVerified(info, scratch, info.manifest.files)
                    checkDatabases(scratch, info.manifest, migrate = true)
                }
            } catch (refused: BackupRefusedException) {
                return@withLock RestoreResult.Refused(refused.message ?: "This backup can't be restored.")
            }
            val safety = createLocked(BackupKind.Safety, "Before restoring the whole server", null, includeAccounts = true, Actor.System, null)
            accounts.database.transaction {
                audit(actor, "backup.restoreStarted", clock.now(), "server", null, client?.coarse, mapOf("backup" to info.id, "safetyBackup" to safety.id))
            }
            val restoredIds = info.workspaces.map { it.first }.toSet()
            var restartNeeded = false
            maintenance.begin("restoring")
            try {
                sockets?.closeForRestore(null)
                registry.replacing(null) {
                    withContext(Dispatchers.IO) {
                        accounts.database.reopenAfter { swapInto(Path(scratch, BackupNames.ACCOUNTS), dataDirectory, ACCOUNTS_DATABASE_FILE) }
                    }
                    withContext(Dispatchers.IO) {
                        for (workspaceId in registry.files.list() - restoredIds) {
                            deleteCompanions(registry.files.directory, registry.files.fileName(workspaceId))
                            SystemFileSystem.delete(Path(registry.files.directory, registry.files.fileName(workspaceId)))
                        }
                        registry.files.prepare()
                        for (workspaceId in restoredIds) swapInto(Path(scratch, BackupNames.workspace(workspaceId)), registry.files.directory, registry.files.fileName(workspaceId))
                    }
                    val knownIcons = (registry.files.list() + restoredIds).toSet()
                    for (workspaceId in knownIcons) {
                        val icon = info.manifest.files.firstOrNull { it.path == BackupNames.workspaceIcon(workspaceId) }
                        val bytes = icon?.let { withContext(Dispatchers.IO) { SystemFileSystem.source(Path(scratch, it.path)).buffered().use { source -> source.readByteArray() } } }
                        workspaces.setIcon(workspaceId, bytes, icon?.sha256)
                    }
                    withContext(Dispatchers.IO) {
                        val serverIcon = Path(scratch, BackupNames.SERVER_ICON)
                        if (SystemFileSystem.exists(serverIcon)) {
                            swapInto(serverIcon, dataDirectory, SERVER_ICON_FILE_NAME)
                        } else if (SystemFileSystem.exists(Path(dataDirectory, SERVER_ICON_FILE_NAME))) {
                            SystemFileSystem.delete(Path(dataDirectory, SERVER_ICON_FILE_NAME))
                        }
                        val key = Path(scratch, BackupNames.SERVER_KEY)
                        if (SystemFileSystem.exists(key)) {
                            val restored = SystemFileSystem.source(key).buffered().use { it.readByteArray() }
                            val current = SystemFileSystem.source(Path(dataDirectory, SERVER_KEY_FILE)).buffered().use { it.readByteArray() }
                            if (!restored.contentEquals(current)) {
                                swapInto(key, dataDirectory, SERVER_KEY_FILE)
                                restartNeeded = true
                            }
                        }
                    }
                    restorePublished(scratch, info)
                }
                accounts.forgetCachedState()
                quotas?.forgetMeasurements()
                workspaces.reconcileAll()
                accounts.database.transaction {
                    audit(actor, "backup.restored", clock.now(), "server", null, client?.coarse, mapOf("backup" to info.id, "safetyBackup" to safety.id, "scope" to "server"))
                }
                log("Restored the whole server from backup ${info.id} (safety backup ${safety.id})" + if (restartNeeded) "; restart to use the restored server key" else "")
            } finally {
                maintenance.end()
            }
            RestoreResult.Done(safety.id, restartNeeded)
        } finally {
            withContext(Dispatchers.IO) { if (SystemFileSystem.exists(scratch)) deleteRecursively(scratch) }
        }
    }

    /**
     * The whole-server restore's published files (docs/publish.md §10): the backup's blobs (checked copies in [scratch])
     * are put in place where missing (a blob is named by its content, so one already there is the same), then the blobs
     * the restored `accounts.db` no longer lists are removed (anything the replaced `accounts.db` listed is in the safety
     * backup). `<data>/published/` then matches the restored versions; a blob an older backup lacks is generated again
     * from its version's bundle when it is first served. Runs in maintenance mode: nothing publishes meanwhile.
     */
    private suspend fun restorePublished(scratch: Path, backup: BackupInfo) {
        val referenced = accounts.database.transaction { with(io.hiki.server.publish.PublishStore) { referencedBlobs() } }
        withContext(Dispatchers.IO) {
            val root = Path(dataDirectory, PublishedBlobs.DIRECTORY)
            for (file in backup.manifest.files) {
                val hash = BackupNames.publishedHashOf(file.path) ?: continue
                val shard = Path(root, hash.take(2))
                val target = Path(shard, hash)
                if (SystemFileSystem.exists(target)) continue
                if (!SystemFileSystem.exists(shard)) SystemFileSystem.createDirectories(shard)
                SystemFileSystem.atomicMove(Path(scratch, file.path), target)
            }
            if (!SystemFileSystem.exists(root)) return@withContext
            var removed = 0
            for (shard in SystemFileSystem.list(root)) {
                if (SystemFileSystem.metadataOrNull(shard)?.isDirectory != true) continue
                for (blob in SystemFileSystem.list(shard)) {
                    if (BackupNames.isBlobHash(blob.name) && blob.name !in referenced) {
                        SystemFileSystem.delete(blob)
                        removed++
                    }
                }
                if (SystemFileSystem.list(shard).isEmpty()) SystemFileSystem.delete(shard)
            }
            if (removed > 0) log("Removed $removed published files the restored versions don't use")
        }
    }

    // ---- Files ----

    /** Copies [files] of [backup] into [scratch], checking each one's size and SHA-256 against the manifest. */
    private fun copyVerified(backup: BackupInfo, scratch: Path, files: List<BackupFile>) {
        SystemFileSystem.createDirectories(Path(scratch, BackupNames.WORKSPACES))
        restrictToOwner(scratch.toString(), isDirectory = true)
        for (file in files) {
            val source = Path(directory, backup.id, file.path)
            if (!SystemFileSystem.exists(source)) throw BackupRefusedException("A file of this backup is missing.")
            val target = Path(scratch, file.path)
            target.parent?.let { parent ->
                if (!SystemFileSystem.exists(parent)) {
                    SystemFileSystem.createDirectories(parent)
                    restrictToOwner(parent.toString(), isDirectory = true)
                }
            }
            val hash = StreamingSha256()
            var total = 0L
            val chunk = ByteArray(64 * 1024)
            SystemFileSystem.source(source).buffered().use { input ->
                SystemFileSystem.sink(target).buffered().use { output ->
                    while (true) {
                        val read = input.readAtMostTo(chunk)
                        if (read <= 0) break
                        output.write(chunk, 0, read)
                        hash.update(chunk, 0, read)
                        total += read
                    }
                }
            }
            restrictToOwner(target.toString(), isDirectory = false)
            if (total != file.bytes || hexOf(hash.digest()) != file.sha256) throw BackupRefusedException("A file in this backup is damaged (its checksum doesn't match).")
        }
    }

    /** Puts [source] in place as [directoryPath]/[fileName]: the old file's WAL companions go, then one rename. */
    private fun swapInto(source: Path, directoryPath: String, fileName: String) {
        deleteCompanions(directoryPath, fileName)
        restrictToOwner(source.toString(), isDirectory = false)
        SystemFileSystem.atomicMove(source, Path(directoryPath, fileName))
    }

    private fun randomName(): String = Base64.UrlSafe.encode(secureRandomBytes(9))

    companion object {
        const val BACKUPS_DIRECTORY: String = "backups"
        const val SERVER_KEY_FILE: String = "server-secret.key"
        const val DEFAULT_UPLOAD_LIMIT: Long = 4_000_000_000L
        const val DEFAULT_HOUR: Int = 3
        const val DEFAULT_KEEP_DAILY: Int = 7
        const val DEFAULT_KEEP_WEEKLY: Int = 4
        const val MAX_KEEP: Int = 60

        const val HOUR = "backups.hour"
        const val KEEP_DAILY = "backups.keepDaily"
        const val KEEP_WEEKLY = "backups.keepWeekly"
        const val INCLUDE_KEY = "backups.includeServerKey"

        /** `20261117T030000Z-daily`, `…-manual-2`: the only directory names listed (no path can be smuggled in). */
        val ID = Regex("^[0-9]{8}T[0-9]{6}Z-(daily|weekly|manual|safety|uploaded|preupdate)(-[0-9]{1,4})?$")
    }
}

// ---- Files (shared by [Backups] and the pre-update backup, [backUpBeforeMigration]) ----

internal val backupManifestJson = Json { ignoreUnknownKeys = false; encodeDefaults = true; explicitNulls = false; prettyPrint = true }

/** `20261117T030000Z-daily`, `…-manual-2`: a new backup id in [directory] (never one that exists, complete or not). */
internal fun newBackupId(directory: String, now: Instant, kind: BackupKind): String {
    fun Int.pad(): String = toString().padStart(2, '0')
    val utc = CivilTime.utc(now)
    val stamp = "${utc.year}${utc.month.pad()}${utc.day.pad()}T${utc.hour.pad()}${utc.minute.pad()}${utc.second.pad()}Z-${kind.wireName}"
    var candidate = stamp
    var counter = 2
    while (SystemFileSystem.exists(Path(directory, candidate)) || SystemFileSystem.exists(Path(directory, ".incomplete-$candidate"))) candidate = "$stamp-${counter++}"
    return candidate
}

/** A consistent, compacted snapshot of [directoryPath]/[fileName] at [target], over its own connection. */
internal fun vacuumInto(directoryPath: String, fileName: String, target: Path) {
    val driver = openSqlDriver(directoryPath, fileName)
    try {
        DriverSqlExecutor(driver).executeBlocking("VACUUM INTO ?", listOf(SqlValue.Text(target.toString())))
    } finally {
        driver.close()
    }
    restrictToOwner(target.toString(), isDirectory = false)
}

/**
 * Copies the published sites' blobs that the `accounts.db` snapshot in [backupRoot] lists (docs/publish.md §10) into
 * [backupRoot]`/published/`, and answers their manifest entries. The snapshot decides, so the backup agrees with it: a
 * blob written after the snapshot isn't taken, every version it has finds its files. A blob gone since the snapshot (a
 * purge rewrote its version) or damaged on disk is left out; serving generates a version's missing files again from its
 * bundle. All are copied, not only the images: an image may be gone from its workspace, and a restore then needs no
 * regeneration. Call it before the snapshot is described: reading the list opens the snapshot.
 */
internal fun copyPublishedBlobs(dataDirectory: String, backupRoot: Path, log: (String) -> Unit): List<BackupFile> {
    val hashes = referencedBlobHashes(backupRoot.toString(), BackupNames.ACCOUNTS)
    if (hashes.isEmpty()) return emptyList()
    val published = Path(backupRoot, BackupNames.PUBLISHED)
    SystemFileSystem.createDirectories(published)
    restrictToOwner(published.toString(), isDirectory = true)
    val files = ArrayList<BackupFile>()
    var skipped = 0
    for (hash in hashes.sorted()) {
        val source = Path(dataDirectory, PublishedBlobs.DIRECTORY, hash.take(2), hash)
        if (!SystemFileSystem.exists(source)) {
            skipped++
            continue
        }
        val shard = Path(published, hash.take(2))
        if (!SystemFileSystem.exists(shard)) {
            SystemFileSystem.createDirectories(shard)
            restrictToOwner(shard.toString(), isDirectory = true)
        }
        val target = Path(shard, hash)
        val copied = try {
            copyFile(source, target)
            describe(backupRoot, BackupNames.published(hash), null, null, "published")
        } catch (problem: kotlinx.io.IOException) {
            null
        }
        if (copied == null || copied.sha256 != hash) {
            if (SystemFileSystem.exists(target)) SystemFileSystem.delete(target)
            skipped++
            continue
        }
        files += copied
    }
    if (skipped > 0) log("Backup: $skipped published files were missing or damaged; serving generates them again from their versions")
    return files
}

/** The blob hashes `published_files` lists in the database [directoryPath]/[fileName] (none before publishing existed). */
private fun referencedBlobHashes(directoryPath: String, fileName: String): Set<String> {
    val driver = openSqlDriver(directoryPath, fileName)
    try {
        val executor = DriverSqlExecutor(driver)
        val tables = executor.queryBlocking("SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'published_files'") { it.text(0) }
        if (tables.isEmpty()) return emptySet()
        return executor.queryBlocking("SELECT DISTINCT blob_hash FROM published_files") { it.text(0) }.filter(BackupNames::isBlobHash).toSet()
    } finally {
        driver.close()
        deleteCompanions(directoryPath, fileName)
    }
}

/** Deletes the WAL companions of [directoryPath]/[fileName]. */
internal fun deleteCompanions(directoryPath: String, fileName: String) {
    for (suffix in listOf("-wal", "-shm", "-journal")) {
        val companion = Path(directoryPath, fileName + suffix)
        if (SystemFileSystem.exists(companion)) SystemFileSystem.delete(companion)
    }
}

internal fun copyFile(source: Path, target: Path) {
    SystemFileSystem.source(source).buffered().use { input -> SystemFileSystem.sink(target).buffered().use { output -> input.transferTo(output) } }
    restrictToOwner(target.toString(), isDirectory = false)
}

/** [path] (relative to [root]) as a manifest entry: its size and SHA-256. */
internal fun describe(root: Path, path: String, workspaceId: String?, workspaceName: String?, kind: String?): BackupFile {
    val hash = StreamingSha256()
    var total = 0L
    val chunk = ByteArray(64 * 1024)
    SystemFileSystem.source(Path(root, path)).buffered().use { input ->
        while (true) {
            val read = input.readAtMostTo(chunk)
            if (read <= 0) break
            hash.update(chunk, 0, read)
            total += read
        }
    }
    return BackupFile(path, total, hexOf(hash.digest()), workspaceId, workspaceName, kind)
}

internal fun writeManifest(root: Path, manifest: BackupManifest) {
    val path = Path(root, BackupNames.MANIFEST)
    SystemFileSystem.sink(path).buffered().use { it.writeString(backupManifestJson.encodeToString(BackupManifest.serializer(), manifest)) }
    restrictToOwner(path.toString(), isDirectory = false)
}

internal fun deleteRecursively(path: Path) {
    val metadata = SystemFileSystem.metadataOrNull(path) ?: return
    if (metadata.isDirectory) for (child in SystemFileSystem.list(path)) deleteRecursively(child)
    SystemFileSystem.delete(path)
}

/**
 * Maintenance mode (A33's whole-server restore): while [active], every request is answered 503 `maintenance` (the admin's
 * restore request itself is already past that point), and sockets are closed by the restore.
 */
@OptIn(ExperimentalAtomicApi::class)
class Maintenance {
    private val reason = AtomicReference<String?>(null)

    val active: Boolean get() = reason.load() != null

    fun begin(why: String) = reason.store(why)

    fun end() = reason.store(null)
}
