@file:OptIn(ExperimentalForeignApi::class)

package io.hiki.app.export

import io.hiki.app.toNSData
import io.hiki.app.topViewController
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import platform.Foundation.writeToFile
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.darwin.NSObject

/**
 * iOS's [FileSaver]: the Files app's "save to" sheet. The bytes go to a temporary file first, which the sheet copies to
 * the chosen place and which is deleted afterwards.
 */
internal class IosFileSaver : FileSaver {
    /** UIKit keeps delegates weakly: the open sheet's is held here. */
    private var openDelegate: PickerDelegate? = null

    override suspend fun save(name: String, mimeType: String, bytes: ByteArray): Boolean {
        val directory = "${NSTemporaryDirectory().trimEnd('/')}/export-${NSUUID().UUIDString}"
        val path = "$directory/${name.replace('/', '-')}"
        try {
            val written = withContext(Dispatchers.IO) {
                NSFileManager.defaultManager.createDirectoryAtPath(directory, withIntermediateDirectories = true, attributes = null, error = null) &&
                    bytes.toNSData().writeToFile(path, atomically = true)
            }
            if (!written) return false
            return withContext(Dispatchers.Main) {
                val presenter = topViewController() ?: return@withContext false
                val delegate = PickerDelegate()
                openDelegate = delegate
                val picker = UIDocumentPickerViewController(forExportingURLs = listOf(NSURL.fileURLWithPath(path)), asCopy = true)
                picker.delegate = delegate
                presenter.presentViewController(picker, animated = true, completion = null)
                delegate.saved.await().also { openDelegate = null }
            }
        } finally {
            NSFileManager.defaultManager.removeItemAtPath(directory, error = null)
        }
    }

    private class PickerDelegate : NSObject(), UIDocumentPickerDelegateProtocol {
        val saved = CompletableDeferred<Boolean>()

        override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
            saved.complete(didPickDocumentsAtURLs.isNotEmpty())
        }

        override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) {
            saved.complete(false)
        }
    }
}
