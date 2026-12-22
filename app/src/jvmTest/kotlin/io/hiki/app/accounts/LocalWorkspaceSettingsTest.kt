package io.hiki.app.accounts

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.identity.IdentityPlatform
import io.hiki.app.identity.PickedImage
import io.hiki.app.identity.WorkspaceGeneralPage
import io.hiki.app.theme.HikiTheme
import io.hiki.server.EmbeddedHikiServer
import io.hiki.storage.SyncCredentials
import io.hiki.storage.SyncSocketConnector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/**
 * Local mode ("This computer only", the desktop's built-in server): the workspace's owner renames it and sets its icon
 * from Settings → General, through the app's backend against the in-process server (the user's review, 2026-11-17).
 */
@OptIn(ExperimentalTestApi::class)
class LocalWorkspaceSettingsTest {
    private val directory: File = Files.createTempDirectory("hiki-local-workspace-test").toFile()
    private val serverDirectory = File(directory, "server").apply { mkdirs() }
    private val clientDirectory = File(directory, "client").apply { mkdirs() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val servers = ArrayList<EmbeddedHikiServer>()

    @AfterTest
    fun tearDown() {
        scope.cancel()
        servers.forEach { it.stop(0, 500) }
        directory.deleteRecursively()
    }

    private suspend fun startServer(): EmbeddedHikiServer = EmbeddedHikiServer.start(serverDirectory.absolutePath, port = 0).also(servers::add)

    /** The desktop app's backend with the built-in server registered and its workspace open. */
    private suspend fun localBackend(server: EmbeddedHikiServer): Pair<HikiAccountBackend, String> {
        val backend = HikiAccountBackend(
            InMemoryKeyValueStorage(), NoTokenStore, DirectoryDatabaseFiles(clientDirectory), signInPlatform = null, scope = scope,
            connectorFactory = { _, _ -> SyncSocketConnector { awaitCancellation() } },
        )
        val serverKey = backend.registerLocalServer(
            ServerKind.Embedded, server.baseUrl, SyncCredentials.Bearer(server.token), legacyDatabaseName = null,
            serverKey = ClientDatabaseNames.EMBEDDED_SERVER_KEY,
        )
        assertNotNull(backend.startWorkspace(serverKey))
        return backend to serverKey
    }

    private fun png(): ByteArray {
        val image = BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        graphics.color = java.awt.Color(0x6750A4)
        graphics.fillRect(0, 0, 64, 48)
        graphics.dispose()
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    @Test
    fun theOwnerRenamesTheWorkspaceAndSetsItsIcon() = runBlocking {
        val server = startServer()
        val (backend, serverKey) = localBackend(server)
        val workspaceId = server.syncService.workspaceId
        assertEquals(workspaceId, backend.currentIdentity.value?.workspace?.id)
        assertEquals("admin", backend.switcher.value.flatMap { it.personal }.single { it.id == workspaceId }.role, "the owner is the Admin")

        val renamed = backend.renameWorkspace(serverKey, workspaceId, "Jan's notes")
        assertIs<AccountCallResult.Done<WorkspaceEntry>>(renamed)
        assertEquals("Jan's notes", renamed.value.name)
        assertEquals("Jan's notes", backend.currentIdentity.value?.workspace?.name)
        // Same rules as hosted mode: no blank or overlong names.
        assertEquals(AccountCallResult.Refused("invalidName"), backend.renameWorkspace(serverKey, workspaceId, "x".repeat(101)))

        val iconSet = backend.setWorkspaceIcon(serverKey, workspaceId, io.hiki.core.accounts.IconUploadFormat.encode(IntArray(256 * 256) { 0xFF336699.toInt() }))
        assertIs<IconChange.Done>(iconSet)
        val hash = assertNotNull(backend.currentIdentity.value?.workspace?.iconHash)
        assertIs<WorkspaceIconImage.Image>(backend.workspaceIcon(serverKey, workspaceId))

        // Kept by the server: a fresh app (another device's view of this computer's server) and a restart see both.
        server.stop(0, 500)
        servers.clear()
        val restarted = startServer()
        val (fresh, _) = localBackend(restarted)
        val entry = fresh.switcher.value.flatMap { it.personal }.single { it.id == workspaceId }
        assertEquals("Jan's notes", entry.name)
        assertEquals(hash, entry.iconHash)

        assertIs<IconChange.Done>(fresh.removeWorkspaceIcon(serverKey, workspaceId))
        assertEquals(null, fresh.currentIdentity.value?.workspace?.iconHash)
    }

    /** Settings → General in local mode: the Name field and the icon buttons work (they were read-only before). */
    @Test
    fun theGeneralPageEditsTheLocalWorkspace() = runDesktopComposeUiTest(width = 900, height = 900) {
        val server = runBlocking { startServer() }
        val (backend, _) = runBlocking { localBackend(server) }
        val picker = object : IdentityPlatform {
            override suspend fun pickImage(): PickedImage = png().let { PickedImage("icon.png", it) }

            override val deviceWord: String = "computer"
        }
        setContent { HikiTheme(darkTheme = false) { WorkspaceGeneralPage(backend, picker, compact = false) } }
        waitUntil(timeoutMillis = 10_000) { onAllNodes(hasTestTag("workspace-name")).fetchSemanticsNodes().isNotEmpty() }

        onNodeWithTag("workspace-name").performTextReplacement("This computer's pages")
        onNodeWithTag("workspace-name").performImeAction()
        waitUntil(timeoutMillis = 10_000) { backend.currentIdentity.value?.workspace?.name == "This computer's pages" }

        onNodeWithTag("upload-image").performClick()
        waitUntil(timeoutMillis = 10_000) { onAllNodes(hasTestTag("use-image")).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("use-image").performClick()
        waitUntil(timeoutMillis = 10_000) { backend.currentIdentity.value?.workspace?.iconHash != null }
        waitUntil(timeoutMillis = 10_000) { onAllNodes(hasTestTag("remove-icon")).fetchSemanticsNodes().isNotEmpty() }
    }
}
