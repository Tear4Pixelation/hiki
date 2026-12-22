package io.hiki.app.select

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import io.hiki.core.properties.ChoiceColors
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * How a select choice's colour is drawn (ui-select.md "Colours"): a stored colour (preset name or `#rrggbb`) is never
 * drawn as stored; it gives a hue and a chroma, and the theme gives the tones. Light: container T93 / on-container T36,
 * dot T63; dark: container T37 / on-container T91, dot T75 (OKLCH lightness, close to HCT tone). "No colour" uses the
 * neutral roles. The same rule as the mockup (`mockups/select-choices.html`).
 */
@Immutable
data class ChoiceTones(val container: Color, val content: Color, val dot: Color, val neutral: Boolean)

/** Hue (degrees) and chroma of each preset, in [ChoiceColors.PRESETS] order. */
private val presetSeeds: Map<String, Pair<Double, Double>> = mapOf(
    "gray" to (285.0 to 0.016), "brown" to (58.0 to 0.06), "red" to (25.0 to 0.15), "orange" to (55.0 to 0.14),
    "yellow" to (95.0 to 0.13), "green" to (150.0 to 0.13), "teal" to (192.0 to 0.1), "blue" to (255.0 to 0.13),
    "purple" to (300.0 to 0.13), "pink" to (350.0 to 0.13),
)

/** The preset names shown to people ("Blue"), by key. */
fun presetName(color: String): String = color.replaceFirstChar { it.uppercase() }

/** "Blue", "#3a7bd5" or "No colour". */
fun colorName(color: String?): String = when {
    color == null -> "No colour"
    color in presetSeeds -> presetName(color)
    else -> color
}

/** Hue and capped chroma of a stored colour; null for none or an unreadable one. */
internal fun seedOf(color: String?): Pair<Double, Double>? {
    if (color == null) return null
    presetSeeds[color]?.let { return it }
    if (!ChoiceColors.isCustom(color)) return null
    val (_, chroma, hue) = hexToOklch(color)
    return hue to chroma.coerceAtMost(MAX_CUSTOM_CHROMA)
}

/** A custom colour's chroma is capped so its tonal pairs keep their contrast. */
internal const val MAX_CUSTOM_CHROMA = 0.16

/** The tones of [color] in [scheme] (dark when its surface is dark). */
fun choiceTones(color: String?, scheme: ColorScheme): ChoiceTones {
    val seed = seedOf(color) ?: return ChoiceTones(scheme.surfaceContainerHighest, scheme.onSurfaceVariant, Color.Transparent, neutral = true)
    val (hue, chroma) = seed
    val dark = scheme.surface.luminance() < 0.5f
    return if (dark) {
        ChoiceTones(oklch(0.37, minOf(chroma * 0.5, 0.075), hue), oklch(0.91, minOf(chroma * 0.38, 0.055), hue), oklch(0.75, minOf(chroma, 0.13), hue), neutral = false)
    } else {
        ChoiceTones(oklch(0.93, minOf(chroma * 0.38, 0.055), hue), oklch(0.36, minOf(chroma * 0.8, 0.11), hue), oklch(0.63, chroma, hue), neutral = false)
    }
}

/** [choiceTones] in the current theme. */
@Composable
fun rememberChoiceTones(color: String?): ChoiceTones = choiceTones(color, MaterialTheme.colorScheme)

/** The custom colour for [hue] (degrees) at the dot's tone, as stored (`#rrggbb`). */
fun customColorForHue(hue: Double, chroma: Double = 0.13): String = oklchToHex(0.63, chroma, hue)

/** The hue (degrees) of a stored colour, for the custom slider; null for none. */
fun hueOf(color: String?): Double? = seedOf(color)?.first

/** A colour of the slider's track at [hue]. */
fun hueTrackColor(hue: Double): Color = oklch(0.7, 0.14, hue)

// ---- OKLCH ↔ sRGB (Björn Ottosson's OKLab) ----

private fun srgbToLinear(channel: Double): Double = if (channel <= 0.04045) channel / 12.92 else ((channel + 0.055) / 1.055).pow(2.4)

private fun linearToSrgb(channel: Double): Double = if (channel <= 0.0031308) 12.92 * channel else 1.055 * channel.pow(1 / 2.4) - 0.055

/** Lightness, chroma and hue (degrees) of `#rrggbb`. */
internal fun hexToOklch(hex: String): Triple<Double, Double, Double> {
    val red = srgbToLinear(hex.substring(1, 3).toInt(16) / 255.0)
    val green = srgbToLinear(hex.substring(3, 5).toInt(16) / 255.0)
    val blue = srgbToLinear(hex.substring(5, 7).toInt(16) / 255.0)
    val long = cbrt(0.4122214708 * red + 0.5363325363 * green + 0.0514459929 * blue)
    val medium = cbrt(0.2119034982 * red + 0.6806995451 * green + 0.1073969566 * blue)
    val short = cbrt(0.0883024619 * red + 0.2817188376 * green + 0.6299787005 * blue)
    val lightness = 0.2104542553 * long + 0.7936177850 * medium - 0.0040720468 * short
    val labA = 1.9779984951 * long - 2.4285922050 * medium + 0.4505937099 * short
    val labB = 0.0259040371 * long + 0.7827717662 * medium - 0.8086757660 * short
    val hue = (atan2(labB, labA) * 180 / PI + 360) % 360
    return Triple(lightness, hypot(labA, labB), hue)
}

private fun oklchToLinear(lightness: Double, chroma: Double, hue: Double): DoubleArray {
    val radians = hue * PI / 180
    val labA = chroma * cos(radians)
    val labB = chroma * sin(radians)
    val long = (lightness + 0.3963377774 * labA + 0.2158037573 * labB).pow(3)
    val medium = (lightness - 0.1055613458 * labA - 0.0638541728 * labB).pow(3)
    val short = (lightness - 0.0894841775 * labA - 1.2914855480 * labB).pow(3)
    return doubleArrayOf(
        4.0767416621 * long - 3.3077115913 * medium + 0.2309699292 * short,
        -1.2684380046 * long + 2.6097574011 * medium - 0.3413193965 * short,
        -0.0041960863 * long - 0.7034186147 * medium + 1.7076147010 * short,
    )
}

/** An sRGB colour for OKLCH, clipped into the gamut. */
internal fun oklch(lightness: Double, chroma: Double, hue: Double): Color {
    val channels = oklchToLinear(lightness, chroma, hue).map { linearToSrgb(it).coerceIn(0.0, 1.0).toFloat() }
    return Color(channels[0], channels[1], channels[2])
}

internal fun oklchToHex(lightness: Double, chroma: Double, hue: Double): String =
    "#" + oklchToLinear(lightness, chroma, hue).joinToString("") { channel ->
        (linearToSrgb(channel).coerceIn(0.0, 1.0) * 255).roundToInt().toString(16).padStart(2, '0')
    }
