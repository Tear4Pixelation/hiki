package io.hiki.app.export

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Android's [FileSaver]: the system "Create document" picker (Storage Access Framework, `ACTION_CREATE_DOCUMENT`; no
 * storage permission needed, works from minSdk 26) with the suggested name, then the bytes written to the chosen
 * document. The activity registers the picker with [AndroidDocumentCreator] (only an activity can).
 */
class AndroidFileSaver(private val context: Context) : FileSaver {
    override suspend fun save(name: String, mimeType: String, bytes: ByteArray): Boolean {
        val uri = AndroidDocumentCreator.create(name, mimeType) ?: return false
        return withContext(Dispatchers.IO) {
            try {
                val output = context.contentResolver.openOutputStream(uri, "wt") ?: return@withContext false
                output.use { it.write(bytes) }
                true
            } catch (failure: IOException) {
                println("Hiki: could not save $uri: $failure")
                false
            } catch (failure: SecurityException) {
                println("Hiki: no permission to save $uri: $failure")
                false
            }
        }
    }
}

/**
 * The bridge between the activity's registered `ACTION_CREATE_DOCUMENT` launcher and [AndroidFileSaver] (like
 * `AndroidImagePicker`). The activity registers a result contract over [Request.intent] and [parseResult] in
 * `onCreate`, passes its `launch` to [attach] and the result to [deliver].
 */
object AndroidDocumentCreator {
    private var launch: ((Request) -> Unit)? = null
    private var pending: CompletableDeferred<Uri?>? = null

    /** A document to create: its suggested file name and MIME type. */
    data class Request(val name: String, val mimeType: String) {
        /** The picker's intent (the activity's result contract returns it from `createIntent`). */
        fun intent(): Intent =
            Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(mimeType)
                .putExtra(Intent.EXTRA_TITLE, name)
    }

    /** The new document's URI from the picker's result, null when cancelled (the contract's `parseResult`). */
    fun parseResult(resultCode: Int, intent: Intent?): Uri? = if (resultCode == Activity.RESULT_OK) intent?.data else null

    /** Called by the activity in `onCreate` with its launcher's `launch`. */
    fun attach(launcher: (Request) -> Unit) {
        launch = launcher
    }

    /** Called by the activity's result callback. */
    fun deliver(uri: Uri?) {
        pending?.complete(uri)
        pending = null
    }

    internal suspend fun create(name: String, mimeType: String): Uri? {
        val launcher = launch ?: return null
        pending?.complete(null)
        val result = CompletableDeferred<Uri?>()
        pending = result
        withContext(Dispatchers.Main) { launcher(Request(name, mimeType)) }
        return result.await()
    }
}
