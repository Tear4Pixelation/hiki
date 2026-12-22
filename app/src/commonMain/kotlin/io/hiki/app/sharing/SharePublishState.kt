package io.hiki.app.sharing

import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.hiki.app.publish.ChangeKind
import io.hiki.app.publish.PageChange
import io.hiki.app.publish.PageDiff
import io.hiki.app.publish.PublishAvailability
import io.hiki.app.publish.PublishBackend
import io.hiki.app.publish.PublishPreflight
import io.hiki.app.publish.PublishRequest
import io.hiki.app.publish.PublishRole
import io.hiki.app.publish.PublishScope
import io.hiki.app.publish.PublishTab
import io.hiki.app.publish.PublishedVersion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/*
 * The Publish tab of the share dialog (hiki/docs/publish.md §1, reference Protiki/publish/publish.html): its load, the
 * published state, the publish form (scope, version label, address, What's new, switches, Before you publish), the
 * Changes | Versions side, the versions menu and the confirmations. Everything goes through [PublishBackend] with the
 * snackbars the reference shows. No Compose UI here, so jvmTest drives it directly.
 */

/** The Publish tab's load. */
sealed interface PublishLoad {
    data object Loading : PublishLoad
    data class Loaded(val tab: PublishTab) : PublishLoad
    data class Failed(val message: String) : PublishLoad
}

/** The left zone shows the site's state or the publish form. */
enum class PublishMode { Status, Form }

/** The right zone of a site with versions: the changes since the latest version, or the versions. */
enum class PublishSide { Changes, Versions }

/** The small dialogs of the Publish tab. */
sealed interface PublishDialog {
    data object Unpublish : PublishDialog

    /** Make [version] live again (rollback). */
    data class MakeLive(val version: PublishedVersion) : PublishDialog

    /** One page's changes since the latest version; [diff] null while loading. */
    data class Diff(val change: PageChange, val diff: PageDiff?) : PublishDialog

    /** "Links to unpublished pages" of the checks. */
    data class Links(val preflight: PublishPreflight) : PublishDialog

    /** The published site's name and language, changed for the next update. */
    data class EditSite(val site: SiteDraft) : PublishDialog

    /**
     * Before publishing (docs/embeds.md §6.3, decided): the site embeds pages that aren't part of it; **Look at them
     * first** cancels, **Publish anyway** publishes and those embeds read "Not published".
     */
    data class UnpublishedEmbeds(val sources: List<io.hiki.app.publish.UnpublishedEmbedSource>) : PublishDialog
}

/** A site's name (its only branding) and language (BCP-47), as edited. */
class SiteDraft(name: String, language: String) {
    var name: String by mutableStateOf(name)
    var language: String by mutableStateOf(language)

    /** The name was typed by hand: changing "What to publish" no longer replaces it with its suggestion. */
    var nameEdited: Boolean by mutableStateOf(false)

    /** The language menu is open. */
    var languageMenu: Boolean by mutableStateOf(false)
}

/** The site languages offered (BCP-47 code, name); a site keeps a language that isn't listed. */
val PublishLanguages: List<Pair<String, String>> = listOf(
    "en" to "English",
    "de" to "German",
    "fr" to "French",
    "es" to "Spanish",
    "it" to "Italian",
    "nl" to "Dutch",
    "pt" to "Portuguese",
    "pl" to "Polish",
    "cs" to "Czech",
    "sl" to "Slovenian",
    "hr" to "Croatian",
    "sv" to "Swedish",
    "da" to "Danish",
    "fi" to "Finnish",
    "nb" to "Norwegian",
    "ja" to "Japanese",
    "zh" to "Chinese",
    "ko" to "Korean",
)

/** "German" for `de` (and for `de-AT`, the base language); an unlisted code as itself. */
fun languageName(code: String): String =
    PublishLanguages.firstOrNull { it.first.equals(code, ignoreCase = true) }?.second
        ?: PublishLanguages.firstOrNull { it.first.equals(code.substringBefore('-'), ignoreCase = true) }?.let { "${it.second} ($code)" }
        ?: code

/** The longest site name. */
const val MAX_SITE_NAME: Int = 80

/** The site name's error: empty or too long; null when fine. */
fun siteNameError(name: String): String? = when {
    name.isBlank() -> "Enter a site name"
    name.trim().length > MAX_SITE_NAME -> "Use at most $MAX_SITE_NAME characters"
    else -> null
}

/** The publish form's draft (§1: scope, label, address, What's new, Site, Readers see). */
class PublishDraft(scope: PublishScope, label: String, slug: String, propertiesShown: Boolean, listed: Boolean, siteName: String, language: String) {
    /** The site's name and language (the "Site" group). */
    val site = SiteDraft(siteName, language)
    var scope: PublishScope by mutableStateOf(scope)
    var label: String by mutableStateOf(label)
    var note: String by mutableStateOf("")
    var slug: String by mutableStateOf(slug)

    /** The address field is open (the row's Change). */
    var slugEditing: Boolean by mutableStateOf(false)
    var propertiesShown: Boolean by mutableStateOf(propertiesShown)
    var listed: Boolean by mutableStateOf(listed)

    /** The server's answer for [slug] (null: not checked yet or fine). */
    var slugRefusal: String? by mutableStateOf(null)

    /**
     * Custom addresses (§11.5), when the workspace has one: the address chosen (null: `/p/`); [slug] is then the site
     * path below it, which may be empty on a custom address.
     */
    var addressId: String? by mutableStateOf(null)

    /**
     * The path was typed by hand: switching address or "What to publish" keeps it (otherwise a custom address starts at
     * its bare host, and `/p/` follows the scope's suggestion).
     */
    var pathEdited: Boolean by mutableStateOf(false)

    /** The server's clash for the path on the chosen address (null: free or not checked yet). */
    var pathClash: io.hiki.app.publish.PathClash? by mutableStateOf(null)

    /** The Address dropdown is open. */
    var addressMenu: Boolean by mutableStateOf(false)
}

/** The longest version label (the reference: "Use at most 24 characters"). */
const val MAX_VERSION_LABEL: Int = 24

/**
 * The Publish tab's state for [pageId] on [backend]; [host] shows snackbars and copies. Create it with the share dialog
 * and call [load] when the tab is first shown.
 */
class SharePublishState(
    val backend: PublishBackend,
    val pageId: String,
    val pageTitle: String,
    private val host: ShareDialogHost,
    private val scope: CoroutineScope,
    private val now: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() },
    /** The wait after typing before the address is checked. */
    private val slugCheckDelayMillis: Long = 300,
    /** The workspace's name (from the share dialog's answer), for a whole-workspace site's suggested name and path. */
    private val workspaceName: () -> String? = { null },
) {
    var load: PublishLoad by mutableStateOf(PublishLoad.Loading)
        private set
    var mode: PublishMode by mutableStateOf(PublishMode.Status)
        private set

    /** Which way the form slid last (shared axis X): true into the form, false back. */
    var formForward: Boolean by mutableStateOf(true)
        private set
    var draft: PublishDraft? by mutableStateOf(null)
        private set
    var side: PublishSide by mutableStateOf(PublishSide.Changes)
    var dialog: PublishDialog? by mutableStateOf(null)

    /** The version whose menu is open. */
    var versionMenu: String? by mutableStateOf(null)

    /** "Before you publish" for the draft's scope (null while loading). */
    var preflight: PublishPreflight? by mutableStateOf(null)
        private set

    /** While a publish is being sent (the button can't be pressed twice). */
    var publishing: Boolean by mutableStateOf(false)
        private set

    /** On a published site, the Properties switch outside the form: the value the next update takes. */
    var pendingProperties: Boolean? by mutableStateOf(null)
        private set

    val leftScroll = ScrollState(0)
    val sideScroll = ScrollState(0)
    private var started = false
    private var slugJob: Job? = null
    private var preflightJob: Job? = null

    val tab: PublishTab? get() = (load as? PublishLoad.Loaded)?.tab

    /** Publishing is allowed here (server, organization and workspace) and the caller has Full. */
    val canPublish: Boolean get() = tab?.let { it.availability == PublishAvailability.Available && it.role != PublishRole.ReadOnly } == true

    /**
     * The caller has Full, whatever "Allow publishing" says: taking things down (Unpublish, Delete version, listing
     * off) is always possible; only publishing, rollback and listing on need [canPublish].
     */
    val canManage: Boolean get() = tab?.let { it.role != PublishRole.ReadOnly } == true
    val published: Boolean get() = tab?.publication?.liveVersionId != null
    val liveVersion: PublishedVersion? get() = tab?.let { loaded -> loaded.versions.firstOrNull { it.id == loaded.publication?.liveVersionId } }
    val latestVersion: PublishedVersion? get() = tab?.versions?.firstOrNull()

    /** Changed blocks since the latest version. */
    val changeCount: Int get() = tab?.changes?.sumOf { it.changeCount } ?: 0

    /** The scopes offered: this page, with subpages, and the workspace for Admins. */
    val scopes: List<PublishScope> get() = PublishScope.entries.filter { tab?.scopePageCounts?.containsKey(it) == true }

    /** Loads the tab once (the share dialog calls it when the tab is first shown); [reload] after changes. */
    fun ensureLoaded() {
        if (started) return
        started = true
        scope.launch { reload() }
    }

    suspend fun reload() {
        val call = backend.publishTab(pageId)
        if (call is ShareCall.Ok) {
            // The addresses and this page's address come with the tab, so no row appears late (§11.5).
            addresses = backend.addresses().valueOrNull()
            pageAddresses.load(call.value.publication?.id ?: call.value.coveredBy?.publicationId)
            // Where the covering site is, from this page's address and its path as loaded together (a later edit of the
            // path changes the page's address, not the site's).
            coveredSiteBase = call.value.takeIf { it.publication == null }?.coveredBy?.pageAddress?.let { address ->
                coveringSiteBase(address, pageAddresses.pageOf(pageId)?.path.orEmpty())
            }
        }
        load = when (call) {
            is ShareCall.Ok -> {
                if (side == PublishSide.Changes && call.value.changes.isEmpty() && call.value.versions.isNotEmpty() && load is PublishLoad.Loading) side = PublishSide.Versions
                PublishLoad.Loaded(call.value)
            }
            else -> if (load is PublishLoad.Loaded && call is ShareCall.Offline) load else PublishLoad.Failed(call.failureText() ?: "")
        }
        // Never published: the tab opens on the form itself (it has no Back; the reference's first publish).
        if (firstPublish && draft == null && canPublish) startForm()
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Custom addresses and page addresses (§11)

    /** The workspace's granted addresses and the one last used (null until loaded, or where the server has none). */
    var addresses: io.hiki.app.publish.WorkspaceAddresses? by mutableStateOf(null)
        private set

    /** This page's site's pages and the page address being edited. */
    val pageAddresses = PageAddressEditor(backend, scope) { message -> host.showSnackbar(message) }.also { editor ->
        editor.onSaved = { saved, siteBase -> followSavedAddress(saved, siteBase) }
    }

    /** The site covering this page (no scheme, `wiki.onticlabs.io/`), while this page is part of another page's site. */
    private var coveredSiteBase: String? = null

    /**
     * This page's address was saved: the "Published with" card's "readers find it at" follows the server's answer at
     * once (the address changes on the live site straight away, §11.8.8), without waiting for a reload.
     */
    private fun followSavedAddress(saved: io.hiki.app.publish.PageAddress, siteBase: String) {
        if (saved.pageId != pageId) return
        val loaded = tab ?: return
        val covering = loaded.coveredBy ?: return
        val shown = covering.pageAddress ?: return
        if (loaded.publication != null || covering.publicationId != pageAddresses.pages?.publicationId) return
        val scheme = shown.substringBefore("://", "https")
        load = PublishLoad.Loaded(loaded.copy(coveredBy = covering.copy(pageAddress = "$scheme://$siteBase${saved.path}")))
    }

    /** The workspace has a granted address: the form shows Address and Path instead of the `/p/` row (§11.5). */
    val choosesAddress: Boolean get() = addresses?.granted?.isNotEmpty() == true

    /** This page's address is shown: an address is granted, or page addresses can be edited here (also on `/p/`). */
    val pageAddressesShown: Boolean get() = pageAddresses.pages != null && (choosesAddress || pageAddresses.pages?.editable == true)

    /** `docs.onticlabs.io`, or the default address's host for null. */
    fun hostOf(addressId: String?): String = addressId?.let { id -> addresses?.granted?.firstOrNull { it.id == id }?.host } ?: tab?.host.orEmpty()

    /** `docs.onticlabs.io/`, `hronopik.de/p/`: what the path field continues. */
    fun prefixOf(addressId: String?): String = if (addressId == null) io.hiki.app.publish.defaultAddressLabel(tab?.host.orEmpty()) else "${reachedHostOf(addressId)}/"

    /** The site's address without the scheme for [addressId] and [path]. */
    fun siteBase(addressId: String?, path: String): String =
        io.hiki.app.publish.siteBaseOf(if (addressId == null) hostOf(null) else reachedHostOf(addressId), addressId, path)

    /** A custom address as readers reach it: its host, with the port on a private http development server (§11.11). */
    private fun reachedHostOf(addressId: String): String = io.hiki.app.publish.customHostBase(hostOf(addressId), tab?.publicOrigin.orEmpty())

    /** Where the site is now (the form's choice while it's open). */
    val currentSiteBase: String
        get() {
            val form = draft
            if (form != null && choosesAddress) return siteBase(form.addressId, form.slug)
            val publication = tab?.publication
            if (publication != null) return siteBase(publication.addressId, publication.slug)
            coveredSiteBase?.let { return it }
            return siteBase(null, form?.slug ?: tab?.suggestedSlug.orEmpty())
        }

    /** The scheme of [currentSiteBase]: https on a custom address, the server's own on `/p/` (§11.11). */
    val currentSiteScheme: String
        get() {
            val form = draft
            if (form != null && choosesAddress) return schemeOf(form.addressId)
            val publication = tab?.publication
            if (publication != null) return schemeOf(publication.addressId)
            tab?.coveredBy?.pageAddress?.let { address -> return address.substringBefore("://", "https") }
            return schemeOf(null)
        }

    /**
     * On `/p/` ([addressId] null) the server's own scheme (`http` on a test server); on a custom address https, or http
     * behind a private http development origin.
     */
    fun schemeOf(addressId: String?): String =
        if (addressId == null) tab?.defaultScheme ?: "https" else io.hiki.app.publish.customScheme(hostOf(addressId), tab?.publicOrigin.orEmpty())

    /** The site's full URL for [addressId] and [path]: `https://docs.onticlabs.io/one/`, `http://localhost:18760/p/docs/`. */
    fun siteUrl(addressId: String?, path: String): String = "${schemeOf(addressId)}://${siteBase(addressId, path)}"

    /** The address the form starts on when nothing places it (§11.8.6): the one last used here, if still granted. */
    private val lastUsedAddressId: String? get() = addresses?.lastUsedAddressId?.takeIf { id -> addresses?.granted?.any { it.id == id } == true }

    /** The picker's line under an address: "The default address", "Nothing published here yet", "Sites at /, /sdk". */
    fun addressDescription(addressId: String?): String {
        if (addressId == null) return "The default address"
        val ownId = tab?.publication?.id
        val paths = addresses?.sites.orEmpty().filter { it.addressId == addressId && it.publicationId != ownId }.map { "/" + it.path }
        return if (paths.isEmpty()) "Nothing published here yet" else "Sites at ${paths.joinToString(", ")}"
    }

    /**
     * The form's history line under the Address row of a site not published yet: "Last used in Ontic Labs" while the
     * chosen address is the custom one last used in this workspace; null otherwise. It speaks of the chosen address only
     * (2026-12-22: no line about the workspace's other addresses under `/p/`).
     */
    fun lastUsedNote(form: PublishDraft, workspaceName: String?): String? {
        val chosen = form.addressId ?: return null
        if (published || chosen != lastUsedAddressId) return null
        return "Last used in ${workspaceName ?: "this workspace"}"
    }

    /** The form's starting address and path (§11.5): an offline site's lost address, the site's own, or the last used one. */
    private fun placeOnAddress(form: PublishDraft) {
        val publication = tab?.publication
        val offline = publication?.offline
        val granted = addresses?.granted.orEmpty()
        when {
            offline != null && granted.any { it.id == offline.addressId } -> {
                form.addressId = offline.addressId
                form.slug = offline.path
            }
            publication != null && offline == null -> {
                form.addressId = publication.addressId
                form.slug = publication.slug
                return
            }
            publication == null && lastUsedAddressId != null -> {
                // A new site starts at the bare host of the address last used here, when that's free.
                form.addressId = lastUsedAddressId
                form.slug = ""
            }
            else -> return
        }
        checkPath(form, adjust = true)
    }

    /** Picks an address in the dropdown: a typed path stays; otherwise a custom address starts at its bare host. */
    fun pickAddress(addressId: String?) {
        val form = draft ?: return
        form.addressMenu = false
        if (form.addressId == addressId) return
        form.addressId = addressId
        form.pathClash = null
        if (!form.pathEdited) {
            val publication = tab?.publication
            form.slug = when {
                addressId != null -> ""
                publication != null && publication.addressId == null && publication.slug.isNotEmpty() -> publication.slug
                else -> suggestedPath(form.scope)
            }
        }
        checkPath(form, adjust = !form.pathEdited)
    }

    /** The Path field. */
    fun setPath(value: String) {
        val form = draft ?: return
        form.slug = value.trim().lowercase()
        form.pathEdited = true
        form.pathClash = null
        checkPath(form, adjust = false, delayMillis = slugCheckDelayMillis)
    }

    /**
     * Asks the server whether the path is free on the chosen address. With [adjust] (a path Hiki chose), a taken bare
     * host falls back to the title's address, and a taken one of those to `-2`, as the reference does.
     */
    private fun checkPath(form: PublishDraft, adjust: Boolean, delayMillis: Long = 0) {
        slugJob?.cancel()
        val addressId = form.addressId
        val path = form.slug
        if (path.isNotEmpty() && !io.hiki.app.publish.AddressPathPattern.matches(path)) return
        if (path.isEmpty() && addressId == null) return
        val publicationId = tab?.publication?.id
        slugJob = scope.launch {
            if (delayMillis > 0) delay(delayMillis)
            var clash = backend.checkSitePath(addressId, path, publicationId).valueOrNull()?.clash
            if (adjust && clash != null && form.addressId == addressId && form.slug == path) {
                val titled = suggestedPath(form.scope).ifEmpty { null } ?: "site"
                for (candidate in listOf(titled, "$titled-2")) {
                    val answer = backend.checkSitePath(addressId, candidate, publicationId).valueOrNull()?.clash
                    form.slug = candidate
                    clash = answer
                    if (answer == null) break
                }
            }
            if (form.addressId == addressId && (form.slug == path || adjust)) form.pathClash = clash
        }
    }

    /** The Path field's error: empty on `/p/`, bad words, or the clash the server named. */
    fun pathError(form: PublishDraft): String? {
        val path = form.slug
        val defaultBase = prefixOf(null)
        return when {
            path.isEmpty() && form.addressId == null -> "Enter a path: on $defaultBase every site has one"
            path.isNotEmpty() && !io.hiki.app.publish.AddressPathPattern.matches(path) -> "Use a–z, 0–9 and hyphens"
            else -> form.pathClash?.let { pathClashText(it, path, defaultBase) }
        }
    }

    /** The site moves: it's published and the form chose another address or path (the old one forwards). */
    fun siteMoves(form: PublishDraft): Boolean {
        val publication = tab?.publication ?: return false
        return published && (form.addressId != publication.addressId || form.slug != publication.slug)
    }

    /**
     * What forwards when the update moves the site, as the server does it: the old site address answers 301 to the new
     * one, and so do its pages' addresses below a path (`/p/docs/intro`, `docs.onticlabs.io/one/intro`). Moving away from
     * a bare host forwards only the host itself (`wiki.onticlabs.io/`), so its pages' old addresses stop working.
     */
    fun siteMovesNote(form: PublishDraft): String? {
        val publication = tab?.publication ?: return null
        if (!siteMoves(form)) return null
        val oldUrl = siteUrl(publication.addressId, publication.slug)
        return if (publication.addressId != null && publication.slug.isEmpty()) {
            "The old address `$oldUrl` forwards to the new one. Its pages’ old addresses stop working."
        } else {
            "The old address `$oldUrl` and its pages forward to the new one."
        }
    }

    /** The published site's Address row offers Change: whoever may publish an update may move the site with it. */
    val canChangeAddress: Boolean get() = canPublish && published && tab?.publication?.offline == null

    /**
     * The Address row's Change on a published site: the update form opens with the address dropdown and Path field
     * right under "What to publish" (on `/p/` only, its address field open), and the move applies with Publish update.
     */
    fun changeAddress() {
        if (!canChangeAddress) return
        startForm()
        val form = draft ?: return
        if (!choosesAddress) form.slugEditing = true
    }

    /** "Publish the whole workspace" from Workspace settings (§11.4): the form starts on that scope. */
    var startScope: PublishScope? = null

    /** Nothing published from this page yet, no site covers it, and no versions: the form is the whole tab. */
    val firstPublish: Boolean get() = tab?.let { it.publication == null && it.versions.isEmpty() && it.coveredBy == null } == true

    // -----------------------------------------------------------------------------------------------------------------
    // The form

    /** Publish (first time), Publish update or Publish again: opens the form with the next number filled in. */
    fun startForm() {
        val loaded = tab ?: return
        if (!canPublish) return
        val publication = loaded.publication
        val startingScope = publication?.scope ?: startScope?.takeIf { it in scopes } ?: if (PublishScope.PageAndSubpages in scopes) PublishScope.PageAndSubpages else PublishScope.Page
        val form = PublishDraft(
            scope = startingScope,
            label = loaded.suggestedLabel,
            slug = publication?.slug ?: suggestedPath(startingScope),
            propertiesShown = pendingProperties ?: publication?.propertiesShown ?: false,
            listed = publication?.listed ?: false,
            siteName = if (publication == null && pendingSiteName == null) suggestedSiteName(startingScope) else siteName,
            language = siteLanguage,
        )
        draft = form
        if (choosesAddress) placeOnAddress(form)
        formForward = true
        mode = PublishMode.Form
        refreshPreflight()
    }

    /** Back or Cancel: the draft is dropped. */
    fun cancelForm() {
        if (firstPublish) return
        formForward = false
        mode = PublishMode.Status
        draft = null
        slugJob?.cancel()
        pageAddresses.cancelEdit()
    }

    /** "n more published pages": Workspace settings → Sharing → Public site at this site, where all its pages are. */
    fun openAllPageAddresses() {
        val publicationId = pageAddresses.pages?.publicationId ?: return
        host.openPublicSite(publicationId)
    }

    /** The row "n more published pages" leads somewhere (the app opens Workspace settings from the dialog). */
    val opensAllPageAddresses: Boolean get() = host.opensPublicSite

    fun setScope(value: PublishScope) {
        val form = draft ?: return
        if (form.scope == value) return
        form.scope = value
        // A site not published yet: what Hiki suggested follows "What to publish" (the page's title, or the
        // workspace's name); what was typed by hand stays.
        if (tab?.publication == null) {
            if (!form.site.nameEdited) form.site.name = suggestedSiteName(value)
            if (!form.pathEdited) {
                form.pathClash = null
                form.slugRefusal = null
                if (choosesAddress) {
                    // A custom address tries its bare host first; checkPath falls back to the scope's path.
                    form.slug = if (form.addressId != null) "" else suggestedPath(value)
                    checkPath(form, adjust = true)
                } else {
                    form.slug = suggestedPath(value)
                    checkSlug(form, delayMillis = 0)
                }
            }
        }
        refreshPreflight()
    }

    /** The path field's label: it's the site's path, after the address it continues (`Site path: wiki.localhost/`). */
    fun sitePathLabel(form: PublishDraft): String = "Site path: ${prefixOf(form.addressId)}"

    /** Under the path field: every page goes below it; the whole workspace's site is named by the workspace. */
    fun sitePathNote(form: PublishDraft): String =
        if (form.scope == PublishScope.Workspace) "Every page of the ${knownWorkspaceName ?: "workspace"} site goes below it."
        else "Every page of the site goes below it."

    /** Readers open the site's address; its pages sit below it (`backticks`: the code face, `**`: bold). */
    fun readersLine(form: PublishDraft): String {
        val url = siteUrl(form.addressId, form.slug)
        return "Readers open **`$url`** · pages at `$url<page>`"
    }

    /** The workspace's name, when known and not blank. */
    private val knownWorkspaceName: String? get() = workspaceName()?.trim()?.ifEmpty { null }

    /** The path Hiki suggests for [scope] on `/p/`: from the page's title, or from the workspace's name for the whole workspace. */
    fun suggestedPath(scope: PublishScope): String {
        val name = knownWorkspaceName
        return if (scope == PublishScope.Workspace && name != null) io.hiki.core.publish.SiteSlugs.suggestSiteSlug(name) else tab?.suggestedSlug.orEmpty()
    }

    /** The site name Hiki suggests for [scope]: the page's title, or the workspace's name for the whole workspace. */
    fun suggestedSiteName(scope: PublishScope): String {
        val name = knownWorkspaceName
        return if (scope == PublishScope.Workspace && name != null) name else tab?.suggestedSiteName ?: pageTitle
    }

    private fun refreshPreflight() {
        val form = draft ?: return
        preflightJob?.cancel()
        preflight = null
        preflightJob = scope.launch {
            preflight = backend.preflight(pageId, form.scope).valueOrNull()
        }
    }

    /** The label's error: a version with that label exists, or it's too long; null when fine (empty is fine). */
    fun labelError(label: String): String? {
        val trimmed = label.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.length > MAX_VERSION_LABEL) return "Use at most $MAX_VERSION_LABEL characters"
        if (tab?.versions.orEmpty().any { it.label.equals(trimmed, ignoreCase = true) }) return "$trimmed is already a version"
        return null
    }

    /** The address's error, from the local rules first, then the server's check. */
    fun slugError(form: PublishDraft): String? {
        val slug = form.slug
        val hostName = tab?.host ?: ""
        return when {
            slug.isEmpty() -> "Enter an address"
            !SlugPattern.matches(slug) -> "Use a–z, 0–9 and hyphens"
            form.slugRefusal == "taken" -> "$hostName/p/$slug is taken"
            form.slugRefusal == "reserved" -> "$hostName/p/$slug was unpublished recently and isn't free yet"
            form.slugRefusal == "invalid" -> "Use a–z, 0–9 and hyphens"
            else -> null
        }
    }

    fun setLabel(value: String) {
        draft?.label = value
    }

    /** The `/p/` address field, typed by hand: it no longer follows "What to publish". */
    fun setSlug(value: String) {
        val form = draft ?: return
        form.slug = value
        form.pathEdited = true
        form.slugRefusal = null
        checkSlug(form, slugCheckDelayMillis)
    }

    /** Asks the server whether the form's `/p/` address is free (after [delayMillis]). */
    private fun checkSlug(form: PublishDraft, delayMillis: Long) {
        val value = form.slug
        slugJob?.cancel()
        if (value.isEmpty() || !SlugPattern.matches(value)) return
        val publicationId = tab?.publication?.id
        slugJob = scope.launch {
            if (delayMillis > 0) delay(delayMillis)
            val check = backend.checkSlug(value, publicationId).valueOrNull() ?: return@launch
            if (form.slug == value) form.slugRefusal = if (check.ok) null else (check.reason ?: "invalid")
        }
    }

    /** The address row's Change / the field's Done (Done only when the address is fine). */
    fun toggleSlugEditing() {
        val form = draft ?: return
        if (form.slugEditing && slugError(form) != null) return
        form.slugEditing = !form.slugEditing
    }

    /** The form's Publish is refused: a bad label, or a bad address while its field is open or after a server refusal. */
    val formInvalid: Boolean
        get() {
            val form = draft ?: return true
            val addressError = if (choosesAddress) pathError(form) else slugError(form)
            return labelError(form.label) != null || addressError != null || siteNameError(form.site.name) != null || pageAddresses.editingPageId != null
        }

    /** On a published site, the name and language the next update takes (the Site row's edit). */
    var pendingSiteName: String? by mutableStateOf(null)
        private set
    var pendingLanguage: String? by mutableStateOf(null)
        private set

    /** The site name shown outside the form: pending, the site's, or the suggested one. */
    val siteName: String get() = pendingSiteName ?: tab?.publication?.siteName ?: tab?.suggestedSiteName ?: pageTitle

    /** The site language (BCP-47) shown outside the form; the publisher's app language by default. */
    val siteLanguage: String get() = pendingLanguage ?: tab?.publication?.language ?: tab?.defaultLanguage ?: "en"

    /** The name or language waits for the next update. */
    val sitePending: Boolean
        get() {
            val publication = tab?.publication ?: return false
            return (pendingSiteName != null && pendingSiteName != publication.siteName) || (pendingLanguage != null && pendingLanguage != publication.language)
        }

    /** The published state's Site row: edit the name and language for the next update. */
    fun editSite() {
        if (!canPublish) return
        dialog = PublishDialog.EditSite(SiteDraft(siteName, siteLanguage))
    }

    /** Save of the site dialog (refused while the name is invalid). */
    fun saveSite(site: SiteDraft) {
        if (siteNameError(site.name) != null) return
        dialog = null
        val name = site.name.trim()
        if (name == siteName && site.language == siteLanguage) return
        pendingSiteName = name
        pendingLanguage = site.language
        scope.launch { host.showSnackbar(if (published) "The site name and language change with the next update" else "The site name and language change when you publish again") }
    }

    /** The embeds dialog's Publish anyway: publishes; the embeds of unpublished pages read "Not published". */
    fun publishAnyway() {
        dialog = null
        publish(embedsConfirmed = true)
    }

    /** The embeds dialog's row: opens that page in the app (the publish form stays as it was). */
    fun openEmbeddedPage(source: io.hiki.app.publish.UnpublishedEmbedSource) {
        if (source.title == null) return
        host.openPage(source.pageId)
    }

    /**
     * Publish v2.4 (the form's foot). When the site embeds pages that aren't part of it, the "Some embedded pages aren't
     * published" dialog asks first (every publish, docs/embeds.md §6.3); [embedsConfirmed]: its Publish anyway.
     */
    fun publish(embedsConfirmed: Boolean = false) {
        val loaded = tab ?: return
        val form = draft ?: return
        if (formInvalid || publishing) return
        if (!embedsConfirmed) {
            val known = preflight
            if (known == null) {
                // "Before you publish" is still loading: ask for it now (it says whether embeds need the dialog).
                publishing = true
                scope.launch {
                    val checked = (backend.preflight(pageId, form.scope) as? ShareCall.Ok)?.value
                    publishing = false
                    val sources = checked?.unpublishedEmbeds.orEmpty()
                    if (sources.isNotEmpty()) dialog = PublishDialog.UnpublishedEmbeds(sources) else publish(embedsConfirmed = true)
                }
                return
            }
            if (known.unpublishedEmbeds.isNotEmpty()) {
                dialog = PublishDialog.UnpublishedEmbeds(known.unpublishedEmbeds)
                return
            }
        }
        val publication = loaded.publication
        val request = PublishRequest(
            pageId = pageId,
            scope = form.scope,
            label = form.label.trim(),
            note = form.note.trim(),
            slug = form.slug,
            propertiesShown = form.propertiesShown,
            listed = form.listed,
            siteName = form.site.name.trim(),
            language = form.site.language,
            addressId = form.addressId.takeIf { choosesAddress },
        )
        val again = publication?.offline != null
        val movedFrom = publication?.takeIf { published && siteMoves(form) }?.let { siteBase(it.addressId, it.slug) }
        publishing = true
        scope.launch {
            val call = backend.publish(request)
            publishing = false
            when (call) {
                is ShareCall.Ok -> {
                    formForward = false
                    mode = PublishMode.Status
                    draft = null
                    pendingProperties = null
                    pendingSiteName = null
                    pendingLanguage = null
                    side = PublishSide.Versions
                    reload()
                    val message = when {
                        !choosesAddress -> "Published ${call.value.label}"
                        again -> "Published again: ${call.value.label} at ${siteBase(request.addressId, request.slug)}"
                        movedFrom != null -> "Published ${call.value.label} at ${siteBase(request.addressId, request.slug)}. The old address forwards here"
                        else -> "Published ${call.value.label} at ${siteBase(request.addressId, request.slug)}"
                    }
                    val viewLive = host.showSnackbar(message, "View live")
                    if (viewLive) host.openAddress(call.value.address)
                }
                is ShareCall.Refused -> when (call.reason) {
                    "labelTaken" -> host.showSnackbar("${request.label} is already a version")
                    "slugTaken", "slugReserved", "slugInvalid", "pathTaken", "pathInvalid" -> if (choosesAddress) {
                        form.pathClash = when (call.reason) {
                            "slugTaken", "pathTaken" -> io.hiki.app.publish.PathClash.Taken
                            "slugReserved" -> io.hiki.app.publish.PathClash.Reserved
                            else -> io.hiki.app.publish.PathClash.Invalid
                        }
                        // The server named no site: ask again for the clash's name.
                        checkPath(form, adjust = false)
                    } else {
                        form.slugRefusal = when (call.reason) {
                            "slugTaken" -> "taken"
                            "slugReserved" -> "reserved"
                            else -> "invalid"
                        }
                        form.slugEditing = true
                    }
                    "addressNotGranted" -> {
                        // The grant changed meanwhile: the picker shows what the workspace may use now.
                        form.pathClash = io.hiki.app.publish.PathClash.NotGranted
                        addresses = backend.addresses().valueOrNull()
                    }
                    else -> host.showSnackbar(publishRefusalText(call.reason))
                }
                else -> host.showSnackbar(call.failureText() ?: "")
            }
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // The published state

    /** Readers see · Properties outside the form: on a published site it changes with the next update. */
    fun toggleProperties() {
        val form = draft
        if (form != null) {
            form.propertiesShown = !form.propertiesShown
            return
        }
        val current = pendingProperties ?: tab?.publication?.propertiesShown ?: return
        pendingProperties = !current
        scope.launch {
            host.showSnackbar(if (!current) "Properties shown from the next update" else "Properties hidden from the next update")
        }
    }

    /** The Properties switch's value shown outside the form. */
    val propertiesShown: Boolean get() = pendingProperties ?: tab?.publication?.propertiesShown ?: false

    /** Properties waits for the next update. */
    val propertiesPending: Boolean get() = pendingProperties != null && pendingProperties != tab?.publication?.propertiesShown

    /**
     * While publishing is off (server, organization or workspace), "List in search engines" can't be switched on: it
     * widens exposure. Switching it off (noindex) still works.
     */
    val listingLocked: Boolean get() = tab?.availability is PublishAvailability.Off && tab?.publication?.listed != true

    /** List in search engines: in the form a draft value; on a site applied at once, with Undo. */
    fun toggleListed() {
        val form = draft
        if (form != null && tab?.publication == null) {
            form.listed = !form.listed
            return
        }
        val publication = tab?.publication ?: return
        val listed = !publication.listed
        if (listed && listingLocked) return
        form?.listed = listed
        scope.launch {
            val call = backend.setListed(publication.id, listed)
            if (call !is ShareCall.Ok) {
                form?.listed = publication.listed
                host.showSnackbar(if (call is ShareCall.Refused) publishRefusalText(call.reason ?: call.error) else call.failureText() ?: "")
                return@launch
            }
            // Undoing "off" would list the site again, which publishing off doesn't allow: no Undo then.
            val undoable = listed || tab?.availability !is PublishAvailability.Off
            reload()
            val undone = host.showSnackbar(if (listed) "Search engines may list the site now" else "The site asks search engines not to list it", if (undoable) "Undo" else null)
            if (undone && undoable) {
                backend.setListed(publication.id, !listed)
                form?.listed = !listed
                reload()
            }
        }
    }

    /**
     * The People and links tab's "Published" row (§1 "Where publishing lives"): this page's site, the site that
     * covers it ("Published with Projects · v1.0"), or Publish for those who may; null: no row.
     */
    val linksRow: PublishedLinksRowText?
        get() {
            val loaded = tab ?: return null
            val live = liveVersion
            if (live != null) {
                val count = changeCount
                val since = if (count > 0) " · $count ${if (count == 1) "change" else "changes"} since" else ""
                return PublishedLinksRowText("Published · ${live.label}", "Everyone, no account · a frozen copy$since", live = true)
            }
            val covering = loaded.coveredBy?.takeIf { loaded.publication == null && it.liveLabel != null }
            if (covering != null) {
                return PublishedLinksRowText("Published with ${covering.rootTitle} · ${covering.liveLabel}", "Everyone, no account · a frozen copy", live = true)
            }
            if (!canPublish) return null
            return PublishedLinksRowText("Publish", "A read-only copy for everyone, as a website", live = false)
        }

    /** The covered page's foot: "Open Projects" goes to the site's root page and its Publish tab (null: no button). */
    val openRootLabel: String?
        get() {
            val covering = tab?.coveredBy?.takeIf { tab?.publication == null } ?: return null
            if (covering.rootPageId == io.hiki.core.publish.PublishBundles.SYNTHETIC_ROOT_ID) return null
            return "Open ${covering.rootTitle}"
        }

    fun openRoot() {
        val covering = tab?.coveredBy ?: return
        if (covering.rootPageId == io.hiki.core.publish.PublishBundles.SYNTHETIC_ROOT_ID) return
        host.openPublishingOf(covering.rootPageId)
    }

    /** On a covered page: where the site is published, updated and unpublished (it isn't this page's to do). */
    val coveredNote: String?
        get() {
            val covering = tab?.coveredBy?.takeIf { tab?.publication == null } ?: return null
            val publishedLine = if (covering.wholeWorkspace) "Publishing is set for the whole workspace (**${covering.rootTitle}**) and covers every page."
            else "Publishing is set on **${covering.rootTitle}** and covers its subpages."
            if (covering.liveLabel == null) return publishedLine
            val where = if (covering.wholeWorkspace) "the workspace’s first page" else "**${covering.rootTitle}**"
            return "$publishedLine To update or unpublish it, open $where (Publish tab) or Workspace settings → Public site."
        }

    /** "Also in Handbook · v1.0": the other live sites this page is part of (item 11, 2026-12-22). */
    val alsoInLines: List<String>
        get() = tab?.alsoIn.orEmpty().map { site -> "Also published with **${site.rootTitle}**" + (site.liveLabel?.let { " · $it" } ?: "") }

    /** Ready addresses no workspace has, shown to the organization's Owners and Admins with the way to grant them. */
    val ungrantedAddressText: String?
        get() {
            val ungranted = addresses?.ungranted.orEmpty()
            if (ungranted.isEmpty() || addresses?.organizationAddressesUrl == null) return null
            val hosts = ungranted.joinToString(", ") { "`${it.host}`" }
            return if (ungranted.size == 1) "$hosts isn’t granted to a workspace yet" else "$hosts aren’t granted to a workspace yet"
        }

    /** The ungranted row's action: the organization's Settings › Addresses in the browser. */
    fun openOrganizationAddresses() {
        addresses?.organizationAddressesUrl?.let(host::openAddress)
    }

    fun copyLink(address: String) {
        host.copyText(address)
        scope.launch { host.showSnackbar("Link copied") }
    }

    fun viewLive() {
        val address = tab?.publication?.address ?: tab?.coveredBy?.pageAddress ?: return
        host.openAddress(address)
    }

    fun askUnpublish() {
        dialog = PublishDialog.Unpublish
    }

    fun confirmUnpublish() {
        val publication = tab?.publication ?: return
        dialog = null
        scope.launch {
            val call = backend.unpublish(publication.id)
            if (call !is ShareCall.Ok) {
                host.showSnackbar(call.failureText() ?: "")
                return@launch
            }
            reload()
            host.showSnackbar("Unpublished")
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Versions

    /** Make live again: a confirmation on a published site; on an unpublished one it publishes that version again at once. */
    fun askMakeLive(version: PublishedVersion) {
        versionMenu = null
        if (!canPublish) return
        if (published) {
            dialog = PublishDialog.MakeLive(version)
            return
        }
        makeLive(version, previous = null)
    }

    fun confirmMakeLive(version: PublishedVersion) {
        dialog = null
        makeLive(version, previous = liveVersion)
    }

    private fun makeLive(version: PublishedVersion, previous: PublishedVersion?) {
        val publication = tab?.publication ?: return
        scope.launch {
            val call = backend.makeLive(publication.id, version.id)
            if (call !is ShareCall.Ok) {
                host.showSnackbar(if (call is ShareCall.Refused) publishRefusalText(call.reason ?: call.error) else call.failureText() ?: "")
                return@launch
            }
            reload()
            if (previous == null) {
                host.showSnackbar("${version.label} is live again")
                return@launch
            }
            val undone = host.showSnackbar("${version.label} is live", "Undo")
            if (undone) {
                backend.makeLive(publication.id, previous.id)
                reload()
            }
        }
    }

    /** Delete version: at once, with Undo (never the live one). */
    fun deleteVersion(version: PublishedVersion) {
        versionMenu = null
        val publication = tab?.publication ?: return
        scope.launch {
            val call = backend.deleteVersion(publication.id, version.id)
            if (call !is ShareCall.Ok) {
                host.showSnackbar(call.failureText() ?: "")
                return@launch
            }
            reload()
            val undone = host.showSnackbar("Deleted ${version.label}", "Undo")
            if (undone) {
                backend.restoreVersion(publication.id, version.id)
                reload()
            }
        }
    }

    fun viewVersion(version: PublishedVersion) {
        versionMenu = null
        host.openAddress(version.address)
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Changes

    fun openDiff(change: PageChange) {
        val publication = tab?.publication ?: return
        dialog = PublishDialog.Diff(change, null)
        scope.launch {
            val diff = backend.pageDiff(publication.id, change.pageId).valueOrNull()
            val open = dialog
            if (open is PublishDialog.Diff && open.change == change) dialog = open.copy(diff = diff)
        }
    }

    /** The diff's "Open page" shows: the app opens pages from the dialog and the page is still there. */
    fun canOpen(change: PageChange): Boolean = host.opensPages && change.kind != ChangeKind.Trashed && change.kind != ChangeKind.Removed

    /** "Open page": the share dialog closes and the page opens. */
    fun openPage(change: PageChange) {
        dialog = null
        host.openPage(change.pageId)
    }

    fun openLinks() {
        dialog = preflight?.let { PublishDialog.Links(it) }
    }

    fun closeDialog() {
        dialog = null
    }

    /** "3 days ago" for [epochMillis]. */
    fun ago(epochMillis: Long): String = io.hiki.app.settings.HikiDateTime.ago(epochMillis, now())

    /** The day in the app's date format ("24 Nov 2026"). */
    fun date(epochMillis: Long): String = io.hiki.app.settings.HikiDateTime.date(io.hiki.app.settings.HikiDateTime.dayOf(epochMillis))

    /** The scope's row text: "This page" / "This page and its subpages" / "The whole workspace". */
    fun scopeHeadline(value: PublishScope): String = when (value) {
        PublishScope.Page -> "This page"
        PublishScope.PageAndSubpages -> "This page and its subpages"
        PublishScope.Workspace -> "The whole workspace"
    }

    /** The scope's supporting text: what it covers. */
    fun scopeSupport(value: PublishScope, workspaceName: String?): String {
        val count = tab?.scopePageCounts?.get(value) ?: 0
        return when (value) {
            PublishScope.Page -> pageTitle
            PublishScope.PageAndSubpages -> "${pagesCount(count)} · new subpages included"
            PublishScope.Workspace -> listOfNotNull(workspaceName, pagesCount(count)).joinToString(" · ")
        }
    }

    internal companion object {
        val SlugPattern = Regex("[a-z0-9-]+")
    }
}

/** The People and links tab's "Published" row; [live]: readers see this page now (the tertiary tile). */
data class PublishedLinksRowText(val headline: String, val supporting: String, val live: Boolean)

/**
 * The covering site's address without the scheme (`wiki.onticlabs.io/`, `hronopik.de/p/docs/`) from this page's full
 * address there and its page address ([pagePath], loaded with it): `https://wiki.onticlabs.io/first-project` and
 * `first-project` give `wiki.onticlabs.io/`.
 */
internal fun coveringSiteBase(pageAddress: String, pagePath: String): String {
    val withoutScheme = pageAddress.substringAfter("://").removeSuffix("/")
    val base = if (pagePath.isNotEmpty() && withoutScheme.endsWith("/$pagePath")) withoutScheme.removeSuffix(pagePath) else withoutScheme
    return if (base.endsWith("/")) base else "$base/"
}

/** A change row's supporting text: "Edited · 3 changes · 2 h ago by Mira". */
fun changeSupport(change: PageChange, ago: (Long) -> String): String {
    val what = when (change.kind) {
        ChangeKind.Renamed -> "Renamed from ${change.previousTitle ?: "an earlier title"}"
        ChangeKind.Trashed -> "Moved to the trash · leaves the site"
        ChangeKind.Removed -> "No longer in the site · leaves it"
        ChangeKind.New -> "New page"
        ChangeKind.Edited -> "Edited · ${if (change.changeCount == 1) "1 change" else "${change.changeCount} changes"}"
    }
    val whenText = change.lastEditedAtEpochMillis?.let(ago)
    val byText = change.lastEditedByName?.let { "by $it" }
    return listOfNotNull(what, listOfNotNull(whenText, byText).joinToString(" ").ifEmpty { null }).joinToString(" · ")
}

/** Why publishing was refused, worded. */
fun publishRefusalText(reason: String?): String = when (reason) {
    "needsFullAccess" -> "Only people with full access publish this page"
    "needsAdmin" -> "Only workspace Admins publish the whole workspace"
    "publishingOff" -> "Publishing is off here"
    "overQuota" -> "Not enough storage left for this version"
    "tooLarge" -> "The site is too large to publish"
    "addressNotGranted" -> "This address isn't granted to this workspace any more"
    "pathInvalid" -> "Use a–z, 0–9 and hyphens"
    "pathTaken" -> "This address is already taken"
    "needsAddress" -> "This site lost its address. Publish it again to choose one"
    else -> refusalText(reason)
}

/** Why the tab is off (§1 "Who may publish"): a headline and a line. */
fun publishOffText(reason: String, workspaceName: String?, organizationName: String?): Pair<String, String> = when (reason) {
    "localOnly" -> "Publishing is off" to "${workspaceName ?: "This workspace"} is on this computer only. Publishing needs a workspace on a server."
    "serverOff" -> "Publishing is off" to "This server doesn't allow publishing. Its administrators can turn on Allow publishing."
    "organizationOff" -> "Publishing is off" to "${organizationName ?: "Your organization"} doesn't allow publishing. Its Admins can turn on Allow publishing."
    else -> "Publishing is off" to "Allow publishing is off for ${workspaceName ?: "this workspace"}. Workspace Admins can turn it on in Settings."
}
