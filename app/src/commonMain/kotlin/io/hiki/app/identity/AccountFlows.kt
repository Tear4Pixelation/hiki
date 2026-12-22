package io.hiki.app.identity

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import io.hiki.app.accounts.AccountBackend
import io.hiki.app.accounts.AppSignInState
import io.hiki.app.accounts.IdentityStatus
import io.hiki.app.accounts.ServerCheck
import io.hiki.app.accounts.ServerSummary
import io.hiki.app.accounts.SignInFailure
import io.hiki.app.accounts.initialsOf
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.icons.IdentitySymbols
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.icons.PropertySymbols
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

// The app's account screens (ui-login.md §4 "App screens", ui-app-identity.md §4): first run, Add server (address →
// server found → waiting for the browser → signed in) and the sign-in card.

// ---------------------------------------------------------------------------------------------------------------
// First run.

/**
 * First run (ui-login.md "First run", decided: rows): "Welcome to Hiki", "Where should your pages live?", and two
 * connected 72 dp rows that act on tap. [deviceWord] is "computer" or "phone".
 */
@Composable
internal fun FirstRunScreen(deviceWord: String, onLocalOnly: () -> Unit, onConnect: () -> Unit) {
    BoxWithConstraints {
        val width = AccountWidth.of(maxWidth)
        val compact = width == AccountWidth.Compact
        AccountWindow(compact = compact) {
            val rows: @Composable () -> Unit = {
                val tone = if (compact) phoneRowTone() else paneItemTone()
                SegmentedGroup(Modifier.searchEntrance(2, Unit)) {
                    ConnectedRow(
                        index = 0, count = 2,
                        headline = "Use Hiki on this $deviceWord only",
                        supporting = "Your pages stay on this $deviceWord. You can connect to a server later.",
                        tone = tone,
                        onClick = onLocalOnly,
                        leading = { RowIconCircle(if (deviceWord == "phone") IdentitySymbols.Smartphone else IdentitySymbols.Computer) },
                        trailing = { Icon(PropertySymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        modifier = Modifier.testTag("first-run-local"),
                    )
                    ConnectedRow(
                        index = 1, count = 2,
                        headline = "Connect to a server",
                        supporting = "Sync between your devices and work with others.",
                        tone = tone,
                        onClick = onConnect,
                        leading = { RowIconCircle(MaterialSymbols.Dns) },
                        trailing = { Icon(PropertySymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        modifier = Modifier.testTag("first-run-connect"),
                    )
                }
            }
            val header: @Composable () -> Unit = {
                Column {
                    // The app logo: 64 dp, 20 dp corners, "H" 30 sp bold in primaryContainer.
                    SquareAvatar("H", image = null, size = 64.dp, corner = 20.dp, initialsSize = 30.sp, modifier = Modifier.searchEntrance(0, Unit))
                    Spacer(Modifier.height(24.dp))
                    TitleBlock(
                        "Welcome to Hiki",
                        AnnotatedString("Where should your pages live?"),
                        compact = compact,
                        modifier = Modifier.searchEntrance(1, Unit),
                    )
                }
            }
            if (compact) {
                PhonePage(onBack = null, container = null, actionsKey = null, actions = null) {
                    header()
                    Spacer(Modifier.height(32.dp))
                    rows()
                }
            } else {
                CenteredScroll {
                    Column(Modifier.width(560.dp)) {
                        header()
                        Spacer(Modifier.height(32.dp))
                        rows()
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Add server.

/** The Add server steps, in order (for the slide direction). */
internal sealed class AddServerStep(override val order: Int, override val key: Any) : FlowStep {
    data object Address : AddServerStep(0, "address")

    data class Found(val server: ServerCheck.Found) : AddServerStep(1, "found")

    data class Waiting(val state: AppSignInState.WaitingForBrowser?) : AddServerStep(2, "waiting")

    data class Failed(val reason: SignInFailure) : AddServerStep(2, "failed-${reason::class.simpleName}")

    data class SignedIn(val state: AppSignInState.SignedIn) : AddServerStep(3, "signed-in")
}

/**
 * The Add server flow's state (ui-login.md §4 "Add server and sign in"): the address and its check, the server found,
 * then the browser sign-in through [AccountBackend.beginSignIn] (whose [AccountBackend.signInState] drives the rest).
 */
internal class AddServerFlow(private val backend: AccountBackend, private val scope: CoroutineScope, initialAddress: String = "") {
    var address by mutableStateOf(initialAddress)
    var isChecking by mutableStateOf(false)
        internal set

    /** The last check's refusal (shown in the field) or the `http://` warning ([ServerCheck.Found] with insecureHttp). */
    var problem by mutableStateOf<ServerCheck?>(null)
        internal set

    var found by mutableStateOf<ServerCheck.Found?>(null)
        internal set

    /** True once "Continue in browser" was pressed; [AccountBackend.signInState] tells the rest. */
    var browserStarted by mutableStateOf(false)
        internal set

    private var checkJob: Job? = null

    fun onAddressChange(text: String) {
        address = text
        if (problem != null) problem = null
    }

    /** "Continue": `GET /api/v1/health` with the indeterminate indicator and "Checking <host>…". */
    fun check() {
        if (isChecking || address.isBlank()) return
        problem = null
        checkJob = scope.launch {
            isChecking = true
            val result = try {
                backend.checkServer(address)
            } finally {
                isChecking = false
            }
            when {
                result is ServerCheck.Found && result.insecureHttp -> problem = result
                result is ServerCheck.Found -> found = result
                else -> problem = result
            }
        }
    }

    /** "Continue anyway" after the `http://` warning. */
    fun continueAnyway() {
        (problem as? ServerCheck.Found)?.let { warned ->
            problem = null
            found = warned
        }
    }

    /** "Continue in browser" and "Try again". */
    fun continueInBrowser() {
        val server = found ?: return
        browserStarted = true
        backend.beginSignIn(server)
    }

    /** Back one step: from the browser states to "Server found", from there to the address. */
    fun back() {
        when {
            browserStarted -> {
                backend.resetSignIn()
                browserStarted = false
            }
            found != null -> found = null
        }
    }

    /** "Change" on the server identity: back to the address step (the address kept). */
    fun changeServer() {
        if (browserStarted) backend.resetSignIn()
        browserStarted = false
        found = null
    }

    /** Leaves the flow: stops a running check or sign-in. */
    fun cancel() {
        checkJob?.cancel()
        if (browserStarted) backend.resetSignIn()
        browserStarted = false
    }

    /** The current step from this state and the backend's [signIn] state. */
    fun step(signIn: AppSignInState): AddServerStep {
        val server = found ?: return AddServerStep.Address
        if (!browserStarted) return AddServerStep.Found(server)
        return when (signIn) {
            is AppSignInState.WaitingForBrowser -> AddServerStep.Waiting(signIn)
            is AppSignInState.Failed -> AddServerStep.Failed(signIn.reason)
            is AppSignInState.SignedIn -> AddServerStep.SignedIn(signIn)
            AppSignInState.NotSignedIn -> AddServerStep.Waiting(null)
        }
    }
}

/** The field's error line for a refused check (ui-login.md §4 "Errors"), or null. */
internal fun serverCheckText(check: ServerCheck?): String? = when (check) {
    null, is ServerCheck.Found -> null
    ServerCheck.InvalidAddress -> "Enter the server's address, e.g. hiki.example.com"
    is ServerCheck.Unreachable -> "Can't reach ${check.host}. Check the address and your connection"
    is ServerCheck.CertificateNotTrusted -> "The server's certificate isn't trusted"
    ServerCheck.NotHiki -> "This isn't a Hiki server"
    ServerCheck.SetupRequired -> "This server isn't set up yet. Ask its admin"
    ServerCheck.LocalMode -> "This server has no accounts (local mode)"
    is ServerCheck.ServerTooOld -> "The server runs Hiki ${check.version ?: "(an older version)"}, too old for this app"
    is ServerCheck.AppTooOld -> "This app is too old for the server (Hiki ${check.version ?: "newer"}). Update it"
    is ServerCheck.AlreadyConnected -> "You're already connected to ${check.name}"
    is ServerCheck.InsecurePublicAddress -> "Use https for servers on the internet"
}

/** The status page texts of a failed browser sign-in: title, line, the 40 dp icon (or null). */
internal data class FailureTexts(val title: String, val line: AnnotatedString, val icon: androidx.compose.ui.graphics.vector.ImageVector?, val action: String)

internal fun failureTexts(reason: SignInFailure, knownUsername: String?): FailureTexts = when (reason) {
    SignInFailure.Cancelled -> FailureTexts("Sign-in cancelled", AnnotatedString("Sign-in was cancelled in the browser."), IdentitySymbols.BlockSize40, "Try again")
    SignInFailure.TimedOut -> FailureTexts("Sign-in timed out", AnnotatedString("Nothing came back within 10 minutes."), IdentitySymbols.TimerOffSize40, "Try again")
    is SignInFailure.DifferentAccount -> FailureTexts(
        "That's a different account",
        buildAnnotatedString {
            append("The pages on this device belong to ")
            withStyle(SpanStyle(fontWeight = FontWeight.Medium)) { append("@${reason.expectedUsername}") }
            append(". Sign in as @${reason.expectedUsername} to keep syncing them.")
        },
        null,
        "Sign in as @${reason.expectedUsername}",
    )
    is SignInFailure.RateLimited -> FailureTexts(
        "Too many attempts",
        AnnotatedString(
            "Too many attempts from your network." + (reason.retryAfterSeconds?.let { seconds -> " Try again in ${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}." } ?: " Try again later."),
        ),
        null,
        "Try again",
    )
    is SignInFailure.BrowserUnavailable -> FailureTexts("No browser opened", AnnotatedString("Open this address in a browser to sign in:"), null, "Try again")
    SignInFailure.NotAvailable -> FailureTexts("Sign in on the server's page", AnnotatedString("This app signs in on the server's own page."), null, "Try again")
    is SignInFailure.Error -> FailureTexts("Sign-in didn't work", AnnotatedString("Something went wrong. Try again."), null, "Try again")
}

/** "Sign in on the page that opened, then approve <device>." */
internal fun waitingLine(state: AppSignInState.WaitingForBrowser?, loginHint: String? = null): AnnotatedString {
    val device = state?.deviceName
    return AnnotatedString(
        when {
            loginHint != null -> "Sign in as @$loginHint on the page that opened" + (device?.let { ", then approve $it." } ?: ".")
            device != null -> "Sign in on the page that opened, then approve $device."
            else -> "Sign in on the page that opened, then approve this device."
        },
    )
}

/** The account row of "You're signed in": 40 dp avatar, display name, @username, in one lone segment. */
@Composable
internal fun AccountRow(displayName: String, username: String, modifier: Modifier = Modifier, tone: androidx.compose.ui.graphics.Color = paneItemTone()) {
    Segment(RoundedCornerShape(16.dp), tone, modifier.testTag("account-row")) {
        UserAvatar(initialsOf(displayName.ifBlank { username }))
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(displayName.ifBlank { username }, style = IdentityText.headline(), color = MaterialTheme.colorScheme.onSurface)
            Text("@$username", style = IdentityText.supporting(), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * "Getting your workspaces" under the account row: indeterminate while the first sync of the opened workspace runs,
 * full once it is up to date. (The page count of the mockup needs the feed's progress, which the seam doesn't carry.)
 */
@Composable
internal fun WorkspacesProgress(status: IdentityStatus?) {
    val ready = status is IdentityStatus.UpToDate
    Column(Modifier.fillMaxWidth()) {
        Text(
            if (ready) "Your workspaces are ready" else "Getting your workspaces…",
            style = IdentityText.note(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp).padding(top = 16.dp),
        )
        Spacer(Modifier.height(12.dp))
        if (ready) {
            LinearProgressIndicator(progress = { 1f }, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
        } else {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("workspaces-progress"))
        }
    }
}

/** The 48 dp indeterminate circular indicator (4 dp track), centred, 24 dp above it. */
@Composable
internal fun WaitingIndicator() {
    Box(Modifier.fillMaxWidth().padding(top = 24.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(modifier = Modifier.size(48.dp).testTag("waiting-indicator"), strokeWidth = 4.dp)
    }
}

/** A 40 dp status icon in `onSurfaceVariant`, centred, 24 dp above it. */
@Composable
internal fun StatusIcon(icon: androidx.compose.ui.graphics.vector.ImageVector) {
    Box(Modifier.fillMaxWidth().padding(top = 24.dp), contentAlignment = Alignment.Center) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(40.dp))
    }
}

/** Where Add server was opened: first run (full window, Back to first run) or Settings / the card's Change. */
internal enum class AddServerOrigin { FirstRun, Settings, SignInCard }

/**
 * The full-window Add server flow (ui-login.md §4): two connected zones on wide windows, stacked on medium ones, the
 * pinned bottom column on phones. [onDone] opens the signed-in server's workspace; [onCancel] leaves the flow;
 * [onOpenSettings] for "You're already connected".
 */
@Composable
internal fun AddServerScreen(
    flow: AddServerFlow,
    backend: AccountBackend,
    origin: AddServerOrigin,
    identityStatus: IdentityStatus?,
    onDone: (AppSignInState.SignedIn) -> Unit,
    onCancel: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val signIn by backend.signInState.collectAsState()
    val step = flow.step(signIn)
    val addressFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { addressFocus.requestFocus() } }
    BoxWithConstraints {
        val width = AccountWidth.of(maxWidth)
        val compact = width == AccountWidth.Compact
        val server = (step as? AddServerStep.Found)?.server ?: flow.found
        val overline = when (step) {
            is AddServerStep.SignedIn -> "Signed in to"
            is AddServerStep.Found -> "Server"
            else -> "Signing in to"
        }
        val canChange = step is AddServerStep.Found || step is AddServerStep.Failed
        val serverName = server?.let { it.name ?: it.host }
        val leaveOrBack: () -> Unit = {
            when (step) {
                AddServerStep.Address -> {
                    flow.cancel()
                    onCancel()
                }
                is AddServerStep.Waiting -> flow.back()
                else -> flow.back()
            }
        }

        // The header block: title and intro (and the back arrow on phones).
        val header: @Composable (AddServerStep) -> Unit = { shown ->
            val (title, line) = when (shown) {
                AddServerStep.Address -> "Connect to a server" to AnnotatedString("Your server's admin gives you its address.")
                is AddServerStep.Found -> "Sign in with your browser" to AnnotatedString("You sign in on the server's own page, where your password manager works. Hiki never sees your password.")
                is AddServerStep.Waiting -> "Waiting for your browser…" to waitingLine(shown.state)
                is AddServerStep.Failed -> failureTexts(shown.reason, null).let { it.title to it.line }
                is AddServerStep.SignedIn -> "You're signed in" to null
            }
            TitleBlock(title, line, compact = compact)
        }

        // The form zone: the field and its notes, the status, the account row, and the actions (not on phones).
        val form: @Composable (AddServerStep, Boolean) -> Unit = { shown, withActions ->
            Column(Modifier.fillMaxWidth()) {
                var itemIndex = 0
                val entrance: @Composable () -> Modifier = { Modifier.searchEntrance(itemIndex++, shown.key) }
                when (shown) {
                    AddServerStep.Address -> {
                        val warning = flow.problem as? ServerCheck.Found
                        SegmentedTextField(
                            value = flow.address,
                            onValueChange = flow::onAddressChange,
                            label = "Server address",
                            placeholder = "hiki.example.com",
                            index = 0, count = 1,
                            error = serverCheckText(flow.problem),
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Go,
                            onSubmit = flow::check,
                            modifier = entrance(),
                            fieldModifier = Modifier.focusRequester(addressFocus).testTag("server-address"),
                        )
                        if (flow.isChecking) {
                            Spacer(Modifier.height(8.dp))
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("checking-indicator"))
                            GroupNote("Checking ${hostPreview(flow.address)}…")
                        }
                        if (warning != null) {
                            Spacer(Modifier.height(16.dp))
                            IdentityBanner(
                                "This connection isn't encrypted (http). Only continue if the server is on your own network.",
                                BannerTone.Warning,
                                icon = IdentitySymbols.LockOpen,
                                modifier = entrance(),
                            )
                        }
                    }
                    is AddServerStep.Found -> Unit
                    is AddServerStep.Waiting -> Box(entrance()) { WaitingIndicator() }
                    is AddServerStep.Failed -> {
                        val texts = failureTexts(shown.reason, null)
                        texts.icon?.let { icon -> Box(entrance()) { StatusIcon(icon) } }
                        (shown.reason as? SignInFailure.BrowserUnavailable)?.let { unavailable ->
                            SelectionContainer(entrance()) {
                                Text(unavailable.url, style = IdentityText.supporting(), color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp))
                            }
                        }
                    }
                    is AddServerStep.SignedIn -> {
                        val account = shown.state.server.account
                        if (account != null) AccountRow(account.displayName, account.username, modifier = entrance(), tone = if (compact) phoneRowTone() else paneItemTone())
                        Box(entrance()) { WorkspacesProgress(identityStatus) }
                    }
                }
                if (withActions) {
                    Spacer(Modifier.height(24.dp))
                    Box(entrance()) { AddServerActions(flow, shown, origin, leaveOrBack, onDone, onOpenSettings) }
                }
            }
        }

        val identity: (@Composable () -> Unit)? = if (serverName != null && server != null && step !is AddServerStep.Address) {
            { ServerIdentity(overline, serverName, server.host, onChange = if (canChange) flow::changeServer else null) }
        } else {
            null
        }

        AccountWindow(compact) {
            when (width) {
                AccountWidth.Expanded -> CenteredScroll {
                    TwoZoneCard(
                        header = { SlidingContent(step) { shown -> header(shown) } },
                        identity = identity,
                        form = { EnteringContent(step) { shown -> form(shown, true) } },
                    )
                }
                AccountWidth.Medium -> CenteredScroll {
                    StackedCard(
                        header = { SlidingContent(step) { shown -> header(shown) } },
                        form = { EnteringContent(step) { shown -> form(shown, true) } },
                    )
                    if (identity != null) {
                        Spacer(Modifier.height(AccountLayoutMetrics.IdentityGap))
                        Box(Modifier.width(AccountLayoutMetrics.RightZoneWidth).padding(start = AccountLayoutMetrics.PaddingHorizontal + 16.dp, end = AccountLayoutMetrics.PaddingHorizontal)) { identity() }
                    }
                }
                AccountWidth.Compact -> PhonePage(
                    onBack = if (origin == AddServerOrigin.FirstRun || step != AddServerStep.Address) leaveOrBack else null,
                    container = if (server != null && serverName != null && step !is AddServerStep.Address) {
                        { ServerContainer(overline, serverName, server.host, onChange = if (canChange) flow::changeServer else null) }
                    } else {
                        null
                    },
                    actionsKey = step.key,
                    actions = { AddServerActions(flow, step, origin, leaveOrBack, onDone, onOpenSettings) },
                ) {
                    SlidingContent(step) { shown ->
                        Column {
                            header(shown)
                            Spacer(Modifier.height(24.dp))
                            form(shown, false)
                        }
                    }
                }
            }
        }
    }
}

/** The step's action row: Back/Cancel (text, start) and the main action (filled, end). */
@Composable
private fun AddServerActions(
    flow: AddServerFlow,
    step: AddServerStep,
    origin: AddServerOrigin,
    leaveOrBack: () -> Unit,
    onDone: (AppSignInState.SignedIn) -> Unit,
    onOpenSettings: () -> Unit,
) {
    when (step) {
        AddServerStep.Address -> {
            val warning = flow.problem as? ServerCheck.Found
            ActionRow(
                start = { QuietButton(if (origin == AddServerOrigin.FirstRun) "Back" else "Cancel", onClick = leaveOrBack) },
                end = {
                    if (flow.problem is ServerCheck.AlreadyConnected) QuietButton("Open settings", onClick = onOpenSettings)
                    if (warning != null) {
                        MainActionButton("Continue anyway", onClick = flow::continueAnyway, modifier = Modifier.testTag("continue-anyway"))
                    } else {
                        MainActionButton("Continue", onClick = flow::check, enabled = !flow.isChecking && flow.address.isNotBlank(), modifier = Modifier.testTag("continue"))
                    }
                },
            )
        }
        is AddServerStep.Found -> ActionRow(
            start = { QuietButton("Back", onClick = flow::back) },
            end = { MainActionButton("Continue in browser", onClick = flow::continueInBrowser, trailingIcon = DatabaseSymbols.OpenInNew, modifier = Modifier.testTag("continue-in-browser")) },
        )
        is AddServerStep.Waiting -> ActionRow(
            start = { QuietButton("Cancel", onClick = { step.state?.cancel() ?: flow.back() }, modifier = Modifier.testTag("cancel-sign-in")) },
            end = { QuietButton("Open browser again", onClick = { step.state?.reopenBrowser() }, leadingIcon = DatabaseSymbols.OpenInNew, enabled = step.state != null) },
        )
        is AddServerStep.Failed -> ActionRow(
            start = { QuietButton("Cancel", onClick = flow::back) },
            end = { MainActionButton(failureTexts(step.reason, null).action, onClick = flow::continueInBrowser, modifier = Modifier.testTag("try-again")) },
        )
        is AddServerStep.SignedIn -> ActionRow(
            end = { MainActionButton("Done", onClick = { onDone(step.state) }, modifier = Modifier.testTag("done")) },
        )
    }
}

/** The host part of what was typed, for "Checking hiki.home.arpa…". */
internal fun hostPreview(address: String): String =
    address.trim().substringAfter("://").substringBefore('/').substringBefore('?').ifEmpty { address.trim() }

// ---------------------------------------------------------------------------------------------------------------
// The sign-in card (ui-app-identity.md §4, alternative A: the identity below the card).

/** Why the card shows (the first state's texts). */
internal enum class SignInCardReason {
    /** "Not signed in yet": a server without a session that never signed in here. */
    NotSignedInYet,

    /** "You signed out": after a deliberate Sign out. */
    SignedOut,
}

/** The sign-in card's states, in order. */
internal sealed class SignInCardStep(override val order: Int, override val key: Any) : FlowStep {
    data object Start : SignInCardStep(0, "start")

    data class Waiting(val state: AppSignInState.WaitingForBrowser?) : SignInCardStep(1, "waiting")

    data class Failed(val reason: SignInFailure) : SignInCardStep(2, "failed-${reason::class.simpleName}")

    data class SignedIn(val state: AppSignInState.SignedIn) : SignInCardStep(3, "signed-in")
}

internal fun signInCardStep(state: AppSignInState, started: Boolean): SignInCardStep = when (state) {
    AppSignInState.NotSignedIn -> if (started) SignInCardStep.Waiting(null) else SignInCardStep.Start
    is AppSignInState.WaitingForBrowser -> SignInCardStep.Waiting(state)
    is AppSignInState.Failed -> SignInCardStep.Failed(state.reason)
    is AppSignInState.SignedIn -> SignInCardStep.SignedIn(state)
}

// ---------------------------------------------------------------------------------------------------------------
// Select account or server.

/**
 * "Select account or server" (the user, 2026-11-18: a signed-out test server that no longer exists reopened on every
 * start and the sign-in card led nowhere else): shown instead of the sign-in card when the open account is signed out
 * and the device has something else to open. Rows as in Settings → Servers and accounts (server avatar, name, "host ·
 * @username", a "Signed out" tag), one per account on this device ([accounts], the signed-out one included; tapping a
 * signed-out one shows its sign-in card, and its trailing delete removes it from this device), then "This computer" /
 * "This phone" when the device has its own workspaces ([deviceWord] non-null), then "Add server". Only the user's own
 * accounts on this device show. Laid out like first run.
 */
@Composable
internal fun AccountChooserScreen(
    accounts: List<ServerSummary>,
    /** "computer" or "phone" when this device has its own workspaces; null hides the row. */
    deviceWord: String?,
    onOpen: (ServerSummary) -> Unit,
    onRemove: (ServerSummary) -> Unit,
    onOpenThisDevice: () -> Unit,
    onAddServer: (() -> Unit)?,
) {
    BoxWithConstraints {
        val compact = AccountWidth.of(maxWidth) == AccountWidth.Compact
        AccountWindow(compact = compact) {
            val rows: @Composable () -> Unit = {
                val tone = if (compact) phoneRowTone() else paneItemTone()
                val count = accounts.size + (if (deviceWord != null) 1 else 0) + (if (onAddServer != null) 1 else 0)
                SegmentedGroup(Modifier.searchEntrance(1, Unit).testTag("account-chooser")) {
                    accounts.forEachIndexed { index, account ->
                        val username = account.account?.username ?: account.signedOut?.username
                        val signedIn = isSignedIn(account)
                        ConnectedRow(
                            index = index, count = count,
                            headline = account.displayName,
                            supporting = listOfNotNull(account.host, username?.let { "@$it" }).joinToString(" · "),
                            tone = tone,
                            leading = { ServerAvatar(initialsOf(account.displayName), ServerAvatarSize.Row) },
                            trailing = {
                                if (signedIn) {
                                    Icon(PropertySymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp))
                                } else {
                                    Tag("Signed out", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
                                    Spacer(Modifier.width(4.dp))
                                    IconButton(onClick = { onRemove(account) }, modifier = Modifier.testTag("account-chooser-remove-${account.accountKey}")) {
                                        Icon(MaterialSymbols.Delete, contentDescription = "Remove ${account.displayName} from this device", modifier = Modifier.size(20.dp))
                                    }
                                }
                            },
                            onClick = { onOpen(account) },
                            modifier = Modifier.testTag("account-chooser-${account.accountKey}"),
                        )
                    }
                    if (deviceWord != null) {
                        ConnectedRow(
                            index = accounts.size, count = count,
                            headline = "This $deviceWord",
                            supporting = "Pages saved on this $deviceWord",
                            tone = tone,
                            leading = { RowIconCircle(if (deviceWord == "phone") IdentitySymbols.Smartphone else IdentitySymbols.Computer) },
                            trailing = { Icon(PropertySymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) },
                            onClick = onOpenThisDevice,
                            modifier = Modifier.testTag("account-chooser-this-device"),
                        )
                    }
                    if (onAddServer != null) {
                        ConnectedRow(
                            index = count - 1, count = count,
                            headline = "Add server",
                            tone = tone,
                            leading = { RowIconCircle(MaterialSymbols.Dns) },
                            trailing = { Icon(PropertySymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) },
                            onClick = onAddServer,
                            modifier = Modifier.testTag("account-chooser-add-server"),
                        )
                    }
                }
            }
            val header: @Composable () -> Unit = {
                TitleBlock("Select account or server", null, compact = compact, modifier = Modifier.searchEntrance(0, Unit))
            }
            if (compact) {
                PhonePage(onBack = null, container = null, actionsKey = null, actions = null) {
                    header()
                    Spacer(Modifier.height(32.dp))
                    rows()
                }
            } else {
                CenteredScroll {
                    Column(Modifier.width(560.dp)) {
                        header()
                        Spacer(Modifier.height(32.dp))
                        rows()
                    }
                }
            }
        }
    }
}

/**
 * The sign-in card: "Sign in" / "You signed out" with **Sign in with browser**, then the approved browser states.
 * [onSignIn] starts (and "Try again" restarts) the browser sign-in; [onChange] opens Add server at the address step;
 * [onDone] opens the workspace. [webSignIn]: the web app's "Sign in" goes to the server's `/login` instead.
 * [onBack] (a back arrow above the card) returns to "Select account or server" ([AccountChooserScreen]) when the card
 * was opened from there.
 */
@Composable
internal fun SignInCardScreen(
    reason: SignInCardReason,
    serverName: String,
    host: String,
    username: String?,
    state: AppSignInState,
    started: Boolean,
    identityStatus: IdentityStatus?,
    onSignIn: () -> Unit,
    onCancel: () -> Unit,
    onChange: () -> Unit,
    onDone: () -> Unit,
    webSignIn: Boolean = false,
    /** Back to "Select account or server"; null when the card was not opened from there. */
    onBack: (() -> Unit)? = null,
) {
    val step = signInCardStep(state, started)
    val back = onBack?.takeIf { step is SignInCardStep.Start || step is SignInCardStep.Failed }
    BoxWithConstraints {
        val width = AccountWidth.of(maxWidth)
        val compact = width == AccountWidth.Compact
        val overline = when {
            step is SignInCardStep.SignedIn -> "Signed in to"
            reason == SignInCardReason.SignedOut && (step is SignInCardStep.Start || (step as? SignInCardStep.Failed)?.reason is SignInFailure.DifferentAccount) -> "Signed out of"
            else -> "Signing in to"
        }
        val showsChange = (step is SignInCardStep.Start || step is SignInCardStep.Failed) && !webSignIn // the web app has its home server only
        val signInLabel = if (webSignIn) "Sign in" else "Sign in with browser"

        val texts: (SignInCardStep) -> Pair<String, AnnotatedString?> = { shown ->
            when (shown) {
                SignInCardStep.Start -> if (reason == SignInCardReason.SignedOut) {
                    "You signed out" to AnnotatedString("Your pages wait on this device until you sign in.")
                } else {
                    "Sign in" to AnnotatedString(if (webSignIn) "You sign in on the server's page." else "You sign in on the server's page in your browser.")
                }
                is SignInCardStep.Waiting -> "Waiting for your browser…" to waitingLine(shown.state)
                is SignInCardStep.Failed -> failureTexts(shown.reason, username).let { it.title to it.line }
                is SignInCardStep.SignedIn -> "You're signed in" to null
            }
        }
        val body: @Composable (SignInCardStep) -> Unit = { shown ->
            when (shown) {
                SignInCardStep.Start -> Unit
                is SignInCardStep.Waiting -> WaitingIndicator()
                is SignInCardStep.Failed -> {
                    failureTexts(shown.reason, username).icon?.let { StatusIcon(it) }
                    (shown.reason as? SignInFailure.BrowserUnavailable)?.let { unavailable ->
                        SelectionContainer {
                            Text(unavailable.url, style = IdentityText.supporting(), color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.padding(16.dp))
                        }
                    }
                }
                is SignInCardStep.SignedIn -> {
                    val account = shown.state.server.account
                    Spacer(Modifier.height(24.dp))
                    if (account != null) AccountRow(account.displayName, account.username, tone = if (compact) phoneRowTone() else paneItemTone())
                    WorkspacesProgress(identityStatus)
                }
            }
        }
        val actions: @Composable (SignInCardStep) -> Unit = { shown ->
            when (shown) {
                SignInCardStep.Start -> ActionRow(end = {
                    MainActionButton(signInLabel, onClick = onSignIn, trailingIcon = if (webSignIn) null else DatabaseSymbols.OpenInNew, modifier = Modifier.testTag("sign-in-with-browser"))
                })
                is SignInCardStep.Waiting -> ActionRow(
                    start = { QuietButton("Cancel", onClick = { shown.state?.cancel() ?: onCancel() }, modifier = Modifier.testTag("cancel-sign-in")) },
                    end = { QuietButton("Open browser again", onClick = { shown.state?.reopenBrowser() }, leadingIcon = DatabaseSymbols.OpenInNew, enabled = shown.state != null) },
                )
                is SignInCardStep.Failed -> ActionRow(end = {
                    MainActionButton(failureTexts(shown.reason, username).action, onClick = onSignIn, trailingIcon = DatabaseSymbols.OpenInNew, modifier = Modifier.testTag("try-again"))
                })
                is SignInCardStep.SignedIn -> ActionRow(end = { MainActionButton("Done", onClick = onDone, modifier = Modifier.testTag("done")) })
            }
        }

        AccountWindow(compact) {
            if (compact) {
                PhonePage(
                    onBack = back,
                    container = { ServerContainer(overline, serverName, host, onChange = if (showsChange) onChange else null) },
                    actionsKey = step.key,
                    actions = { actions(step) },
                ) {
                    SlidingContent(step) { shown ->
                        Column {
                            val (title, line) = texts(shown)
                            TitleBlock(title, line, compact = true, modifier = Modifier.searchEntrance(0, Unit))
                            body(shown)
                        }
                    }
                }
            } else {
                CenteredScroll {
                    Column(Modifier.widthIn(max = AccountLayoutMetrics.RightZoneWidth)) {
                        if (back != null) {
                            QuietButton("All accounts", onClick = back, leadingIcon = io.hiki.app.icons.SearchSymbols.ArrowBack, modifier = Modifier.testTag("sign-in-card-back"))
                            Spacer(Modifier.height(8.dp))
                        }
                        SimpleCard(Modifier.searchEntrance(0, Unit)) {
                            SlidingContent(step) { shown ->
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = AccountLayoutMetrics.PaddingHorizontal, vertical = AccountLayoutMetrics.PaddingVertical),
                                ) {
                                    val (title, line) = texts(shown)
                                    TitleBlock(title, line, compact = false)
                                    body(shown)
                                    Spacer(Modifier.height(24.dp))
                                    actions(shown)
                                }
                            }
                        }
                        Spacer(Modifier.height(AccountLayoutMetrics.IdentityGap))
                        // The identity never moves; its avatar is on the card's text edge (24 + 16 dp).
                        Box(
                            Modifier
                                .width(AccountLayoutMetrics.RightZoneWidth)
                                .padding(start = AccountLayoutMetrics.PaddingHorizontal + 16.dp, end = AccountLayoutMetrics.PaddingHorizontal)
                                .searchEntrance(1, Unit),
                        ) {
                            ServerIdentity(overline, serverName, host, onChange = if (showsChange) onChange else null)
                        }
                    }
                }
            }
        }
    }
}
