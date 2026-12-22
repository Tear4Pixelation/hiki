package io.hiki.app.editor

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import io.hiki.app.icons.CalloutSymbols
import io.hiki.core.markdown.CalloutType
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A callout's colour roles (approved mockup Protiki/callouts/callouts.html, style A "tonal container"): [accent] for
 * the icon, [container] behind the whole callout, [onContainer] for the title and the chevron. Body text keeps the
 * page's text colour.
 */
internal data class CalloutColors(val accent: Color, val container: Color, val onContainer: Color)

/** The type's icon (outlined Material Symbols, as in the mockup). */
internal val CalloutType.icon: ImageVector
    get() = when (this) {
        CalloutType.Note -> CalloutSymbols.Info
        CalloutType.Tip -> CalloutSymbols.Lightbulb
        CalloutType.Important -> CalloutSymbols.Feedback
        CalloutType.Warning -> CalloutSymbols.Warning
        CalloutType.Caution -> CalloutSymbols.Report
    }

/**
 * The five types' colours (user decision 2026-11-27, the mockup's recommendation): GitHub's hues — blue Note, green
 * Tip, purple Important, amber Warning — harmonised toward the scheme's primary (M3 "harmonize": the hue moves halfway
 * toward the source colour, at most 15°), then put at fixed tones; Caution uses the scheme's error roles. Tones as in
 * the mockup, OKLCH lightness standing in for HCT tone: light accent L 0.48–0.52, container 0.94, on-container 0.34;
 * dark accent 0.82, container 0.34, on-container 0.92.
 */
internal object CalloutPalette {
    private class Hue(val degrees: Double, val lightAccentLightness: Double = 0.5)

    private val hues = mapOf(
        CalloutType.Note to Hue(255.0),
        CalloutType.Tip to Hue(150.0, lightAccentLightness = 0.48),
        CalloutType.Important to Hue(305.0),
        CalloutType.Warning to Hue(85.0, lightAccentLightness = 0.52),
    )

    fun colors(type: CalloutType, scheme: ColorScheme): CalloutColors {
        if (type == CalloutType.Caution) return CalloutColors(scheme.error, scheme.errorContainer, scheme.onErrorContainer)
        val hue = hues.getValue(type)
        val harmonised = harmonize(hue.degrees, Oklch.of(scheme.primary).hue)
        return if (scheme.surface.luminance() < 0.5f) {
            CalloutColors(
                accent = Oklch(0.82, 0.11, harmonised).toColor(),
                container = Oklch(0.34, 0.06, harmonised).toColor(),
                onContainer = Oklch(0.92, 0.045, harmonised).toColor(),
            )
        } else {
            CalloutColors(
                accent = Oklch(hue.lightAccentLightness, 0.13, harmonised).toColor(),
                container = Oklch(0.94, 0.045, harmonised).toColor(),
                onContainer = Oklch(0.34, 0.08, harmonised).toColor(),
            )
        }
    }

    /** [hue] moved halfway toward [sourceHue], at most 15° (degrees, 0–360). */
    fun harmonize(hue: Double, sourceHue: Double): Double {
        val difference = ((sourceHue - hue + 540.0) % 360.0) - 180.0
        return (hue + sign(difference) * min(abs(difference) * 0.5, 15.0) + 360.0) % 360.0
    }
}

/** An OKLCH colour (lightness 0–1, chroma, hue in degrees), converted from and to sRGB (out-of-gamut values clamped). */
internal data class Oklch(val lightness: Double, val chroma: Double, val hue: Double) {
    fun toColor(): Color {
        val radians = hue * PI_OVER_180
        val labA = chroma * cos(radians)
        val labB = chroma * sin(radians)
        val longCone = (lightness + 0.3963377774 * labA + 0.2158037573 * labB).pow(3)
        val mediumCone = (lightness - 0.1055613458 * labA - 0.0638541728 * labB).pow(3)
        val shortCone = (lightness - 0.0894841775 * labA - 1.2914855480 * labB).pow(3)
        val red = 4.0767416621 * longCone - 3.3077115913 * mediumCone + 0.2309699292 * shortCone
        val green = -1.2684380046 * longCone + 2.6097574011 * mediumCone - 0.3413193965 * shortCone
        val blue = -0.0041960863 * longCone - 0.7034186147 * mediumCone + 1.7076147010 * shortCone
        return Color(encode(red), encode(green), encode(blue))
    }

    companion object {
        private const val PI_OVER_180 = kotlin.math.PI / 180.0

        fun of(color: Color): Oklch {
            val red = decode(color.red)
            val green = decode(color.green)
            val blue = decode(color.blue)
            val longCone = cbrt(0.4122214708 * red + 0.5363325363 * green + 0.0514459929 * blue)
            val mediumCone = cbrt(0.2119034982 * red + 0.6806995451 * green + 0.1073969566 * blue)
            val shortCone = cbrt(0.0883024619 * red + 0.2817188376 * green + 0.6299787005 * blue)
            val lightness = 0.2104542553 * longCone + 0.7936177850 * mediumCone - 0.0040720468 * shortCone
            val labA = 1.9779984951 * longCone - 2.4285922050 * mediumCone + 0.4505937099 * shortCone
            val labB = 0.0259040371 * longCone + 0.7827717662 * mediumCone - 0.8086757660 * shortCone
            val hue = (atan2(labB, labA) / PI_OVER_180 + 360.0) % 360.0
            return Oklch(lightness, sqrt(labA * labA + labB * labB), hue)
        }

        private fun decode(channel: Float): Double {
            val value = channel.toDouble()
            return if (value <= 0.04045) value / 12.92 else ((value + 0.055) / 1.055).pow(2.4)
        }

        private fun encode(linear: Double): Float {
            val clamped = linear.coerceIn(0.0, 1.0)
            val encoded = if (clamped <= 0.0031308) 12.92 * clamped else 1.055 * clamped.pow(1.0 / 2.4) - 0.055
            return encoded.toFloat().coerceIn(0f, 1f)
        }
    }
}
