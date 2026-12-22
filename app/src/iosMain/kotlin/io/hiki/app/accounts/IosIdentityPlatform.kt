package io.hiki.app.accounts

import io.hiki.app.identity.IdentityPlatform
import io.hiki.app.identity.PickedImage
import io.hiki.app.images.IosPhotoPicker
import platform.UIKit.UIDevice
import platform.UIKit.UIUserInterfaceIdiomPad

/** iOS's identity platform: the system photo picker for icons; first run says "phone" or "tablet". */
internal class IosIdentityPlatform : IdentityPlatform {
    override val deviceWord: String = if (UIDevice.currentDevice.userInterfaceIdiom == UIUserInterfaceIdiomPad) "tablet" else "phone"

    override suspend fun pickImage(): PickedImage? = IosPhotoPicker.pick(multiple = false).firstOrNull()?.let { file -> PickedImage(file.name, file.bytes) }
}
