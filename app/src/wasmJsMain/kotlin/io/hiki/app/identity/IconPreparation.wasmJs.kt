package io.hiki.app.identity

/** The web app decodes with Skia (Compose's skiko.wasm), whose codec turns JPEGs upright by their EXIF orientation. */
internal actual val decoderAppliesExifOrientation: Boolean = true
