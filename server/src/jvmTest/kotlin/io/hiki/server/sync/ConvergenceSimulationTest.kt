package io.hiki.server.sync

import io.hiki.core.databases.AggregateKind
import io.hiki.core.sync.toFeedScope
import io.hiki.core.databases.BlockHeight
import io.hiki.core.databases.ColumnConfig
import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.DatabaseField
import io.hiki.core.databases.FooterCell
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewField
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.planCreateSavedView
import io.hiki.core.databases.planDeleteSavedView
import io.hiki.core.databases.planRestoreSavedView
import io.hiki.core.databases.fieldValue
import io.hiki.core.databases.isDatabaseBlockText
import io.hiki.core.databases.planMoveSlot
import io.hiki.core.databases.planRemoveSlot
import io.hiki.core.databases.planSetHeight
import io.hiki.core.databases.renderDatabaseBlock
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.ElementId
import io.hiki.core.model.EntityKind
import io.hiki.core.model.OperationId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.bulkMarkOf
import io.hiki.core.operations.valueSetTarget
import io.hiki.core.operations.isBulk
import io.hiki.core.operations.primaryEntity
import io.hiki.core.operations.ApplyContext
import io.hiki.core.operations.ApplyResult
import io.hiki.core.operations.BlockTexts
import io.hiki.core.text.BlockText
import io.hiki.core.text.CharId
import io.hiki.core.operations.withoutConflictCopyPrefix
import io.hiki.core.operations.Change
import io.hiki.core.operations.ConfirmedOperation
import io.hiki.core.operations.InMemoryStateView
import io.hiki.core.operations.applyOperation
import io.hiki.core.operations.unseenTextCopyOf
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.OrphanedValues
import io.hiki.core.properties.ToComputed
import io.hiki.core.properties.ToGroupValues
import io.hiki.core.properties.planRetype
import io.hiki.core.properties.dependentProperties
import io.hiki.core.properties.planAddType
import io.hiki.core.properties.planDeleteType
import io.hiki.core.properties.planSetTags
import io.hiki.core.properties.planDescriptionPage
import io.hiki.core.properties.planDuplicateType
import io.hiki.core.properties.duplicateTypeName
import io.hiki.core.model.descriptionPageIdOf
import io.hiki.core.operations.HikiJson
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.SubmitResult
import io.hiki.storage.SyncClient
import io.hiki.storage.SyncCycleOutcome
import io.hiki.storage.SyncTransportException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The convergence simulation of docs/operations.md §9: the real server (SyncService on SQLite) and 3–5 real clients
 * (SQLite stores, LocalOperationWriter, SyncClient) on a seeded random schedule: offline periods, colliding edits
 * (same block, cyclic moves, delete parent while editing a child, restore), lost and duplicated responses, lost feed
 * requests and responses, a crash after commit before push, client and server restarts, compaction, cut-off feeds,
 * and long offline phases (offline-first: a device edits for dozens of steps without a connection). Devices receive
 * the row feed (accounts.md A18), never operations.
 *
 * After a quiescent sync: every client equals the server, no committed local operation vanished (it is in the server's
 * log or in that client's `rejected_operations`), and every text overwritten by an edit made without seeing it is
 * kept in a conflict copy.
 *
 * Seeds: `-Phiki.simulation.seeds=N` (default 200) from `-Phiki.simulation.firstSeed=S` (default 1); the
 * `:server:convergenceSimulation` task runs 5,000. A failure names its seed.
 */
class ConvergenceSimulationTest {
    @Test
    fun clientsConvergeAndNoTextIsLost() {
        val seedCount = System.getProperty("hiki.simulation.seeds")?.toInt() ?: 200
        val firstSeed = System.getProperty("hiki.simulation.firstSeed")?.toInt() ?: 1
        val statistics = SimulationStatistics()
        for (seed in firstSeed until firstSeed + seedCount) {
            try {
                runBlocking { Simulation(seed, statistics).run() }
            } catch (failure: Throwable) {
                throw AssertionError("Convergence simulation failed for seed $seed (rerun with -Phiki.simulation.firstSeed=$seed " +
                    "-Phiki.simulation.seeds=1): ${failure.message}", failure)
            }
        }
        println("Convergence simulation: $seedCount seeds from $firstSeed; $statistics")
    }
}

class SimulationStatistics {
    var steps = 0L
    var committed = 0L
    var rejectedByServer = 0L
    var conflictCopies = 0L
    var fullFeeds = 0L
    var longOfflinePhases = 0L
    var faults = 0L
    var restarts = 0L
    var valueConflictCopies = 0L
    var propertyChanges = 0L
    var bulkChanges = 0L

    /** Changes of the kinds the page-properties UI needed (ui-properties.md B1, B2, B4, and the review's B.1–B.3). */
    var uiBackendChanges = 0L

    /** `type.createDescription` and `page.copyBlocks` (the type editor, ui-types.md T1, T5), committed locally. */
    var typeEditorChanges = 0L

    /** Block writes (created, edited, moved, deleted) committed on a type's description page. */
    var descriptionBlocks = 0L

    /** `property.createChild` and `property.setPreviewName` (subproperties, docs/properties.md §1.8), committed locally. */
    var subpropertyChanges = 0L

    /** Value rows committed at a subproperty's slot inside a group. */
    var subpropertyValues = 0L

    /** `property.adoptValues` and `type.releaseValues` that moved values when committed locally. */
    var effectiveAdoptions = 0L
    var effectiveReleases = 0L

    /** Conversions to Group (`property.nestValues`) committed, and those that moved or deleted values locally. */
    var groupConversions = 0L
    var effectiveNestings = 0L

    /** `value.set`s of a converted property's old kind that went into its subproperty locally (§1.9 late writes). */
    var lateWritesNested = 0L
    var plannedOperations = 0L
    var plannedRejected = 0L

    /** Database blocks created and `database.set`s committed locally (docs/databases.md D1). */
    var databaseBlocks = 0L
    var databaseSets = 0L

    /** `property.setFormula` / `property.releaseValues` committed locally (D5), and retypes to Computed. */
    var computedChanges = 0L
    var computedRetypes = 0L
    /** Saved-view changes committed locally (docs/databases.md D11). */
    var savedViewChanges = 0L

    /** M8.3: access commands applied, and replicas checked against their principal's projection after a sync. */
    var accessCommands = 0L
    var projectionChecks = 0L

    /** `block.textDelta`s committed locally (docs/rtc.md R2), and typed characters the lost-text check followed by id. */
    var textDeltas = 0L

    /** `page.titleDelta`s committed locally (docs/rtc-r5.md §6). */
    var titleDeltas = 0L
    var trackedCharacters = 0L

    /** `block.editText`s written as the page editor writes them that its writer turned into deltas (rtc.md §2.4). */
    var editorFullTextDeltas = 0L

    /**
     * docs/rtc.md §2.5, "Deleting text you haven't seen": deletes of a block holding typed text their device hadn't
     * pulled yet (each must be covered by the server's copy), and the copies the server made for deletes.
     */
    var deletesWithUnseenTyping = 0L
    var unseenDeleteCopies = 0L

    /** R5.1: runs of the text-log job with a zero retention (deleting), and the typing operations they deleted. */
    var textLogPrunes = 0L
    var prunedTyping = 0L

    /** R5.2: epoch resets (soft + hard), hard ones, translated stale operations, fallback copies (must stay 0). */
    var epochResets = 0L
    var hardResets = 0L
    var translatedOperations = 0L
    var fallbackCopies = 0L

    /** R5.4: moves the server applied (`block.split`, `block.merge`) and operations it routed to where characters went. */
    var textMoves = 0L
    var routedOperations = 0L
    override fun toString(): String = "steps=$steps committed=$committed rejectedByServer=$rejectedByServer " +
        "accessCommands=$accessCommands projectionChecks=$projectionChecks " +
        "conflictCopies=$conflictCopies fullFeeds=$fullFeeds longOfflinePhases=$longOfflinePhases faults=$faults restarts=$restarts " +
        "propertyChanges=$propertyChanges bulkChanges=$bulkChanges valueConflictCopies=$valueConflictCopies " +
        "uiBackendChanges=$uiBackendChanges effectiveAdoptions=$effectiveAdoptions effectiveReleases=$effectiveReleases " +
        "plannedOperations=$plannedOperations plannedRejected=$plannedRejected typeEditorChanges=$typeEditorChanges " +
        "descriptionBlocks=$descriptionBlocks subpropertyChanges=$subpropertyChanges subpropertyValues=$subpropertyValues " +
        "groupConversions=$groupConversions effectiveNestings=$effectiveNestings databaseBlocks=$databaseBlocks databaseSets=$databaseSets savedViewChanges=$savedViewChanges lateWritesNested=$lateWritesNested " +
        "computedChanges=$computedChanges computedRetypes=$computedRetypes textDeltas=$textDeltas titleDeltas=$titleDeltas trackedCharacters=$trackedCharacters editorFullTextDeltas=$editorFullTextDeltas " +
        "deletesWithUnseenTyping=$deletesWithUnseenTyping unseenDeleteCopies=$unseenDeleteCopies " +
        "textLogPrunes=$textLogPrunes prunedTyping=$prunedTyping " +
        "epochResets=$epochResets hardResets=$hardResets translatedOperations=$translatedOperations fallbackCopies=$fallbackCopies " +
        "textMoves=$textMoves routedOperations=$routedOperations"
}

/**
 * One seeded history. With [filtered] (M8.3, [FilteredSyncSimulationTest]) the clients are devices of several
 * principals (the owner, guests, a member, a link holder; sometimes two devices of one principal), the owner changes
 * access between steps, and each replica is checked against the projection of the server state its principal may see.
 */
internal class Simulation(private val seed: Int, private val statistics: SimulationStatistics, private val filtered: Boolean = false) {
    private val random = Random(seed)
    private val directory: File = Files.createTempDirectory("hiki-simulation-$seed").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * M8.6: odd filtered seeds run the workspace as an **organization workspace**: the clients' users get organization
     * roles that change between steps (Owners and Admins are implicit Admins, members hold `OrgMembers`, a member row
     * counts only for organization members), and the server re-evaluates principals after each change
     * (`SyncService.refreshPrincipals`, A11 `OrgRolesChanged`).
     */
    private val organizationMode = filtered && seed % 2 == 1
    private val organization = io.hiki.core.access.OrgId("org-simulation")

    /** The organization's roles, read by the server's principal directory on its threads. */
    private val orgRoster = java.util.concurrent.ConcurrentHashMap<io.hiki.core.access.UserId, io.hiki.core.access.OrgRole>()
    private val organizationPrincipals = io.hiki.server.AccountPrincipals(owner = null, organization = organization, orgRoles = { _, userId -> orgRoster[userId] })

    /**
     * M8.5: the share links' conditions, as hosted mode's in-memory `LinkRoster` holds them: `link1` (Anyone, the
     * anonymous holder `l:link1`) and `link2` (Signed-in users, kept by `guest2`). Between steps a link is revoked,
     * expired, switched off (public links off for the server) or restored, and `guest2` keeps or forgets `link2`; the
     * server then re-evaluates its principals. Each value is `active`, `revoked`, `expired` or `off`.
     */
    private val linkConditions = java.util.concurrent.ConcurrentHashMap(mapOf(LINK1 to "active", LINK2 to "active"))

    @Volatile
    private var link2Kept = true
    private val linkClock = kotlin.time.Instant.parse("2026-11-17T12:00:00Z")

    private fun linkRoster(): io.hiki.server.accounts.LinkRoster {
        fun link(id: String, audience: String): io.hiki.server.accounts.ShareLink {
            val condition = linkConditions.getValue(id)
            return io.hiki.server.accounts.ShareLink(
                id = io.hiki.core.access.LinkId(id), workspaceId = SIMULATED_WORKSPACE,
                target = io.hiki.core.accounts.LinkTargetRef("page", "p"), audience = audience, hasPassword = false,
                expiresAt = if (condition == "expired") linkClock - kotlin.time.Duration.parse("1h") else null,
                state = if (condition == "revoked") io.hiki.server.accounts.LinkState.Revoked else io.hiki.server.accounts.LinkState.Active,
                createdBy = io.hiki.core.access.UserId("local"), createdAt = linkClock, revokedAt = null, lastUsedAt = null,
                showPreview = false, templateOptions = null, hasAddress = true,
            )
        }
        val links = listOf(link(LINK1, "anyone"), link(LINK2, "signedIn")).associateBy { it.id }
        val publicLinksOn = linkConditions.getValue(LINK1) != "off"
        val kept = if (link2Kept) mapOf(io.hiki.core.access.UserId("guest2") to mapOf(io.hiki.core.access.LinkId(LINK2) to linkClock)) else emptyMap()
        return io.hiki.server.accounts.LinkRoster(
            links, kept, emptySet(), io.hiki.server.accounts.LinkServerRules(allowPublicLinks = publicLinksOn), emptyMap(),
            if (organizationMode) mapOf(SIMULATED_WORKSPACE to organization) else emptyMap(),
        )
    }

    /** Whether [linkId] contributes now, written from A24's rules (independent of `LinkRoster`). */
    private fun linkWorks(linkId: String): Boolean = when (linkConditions.getValue(linkId)) {
        "active" -> true
        "off" -> linkId != LINK1
        else -> false
    }

    private val linkClockSource = object : kotlin.time.Clock { override fun now() = linkClock }

    /**
     * M8.7 (accounts.md §7a GR3): every third filtered seed runs **groups and blocks**: two organization groups (usable
     * only on organization seeds, GR-4) and one workspace group, random members among the clients' users, random
     * workspace roles for groups, page entries and type grants to groups, and the operations `addMember`,
     * `removeMember`, `deleteGroup`, `promote`, `setGroupRole`, `leaveOrganization`, `blockWorkspace`,
     * `unblockWorkspace`, `blockOrg`, `unblockOrg`, and (GR-M6) `hide`, `unhide` of pages, interleaved with pushes. The server reads the simulation's roster
     * through `GroupRoster` and re-evaluates principals after each change (`GroupsChanged`); the projection is decided by
     * the oracle below, written from GR2 and GR13.
     */
    private val groupMode = filtered && seed % 3 == 0
    private val groupScopes = java.util.concurrent.ConcurrentHashMap<io.hiki.core.access.GroupId, io.hiki.core.access.GroupScope>(
        mapOf(
            io.hiki.core.access.GroupId("grp-org-a") to io.hiki.core.access.GroupScope.Org(organization),
            io.hiki.core.access.GroupId("grp-org-b") to io.hiki.core.access.GroupScope.Org(organization),
            io.hiki.core.access.GroupId("grp-ws") to io.hiki.core.access.GroupScope.Workspace(SIMULATED_WORKSPACE),
        ),
    )
    private val allGroupIds = groupScopes.keys.sortedBy { it.value }
    private val groupMembers = java.util.concurrent.ConcurrentHashMap<io.hiki.core.access.GroupId, Set<io.hiki.core.access.UserId>>()
    private val orgBlocks: MutableSet<io.hiki.core.access.UserId> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** M8.7 GR-M6 (§7a GR5): each user's hidden pages, subtracted from their feed (`hide`, `unhide`). */
    private val hiddenPages = java.util.concurrent.ConcurrentHashMap<io.hiki.core.access.UserId, Set<String>>()

    private fun groupRoster(): io.hiki.server.accounts.GroupRoster = io.hiki.server.accounts.GroupRoster(
        groupScopes.entries.associate { (groupId, scope) ->
            groupId to io.hiki.server.accounts.StoredGroup(io.hiki.core.access.GroupRecord(groupId, scope, groupId.value), null, linkClock)
        },
        groupMembers.filterKeys { groupScopes.containsKey(it) }.toMap(),
        emptyMap(),
        if (orgBlocks.isEmpty()) emptyMap() else mapOf(organization to orgBlocks.toSet()),
    )

    /** Hosted mode's directory (M8.5 link conditions and kept links; M8.6 organization roles on odd seeds). */
    private val hostedPrincipals = io.hiki.server.AccountPrincipals(
        owner = null, organization = if (organizationMode) organization else null, orgRoles = { _, userId -> orgRoster[userId] },
        workspaceId = SIMULATED_WORKSPACE, links = ::linkRoster, clock = linkClockSource,
        groups = ::groupRoster, hiddenPages = { userId, _ -> hiddenPages[userId].orEmpty() },
    )

    /** The owner client (`u:local`) stays the workspace's Admin; everyone else is resolved as in hosted mode. */
    private val simulationPrincipals = object : io.hiki.server.PrincipalDirectory {
        override fun factsOf(principalKey: String, access: io.hiki.core.access.AccessState, settings: io.hiki.core.access.WorkspaceSettings) =
            if (principalKey == io.hiki.server.LOCAL_OWNER_PRINCIPAL) io.hiki.server.PrincipalDirectory.LOCAL.factsOf(principalKey, access, settings)
            else hostedPrincipals.factsOf(principalKey, access, settings)

        override fun hiddenPagesOf(principalKey: String): Set<PageId> = hostedPrincipals.hiddenPagesOf(principalKey)
    }
    // Conflict copies are labelled with a name (docs/rtc.md §2.5); the lost-text check below reads both label forms.
    private val server = RestartableServer(
        File(directory, "server").apply { mkdirs() },
        if (filtered) simulationPrincipals else io.hiki.server.PrincipalDirectory.LOCAL,
        io.hiki.server.ConflictAuthorNames { principalKey, _ -> "Person " + principalKey.substringAfterLast(':') },
        SIMULATION_RESEED,
    )

    /** R5.2: the reset counters of server instances before their restart (the counters start over). */
    private var epochsBeforeRestarts = io.hiki.server.EpochResetMetrics(true, 0, 0, 0, 0, 0, 0)

    private suspend fun recordEpochCounters() {
        val now = server.service.health().epochs ?: return
        epochsBeforeRestarts = epochsBeforeRestarts.copy(
            softResets = epochsBeforeRestarts.softResets + now.softResets,
            hardResets = epochsBeforeRestarts.hardResets + now.hardResets,
            translatedOperations = epochsBeforeRestarts.translatedOperations + now.translatedOperations,
            fallbackCopies = epochsBeforeRestarts.fallbackCopies + now.fallbackCopies,
            textMoves = epochsBeforeRestarts.textMoves + now.textMoves,
            routedOperations = epochsBeforeRestarts.routedOperations + now.routedOperations,
        )
    }
    private val positions = FractionalIndex.nBetween(null, null, 12)

    /** Out-of-order pushes counted by server instances before their restart (the counters start over). */
    private var outOfOrderBeforeRestarts = 0L

    /** The whole log, recorded before compactions remove parts of it. */
    private val serverHistory = ArrayList<ConfirmedOperation>()

    /** Per committed client operation, the server sequence its device had pulled through when it wrote it (§2.5 check). */
    private val seenWhenWritten = HashMap<OperationId, Long>()

    private inner class SimulatedClient(val index: Int, val principalKey: String = io.hiki.server.LOCAL_OWNER_PRINCIPAL) {
        val file = File(directory, "client-$index.db")
        val transport = InProcessTransport({ server.service }, principalKey = principalKey)
        var store: SqliteHikiStore = runBlocking { openClientStore(file) }
        var sync = newSyncClient()
        var online = true

        /** A long offline phase lasts until this step (the device can't reach the server however often it tries). */
        var offlineUntilStep = 0
        val committed = LinkedHashSet<OperationId>()

        /** The server sequence of this device's last complete feed (a lower bound of every row it holds). */
        var seenSequence = 0L

        /**
         * Blocks this device wrote as a full text (a diff of its `~diff` replica) in an operation the server has not
         * confirmed yet: their local `~diff` ids may mean other characters on the server, so the device doesn't type
         * on them (the app's typing, the editor, never anchors on such ids: it writes no `~diff` text itself, rtc.md
         * §2.4; full-text writers outside the editor don't write typed blocks).
         */
        val pendingDiffBlocks = HashSet<BlockId>()

        /** As [pendingDiffBlocks], for titles: pages this device renamed (a `~diff` write) and the server hasn't confirmed. */
        val pendingDiffTitles = HashSet<PageId>()
        private var nextId = 1L
        private var nextText = 1L

        fun newSyncClient() = SyncClient(store, transport, scope)

        suspend fun restart() {
            store.close()
            store = openClientStore(file)
            sync = newSyncClient()
        }

        fun newPageId() = PageId(idText(1))
        fun newBlockId() = BlockId(idText(2))
        fun newTypeId() = TypeId(idText(3))
        fun newPropertyId() = PropertyId(idText(4))
        fun newElementId() = ElementId(idText(5))
        private fun idText(kind: Int) = "%08x-%04x-7000-8000-%012x".format(seed, index * 16 + kind, nextId++)

        /** Texts are unique, so a lost one is noticed. */
        fun text(): String = "c$index-${nextText++}" + if (random.nextInt(4) == 0) " ä\n\t😀" else ""
    }

    private val clients = List(random.nextInt(3, 6)) { index ->
        if (!filtered || index == 0) SimulatedClient(index) else SimulatedClient(index, FILTERED_PRINCIPALS[random.nextInt(FILTERED_PRINCIPALS.size)])
    }

    private var currentStep = 0

    suspend fun run() {
        try {
            val stepCount = random.nextInt(60, 140)
            repeat(stepCount) { index ->
                currentStep = index
                step()
            }
            quiesce()
            check()
        } finally {
            clients.forEach { runCatching { it.store.close() } }
            server.close()
            scope.cancel()
            directory.deleteRecursively()
        }
    }

    private suspend fun step() {
        statistics.steps++
        val client = clients[random.nextInt(clients.size)]
        when (random.nextInt(100)) {
            in 0 until 45 -> edit(client)
            in 45 until 72 -> if (client.online && currentStep >= client.offlineUntilStep) syncWithFaults(client)
            in 72 until 80 -> client.online = !client.online
            in 80 until 82 -> {
                // A long offline phase: dozens of steps of local editing (offline-first), then everything at once.
                client.offlineUntilStep = currentStep + random.nextInt(20, 60)
                statistics.longOfflinePhases++
            }
            in 82 until 86 -> {
                // A crash right after a commit, before anything was pushed.
                edit(client)
                client.restart()
                statistics.restarts++
            }
            in 86 until 89 -> {
                recordServerHistory()
                outOfOrderBeforeRestarts += server.service.health().counters.pushesOutOfOrder
                recordEpochCounters()
                server.restart()
                statistics.restarts++
            }
            in 89 until 94 -> {
                recordServerHistory()
                if (random.nextInt(4) == 0) {
                    server.service.compact(maxOperations = random.nextLong(1, 15))
                } else {
                    // R5.1 (docs/rtc-r5.md §4), aggressively: every typing operation but the latest leaves the log at
                    // once, structure stays; resends must stay duplicates (never out of order), no text may be lost.
                    server.service.compact(maxOperations = io.hiki.server.DEFAULT_MAX_LOG_OPERATIONS, textRetention = AGGRESSIVE_TEXT_RETENTION)
                    statistics.textLogPrunes++
                    statistics.prunedTyping += server.service.health().textLog?.operations ?: 0
                }
            }
            else -> if (filtered && random.nextBoolean()) changeAccess() else edit(client)
        }
        // M8.3: access changes often, so grants, revokes and moves across boundaries meet every other kind of step.
        if (filtered && random.nextInt(100) < 8) changeAccess()
    }

    /**
     * M8.3: the owner changes access between steps (A13): page entries for the clients' principals and the members' cap
     * (grants, restrictions, revokes), type grants, the member's role. Moves across permission boundaries come from
     * the random page moves.
     */
    private suspend fun changeAccess() {
        val state = server.service.replicaState()
        val pages = state.pages.filter { it.descriptionOf == null }.map { it.id }.sortedBy { it.value }
        val types = state.types.map { it.id }.sortedBy { it.value }
        val subjects = FILTERED_PRINCIPALS.map(::subjectOf) + io.hiki.core.access.Subject.WorkspaceMembers +
            io.hiki.core.access.Subject.Link(io.hiki.core.access.LinkId(LINK2)) +
            if (organizationMode) listOf(io.hiki.core.access.Subject.OrgMembers(organization)) else emptyList()
        val subject = subjects[random.nextInt(subjects.size)]
        if (groupMode && random.nextInt(100) < 45) {
            changeGroups(pages, types)
            return
        }
        if (random.nextInt(100) < 25) {
            // M8.5: a link's conditions change (revoke, expiry, public links off, restore) or guest2 keeps or forgets link2.
            if (random.nextInt(4) == 0) {
                link2Kept = !link2Kept
            } else {
                val linkId = if (random.nextBoolean()) LINK1 else LINK2
                linkConditions[linkId] = listOf("active", "revoked", "expired", "off")[random.nextInt(4)]
            }
            server.service.refreshPrincipals()
            statistics.accessCommands++
            return
        }
        val choice = random.nextInt(if (organizationMode) 11 else 8)
        if (choice >= 8 && choice != 10) {
            // M8.6: an organization role changes (a user joins, leaves, is promoted or demoted), then the server re-evaluates.
            val user = io.hiki.core.access.UserId(listOf("guest1", "guest2", "member")[random.nextInt(3)])
            val role = (io.hiki.core.access.OrgRole.entries + listOf(null))[random.nextInt(io.hiki.core.access.OrgRole.entries.size + 1)]
            if (role == null) orgRoster.remove(user) else orgRoster[user] = role
            server.service.refreshPrincipals()
            statistics.accessCommands++
            return
        }
        val command = when (choice) {
            10 -> io.hiki.core.access.AccessCommand.RemoveUserAccess(io.hiki.core.access.UserId(listOf("guest1", "guest2", "member")[random.nextInt(3)]))
            in 0..4 -> if (pages.isEmpty()) return else io.hiki.core.access.AccessCommand.SetEntry(
                pages[random.nextInt(pages.size)], subject,
                listOf(null, io.hiki.core.access.AccessLevel.None, io.hiki.core.access.AccessLevel.View, io.hiki.core.access.AccessLevel.Edit, io.hiki.core.access.AccessLevel.Full)[random.nextInt(5)],
            )
            5 -> if (types.isEmpty()) return else io.hiki.core.access.AccessCommand.SetTypeGrant(
                types[random.nextInt(types.size)], subject,
                io.hiki.core.access.SchemaLevel.entries[random.nextInt(3)],
                listOf(io.hiki.core.access.AccessLevel.None, io.hiki.core.access.AccessLevel.View, io.hiki.core.access.AccessLevel.Edit)[random.nextInt(3)],
            )
            6 -> io.hiki.core.access.AccessCommand.SetMember(io.hiki.core.access.UserId("member"), io.hiki.core.access.WorkspaceRole.entries[random.nextInt(4)])
            else -> io.hiki.core.access.AccessCommand.RemoveMember(io.hiki.core.access.UserId("member"))
        }
        if (server.service.applyAccessCommand(io.hiki.server.LOCAL_OWNER_PRINCIPAL, command) == io.hiki.server.AccessCommandResult.Applied) {
            statistics.accessCommands++
        }
    }

    /** One group or block operation of [groupMode] (GR3's list), then the server re-evaluates or the writer applies it. */
    private suspend fun changeGroups(pages: List<PageId>, types: List<TypeId>) {
        val users = listOf("guest1", "guest2", "member").map { io.hiki.core.access.UserId(it) }
        val user = users[random.nextInt(users.size)]
        val groupId = allGroupIds[random.nextInt(allGroupIds.size)]
        val scope = groupScopes[groupId]
        var command: io.hiki.core.access.AccessCommand? = null
        when (random.nextInt(13)) {
            0, 1 -> {
                // addMember (a deleted group is created again first); organization groups hold organization members only (GR-3).
                val effectiveScope = scope ?: (if (groupId.value == "grp-ws") io.hiki.core.access.GroupScope.Workspace(SIMULATED_WORKSPACE) else io.hiki.core.access.GroupScope.Org(organization)).also { groupScopes[groupId] = it }
                if (effectiveScope is io.hiki.core.access.GroupScope.Org && organizationMode && orgRoster[user]?.isMember != true) return
                groupMembers[groupId] = groupMembers[groupId].orEmpty() + user
            }
            2 -> groupMembers[groupId] = groupMembers[groupId].orEmpty() - user
            3 -> command = io.hiki.core.access.AccessCommand.SetGroupRole(groupId, (listOf(null) + io.hiki.core.access.WorkspaceRole.entries)[random.nextInt(5)])
            4 -> {
                // deleteGroup: its access goes from the workspace first (one command), then the group and its members.
                server.service.applyAccessCommand(io.hiki.server.LOCAL_OWNER_PRINCIPAL, io.hiki.core.access.AccessCommand.RemoveGroupAccess(groupId))
                groupScopes.remove(groupId)
                groupMembers.remove(groupId)
            }
            5 -> {
                // promote: the workspace group becomes an organization group (same id); non-members of the organization leave it.
                if (!organizationMode || scope !is io.hiki.core.access.GroupScope.Workspace) return
                groupScopes[groupId] = io.hiki.core.access.GroupScope.Org(organization)
                groupMembers[groupId] = groupMembers[groupId].orEmpty().filterTo(LinkedHashSet()) { orgRoster[it]?.isMember == true }
            }
            6 -> {
                // leaveOrganization: the role goes and, in the same step, the organization's groups (GR-3).
                if (!organizationMode) return
                orgRoster.remove(user)
                for ((id, groupScope) in groupScopes) if (groupScope is io.hiki.core.access.GroupScope.Org) groupMembers[id] = groupMembers[id].orEmpty() - user
            }
            7 -> command = if (random.nextBoolean()) io.hiki.core.access.AccessCommand.Block(user) else io.hiki.core.access.AccessCommand.Unblock(user)
            8 -> {
                // blockOrg / unblockOrg (never an Owner or Admin: exempt users are never blocked).
                if (!organizationMode) return
                if (user in orgBlocks) orgBlocks.remove(user) else if (orgRoster[user]?.administers != true) orgBlocks.add(user)
            }
            11 -> {
                // hide: a page leaves this user's feed (any page: visible or not, theirs or not; the set only subtracts, and
                // only while the user is a guest: a member's hidden set is ignored, GR5; seed 693 hid an Admin's own page).
                if (pages.isEmpty()) return
                hiddenPages[user] = hiddenPages[user].orEmpty() + pages[random.nextInt(pages.size)].value
            }
            12 -> {
                // unhide: one of the user's hidden pages comes back.
                val hidden = hiddenPages[user].orEmpty()
                if (hidden.isEmpty()) return
                hiddenPages[user] = hidden - hidden.elementAt(random.nextInt(hidden.size))
            }
            9 -> command = if (pages.isEmpty()) return else io.hiki.core.access.AccessCommand.SetEntry(
                pages[random.nextInt(pages.size)], io.hiki.core.access.Subject.Group(groupId),
                listOf(null, io.hiki.core.access.AccessLevel.None, io.hiki.core.access.AccessLevel.View, io.hiki.core.access.AccessLevel.Edit, io.hiki.core.access.AccessLevel.Full)[random.nextInt(5)],
            )
            else -> command = if (types.isEmpty()) return else io.hiki.core.access.AccessCommand.SetTypeGrant(
                types[random.nextInt(types.size)], io.hiki.core.access.Subject.Group(groupId),
                io.hiki.core.access.SchemaLevel.entries[random.nextInt(3)],
                listOf(io.hiki.core.access.AccessLevel.None, io.hiki.core.access.AccessLevel.View, io.hiki.core.access.AccessLevel.Edit)[random.nextInt(3)],
            )
        }
        if (command != null) {
            if (server.service.applyAccessCommand(io.hiki.server.LOCAL_OWNER_PRINCIPAL, command) == io.hiki.server.AccessCommandResult.Applied) statistics.accessCommands++
        } else {
            server.service.refreshPrincipals()
            statistics.accessCommands++
        }
    }

    /**
     * The facts the projection uses, written from the rules (A9, A13, A30) rather than taken from the server's
     * directory: a link holder holds its link; in a personal workspace a user holds `User` plus their stored role; in an
     * organization workspace core `resolveMembership` decides with the organization role of the simulation's roster.
     */
    private fun oracleFacts(principalKey: String, access: io.hiki.core.access.AccessState): io.hiki.core.access.PrincipalFacts {
        val settings = io.hiki.core.access.WorkspaceSettings()
        if (principalKey.startsWith("l:")) {
            // M8.5: an anonymous holder holds its (Anyone) link only while the link works.
            val linkId = principalKey.removePrefix("l:")
            if (linkId != LINK1 || !linkWorks(linkId)) return io.hiki.core.access.PrincipalFacts(emptySet(), null, settings, active = false)
            return io.hiki.core.access.PrincipalFacts(setOf(io.hiki.core.access.Subject.Link(io.hiki.core.access.LinkId(linkId))), null, settings)
        }
        val userId = io.hiki.core.access.UserId(principalKey.removePrefix("u:"))
        // M8.5: guest2's kept link2 (Signed-in users) is one of their subjects while it works and is kept.
        val keptLinks: Set<io.hiki.core.access.Subject> =
            if (userId.value == "guest2" && link2Kept && linkWorks(LINK2)) setOf(io.hiki.core.access.Subject.Link(io.hiki.core.access.LinkId(LINK2))) else emptySet()
        if (groupMode) {
            // M8.7, from GR2 and GR13: the user's groups usable here (the workspace group always; the organization's
            // groups only in an organization workspace), each with its role here; a block from the organization or here.
            val usable = groupScopes.filter { (groupId, scope) ->
                userId in groupMembers[groupId].orEmpty() && (scope is io.hiki.core.access.GroupScope.Workspace || organizationMode)
            }.keys
            val blocked = when {
                organizationMode && userId in orgBlocks -> io.hiki.core.access.BlockedBy.Org(organization)
                userId in access.blocked -> io.hiki.core.access.BlockedBy.Workspace
                else -> null
            }
            // The directory has no registry owner (M9.2: `Unregistered` keeps stored and group roles; a registered
            // personal workspace would give them to nobody but its owner).
            val owner = if (organizationMode) io.hiki.core.access.WorkspaceOwner.Organization(organization) else io.hiki.core.access.WorkspaceOwner.Unregistered
            val membership = io.hiki.core.access.resolveMembership(
                userId, owner, access.members[userId], if (organizationMode) orgRoster[userId] else null, usable.associateWith { access.groupRoles[it] }, blocked,
            )
            val facts = io.hiki.core.access.membershipFacts(membership, settings)
            return if (facts.blocked != null) facts else facts.copy(subjects = facts.subjects + keptLinks)
        }
        if (!organizationMode) {
            val role = access.members[userId]
            val subjects = setOf(io.hiki.core.access.Subject.User(userId)) + keptLinks + if (role != null) setOf(io.hiki.core.access.Subject.WorkspaceMembers) else emptySet()
            return io.hiki.core.access.PrincipalFacts(subjects, role, settings)
        }
        val membership = io.hiki.core.access.resolveMembership(userId, io.hiki.core.access.WorkspaceOwner.Organization(organization), access.members[userId], orgRoster[userId])
        val facts = io.hiki.core.access.membershipFacts(membership, settings)
        return facts.copy(subjects = facts.subjects + keptLinks)
    }

    private fun subjectOf(principalKey: String): io.hiki.core.access.Subject =
        if (principalKey.startsWith("l:")) io.hiki.core.access.Subject.Link(io.hiki.core.access.LinkId(principalKey.removePrefix("l:")))
        else io.hiki.core.access.Subject.User(io.hiki.core.access.UserId(principalKey.removePrefix("u:")))

    /**
     * What [principalKey]'s replica must hold (A15, A17): every row of the server state whose scope the principal may
     * see, pages projected under hidden parents, decided by core's resolution over the whole state (the M8.1 oracle's
     * `StateAccessTree`), not by the server's feed code.
     */
    private suspend fun projection(principalKey: String): ReplicaState {
        val full = server.service.replicaState()
        if (principalKey == io.hiki.server.LOCAL_OWNER_PRINCIPAL) return full
        val view = InMemoryStateView(full.pages, full.blocks, full.types + full.properties + full.memberships + full.values + full.previews + full.savedViews + full.commentThreads + full.comments)
        val access = server.service.accessSnapshot.tree.access
        val tree = io.hiki.core.access.StateAccessTree(view.snapshot(), access)
        val facts = oracleFacts(principalKey, access)
        // GR5: the user's hidden pages are subtracted (only ever: the property is core's HiddenFeedTest).
        val visibility = io.hiki.core.sync.feedVisibility(facts, tree, simulationPrincipals.hiddenPagesOf(principalKey))
        val descriptions = full.pages.associate { it.id to it.descriptionOf }
        fun <Kind : io.hiki.core.model.Row> Set<Kind>.visible(): Set<Kind> =
            filterTo(LinkedHashSet()) { visibility.admits(io.hiki.core.access.scopeOf(it) { pageId -> descriptions[pageId] }.toFeedScope()) }
        return ReplicaState(
            full.pages.visible().mapTo(LinkedHashSet(), visibility::project),
            full.blocks.visible(), full.types.visible(), full.properties.visible(), full.memberships.visible(),
            full.values.visible(), full.previews.visible(), full.savedViews.visible(),
            full.commentThreads.visible(), full.comments.visible(),
        )
    }

    /** 1–3 changes from the client's current state; often on the same few blocks and pages as everyone else. */
    /**
     * Text states advanced by the deltas of the operation being made (its changes are made before any applies): a second
     * delta to the same block must not reuse the first one's clocks.
     */
    private val operationTextStates = HashMap<BlockId, BlockText>()

    /**
     * docs/rtc.md §2.4, the client rule: the operation is written as the page editor writes it (its full-text writes
     * with a current base become deltas of the device's own ids, on blocks that also get typed deltas). Like the editor,
     * such an operation never types into a block after a full-text write to it ([operationFullTextBlocks]).
     */
    private var operationAsEditor = false
    private val operationFullTextBlocks = HashSet<BlockId>()

    private suspend fun edit(client: SimulatedClient) {
        operationTextStates.clear()
        operationFullTextBlocks.clear()
        operationAsEditor = random.nextBoolean()
        operationTitleStates.clear()
        if (client.store.pendingOperationCount() == 0) {
            client.pendingDiffBlocks.clear()
            client.pendingDiffTitles.clear()
        }
        val pages = client.store.loadEveryPage().sortedBy { it.id.value }
        val blocks = client.store.loadAllBlocks().sortedBy { it.id.value }
        val planned = if (random.nextInt(100) < PLANNER_SHARE) plannedChanges(client, pages) else null
        if (planned != null) statistics.plannedOperations++
        val changes = planned ?: List(random.nextInt(1, 4)) { randomChange(client, pages, blocks) }
        val view = client.store.stateView
        val nested = changes.count { it is Change.ValueSet && valueSetTarget(view, it) != it.path }
        when (val result = client.store.writer.submit(changes, fullTextAsDeltas = operationAsEditor)) {
            is SubmitResult.Committed -> {
                client.committed += result.operation.operationId
                seenWhenWritten[result.operation.operationId] = client.seenSequence
                if (operationAsEditor) {
                    statistics.editorFullTextDeltas += changes.count { it is Change.BlockEditText } -
                        result.operation.changes.count { it is Change.BlockEditText }
                }
                result.operation.changes.filter { it !is Change.BlockTextDelta }.mapNotNullTo(client.pendingDiffBlocks, ::textWriteTarget)
                result.operation.changes.filterIsInstance<Change.PageRename>().mapTo(client.pendingDiffTitles) { it.pageId }
                statistics.committed++
                statistics.propertyChanges += result.operation.changes.count { it.primaryEntity().first !in pageAndBlockKinds }
                statistics.bulkChanges += result.operation.changes.count { it.isBulk }
                statistics.uiBackendChanges += result.operation.changes.count { it.kind in uiBackendKinds }
                statistics.typeEditorChanges += result.operation.changes.count { it is Change.TypeCreateDescription || it is Change.PageCopyBlocks }
                statistics.subpropertyChanges += result.operation.changes.count { it is Change.PropertyCreateChild || it is Change.PropertySetPreviewName }
                statistics.subpropertyValues += result.operation.changes.count { change ->
                    change is Change.ValueSet && change.path.depth >= 2 && change.path.last is PathSegment.Property
                }
                val descriptionPageIds = pages.filter { it.isTypeDescription }.mapTo(HashSet()) { it.id } +
                    result.rowWrites.mapNotNull { (it.after as? Page)?.takeIf(Page::isTypeDescription)?.id }
                statistics.descriptionBlocks += result.rowWrites.count { (it.after as? Block)?.pageId?.let(descriptionPageIds::contains) == true }
                val effectiveMarks = result.inverse.mapNotNull { (it.change as? Change.ValueRevertBulk)?.mark }.toSet()
                for ((index, change) in result.operation.changes.withIndex()) {
                    if (bulkMarkOf(result.operation.operationId, index) !in effectiveMarks) continue
                    if (change is Change.PropertyAdoptValues) statistics.effectiveAdoptions++
                    if (change is Change.TypeReleaseValues) statistics.effectiveReleases++
                    if (change is Change.PropertyNestValues) statistics.effectiveNestings++
                }
                statistics.groupConversions += result.operation.changes.count { it is Change.PropertyNestValues }
                statistics.databaseSets += result.operation.changes.count { it is Change.DatabaseSet }
                statistics.computedChanges += result.operation.changes.count { it is Change.PropertySetFormula || it is Change.PropertyReleaseValues }
                statistics.computedRetypes += result.operation.changes.count { it is Change.PropertySetValueType && it.valueType == ValueType.Computed }
                statistics.savedViewChanges += result.operation.changes.count { it.primaryEntity().first == EntityKind.SavedView }
                statistics.databaseBlocks += result.operation.changes.count { it is Change.BlockCreate && isDatabaseBlockText(it.text) }
                statistics.lateWritesNested += nested
                statistics.textDeltas += result.operation.changes.count { it is Change.BlockTextDelta }
                statistics.titleDeltas += result.operation.changes.count { it is Change.PageTitleDelta }
            }
            // Local validation (e.g. a cycle visible locally): nothing was written, nothing to track.
            is SubmitResult.Rejected -> if (planned != null) {
                statistics.plannedRejected++
                if (statistics.plannedRejected <= 3) println("planned operation rejected locally: ${result.rejection} ${result.changes.map { it.kind }}")
            }
        }
    }

    private fun <Item> hot(items: List<Item>): Item =
        if (random.nextBoolean()) items[random.nextInt(minOf(3, items.size))] else items[random.nextInt(items.size)]

    /**
     * A comment change (docs/comments.md §8) by the client's person: threads on pages, blocks and text, replies, edits,
     * deletes, restores, resolves, reactions, and re-anchorings by range (an editor's split or merge). Null for a link
     * holder (no identity to comment as).
     */
    private suspend fun randomCommentChange(client: SimulatedClient, pages: List<Page>, blocks: List<Block>): Change? {
        if (client.principalKey.startsWith("l:")) return null
        val userId = if (client.principalKey == io.hiki.server.LOCAL_OWNER_PRINCIPAL) "local" else client.principalKey.removePrefix("u:")
        val author = io.hiki.core.comments.CommentAuthorRef.Person(userId)
        val view = client.store.stateView
        val threads = pages.flatMap { view.commentThreadsOfPage(it.id) }
        val comments = threads.flatMap { view.commentsOfThread(it.id) }
        fun range(text: String): io.hiki.core.comments.TextRange {
            val start = random.nextInt(text.length)
            return io.hiki.core.comments.TextRange(start, random.nextInt(start + 1, text.length + 1))
        }
        val roll = random.nextInt(100)
        return when {
            threads.isEmpty() || roll < 30 -> {
                val page = hot(pages)
                val block = blocks.filter { it.pageId == page.id && it.text.isNotEmpty() }.randomOrNullWith()
                val threadId = io.hiki.core.comments.ThreadId.generate()
                val commentId = io.hiki.core.comments.CommentId.generate()
                when {
                    block == null -> Change.CommentCreate(threadId, page.id, io.hiki.core.notifications.CommentLevel.Page, commentId, author, client.text().ifBlank { "ok" })
                    random.nextBoolean() -> Change.CommentCreate(
                        threadId, page.id, io.hiki.core.notifications.CommentLevel.Text, commentId, author, client.text().ifBlank { "ok" },
                        blockId = block.id, anchor = io.hiki.core.comments.CommentAnchors.anchorOf(block, range(block.text)),
                    )
                    else -> Change.CommentCreate(threadId, page.id, io.hiki.core.notifications.CommentLevel.Block, commentId, author, client.text().ifBlank { "ok" }, blockId = block.id)
                }
            }
            roll < 50 -> Change.CommentReply(threads[random.nextInt(threads.size)].id, io.hiki.core.comments.CommentId.generate(), author, client.text().ifBlank { "ok" })
            roll < 58 && comments.isNotEmpty() -> Change.CommentEdit(comments[random.nextInt(comments.size)].id, client.text().ifBlank { "ok" })
            roll < 66 && comments.isNotEmpty() -> Change.CommentDelete(comments[random.nextInt(comments.size)].id, author)
            roll < 70 && comments.isNotEmpty() -> Change.CommentRestore(comments[random.nextInt(comments.size)].id, client.text().ifBlank { "ok" }, author)
            roll < 80 -> Change.CommentResolve(threads[random.nextInt(threads.size)].id, random.nextBoolean(), author)
            roll < 86 && comments.isNotEmpty() -> Change.CommentReact(comments[random.nextInt(comments.size)].id, listOf("+1", "tada")[random.nextInt(2)], userId, random.nextBoolean())
            roll < 90 -> Change.CommentDeleteThread(threads[random.nextInt(threads.size)].id, author)
            else -> {
                val block = blocks.filter { it.text.isNotEmpty() }.randomOrNullWith() ?: return null
                Change.CommentReanchor(threads[random.nextInt(threads.size)].id, io.hiki.core.notifications.CommentLevel.Text, blockId = block.id, range = range(block.text))
            }
        }
    }

    private fun <Item> List<Item>.randomOrNullWith(): Item? = if (isEmpty()) null else this[random.nextInt(size)]

    private suspend fun randomChange(client: SimulatedClient, pages: List<Page>, blocks: List<Block>): Change {
        val position = positions[random.nextInt(positions.size)]
        if (pages.isEmpty() || (pages.size < 3 && random.nextInt(3) == 0)) {
            return Change.PageCreate(client.newPageId(), null, position, client.text())
        }
        if (random.nextInt(100) < PROPERTY_SHARE) return randomPropertyChange(client, pages)
        if (random.nextInt(100) < DATABASE_SHARE) return randomDatabaseChange(client, pages, blocks)
        if (random.nextInt(100) < COMMENT_SHARE) randomCommentChange(client, pages, blocks)?.let { return it }
        if (random.nextInt(100) < CANVAS_SHARE) return randomCanvasChange(client, pages, blocks, position)
        fun parentOrNull(): PageId? = if (random.nextInt(4) == 0) null else hot(pages).id
        return when (random.nextInt(100)) {
            in 0 until 8 -> if (pages.size < 12) Change.PageCreate(client.newPageId(), parentOrNull(), position, client.text())
            else Change.PageRename(hot(pages).id, client.text())
            // Titles (docs/rtc-r5.md §6): half of the title edits are typing (title deltas), half renames.
            in 8 until 14 -> if (random.nextBoolean()) titleDelta(client, hot(pages)) else Change.PageRename(hot(pages).id, client.text())
            // Moves between the same few pages make cycles across devices likely.
            in 14 until 24 -> Change.PageMove(hot(pages).id, parentOrNull(), position)
            in 24 until 29 -> Change.PageDelete(hot(pages).id)
            in 29 until 34 -> if (random.nextBoolean()) Change.PageRestore(hot(pages).id)
            else Change.PageRestore(hot(pages).id, parentOrNull(), position)
            in 34 until 48 -> if (blocks.size < 30) Change.BlockCreate(client.newBlockId(), hot(pages).id, position, client.text())
            else editText(client, blocks)
            in 48 until 80 -> if (blocks.isEmpty()) Change.BlockCreate(client.newBlockId(), hot(pages).id, position, client.text())
            // R5.4 (docs/rtc-r5.md §9): even clients are OPS-25 apps whose Enter and Backspace move characters
            // (split, merge); odd ones split by delete + create as before (editText of the head, a created tail).
            else if (random.nextInt(8) == 0) moveChange(client, blocks)
            else if (random.nextBoolean()) textDelta(client, blocks)
            else editText(client, blocks)
            in 80 until 88 -> if (blocks.isEmpty()) Change.PageRename(hot(pages).id, client.text())
            else Change.BlockMove(hot(blocks).id, hot(pages).id, position)
            in 88 until 94 -> if (blocks.isEmpty()) Change.PageDelete(hot(pages).id) else Change.BlockDelete(hot(blocks).id)
            else -> if (blocks.isEmpty()) Change.PageRestore(hot(pages).id) else Change.BlockRestore(hot(blocks).id)
        }
    }

    /**
     * A canvas change (docs/canvas.md §2.4, OPS 26) on the same few blocks as everyone else: canvas pages, items and
     * members, concurrent moves into and out of frames, resizes, re-stacking and colours, so per-field last writer wins
     * and references to frames deleted or moved elsewhere race.
     */
    private fun randomCanvasChange(client: SimulatedClient, pages: List<Page>, blocks: List<Block>, position: FractionalIndex): Change {
        val canvasPages = pages.filter { it.isCanvas }
        if (canvasPages.isEmpty() || random.nextInt(10) == 0) {
            return Change.PageCreate(client.newPageId(), null, position, client.text(), layout = io.hiki.core.canvas.PageLayout.Canvas)
        }
        val canvasBlocks = blocks.filter { block -> canvasPages.any { it.id == block.pageId } }
        if (canvasBlocks.isEmpty() || random.nextInt(6) == 0) return Change.BlockCreate(client.newBlockId(), hot(canvasPages).id, position, client.text())
        val block = hot(canvasBlocks)
        val frames = canvasBlocks.filter { (io.hiki.core.canvas.CanvasJson.parse(it.canvas) as? io.hiki.core.canvas.CanvasPlacement.Item)?.kind == io.hiki.core.canvas.ItemKind.Frame }
        fun at() = io.hiki.core.canvas.CanvasAt(
            if (frames.isNotEmpty() && random.nextInt(3) == 0) hot(frames).id else null,
            random.nextInt(-500, 500).toDouble(),
            random.nextInt(-500, 500).toDouble(),
        )
        val json = io.hiki.core.canvas.CanvasJson
        fun end(): io.hiki.core.canvas.ConnectorEnd =
            if (random.nextInt(4) == 0) io.hiki.core.canvas.ConnectorEnd.Free(random.nextInt(-500, 500).toDouble(), 0.0) else io.hiki.core.canvas.ConnectorEnd.OnItem(hot(canvasBlocks).id)
        return when (random.nextInt(11)) {
            // C2: arrows (placements with ends, their ends, heads) and groups, on the same hot blocks.
            8 -> Change.CanvasSet(
                block.id,
                io.hiki.core.canvas.CanvasField.Placement,
                json.placementValue(
                    io.hiki.core.canvas.CanvasPlacement.Item(
                        io.hiki.core.canvas.ItemKind.Connector, at().copy(frame = null), null, position,
                        connector = io.hiki.core.canvas.CanvasConnector(end(), end()),
                    ),
                ),
            )
            9 -> if (random.nextBoolean()) {
                Change.CanvasSet(block.id, io.hiki.core.canvas.CanvasField.ConnectorTo, json.element(io.hiki.core.canvas.ConnectorEnd.serializer(), end()))
            } else {
                Change.CanvasSet(block.id, io.hiki.core.canvas.CanvasField.ConnectorHeads, json.element(io.hiki.core.canvas.ConnectorHeads.serializer(), io.hiki.core.canvas.ConnectorHeads.entries[random.nextInt(3)]))
            }
            10 -> Change.CanvasSet(block.id, io.hiki.core.canvas.CanvasField.Group, if (random.nextBoolean()) null else kotlinx.serialization.json.JsonPrimitive("g" + random.nextInt(3)))
            0, 1 -> Change.CanvasSet(
                block.id,
                io.hiki.core.canvas.CanvasField.Placement,
                json.placementValue(
                    io.hiki.core.canvas.CanvasPlacement.Item(
                        if (random.nextInt(4) == 0) io.hiki.core.canvas.ItemKind.Frame else io.hiki.core.canvas.ItemKind.Text,
                        at().copy(frame = null),
                        null,
                        position,
                    ),
                ),
            )
            2 -> Change.CanvasSet(block.id, io.hiki.core.canvas.CanvasField.At, json.element(io.hiki.core.canvas.CanvasAt.serializer(), at()))
            3 -> Change.CanvasSet(
                block.id,
                io.hiki.core.canvas.CanvasField.Size,
                json.element(io.hiki.core.canvas.CanvasSize.serializer(), io.hiki.core.canvas.CanvasSize(random.nextInt(24, 600).toDouble())),
            )
            4 -> Change.CanvasSet(block.id, io.hiki.core.canvas.CanvasField.Z, kotlinx.serialization.json.JsonPrimitive(position.key))
            5 -> Change.CanvasSet(
                block.id,
                io.hiki.core.canvas.CanvasField.Color,
                json.element(io.hiki.core.canvas.ItemColor.serializer(), io.hiki.core.canvas.ItemColor.entries[random.nextInt(6)]),
            )
            6 -> Change.CanvasSet(block.id, io.hiki.core.canvas.CanvasField.Placement, json.placementValue(io.hiki.core.canvas.CanvasPlacement.Member(hot(canvasBlocks).id)))
            else -> Change.CanvasSet(block.id, io.hiki.core.canvas.CanvasField.Placement, null)
        }
    }

    /**
     * A property change (docs/properties.md §2) on the same few types, properties and pages as everyone else:
     * schema edits, memberships, values on declared and ad-hoc slots (text values on top of the last confirmed
     * version, so uninformed overwrites happen), containers, and the bulk changes with their reverts.
     */
    private suspend fun randomPropertyChange(client: SimulatedClient, pages: List<Page>): Change {
        val registry = client.store.loadTypeRegistry()
        val types = registry.allTypes.sortedBy { it.id.value }
        if (types.size < 2 || (types.size < 4 && random.nextInt(8) == 0)) return Change.TypeCreate(client.newTypeId(), client.text())
        val properties = registry.allProperties.sortedBy { it.id.value }
        if (properties.isEmpty() || (properties.size < 6 && random.nextInt(6) == 0)) {
            val valueType = when (random.nextInt(7)) {
                0 -> ValueType.Number
                1 -> ValueType.ListOf(ValueType.Text)
                2 -> ValueType.TypeRef(hot(types).id)
                3 -> ValueType.Group
                4 -> ValueType.Tag
                else -> ValueType.Text
            }
            val defaultValue = when {
                random.nextInt(3) != 0 -> null
                valueType == ValueType.Group -> PropertyValue.Group
                valueType == ValueType.Tag -> PropertyValue.Tag("school")
                else -> PropertyValue.Text(client.text())
            }
            return Change.PropertyCreate(
                client.newPropertyId(), hot(types).id, hot(propertyNames), valueType,
                // A Group property is never "may be empty" (§1.9).
                mayBeEmpty = random.nextBoolean() && valueType != ValueType.Group, shareable = random.nextInt(3) == 0,
                defaultValue = defaultValue,
                position = positions[random.nextInt(positions.size)],
            )
        }
        val property = hot(properties)
        val page = hot(pages)
        val rows = client.store.stateView.valuesOfPage(page.id).sortedBy { it.entityId }
        val liveRows = rows.filter { !it.deleted }
        fun setText(path: ValuePath): Change.ValueSet {
            val existing = rows.firstOrNull { it.path == path }
            val value = if (random.nextInt(10) == 0) (existing?.value ?: PropertyValue.Text(client.text())) else PropertyValue.Text(client.text())
            return Change.ValueSet(page.id, path, value, baseVersion = existing?.version ?: 0)
        }
        if (random.nextInt(100) < SUBPROPERTY_SHARE) return subpropertyChange(client, page, property, liveRows)
        if (random.nextInt(100) < UI_BACKEND_SHARE) return uiBackendChange(client, page, property, liveRows)
        if (random.nextInt(100) < COMPUTED_SHARE) return computedChange(client, page, property, liveRows)
        return when (random.nextInt(100)) {
            in 0 until 16 -> Change.PageAddType(page.id, hot(types).id)
            in 16 until 20 -> {
                val membership = client.store.stateView.membershipsOfPage(page.id).firstOrNull()
                if (membership == null) Change.PageAddType(page.id, hot(types).id) else Change.PageRemoveType(page.id, membership.typeId)
            }
            in 20 until 48 -> if (property.valueType == ValueType.Tag && random.nextBoolean()) {
                // Tags (G21) on the same few spellings, so case differences meet.
                Change.ValueSet(page.id, ValuePath.of(property.slotSegment), PropertyValue.Tag(hot(listOf("school", "physics", "Physics"))))
            } else {
                setText(ValuePath.of(property.slotSegment))
            }
            in 48 until 54 -> setText(ValuePath.of(PathSegment.Name(hot(propertyNames))))
            in 54 until 60 -> {
                val containers = liveRows.filter { it.value == PropertyValue.Group || it.value == PropertyValue.ListValue }
                if (containers.isEmpty()) {
                    Change.ValueSet(page.id, ValuePath.of(PathSegment.Name("box")), if (random.nextBoolean()) PropertyValue.Group else PropertyValue.ListValue)
                } else {
                    val container = hot(containers)
                    if (container.value == PropertyValue.ListValue) {
                        Change.ValueSet(page.id, container.path.child(PathSegment.Element(client.newElementId())), PropertyValue.Text(client.text()),
                            position = positions[random.nextInt(positions.size)])
                    } else {
                        setText(container.path.child(PathSegment.Name("inner")))
                    }
                }
            }
            in 60 until 66 -> if (liveRows.isEmpty()) setText(ValuePath.of(property.slotSegment)) else Change.ValueDelete(page.id, hot(liveRows).path)
            in 66 until 69 -> {
                val deleted = rows.filter { it.deleted }
                if (deleted.isEmpty()) Change.PageAddType(page.id, hot(types).id) else Change.ValueRestore(page.id, hot(deleted).path)
            }
            in 69 until 70 -> Change.PropertyRename(property.id, hot(propertyNames))
            in 70 until 72 -> Change.PropertyRenameWithValues(property.id, hot(propertyNames))
            in 72 until 75 -> Change.PropertySetValueType(property.id, hot(listOf(ValueType.Text, ValueType.Number, ValueType.Tag)))
            in 75 until 80 -> Change.PropertyFillMissing(property.id, if (random.nextBoolean()) PropertyValue.Empty else PropertyValue.Text(client.text()))
            in 80 until 84 -> Change.PropertyConvertValues(property.id, property.valueType, hot(listOf(ValueType.Number, ValueType.Text, ValueType.Tag)))
            in 84 until 86 -> Change.PropertyDeleteValues(property.id)
            in 86 until 89 -> Change.PropertyRelocateValues(property.id, toShareable = !property.shareable)
            in 89 until 91 -> Change.PropertySetShareable(property.id, !property.shareable)
            in 91 until 95 -> {
                val marks = rows.mapNotNull { it.bulkMark }.distinct()
                if (marks.isEmpty()) Change.PageAddType(page.id, hot(types).id) else Change.ValueRevertBulk(hot(marks))
            }
            in 95 until 97 -> if (random.nextBoolean()) Change.TypeDelete(hot(types).id) else Change.TypeRestore(hot(types).id)
            in 97 until 99 -> if (random.nextBoolean()) Change.PropertyDelete(property.id) else Change.PropertyRestore(property.id)
            else -> Change.ValueRekey(page.id, ValuePath.of(PathSegment.Name(hot(propertyNames))), ValuePath.of(PathSegment.Name(hot(propertyNames))))
        }
    }

    /**
     * The kinds the page-properties UI needs (ui-properties.md B1, B2, B4) and the review's sharing, re-attach and
     * type-deletion changes, on the same hot pages, properties and names, so they race with renames and removals.
     */
    private suspend fun uiBackendChange(client: SimulatedClient, page: Page, property: PropertyDefinition, liveRows: List<PropertyValueRow>): Change {
        val topLevel = if (random.nextBoolean()) ValuePath.of(property.slotSegment) else ValuePath.of(PathSegment.Name(hot(propertyNames)))
        return when (random.nextInt(100)) {
            in 0 until 15 -> Change.PropertySetPreview(property.id, random.nextBoolean())
            in 15 until 30 -> Change.PageSetPreview(page.id, topLevel, listOf(true, false, null)[random.nextInt(3)])
            // The UI agent's gaps: type icons, the order of a page's types, own property declarations.
            in 30 until 33 -> Change.TypeSetIcon(property.typeId, if (random.nextBoolean()) null else hot(listOf("menu_book", "task_alt")))
            in 33 until 37 -> {
                val membership = client.store.stateView.membershipsOfPage(page.id).sortedBy { it.typeId.value }
                if (membership.isEmpty()) Change.PageAddType(page.id, property.typeId)
                else Change.PageMoveType(page.id, hot(membership).typeId, positions[random.nextInt(positions.size)])
            }
            in 37 until 40 -> {
                val own = ValuePath.of(PathSegment.Name(hot(propertyNames)))
                if (liveRows.none { it.path == own }) Change.ValueSet(page.id, own, PropertyValue.Empty)
                else Change.ValueDeclare(page.id, own, if (random.nextBoolean()) ValueType.Number else ValueType.Text)
            }
            // Sharing with own values (B.1): give the page an own value named like a shareable property, then adopt.
            in 40 until 46 -> {
                val shareable = client.store.loadTypeRegistry().allProperties.filter { it.shareable && !it.deleted }.sortedBy { it.id.value }
                if (shareable.isEmpty()) return Change.PropertySetShareable(property.id, true)
                val target = hot(shareable)
                val own = ValuePath.of(PathSegment.Name(target.name))
                if (random.nextBoolean() && liveRows.none { it.path == own }) {
                    Change.ValueSet(page.id, own, if (target.valueType == ValueType.Number) PropertyValue.Number("7") else PropertyValue.Text(client.text()))
                } else {
                    Change.PropertyAdoptValues(target.id, if (random.nextBoolean()) page.id else null)
                }
            }
            // Type deletion as planned (B.3): release a type the page implements; races with pages gaining it.
            in 46 until 50 -> {
                val membership = client.store.stateView.membershipsOfPage(page.id).filter { !it.deleted }.sortedBy { it.typeId.value }
                Change.TypeReleaseValues(if (membership.isEmpty()) property.typeId else hot(membership).typeId, random.nextBoolean())
            }
            // Subproperties of Group properties and preview names (§1.8): they race with deletes, retypes and renames
            // of their parents, and their values with the groups' removal.
            in 50 until 58 -> subpropertyChange(client, page, property, liveRows)
            // The built-in tags (B4): the same few tags on the same pages, so duplicates and deletes race.
            in 58 until 75 -> {
                val tags = liveRows.filter { it.path.parent == tagsPath }
                when {
                    liveRows.none { it.path == tagsPath } -> Change.ValueSet(page.id, tagsPath, PropertyValue.ListValue)
                    tags.isNotEmpty() && random.nextInt(3) == 0 -> Change.ValueDelete(page.id, hot(tags).path)
                    else -> Change.ValueSet(
                        page.id, tagsPath.child(PathSegment.Element(client.newElementId())), PropertyValue.Text(hot(listOf("sea", "war", "peace"))),
                        position = positions[random.nextInt(positions.size)],
                    )
                }
            }
            else -> Change.ValueRekey(page.id, ValuePath.of(PathSegment.Name(hot(propertyNames))), ValuePath.of(PathSegment.Name(hot(propertyNames))))
        }
    }

    /**
     * A computed-property change (docs/databases.md D5): a new computed property, a formula (on any property: accepted
     * and kept, proposed 25), a release of a property's values, a retype to Computed, or a value written at a computed
     * property's slot (a device that hadn't seen the retype: a detached own value).
     */
    private suspend fun computedChange(client: SimulatedClient, page: Page, property: PropertyDefinition, liveRows: List<PropertyValueRow>): Change =
        when (random.nextInt(6)) {
            0 -> Change.PropertyCreate(
                client.newPropertyId(), property.typeId, hot(propertyNames), ValueType.Computed,
                position = positions[random.nextInt(positions.size)],
            )
            1, 2 -> Change.PropertySetFormula(
                property.id,
                if (random.nextInt(5) == 0) null else StoredCode(hot(listOf("this.due ?: \"\"", "pages(Book).count()", "1 + 2", "this.title()"))),
            )
            3 -> Change.PropertyReleaseValues(property.id, random.nextBoolean())
            4 -> Change.PropertySetValueType(property.id, ValueType.Computed)
            else -> {
                val slot = ValuePath.of(property.slotSegment)
                Change.ValueSet(page.id, slot, PropertyValue.Text(client.text()), baseVersion = liveRows.firstOrNull { it.path == slot }?.version ?: 0)
            }
        }

    /**
     * A subproperty change (docs/properties.md §1.8): a new subproperty of a Group property (now and then of another
     * one, which is rejected, or of a subproperty), a preview name, or a value at a subproperty's slot (the group first
     * where it is missing).
     */
    private suspend fun subpropertyChange(client: SimulatedClient, page: Page, property: PropertyDefinition, liveRows: List<PropertyValueRow>): Change {
        val registry = client.store.loadTypeRegistry()
        val properties = registry.allProperties.sortedBy { it.id.value }
        val groups = properties.filter { it.valueType == ValueType.Group }
        return when (random.nextInt(10)) {
            in 0 until 3 -> {
                val valueType = if (random.nextInt(4) == 0) ValueType.Group else ValueType.Text
                Change.PropertyCreateChild(
                client.newPropertyId(),
                if (groups.isNotEmpty() && random.nextInt(5) != 0) hot(groups).id else property.id,
                hot(propertyNames),
                valueType,
                mayBeEmpty = random.nextBoolean() && valueType != ValueType.Group,
                shareable = random.nextInt(3) == 0,
                defaultValue = if (random.nextInt(3) == 0) PropertyValue.Text(client.text()) else null,
                position = positions[random.nextInt(positions.size)],
            )
            }
            in 3 until 4 -> Change.PropertySetPreviewName(property.id, if (random.nextBoolean()) null else hot(listOf("KA number", "Due")))
            else -> {
                val children = properties.filter { it.parentId != null }
                if (children.isEmpty()) {
                    // Nothing to set yet: make a group with a subproperty first.
                    return if (groups.isEmpty()) {
                        Change.PropertyCreate(
                            client.newPropertyId(), property.typeId, hot(propertyNames), ValueType.Group,
                            defaultValue = PropertyValue.Group, position = positions[random.nextInt(positions.size)],
                        )
                    } else {
                        Change.PropertyCreateChild(
                            client.newPropertyId(), hot(groups).id, hot(propertyNames), ValueType.Text,
                            position = positions[random.nextInt(positions.size)],
                        )
                    }
                }
                val child = hot(children)
                val path = registry.slotPathOf(child.id) ?: return Change.PropertySetPreview(child.id, true)
                val group = path.parent!!
                if (liveRows.none { it.path == group }) {
                    Change.ValueSet(page.id, group, PropertyValue.Group)
                } else {
                    val existing = liveRows.firstOrNull { it.path == path }
                    Change.ValueSet(page.id, path, PropertyValue.Text(client.text()), baseVersion = existing?.version ?: 0)
                }
            }
        }
    }

    /**
     * An operation as the page-properties UI plans it: adding a type (re-attaching kept values, adopting own values),
     * deleting a type with the dialog's answers, setting the tags. Null if there is nothing to plan on.
     */
    private suspend fun plannedChanges(client: SimulatedClient, pages: List<Page>): List<Change>? {
        if (pages.isEmpty()) return null
        val registry = client.store.loadTypeRegistry()
        val types = registry.allTypes.filter { !it.deleted }.sortedBy { it.id.value }
        if (types.isEmpty()) return null
        val page = hot(pages)
        val type = hot(types)
        val rows = client.store.stateView.valuesOfPage(page.id)
        val implemented = client.store.stateView.membershipsOfPage(page.id).filter { !it.deleted && registry.isActive(it.typeId) }
            .map { it.typeId }.sortedBy { it.value }
        return when (random.nextInt(9)) {
            0 -> planAddType(page.id, type.id, registry, rows, memberships = client.store.stateView.membershipsOfPage(page.id))
            // Computed properties (docs/databases.md D5.2): retyping to Computed (keep or delete the values) and back,
            // racing with value edits at the slot (they land as detached own values) and formula edits elsewhere.
            8 -> {
                val candidates = registry.allProperties.filter { !it.deleted }.sortedBy { it.id.value }
                if (candidates.isEmpty()) return null
                val property = hot(candidates)
                val target = if (property.isComputed) (if (random.nextBoolean()) ValueType.Number else ValueType.Text) else ValueType.Computed
                val toComputed = if (random.nextBoolean()) ToComputed.Keep else ToComputed.Delete
                val plan = runCatching {
                    client.store.writer.inTransaction { view, _ -> planRetype(view, property.id, target, toComputed = toComputed) }
                }.getOrNull() ?: return null
                plan.changes.ifEmpty { null }
            }
            // Converting a property to Group (§1.9) with one of the dialog's answers; races with value edits of the old
            // kind, retypes away and subproperties added elsewhere.
            7 -> {
                val candidates = registry.allProperties.filter { !it.deleted && it.valueType != ValueType.Group }.sortedBy { it.id.value }
                if (candidates.isEmpty()) return null
                val choice = when (random.nextInt(3)) {
                    0 -> ToGroupValues.KeepAside
                    1 -> ToGroupValues.Delete
                    else -> ToGroupValues.MoveIntoSubproperty(client.newPropertyId(), hot(propertyNames))
                }
                // Mostly one with a value on a page of its type, so values move (or are deleted).
                val withValues = candidates.filter { candidate ->
                    candidate.parentId == null && pages.any { other ->
                        val active = client.store.stateView.membershipsOfPage(other.id).any { !it.deleted && it.typeId == candidate.typeId }
                        active && client.store.stateView.valuesOfPage(other.id)
                            .any { !it.deleted && it.path == ValuePath.of(candidate.slotSegment) && it.value != PropertyValue.Group }
                    }
                }
                // Values are sparse in the simulation: often seed one first (a page of the type with a value), so later
                // conversions have something to move.
                val topLevel = candidates.filter { it.parentId == null }
                if (withValues.isEmpty() && topLevel.isNotEmpty() && random.nextInt(3) != 0) {
                    val seeded = hot(topLevel)
                    return listOf(
                        Change.PageAddType(page.id, seeded.typeId),
                        Change.ValueSet(page.id, ValuePath.of(seeded.slotSegment), PropertyValue.Text(client.text())),
                    )
                }
                val property = if (withValues.isNotEmpty() && random.nextInt(4) != 0) hot(withValues) else hot(candidates)
                // Too deeply nested to get a subproperty: the planner refuses (the dialog would not offer it).
                val plan = runCatching { client.store.writer.inTransaction { view, _ -> planRetype(view, property.id, ValueType.Group, choice) } }
                    .getOrNull() ?: return null
                plan.changes.ifEmpty { null }
            }
            // The type editor (ui-types.md T1): a description block, creating the hidden page when this device has not
            // seen it yet, so devices race to create the same page.
            5 -> {
                val descriptionPage = descriptionPageIdOf(type.id)
                planDescriptionPage(type.id, client.store.stateView.page(descriptionPage)) +
                    Change.BlockCreate(client.newBlockId(), descriptionPage, positions[random.nextInt(positions.size)], client.text())
            }
            // ⋮ → Duplicate (T5): properties and the description copied, racing with edits of the source.
            6 -> planDuplicateType(
                registry, type.id, registry.duplicateTypeName(type.name), client.store.stateView.page(descriptionPageIdOf(type.id)),
                client.newTypeId(), client::newPropertyId,
            )?.changes
            // Deleting a type this page implements, so the release has values to move or delete.
            1, 2 -> {
                val liveSlots = rows.filter { !it.deleted && it.path.depth == 1 }.map { it.path }.toSet()
                val withValues = implemented.filter { typeId -> registry.liveProperties(typeId).any { ValuePath.of(it.slotSegment) in liveSlots } }
                val deleted = when {
                    withValues.isNotEmpty() -> hot(withValues)
                    implemented.isNotEmpty() -> hot(implemented)
                    else -> type.id
                }
                planDeleteType(deleted, if (random.nextBoolean()) OrphanedValues.Keep else OrphanedValues.Delete, dependentProperties(registry, deleted))
            }
            // An own value named like a shareable property of a type the page lacks, then adding that type: adoption.
            3 -> {
                val liveSlots = rows.filter { !it.deleted && it.path.depth == 1 }.map { it.path }.toSet()
                val candidates = registry.allProperties
                    .filter { it.shareable && !it.deleted && registry.isActive(it.typeId) && it.typeId !in implemented }
                    .filter { ValuePath.of(it.slotSegment) !in liveSlots }
                    .sortedBy { it.id.value }
                if (candidates.isEmpty()) return null
                val target = hot(candidates)
                val own = ValuePath.of(PathSegment.Name(target.name))
                if (rows.any { !it.deleted && it.path == own }) {
                    planAddType(page.id, target.typeId, registry, rows)
                } else {
                    val value = if (target.valueType == ValueType.Number) PropertyValue.Number("7") else PropertyValue.Text(client.text())
                    listOf(Change.ValueSet(page.id, own, value))
                }
            }
            else -> planSetTags(page.id, listOf("sea", "war", "peace").filter { random.nextBoolean() }, rows) { client.newElementId() }.ifEmpty { null }
        }
    }

    /**
     * A database block or a `database.set` (docs/databases.md D1) on the same few blocks and view slots as everyone
     * else: different fields of one view from two devices must both survive, the same field: the later wins.
     */
    private suspend fun randomDatabaseChange(client: SimulatedClient, pages: List<Page>, blocks: List<Block>): Change {
        if (random.nextInt(4) == 0) return randomSavedViewChange(client)
        val databaseBlocks = blocks.filter { isDatabaseBlockText(it.text) }
        val slotId = hot(databaseSlots)
        if (databaseBlocks.isNotEmpty() && random.nextInt(8) == 0) {
            // A block shows a saved view (it may be deleted, or not created yet anywhere: placeholder, never rejected).
            val saved = ViewSlot.Saved(positions[random.nextInt(positions.size)], savedViewId = hot(savedViewIds))
            return Change.DatabaseSet(hot(databaseBlocks).id, DatabaseField.Slot(slotId), fieldValue(ViewSlot.serializer(), saved))
        }
        if (databaseBlocks.isEmpty() || random.nextInt(6) == 0) {
            val view = ViewConfig("Table", query = StoredCode("pages(Book)"))
            val config = DatabaseConfig(views = mapOf(slotId to ViewSlot.Local(positions[random.nextInt(positions.size)], view = view)))
            return Change.BlockCreate(client.newBlockId(), hot(pages).id, positions[random.nextInt(positions.size)], renderDatabaseBlock(config))
        }
        val blockId = hot(databaseBlocks).id
        fun view(field: ViewField, value: JsonElement?) = Change.DatabaseSet(blockId, DatabaseField.View(slotId, field), value)
        return when (random.nextInt(10)) {
            0 -> planSetHeight(blockId, if (random.nextBoolean()) BlockHeight.Fixed(random.nextInt(120, 800)) else BlockHeight.Fit)
            1 -> Change.DatabaseSet(blockId, DatabaseField.Slot(slotId), fieldValue(ViewSlot.serializer(), ViewSlot.Local(positions[random.nextInt(positions.size)], view = ViewConfig(client.text().take(40).ifBlank { "View" }.replace('\n', ' ').replace('\t', ' ')))))
            2 -> if (random.nextBoolean()) planRemoveSlot(blockId, slotId) else Change.DatabaseSet(blockId, DatabaseField.SlotDeleted(slotId), JsonPrimitive(false))
            3 -> planMoveSlot(blockId, slotId, positions[random.nextInt(positions.size)])
            4 -> view(ViewField.Name, JsonPrimitive("v-" + client.text().filter { it.isLetterOrDigit() || it == '-' }.take(30)))
            5 -> view(ViewField.Query, fieldValue(StoredCode.serializer(), StoredCode(hot(listOf("pages(Book)", "pages(Task).where(it.done == true)", "pages(Book)\n  .sort(it.title())")))))
            6, 7 -> view(ViewField.Column(hot(listOf("title", "tags", "s:text:due"))), if (random.nextInt(4) == 0) null else fieldValue(ColumnConfig.serializer(), ColumnConfig(positions[random.nextInt(positions.size)], random.nextInt(48, 400))))
            8 -> view(ViewField.FooterCell(hot(listOf("title", "tags"))), if (random.nextBoolean()) null else fieldValue(FooterCell.serializer(), FooterCell.Preset(AggregateKind.entries[random.nextInt(AggregateKind.entries.size)])))
            else -> view(ViewField.ShowIncomplete, JsonPrimitive(random.nextBoolean()))
        }
    }

    private val databaseSlots = List(3) { ViewSlotId("5107000$it-0000-7000-8000-000000000000") }

    private val savedViewIds = List(3) { SavedViewId("5a7e000$it-0000-7000-8000-000000000000") }

    /**
     * A saved-view change (docs/databases.md D11) on the same few ids as everyone else: two devices creating the same
     * id (the second is rejected), edits of different and equal fields, delete vs. edit, delete vs. restore.
     */
    private suspend fun randomSavedViewChange(client: SimulatedClient): Change {
        val savedViewId = hot(savedViewIds)
        if (client.store.loadSavedView(savedViewId) == null || random.nextInt(10) == 0) {
            return planCreateSavedView(savedViewId, ViewConfig("Saved", query = StoredCode("pages(Book)")))
        }
        fun set(field: ViewField, value: JsonElement?) = Change.SavedViewSet(savedViewId, field, value)
        return when (random.nextInt(8)) {
            0 -> planDeleteSavedView(savedViewId)
            1 -> planRestoreSavedView(savedViewId)
            2 -> set(ViewField.Name, JsonPrimitive("s-" + client.text().filter { it.isLetterOrDigit() || it == '-' }.take(30)))
            3 -> set(ViewField.Query, fieldValue(StoredCode.serializer(), StoredCode(hot(listOf("pages(Book)", "pages(Task).where(it.done == true)")))))
            4, 5 -> set(ViewField.Column(hot(listOf("title", "tags", "s:text:due"))), if (random.nextInt(4) == 0) null else fieldValue(ColumnConfig.serializer(), ColumnConfig(positions[random.nextInt(positions.size)], random.nextInt(48, 400))))
            6 -> set(ViewField.FooterCell(hot(listOf("title", "tags"))), if (random.nextBoolean()) null else fieldValue(FooterCell.serializer(), FooterCell.Preset(AggregateKind.entries[random.nextInt(AggregateKind.entries.size)])))
            else -> set(ViewField.ShowIncomplete, JsonPrimitive(random.nextBoolean()))
        }
    }

    /** Edits on top of the last confirmed version, like the editor; sometimes rewriting the same text. */
    private fun editText(client: SimulatedClient, blocks: List<Block>): Change {
        val block = hot(blocks)
        // As the editor writes it, a full-text write becomes a delta anchored on the block's ids (see pendingDiffBlocks).
        if (operationAsEditor && block.id in client.pendingDiffBlocks) return Change.BlockRestore(block.id)
        val text = if (random.nextInt(10) == 0) block.text else client.text()
        operationFullTextBlocks += block.id
        return Change.BlockEditText(block.id, text, block.textVersion)
    }

    /**
     * Typing as the R2 editor does (docs/rtc.md §2.3): a `block.textDelta` made from the block's local optimistic state
     * (pending edits included), with the device's own ids. Mostly an insert of a unique text, sometimes a delete of a
     * few characters or both; the hot blocks make same-block concurrent typing across devices common.
     */
    /**
     * An Enter or a Backspace merge (docs/rtc-r5.md §5): a `block.split` after a random character of a block's local
     * state, or a `block.merge` of one block into another, from an OPS-25 client; an older client's Enter instead (the
     * head as full text, the tail created, rtc.md §2.6). Never on a block this operation already changed.
     */
    private fun moveChange(client: SimulatedClient, blocks: List<Block>): Change {
        val block = hot(blocks)
        if (block.id in operationTextStates || block.id in operationFullTextBlocks || block.id in client.pendingDiffBlocks) return editText(client, blocks)
        val state = BlockTexts.stateOf(block) ?: return editText(client, blocks)
        val position = positions[random.nextInt(positions.size)]
        if (client.index % 2 == 1) {
            // OPS 24 and older: the tail is new text in a new block (no ids move).
            val at = random.nextInt(state.length + 1).let { if (it in 1 until state.length && state.text[it - 1].isHighSurrogate()) it - 1 else it }
            operationFullTextBlocks += block.id
            return Change.BlockCreate(client.newBlockId(), block.pageId, position, state.text.substring(at))
        }
        operationFullTextBlocks += block.id
        if (random.nextBoolean() && blocks.size > 1) {
            val into = hot(blocks)
            if (into.id == block.id || into.id in operationTextStates || into.id in client.pendingDiffBlocks) return Change.BlockRestore(block.id)
            operationFullTextBlocks += into.id
            return Change.BlockMerge(block.id, into.id)
        }
        val ids = state.allIds()
        val after = if (ids.isEmpty() || random.nextInt(5) == 0) null else ids[random.nextInt(ids.size)]
        return Change.BlockSplit(block.id, client.newBlockId(), position, after?.toString())
    }

    private fun textDelta(client: SimulatedClient, blocks: List<Block>): Change {
        val block = hot(blocks)
        if (operationAsEditor && block.id in operationFullTextBlocks) return editText(client, blocks)
        if (block.id in client.pendingDiffBlocks) return Change.BlockRestore(block.id)
        val state = operationTextStates[block.id] ?: BlockTexts.stateOf(block)?.also { operationTextStates[block.id] = it }
            ?: return editText(client, blocks)
        fun boundary(index: Int): Int =
            if (index in 1 until state.length && state.text[index - 1].isHighSurrogate() && state.text[index].isLowSurrogate()) index - 1 else index
        var delta = io.hiki.core.text.TextDelta(state.seedVersion)
        val roll = random.nextInt(10)
        if (roll < 4 && state.length > 0) {
            val start = boundary(random.nextInt(state.length))
            val end = boundary(minOf(state.length, start + random.nextInt(1, 7)))
            if (end > start) delta += state.delete(start, end - start)
        }
        if (roll >= 3 || delta.isEmpty) delta += state.insert(client.store.deviceId, boundary(random.nextInt(state.length + 1)), client.text(), client.store.writer.textClocks)
        return Change.BlockTextDelta(block.id, delta)
    }

    /** Title states advanced by the operation being made (as [operationTextStates]). */
    private val operationTitleStates = HashMap<PageId, BlockText>()

    /**
     * Title typing as the editor's title field does (docs/rtc-r5.md §6): a `page.titleDelta` from the page's local
     * optimistic title with the device's own ids; never on the device's own unconfirmed rename (its `~diff` ids, as
     * [SimulatedClient.pendingDiffBlocks]).
     */
    private fun titleDelta(client: SimulatedClient, page: Page): Change {
        if (page.id in client.pendingDiffTitles) return Change.PageRename(page.id, client.text())
        val state = operationTitleStates[page.id] ?: io.hiki.core.operations.PageTitles.stateOf(page)?.also { operationTitleStates[page.id] = it }
            ?: return Change.PageRename(page.id, client.text())
        fun boundary(index: Int): Int =
            if (index in 1 until state.length && state.text[index - 1].isHighSurrogate() && state.text[index].isLowSurrogate()) index - 1 else index
        var delta = io.hiki.core.text.TextDelta(state.seedVersion)
        if (random.nextInt(10) < 4 && state.length > 0) {
            val start = boundary(random.nextInt(state.length))
            val end = boundary(minOf(state.length, start + random.nextInt(1, 4)))
            if (end > start) delta += state.delete(start, end - start)
        }
        // Titles stay far below their 1,000 characters: a long one only loses text.
        if (state.length < 300 && (delta.isEmpty || random.nextBoolean())) delta += state.insert(client.store.deviceId, boundary(random.nextInt(state.length + 1)), client.text(), client.store.writer.textClocks)
        if (delta.isEmpty) return Change.PageRename(page.id, client.text())
        return Change.PageTitleDelta(page.id, delta)
    }

    private suspend fun syncWithFaults(client: SimulatedClient) {
        val faults = client.transport.faults
        faults.dropPushResponse = random.nextInt(10) == 0
        faults.duplicatePush = random.nextInt(15) == 0
        faults.dropFeed = random.nextInt(15) == 0
        faults.dropFeedResponse = random.nextInt(15) == 0
        faults.cutFeed = random.nextInt(10) == 0
        if (faults.dropPushResponse || faults.duplicatePush || faults.dropFeed || faults.dropFeedResponse || faults.cutFeed) statistics.faults++
        try {
            val outcome = client.sync.syncOnce()
            countOutcome(outcome)
            if (outcome is SyncCycleOutcome.Synced) client.seenSequence = server.service.latestSequence()
            // M8.3, after every sync: a replica without pending work holds exactly what its principal may see now.
            if (filtered && outcome is SyncCycleOutcome.Synced && client.store.pendingOperationCount() == 0) {
                assertEquals(projection(client.principalKey), client.store.replicaState(), "client ${client.index} (${client.principalKey}) after a sync")
                statistics.projectionChecks++
            }
        } catch (expected: SyncTransportException.Network) {
            // A lost message: the next cycle repeats it.
        } catch (expected: SyncTransportException.Protocol) {
            // A cut-off feed: discarded, the next cycle fetches it again.
        } finally {
            faults.clear()
        }
    }

    private fun countOutcome(outcome: SyncCycleOutcome) {
        when (outcome) {
            is SyncCycleOutcome.Synced -> {
                statistics.rejectedByServer += outcome.rejected
                if (outcome.replaced) statistics.fullFeeds++
            }
            is SyncCycleOutcome.Blocked -> fail("sync blocked: ${outcome.reason}")
        }
    }

    /**
     * Everyone online, no faults, until a round in which no client pushed or received anything and no client has
     * pending operations (devices can't see the server's sequence any more, A18).
     */
    private suspend fun quiesce() {
        clients.forEach {
            it.online = true
            it.offlineUntilStep = 0
        }
        repeat(MAX_QUIESCENCE_ROUNDS) {
            var moved = false
            for (client in clients) {
                val outcome = client.sync.syncOnce()
                countOutcome(outcome)
                if (outcome is SyncCycleOutcome.Synced) client.seenSequence = server.service.latestSequence()
                if (outcome is SyncCycleOutcome.Synced && (outcome.pushed > 0 || outcome.receivedRows > 0 || outcome.removals > 0)) moved = true
            }
            if (!moved && clients.all { it.store.pendingOperationCount() == 0 }) return
        }
        fail("not quiescent after $MAX_QUIESCENCE_ROUNDS rounds")
    }

    /** Appends the part of the log the history does not have yet (before a compaction or restart, and at the end). */
    private suspend fun recordServerHistory() {
        while (true) {
            val after = serverHistory.lastOrNull()?.serverSequence ?: 0L
            val page = server.service.operationLog(after, 1_000)
            if (page.isNotEmpty() && page.first().serverSequence != after + 1) fail("history fell behind the compacted log at $after")
            serverHistory += page
            if (page.size < 1_000) return
        }
    }

    private suspend fun check() {
        recordServerHistory()
        // R5.2 (docs/rtc-r5.md §9): resets forced at tiny thresholds; stale deltas were translated, never lost.
        recordEpochCounters()
        statistics.epochResets += epochsBeforeRestarts.softResets + epochsBeforeRestarts.hardResets
        statistics.hardResets += epochsBeforeRestarts.hardResets
        statistics.translatedOperations += epochsBeforeRestarts.translatedOperations
        statistics.fallbackCopies += epochsBeforeRestarts.fallbackCopies
        statistics.textMoves += epochsBeforeRestarts.textMoves
        statistics.routedOperations += epochsBeforeRestarts.routedOperations
        assertEquals(0L, epochsBeforeRestarts.fallbackCopies, "a stale delta found no archive (all resets are recent here)")
        // R5.1: no resend was taken for a gap, pruned typing included (the device's bound keeps them duplicates).
        assertEquals(0L, outOfOrderBeforeRestarts + server.service.health().counters.pushesOutOfOrder, "a push was out of order")
        val serverState = server.service.replicaState()
        for (client in clients) {
            val expected = if (filtered) projection(client.principalKey) else serverState
            assertEquals(expected, client.store.replicaState(), "client ${client.index} (${client.principalKey}) differs from what it may see")
        }
        if (filtered) assertEquals(0L, server.service.health().counters.footprintViolations, "the row audit tripped")

        // Nothing committed locally vanished: it reached the log, or the client keeps it as rejected.
        val logged = serverHistory.mapTo(HashSet()) { it.operation.operationId }
        for (client in clients) {
            val rejected = client.store.syncStorage.rejectedOperations().mapTo(HashSet()) { it.operation.operationId }
            for (operationId in client.committed) {
                assertTrue(operationId in logged || operationId in rejected, "client ${client.index} lost operation $operationId")
                assertTrue(!(operationId in logged && operationId in rejected), "operation $operationId both confirmed and rejected")
            }
        }

        // The log replays to the server state, and every uninformed overwrite of someone else's text left a copy.
        val replay = InMemoryStateView()
        val serverDevice = server.service.serverDeviceId
        /** Per typed character id, the server sequence that inserted it. */
        val insertedAt = HashMap<CharId, Long>()
        serverHistory.forEachIndexed { index, confirmed ->
            assertEquals(index + 1L, confirmed.serverSequence, "the log has a gap")
            val operation = confirmed.operation
            val lostTexts = ArrayList<String>()
            for (change in operation.changes) {
                if (change !is Change.BlockEditText) continue
                val before = replay.block(change.blockId) ?: continue
                // R5.2: a base right before an epoch reset saw the text as it is (the reset changed none).
                val onlyReset = before.reseededAt == before.textVersion && change.baseTextVersion == before.textVersion - 1
                val informed = change.baseTextVersion >= before.textVersion || before.textDeviceId == operation.deviceId || onlyReset
                if (!informed) lostTexts += before.text
            }
            // Text property values (docs/properties.md §4.2): a person's live text overwritten without seeing it.
            val overwrittenValues = LinkedHashMap<String, PropertyValueRow>()
            for (change in operation.changes) {
                if (change !is Change.ValueSet) continue
                val before = replay.value(change.pageId, change.path) ?: continue
                val beforeText = (before.value as? PropertyValue.Text)?.text ?: continue
                val informed = change.baseVersion >= before.version || before.deviceId == operation.deviceId
                if (!before.deleted && before.bulkMark == null && !informed && beforeText.isNotEmpty() && change.value != before.value) {
                    overwrittenValues.putIfAbsent(before.entityId, before)
                }
            }
            // docs/rtc.md §8: every block whose text this operation writes, as it was before (for the CRDT-aware check).
            val textBefore = (operation.changes.mapNotNullTo(LinkedHashSet(), ::textWriteTarget) + movedBlocksOf(operation)).associateWith { replay.block(it) }
            val deletedBefore = operation.changes.filterIsInstance<Change.BlockDelete>().associateBy { it.blockId }
                .mapValues { (blockId, change) -> change to replay.block(blockId) }
            // As the server applied it (R5.2: a write past the state limit is kept and reset by the next operation).
            val applied = applyOperation(replay, operation, ApplyContext.confirmed(confirmed.serverSequence, confirmed.receivedAt, allowsOverLimitText = true))
            check(applied is ApplyResult.Applied) { "logged operation ${confirmed.serverSequence} does not replay: $applied" }
            replay.write(applied.rowWrites)
            for (insert in operation.changes.filterIsInstance<Change.BlockTextDelta>().flatMap { it.delta.inserts }) {
                for (offset in insert.text.indices) insertedAt.putIfAbsent(CharId(insert.id.replica, insert.id.clock + offset), confirmed.serverSequence)
            }
            val typedIntoDeleted = checkTypedCharacters(operation, textBefore, replay, insertedAt, seenWhenWritten[operation.operationId], confirmed.serverSequence) +
                checkUnseenDeletes(operation, deletedBefore, replay, insertedAt, seenWhenWritten[operation.operationId], confirmed.serverSequence)
            val finalTexts = operation.changes.filterIsInstance<Change.BlockEditText>().associate { it.blockId to it.text }
            val mustBeCopied = lostTexts.filter { it.isNotEmpty() && it !in finalTexts.values }.toMutableSet()
            mustBeCopied += typedIntoDeleted
            val valuesToCopy = overwrittenValues.values.filter { before ->
                val after = replay.value(before.pageId, before.path)!!
                after.deleted || after.value != before.value
            }.map { (it.value as PropertyValue.Text).text }
            mustBeCopied += valuesToCopy
            if (mustBeCopied.isEmpty()) return@forEachIndexed
            val next = serverHistory.getOrNull(index + 1)?.operation
            assertEquals(serverDevice, next?.deviceId, "no conflict copy after sequence ${confirmed.serverSequence}")
            val copied = next!!.changes.filterIsInstance<Change.BlockCreate>().map { withoutConflictCopyPrefix(it.text) ?: it.text }.toSet() +
                next.changes.filterIsInstance<Change.ValueSet>().mapNotNull { (it.value as? PropertyValue.Text)?.text }
            assertTrue(copied.containsAll(mustBeCopied), "texts lost at ${confirmed.serverSequence}: ${mustBeCopied - copied}")
            statistics.conflictCopies += mustBeCopied.size - valuesToCopy.size
            statistics.valueConflictCopies += valuesToCopy.size
        }
        val replayed = ReplicaState(
            replay.allPages.toSet(),
            replay.allBlocks.toSet(),
            replay.allTypes.toSet(),
            replay.allProperties.toSet(),
            replay.allMemberships.toSet(),
            replay.allValues.toSet(),
            replay.allPreviews.toSet(),
            replay.allSavedViews.toSet(),
            replay.allCommentThreads.toSet(),
            replay.allComments.toSet(),
        )
        assertEquals(serverState, replayed, "the log does not replay to the server state")
    }

    /**
     * docs/rtc.md §2.5, "Deleting text you haven't seen": for every block this [operation] deleted, the copy text the
     * server must append ([unseenTextCopyOf], returned), after checking independently of the vector that every typed
     * character still visible that was inserted after [seenSequence] (what the device had pulled when it wrote the
     * delete) and isn't the device's own is outside the delete's vector, so it lands in that copy.
     */
    private suspend fun checkUnseenDeletes(
        operation: io.hiki.core.operations.Operation,
        deletedBefore: Map<BlockId, Pair<Change.BlockDelete, Block?>>,
        replay: InMemoryStateView,
        insertedAt: Map<CharId, Long>,
        seenSequence: Long?,
        sequence: Long,
    ): List<String> {
        val copies = ArrayList<String>()
        for ((blockId, deleteAndBefore) in deletedBefore) {
            val (change, before) = deleteAndBefore
            if (before == null || before.deleted) continue
            val after = replay.block(blockId)?.takeIf { it.deleted } ?: continue
            val state = BlockTexts.stateOf(after) ?: continue
            val own = setOf(operation.deviceId, BlockTexts.diffReplicaOf(operation.deviceId))
            if (seenSequence != null) {
                val unseen = state.visibleIds().filter { id -> isTyped(id) && id.replica !in own && (insertedAt[id] ?: 0L) > seenSequence }
                if (unseen.isNotEmpty()) {
                    statistics.deletesWithUnseenTyping++
                    val seen = assertNotNull(change.seen, "delete of $blockId at $sequence carries no seen vector but its device hadn't seen ${unseen.size} characters " +
                        "(seen through $seenSequence; ${operation.changes.map { it.kind }})")
                    for (id in unseen) {
                        val covered = seen.any { it.replica == id.replica && it.covers(id.clock) }
                        assertTrue(!covered, "delete of $blockId at $sequence claims to have seen $id, inserted after its device's last feed")
                    }
                }
            }
            val copy = unseenTextCopyOf(after, change, operation.deviceId) ?: continue
            statistics.unseenDeleteCopies++
            copies += copy.text
        }
        return copies
    }

    /** The block whose text [change] writes (a delta or a full-text writer), or null. */
    private fun textWriteTarget(change: Change): BlockId? = when (change) {
        is Change.BlockTextDelta -> change.blockId
        is Change.BlockEditText -> change.blockId
        is Change.DatabaseSet -> change.blockId
        is Change.RewriteFormula -> (change.target as? io.hiki.core.databases.BlockFormulaTarget)?.blockId
        is Change.RenameSharedField -> (change.target as? io.hiki.core.databases.SharedFieldTarget.Block)?.blockId
        else -> null
    }

    /** The blocks a `block.split` or `block.merge` of [operation] moves characters between (docs/rtc-r5.md §5). */
    private fun movedBlocksOf(operation: io.hiki.core.operations.Operation): Set<BlockId> = operation.changes.flatMapTo(LinkedHashSet()) { change ->
        when (change) {
            is Change.BlockSplit -> listOf(change.blockId, change.newBlockId)
            is Change.BlockMerge -> listOf(change.blockId, change.into)
            else -> emptyList()
        }
    }

    /** Characters typed by a delta (a device's own replica), not the seed's or a diff write's. */
    private fun isTyped(id: CharId): Boolean = !io.hiki.core.text.TextMoves.isBlockLocal(io.hiki.core.text.TextMoves.unqualifiedName(id.replica))

    /**
     * The CRDT-aware lost-text check (docs/rtc.md §8), per logged [operation] replayed: every character a delta typed
     * arrives with its own content (no clock was reused, nothing skipped as a duplicate), and a typed character that
     * disappears is deleted by this operation knowingly: by a delta naming its id (a device names only ids it has seen)
     * or by a full-text write (whose uninformed overwrites the `block.editText` check above requires a copy of).
     * Returns the texts typed into blocks that were already deleted, which must get a conflict copy (§2.5).
     */
    private suspend fun checkTypedCharacters(
        operation: io.hiki.core.operations.Operation,
        textBefore: Map<BlockId, Block?>,
        replay: InMemoryStateView,
        insertedAt: Map<CharId, Long>,
        seenSequence: Long?,
        sequence: Long,
    ): List<String> {
        val typedIntoDeleted = ArrayList<String>()
        // R5.4: characters a split or merge moved are visible in the block they went to (same device ids).
        val movedTo = movedBlocksOf(operation).flatMap { replay.block(it)?.let(BlockTexts::stateOf)?.visibleIds().orEmpty() }.toHashSet()
        // Seed 1385: a block whose characters this operation moves into a block it then full-text writes (a merge and a
        // `block.editText` of its target in one operation) loses them to that write, a knowing delete when its device saw them.
        val fullTextWritten = operation.changes.filter { it !is Change.BlockTextDelta }.mapNotNullTo(HashSet(), ::textWriteTarget)
        val movedIntoFullTextWrite = operation.changes.mapNotNullTo(HashSet()) { change ->
            when (change) {
                is Change.BlockMerge -> change.blockId.takeIf { change.into in fullTextWritten }
                is Change.BlockSplit -> change.blockId.takeIf { change.newBlockId in fullTextWritten }
                else -> null
            }
        }
        for ((blockId, before) in textBefore) {
            before ?: continue
            val after = replay.block(blockId) ?: continue
            val beforeState = assertNotNull(BlockTexts.stateOf(before), "block $blockId has an unreadable state before $sequence")
            val afterState = assertNotNull(BlockTexts.stateOf(after), "block $blockId has an unreadable state after $sequence")
            val deltas = operation.changes.filterIsInstance<Change.BlockTextDelta>().filter { it.blockId == blockId }
            val deletedByDelta = deltas.flatMap { it.delta.deletes }
            val fullTextWrite = operation.changes.any { it !is Change.BlockTextDelta && textWriteTarget(it) == blockId }
            val remaining = afterState.visibleIds().toHashSet()
            for (id in beforeState.visibleIds()) {
                if (!isTyped(id) || id in remaining || id in movedTo) continue
                val named = deletedByDelta.any { it.replica == id.replica && id.clock >= it.clock && id.clock - it.clock < it.length }
                if (!named && !fullTextWrite && blockId in movedIntoFullTextWrite) {
                    val device = io.hiki.core.text.TextMoves.unqualifiedName(id.replica)
                    val seen = device == operation.deviceId || seenSequence == null ||
                        (insertedAt[CharId(device, id.clock)] ?: 0L) <= seenSequence
                    assertTrue(seen, "typed character $id of block $blockId moved at $sequence into a full-text write its device hadn't seen")
                    continue
                }
                assertTrue(named || fullTextWrite, "typed character $id of block $blockId lost at $sequence without being deleted")
            }
            val typed = StringBuilder()
            val insertedHere = HashSet<CharId>()
            for (insert in deltas.flatMap { it.delta.inserts }) {
                val arrived = afterState.visibleText(insert.id, insert.text.length)
                typed.append(arrived) // what the server copies (SyncService.typedIntoDeletedBlock)
                // A logged operation is never a duplicate (the server dedupes by operation id): an existing id is a reused clock.
                for (offset in insert.text.indices) {
                    val id = CharId(insert.id.replica, insert.id.clock + offset)
                    assertTrue(!beforeState.contains(id) && insertedHere.add(id), "insert ${insert.id} at $sequence reuses id $id: its text would be skipped")
                }
                statistics.trackedCharacters += insert.text.length
                if (arrived.length == insert.text.length) assertEquals(insert.text, arrived, "insert ${insert.id} at $sequence arrived changed (a reused clock?)")
            }
            if (before.deleted && typed.isNotBlank()) typedIntoDeleted += typed.toString()
        }
        return typedIntoDeleted
    }

    private val propertyNames = listOf("due", "author", "note", "status")
    private val pageAndBlockKinds = setOf(EntityKind.Page, EntityKind.Block)
    private val tagsPath = ValuePath.of(PathSegment.Name("tags"))
    private val uiBackendKinds = setOf(
        Change.PropertySetPreview.KIND, Change.PageSetPreview.KIND, Change.PropertyAdoptValues.KIND, Change.TypeReleaseValues.KIND,
        Change.TypeSetIcon.KIND, Change.PageMoveType.KIND, Change.ValueDeclare.KIND, Change.PropertyRenameWithValues.KIND,
        Change.TypeCreateDescription.KIND, Change.PageCopyBlocks.KIND, Change.PropertyCreateChild.KIND, Change.PropertySetPreviewName.KIND,
        Change.PropertyNestValues.KIND,
    )

    private companion object {
        /** M8.3: the principals of the clients after the first (the owner): guests, a member, a link holder. */
        val FILTERED_PRINCIPALS = listOf("u:guest1", "u:guest2", "u:member", "l:link1")

        /** M8.5: the anonymous holder's Anyone link, and the Signed-in link guest2 keeps. */
        const val LINK1: String = "link1"
        const val LINK2: String = "link2"

        /** The workspace id the simulated links name (the server's directory and the roster agree on it). */
        const val SIMULATED_WORKSPACE: String = "workspace-simulation"

        const val MAX_QUIESCENCE_ROUNDS = 8

        /** Percentage of property changes among the random changes (M6). */
        const val PROPERTY_SHARE = 30

        /** Percentage of database changes among the remaining random changes (M7, docs/databases.md D1). */
        const val DATABASE_SHARE = 8

        /** Percentage of comment changes (docs/comments.md §8, OPS 22). */
        const val COMMENT_SHARE = 8

        /** Percentage of canvas changes (docs/canvas.md §2.4, OPS 26). */
        const val CANVAS_SHARE = 6

        /** Percentage of operations planned like the page-properties UI does (add type, delete type, tags). */
        const val PLANNER_SHARE = 6

        /** Percentage of the property changes that use the kinds the page-properties UI added. */
        const val UI_BACKEND_SHARE = 20

        /** Percentage of the property changes on subproperties and preview names (docs/properties.md §1.8). */
        const val SUBPROPERTY_SHARE = 25

        /** Percentage of the property changes on computed properties (docs/databases.md D5). */
        const val COMPUTED_SHARE = 10
    }
}

/** R5.1 in the simulation: typing leaves the log as soon as it is logged (all but the latest operation), deleting. */
private val AGGRESSIVE_TEXT_RETENTION = io.hiki.server.TextLogRetention(kotlin.time.Duration.ZERO, io.hiki.server.TextLogPruning.Delete)

/**
 * R5.2 (docs/rtc-r5.md §9): resets forced at tiny thresholds (`-Phiki.sim.reseedBytes`, default 48): every compaction
 * step resets each block whose state is past it (no idle time, no open pages here), and a write past 4× it is reset in
 * its own commit (the hard path).
 */
private val SIMULATION_RESEED: io.hiki.server.ReseedSettings = (System.getProperty("hiki.sim.reseedBytes")?.toLong() ?: 48L).let { bytes ->
    io.hiki.server.ReseedSettings(softFactor = 0, softBytes = bytes, idle = kotlin.time.Duration.ZERO, hardBytes = 4 * bytes)
}
