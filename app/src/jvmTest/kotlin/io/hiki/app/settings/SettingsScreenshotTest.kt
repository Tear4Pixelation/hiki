package io.hiki.app.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.TrackInputModality
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Every Settings page in light and dark, at desktop (1280 × 800: the modal dialog) and phone width (412 × 915: the
 * list, then each page), into build/settings-screenshots/. Each Skia scene and image is closed after use.
 */
class SettingsScreenshotTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val outputDirectory = File("build/settings-screenshots").also { it.mkdirs() }

    @AfterTest
    fun cleanUp() = scope.cancel()

    private val pages = listOf(
        "appearance" to SettingsDestination.Appearance,
        "editing" to SettingsDestination.Editing,
        "server" to SettingsDestination.Server,
        "servers" to SettingsDestination.ServersAndAccounts,
        "workspace-general" to SettingsDestination.WorkspaceGeneral,
        "members" to SettingsDestination.WorkspaceMembers,
        "about" to SettingsDestination.About,
    )

    @Test
    fun everyPage() {
        val backend = signedInSettingsStub(scope)
        for ((name, destination) in pages) {
            for (dark in listOf(false, true)) {
                render("$name-desktop-${theme(dark)}", 1280, 800, dark) {
                    SettingsOverApp(remember { testSettingsHost(destination) }, backend)
                }
                render("$name-phone-${theme(dark)}", 412, 915, dark) {
                    SettingsOverApp(remember { testSettingsHost(destination) }, backend)
                }
            }
        }
    }

    @Test
    fun theServerDetailFromServersAndAccounts() {
        val backend = signedInSettingsStub(scope)
        val serverKey = backend.servers.value.last().serverKey
        for (dark in listOf(false, true)) {
            render("server-detail-desktop-${theme(dark)}", 1280, 800, dark) {
                SettingsOverApp(remember { testSettingsHost(SettingsDestination.ServerDetail(serverKey)) }, backend)
            }
        }
    }

    @Test
    fun thePhoneListAndTheMediumWindow() {
        val backend = signedInSettingsStub(scope)
        for (dark in listOf(false, true)) {
            render("list-phone-${theme(dark)}", 412, 915, dark) { SettingsOverApp(remember { testSettingsHost() }, backend) }
            // A medium window (600–839 dp): full screen, two panes with the 280 dp sidebar from 760 dp.
            render("appearance-medium-${theme(dark)}", 800, 900, dark) { SettingsOverApp(remember { testSettingsHost(SettingsDestination.Appearance) }, backend) }
        }
    }

    @Test
    fun searchResultsAndTheMatchOnThePage() {
        val backend = signedInSettingsStub(scope)
        for (dark in listOf(false, true)) {
            render("search-desktop-${theme(dark)}", 1280, 800, dark) { SettingsOverApp(remember { testSettingsHost(SettingsDestination.Appearance, query = "dark") }, backend) }
            render("search-code-desktop-${theme(dark)}", 1280, 800, dark) { SettingsOverApp(remember { testSettingsHost(SettingsDestination.Appearance, query = "code") }, backend) }
            render("search-none-desktop-${theme(dark)}", 1280, 800, dark) { SettingsOverApp(remember { testSettingsHost(SettingsDestination.Appearance, query = "xyzzy") }, backend) }
            render("search-phone-${theme(dark)}", 412, 915, dark) { SettingsOverApp(remember { testSettingsHost(query = "sign") }, backend) }
        }
    }

    @Test
    fun withoutAccounts() {
        // The web app before its account backend lands: Appearance, Editing and About only.
        for (dark in listOf(false, true)) {
            render("no-accounts-desktop-${theme(dark)}", 1280, 800, dark) { SettingsOverApp(remember { testSettingsHost(SettingsDestination.Editing) }, backend = null) }
        }
    }

    private fun theme(dark: Boolean) = if (dark) "dark" else "light"

    private fun render(name: String, widthDp: Int, heightDp: Int, dark: Boolean, content: @Composable () -> Unit) {
        val scale = 2f
        val scene = ImageComposeScene(width = (widthDp * scale).toInt(), height = (heightDp * scale).toInt(), density = Density(scale)) {
            HikiTheme(darkTheme = dark) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    TrackInputModality { content() }
                }
            }
        }
        try {
            // Frames 50 ms apart, so flows, the server info and the entrance settle.
            for (frame in 0 until 14) scene.render(frame * 50_000_000L).close()
            Thread.sleep(150)
            val image = scene.render(14 * 50_000_000L)
            try {
                val data = image.encodeToData(EncodedImageFormat.PNG)!!
                val file = File(outputDirectory, "$name.png")
                file.writeBytes(data.bytes)
                data.close()
                assertTrue(file.length() > 0)
            } finally {
                image.close()
            }
        } finally {
            scene.close()
        }
    }
}
