package io.hiki.app.sharing

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.PublishSymbols
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.identity.SegmentedTextField
import io.hiki.app.publish.PageAddress
import io.hiki.app.publish.Publication
import io.hiki.app.publish.addressFromTitle
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuPlacement

/*
 * The Publish tab's custom addresses and page addresses (docs/publish.md §11.5; reference
 * Protiki/publish/publish-addresses.html, address picker = dropdown menu): the Address row and Path field with the
 * full URL under them, this page's own address with its edit action, the row to the site's other pages, and the
 * offline state of a site whose workspace lost its address (§11.6). Nothing here animates.
 */

/**
 * Text with `backticks` set in the code face (addresses, as the reference's `mono()`) and **stars** in 500 weight
 * ([boldColor] for them where the surrounding text is muted).
 */
@Composable
internal fun addressMarked(text: String, boldColor: androidx.compose.ui.graphics.Color = androidx.compose.ui.graphics.Color.Unspecified): AnnotatedString {
    val mono: FontFamily = io.hiki.app.HikiFonts.monospace
    return buildAnnotatedString {
        var bold = false
        var code = false
        var index = 0
        while (index < text.length) {
            when {
                text.startsWith("**", index) -> {
                    bold = !bold
                    index += 2
                }
                text[index] == '`' -> {
                    code = !code
                    index += 1
                }
                else -> {
                    val next = (index until text.length).firstOrNull { text.startsWith("**", it) || text[it] == '`' } ?: text.length
                    val style = SpanStyle(
                        fontFamily = if (code) mono else null,
                        fontWeight = if (bold) FontWeight.Medium else null,
                        color = if (bold) boldColor else androidx.compose.ui.graphics.Color.Unspecified,
                    )
                    withStyle(style) { append(text.substring(index, next)) }
                    index = next
                }
            }
        }
    }
}

/** An error or label text without the `backticks` (fields take plain text). */
internal fun plainAddressText(text: String): String = text.replace("`", "")

/**
 * The form's Address (§11.5): the dropdown of `hronopik.de/p/` and the workspace's granted addresses, the "Last used"
 * line, the Path field (empty only on a custom address) and the full URL readers open.
 */
@Composable
internal fun PublishAddressChoice(publish: SharePublishState, form: PublishDraft, workspaceName: String?) {
    val granted = publish.addresses?.granted.orEmpty()
    EditorSection("Address", first = false) {
        Box {
            ConnectedList {
                ShareListRow(
                    index = 0,
                    count = 1,
                    headline = if (form.addressId == null) publish.prefixOf(null) else publish.hostOf(form.addressId),
                    headlineStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = io.hiki.app.HikiFonts.monospace),
                    supporting = AnnotatedString(publish.addressDescription(form.addressId)),
                    leading = { LeadTile(if (form.addressId == null) ShareSymbols.Public else PublishSymbols.Language, TileTone.Tertiary) },
                    trailing = { Icon(PublishSymbols.ArrowDropDown, contentDescription = null, modifier = Modifier.size(24.dp)) },
                    onClick = { form.addressMenu = true },
                    role = Role.DropdownList,
                    modifier = Modifier.testTag("publish-address-picker"),
                )
            }
            HikiMenu(
                expanded = form.addressMenu,
                onDismissRequest = { form.addressMenu = false },
                placement = HikiMenuPlacement.Below,
                focusFirstItem = true,
                modifier = Modifier.testTag("publish-address-menu"),
            ) {
                group {
                    item(
                        text = publish.prefixOf(null),
                        supportingText = publish.addressDescription(null),
                        selected = form.addressId == null,
                        leadingIcon = { Icon(ShareSymbols.Public, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = { publish.pickAddress(null) },
                        modifier = Modifier.testTag("publish-address-default"),
                    )
                }
                group(label = "${workspaceName ?: "This workspace"}’s ${if (granted.size == 1) "address" else "addresses"}") {
                    granted.forEach { address ->
                        item(
                            text = address.host,
                            supportingText = publish.addressDescription(address.id),
                            selected = form.addressId == address.id,
                            leadingIcon = { Icon(PublishSymbols.Language, contentDescription = null, modifier = Modifier.size(20.dp)) },
                            onClick = { publish.pickAddress(address.id) },
                            modifier = Modifier.testTag("publish-address-${address.id}"),
                        )
                    }
                }
            }
        }
        val lastUsed = publish.lastUsedNote(form, workspaceName)
        if (lastUsed != null) ShareNote(AnnotatedString(lastUsed), ShareSymbols.History, modifier = Modifier.testTag("publish-address-last-used"))
        Spacer(Modifier.height(if (lastUsed != null) 8.dp else 2.dp))
        val error = publish.pathError(form)
        ConnectedList {
            SegmentedTextField(
                value = form.slug,
                onValueChange = publish::setPath,
                label = publish.sitePathLabel(form),
                index = 0,
                count = 1,
                placeholder = if (form.addressId != null) "empty: the address itself" else "docs",
                error = error?.let(::plainAddressText),
                fieldModifier = Modifier.testTag("publish-path"),
            )
        }
        val host = publish.hostOf(form.addressId)
        ShareNote(AnnotatedString(publish.sitePathNote(form)), PublishSymbols.AccountTree, modifier = Modifier.testTag("publish-path-note"))
        ShareNote(addressMarked(publish.readersLine(form), MaterialTheme.colorScheme.onSurface), ShareSymbols.Link, modifier = Modifier.testTag("publish-full-url"))
        if (form.addressId != null) {
            ShareNote(
                addressMarked("Leave the path empty to open the site at `$host/`. A path of one or more words, such as `one` or `labs/one`, puts it at `$host/labs/one/`; it can’t sit inside another site’s path or a page address there."),
                ShareSymbols.Info,
            )
        }
        publish.siteMovesNote(form)?.let { note ->
            ShareNote(addressMarked(note), PublishSymbols.AltRoute, modifier = Modifier.testTag("publish-site-moves"))
        }
    }
}

/**
 * Only this page's address (§11.5, the user 2026-12-19), and below it "n more published pages", which opens Workspace
 * settings → Sharing → Public site at this site; before the first publish "n more pages", whose addresses come from
 * their titles.
 */
@Composable
internal fun ThisPageAddress(publish: SharePublishState, live: Boolean) {
    val editor = publish.pageAddresses
    val pages = editor.pages ?: return
    val page = editor.pageOf(publish.pageId) ?: pages.pages.firstOrNull { it.parentPageId == null } ?: return
    val others = pages.pages.size - 1
    val count = if (others > 0) 2 else 1
    EditorSection(if (page.parentPageId == null) "This page" else "Address of this page", first = false) {
        ConnectedList(Modifier.testTag("publish-page-address")) {
            PageAddressRow(editor, page, publish.currentSiteBase, live, index = 0, count = count, scheme = publish.currentSiteScheme)
            if (others > 0) {
                val opens = live && publish.opensAllPageAddresses
                ShareListRow(
                    1, count,
                    headline = if (live) "$others more published ${if (others == 1) "page" else "pages"}" else "$others more ${if (others == 1) "page" else "pages"}",
                    supporting = AnnotatedString(
                        if (live) "Their addresses: Workspace settings → Public site"
                        else "Their addresses come from their titles. Change them in Workspace settings → Public site once published.",
                    ),
                    leading = { LeadTile(PublishSymbols.List) },
                    trailing = if (opens) ({ Icon(ShareSymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) }) else null,
                    onClick = if (opens) publish::openAllPageAddresses else null,
                    tall = true,
                    modifier = Modifier.testTag("publish-more-pages"),
                )
            }
        }
    }
}

/**
 * One page with its full address (§11.2): the top page opens at the site's own address; the others show their
 * address, "Set by hand", what forwards here, and an edit action (the whole row) for those who may change them. While
 * edited, the row is the field with Done, the forwarding note and the "kept when the title changes" note.
 */
@Composable
internal fun PageAddressRow(editor: PageAddressEditor, page: PageAddress, siteBase: String, live: Boolean, index: Int, count: Int, indent: Dp = 0.dp, scheme: String = "https") {
    if (page.parentPageId == null) {
        ShareListRow(
            index, count,
            headline = page.title.ifBlank { "Untitled" },
            supporting = addressMarked("`$scheme://$siteBase`\nThe top page opens at the site’s own address"),
            leading = { LeadTile(PublishSymbols.Home) },
            tall = true,
            modifier = Modifier.padding(start = indent).testTag("page-address-${page.pageId}"),
        )
        return
    }
    if (editor.editingPageId == page.pageId) {
        val error = editor.error(page)
        Column(Modifier.fillMaxWidth().padding(start = indent)) {
            SegmentedTextField(
                value = editor.text,
                onValueChange = editor::updateText,
                label = "Address of ${page.title.ifBlank { "Untitled" }}: $siteBase",
                index = index,
                count = count,
                placeholder = addressFromTitle(page.title),
                error = error?.let(::plainAddressText),
                onSubmit = { editor.save(siteBase, live) },
                trailing = { ShareIconButton(PublishSymbols.Check, "Done", { editor.save(siteBase, live) }, glyph = 20.dp, modifier = Modifier.testTag("page-address-done")) },
                fieldModifier = Modifier.testTag("page-address-field"),
            )
            val typed = editor.text.ifEmpty { addressFromTitle(page.title) }
            val shownNow = page.publishedPath ?: page.path
            if (live && typed != shownNow && error == null) {
                ShareNote(addressMarked("The old address `$scheme://$siteBase$shownNow` will forward to the new one."), PublishSymbols.AltRoute, modifier = Modifier.testTag("page-address-forwards"))
            }
            ShareNote(addressMarked("Kept when the title changes. Use `${addressFromTitle(page.title)}` or clear it to follow the title again."), PublishSymbols.PushPin)
        }
        return
    }
    val lines = buildList {
        add("`$scheme://$siteBase${page.path}`")
        page.formerAddress?.takeIf { it != siteBase + page.path }?.let { add("`$scheme://$it` forwards here") }
        if (live && page.publishedPath != null && page.publishedPath != page.path) add("Readers still see `/${page.publishedPath}` until the next publish; then it forwards")
        if (page.pinned) add("Set by hand: stays when the title changes")
    }
    val editable = editor.pages?.editable == true
    ShareListRow(
        index, count,
        headline = page.title.ifBlank { "Untitled" },
        supporting = addressMarked(lines.joinToString("\n")),
        tags = if (page.pinned) ({ ShareTag("Set by hand", TagTone.Tertiary, icon = ShareSymbols.Edit) }) else null,
        leading = { LeadTile(PublishSymbols.Description, corner = 12.dp) },
        trailing = if (editable) ({ ShareIconButton(ShareSymbols.Edit, "Edit the address of ${page.title}", { editor.startEdit(page) }, glyph = 20.dp, modifier = Modifier.testTag("page-address-edit-${page.pageId}")) }) else null,
        onClick = if (editable) ({ editor.startEdit(page) }) else null,
        tall = true,
        modifier = Modifier.padding(start = indent).testTag("page-address-${page.pageId}"),
    )
}

/**
 * A site that went offline because its workspace lost the address (§11.6): the Offline row with "Lost <host>", what
 * was lost when, the last version, and how to put it back.
 */
@Composable
internal fun OfflineSiteStatus(publish: SharePublishState, publication: Publication, workspaceName: String?) {
    val offline = publication.offline ?: return
    val latest = publish.latestVersion
    val name = workspaceName ?: "This workspace"
    ConnectedList(Modifier.testTag("publish-offline")) {
        ShareListRow(
            0, 1,
            headline = "Offline",
            tags = { ShareTag("Lost ${offline.host}") },
            supporting = addressMarked(
                "$name lost `${offline.host}/${offline.path}` on ${publish.date(offline.sinceEpochMillis)}" +
                    (latest?.let { "\nLast version ${it.label} · published ${publish.date(it.createdAtEpochMillis)}" } ?: ""),
            ),
            leading = { LeadTile(PublishSymbols.PublicOff) },
            tall = true,
        )
    }
    val elsewhere = if (publish.choosesAddress) " or an address granted to $name" else ""
    ShareNote(addressMarked("Its versions, settings and page addresses are kept. Publish it again on `${publish.prefixOf(null)}`$elsewhere."), ShareSymbols.History)
}
