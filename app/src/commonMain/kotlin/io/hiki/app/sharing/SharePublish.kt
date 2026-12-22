package io.hiki.app.sharing

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.PageIcons
import io.hiki.app.icons.PublishSymbols
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.identity.IdentityText
import io.hiki.app.identity.SegmentedTextField
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.publish.ChangeKind
import io.hiki.app.publish.DiffKind
import io.hiki.app.publish.PageChange
import io.hiki.app.publish.PreflightPage
import io.hiki.app.publish.PublishAvailability
import io.hiki.core.publish.PublishAvailabilities
import io.hiki.app.publish.PublishPreflight
import io.hiki.app.publish.PublishScope
import io.hiki.app.publish.PublishTab
import io.hiki.app.publish.PublishedVersion
import io.hiki.app.ui.menu.HikiMenu

/*
 * The Publish tab of the share dialog (hiki/docs/publish.md §1; the frozen reference Protiki/publish/publish.html):
 * on the split card two zones, the site or the publish form on the left and Changes | Versions (or the pages of a
 * first publish) on the right; on the stacked card and the phone one view with the right zone's content under the
 * left's. The form slides in on the shared axis X as the link editor does; switching Changes | Versions cross-fades.
 */

// ---------------------------------------------------------------------------------------------------------------
// The left zone: the site's state, or the publish form.

/** The Publish tab's left zone (or the one view on the stacked card and the phone, [withSide]: the side under it). */
@Composable
internal fun PublishLeftZone(
    state: ShareDialogState,
    publish: SharePublishState,
    height: Dp,
    statusSizes: ZoneSizes,
    formSizes: ZoneSizes,
    compact: Boolean,
    withSide: Boolean,
) {
    val reducedMotion = LocalReducedMotion.current
    val motion = MaterialTheme.motionScheme
    val shift = with(LocalDensity.current) { 30.dp.roundToPx() }
    val tone = if (compact) MaterialTheme.colorScheme.surface else ShareTones.zone()
    CompositionLocalProvider(LocalShareRowTone provides if (compact) MaterialTheme.colorScheme.surfaceContainer else ShareTones.zoneRow()) {
        AnimatedContent(
            targetState = publish.mode,
            transitionSpec = {
                if (reducedMotion) {
                    ContentTransform(fadeIn(motion.fastEffectsSpec()), fadeOut(motion.fastEffectsSpec()))
                } else {
                    val forward = publish.formForward
                    (slideInHorizontally(motion.defaultSpatialSpec()) { if (forward) shift else -shift } + fadeIn(motion.defaultEffectsSpec()))
                        .togetherWith(slideOutHorizontally(motion.defaultSpatialSpec()) { if (forward) -shift else shift } + fadeOut(motion.fastEffectsSpec()))
                }
            },
            label = "publish-form",
        ) { mode ->
            val form = publish.draft.takeIf { mode == PublishMode.Form }
            if (form != null) {
                ShareZone(
                    height = height,
                    sizes = formSizes,
                    listScroll = publish.leftScroll,
                    tone = tone,
                    testTag = "publish-form-zone",
                    pinned = if (publish.firstPublish) null else ({ PublishFormHeader(publish, Modifier.zonePinnedPadding(compact)) }),
                    foot = { PublishFormActions(publish, form, Modifier.zoneFootPadding(compact)) },
                    list = {
                        Column(Modifier.zoneListPadding(compact, footFollows = true, topPadding = if (publish.firstPublish && !compact) 24.dp else 0.dp)) {
                            PublishForm(state, publish, form)
                            if (withSide) PublishSideInline(publish)
                        }
                    },
                )
            } else {
                val loaded = publish.tab
                ShareZone(
                    height = height,
                    sizes = statusSizes,
                    listScroll = publish.leftScroll,
                    tone = tone,
                    testTag = "publish-zone",
                    foot = loaded?.let { tab -> statusFoot(state, publish, tab, compact) },
                    centerList = publish.load is PublishLoad.Failed,
                    list = {
                        Column(Modifier.zoneListPadding(compact, footFollows = loaded?.let { statusFoot(state, publish, it, compact) } != null, topPadding = if (compact && publish.load !is PublishLoad.Failed) 0.dp else 24.dp)) {
                            when (val load = publish.load) {
                                PublishLoad.Loading -> Spacer(Modifier.height(1.dp))
                                is PublishLoad.Failed -> Text(
                                    load.message,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("publish-error"),
                                )
                                is PublishLoad.Loaded -> {
                                    PublishStatus(state, publish, load.tab)
                                    if (withSide) PublishSideInline(publish)
                                }
                            }
                        }
                    },
                )
            }
        }
    }
}

/** The form's pinned header on an update: back and "Publish an update" / "Publish again". */
@Composable
private fun PublishFormHeader(publish: SharePublishState, modifier: Modifier) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = modifier.shareRowEntry().fillMaxWidth().heightIn(min = 40.dp).testTag("publish-form-header")) {
        ShareIconButton(ShareSymbols.ArrowBack, "Back", publish::cancelForm, modifier = Modifier.padding(start = 8.dp).testTag("publish-form-back"))
        Text(
            if (publish.published) "Publish an update" else "Publish again",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(start = 4.dp, end = 16.dp),
        )
    }
}

/** The form's foot: Cancel (on an update) and "Publish v2.4". */
@Composable
private fun PublishFormActions(publish: SharePublishState, form: PublishDraft, modifier: Modifier) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically, modifier = modifier.fillMaxWidth().testTag("publish-form-actions")) {
        if (!publish.firstPublish) DialogTextButton("Cancel", publish::cancelForm, modifier = Modifier.testTag("publish-cancel"))
        val label = form.label.trim()
        ConfirmButton(
            text = if (publish.tab?.publication?.offline != null) "Publish again" else if (label.isEmpty()) "Publish" else "Publish $label",
            onClick = publish::publish,
            icon = ShareSymbols.Public,
            enabled = !publish.formInvalid && !publish.publishing,
            modifier = Modifier.testTag("publish-submit"),
        )
    }
}

/** The publish form (§1): what to publish, the address, the version, the site, Readers see (first publish), Before you publish. */
@Composable
private fun PublishForm(state: ShareDialogState, publish: SharePublishState, form: PublishDraft) {
    val tab = publish.tab ?: return
    Column(Modifier.fillMaxWidth().testTag("publish-form")) {
        // Publish again of a site whose workspace lost its address (§11.6): what happened comes first.
        val offlinePublication = tab.publication?.takeIf { it.offline != null && it.liveVersionId == null }
        if (offlinePublication != null) {
            OfflineSiteStatus(publish, offlinePublication, state.response?.members?.workspaceName)
            Spacer(Modifier.height(24.dp))
        }
        EditorSection("What to publish", first = true) {
            val scopes = publish.scopes
            ConnectedList(Modifier.selectableGroup().testTag("publish-scopes")) {
                scopes.forEachIndexed { index, scope ->
                    val isSelected = form.scope == scope
                    ShareListRow(
                        index = index,
                        count = scopes.size,
                        headline = publish.scopeHeadline(scope),
                        supporting = AnnotatedString(publish.scopeSupport(scope, state.response?.members?.workspaceName)),
                        leading = {
                            Icon(
                                if (isSelected) ShareSymbols.RadioChecked else ShareSymbols.RadioUnchecked,
                                contentDescription = null,
                                tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(24.dp),
                            )
                        },
                        trailing = { Icon(scopeIcon(scope), contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = { publish.setScope(scope) },
                        role = Role.RadioButton,
                        modifier = Modifier.semantics { selected = isSelected }.testTag("publish-scope-${scope.name}"),
                    )
                }
            }
        }
        // Where readers find it comes right after what (2026-12-22): the Address and Path no longer wait below Version.
        if (publish.choosesAddress) PublishAddressChoice(publish, form, state.response?.members?.workspaceName) else PublishAddress(publish, tab, form)
        UngrantedAddressesRow(publish)
        if (publish.pageAddressesShown) ThisPageAddress(publish, live = publish.published)
        EditorSection("Version", first = false) {
            val labelError = publish.labelError(form.label)
            ConnectedList {
                SegmentedTextField(
                    value = form.label,
                    onValueChange = publish::setLabel,
                    label = "Version number or name",
                    index = 0,
                    count = 2,
                    placeholder = tab.suggestedLabel.ifEmpty { "v1.0" },
                    error = labelError,
                    trailing = if (form.label.isNotEmpty()) ({ ShareIconButton(PublishSymbols.Cancel, "Clear", { publish.setLabel("") }, glyph = 20.dp, modifier = Modifier.testTag("publish-label-clear")) }) else null,
                    fieldModifier = Modifier.testTag("publish-label"),
                )
                SegmentedTextField(
                    value = form.note,
                    onValueChange = { form.note = it },
                    label = "What's new",
                    index = 1,
                    count = 2,
                    placeholder = "Shown with the version on the site",
                    // Two rows growing to six (the reference's textarea); Enter starts a new line.
                    minLines = 2,
                    maxLines = 6,
                    imeAction = androidx.compose.ui.text.input.ImeAction.Default,
                    fieldModifier = Modifier.testTag("publish-note"),
                )
            }
        }
        EditorSection("Site", first = false) { SiteFields(form.site) }
        if (!publish.published) PublishReaders(publish, readOnly = false)
        PublishChecks(publish)
        ShareNote(AnnotatedString("Readers get a copy frozen at publishing. They aren't shown as here and get no access to ${state.response?.members?.workspaceName ?: "the workspace"}."), ShareSymbols.VisibilityOff, modifier = Modifier.padding(top = 8.dp))
    }
}

/**
 * The site's name (its only branding, shown in every page's title and header) and its language, a select of
 * [PublishLanguages]: the form's Site group and the site dialog.
 */
@Composable
private fun SiteFields(site: SiteDraft) {
    ConnectedList(Modifier.testTag("publish-site-fields")) {
        SegmentedTextField(
            value = site.name,
            onValueChange = {
                site.name = it
                site.nameEdited = true
            },
            label = "Site name",
            index = 0,
            count = 2,
            error = siteNameError(site.name),
            fieldModifier = Modifier.testTag("publish-site-name"),
        )
        Box {
            ShareListRow(
                1, 2,
                headline = "Language",
                supporting = AnnotatedString("For screen readers and search engines"),
                trailing = { LevelButton(languageName(site.language), onClick = { site.languageMenu = true }, testTag = "publish-site-language-button") },
                onClick = { site.languageMenu = true },
                role = Role.DropdownList,
                modifier = Modifier.testTag("publish-site-language"),
            )
            HikiMenu(expanded = site.languageMenu, onDismissRequest = { site.languageMenu = false }, placement = io.hiki.app.ui.menu.HikiMenuPlacement.Below, modifier = Modifier.testTag("publish-language-menu")) {
                group(label = "Site language") {
                    val listed = PublishLanguages.any { it.first == site.language }
                    val choices = if (listed) PublishLanguages else listOf(site.language to languageName(site.language)) + PublishLanguages
                    choices.forEach { (code, name) ->
                        item(
                            text = name,
                            trailingText = code,
                            selected = code == site.language,
                            onClick = {
                                site.language = code
                                site.languageMenu = false
                            },
                            modifier = Modifier.testTag("publish-language-$code"),
                        )
                    }
                }
            }
        }
    }
}

/** The published state's Site group: the name and language, a row opening the site dialog (Full holders). */
@Composable
private fun PublishSiteRow(publish: SharePublishState) {
    EditorSection("Site", first = false) {
        ConnectedList {
            ShareListRow(
                0, 1,
                headline = publish.siteName,
                supporting = AnnotatedString(languageName(publish.siteLanguage) + if (publish.sitePending) " · Changes with the next update" else ""),
                trailing = if (publish.canPublish) ({ Icon(ShareSymbols.Edit, contentDescription = null, modifier = Modifier.size(20.dp)) }) else null,
                onClick = if (publish.canPublish) publish::editSite else null,
                modifier = Modifier.testTag("publish-site-row"),
            )
        }
    }
}

/** The glyph of a scope row's trailing slot. */
private fun scopeIcon(scope: PublishScope): ImageVector = when (scope) {
    PublishScope.Page -> PublishSymbols.Description
    PublishScope.PageAndSubpages -> PublishSymbols.AccountTree
    PublishScope.Workspace -> PublishSymbols.SelectAll
}

/** The address: `hronopik.de/p/<slug>` with Change (the form) or Copy (the site), the field while editing. */
@Composable
private fun PublishAddress(publish: SharePublishState, tab: PublishTab, form: PublishDraft?) {
    EditorSection("Address", first = false) {
        val publication = tab.publication
        if (form != null && form.slugEditing) {
            val error = publish.slugError(form)
            ConnectedList {
                SegmentedTextField(
                    value = form.slug,
                    onValueChange = publish::setSlug,
                    label = "Site path: ${tab.host}/p/",
                    index = 0,
                    count = 1,
                    error = error,
                    onSubmit = publish::toggleSlugEditing,
                    trailing = { ShareIconButton(PublishSymbols.Check, "Done", publish::toggleSlugEditing, glyph = 20.dp, modifier = Modifier.testTag("publish-slug-done")) },
                    fieldModifier = Modifier.testTag("publish-slug"),
                )
            }
            return@EditorSection
        }
        val slug = form?.slug ?: publication?.slug ?: tab.suggestedSlug
        // A published site shows where it is (a custom address too, §11); the form the /p/ address it will get.
        val address = if (form == null && publication != null) publication.address.substringAfter("://") else "${tab.host}/p/$slug"
        // A published site moves with its next update (§11.6, 11.11): Change opens the update form at the address.
        val changes = form == null && publish.canChangeAddress
        ConnectedList {
            ShareListRow(
                index = 0,
                count = 1,
                headline = address,
                headlineStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = io.hiki.app.HikiFonts.monospace),
                supporting = if (changes) AnnotatedString("Change moves the site with the next update") else null,
                onClick = if (form != null) ({ publish.toggleSlugEditing() }) else ({ if (publication != null) publish.copyLink(publication.address) }),
                trailing = {
                    if (form != null) {
                        TextButton(onClick = publish::toggleSlugEditing, contentPadding = PaddingValues(start = 12.dp, end = 16.dp), modifier = Modifier.offset(x = 12.dp).testTag("publish-slug-change")) {
                            Icon(ShareSymbols.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Change", style = MaterialTheme.typography.labelLarge)
                        }
                    } else if (publication != null) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.offset(x = 4.dp)) {
                            if (changes) {
                                TextButton(onClick = publish::changeAddress, contentPadding = PaddingValues(start = 12.dp, end = 16.dp), modifier = Modifier.testTag("publish-address-change")) {
                                    Icon(ShareSymbols.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("Change", style = MaterialTheme.typography.labelLarge)
                                }
                            }
                            ConfirmButton("Copy", { publish.copyLink(publication.address) }, icon = ShareSymbols.ContentCopy, modifier = Modifier.testTag("publish-copy"))
                        }
                    }
                },
                // Two buttons: under the address on a narrow row.
                wrapTrailing = changes,
                modifier = Modifier.testTag("publish-address"),
            )
        }
        if (form != null && publication != null && form.slug != publication.slug) {
            ShareNote(boldMarked("The old address **/p/${publication.slug}** forwards to the new one."), PublishSymbols.AltRoute)
        }
    }
}

/**
 * Readers see: Properties (hidden by default) and List in search engines (off by default); tags when read-only. While
 * publishing is off ([publishingOff]) Properties is read-only (it waits for an update) and listing can only be switched
 * off: an unlisted site's switch is disabled and says why.
 */
@Composable
private fun PublishReaders(publish: SharePublishState, readOnly: Boolean, publishingOff: Boolean = false) {
    val form = publish.draft
    val properties = form?.propertiesShown ?: publish.propertiesShown
    val listed = form?.listed ?: (publish.tab?.publication?.listed ?: false)
    EditorSection("Readers see", first = false) {
        ConnectedList(Modifier.testTag("publish-readers")) {
            val propertiesSupport = when {
                form == null && publish.propertiesPending -> "Changes with the next update"
                properties -> "Shown under each title"
                else -> "Hidden: only text, tables and images"
            }
            val listedSupport = when {
                listed -> "Google and others list these pages"
                !readOnly && publish.listingLocked -> "Pages ask not to be listed. Publishing is off here, so listing can't be turned on."
                else -> "Pages ask not to be listed"
            }
            if (readOnly) {
                ShareListRow(0, 2, "Properties", supporting = AnnotatedString(propertiesSupport), trailing = { ShareTag(if (properties) "Shown" else "Hidden") })
                ShareListRow(1, 2, "List in search engines", supporting = AnnotatedString(listedSupport), trailing = { ShareTag(if (listed) "Listed" else "Not listed") })
            } else {
                if (publishingOff) {
                    ShareListRow(0, 2, "Properties", supporting = AnnotatedString(propertiesSupport), trailing = { ShareTag(if (properties) "Shown" else "Hidden") })
                } else {
                    SwitchListRow(0, 2, "Properties", properties, { publish.toggleProperties() }, supporting = propertiesSupport, testTag = "publish-properties")
                }
                SwitchListRow(1, 2, "List in search engines", listed, { publish.toggleListed() }, supporting = listedSupport, enabled = !publish.listingLocked, testTag = "publish-listed")
            }
        }
        if (!readOnly && !publishingOff && properties) ShareNote(AnnotatedString("A page's Description property is published either way: it describes the page to search engines."), ShareSymbols.Info)
    }
}

/** Before you publish (§1, §7): links to unpublished pages, databases as static tables, images (and missing alt text). */
@Composable
private fun PublishChecks(publish: SharePublishState) {
    EditorSection("Before you publish", first = false) {
        val preflight = publish.preflight
        val rows = buildList<@Composable (Int, Int) -> Unit> {
            if (preflight == null) {
                add { index, count -> ShareListRow(index, count, "Checking the pages…", modifier = Modifier.testTag("publish-checking")) }
                return@buildList
            }
            val links = preflight.unpublishedLinks
            if (links.isNotEmpty()) {
                val targets = links.map { it.toTitle }.distinct().joinToString(", ")
                add { index, count ->
                    ShareListRow(
                        index, count,
                        headline = if (links.size == 1) "1 link goes to an unpublished page" else "${links.size} links go to unpublished pages",
                        supporting = AnnotatedString("Shown as text marked Not published: $targets"),
                        leading = { LeadTile(ShareSymbols.LinkOff, TileTone.Warning) },
                        trailing = { Icon(ShareSymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = publish::openLinks,
                        modifier = Modifier.testTag("publish-check-links"),
                    )
                }
            } else {
                add { index, count -> ShareListRow(index, count, "Every link goes to a published page", leading = { OkTile(ShareSymbols.Link) }, modifier = Modifier.testTag("publish-check-links")) }
            }
            if (preflight.databaseCount > 0) {
                add { index, count ->
                    ShareListRow(
                        index, count,
                        headline = if (preflight.databaseCount == 1) "1 database is copied as a table" else "${preflight.databaseCount} databases are copied as tables",
                        supporting = AnnotatedString("The rows as they are now, with the active view, marked As of today"),
                        leading = { LeadTile(PublishSymbols.Table) },
                        modifier = Modifier.testTag("publish-check-databases"),
                    )
                }
            }
            if (preflight.imageCount > 0) {
                add { index, count ->
                    ShareListRow(
                        index, count,
                        headline = if (preflight.imageCount == 1) "1 image is copied" else "${preflight.imageCount} images are copied",
                        supporting = AnnotatedString("${byteSize(preflight.imageBytes)}, kept with this version"),
                        leading = { LeadTile(PublishSymbols.Image) },
                        modifier = Modifier.testTag("publish-check-images"),
                    )
                }
            }
            if (preflight.imagesWithoutAlt > 0) {
                add { index, count ->
                    ShareListRow(
                        index, count,
                        headline = if (preflight.imagesWithoutAlt == 1) "1 image has no alt text" else "${preflight.imagesWithoutAlt} images have no alt text",
                        supporting = AnnotatedString("Screen readers and search engines get no description. An image's caption is its alt text."),
                        leading = { LeadTile(PublishSymbols.Image, TileTone.Warning) },
                        modifier = Modifier.testTag("publish-check-alt"),
                    )
                }
            }
            if (preflight.formulasAsImages > 0) {
                add { index, count ->
                    ShareListRow(
                        index, count,
                        headline = if (preflight.formulasAsImages == 1) "1 formula is published as an image" else "${preflight.formulasAsImages} formulas are published as images",
                        supporting = AnnotatedString("Their LaTeX stays in the page for search engines"),
                        leading = { LeadTile(ShareSymbols.Info) },
                        modifier = Modifier.testTag("publish-check-formulas"),
                    )
                }
            }
        }
        ConnectedList(Modifier.testTag("publish-checks")) { rows.forEachIndexed { index, row -> row(index, rows.size) } }
    }
}

/** A 40 dp tile in the reference's "ok" green (`ShareTones.okContainer`). */
@Composable
private fun OkTile(icon: ImageVector) {
    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(40.dp).clip(RoundedCornerShape(20.dp)).background(ShareTones.okContainer())) {
        Icon(icon, contentDescription = null, tint = ShareTones.onOkContainer(), modifier = Modifier.size(20.dp))
    }
}

/** "820 KB", "1.2 MB". */
internal fun byteSize(bytes: Long): String = when {
    bytes >= 1_000_000 -> "${(bytes / 100_000) / 10.0} MB".replace(".0 MB", " MB")
    bytes >= 1_000 -> "${bytes / 1_000} KB"
    else -> "$bytes bytes"
}

/** The left zone outside the form: off, covered by another site, not published, or the published site. */
@Composable
private fun PublishStatus(state: ShareDialogState, publish: SharePublishState, tab: PublishTab) {
    val workspaceName = state.response?.members?.workspaceName
    val availability = tab.availability
    if (availability is PublishAvailability.Off) {
        val (headline, line) = publishOffText(availability.reason, workspaceName, state.organizationName)
        // The workspace's own switch: point to it (Settings → General → Allow publishing).
        val openSetting = state.onOpenPublishingSetting.takeIf { availability.reason == PublishAvailabilities.WORKSPACE_OFF }
        ConnectedList(Modifier.testTag("publish-off")) {
            ShareListRow(
                0, 1, headline, supporting = AnnotatedString(line), leading = { LeadTile(PublishSymbols.PublicOff) }, tall = true,
                trailing = openSetting?.let { open -> { InlineTextButton("Open settings", open, color = MaterialTheme.colorScheme.primary, modifier = Modifier.testTag("publish-off-settings")) } },
            )
        }
        // A site already published stays served; its listing can still be switched off (never on) while off.
        if (publish.published) PublishReaders(publish, readOnly = !publish.canManage, publishingOff = true)
        return
    }
    val covering = tab.coveredBy
    if (tab.publication == null && covering != null) {
        ConnectedList(Modifier.testTag("publish-covered")) {
            ShareListRow(
                0, 1,
                headline = if (covering.liveLabel != null) "Published with ${covering.rootTitle}" else "Not published",
                supporting = AnnotatedString(
                    if (covering.liveLabel != null) listOfNotNull(covering.liveLabel, covering.pageAddress?.let { "readers find it at ${it.removePrefix("https://")}" }).joinToString(" · ")
                    else "Publish ${covering.rootTitle} with its subpages, or this page on its own",
                ),
                leading = { if (covering.liveLabel != null) LeadTile(ShareSymbols.Public, TileTone.Tertiary) else LeadTile(PublishSymbols.PublicOff) },
                tall = true,
            )
        }
        publish.coveredNote?.let { note -> ShareNote(boldMarked(note), ShareSymbols.Info, modifier = Modifier.testTag("publish-covered-note")) }
        AlsoInNotes(publish)
        if (publish.pageAddressesShown) ThisPageAddress(publish, live = covering.liveLabel != null)
        return
    }
    val live = publish.liveVersion
    val offlinePublication = tab.publication?.takeIf { it.offline != null }
    if (live == null && offlinePublication != null) {
        OfflineSiteStatus(publish, offlinePublication, workspaceName)
        if (!publish.canPublish) ShareNote(AnnotatedString("Only people with full access publish this page again."), ShareSymbols.Lock)
        return
    }
    if (live == null) {
        val latest = publish.latestVersion
        ConnectedList(Modifier.testTag("publish-not-published")) {
            ShareListRow(
                0, 1,
                headline = "Not published",
                supporting = AnnotatedString(
                    when {
                        latest != null && publish.canPublish -> "${latest.label} and older versions are kept"
                        latest != null -> "Last version ${latest.label}, unpublished"
                        else -> "Only people with full access publish"
                    },
                ),
                leading = { LeadTile(PublishSymbols.PublicOff) },
                tall = true,
            )
        }
        if (!publish.canPublish) ShareNote(AnnotatedString("Only people with full access publish this page."), ShareSymbols.Lock)
        return
    }
    val latest = publish.latestVersion
    val count = publish.changeCount
    ConnectedList(Modifier.testTag("publish-status")) {
        ShareListRow(
            0, 1,
            headline = "Published · ${live.label}",
            tags = { ShareTag("Live", TagTone.Primary) },
            supporting = AnnotatedString(
                "${publish.ago(live.createdAtEpochMillis)} by ${live.createdByName} · " + when {
                    latest != null && latest.id != live.id -> "rolled back from ${latest.label}"
                    count == 1 -> "1 change since"
                    count > 0 -> "$count changes since"
                    else -> "no changes since"
                },
            ),
            leading = { LeadTile(ShareSymbols.Public, TileTone.Tertiary) },
            onClick = publish::viewLive,
            tall = true,
            modifier = Modifier.testTag("publish-live-row"),
        )
    }
    AlsoInNotes(publish)
    PublishAddress(publish, tab, form = null)
    PublishSiteRow(publish)
    val publication = tab.publication
    if (publication != null) {
        EditorSection("Published", first = false) {
            ConnectedList {
                ShareListRow(0, 1, publish.scopeHeadline(publication.scope), supporting = AnnotatedString("${pagesCount(live.pageCount)} in ${live.label}"), leading = { LeadTile(scopeIcon(publication.scope)) })
            }
        }
    }
    if (publish.pageAddressesShown) ThisPageAddress(publish, live = true)
    PublishReaders(publish, readOnly = !publish.canPublish)
    if (!publish.canPublish) ShareNote(AnnotatedString("Only people with full access publish or unpublish."), ShareSymbols.Lock, modifier = Modifier.padding(top = 8.dp))
}

/** "Also published with Handbook · v1.0": the other sites this page is part of (2026-12-22). */
@Composable
private fun AlsoInNotes(publish: SharePublishState) {
    publish.alsoInLines.forEach { line -> ShareNote(boldMarked(line), ShareSymbols.Public, modifier = Modifier.testTag("publish-also-in")) }
}

/**
 * For the organization's Owners and Admins: the addresses the server admin added that no workspace has yet, with the
 * way to grant them (2026-12-22).
 */
@Composable
internal fun UngrantedAddressesRow(publish: SharePublishState) {
    val text = publish.ungrantedAddressText ?: return
    ConnectedList(Modifier.padding(top = 8.dp).testTag("publish-ungranted")) {
        ShareListRow(
            0, 1,
            headline = plainAddressText(text),
            supporting = AnnotatedString("Grant it in Organization settings → Addresses, in your browser"),
            leading = { LeadTile(PublishSymbols.Language) },
            trailing = { Icon(ShareSymbols.OpenInNew, contentDescription = null, modifier = Modifier.size(20.dp)) },
            onClick = publish::openOrganizationAddresses,
            tall = true,
        )
    }
}

/** The foot outside the form: Publish again, Open <root>, View live, or Unpublish · View live · Publish update. */
private fun statusFoot(state: ShareDialogState, publish: SharePublishState, tab: PublishTab, compact: Boolean): (@Composable () -> Unit)? {
    if (tab.availability is PublishAvailability.Off) {
        // Taking a site down is always possible: Unpublish (Full) and View live; no Publish update while off.
        if (tab.publication?.liveVersionId == null) return null
        return {
            FootRow(compact) {
                if (publish.canManage) {
                    DialogTextButton("Unpublish", publish::askUnpublish, error = true, modifier = Modifier.testTag("publish-unpublish"))
                    Spacer(Modifier.weight(1f))
                }
                ConfirmButton("View live", publish::viewLive, icon = ShareSymbols.OpenInNew, modifier = Modifier.testTag("publish-view-live"))
            }
        }
    }
    val covering = tab.coveredBy
    if (tab.publication == null && covering != null) {
        val label = publish.openRootLabel ?: return null
        return { FootRow(compact) { ConfirmButton(label, publish::openRoot, modifier = Modifier.testTag("publish-open-root")) } }
    }
    if (tab.publication?.liveVersionId == null) {
        if (!publish.canPublish || tab.versions.isEmpty()) return null
        return { FootRow(compact) { ConfirmButton("Publish again", publish::startForm, icon = ShareSymbols.Public, modifier = Modifier.testTag("publish-again")) } }
    }
    if (!publish.canPublish) {
        return { FootRow(compact) { ConfirmButton("View live", publish::viewLive, icon = ShareSymbols.OpenInNew, modifier = Modifier.testTag("publish-view-live")) } }
    }
    return {
        FootRow(compact) {
            DialogTextButton("Unpublish", publish::askUnpublish, error = true, modifier = Modifier.testTag("publish-unpublish"))
            Spacer(Modifier.weight(1f))
            if (compact) {
                ShareIconButton(ShareSymbols.OpenInNew, "View live", publish::viewLive, size = 48.dp, modifier = Modifier.testTag("publish-view-live"))
            } else {
                TextButton(onClick = publish::viewLive, contentPadding = PaddingValues(start = 12.dp, end = 16.dp), modifier = Modifier.testTag("publish-view-live")) {
                    Icon(ShareSymbols.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("View live", style = MaterialTheme.typography.labelLarge)
                }
            }
            ConfirmButton("Publish update", publish::startForm, modifier = Modifier.testTag("publish-update"))
        }
    }
}

@Composable
private fun FootRow(compact: Boolean, content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.zoneFootPadding(compact).fillMaxWidth().testTag("publish-foot"),
        content = content,
    )
}

// ---------------------------------------------------------------------------------------------------------------
// The right zone: the pages of a first publish, Changes | Versions.

/** What the right zone shows. */
internal enum class PublishSideKind { None, Pages, Changes, Versions }

internal fun SharePublishState.sideKind(): PublishSideKind {
    val loaded = tab ?: return PublishSideKind.None
    // While off: only the versions of a site (Delete version still works); no changes, nothing to publish.
    if (loaded.availability is PublishAvailability.Off) return if (loaded.publication != null && loaded.versions.isNotEmpty()) PublishSideKind.Versions else PublishSideKind.None
    if (loaded.publication == null && loaded.coveredBy != null) return PublishSideKind.None
    if (loaded.versions.isEmpty()) return if (canPublish) PublishSideKind.Pages else PublishSideKind.None
    return if (side == PublishSide.Changes) PublishSideKind.Changes else PublishSideKind.Versions
}

/** The split card's right zone: its head pinned (the group or "Pages · 8"), the list scrolling. */
@Composable
internal fun PublishSideZone(state: ShareDialogState, publish: SharePublishState, height: Dp, sizes: ZoneSizes) {
    CompositionLocalProvider(LocalShareRowTone provides ShareTones.zoneRow()) {
        val kind = publish.sideKind()
        ShareZone(
            height = height,
            sizes = sizes,
            listScroll = publish.sideScroll,
            tone = ShareTones.zone(),
            testTag = "publish-side-zone",
            pinned = if (kind == PublishSideKind.None) null else ({ Box(Modifier.zonePinnedPadding(compact = false)) { PublishSideHead(publish, kind) } }),
            list = {
                Box(Modifier.zoneListPadding(compact = false, footFollows = false, topPadding = if (kind == PublishSideKind.None) 24.dp else 0.dp)) {
                    if (kind == PublishSideKind.None) {
                        PublishSideEmpty(state, publish)
                    } else {
                        PublishSideBody(publish, kind)
                    }
                }
            },
        )
    }
}

/** The stacked card and the phone: the side's head and body under the left zone's content. */
@Composable
private fun PublishSideInline(publish: SharePublishState) {
    val kind = publish.sideKind()
    if (kind == PublishSideKind.None) return
    Column(Modifier.fillMaxWidth().padding(top = 24.dp)) {
        PublishSideHead(publish, kind)
        Spacer(Modifier.height(16.dp))
        PublishSideBody(publish, kind)
    }
}

@Composable
private fun PublishSideEmpty(state: ShareDialogState, publish: SharePublishState) {
    val tab = publish.tab ?: return
    val text = tab.coveredBy?.let { "Versions and changes are on ${it.rootTitle}." } ?: "Nothing is published from this page."
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp).testTag("publish-side-empty"))
}

@Composable
private fun PublishSideHead(publish: SharePublishState, kind: PublishSideKind) {
    if (kind == PublishSideKind.Pages) {
        val count = publish.preflight?.pages?.size?.takeIf { it > 0 } ?: publish.preflight?.pageCount
        Text(
            if (count != null) "Pages · $count" else "Pages",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.shareRowEntry().heightIn(min = 40.dp).padding(horizontal = 16.dp, vertical = 8.dp).testTag("publish-side-pages-head"),
        )
        return
    }
    val versions = publish.tab?.versions?.size ?: 0
    if (publish.tab?.availability is PublishAvailability.Off) {
        // No Changes while publishing is off: nothing can be published from them.
        Text(
            "Versions · $versions",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.shareRowEntry().heightIn(min = 40.dp).padding(horizontal = 16.dp, vertical = 8.dp).testTag("publish-side-versions-head"),
        )
        return
    }
    ShareButtonGroup(
        options = listOf(
            GroupOption(PublishSide.Changes, "Changes · ${publish.changeCount}", PublishSymbols.Difference, testTag = "publish-side-changes"),
            GroupOption(PublishSide.Versions, "Versions · $versions", ShareSymbols.History, testTag = "publish-side-versions"),
        ),
        selected = publish.side,
        onSelect = { publish.side = it },
        fullWidth = true,
        modifier = Modifier.shareRowEntry(),
    )
}

/** The side's list; switching Changes | Versions cross-fades it (the zone keeps its place). */
@Composable
private fun PublishSideBody(publish: SharePublishState, kind: PublishSideKind) {
    val fade = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    AnimatedContent(
        targetState = kind,
        transitionSpec = { ContentTransform(fadeIn(fade), fadeOut(fade)) },
        label = "publish-side",
    ) { shown ->
        Column(Modifier.fillMaxWidth()) {
            when (shown) {
                PublishSideKind.Pages -> PagesList(publish.preflight)
                PublishSideKind.Changes -> ChangesList(publish)
                PublishSideKind.Versions -> VersionsList(publish)
                PublishSideKind.None -> Unit
            }
        }
    }
}

@Composable
private fun PagesList(preflight: PublishPreflight?) {
    val pages = preflight?.pages.orEmpty()
    if (pages.isEmpty()) {
        Text(
            if (preflight == null) "Checking the pages…" else "${pagesCount(preflight.pageCount)} in this site.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp).testTag("publish-pages-empty"),
        )
        return
    }
    ConnectedList(Modifier.testTag("publish-pages")) {
        pages.forEachIndexed { index, page -> PageRow(page, index, pages.size) }
    }
}

@Composable
private fun PageRow(page: PreflightPage, index: Int, count: Int) {
    val notes = listOfNotNull(
        page.unpublishedLinks.takeIf { it > 0 }?.let { if (it == 1) "1 link to an unpublished page" else "$it links to unpublished pages" },
        page.databases.takeIf { it > 0 }?.let { "Database as a table" },
    ).joinToString(" · ")
    ShareListRow(
        index, count,
        headline = page.title.ifBlank { "Untitled" },
        supporting = notes.takeIf { it.isNotEmpty() }?.let(::AnnotatedString),
        leading = { LeadTile(PageIcons.forKey(page.iconKey, filled = false), corner = 12.dp) },
        trailing = if (page.unpublishedLinks > 0) ({ ShareTag("${page.unpublishedLinks}", TagTone.Warning, icon = ShareSymbols.LinkOff) }) else null,
        modifier = Modifier.testTag("publish-page-${page.pageId}"),
    )
}

@Composable
private fun ChangesList(publish: SharePublishState) {
    val changes = publish.tab?.changes.orEmpty()
    val latest = publish.latestVersion
    if (changes.isEmpty()) {
        Text(
            "No changes since ${latest?.label ?: "the last version"}. Readers see what you see.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp).testTag("publish-no-changes"),
        )
        return
    }
    ConnectedList(Modifier.testTag("publish-changes")) {
        changes.forEachIndexed { index, change ->
            ShareListRow(
                index, changes.size,
                headline = change.title.ifBlank { "Untitled" },
                supporting = AnnotatedString(changeSupport(change, publish::ago)),
                leading = { ChangeTile(change.kind) },
                onClick = { publish.openDiff(change) },
                modifier = Modifier.testTag("publish-change-${change.pageId}"),
            )
        }
    }
    ShareNote(AnnotatedString("Readers don't see these changes until you publish an update."), ShareSymbols.VisibilityOff)
}

@Composable
private fun ChangeTile(kind: ChangeKind) {
    when (kind) {
        ChangeKind.Edited -> LeadTile(ShareSymbols.Edit)
        ChangeKind.New -> OkTile(ShareSymbols.Add)
        ChangeKind.Renamed -> LeadTile(PublishSymbols.EditNote)
        ChangeKind.Trashed -> LeadTile(PublishSymbols.Delete, TileTone.Error)
        ChangeKind.Removed -> LeadTile(ShareSymbols.VisibilityOff, TileTone.Error)
    }
}

@Composable
private fun VersionsList(publish: SharePublishState) {
    val tab = publish.tab ?: return
    val versions = tab.versions
    ConnectedList(Modifier.testTag("publish-versions")) {
        versions.forEachIndexed { index, version -> VersionRow(publish, version, index, versions.size) }
    }
    val oldest = versions.lastOrNull()
    if (oldest != null) ShareNote(boldMarked("Every version stays readable at its own address, such as **/v/${oldest.label.removePrefix("v")}**."), ShareSymbols.Link)
}

/** A version row; the whole row opens its menu (View on the site, Copy link, Make live again, Delete version). */
@Composable
private fun VersionRow(publish: SharePublishState, version: PublishedVersion, index: Int, count: Int) {
    val live = version.id == publish.tab?.publication?.liveVersionId
    Box {
        ShareListRow(
            index, count,
            headline = version.label,
            tags = if (live) ({ ShareTag("Live", TagTone.Primary) }) else null,
            supporting = AnnotatedString(listOfNotNull("${publish.date(version.createdAtEpochMillis)} by ${version.createdByName}", version.note.ifBlank { null }).joinToString(" · ")),
            leading = { if (live) LeadTile(ShareSymbols.Public, TileTone.Tertiary) else LeadTile(ShareSymbols.History) },
            trailing = { Icon(ShareSymbols.MoreVert, contentDescription = null, modifier = Modifier.size(20.dp)) },
            onClick = { publish.versionMenu = version.id },
            role = Role.DropdownList,
            modifier = Modifier.testTag("publish-version-${version.id}"),
        )
        HikiMenu(expanded = publish.versionMenu == version.id, onDismissRequest = { publish.versionMenu = null }, modifier = Modifier.testTag("publish-version-menu")) {
            group(label = "${version.label} · ${publish.date(version.createdAtEpochMillis)}") {
                item(
                    text = "View on the site",
                    leadingIcon = { Icon(ShareSymbols.OpenInNew, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    onClick = { publish.viewVersion(version) },
                    modifier = Modifier.testTag("publish-version-view"),
                )
                item(
                    text = "Copy link",
                    supportingText = version.address.removePrefix("https://"),
                    leadingIcon = { Icon(ShareSymbols.ContentCopy, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    onClick = {
                        publish.versionMenu = null
                        publish.copyLink(version.address)
                    },
                    modifier = Modifier.testTag("publish-version-copy"),
                )
            }
            // Rollback needs publishing allowed; Delete version only takes something down, so Full is enough.
            if (publish.canManage && !live) {
                group {
                    if (publish.canPublish) {
                        item(
                            text = if (publish.published) "Make live again" else "Publish this version again",
                            leadingIcon = { Icon(PublishSymbols.Restore, contentDescription = null, modifier = Modifier.size(20.dp)) },
                            onClick = { publish.askMakeLive(version) },
                            modifier = Modifier.testTag("publish-version-make-live"),
                        )
                    }
                    item(
                        text = "Delete version",
                        leadingIcon = { Icon(PublishSymbols.Delete, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = { publish.deleteVersion(version) },
                        danger = true,
                        modifier = Modifier.testTag("publish-version-delete"),
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// The Links zone's row and the small dialogs.

/**
 * The Links zone's "Published · v2.3" row (or "Published with Projects · v1.0" on a page a site covers, or "Publish"),
 * leading to the Publish tab (§1 "Where publishing lives").
 */
@Composable
internal fun PublishedLinksRow(state: ShareDialogState, publish: SharePublishState) {
    androidx.compose.runtime.LaunchedEffect(publish) { publish.ensureLoaded() }
    val row = publish.linksRow ?: return
    Column(Modifier.fillMaxWidth().padding(top = 24.dp).testTag("share-published")) {
        GroupHead("Published")
        ConnectedList {
            ShareListRow(
                0, 1,
                headline = row.headline,
                supporting = AnnotatedString(row.supporting),
                leading = { if (row.live) LeadTile(ShareSymbols.Public, TileTone.Tertiary) else LeadTile(ShareSymbols.Public) },
                trailing = { Icon(ShareSymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) },
                onClick = { state.selectTab(ShareTab.Publish) },
                modifier = Modifier.testTag("share-published-row"),
            )
        }
    }
}

/** The Publish tab's small dialog, if one is open. */
@Composable
internal fun PublishDialogHost(state: ShareDialogState) {
    val publish = state.publish ?: return
    when (val dialog = publish.dialog) {
        PublishDialog.Unpublish -> {
            val address = publish.tab?.publication?.address?.removePrefix("https://") ?: ""
            ShareSmallDialogFrame(
                title = "Unpublish ${state.page.title}?",
                onDismiss = publish::closeDialog,
                testTag = "publish-unpublish-dialog",
                actions = {
                    DialogTextButton("Cancel", publish::closeDialog)
                    ConfirmButton("Unpublish", publish::confirmUnpublish, destructive = true, modifier = Modifier.testTag("publish-unpublish-confirm"))
                },
            ) {
                DialogLede("**$address** stops working at once, and so do the addresses of older versions. Versions are kept, so you can publish again later.")
            }
        }
        is PublishDialog.MakeLive -> {
            val live = publish.liveVersion
            ShareSmallDialogFrame(
                title = "Make ${dialog.version.label} live?",
                onDismiss = publish::closeDialog,
                testTag = "publish-make-live-dialog",
                actions = {
                    DialogTextButton("Cancel", publish::closeDialog)
                    ConfirmButton("Make live", { publish.confirmMakeLive(dialog.version) }, modifier = Modifier.testTag("publish-make-live-confirm"))
                },
            ) {
                DialogLede("Readers see **${dialog.version.label}** from ${publish.date(dialog.version.createdAtEpochMillis)} again. Your pages don't change${live?.let { ", and **${it.label}** stays in the list" } ?: ""}.")
            }
        }
        is PublishDialog.Diff -> {
            val change = dialog.change
            val verb = when (change.kind) {
                ChangeKind.Edited -> "Edited"
                ChangeKind.New -> "New page"
                ChangeKind.Renamed -> "Renamed"
                ChangeKind.Trashed -> "Moved to the trash"
                ChangeKind.Removed -> "Left the site"
            }
            ShareSmallDialogFrame(
                title = change.title.ifBlank { "Untitled" },
                onDismiss = publish::closeDialog,
                wide = true,
                testTag = "publish-diff-dialog",
                actions = {
                    if (publish.canOpen(change)) DialogTextButton("Open page", { publish.openPage(change) }, modifier = Modifier.testTag("publish-diff-open"))
                    ConfirmButton("Done", publish::closeDialog, modifier = Modifier.testTag("publish-diff-done"))
                },
            ) {
                val whenText = listOfNotNull(change.lastEditedAtEpochMillis?.let(publish::ago), change.lastEditedByName?.let { "by $it" }).joinToString(" ")
                DialogLede(listOfNotNull(listOf(verb, whenText).filter { it.isNotEmpty() }.joinToString(" "), publish.latestVersion?.let { "since ${it.label}" }).joinToString(" · "))
                Spacer(Modifier.height(16.dp))
                val diff = dialog.diff
                if (diff == null) {
                    Text("Loading the changes…", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp))
                } else {
                    DiffLines(diff.lines)
                }
            }
        }
        is PublishDialog.EditSite -> {
            ShareSmallDialogFrame(
                title = "Site",
                onDismiss = publish::closeDialog,
                testTag = "publish-site-dialog",
                actions = {
                    DialogTextButton("Cancel", publish::closeDialog)
                    ConfirmButton("Save", { publish.saveSite(dialog.site) }, enabled = siteNameError(dialog.site.name) == null, modifier = Modifier.testTag("publish-site-save"))
                },
            ) {
                DialogLede("Readers see the site name in every page's title and header. Both change with the next update.")
                Spacer(Modifier.height(16.dp))
                SiteFields(dialog.site)
            }
        }
        is PublishDialog.Links -> {
            val links = dialog.preflight.unpublishedLinks
            ShareSmallDialogFrame(
                title = "Links to unpublished pages",
                onDismiss = publish::closeDialog,
                testTag = "publish-links-dialog",
                actions = { ConfirmButton("Done", publish::closeDialog) },
            ) {
                DialogLede("On the site, these links are text marked Not published. Publish the pages too, or change the links.")
                Spacer(Modifier.height(16.dp))
                ConnectedList {
                    links.forEachIndexed { index, link ->
                        ShareListRow(index, links.size, link.label, supporting = AnnotatedString("To ${link.toTitle} · on ${link.fromTitle}"), leading = { LeadTile(ShareSymbols.LinkOff, TileTone.Warning) })
                    }
                }
            }
        }
        is PublishDialog.UnpublishedEmbeds -> UnpublishedEmbedsDialog(publish, dialog.sources)
        null -> Unit
    }
}

/** The diff's lines: added on `tertiaryContainer` with +, removed on `errorContainer` with −, unchanged plain. */
@Composable
private fun DiffLines(lines: List<io.hiki.app.publish.DiffLine>) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).testTag("publish-diff"), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        lines.forEach { line ->
            val (container, content, mark) = when (line.kind) {
                DiffKind.Added -> Triple(colors.tertiaryContainer, colors.onTertiaryContainer, "+")
                DiffKind.Removed -> Triple(colors.errorContainer, colors.onErrorContainer, "−")
                DiffKind.Same -> Triple(ShareTones.smallDialogRow(), colors.onSurfaceVariant, "")
            }
            Row(Modifier.fillMaxWidth().background(container).padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(mark, style = MaterialTheme.typography.bodyMedium, color = content, modifier = Modifier.width(12.dp))
                Text(line.text, style = MaterialTheme.typography.bodyMedium, color = content, modifier = Modifier.weight(1f))
            }
        }
    }
}
