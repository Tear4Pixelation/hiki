package io.hiki.app

import io.hiki.app.update.AppUpdater
import io.hiki.app.update.DesktopInstallKind
import io.hiki.app.update.UpdatePlatform
import java.io.File

/**
 * The desktop app's updates (docs/update-flow.md §4.4): no self-update; the too-old dialog's "How to update" shows the
 * steps for the way this app was installed. `install-desktop.sh` writes `install-kind` (`script`) into the app image's
 * folder, beside `bin/` and `lib/`; the jpackage launcher names its own path in `jpackage.app-path`.
 */
internal object DesktopAppUpdater : AppUpdater {
    override val platform: UpdatePlatform = UpdatePlatform.Desktop

    override val desktopInstallKind: DesktopInstallKind by lazy { installKindOf(System.getProperty("jpackage.app-path")) }

    /** The kind written beside the launcher at [launcherPath] (`<image>/bin/Hiki`), or [DesktopInstallKind.Unknown]. */
    internal fun installKindOf(launcherPath: String?): DesktopInstallKind {
        val imageDirectory = launcherPath?.let { File(it).absoluteFile.parentFile?.parentFile } ?: return DesktopInstallKind.Unknown
        val written = try {
            File(imageDirectory, INSTALL_KIND_FILE).takeIf { it.isFile }?.readText()?.trim()
        } catch (unreadable: Exception) {
            null
        }
        return when (written) {
            "script" -> DesktopInstallKind.Script
            else -> DesktopInstallKind.Unknown
        }
    }

    const val INSTALL_KIND_FILE = "install-kind"
}
