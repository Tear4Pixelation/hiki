package io.hiki.app.sharing

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.PropertyAccess
import io.hiki.core.accounts.CreateGuestInviteRequest
import io.hiki.core.accounts.GuestInviteCreated
import io.hiki.core.accounts.GuestInviteShare
import io.hiki.core.accounts.GuestRefusals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/*
 * Guest invites and page-level "May add agents" in the share dialog (docs/guest-accounts.md Q2 and accounts.md 17, both
 * decided 2026-11-30; decisions from mockups/guest-accounts.html, the look of the real dialog):
 * - the **agents dropdown** ("No agents" / "May add agents", alternative A): its own dropdown beside the level, on person
 *   rows (static for people allowed agents in the whole workspace), in the picker's action row and on the invite's
 *   page share;
 * - **Invite a new guest**: an unknown name typed by someone who may invite guests here offers "Invite as guest"; the
 *   invite view (in the People zone, as New agent) takes the username, the page share's level (with its Properties
 *   panel, §1.10) and agents choice, when
 *   the account is removed and when the link expires, then shows the single-use link once.
 */

// ---------------------------------------------------------------------------------------------------------------
// State

/** The invite view's state: the form, then the [created] link (shown once). */
class GuestInviteEditor(typed: String) {
    var username: String by mutableStateOf(usernameOf(typed) ?: "")
    var usernameError: String? by mutableStateOf(null)
    var level: AccessLevel by mutableStateOf(AccessLevel.View)

    /** The share's Can view / Can edit properties (ui-share.md §1.10), the guest default until chosen. */
    var propertyAccess: PropertyAccess by mutableStateOf(PropertyAccessDefaults.guest)
    var mayAddAgents: Boolean by mutableStateOf(false)

    /** The account is disabled this many days after the invite (null: never; guest-accounts.md ★Q6). */
    var removeAfterDays: Int? by mutableStateOf(REMOVE_AFTER_DEFAULT)

    /** The link's own expiry, 1–30 days. */
    var expiresInDays: Int by mutableStateOf(7)
    var busy: Boolean by mutableStateOf(false)

    /** A refusal that isn't the username's (the banner). */
    var error: String? by mutableStateOf(null)
    var created: GuestInviteCreated? by mutableStateOf(null)

    /** What was typed: the lede names it ("lukas.g isn't on Ontic"). */
    val typed: String = typed.trim().removePrefix("@")
    val scroll: ScrollState = ScrollState(0)

    companion object {
        const val REMOVE_AFTER_DEFAULT: Int = 90

        /** [text] as a username to fix, or null (an email address or anything else: they choose one). */
        fun usernameOf(text: String): String? = text.trim().removePrefix("@").lowercase().takeIf { USERNAME.matches(it) }

        private val USERNAME = Regex("^[a-z0-9._-]{3,32}$")
    }
}

/** "Invite a new guest" from the share dialog (guest-accounts.md Q2): the invite view and its calls. */
class ShareGuestInvites(private val dialog: ShareDialogState, private val scope: CoroutineScope) {
    /** The invite view, open in the People zone (null: the picker and Who has access). */
    var editor: GuestInviteEditor? by mutableStateOf(null)
        private set

    /** "Invite as guest" for the picker's unknown name. */
    fun open(typed: String) {
        dialog.openMenu = null
        editor = GuestInviteEditor(typed)
    }

    /** Back or Cancel: the picker keeps what was typed; after the link was shown, it is cleared. */
    fun close() {
        dialog.openMenu = null
        if (editor?.created != null) dialog.picker.clear()
        editor = null
    }

    /** A level pick keeps the menu open: its Properties panel follows (§1.10, as in the picker). */
    fun chooseLevel(level: AccessLevel) {
        editor?.level = level
    }

    /** The invite's Can view / Can edit properties; the menu stays open. */
    fun choosePropertyAccess(access: PropertyAccess) {
        editor?.propertyAccess = access
    }

    fun chooseAgents(on: Boolean) {
        dialog.openMenu = null
        editor?.mayAddAgents = on
    }

    /** Create invite link: the page share carries the chosen level, property access and agents choice; the link is shown once. */
    fun create() {
        val form = editor ?: return
        if (form.busy || form.created != null) return
        val username = form.username.trim()
        if (username.isNotEmpty() && GuestInviteEditor.usernameOf(username) == null) {
            form.usernameError = USERNAME_RULE
            return
        }
        form.busy = true
        form.error = null
        val now = dialog.nowMillis()
        val request = CreateGuestInviteRequest(
            username = username.ifEmpty { null },
            removeAfter = form.removeAfterDays?.let { now + it * DAY_MILLIS },
            expiresInDays = form.expiresInDays,
            share = GuestInviteShare(
                workspaceId = dialog.backend.workspaceId,
                pageId = dialog.page.pageId,
                level = form.level.wire(),
                mayAddAgents = form.mayAddAgents && dialog.agentFlagsShown,
                propertyAccess = form.propertyAccess.wireName,
            ),
        )
        scope.launch {
            val call = dialog.backend.createGuestInvite(request)
            form.busy = false
            when (call) {
                is ShareCall.Ok -> form.created = call.value
                is ShareCall.Refused -> when (val code = call.reason ?: call.error) {
                    "usernameTaken" -> form.usernameError = "That username is taken"
                    "usernameInvalid" -> form.usernameError = USERNAME_RULE
                    else -> form.error = guestInviteRefusalText(code, dialog.response?.guestsPerMember) ?: refusalText(code)
                }
                else -> form.error = call.failureText()
            }
        }
    }

    /** Copy on the link. */
    fun copy() {
        val url = editor?.created?.url ?: return
        dialog.host.copyText(url)
        scope.launch { dialog.host.showSnackbar("Invite link copied") }
    }

    private companion object {
        const val DAY_MILLIS: Long = 86_400_000L
        const val USERNAME_RULE: String = "3–32 characters: a–z, 0–9, dot, dash, underscore"
    }
}

/**
 * Why the caller can't invite a guest ([GuestRefusals]), worded for the picker's error and the invite view's banner;
 * null for codes that aren't the policy's.
 */
fun guestInviteRefusalText(code: String?, guestsPerMember: Int? = null): String? = when (code) {
    // guest-accounts.md §13 item 5 (2026-12-01): the disabled entries' reasons.
    GuestRefusals.MEMBERS_MAY_NOT_INVITE -> "Your organization doesn't let members invite guests"
    GuestRefusals.GUEST_LIMIT_REACHED ->
        if (guestsPerMember != null) "You've reached the limit of $guestsPerMember guests" else "You've reached your limit of guests"
    GuestRefusals.ADMIN_INVITES_OFF -> ADMIN_INVITES_OFF_TEXT
    GuestRefusals.MAY_NOT_INVITE -> "You can't invite guests"
    GuestRefusals.SHARE_REQUIRED -> "Invite guests from a page you share"
    else -> null
}

/** Owners and Admins while the server's "Owners and Admins may invite new people" is off (§13: People page, palette). */
const val ADMIN_INVITES_OFF_TEXT: String = "Invites by owners and admins are turned off on this server"

/** Is [text] an email address (§13: the invite row shows at once, no search; the username stays empty)? */
fun isEmailAddress(text: String): Boolean = EMAIL.matches(text.trim())

private val EMAIL = Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")

/** "No agents" / "May add agents". */
internal fun agentsLabel(on: Boolean): String = if (on) "May add agents" else "No agents"

// ---------------------------------------------------------------------------------------------------------------
// The agents dropdown (accounts.md 17, alternative A)

/**
 * The agents dropdown: the level button's look with "No agents" or "May add agents", opening [AgentsMenu]. With
 * [onClick] null it is static (people allowed agents in the whole workspace: "May add agents", the tooltip says why).
 */
@Composable
internal fun AgentsButton(on: Boolean, onClick: (() -> Unit)?, testTag: String, modifier: Modifier = Modifier, tooltip: String? = null) {
    LevelButton(agentsLabel(on), onClick = onClick, tooltip = tooltip, testTag = testTag, modifier = modifier)
}

/** The agents dropdown's menu: the two choices with what they mean, the current one selected. */
@Composable
internal fun AgentsMenu(expanded: Boolean, on: Boolean, onDismiss: () -> Unit, onPick: (Boolean) -> Unit, testTagPrefix: String) {
    HikiMenu(expanded = expanded, onDismissRequest = onDismiss) {
        group {
            item(
                text = "No agents",
                supportingText = "Their agents can't be added here",
                selected = !on,
                onClick = { onPick(false) },
                modifier = Modifier.testTag("$testTagPrefix-off"),
            )
            item(
                text = "May add agents",
                supportingText = "Their own agents can be added here and in subpages",
                selected = on,
                onClick = { onPick(true) },
                modifier = Modifier.testTag("$testTagPrefix-on"),
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// The picker's "Invite as guest" segment

/**
 * The picker's segment for a name no account has (guest-accounts.md Q2): "No account named “lukas.g”", "Invite them to
 * Ontic as a guest", and **Invite as guest**. Shaped as segment [index] of [count] of the picker.
 */
@Composable
internal fun GuestInviteSegment(state: ShareDialogState, name: String, index: Int, count: Int) {
    val colors = MaterialTheme.colorScheme
    val where = state.organizationName ?: state.serverName
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(rowShape(index, count))
            .background(shareRowTone())
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp)
            .testTag("share-picker-invite"),
    ) {
        LeadTile(ShareSymbols.SearchOff)
        Column(Modifier.weight(1f)) {
            Text("No account named “$name”", style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
            Text("Invite them to $where as a guest", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
        TextButton(
            onClick = { state.guestInvites.open(name) },
            contentPadding = PaddingValues(horizontal = 12.dp),
            modifier = Modifier.testTag("share-picker-invite-guest"),
        ) { Text("Invite as guest", style = MaterialTheme.typography.labelLarge, maxLines = 1) }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// The invite view (in the People zone, as New agent)

/** The invite view's pinned header: back and "Invite a guest" (after creating: "Invite link ready"). */
@Composable
internal fun GuestInviteHeader(state: ShareDialogState, editor: GuestInviteEditor, modifier: Modifier = Modifier) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = modifier.fillMaxWidth().heightIn(min = 40.dp).testTag("share-invite-header")) {
        ShareIconButton(ShareSymbols.ArrowBack, "Back to who has access", state.guestInvites::close, modifier = Modifier.padding(start = 8.dp).testTag("share-invite-back"))
        Text(
            if (editor.created == null) "Invite a guest" else "Invite link ready",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            modifier = Modifier.weight(1f).padding(start = 4.dp, end = 16.dp),
        )
    }
}

/** The invite view's content: the form, or the link once. */
@Composable
internal fun GuestInviteContent(state: ShareDialogState, editor: GuestInviteEditor) {
    val created = editor.created
    val colors = MaterialTheme.colorScheme
    val where = state.organizationName ?: state.serverName
    Column(Modifier.fillMaxWidth().testTag("share-invite")) {
        if (created != null) {
            GroupHead("Invite link")
            CopySegment(created.url, state.guestInvites::copy, testTag = "share-invite-url")
            ShareBanner(
                "Shown once. Copy it now and pass it on yourself; Hiki sends no email.",
                ShareSymbols.Warning,
                ShareBannerTone.Warning,
                modifier = Modifier.padding(top = 8.dp).testTag("share-invite-once"),
            )
            val facts = listOfNotNull(
                "Single use",
                "guest account",
                created.expiresAt?.let { "expires on ${dayMonth(it)}" },
                created.removeAfter?.let { "removed after ${dayMonth(it)}" },
            ).joinToString(" · ")
            val access = "${accessSummary(editor.level, editor.propertyAccess)} on **${state.page.title}**" + if (created.share?.mayAddAgents == true) ", may add agents" else ""
            ShareNote(boldMarked("$facts. When they join: $access.", colors.onSurface), ShareSymbols.Info, modifier = Modifier.testTag("share-invite-facts"))
            return@Column
        }
        // §13: opened without typing (the joined Invite button, the palette), the lede names nobody.
        val who = if (editor.typed.isEmpty()) "For someone who isn't on $where yet." else "**${editor.typed}** isn't on $where."
        Text(
            boldMarked("$who A guest account sees only what's shared with it and has no workspace of its own. Hiki sends no email, so pass the link on yourself.", colors.onSurface),
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp).testTag("share-invite-lede"),
        )
        val focus = remember(editor) { FocusRequester() }
        LaunchedEffect(editor) { if (editor.username.isEmpty()) runCatching { focus.requestFocus() } }
        io.hiki.app.identity.SegmentedTextField(
            value = editor.username,
            onValueChange = {
                editor.username = it.take(32)
                editor.usernameError = null
            },
            label = "Username",
            index = 0,
            count = 1,
            placeholder = "Empty: they choose one",
            error = editor.usernameError,
            onSubmit = state.guestInvites::create,
            fieldModifier = Modifier.focusRequester(focus).testTag("share-invite-username-input"),
            modifier = Modifier.testTag("share-invite-username"),
        )
        EditorSection("Access", first = false) {
            ConnectedList {
                ShareListRow(
                    index = 0,
                    count = 1,
                    headline = state.page.title,
                    supporting = AnnotatedString("This page and its subpages"),
                    leading = { LeadTile(MaterialSymbols.Description) },
                    wrapTrailing = true,
                    trailing = {
                        if (state.agentFlagsShown) {
                            Box {
                                AgentsButton(editor.mayAddAgents, onClick = { state.openMenu = OpenMenu.InviteAgents }, testTag = "share-invite-agents")
                                AgentsMenu(
                                    expanded = state.openMenu == OpenMenu.InviteAgents,
                                    on = editor.mayAddAgents,
                                    onDismiss = { state.openMenu = null },
                                    onPick = state.guestInvites::chooseAgents,
                                    testTagPrefix = "share-invite-agents",
                                )
                            }
                        }
                        Box(Modifier.overhangEnd(4.dp)) {
                            // §1.10: a guest is outside the workspace, so the button names the property access too.
                            LevelButton(accessSummary(editor.level, editor.propertyAccess), onClick = { state.openMenu = OpenMenu.InviteLevel }, testTag = "share-invite-level")
                            // ★Q5: a guest account never gets Full.
                            PanelLevelMenu(
                                expanded = state.openMenu == OpenMenu.InviteLevel,
                                onDismiss = { state.openMenu = null },
                                label = "Guests: at most Can edit",
                                levels = listOf(AccessLevel.Edit, AccessLevel.Comment, AccessLevel.View),
                                selected = editor.level,
                                onPick = state.guestInvites::chooseLevel,
                                access = editor.propertyAccess,
                                onAccess = state.guestInvites::choosePropertyAccess,
                            )
                        }
                    },
                    modifier = Modifier.testTag("share-invite-access"),
                )
            }
        }
        EditorSection("Remove the account", first = false) {
            ChoiceSegment {
                ShareButtonGroup(
                    options = listOf(
                        GroupOption<Int?>(null, "Never", testTag = "share-invite-remove-never"),
                        GroupOption<Int?>(30, "In 30 days", testTag = "share-invite-remove-30"),
                        GroupOption<Int?>(90, "In 90 days", testTag = "share-invite-remove-90"),
                    ),
                    selected = editor.removeAfterDays,
                    onSelect = { editor.removeAfterDays = it },
                    fullWidth = true,
                )
            }
        }
        EditorSection("Link expires", first = false) {
            ChoiceSegment {
                ShareButtonGroup(
                    options = listOf(1 to "In 1 day", 7 to "In 7 days", 30 to "In 30 days").map { (days, label) -> GroupOption(days, label, testTag = "share-invite-expiry-$days") },
                    selected = editor.expiresInDays,
                    onSelect = { editor.expiresInDays = it },
                    fullWidth = true,
                )
            }
        }
        val error = editor.error
        if (error != null) {
            ShareBanner(error, ShareSymbols.Error, ShareBannerTone.Error, modifier = Modifier.padding(top = 16.dp).testTag("share-invite-error"))
        }
    }
}

/** A connected row holding a full-width button group (the link editor's expiry segment). */
@Composable
private fun ChoiceSegment(content: @Composable () -> Unit) {
    Box(
        Modifier
            .zoneRow()
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(rowShape(0, 1))
            .background(shareRowTone())
            .padding(horizontal = 16.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) { content() }
}

/** The invite view's pinned actions: Cancel / Create invite link, then Done. */
@Composable
internal fun GuestInviteActions(state: ShareDialogState, editor: GuestInviteEditor, modifier: Modifier = Modifier) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically, modifier = modifier.fillMaxWidth().testTag("share-invite-actions")) {
        if (editor.created == null) {
            TextButton(onClick = state.guestInvites::close, contentPadding = PaddingValues(horizontal = 12.dp)) { Text("Cancel", style = MaterialTheme.typography.labelLarge) }
            FilledTonalButton(onClick = state.guestInvites::create, enabled = !editor.busy, modifier = Modifier.testTag("share-invite-create")) {
                Text("Create invite link", style = MaterialTheme.typography.labelLarge, maxLines = 1)
            }
        } else {
            FilledTonalButton(onClick = state.guestInvites::close, modifier = Modifier.testTag("share-invite-done")) { Text("Done", style = MaterialTheme.typography.labelLarge) }
        }
    }
}
