package io.hiki.app.identity

/** Skia's codec turns JPEGs upright by their EXIF orientation. */
internal actual val decoderAppliesExifOrientation: Boolean = true
