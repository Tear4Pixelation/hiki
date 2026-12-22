package io.hiki.app.sharing

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import io.hiki.app.theme.appTitle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.ShareSymbols
import io.hiki.core.accounts.TemplateImportRequest
import io.hiki.core.accounts.TemplateImportResponse
import io.hiki.core.accounts.TemplatePreviewResponse
import io.hiki.core.accounts.TemplateRefusals
import io.hiki.core.accounts.TemplateTarget
import io.hiki.core.accounts.TemplateTargetsResponse
import io.hiki.core.sync.SyncApi
import io.hiki.storage.accounts.AccountApiResult
import io.hiki.storage.accounts.AccountHttpApi
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLPathPart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/*
 * Importing a template link (docs/accounts.md A26, ui-share.md §2 "As a template"): the signed-in holder opened
 * `/s/<token>`, the gate sent them to `/s/l/<linkId>` without keeping the link, and this screen shows what the template
 * holds and the workspaces they may create types in; the server copies it there (`POST …/import`), checking everything
 * again. Nothing of the source workspace is shown (the server sends names and counts only).
 */

/** `GET /api/v1/templates/targets`: the caller's workspaces where they may create types. */
const val TEMPLATE_TARGETS_PATH: String = "${SyncApi.PREFIX}/templates/targets"

/** The server side of [TemplateImportScreen] for one template link. */
interface TemplateLinkBackend {
    /** Names and counts of the template ([ShareCall.NotFound]: the link doesn't work, or not for this user). */
    suspend fun preview(): ShareCall<TemplatePreviewResponse>

    /** The caller's workspaces where they may create types. */
    suspend fun targets(): ShareCall<TemplateTargetsResponse>

    /** Copies the template into [workspaceId]. */
    suspend fun importInto(workspaceId: String): ShareCall<TemplateImportResponse>
}

/** The real [TemplateLinkBackend] on the server of [api] (the web app's cookie). */
class HttpTemplateLinkBackend(private val api: AccountHttpApi, linkId: String) : TemplateLinkBackend {
    private val base = "${SyncApi.PREFIX}/templates/${linkId.encodeURLPathPart()}"

    private fun <Value> answer(result: AccountApiResult<Value>): ShareCall<Value> = when (result) {
        is AccountApiResult.Success -> ShareCall.Ok(result.value)
        is AccountApiResult.SessionEnded -> ShareCall.SignedOut
        is AccountApiResult.Refused -> when (result.status) {
            404 -> ShareCall.NotFound
            429 -> ShareCall.RateLimited(result.retryAfterSeconds ?: 60)
            else -> ShareCall.Refused(result.error ?: "notPossible", result.reason)
        }
        is AccountApiResult.Unreachable -> ShareCall.Offline
    }

    override suspend fun preview(): ShareCall<TemplatePreviewResponse> = answer(api.getJson("$base/preview", TemplatePreviewResponse.serializer()))

    override suspend fun targets(): ShareCall<TemplateTargetsResponse> = answer(api.getJson(TEMPLATE_TARGETS_PATH, TemplateTargetsResponse.serializer()))

    override suspend fun importInto(workspaceId: String): ShareCall<TemplateImportResponse> = answer(
        api.sendJson(HttpMethod.Post, "$base/import", TemplateImportRequest.serializer(), TemplateImportRequest(workspaceId), TemplateImportResponse.serializer()),
    )
}

/** The import screen's state; call [load] once. */
@Stable
class TemplateImportState(private val backend: TemplateLinkBackend, private val scope: CoroutineScope) {
    /** Null while loading. */
    var preview: TemplatePreviewResponse? by mutableStateOf(null)
        private set
    var targets: List<TemplateTarget> by mutableStateOf(emptyList())
        private set
    var selected: TemplateTarget? by mutableStateOf(null)

    /** The link doesn't work (anymore, or for this user): "This link no longer works". */
    var gone: Boolean by mutableStateOf(false)
        private set
    var importing: Boolean by mutableStateOf(false)
        private set
    var imported: TemplateImportResponse? by mutableStateOf(null)
        private set
    var error: String? by mutableStateOf(null)
        private set

    fun load() {
        scope.launch {
            when (val call = backend.preview()) {
                is ShareCall.Ok -> preview = call.value
                else -> {
                    gone = true
                    return@launch
                }
            }
            targets = (backend.targets() as? ShareCall.Ok)?.value?.targets.orEmpty()
            // The personal workspace first if there is one: the common case for a template from someone else.
            selected = targets.firstOrNull { it.personal } ?: targets.firstOrNull()
        }
    }

    fun import() {
        val target = selected ?: return
        if (importing) return
        importing = true
        error = null
        scope.launch {
            val call = backend.importInto(target.workspaceId)
            importing = false
            when (call) {
                is ShareCall.Ok -> imported = call.value
                ShareCall.NotFound -> gone = true
                is ShareCall.Refused -> error = when (call.reason) {
                    TemplateRefusals.NEEDS_SCHEMA_EDIT -> "You can't add types to ${target.name}. Pick another workspace."
                    "overQuota" -> "${target.name} is full. Its admins can free space."
                    else -> "Couldn't add it. Try again."
                }
                else -> error = call.failureText() ?: "Couldn't add it. Try again."
            }
        }
    }
}

/**
 * The template link's import screen: an M3 dialog card on `surfaceContainer` (the share dialog's small dialogs: 28 dp
 * corners, 24 dp padding, headline 24/32, actions at the end with Cancel as a TextButton and the confirm FilledTonal).
 * Body: what it includes (a connected list, one row per type), then **Add to** with the workspaces as radio rows.
 */
@Composable
fun TemplateImportScreen(state: TemplateImportState, onClose: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxSize().background(colors.surfaceContainer).padding(24.dp), contentAlignment = Alignment.Center) {
        CompositionLocalProvider(LocalShareRowTone provides ShareTones.zoneRow()) {
            Column(
                Modifier
                    .widthIn(max = 560.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(28.dp))
                    .background(ShareTones.zone())
                    .testTag("template-import"),
            ) {
                when {
                    state.gone -> ImportMessage(
                        "This link no longer works",
                        "Whoever shared it stopped sharing it, or it expired. Ask them for a new link.",
                        onClose,
                    )
                    state.imported != null -> state.imported?.let { done ->
                        val first = done.types.firstOrNull()?.name ?: "The template"
                        val more = done.types.size - 1
                        ImportMessage(
                            "Added to ${done.workspaceName}",
                            "$first${if (more > 0) " and ${typesCount(more)}" else ""} ${if (more > 0) "are" else "is"} in ${done.workspaceName} now. Nothing stays connected to the original.",
                            onClose,
                        )
                    }
                    else -> ImportForm(state, onClose)
                }
            }
        }
    }
}

@Composable
private fun ImportMessage(title: String, body: String, onClose: () -> Unit) {
    Column(Modifier.padding(24.dp)) {
        Text(title, style = MaterialTheme.typography.appTitle, color = MaterialTheme.colorScheme.onSurface)
        Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 16.dp))
        Row(Modifier.fillMaxWidth().padding(top = 24.dp), horizontalArrangement = Arrangement.End) {
            FilledTonalButton(onClick = onClose, modifier = Modifier.testTag("template-import-done")) { Text("Done", style = ShareText.label()) }
        }
    }
}

@Composable
private fun ImportForm(state: TemplateImportState, onClose: () -> Unit) {
    val preview = state.preview
    val first = preview?.types?.firstOrNull()
    Column(Modifier.padding(top = 24.dp)) {
        Text(
            if (first == null) "Add a template" else "Add ${first.name} to a workspace",
            style = MaterialTheme.typography.appTitle,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 24.dp),
        )
        Text(
            "A copy of its properties and formulas. Nothing stays connected to the original.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 16.dp),
        )
        Column(
            Modifier.weight(1f, fill = false).heightIn(max = 520.dp).verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, top = 24.dp),
        ) {
            if (preview == null) return@Column
            GroupHead("Included")
            ConnectedList {
                preview.types.forEachIndexed { index, type ->
                    ShareListRow(
                        index = index,
                        count = preview.types.size,
                        headline = type.name,
                        supporting = AnnotatedString("${countOf(type.propertyCount, "property", "properties")}, ${countOf(type.formulaCount, "formula", "formulas")}"),
                        leading = { LeadTile(ShareSymbols.Category, if (index == 0) TileTone.Secondary else TileTone.Tertiary) },
                    )
                }
            }
            if (preview.omittedProperties > 0) {
                ShareNote(
                    AnnotatedString("${countOf(preview.omittedProperties, "property uses", "properties use")} other types and ${if (preview.omittedProperties == 1) "isn't" else "aren't"} included"),
                    ShareSymbols.Info,
                )
            }
            Column(Modifier.padding(top = 24.dp)) {
                GroupHead("Add to")
                if (state.targets.isEmpty()) {
                    ShareBanner("You can't add types to any of your workspaces. Ask an admin of one to let you change types.", ShareSymbols.Info, ShareBannerTone.Info, modifier = Modifier.testTag("template-import-no-targets"))
                } else {
                    ConnectedList {
                        state.targets.forEachIndexed { index, target ->
                            val chosen = state.selected?.workspaceId == target.workspaceId
                            ShareListRow(
                                index = index,
                                count = state.targets.size,
                                headline = target.name,
                                supporting = AnnotatedString(if (target.personal) "Personal" else target.organizationName ?: "Workspace"),
                                leading = {
                                    Icon(
                                        if (chosen) ShareSymbols.RadioChecked else ShareSymbols.RadioUnchecked,
                                        contentDescription = null,
                                        tint = if (chosen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(20.dp),
                                    )
                                },
                                onClick = { state.selected = target },
                                role = Role.RadioButton,
                                modifier = Modifier.testTag("template-import-target-${target.workspaceId}"),
                            )
                        }
                    }
                }
            }
            state.error?.let { ShareBanner(it, ShareSymbols.Error, ShareBannerTone.Error, modifier = Modifier.padding(top = 16.dp).testTag("template-import-error")) }
        }
        Row(
            Modifier.fillMaxWidth().padding(24.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onClose, contentPadding = PaddingValues(horizontal = 12.dp)) { Text("Cancel", style = ShareText.label()) }
            FilledTonalButton(
                onClick = state::import,
                enabled = state.selected != null && !state.importing && preview != null,
                modifier = Modifier.testTag("template-import-add"),
            ) { Text(if (state.importing) "Adding…" else "Add to workspace", style = ShareText.label()) }
        }
    }
}

private fun countOf(count: Int, one: String, many: String): String = "$count ${if (count == 1) one else many}"
