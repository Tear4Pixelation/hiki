package io.hiki.app.fonts

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

// The state of "Create custom theme" (ui-settings.md §2.1.1): four steps over a draft that only Done applies, and the
// two dialogs Summary opens (Interface font, Weights), each a draft of its own until its Done. No Compose UI here, so
// the rules are tested without a window (CustomThemeFlowStateTest).

/** The custom flow's steps, in order. */
enum class CustomThemeStep(val number: Int, val title: String, val supporting: String) {
    Header(1, "Header font", "Page titles and headings."),
    Body(2, "Body font", "Paragraphs, lists and tables, under your header font."),
    Code(3, "Code font", "Code blocks and inline code."),
    Summary(4, "Summary", "Your theme. Change the interface font or the weights, then Done.");

    val label: String get() = "Step $number of ${entries.size}"

    /** The font role a card step picks (null: Summary). */
    val role: FontRole?
        get() = when (this) {
            Header -> FontRole.Heading
            Body -> FontRole.Body
            Code -> FontRole.Code
            Summary -> null
        }
}

/**
 * The flow over [initial] (the applied theme's fonts and weights, or the custom theme's when editing). It starts at
 * Header, or at Summary for "Edit custom theme". [forward] tells the step animation which way to slide.
 */
@Stable
class CustomThemeFlowState(initial: FontSelection, startAtSummary: Boolean = false) {
    var step: CustomThemeStep by mutableStateOf(if (startAtSummary) CustomThemeStep.Summary else CustomThemeStep.Header)
        private set

    /** The draft: what the previews show; nothing is applied before [done]. */
    var draft: FontSelection by mutableStateOf(initial)
        private set

    var forward: Boolean by mutableStateOf(true)
        private set

    val isFirst: Boolean get() = step == CustomThemeStep.Header
    val isLast: Boolean get() = step == CustomThemeStep.Summary

    fun next() {
        if (isLast) return
        forward = true
        step = CustomThemeStep.entries[step.ordinal + 1]
    }

    fun back() {
        if (isFirst) return
        forward = false
        step = CustomThemeStep.entries[step.ordinal - 1]
    }

    /** Summary's "Change": back to [target]'s step (the slide reverses). */
    fun goTo(target: CustomThemeStep) {
        if (target == step) return
        forward = target.ordinal > step.ordinal
        step = target
    }

    /** A card picked on a step: selects it in the draft (resetting that role's weights); it doesn't advance. */
    fun pick(role: FontRole, choice: FontChoice) {
        if (draft.choiceFor(role) == choice && (role != FontRole.Interface || draft.interfaceFont == choice)) return
        draft = draft.withFont(role, choice)
    }

    /** The Interface font dialog's Done: [choice] null is "Same as body". */
    fun setInterface(choice: FontChoice?) {
        if (draft.interfaceFont == choice) return
        draft = draft.withFont(FontRole.Interface, choice)
    }

    /** The Weights dialog's Done. */
    fun setWeights(weights: RoleWeights) {
        draft = draft.copy(weights = weights)
    }

    /** Whether the draft's weights are its fonts' defaults (Summary: "Theme defaults"). */
    val weightsAreDefaults: Boolean get() = draft.weights == draft.defaultWeights

    /** Done: the draft becomes the custom theme and applies. Closing without Done discards it (nothing to undo). */
    fun done(backend: FontThemeBackend) = backend.saveCustomTheme(draft)
}

/**
 * The Weights dialog's draft over [selection]: one weight per role, snapped as its font allows (variable fonts slide
 * continuously, static fonts snap to their weights, single-weight fonts don't move). Done hands [weights] to the flow.
 */
@Stable
class WeightsDraftState(private val selection: FontSelection) {
    var weights: RoleWeights by mutableStateOf(selection.weights)
        private set

    fun options(role: WeightRole): FontWeightOptions = selection.choiceFor(role.font).weightOptions()

    /** Sets [role] from a slider position or a key step, snapped by [options]. */
    fun set(role: WeightRole, weight: Float) {
        weights = weights.with(role, options(role).snap(weight))
    }

    /** One key step: ±10 (Page keys ±100) for a variable font, the neighbouring stop for a static one. */
    fun step(role: WeightRole, direction: Int, large: Boolean) {
        val current = weights.of(role)
        when (val options = options(role)) {
            is FontWeightOptions.Continuous -> set(role, (current + direction * if (large) 100 else 10).toFloat())
            is FontWeightOptions.Stops -> {
                val index = options.weights.indexOf(options.snap(current.toFloat()))
                val target = (index + direction * if (large) 2 else 1).coerceIn(0, options.weights.lastIndex)
                weights = weights.with(role, options.weights[target])
            }
            is FontWeightOptions.Single -> Unit
        }
    }

    /** Home and End. */
    fun toEnd(role: WeightRole, max: Boolean) {
        val options = options(role)
        weights = weights.with(role, if (max) options.max else options.min)
    }

    /** Reset: back to the fonts' defaults. */
    fun reset() {
        weights = selection.defaultWeights
    }
}

/** The display name of a font choice: the catalogue's, or a system family's own name. */
val FontChoice.displayName: String
    get() = when (this) {
        is FontChoice.Catalog -> family?.displayName ?: id
        is FontChoice.System -> familyName
    }

/** "Raleway 500" where the body weight isn't 400 (the body cards' caption). */
fun FontChoice.nameWithBodyWeight(): String {
    val weight = family?.bodyWeight ?: 400
    return if (weight != 400) "$displayName $weight" else displayName
}

/** The supporting line of "Choose different theme" and "Edit custom theme": "Editorial · Instrument Serif · Raleway · IBM Plex Mono". */
fun fontsLine(name: String?, selection: FontSelection): String =
    (listOfNotNull(name) + listOf(selection.heading, selection.body, selection.code).map { it.displayName }.distinct()).joinToString(" · ")

/** The Weights row's supporting text: "Theme defaults" or the six numbers. */
fun weightsLine(selection: FontSelection): String = with(selection.weights) {
    if (this == selection.defaultWeights) "Theme defaults"
    else "Title $pageTitle · H1/H2 $headingLarge · H3 $headingSmall · body $body · interface $interfaceBase · code $code"
}
