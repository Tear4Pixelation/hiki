package io.hiki.app.identity

/** `BitmapFactory` (behind Compose's `decodeToImageBitmap` on Android) ignores EXIF: the app turns the image itself. */
internal actual val decoderAppliesExifOrientation: Boolean = false
