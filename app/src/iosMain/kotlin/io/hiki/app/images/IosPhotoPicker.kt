package io.hiki.app.images

import io.hiki.app.toByteArray
import io.hiki.app.toNSData
import io.hiki.app.topViewController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.Foundation.NSItemProvider
import platform.PhotosUI.PHPickerConfiguration
import platform.PhotosUI.PHPickerFilter
import platform.PhotosUI.PHPickerResult
import platform.PhotosUI.PHPickerViewController
import platform.PhotosUI.PHPickerViewControllerDelegateProtocol
import platform.UIKit.UIImage
import platform.UIKit.UIImageJPEGRepresentation
import platform.darwin.NSObject

/**
 * The system photo picker. It runs outside the app, so it needs no permission for the photo library. Photos Hiki can't
 * show (HEIC, the camera's format) come back as JPEG.
 */
internal object IosPhotoPicker {
    /** UIKit keeps delegates weakly: the open picker's is held here. */
    private var openDelegate: PickerDelegate? = null

    suspend fun pick(multiple: Boolean): List<ImageFile> {
        val results = withContext(Dispatchers.Main) {
            val presenter = topViewController() ?: return@withContext emptyList()
            val configuration = PHPickerConfiguration().apply {
                filter = PHPickerFilter.imagesFilter
                selectionLimit = if (multiple) 0 else 1
            }
            val delegate = PickerDelegate()
            openDelegate = delegate
            val picker = PHPickerViewController(configuration = configuration).apply { this.delegate = delegate }
            presenter.presentViewController(picker, animated = true, completion = null)
            delegate.picked.await().also { openDelegate = null }
        }
        return results.mapNotNull { result -> load(result.itemProvider) }
    }

    private suspend fun load(provider: NSItemProvider): ImageFile? {
        val name = provider.suggestedName ?: "image"
        for ((type, extension) in KEPT_TYPES) {
            if (provider.hasItemConformingToTypeIdentifier(type)) return bytesOf(provider, type)?.let { ImageFile("$name.$extension", it) }
        }
        val original = bytesOf(provider, "public.image") ?: return null
        return withContext(Dispatchers.Default) { jpegOf(original) }?.let { ImageFile("$name.jpg", it) }
    }

    private suspend fun bytesOf(provider: NSItemProvider, type: String): ByteArray? {
        val loaded = CompletableDeferred<ByteArray?>()
        provider.loadDataRepresentationForTypeIdentifier(type) { data, error ->
            if (error != null) println("Hiki: could not read the picked image: ${error.localizedDescription}")
            loaded.complete(data?.toByteArray())
        }
        return loaded.await()
    }

    private fun jpegOf(bytes: ByteArray): ByteArray? =
        UIImage.imageWithData(bytes.toNSData())?.let { image -> UIImageJPEGRepresentation(image, 0.9) }?.toByteArray()

    /** Types stored as they are, best first, with their file extension. */
    private val KEPT_TYPES = listOf("public.png" to "png", "com.compuserve.gif" to "gif", "org.webmproject.webp" to "webp", "public.jpeg" to "jpg")

    private class PickerDelegate : NSObject(), PHPickerViewControllerDelegateProtocol {
        val picked = CompletableDeferred<List<PHPickerResult>>()

        override fun picker(picker: PHPickerViewController, didFinishPicking: List<*>) {
            picker.dismissViewControllerAnimated(true, completion = null)
            picked.complete(didFinishPicking.filterIsInstance<PHPickerResult>())
        }
    }
}
