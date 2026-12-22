package io.hiki.app.data

import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarLocalSettings
import io.hiki.app.sidebar.SidebarMetrics
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Small per-device key-value storage for UI settings that are never synced (docs/ui-sidebar.md, "State").
 * Desktop: a properties file in the data directory; web: `localStorage`; Android: SharedPreferences.
 * Implementations never throw: a failing read returns null, a failing write is dropped (settings are a
 * convenience, the app must work without them).
 */
interface KeyValueStorage {
    fun read(key: String): String?

    fun write(key: String, value: String?)
}

/** A [KeyValueStorage] in memory, for tests and previews. */
class InMemoryKeyValueStorage(initial: Map<String, String> = emptyMap()) : KeyValueStorage {
    private val values = initial.toMutableMap()

    override fun read(key: String): String? = values[key]

    override fun write(key: String, value: String?) {
        if (value == null) values.remove(key) else values[key] = value
    }
}

/** The keys of the local settings; stable, they are persisted. */
internal object LocalSettingKeys {
    const val EXPANDED_PAGES = "sidebar.expandedPages"
    const val RAIL_EXPANDED = "sidebar.railExpanded"
    const val RAIL_WIDTH_DP = "sidebar.railWidthDp"
    const val PINNED_PAGES = "sidebar.pinnedPages"
    const val LAST_OPENED_PAGE = "content.lastOpenedPage"
}

/** Page ids as one value: page ids are UUIDs, so a comma never occurs in them. */
private fun encodePageIds(pageIds: Collection<PageId>): String = pageIds.joinToString(",") { it.value }

private fun decodePageIds(text: String?): List<PageId> =
    text?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.map(::PageId).orEmpty()

/** [SidebarLocalSettings] persisted per device in a [KeyValueStorage]. */
class PersistedSidebarLocalSettings(private val storage: KeyValueStorage) : SidebarLocalSettings {
    private val mutableExpandedPageIds =
        MutableStateFlow(decodePageIds(storage.read(LocalSettingKeys.EXPANDED_PAGES)).toSet())
    private val mutableRailExpanded =
        MutableStateFlow(storage.read(LocalSettingKeys.RAIL_EXPANDED)?.toBooleanStrictOrNull() ?: true)
    private val mutableRailWidthDp = MutableStateFlow(
        SidebarMetrics.clampRailWidthDp(
            storage.read(LocalSettingKeys.RAIL_WIDTH_DP)?.toFloatOrNull() ?: SidebarMetrics.DefaultRailWidthDp,
        ),
    )
    private val mutableLastOpenedPageId = MutableStateFlow(storage.read(LocalSettingKeys.LAST_OPENED_PAGE)?.let(::PageId))

    override val expandedPageIds: StateFlow<Set<PageId>> = mutableExpandedPageIds.asStateFlow()
    override val railExpanded: StateFlow<Boolean> = mutableRailExpanded.asStateFlow()
    override val railWidthDp: StateFlow<Float> = mutableRailWidthDp.asStateFlow()

    /** The page that was open last time, reopened at start if it still exists. */
    val lastOpenedPageId: StateFlow<PageId?> = mutableLastOpenedPageId.asStateFlow()

    override fun setPageExpanded(pageId: PageId, expanded: Boolean) {
        // The stored set, not the in-memory one: other web tabs share it (docs/operations.md §5.4), and writing this
        // tab's older copy back would undo their changes.
        val stored = decodePageIds(storage.read(LocalSettingKeys.EXPANDED_PAGES)).toSet()
        val after = if (expanded) stored + pageId else stored - pageId
        if (after != stored) storage.write(LocalSettingKeys.EXPANDED_PAGES, encodePageIds(after))
        mutableExpandedPageIds.value = after
    }

    override fun setRailExpanded(expanded: Boolean) {
        if (mutableRailExpanded.value == expanded) return
        mutableRailExpanded.value = expanded
        storage.write(LocalSettingKeys.RAIL_EXPANDED, expanded.toString())
    }

    override fun setRailWidthDp(widthDp: Float) {
        val clamped = SidebarMetrics.clampRailWidthDp(widthDp)
        if (mutableRailWidthDp.value == clamped) return
        mutableRailWidthDp.value = clamped
        storage.write(LocalSettingKeys.RAIL_WIDTH_DP, clamped.toString())
    }

    fun setLastOpenedPageId(pageId: PageId?) {
        if (mutableLastOpenedPageId.value == pageId) return
        mutableLastOpenedPageId.value = pageId
        storage.write(LocalSettingKeys.LAST_OPENED_PAGE, pageId?.value)
    }
}

/**
 * TEMPORARY: pinned pages are a local list per device until pinning becomes a synced operation (it needs a
 * new operation kind, docs/ui-sidebar.md "State"). Ids of pages that no longer exist are kept but ignored
 * by the sidebar, so a page that comes back from the trash is pinned again.
 */
class LocalPinnedPages(private val storage: KeyValueStorage) {
    private val mutablePinnedPageIds = MutableStateFlow(decodePageIds(storage.read(LocalSettingKeys.PINNED_PAGES)).distinct())

    val pinnedPageIds: StateFlow<List<PageId>> = mutablePinnedPageIds.asStateFlow()

    fun setPinned(pageId: PageId, pinned: Boolean) {
        // The stored list, not the in-memory one: other web tabs share it (docs/operations.md §5.4).
        val stored = decodePageIds(storage.read(LocalSettingKeys.PINNED_PAGES)).distinct()
        val after = when {
            pinned && pageId !in stored -> stored + pageId
            !pinned -> stored - pageId
            else -> stored
        }
        if (after != stored) storage.write(LocalSettingKeys.PINNED_PAGES, encodePageIds(after))
        mutablePinnedPageIds.value = after
    }
}
