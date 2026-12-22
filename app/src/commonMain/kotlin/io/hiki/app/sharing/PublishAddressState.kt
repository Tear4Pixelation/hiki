package io.hiki.app.sharing

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.hiki.app.publish.AddressPathPattern
import io.hiki.app.publish.PageAddress
import io.hiki.app.publish.PathClash
import io.hiki.app.publish.PublishBackend
import io.hiki.app.publish.SitePages
import io.hiki.app.publish.addressFromTitle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/*
 * Page addresses (docs/publish.md §11.2, reference Protiki/publish/publish-addresses.html): one site's pages and the
 * page whose address is being edited, shared by the Publish tab (only the current page's address) and Workspace
 * settings → Public site → a site (all of them). Texts use `backticks` for addresses (set in the monospace face) and
 * **stars** for bold, as the reference's `mono()` and `<b>`.
 */

/**
 * The pages of one site and the page address being edited. An edit takes effect at once on a published site; its old
 * address forwards (§11.8.8). Clearing the field, or typing the title's own address, follows the title again.
 */
class PageAddressEditor(
    private val backend: PublishBackend,
    private val scope: CoroutineScope,
    private val showSnackbar: suspend (String) -> Unit,
) {
    var pages: SitePages? by mutableStateOf(null)
        private set

    /** The page whose address field is open. */
    var editingPageId: String? by mutableStateOf(null)
        private set

    /** The field's text (lower case, trimmed). */
    var text: String by mutableStateOf("")
        private set

    /** The server's refusal of the last save (`pageAddressTaken`, `siteClash`, `invalid`). */
    var refusal: String? by mutableStateOf(null)
        private set

    var saving: Boolean by mutableStateOf(false)
        private set

    /**
     * Told of every saved address with the site's address it was saved under ([save]'s `siteBase`), so whatever shows
     * this page's URL elsewhere (the Publish tab's "Published with" card) follows the server's answer at once.
     */
    var onSaved: (page: PageAddress, siteBase: String) -> Unit = { _, _ -> }

    /** Loads [publicationId]'s pages (null clears them). */
    suspend fun load(publicationId: String?) {
        if (publicationId == null) {
            pages = null
            return
        }
        backend.sitePages(publicationId).valueOrNull()?.let { pages = it }
    }

    fun clear() {
        pages = null
        editingPageId = null
    }

    fun pageOf(pageId: String): PageAddress? = pages?.pages?.firstOrNull { it.pageId == pageId }

    /** The pages below the top page. */
    val subpageCount: Int get() = pages?.pages?.count { it.parentPageId != null } ?: 0

    fun startEdit(page: PageAddress) {
        if (pages?.editable != true || page.parentPageId == null) return
        editingPageId = page.pageId
        text = page.path
        refusal = null
    }

    fun updateText(typed: String) {
        text = typed.trim().lowercase()
        refusal = null
    }

    fun cancelEdit() {
        editingPageId = null
        refusal = null
    }

    /** The field's error, or null (empty is fine: it follows the title again). */
    fun error(page: PageAddress): String? {
        if (text.isEmpty()) return null
        if (!AddressPathPattern.matches(text)) return "Use a–z, 0–9 and hyphens"
        val twin = pages?.pages?.firstOrNull { it.pageId != page.pageId && it.parentPageId != null && it.path == text }
        if (twin != null) return "`$text` is already the address of the page ${twin.title}"
        return when (refusal) {
            "pageAddressTaken" -> "`$text` is already the address of another page here"
            "siteClash" -> "`$text` is already the address of another site"
            "invalid" -> "Use a–z, 0–9 and hyphens"
            null -> null
            else -> publishRefusalText(refusal)
        }
    }

    /**
     * Done (or Enter): saves the address. [siteBase] is where the site is (`docs.onticlabs.io/one/`), [published]
     * whether readers see it: then the old address forwards and a snackbar says so.
     */
    fun save(siteBase: String, published: Boolean) {
        val pageId = editingPageId ?: return
        val site = pages ?: return
        val page = pageOf(pageId) ?: return
        if (error(page) != null || saving) return
        val wanted = text.takeIf { it.isNotEmpty() && it != addressFromTitle(page.title) }
        if (wanted == page.path.takeIf { page.pinned } || (wanted == null && !page.pinned)) {
            editingPageId = null
            return
        }
        saving = true
        scope.launch {
            val call = backend.setPageAddress(site.publicationId, pageId, wanted)
            saving = false
            when (call) {
                is ShareCall.Ok -> {
                    val updated = call.value
                    pages = site.copy(pages = site.pages.map { if (it.pageId == pageId) updated else it })
                    editingPageId = null
                    onSaved(updated, siteBase)
                    if (published && updated.path != page.path) showSnackbar("$siteBase${page.path} now forwards to /${updated.path}")
                }
                is ShareCall.Refused -> refusal = call.reason ?: call.error
                else -> showSnackbar(call.failureText() ?: "")
            }
        }
    }
}

/**
 * The site path's clash, worded as the reference does; [defaultBase] is `hronopik.de/p/`. An empty title is one the
 * caller may not see: the text then names no site or page.
 */
fun pathClashText(clash: PathClash, path: String, defaultBase: String): String = when (clash) {
    is PathClash.Site -> "`${clash.path}` is already the address of " + titled("the site", clash.siteTitle, "another site")
    is PathClash.Overlap -> "`${clash.path}` overlaps " + titled("the site", clash.siteTitle, "another site") + " at `${clash.sitePath}`"
    is PathClash.Page -> "`${clash.word}` is already the address of " + titled("the page", clash.pageTitle, "another page") +
        (if (clash.siteTitle.isEmpty()) "" else " (${clash.siteTitle})")
    is PathClash.BareHost -> titled("The site", clash.siteTitle, "Another site") + " already opens at `${clash.host}/`"
    PathClash.Taken -> "$defaultBase`$path` is taken"
    PathClash.Reserved -> "$defaultBase`$path` was unpublished recently and isn't free yet"
    PathClash.Invalid -> "Use a–z, 0–9 and hyphens"
    PathClash.NotGranted -> "This address isn't granted to this workspace any more"
}

/** "the site Labs", or [unnamed] when the title is hidden from the caller. */
private fun titled(kind: String, title: String, unnamed: String): String = if (title.isEmpty()) unnamed else "$kind $title"
