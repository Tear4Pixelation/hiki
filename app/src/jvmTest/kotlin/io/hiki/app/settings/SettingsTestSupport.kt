package io.hiki.app.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.hiki.app.accounts.ServerCheck
import io.hiki.app.accounts.SignInOutcome
import io.hiki.app.accounts.StubAccountBackend
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.data.PersistedSidebarLocalSettings
import io.hiki.app.identity.SettingsActions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking

/** The server the Settings tests sign in to. */
internal val TestServer = ServerCheck.Found("https://hiki.home.arpa", "hiki.home.arpa", "Hiki at home", "0.8.2", insecureHttp = false)

/** A stub signed in to "Hiki at home" (as "You", a server admin) with its personal workspace open (members: you own it). */
internal fun signedInSettingsStub(scope: CoroutineScope, workspaceId: String = "personal", shareBackend: io.hiki.app.sharing.ShareBackend? = null): StubAccountBackend = runBlocking {
    val backend = StubAccountBackend(signInDelayMillis = 0, scope = scope, shareBackendOf = shareBackend?.let { share -> { _ -> share } })
    val outcome = backend.signIn(TestServer) as SignInOutcome.SignedIn
    backend.openWorkspace(outcome.server.serverKey, workspaceId)
    backend
}

/** A Settings host over in-memory storage; [destination] null opens it where it was (phones: the list first). */
internal fun testSettingsHost(destination: SettingsDestination? = null, query: String = "", withSidebar: Boolean = true): SettingsHost {
    val controller = SettingsController()
    controller.open(destination)
    controller.query = query
    val storage = InMemoryKeyValueStorage()
    return SettingsHost(controller, DevicePreferences(storage), sidebar = if (withSidebar) PersistedSidebarLocalSettings(storage) else null, shortcuts = null)
}

/** The dialog over a stand-in for the app, as AccountsRoot draws it. */
@Composable
internal fun SettingsOverApp(host: SettingsHost, backend: StubAccountBackend?) {
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        Text("The workspace behind Settings", modifier = Modifier.padding(48.dp), style = MaterialTheme.typography.headlineMedium)
        SettingsDialog(host, backend, platform = null, actions = SettingsActions(onClose = host.controller::close, onAddServer = {}, onSignIn = {}))
    }
}
