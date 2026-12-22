package io.hiki.app.export

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import io.hiki.app.sharing.LocalTextFileSaver
import kotlinx.coroutines.launch

/**
 * Saves a file the app produced (an export, "Export my changes") where the user chooses, the platform's way:
 * - web: a download (`Blob` + a temporary `<a download>`); the browser decides where it goes.
 * - desktop: the system "Save" dialog, starting with the suggested name.
 * - Android: the system "Create document" picker (Storage Access Framework).
 */
fun interface FileSaver {
    /**
     * Saves [bytes] as a file suggested to be named [name] (with its extension) of type [mimeType]. Suspends until
     * the file is written or the user cancelled; never throws for a cancel or a write error.
     *
     * @return true when the file was written (web: the download was handed to the browser), false when the user
     *   cancelled the dialog or writing failed.
     */
    suspend fun save(name: String, mimeType: String, bytes: ByteArray): Boolean
}

/** The platform's [FileSaver], provided at each platform's app root ([ProvideFileSaver]); null where there is none. */
val LocalFileSaver = staticCompositionLocalOf<FileSaver?> { null }

/**
 * Provides [saver] as [LocalFileSaver] and, on top of it, the text saver the access notices use
 * ([LocalTextFileSaver]: UTF-8 text as `text/markdown`), so their "Save" buttons work on every platform.
 */
@Composable
fun ProvideFileSaver(saver: FileSaver, content: @Composable () -> Unit) {
    val scope = rememberCoroutineScope()
    val textSaver: (String, String) -> Unit = remember(saver, scope) {
        { name, text -> scope.launch { saver.save(name, mimeTypeOf(name), text.encodeToByteArray()) } }
    }
    CompositionLocalProvider(LocalFileSaver provides saver, LocalTextFileSaver provides textSaver, content = content)
}

/** A text file's type from its name: Markdown for `.md`, else plain text (both UTF-8). */
private fun mimeTypeOf(name: String): String = if (name.endsWith(".md", ignoreCase = true)) "text/markdown" else "text/plain"
