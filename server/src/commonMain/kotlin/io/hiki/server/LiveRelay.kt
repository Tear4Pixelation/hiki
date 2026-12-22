package io.hiki.server

import io.hiki.core.model.Block
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.operations.Footprint
import io.hiki.core.operations.Need
import io.hiki.core.operations.Operation
import io.hiki.core.operations.RowWrite
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.LiveProtocol
import io.hiki.server.accounts.audit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * One accepted operation of a commit that may be relayed live (RTC R3, docs/rtc.md §4.1, A29): every change is
 * relayable, its footprint and its rows touch only page [pageId], and the commit appended nothing else for it (no
 * conflict copy, no follow-up). [originSocketId] is the socket that pushed it (never relayed back to it); null for an
 * HTTP push.
 */
class LiveCandidate internal constructor(
    val operation: Operation,
    val pageId: PageId,
    val originSocketId: Long?,
) {
    /** The page's feed scope: the only scope the operation's rows are in. */
    val scope: FeedScope get() = FeedScope.page(pageId)
}

/**
 * The writer's hook into the live relay (set on every open [SyncService] by the server): called on the writer right
 * after a commit's access snapshot is published and before the commit's feed nudges, with the commit's [candidates] in
 * commit order and the scopes the rest of the commit touched ([otherScopes]). It sends the `live` messages (without
 * suspending) and returns, per scope that only live operations touched, the sockets that now hold every one of those
 * operations (they received it, or pushed it): their immediate nudge for the scope becomes a lazy one.
 */
fun interface LiveRelayHook {
    fun relay(service: SyncService, candidates: List<LiveCandidate>, otherScopes: Set<FeedScope>): Map<FeedScope, Set<Long>>
}

/** The relay rule's pure part (A29), for the writer: which page an applied operation may be relayed to, if any. */
internal object LiveRelayRule {
    /**
     * The page [operation] may be relayed to: its change kinds are all in [LiveProtocol.RELAYABLE_KINDS], every
     * footprint need is a page need on that one page (no schema, no workspace, no missing row, no set-based reach), and
     * every row it wrote is a block of that page whose feed scope is the page's ([scopes]: the scopes the operation
     * touched, before and after). Null otherwise: the operation reaches subscribers as a feed nudge only.
     */
    fun pageOf(operation: Operation, footprints: List<Footprint>, rowWrites: List<RowWrite>, scopes: Set<FeedScope>): PageId? {
        if (rowWrites.isEmpty()) return null
        if (operation.changes.any { it.kind !in LiveProtocol.RELAYABLE_KINDS }) return null
        var pageId: PageId? = null
        for (footprint in footprints) {
            if (footprint.setBasedReach != null) return null
            for (need in footprint.needs) {
                val page = (need as? Need.Page)?.pageId ?: return null
                if (pageId != null && page != pageId) return null
                pageId = page
            }
        }
        val relayPage = pageId ?: return null
        for (write in rowWrites) {
            val before = write.before
            when (val after = write.after) {
                is Block -> {
                    if (after.pageId != relayPage) return null
                    if (before != null && (before !is Block || before.pageId != relayPage)) return null
                }
                // docs/rtc-r5.md §6: "or the page row P itself", for a title write that changed nothing but the title.
                is Page -> if (after.id != relayPage || before !is Page || !onlyTitleChanged(before, after)) return null
                else -> return null
            }
        }
        if (scopes != setOf(FeedScope.page(relayPage))) return null
        return relayPage
    }

    /** [after] differs from [before] in its title only (text, state, version): no tree, trash or kind change. */
    private fun onlyTitleChanged(before: Page, after: Page): Boolean =
        after.copy(title = before.title, titleState = before.titleState, titleVersion = before.titleVersion) == before
}

/**
 * **The kill switch of the live relay** (docs/rtc.md §0 rule 3): on unless the environment says `HIKI_RTC_LIVE=off`
 * ([forcedOff]) or a server admin switched it off (`server_settings` key [SETTING], /admin → Access rules → "Live
 * editing"). Off: `hello` answers `live:false`, nothing is relayed, live sockets get `{"liveOff":{}}` and push over
 * HTTP again; `op` messages still work as a fast push (the same pipeline). Back on: sockets that asked for live get
 * `{"hello":{"live":true}}` again.
 */
class LiveSwitch(
    /** `HIKI_RTC_LIVE=off`: off whatever the setting says. */
    val forcedOff: Boolean,
    initialSetting: Boolean,
) {
    private val setting = MutableStateFlow(initialSetting)
    private val mutableEnabled = MutableStateFlow(!forcedOff && initialSetting)

    /** True while live operations are relayed. */
    val enabled: StateFlow<Boolean> = mutableEnabled.asStateFlow()

    /** The admin's setting (the switch shows it; [enabled] is false anyway while [forcedOff]). */
    val settingOn: Boolean get() = setting.value

    /** Applies the admin's setting; [enabled] follows unless [forcedOff]. */
    fun setSetting(on: Boolean) {
        setting.value = on
        mutableEnabled.value = !forcedOff && on
    }

    /** Stores the admin's setting in `server_settings` (audited `settings.changed`), then applies it. */
    suspend fun store(accounts: io.hiki.server.accounts.Accounts, on: Boolean, actor: io.hiki.server.accounts.Actor) {
        accounts.database.transaction {
            val before = setting(SETTING)
            setSetting(SETTING, on.toString())
            audit(actor, "settings.changed", accounts.clock.now(), "setting", SETTING, detail = mapOf("from" to (before ?: "true"), "to" to on.toString()))
        }
        setSetting(on)
    }

    companion object {
        /** `server_settings` key (`true` / `false`; absent: on). */
        const val SETTING: String = "rtc.liveEditing"

        /** True when `HIKI_RTC_LIVE` is `off`, `false`, `0` or `no`. */
        fun forcedOffByEnvironment(read: (String) -> String? = ::environmentVariable): Boolean =
            read("HIKI_RTC_LIVE")?.trim()?.lowercase() in setOf("off", "false", "0", "no")
    }
}
