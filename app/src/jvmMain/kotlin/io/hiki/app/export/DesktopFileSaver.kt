package io.hiki.app.export

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.io.IOException

/**
 * The desktop's [FileSaver]: the system "Save" dialog (AWT, like the icon picker in `DesktopIdentityPlatform`) starting
 * with the suggested name; the bytes are written off the UI thread.
 */
class DesktopFileSaver : FileSaver {
    override suspend fun save(name: String, mimeType: String, bytes: ByteArray): Boolean {
        // AWT dialogs belong on the event dispatch thread (Compose desktop's Main); the modal dialog keeps the window
        // painting while it is open.
        val target = withContext(Dispatchers.Main) {
            val dialog = FileDialog(null as Frame?, "Save", FileDialog.SAVE).apply {
                file = name
                isMultipleMode = false
            }
            dialog.isVisible = true
            val chosen = dialog.files.firstOrNull()
            dialog.dispose()
            chosen
        } ?: return false
        return withContext(Dispatchers.IO) {
            try {
                withExtension(target, name).writeBytes(bytes)
                true
            } catch (failure: IOException) {
                println("Hiki: could not save ${target.path}: $failure")
                false
            } catch (failure: SecurityException) {
                println("Hiki: no permission to save ${target.path}: $failure")
                false
            }
        }
    }

    /** [file] with [suggested]'s extension when the user typed a name without one (GTK's dialog doesn't add it). */
    private fun withExtension(file: File, suggested: String): File {
        val extension = suggested.substringAfterLast('.', "")
        if (extension.isEmpty() || file.name.contains('.')) return file
        return File(file.parentFile, "${file.name}.$extension")
    }
}
