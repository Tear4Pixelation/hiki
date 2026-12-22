package io.hiki.app.fonts

/** A font for one role: a family of the catalogue ([FontRegistry]) or one installed on this device (desktop only). */
sealed interface FontChoice {
    data class Catalog(val id: String) : FontChoice

    /** A family installed on this device, by its name; if it's gone on a later start, the role falls back silently. */
    data class System(val familyName: String) : FontChoice

    /** The catalogue family, or null for a system font. */
    val family: FontFamilyInfo? get() = (this as? Catalog)?.let { FontRegistry.family(it.id) }

    companion object {
        private const val SYSTEM_PREFIX = "system:"

        internal fun encode(choice: FontChoice): String = when (choice) {
            is Catalog -> choice.id
            is System -> SYSTEM_PREFIX + choice.familyName
        }

        internal fun decode(text: String): FontChoice? = when {
            text.startsWith(SYSTEM_PREFIX) -> text.removePrefix(SYSTEM_PREFIX).takeIf { it.isNotBlank() }?.let(::System)
            FontRegistry.family(text) != null -> Catalog(text)
            else -> null
        }
    }
}

/**
 * The fonts of every role and their weights. [interfaceFont] null is "Same as body" (the default), so the interface
 * follows the body font when that changes.
 */
data class FontSelection(
    val heading: FontChoice,
    val body: FontChoice,
    val interfaceFont: FontChoice?,
    val code: FontChoice,
    val weights: RoleWeights,
) {
    /** The interface's font, [body] when "Same as body". */
    val effectiveInterface: FontChoice get() = interfaceFont ?: body

    fun choiceFor(role: FontRole): FontChoice = when (role) {
        FontRole.Heading -> heading
        FontRole.Body -> body
        FontRole.Interface -> effectiveInterface
        FontRole.Code -> code
    }

    /**
     * This selection with [role]'s font set to [choice] ("choosing a font resets its weights", ui-settings.md §2.1.1):
     * that role's weights go back to the family's defaults, and a new body font also resets the interface weight while
     * the interface is "Same as body". For [FontRole.Interface], null is "Same as body"; for the other roles null
     * changes nothing.
     */
    fun withFont(role: FontRole, choice: FontChoice?): FontSelection {
        val updated = when (role) {
            FontRole.Heading -> copy(heading = choice ?: return this)
            FontRole.Body -> copy(body = choice ?: return this)
            FontRole.Interface -> copy(interfaceFont = choice)
            FontRole.Code -> copy(code = choice ?: return this)
        }
        val defaults = defaultWeightsOf(updated)
        val resetRoles = WeightRole.entries.filter { weightRole ->
            weightRole.font == role || (role == FontRole.Body && weightRole.font == FontRole.Interface && updated.interfaceFont == null)
        }
        return updated.copy(weights = resetRoles.fold(updated.weights) { weights, weightRole -> weights.with(weightRole, defaults.of(weightRole)) })
    }

    /** The defaults of this selection's fonts (what Reset in the Weights dialog goes back to). */
    val defaultWeights: RoleWeights get() = defaultWeightsOf(this)

    companion object {
        fun of(preset: FontThemePreset): FontSelection = FontSelection(
            heading = FontChoice.Catalog(preset.headingFamily),
            body = FontChoice.Catalog(preset.bodyFamily),
            interfaceFont = null,
            code = FontChoice.Catalog(preset.codeFamily),
            weights = preset.weights,
        )
    }
}

/**
 * A weight [FontRegistry.defaultWeights] would give a system font: the platform resolves 400 and 700 (ui-settings.md
 * §2.1.1 "Installed"), so headings 700/700/700 and text 400.
 */
internal val SystemFontWeights: List<Int> = listOf(400, 700)

/** The weights a role's font can be drawn at: a catalogue family's, or 400 · 700 for a system font. */
internal fun FontChoice.weightOptions(): FontWeightOptions = when (val family = family) {
    null -> FontWeightOptions.Stops(SystemFontWeights)
    else -> when {
        family.singleWeight -> FontWeightOptions.Single(family.staticWeights.single())
        family.variableWeights != null -> FontWeightOptions.Continuous(family.variableWeights)
        else -> FontWeightOptions.Stops(family.staticWeights.sorted())
    }
}

/** What a weight slider offers for a font: a continuous range, stops to snap to, or one weight (disabled). */
sealed interface FontWeightOptions {
    data class Continuous(val range: IntRange) : FontWeightOptions
    data class Stops(val weights: List<Int>) : FontWeightOptions
    data class Single(val weight: Int) : FontWeightOptions

    val min: Int get() = when (this) {
        is Continuous -> range.first
        is Stops -> weights.first()
        is Single -> weight
    }

    val max: Int get() = when (this) {
        is Continuous -> range.last
        is Stops -> weights.last()
        is Single -> weight
    }

    /** [weight] as this font can draw it: clamped and rounded, the nearest stop, or the one weight. */
    fun snap(weight: Float): Int = when (this) {
        is Continuous -> kotlin.math.round(weight).toInt().coerceIn(range)
        is Stops -> weights.minBy { kotlin.math.abs(it - weight) }
        is Single -> this.weight
    }
}

private fun defaultWeightsOf(selection: FontSelection): RoleWeights {
    val systemDefaults = RoleWeights(700, 700, 700, 400, 400, 400)
    val catalogDefaults = FontRegistry.defaultWeights(
        heading = selection.heading.family,
        body = selection.body.family,
        interfaceFamily = selection.effectiveInterface.family,
        code = selection.code.family,
    )
    return RoleWeights(
        pageTitle = if (selection.heading is FontChoice.System) systemDefaults.pageTitle else catalogDefaults.pageTitle,
        headingLarge = if (selection.heading is FontChoice.System) systemDefaults.headingLarge else catalogDefaults.headingLarge,
        headingSmall = if (selection.heading is FontChoice.System) systemDefaults.headingSmall else catalogDefaults.headingSmall,
        body = if (selection.body is FontChoice.System) systemDefaults.body else catalogDefaults.body,
        interfaceBase = if (selection.effectiveInterface is FontChoice.System) systemDefaults.interfaceBase else catalogDefaults.interfaceBase,
        code = catalogDefaults.code,
    )
}

/**
 * Settings → Appearance → Fonts (ui-settings.md §2.1.1): a preset ([presetId]) or Custom (null), and what it resolves to.
 * Follows the signed-in account ([AccountFontThemeBackend], synced without system font names); per device
 * (`ui.fontTheme`) for local use.
 */
data class FontThemeSetting(val presetId: String?, val selection: FontSelection) {
    val preset: FontThemePreset? get() = presetId?.let(FontRegistry::preset)

    companion object {
        fun preset(id: String): FontThemeSetting = FontThemeSetting(id, FontSelection.of(FontRegistry.preset(id) ?: FontRegistry.presets.first()))

        val Default: FontThemeSetting = preset(FontRegistry.DEFAULT)
        val Classic: FontThemeSetting = preset(FontRegistry.CLASSIC)

        /** A custom selection; one equal to a preset is stored as that preset. */
        fun custom(selection: FontSelection): FontThemeSetting =
            FontRegistry.presets.firstOrNull { FontSelection.of(it) == selection }?.let { FontThemeSetting(it.id, selection) }
                ?: FontThemeSetting(null, selection)

        private const val CUSTOM_PREFIX = "custom;"

        /**
         * The stored form: a preset's id (`classic`), or `custom;heading=inter;body=system:Noto Sans;interface=;
         * code=jetbrains-mono;weights=750,700,600,400,400,400` (interface empty: same as body; weights in
         * [WeightRole] order). `%`, `;` and `=` in a value (a system family's name) are percent-escaped.
         */
        fun encode(setting: FontThemeSetting): String {
            if (setting.presetId != null) return setting.presetId
            val selection = setting.selection
            val weights = with(selection.weights) { listOf(pageTitle, headingLarge, headingSmall, body, interfaceBase, code) }
            return CUSTOM_PREFIX + listOf(
                "heading" to FontChoice.encode(selection.heading),
                "body" to FontChoice.encode(selection.body),
                "interface" to (selection.interfaceFont?.let(FontChoice::encode) ?: ""),
                "code" to FontChoice.encode(selection.code),
                "weights" to weights.joinToString(","),
            ).joinToString(";") { (key, value) -> "$key=${escape(value)}" }
        }

        private fun escape(value: String): String = value.replace("%", "%25").replace(";", "%3B").replace("=", "%3D")

        private fun unescape(value: String): String = value.replace("%3D", "=").replace("%3B", ";").replace("%25", "%")

        /** The stored [text] as a setting; null for anything unreadable (the caller falls back). */
        fun decode(text: String?): FontThemeSetting? {
            if (text.isNullOrBlank()) return null
            if (!text.startsWith(CUSTOM_PREFIX)) return FontRegistry.preset(text)?.let { preset(it.id) }
            val fields = text.removePrefix(CUSTOM_PREFIX).split(';').mapNotNull { field ->
                val separator = field.indexOf('=')
                if (separator < 0) null else field.substring(0, separator) to unescape(field.substring(separator + 1))
            }.toMap()
            val fallback = FontSelection.of(FontRegistry.presets.first())
            val weightValues = fields["weights"]?.split(',')?.map { it.trim().toIntOrNull()?.coerceIn(1, 1000) }
            val weights = if (weightValues != null && weightValues.size == 6 && weightValues.all { it != null }) {
                val (pageTitle, headingLarge, headingSmall, body, interfaceBase) = weightValues.map { it!! }
                RoleWeights(pageTitle, headingLarge, headingSmall, body, interfaceBase, weightValues[5]!!)
            } else {
                fallback.weights
            }
            return FontThemeSetting(
                null,
                FontSelection(
                    heading = fields["heading"]?.let(FontChoice::decode) ?: fallback.heading,
                    body = fields["body"]?.let(FontChoice::decode) ?: fallback.body,
                    interfaceFont = fields["interface"]?.takeIf { it.isNotEmpty() }?.let(FontChoice::decode),
                    code = fields["code"]?.let(FontChoice::decode) ?: fallback.code,
                    weights = weights,
                ),
            )
        }

        /**
         * The keys some earlier version of the app has written on any device that ran it (the accounts, the first run,
         * the last page, the sidebar, appearance and editing). Any of them present: an existing install.
         */
        internal val INSTALL_MARKERS: List<String> = listOf(
            "app.firstRun", "accounts.registry", "content.lastOpenedPage", "sidebar.expandedPages", "sidebar.railExpanded",
            "ui.theme", "ui.dynamicColor", "ui.textScale", "ui.interfaceScale", "ui.motion", "ui.colorStyle",
            "editor.pageWidth", "editor.smartQuotes", "select.recentEmoji", "select.recentColors",
        )

        /**
         * The migration (ui-settings.md §2.1.1 "Migration"): with no font theme stored, an existing install keeps today's
         * look ([Classic]) and a new one gets [Default]. [isStored] tells whether a key holds a value.
         */
        fun initial(isStored: (String) -> Boolean): FontThemeSetting =
            if (INSTALL_MARKERS.any(isStored)) Classic else Default
    }
}
