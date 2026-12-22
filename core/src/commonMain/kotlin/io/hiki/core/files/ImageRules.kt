package io.hiki.core.files

/** What [ImageRules.check] says about picked, pasted or uploaded bytes (docs/images-api.md §2). */
sealed interface ImageCheck {
    data class Ok(val info: ImageInfo) : ImageCheck

    /** Over [ImageRules.MAX_UPLOAD_BYTES]: the app offers to downscale (raster only); the server refuses `fileTooLarge`. */
    data class TooLarge(val bytes: Long, val info: ImageInfo?) : ImageCheck

    /** Wider or taller than [ImageRules.MAX_DIMENSION], or more than [ImageRules.MAX_PIXELS] in all (a decompression bomb). */
    data class TooManyPixels(val info: ImageInfo) : ImageCheck

    /** Not one of [ImageFormat] (HEIC, TIFF, a PDF, anything else). */
    data object Unsupported : ImageCheck

    /** An SVG [SvgSafety] refuses: [kind] picks the user's message, [reason] names the refused part (logs, a short hint). */
    data class UnsafeSvg(val reason: String, val kind: UnsafeKind = UnsafeKind.Markup) : ImageCheck
}

/** The limits and the variant ladder for page images (docs/images.md §4, §5.3). */
object ImageRules {
    /** The upload limit: 10 MB (decided 2026-11-26); bigger images are downscaled on the device. */
    const val MAX_UPLOAD_BYTES: Long = 10_000_000

    /** Per side. */
    const val MAX_DIMENSION: Int = 16_384

    /** In all (64 megapixels). */
    const val MAX_PIXELS: Long = 64_000_000

    /** The thumbnail ("variant") widths in pixels, smallest first. */
    val THUMBNAIL_WIDTHS: List<Int> = listOf(320, 640, 1280, 2560)

    /** The most a height attribute (`{height=…}`, dp) may say. */
    const val MAX_HEIGHT_ATTRIBUTE: Int = 10_000

    /**
     * The bytes a client checks and stores for picked, pasted or dropped [bytes]: an SVG [SvgSafety.normalize]d (its
     * DOCTYPE dropped), anything else unchanged. Clients only: the server checks what it is sent, never rewrites.
     */
    fun normalized(bytes: ByteArray): ByteArray =
        if (ImageSniffer.sniff(bytes)?.format == ImageFormat.Svg) SvgSafety.normalize(bytes) else bytes

    /** Sniff, size, pixel and SVG checks, in that order of cost; never decodes. */
    fun check(bytes: ByteArray): ImageCheck {
        val info = ImageSniffer.sniff(bytes)
        if (bytes.size > MAX_UPLOAD_BYTES) return ImageCheck.TooLarge(bytes.size.toLong(), info)
        if (info == null) return ImageCheck.Unsupported
        if (info.width > MAX_DIMENSION || info.height > MAX_DIMENSION || info.pixels > MAX_PIXELS) return ImageCheck.TooManyPixels(info)
        if (info.format == ImageFormat.Svg) {
            val verdict = SvgSafety.check(bytes)
            if (verdict is SvgVerdict.Unsafe) return ImageCheck.UnsafeSvg(verdict.reason, verdict.kind)
        }
        return ImageCheck.Ok(info)
    }

    /** The variants to make at insert: the ladder widths below the original's; none for an SVG or an animation. */
    fun variantWidthsFor(info: ImageInfo): List<Int> =
        if (info.format == ImageFormat.Svg || info.animated) emptyList() else THUMBNAIL_WIDTHS.filter { it < info.width }

    /**
     * The variant to load for an image shown [displayWidthPx] device pixels wide whose original is [originalWidth]:
     * the smallest ladder width at least as wide, or null for the original (when no ladder width is both wide enough
     * and narrower than the original).
     */
    fun variantWidthFor(displayWidthPx: Int, originalWidth: Int): Int? =
        THUMBNAIL_WIDTHS.firstOrNull { it >= displayWidthPx && it < originalWidth }

    /** The height of a variant [width] wide of an [original] image (rounded, at least 1). */
    fun variantHeight(original: ImageInfo, width: Int): Int =
        if (original.width <= 0) 0 else maxOf(1, ((original.height.toLong() * width + original.width / 2) / original.width).toInt())

    /**
     * Whether [variant] may be stored as the [width] variant of [original] (the server's check on a variant upload):
     * PNG, JPEG or WebP, not animated, exactly [width] wide, the original's aspect ratio (± 1 px), no larger than the
     * original's [originalBytes], and [width] a ladder width below the original's.
     */
    fun acceptsVariant(original: ImageInfo, originalBytes: Long, width: Int, variant: ImageInfo?, variantBytes: Long): Boolean {
        if (variant == null || !variant.format.isVariantFormat || variant.animated) return false
        if (width !in variantWidthsFor(original) || variant.width != width) return false
        if (kotlin.math.abs(variant.height - variantHeight(original, width)) > 1) return false
        return variantBytes in 1..originalBytes
    }
}
