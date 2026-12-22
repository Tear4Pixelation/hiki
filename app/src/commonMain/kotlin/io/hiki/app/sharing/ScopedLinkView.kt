package io.hiki.app.sharing

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.identity.IdentityText
import io.hiki.app.identity.SegmentedTextField
import io.hiki.core.accounts.LinkSessionResponse

/*
 * The scoped link view (hiki/docs/ui-share.md §4, A25 step 5): the web app for a link holder. The pieces here are the
 * path rules, the session's view model, and the scoped chrome: the rail's plain header and its "Visitor" footer,
 * the not-connected banner, the name prompt (G-SH4), and the hidden-reference label.
 */

/** What the address asks for (§4): a link's token (`/s/<token>`) or an opened link (`/s/l/<linkId>`). */
sealed interface LinkPath {
    data class Token(val token: String) : LinkPath
    data class Opened(val linkId: String) : LinkPath
}

/** Parses a path: `/s/<token>` → [LinkPath.Token], `/s/l/<linkId>` → [LinkPath.Opened]; anything else → null. */
fun linkPathOf(path: String): LinkPath? {
    val parts = path.trim('/').split('/').filter { it.isNotEmpty() }
    return when {
        parts.size == 3 && parts[0] == "s" && parts[1] == "l" -> LinkPath.Opened(parts[2])
        parts.size == 2 && parts[0] == "s" && parts[1] != "l" -> LinkPath.Token(parts[1])
        else -> null
    }
}

/** The address a link session shows (`history.replaceState`, §4): `/s/l/<linkId>`, so the token never stays visible. */
fun openedLinkPath(linkId: String): String = "/s/l/$linkId"

/** The header the web app sends on a link session's requests (the server refuses a tab whose cookie changed link). */
fun expectUserHeader(linkId: String): Pair<String, String> = "Hiki-Expect-User" to "l:$linkId"

/**
 * One link session's state (§4): the link's workspace and level, the anonymous holder's name (G-SH4), whether the
 * name prompt has been answered, the connection, and revocation.
 */
class ScopedLinkSession(val session: LinkSessionResponse) {
    var displayName: String? by mutableStateOf(session.displayName)
    var namePromptAnswered: Boolean by mutableStateOf(session.displayName != null)
    var connected: Boolean by mutableStateOf(true)
    var revoked: Boolean by mutableStateOf(false)

    val anonymous: Boolean get() = session.kind == "link"
    val canEdit: Boolean get() = levelOfWire(session.level) >= io.hiki.core.access.AccessLevel.Edit

    /** "Lukas (visitor)" or "Visitor" (§4 footer, presence, history; [io.hiki.core.sync.linkGuestName]). */
    val shownName: String get() = io.hiki.core.sync.linkGuestName(displayName)

    /** The name prompt shows on the first edit of an anonymous Can edit holder, once (open question 7: on the first edit). */
    fun asksNameBeforeEdit(): Boolean = anonymous && canEdit && !namePromptAnswered
}

/** The rail header (§4): the workspace's 32 dp avatar and name, not a button (no switcher, no unfold icon). */
@Composable
fun ScopedRailHeader(workspaceName: String, modifier: Modifier = Modifier) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = modifier.fillMaxWidth().height(48.dp).padding(start = 12.dp, end = 4.dp).testTag("scoped-rail-header")) {
        PlaceAvatar(workspaceName, size = 32.dp)
        Text(workspaceName, style = ShareText.zoneTitle(), color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** The rail's section label for the link's tree (§4): "Shared with you". */
const val SCOPED_SECTION_LABEL: String = "Shared with you"

/** The anonymous footer (§4): a `person` circle, "Visitor", "Not signed in", and **Sign in**. */
@Composable
fun ScopedRailFooter(link: ScopedLinkSession, onSignIn: () -> Unit, modifier: Modifier = Modifier) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp).testTag("scoped-rail-footer")) {
        PersonAvatar("", anonymous = true)
        Column(Modifier.weight(1f)) {
            Text(link.shownName, style = IdentityText.headline(), color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("Not signed in", style = IdentityText.supporting(), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        InlineTextButton("Sign in", onSignIn, color = MaterialTheme.colorScheme.primary, modifier = Modifier.testTag("scoped-sign-in"))
    }
}

/** Not connected (§4): `cloud_off`, "Not connected. Changes will be lost if you close this tab.", **Retry**. */
@Composable
fun NotConnectedBanner(onRetry: () -> Unit, horizontalPadding: androidx.compose.ui.unit.Dp, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().padding(start = horizontalPadding, end = horizontalPadding, bottom = 8.dp).testTag("not-connected-banner")) {
        ShareBanner("Not connected. Changes will be lost if you close this tab.", ShareSymbols.CloudOff, ShareBannerTone.Warning) {
            InlineTextButton("Retry", onRetry)
        }
    }
}

/**
 * The name prompt (§4, G-SH4): "Your name", the lede, one field **Name**; **Stay "Visitor"** and **Continue**.
 * [onContinue] gets the trimmed name (1–40 characters).
 */
@Composable
fun NamePromptDialog(onStay: () -> Unit, onContinue: (String) -> Unit) {
    var name by remember { mutableStateOf("") }
    val trimmed = name.trim()
    val error = if (trimmed.length > 40) "Use at most 40 characters" else null
    ShareSmallDialogFrame(
        title = "Your name",
        onDismiss = onStay,
        testTag = "name-prompt",
        actions = {
            DialogTextButton("Stay \"Visitor\"", onStay)
            ConfirmButton("Continue", { if (trimmed.isNotEmpty() && error == null) onContinue(trimmed) }, modifier = Modifier.testTag("name-continue"))
        },
    ) {
        DialogLede("Others on this page see it. It's kept until you close this tab.")
        Spacer(Modifier.height(16.dp))
        SegmentedTextField(
            value = name,
            onValueChange = { name = it },
            label = "Name",
            index = 0,
            count = 1,
            error = error,
            onSubmit = { if (trimmed.isNotEmpty() && error == null) onContinue(trimmed) },
            fieldModifier = Modifier.testTag("name-field"),
        )
    }
}

/**
 * A hidden reference (§4, A23): the author's label in `onSurfaceVariant` with a dotted underline and a 16 dp `link_off`
 * glyph, tooltip "Unavailable page"; never the target's title.
 */
@Composable
fun UnavailablePageLabel(label: String, modifier: Modifier = Modifier) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    val outline = MaterialTheme.colorScheme.outline
    ShareTooltip("Unavailable page") {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier.testTag("unavailable-page")) {
            Icon(ShareSymbols.LinkOff, contentDescription = null, tint = color, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text(
                label,
                style = IdentityText.supporting(),
                color = color,
                modifier = Modifier.drawBehind {
                    val y = size.height - 2.dp.toPx()
                    drawLine(outline, Offset(0f, y), Offset(size.width, y), strokeWidth = 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 2.dp.toPx())))
                },
            )
        }
    }
}

/** A formula over a hidden page (§4): "–" with the tooltip "Unavailable page". */
@Composable
fun UnavailableValue(modifier: Modifier = Modifier) {
    ShareTooltip("Unavailable page") { Text("–", style = IdentityText.headline(), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = modifier) }
}

/** The `info` marker of a total computed over visible items (§4, §1.8): "Calculated from pages you can see". */
@Composable
fun CalculatedFromVisibleMarker(modifier: Modifier = Modifier) {
    ShareTooltip("Calculated from pages you can see") {
        Icon(ShareSymbols.Info, contentDescription = "Calculated from pages you can see", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = modifier.size(16.dp).testTag("calculated-marker"))
    }
}

/**
 * The rail's **Shared with me** section for a signed-in holder (§4 "Signed-in holder", A25 proposed (45)): one 40 dp row
 * per kept link ("Budget" with an "Ontic Labs" tag); a click opens that workspace at the page, the trailing × removes it
 * (`forgetKeptLink`). [titleOf] names the root page when the app holds it.
 */
@Composable
fun SharedWithMeSection(links: List<io.hiki.core.accounts.KeptLinkSummary>, titleOf: (String) -> String?, onOpen: (io.hiki.core.accounts.KeptLinkSummary) -> Unit, onRemove: (io.hiki.core.accounts.KeptLinkSummary) -> Unit, modifier: Modifier = Modifier) {
    if (links.isEmpty()) return
    Column(modifier.fillMaxWidth().testTag("shared-with-me")) {
        Text("Shared with me", style = IdentityText.groupHeader(), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 6.dp))
        links.forEach { link ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp)
                    .clickable { onOpen(link) }
                    .padding(start = 12.dp, end = 4.dp)
                    .testTag("shared-with-me-${link.linkId}"),
            ) {
                Icon(ShareSymbols.Link, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
                Text(link.rootPageId?.let(titleOf) ?: "Shared page", style = ShareText.label(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                ShareTag(link.workspaceName)
                Spacer(Modifier.weight(1f))
                ShareIconButton(ShareSymbols.Close, "Remove from Shared with me", { onRemove(link) }, size = 32.dp, glyph = 18.dp)
            }
        }
    }
}
