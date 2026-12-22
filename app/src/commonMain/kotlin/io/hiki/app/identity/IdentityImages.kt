package io.hiki.app.identity

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import io.hiki.app.accounts.AccountBackend
import io.hiki.app.accounts.WorkspaceIconImage
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.decodeToImageBitmap

/** Decodes PNG, JPEG or WebP bytes for display, or null if they aren't a readable image. */
@OptIn(ExperimentalResourceApi::class)
internal fun decodeImage(bytes: ByteArray): ImageBitmap? = try {
    bytes.decodeToImageBitmap()
} catch (failure: Exception) {
    null
}

/**
 * The workspace's icon as an image (fetched through [AccountBackend.workspaceIcon], cached by hash), or null while
 * loading, without an icon, or offline without a cached copy: draw the initials then.
 */
@Composable
internal fun rememberWorkspaceImage(backend: AccountBackend?, serverKey: String?, workspaceId: String?, iconHash: String?): ImageBitmap? {
    val image by produceState<ImageBitmap?>(null, backend, serverKey, workspaceId, iconHash) {
        value = if (backend == null || serverKey == null || workspaceId == null || iconHash == null) {
            null
        } else {
            when (val icon = backend.workspaceIcon(serverKey, workspaceId)) {
                is WorkspaceIconImage.Image -> decodeImage(icon.png)
                is WorkspaceIconImage.Initials -> null
            }
        }
    }
    return image
}
