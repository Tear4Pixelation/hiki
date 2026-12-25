@file:OptIn(ExperimentalForeignApi::class)

package io.hiki.app.images

import io.hiki.app.toByteArray
import io.hiki.app.topViewController
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.Foundation.NSNumber
import platform.Foundation.NSURL
import platform.Foundation.dataWithContentsOfURL
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UniformTypeIdentifiers.UTTypeItem
import platform.darwin.NSObject

/** The Files app's picker, for files of any type (docs/ui-files.md). It hands over copies, so it needs no permission. */
internal object IosDocumentPicker {
    /** UIKit keeps delegates weakly: the open picker's is held here. */
    private var openDelegate: PickerDelegate? = null

    suspend fun pick(multiple: Boolean): List<ImageFile> {
        val urls = withContext(Dispatchers.Main) {
            val presenter = topViewController() ?: return@withContext emptyList()
            val delegate = PickerDelegate()
            openDelegate = delegate
            val picker = UIDocumentPickerViewController(forOpeningContentTypes = listOf(UTTypeItem), asCopy = true)
            picker.allowsMultipleSelection = multiple
            picker.delegate = delegate
            presenter.presentViewController(picker, animated = true, completion = null)
            delegate.picked.await().also { openDelegate = null }
        }
        return withContext(Dispatchers.IO) { urls.mapNotNull(::load) }
    }

    /** Reads the picked copy and deletes it. */
    private fun load(url: NSURL): ImageFile? {
        val path = url.path ?: return null
        val name = url.lastPathComponent ?: "File"
        try {
            val size = (NSFileManager.defaultManager.attributesOfItemAtPath(path, error = null)?.get(NSFileSize) as? NSNumber)?.longLongValue ?: 0L
            if (size > ImageFile.MAX_READ_BYTES) return ImageFile(name, ByteArray(0), size)
            return NSData.dataWithContentsOfURL(url)?.let { ImageFile(name, it.toByteArray()) }
        } finally {
            NSFileManager.defaultManager.removeItemAtPath(path, error = null)
        }
    }

    private class PickerDelegate : NSObject(), UIDocumentPickerDelegateProtocol {
        val picked = CompletableDeferred<List<NSURL>>()

        override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
            picked.complete(didPickDocumentsAtURLs.filterIsInstance<NSURL>())
        }

        override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) {
            picked.complete(emptyList())
        }
    }
}
