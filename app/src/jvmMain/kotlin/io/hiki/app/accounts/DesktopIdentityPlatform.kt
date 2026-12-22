package io.hiki.app.accounts

import io.hiki.app.identity.IdentityPlatform
import io.hiki.app.identity.PickedImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.FileDialog
import java.awt.Frame
import java.io.IOException

/** The desktop's identity platform: the system file dialog (AWT) for icons; first run says "computer". */
class DesktopIdentityPlatform : IdentityPlatform {
    override val deviceWord: String = "computer"

    override suspend fun pickImage(): PickedImage? {
        val file = withContext(Dispatchers.Main) {
            val dialog = FileDialog(null as Frame?, "Choose an image", FileDialog.LOAD).apply {
                isMultipleMode = false
                setFilenameFilter { _, name -> name.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS }
                // Windows ignores the filename filter; the pattern narrows its list instead.
                file = "*.png;*.jpg;*.jpeg;*.webp"
            }
            dialog.isVisible = true
            val chosen = dialog.files.firstOrNull()
            dialog.dispose()
            chosen
        } ?: return null
        return withContext(Dispatchers.IO) {
            try {
                // At most one byte over the limit is read: the size check needs no more, and the real size is kept.
                val bytes = file.inputStream().use { input -> input.readNBytes(MAX_READ_BYTES) }
                PickedImage(file.name, bytes, size = file.length())
            } catch (failure: IOException) {
                println("Hiki: could not read ${file.path}: $failure")
                null
            }
        }
    }

    private companion object {
        val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp", "svg")

        /** 1 MB plus one: enough to tell "too large" without reading a huge file. */
        const val MAX_READ_BYTES = 1_000_001
    }
}
