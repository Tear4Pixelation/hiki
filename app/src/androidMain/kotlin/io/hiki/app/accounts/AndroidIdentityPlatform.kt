package io.hiki.app.accounts

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import io.hiki.app.identity.IdentityPlatform
import io.hiki.app.identity.PickedImage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Android's identity platform: the system picker (`ACTION_GET_CONTENT`, images) for icons; first run says "phone".
 * The activity registers the picker's launcher with [AndroidImagePicker.attach] (an activity result can only be
 * registered by the activity).
 */
class AndroidIdentityPlatform(private val context: Context) : IdentityPlatform {
    override val deviceWord: String = "phone"

    override suspend fun pickImage(): PickedImage? {
        val uri = AndroidImagePicker.pick() ?: return null
        return withContext(Dispatchers.IO) {
            try {
                val resolver = context.contentResolver
                val (name, size) = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) (cursor.getString(0) ?: "image") to (if (cursor.isNull(1)) -1L else cursor.getLong(1)) else null
                } ?: ("image" to -1L)
                val bytes = resolver.openInputStream(uri)?.use { input -> readAtMost(input, MAX_READ_BYTES) } ?: return@withContext null
                PickedImage(name, bytes, size = if (size >= 0) size else bytes.size.toLong())
            } catch (failure: IOException) {
                println("Hiki: could not read the picked image: $failure")
                null
            } catch (failure: SecurityException) {
                println("Hiki: no permission for the picked image: $failure")
                null
            }
        }
    }

    private companion object {
        /** 1 MB plus one: enough to tell "too large". */
        const val MAX_READ_BYTES = 1_000_001

        /** Up to [limit] bytes of [input] (InputStream.readNBytes needs API 33). */
        fun readAtMost(input: java.io.InputStream, limit: Int): ByteArray {
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (output.size() < limit) {
                val read = input.read(buffer, 0, minOf(buffer.size, limit - output.size()))
                if (read < 0) break
                output.write(buffer, 0, read)
            }
            return output.toByteArray()
        }
    }
}

/** The bridge between the activity's registered `GetContent` launcher and [AndroidIdentityPlatform.pickImage]. */
object AndroidImagePicker {
    private var launch: ((String) -> Unit)? = null
    private var pending: CompletableDeferred<Uri?>? = null

    /** Called by the activity in `onCreate` with its launcher's `launch` (MIME type filter). */
    fun attach(launcher: (String) -> Unit) {
        launch = launcher
    }

    /** Called by the activity's result callback. */
    fun deliver(uri: Uri?) {
        pending?.complete(uri)
        pending = null
    }

    /** The picked document of [mimeType] (a filter: all images unless said otherwise), or null when cancelled. */
    internal suspend fun pick(mimeType: String = "image/*"): Uri? {
        val launcher = launch ?: return null
        pending?.complete(null)
        val result = CompletableDeferred<Uri?>()
        pending = result
        withContext(Dispatchers.Main) { launcher(mimeType) }
        return result.await()
    }
}
