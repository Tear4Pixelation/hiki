package io.hiki.app.sharing

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import io.hiki.app.theme.appTitle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.identity.IdentityText
import io.hiki.core.accounts.AccessExplanationResponse
import io.hiki.core.accounts.AccessImpactRow
import io.hiki.core.accounts.AccessReasonKinds
import io.hiki.core.accounts.AccessReasonRow
import io.hiki.core.accounts.SubjectKinds

/*
 * The small dialogs over the share card (hiki/docs/ui-share.md §1.2a, §1.5, §1.6; also used by §4 and §5): M3 dialogs
 * on `surfaceContainerHigh`, 28 dp corners, 440 dp wide (560 dp wide variant), at most the window minus 24 dp at the top
 * and bottom. The headline and the actions stay pinned and the body scrolls between them; while it scrolls, 1 dp
 * `outlineVariant` dividers show under the headline's 16 dp gap and over the actions, with 8 dp to the body's clip edge.
 */

/**
 * A small dialog with its own scrim (32 %, a click dismisses): [title] (24/32, 16 dp in; with [icon] a 40 dp tile
 * above it), [body] scrolling, [actions] pinned at the end (the first action may carry `Modifier.weight` to sit at the
 * start). [wide] makes it 560 dp. [docked] (phones): full width at the bottom, top corners only, its content above the
 * navigation bar (docs/ui-iterations.md §2: phone dialogs dock above the keyboard).
 */
@Composable
internal fun ShareSmallDialogFrame(
    title: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    wide: Boolean = false,
    icon: ImageVector? = null,
    iconTone: TileTone = TileTone.Secondary,
    testTag: String = "share-small-dialog",
    docked: Boolean = false,
    actions: @Composable RowScope.() -> Unit,
    body: @Composable ColumnScope.() -> Unit,
) {
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f))
            // A tap on the scrim dismisses; a gesture, not `clickable`, so the scrim doesn't merge the card's semantics
            // (its paneTitle can't be merged: queries over the merged tree failed).
            .pointerInput(onDismiss) { detectTapGestures { onDismiss() } },
        contentAlignment = if (docked) Alignment.BottomCenter else Alignment.Center,
    ) {
        val width = if (docked) maxWidth else minOf(if (wide) ShareMetrics.WideDialogWidth else ShareMetrics.SmallDialogWidth, maxWidth - ShareMetrics.SmallDialogMargin * 2)
        val maxHeight = if (docked) maxHeight - ShareMetrics.SmallDialogMargin else maxHeight - ShareMetrics.SmallDialogMargin * 2
        val scroll = rememberScrollState()
        val scrolls = scroll.maxValue > 0
        val shape = if (docked) RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp) else RoundedCornerShape(28.dp)
        Column(
            modifier
                .width(width)
                .heightIn(max = maxHeight)
                .shadow(3.dp, shape)
                .clip(shape)
                .background(ShareTones.smallDialog())
                .pointerInput(Unit) { detectTapGestures { } }
                .then(if (docked) Modifier.windowInsetsPadding(androidx.compose.foundation.layout.WindowInsets.navigationBars) else Modifier)
                .padding(top = 24.dp, bottom = if (docked) 16.dp else 24.dp)
                .semantics { paneTitle = title }
                .testTag(testTag),
        ) {
            // The headline carries its 16 dp gap; with a scrolling body the divider sits under it.
            Column(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 16.dp)) {
                if (icon != null) LeadTile(icon, iconTone, corner = 12.dp, modifier = Modifier.padding(start = 16.dp, bottom = 16.dp))
                Text(title, style = MaterialTheme.typography.appTitle, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.padding(horizontal = 16.dp).testTag("$testTag-title"))
            }
            if (scrolls) {
                Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outlineVariant))
                Spacer(Modifier.height(8.dp))
            }
            Box(Modifier.weight(1f, fill = false)) {
                CompositionLocalProvider(LocalShareRowTone provides ShareTones.smallDialogRow()) {
                    Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(horizontal = 24.dp).testTag("$testTag-body"), content = body)
                }
                ShareScrollbar(scroll, trackInset = 2.dp, modifier = Modifier.align(Alignment.TopEnd))
            }
            if (scrolls) {
                Spacer(Modifier.height(8.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outlineVariant))
                Spacer(Modifier.height(16.dp))
            } else {
                Spacer(Modifier.height(24.dp))
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp).testTag("$testTag-actions"),
                content = actions,
            )
        }
    }
}

/** A dialog's lede: 14/20 `onSurfaceVariant`, 16 dp in, with **bold** parts in `onSurface`. */
@Composable
internal fun DialogLede(text: String, modifier: Modifier = Modifier) {
    Text(
        boldMarked(text, MaterialTheme.colorScheme.onSurface),
        style = IdentityText.supporting(),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp),
    )
}

/** The confirming action: a FilledTonalButton ([destructive]: `errorContainer`, as Discard). */
@Composable
internal fun ConfirmButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    destructive: Boolean = false,
    icon: ImageVector? = null,
    /** A row's trailing tonal button (the reference's `.citem .btn.tonal`: 16 dp sides) instead of a dialog action's 24. */
    compact: Boolean = false,
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    FilledTonalButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        colors = if (destructive) ButtonDefaults.filledTonalButtonColors(containerColor = colors.errorContainer, contentColor = colors.onErrorContainer) else ButtonDefaults.filledTonalButtonColors(),
        contentPadding = when {
            icon != null -> PaddingValues(start = 12.dp, end = 16.dp)
            compact -> PaddingValues(horizontal = 16.dp)
            else -> ButtonDefaults.ContentPadding
        },
    ) {
        if (icon != null) {
            androidx.compose.material3.Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(text, style = ShareText.label())
    }
}

/** A dismissing or alternative action: a TextButton ([error]: an error-coloured alternative at the start). */
@Composable
internal fun DialogTextButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, error: Boolean = false) {
    TextButton(onClick = onClick, modifier = modifier, contentPadding = PaddingValues(horizontal = 12.dp)) {
        Text(text, style = ShareText.label(), color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Why (§1.5)

/** A reason's glyph by kind. */
private fun reasonIcon(reason: AccessReasonRow): ImageVector = when (reason.kind) {
    AccessReasonKinds.ADMIN, AccessReasonKinds.ORG_ADMIN, AccessReasonKinds.OWNER -> ShareSymbols.AdminPanelSettings
    AccessReasonKinds.ROLE -> if (reason.cap != null && reason.roleName == null) ShareSymbols.Tune else ShareSymbols.Badge
    AccessReasonKinds.ENTRY -> ShareSymbols.Share
    AccessReasonKinds.TYPE_SHARE -> ShareSymbols.Category
    AccessReasonKinds.LINK -> audienceIcon(reason.audience ?: "")
    AccessReasonKinds.GUEST_REACH -> ShareSymbols.Person
    // ui-groups.md §2.4: a group reason's tile is the group glyph.
    AccessReasonKinds.GROUP -> ShareSymbols.Group
    AccessReasonKinds.PERSON_RESTRICTED, AccessReasonKinds.BLOCKED -> ShareSymbols.Lock
    else -> ShareSymbols.Info
}

/**
 * A reason's headline and support line (§1.5): "Can edit via Projects" / "Shared with Ben on Projects by Jan, 3
 * October"; "Admin via Ontic"; "Viewer in Ontic Labs" / "The role alone gives can view"; "Guest of Ontic Labs" / "Sees
 * 3 pages: this page and its 2 subpages".
 */
internal fun reasonText(reason: AccessReasonRow, explanation: AccessExplanationResponse, workspaceName: String, organizationName: String?, titleOf: (String) -> String?): Pair<String, String> {
    val forMembers = explanation.subject.kind == SubjectKinds.WORKSPACE_MEMBERS
    val who = explanation.name.takeIf { explanation.subject.kind == SubjectKinds.USER }?.let(::firstName)
    return when (reason.kind) {
        AccessReasonKinds.ORG_ADMIN -> "Admin via ${organizationName ?: reason.subjectName ?: "the organization"}" to "Owners and admins of ${organizationName ?: "the organization"} administer every page in its workspaces"
        AccessReasonKinds.ADMIN -> "Admin in $workspaceName" to "Admins have full access to every page"
        AccessReasonKinds.OWNER -> "Owner of $workspaceName" to "The owner has full access to every page"
        AccessReasonKinds.ROLE -> if (forMembers) {
            "${reason.roleName}s: ${levelPhrase(reason.level)}" to when {
                reason.roleName == "Admin" -> "Always"
                reason.cap != null -> "Limited to ${levelPhrase(reason.cap)} ${if (reason.capSource?.inherited == true) viaPhrase(reason.capSource, titleOf) else "on this page and its subpages"}"
                reason.roleName == "Editor" -> "Editors may share in $workspaceName (workspace setting)"
                else -> "Their role"
            }
        } else {
            "${reason.roleName} in $workspaceName" to when {
                reason.cap != null -> "Members are limited to ${levelPhrase(reason.cap)} ${if (reason.capSource?.inherited == true) viaPhrase(reason.capSource, titleOf) else "on this page"}"
                else -> "The role alone gives ${levelPhrase(reason.level)}"
            }
        }
        AccessReasonKinds.ENTRY -> {
            val where = if (reason.source?.inherited == true) viaPhrase(reason.source, titleOf) else "set here"
            val on = if (reason.source?.inherited == true) "on ${reason.source?.pageId?.let(titleOf) ?: "a parent page"}" else "on this page"
            val by = listOfNotNull(reason.setByName?.let { "by $it" }, reason.setAt?.let(::dayMonth)).joinToString(", ")
            "${levelLabel(reason.level)} $where" to listOfNotNull(if (who != null) "Shared with $who $on" else "Shared $on", by.takeIf { it.isNotEmpty() }).joinToString(" ")
        }
        AccessReasonKinds.TYPE_SHARE -> "${levelLabel(reason.level)} via the type ${reason.typeName}" to "Every ${reason.typeName} page is shared; changed in the type's sharing"
        AccessReasonKinds.LINK -> {
            val conditions = listOfNotNull("Password".takeIf { reason.hasPassword == true }, reason.expiresAt?.let { "Until ${dayMonth(it)}" })
            "${levelLabel(reason.level)} ${if (reason.source?.inherited == true) viaPhrase(reason.source, titleOf) else "set here"}" to
                (listOf(audienceLong(reason.audience ?: "", organizationName)) + conditions).joinToString(" · ")
        }
        AccessReasonKinds.GUEST_REACH -> {
            val pages = reason.pagesVisible ?: 0
            "Guest of $workspaceName" to if (pages > 1) "Sees ${pagesCount(pages)}: this page and its ${pages - 1} subpage${if (pages - 1 == 1) "" else "s"}" else "Sees ${pagesCount(pages)}"
        }
        AccessReasonKinds.DESCRIPTION_PAGE -> "Type description page" to "Its access follows the type"
        // ui-groups.md §2.4: "Can edit via Engineering · Lea is in Engineering; shared with it on Projects".
        AccessReasonKinds.GROUP -> {
            val group = reason.subjectName ?: "a group"
            val on = if (reason.source?.inherited == true) "on ${reason.source?.pageId?.let(titleOf) ?: "a parent page"}" else "on this page"
            "${levelLabel(reason.level)} via $group" to if (who != null) "$who is in $group; shared with it $on" else "Shared with $group $on"
        }
        AccessReasonKinds.PERSON_RESTRICTED -> "No access" to "${who ?: "They"} ${if (who != null) "is" else "are"} restricted here, even through groups"
        AccessReasonKinds.BLOCKED -> "Blocked" to "Blocked in $workspaceName: nothing gives access while it lasts"
        else -> "No access" to "Nothing gives access here"
    }
}

/** The why dialog (§1.5): reasons with 40 dp tonal tiles, **Decides** on the decisive one, a note, Done. */
@Composable
internal fun WhyDialog(state: ShareDialogState, dialog: ShareSmallDialog.Why) {
    val response = state.response
    ShareSmallDialogFrame(
        title = dialog.explanation?.let { explanation -> if (dialog.subject == null && explanation.subject.kind != "admins") whyTitle(null, explanation.level) else dialog.title } ?: dialog.title,
        onDismiss = state::closeSmallDialog,
        testTag = "share-why",
        actions = { ConfirmButton("Done", state::closeSmallDialog, modifier = Modifier.testTag("share-why-done")) },
    ) {
        val explanation = dialog.explanation
        if (explanation == null) {
            DialogLede("Checking…")
            return@ShareSmallDialogFrame
        }
        val reasons = explanation.reasons
        ConnectedList {
            reasons.forEachIndexed { index, reason ->
                val (headline, support) = reasonText(reason, explanation, response?.members?.workspaceName ?: "", state.organizationName, state.titleOf)
                ShareListRow(
                    index = index,
                    count = reasons.size,
                    headline = headline,
                    tags = if (reason.decides) ({ ShareTag("Decides", TagTone.Primary) }) else null,
                    supporting = AnnotatedString(support),
                    leading = { LeadTile(reasonIcon(reason)) },
                    modifier = Modifier.testTag("share-why-reason-$index"),
                )
            }
        }
        dialog.note?.let { ShareNote(AnnotatedString(it), ShareSymbols.Info) }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Longest link lifetime (§1.7)

/** "1 day", "90 days": the server's longest link lifetime. */
internal fun lifetimeDays(days: Int): String = if (days == 1) "1 day" else "$days days"

/**
 * The server's longest link lifetime (§1.7, the user 2026-11-30): a link without an expiry, or with a later one, can't
 * be saved; "Expire on <date>" (the latest allowed day in the account's date format) saves it expiring then.
 */
@Composable
internal fun LinkLifetimeLimitDialog(state: ShareDialogState, dialog: ShareSmallDialog.LinkLifetimeLimit) {
    val date = io.hiki.app.settings.HikiDateTime.date(io.hiki.app.settings.HikiDateTime.dayOf(dialog.latest))
    ShareSmallDialogFrame(
        title = "Links expire on this server",
        onDismiss = state::closeSmallDialog,
        testTag = "share-lifetime",
        actions = {
            DialogTextButton("Cancel", state::closeSmallDialog, modifier = Modifier.testTag("share-lifetime-cancel"))
            ConfirmButton("Expire on $date", state::confirmLifetimeLimit, modifier = Modifier.testTag("share-lifetime-confirm"))
        },
    ) {
        DialogLede("This server lets links last at most ${lifetimeDays(dialog.maxDays)}.")
    }
}

// ---------------------------------------------------------------------------------------------------------------
// What changes (§1.6)

/** "Full access → no access · 3 pages". */
internal fun impactText(row: AccessImpactRow): String {
    val pages = row.pagesLost + row.pagesChanged
    return "${levelLabel(row.before)} → ${levelPhrase(row.after)}${if (pages > 0) " · ${pagesCount(pages)}" else ""}"
}

/** "Keeps can edit, shared via Projects". */
internal fun keepsText(level: String, why: String, source: io.hiki.core.accounts.EntrySourceRef?, titleOf: (String) -> String?): String = when (why) {
    AccessReasonKinds.ENTRY -> "Keeps ${levelPhrase(level)}, shared ${if (source?.inherited == true) viaPhrase(source, titleOf) else "on this page"}"
    else -> "Keeps ${levelPhrase(level)}"
}

/**
 * What changes (§1.6, 560 dp): the lede, the lock-yourself-out banner, What changes (you first, your row in
 * `errorContainer`), No change, "Counts only pages you can see", and Cancel / Restrict — or Restrict anyway / Cancel /
 * **Keep my access** when you'd lock yourself out.
 */
@Composable
internal fun WhatChangesDialog(state: ShareDialogState, dialog: ShareSmallDialog.WhatChanges) {
    val preview = dialog.preview
    val self = preview != null && preview.lowersOwnAccess
    val lostAll = self && (preview!!.you.after == WireLevels.NONE || preview.you.pagesLost > 0)
    val pageText = pageWithSubpages(state.page.title, preview?.subtreePages ?: state.response?.subtreePages ?: 1).replaceFirst(state.page.title, "**${state.page.title}**")
    ShareSmallDialogFrame(
        title = dialog.title,
        onDismiss = state::closeSmallDialog,
        wide = true,
        testTag = "share-what-changes",
        actions = {
            if (self) {
                DialogTextButton(if (lostAll) "Restrict anyway" else "${dialog.confirmLabel} anyway", { state.confirmWhatChanges(keepMyAccess = false) }, error = true, modifier = Modifier.testTag("share-preview-anyway"))
                Spacer(Modifier.weight(1f))
                DialogTextButton("Cancel", state::closeSmallDialog)
                ConfirmButton("Keep my access", { state.confirmWhatChanges(keepMyAccess = true) }, modifier = Modifier.testTag("share-preview-keep"))
            } else {
                DialogTextButton("Cancel", state::closeSmallDialog)
                ConfirmButton(dialog.confirmLabel, { state.confirmWhatChanges(keepMyAccess = false) }, modifier = Modifier.testTag("share-preview-confirm"))
            }
        },
    ) {
        DialogLede(dialog.lede + if (self) " **Keep my access** adds you with full access first." else "")
        if (preview == null) return@ShareSmallDialogFrame
        if (lostAll) {
            ShareBanner(
                "You'll lose access to $pageText." + if (preview.ownAccessFromRole) " Your access comes from your role, so only an admin can give it back." else "",
                ShareSymbols.Lock,
                ShareBannerTone.Error,
                modifier = Modifier.padding(top = 16.dp).testTag("share-preview-lockout"),
            )
        } else if (preview.losesOwnShareRight) {
            ShareBanner("You'll no longer be able to change who has access to ${state.page.title}", ShareSymbols.Warning, ShareBannerTone.Warning, modifier = Modifier.padding(top = 16.dp))
        }
        val changes = buildList {
            if (preview.lowersOwnAccess || preview.you.before != preview.you.after) add(preview.you)
            addAll(preview.changes)
        }
        if (changes.isNotEmpty()) {
            Column(Modifier.padding(top = 16.dp)) {
                GroupHead("What changes")
                ConnectedList {
                    changes.forEachIndexed { index, row ->
                        val mine = row.you
                        ShareListRow(
                            index = index,
                            count = changes.size,
                            headline = if (mine) "You" else row.name,
                            supporting = AnnotatedString(impactText(row)),
                            leading = { PersonAvatar(state.response?.you?.name?.takeIf { mine } ?: row.name) },
                            tone = if (mine && self) MaterialTheme.colorScheme.errorContainer else shareRowTone(),
                            contentColor = if (mine && self) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.testTag(if (mine) "share-preview-you" else "share-preview-change-$index"),
                        )
                    }
                }
            }
        }
        val organization = state.organizationName
        val unchangedCount = preview.unchanged.size + if (organization != null) 1 else 0
        if (preview.unchanged.isNotEmpty()) {
            Column(Modifier.padding(top = 16.dp)) {
                GroupHead("No change")
                ConnectedList {
                    preview.unchanged.forEachIndexed { index, row ->
                        ShareListRow(
                            index = index,
                            count = unchangedCount,
                            headline = row.name,
                            supporting = AnnotatedString(keepsText(row.level, row.why, row.source, state.titleOf)),
                            leading = { PersonAvatar(row.name) },
                        )
                    }
                    if (organization != null) {
                        ShareListRow(
                            index = unchangedCount - 1,
                            count = unchangedCount,
                            headline = "Admins via $organization",
                            supporting = AnnotatedString("Keep full access"),
                            leading = { PlaceAvatar(organization, organization = true) },
                        )
                    }
                }
            }
        }
        ShareNote(AnnotatedString("Counts only pages you can see"), ShareSymbols.Info)
    }
}

/** The small dialog that is open over the card, if any. */
@Composable
internal fun ShareSmallDialogHost(state: ShareDialogState) {
    when (val dialog = state.smallDialog) {
        is ShareSmallDialog.Why -> WhyDialog(state, dialog)
        is ShareSmallDialog.WhatChanges -> WhatChangesDialog(state, dialog)
        is AgentWhyDialog -> AgentWhyDialogView(state, dialog)
        is ShareSmallDialog.LinkLifetimeLimit -> LinkLifetimeLimitDialog(state, dialog)
        null -> Unit
    }
}

