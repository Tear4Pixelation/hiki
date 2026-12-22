package io.hiki.app.code

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.core.lang.TokenKind
import io.hiki.core.markdown.BracketNesting
import io.hiki.core.markdown.LatexToken
import io.hiki.core.markdown.LatexTokenKind

/**
 * The code field's look in one place (ui-code-field.md "Look"): every colour, the font and the metrics, so the look can
 * change later without touching the component. Colours come from the colour scheme (light, dark and dynamic colour),
 * never hard-coded. Values are the approved mockup's (`Protiki/databases/code-field.css`, first block).
 */
object HikiCodeFieldDefaults {
    @Composable
    fun colors(): HikiCodeFieldColors {
        val scheme = MaterialTheme.colorScheme
        return HikiCodeFieldColors(
            keyword = scheme.primary,
            string = scheme.tertiary,
            number = scheme.secondary,
            type = scheme.onTertiaryContainer,
            function = scheme.onSurface,
            property = scheme.onSurface,
            variable = scheme.onSurface,
            identifier = scheme.onSurface,
            text = scheme.onSurface,
            operator = scheme.onSurfaceVariant,
            punctuation = scheme.onSurfaceVariant,
            comment = scheme.outline,
            invalid = scheme.error,
            error = scheme.error,
            container = scheme.surfaceContainerHighest,
            containerHover = scheme.onSurface.copy(alpha = 0.08f).compositeOver(scheme.surfaceContainerHighest),
            indicator = scheme.onSurfaceVariant,
            focusedIndicator = scheme.primary,
            caret = scheme.primary,
            selection = scheme.primary.copy(alpha = 0.26f),
            label = scheme.onSurfaceVariant,
            focusedLabel = scheme.primary,
            placeholder = scheme.onSurfaceVariant,
            status = scheme.onSurfaceVariant,
            resultChip = scheme.surfaceContainerHighest,
            onResultChip = scheme.onSurface,
            errorNote = scheme.onSurfaceVariant,
            menuContainer = scheme.tertiaryContainer,
            menuContent = scheme.onTertiaryContainer,
            // Depth-coloured brackets (ui-code-field.md "Look", ui-math.md "Highlighting"): neighbouring depths differ,
            // and none is the keyword (primary), number (secondary) or comment (outline) role.
            brackets = listOf(scheme.tertiary, scheme.onPrimaryContainer, scheme.onTertiaryContainer),
        )
    }

    val metrics: HikiCodeFieldMetrics = HikiCodeFieldMetrics()

    /** The container: 4 dp top corners (an M3 filled field). */
    val shape = RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp)
}

/**
 * Token colours and the field's own colours (ui-code-field.md "Look", the `--cf-*` tokens). Equal by value, so
 * [HikiCodeFieldDefaults.colors] giving a new instance on each recomposition doesn't re-colour the text.
 */
@Immutable
data class HikiCodeFieldColors(
    val keyword: Color,
    val string: Color,
    val number: Color,
    val type: Color,
    val function: Color,
    val property: Color,
    val variable: Color,
    val identifier: Color,
    val text: Color,
    val operator: Color,
    val punctuation: Color,
    val comment: Color,
    val invalid: Color,
    val error: Color,
    val container: Color,
    val containerHover: Color,
    val indicator: Color,
    val focusedIndicator: Color,
    val caret: Color,
    val selection: Color,
    val label: Color,
    val focusedLabel: Color,
    val placeholder: Color,
    val status: Color,
    val resultChip: Color,
    val onResultChip: Color,
    val errorNote: Color,
    val menuContainer: Color,
    val menuContent: Color,
    /** Bracket pairs by nesting depth, cycling; an unmatched bracket is [error]. */
    val brackets: List<Color>,
) {
    /** The colour of a bracket at [depth] ([BracketNesting.UNMATCHED]: [error]). */
    fun bracket(depth: Int): Color = if (depth < 0 || brackets.isEmpty()) error else brackets[depth % brackets.size]

    /**
     * The colour of a LaTeX token (ui-math.md "Highlighting"), in the code field's roles so both read as one family:
     * commands as keywords, `\text{…}` arguments as strings, environment names as types, `^ _ & $` as operators.
     */
    fun ofLatex(token: LatexToken): Color = when (token.kind) {
        LatexTokenKind.Command -> keyword
        LatexTokenKind.Bracket -> bracket(token.depth)
        LatexTokenKind.UnmatchedBracket -> error
        LatexTokenKind.Script, LatexTokenKind.Alignment, LatexTokenKind.MathDelimiter -> operator
        LatexTokenKind.Environment -> type
        LatexTokenKind.Number -> number
        LatexTokenKind.Comment -> comment
        LatexTokenKind.Text -> string
    }

    /** The colour of a token kind. */
    fun of(kind: TokenKind): Color = when (kind) {
        TokenKind.Keyword -> keyword
        TokenKind.String -> string
        TokenKind.Number -> number
        TokenKind.Comment -> comment
        TokenKind.Invalid -> invalid
        TokenKind.Operator -> operator
        TokenKind.Punctuation -> punctuation
        TokenKind.Type -> type
        TokenKind.Function -> function
        TokenKind.Property -> property
        TokenKind.Variable -> variable
        TokenKind.Identifier -> identifier
    }
}

/** The metrics (ui-code-field.md "Metrics"). */
@Immutable
data class HikiCodeFieldMetrics(
    val fontSize: TextUnit = 13.sp,
    val lineHeight: TextUnit = 20.sp,
    val lineHeightDp: Dp = 20.dp,
    /** Multi-line padding: 12 dp top / bottom, 12 dp start, 16 dp end; single-line 8 dp top / bottom. */
    val verticalPadding: Dp = 12.dp,
    val singleLineVerticalPadding: Dp = 8.dp,
    val startPadding: Dp = 12.dp,
    val endPadding: Dp = 16.dp,
    /** With a label: the label at 16 dp start, 6 dp top (12 / 16 sp, 0.4 tracking); the text 24 + 2 dp top, 16 dp start. */
    val labelStart: Dp = 16.dp,
    val labelTop: Dp = 6.dp,
    val labelFontSize: TextUnit = 12.sp,
    val labelLineHeight: TextUnit = 16.sp,
    val labelTracking: TextUnit = 0.4.sp,
    val labelledTextTop: Dp = 26.dp,
    val labelledTextStart: Dp = 16.dp,
    val labelledSingleLineBottom: Dp = 6.dp,
    val indicator: Dp = 1.dp,
    val focusedIndicator: Dp = 2.dp,
    /** The error underline: 1.5 dp wavy, 4 dp below the baseline. */
    val errorUnderline: Dp = 1.5.dp,
    val errorUnderlineOffset: Dp = 4.dp,
    /** Error line: 12 / 16 sp, padding 0 16 0 12 dp, 6 dp after the 16 dp icon. */
    val errorFontSize: TextUnit = 12.sp,
    val errorLineHeight: TextUnit = 16.sp,
    val errorStart: Dp = 12.dp,
    val errorEnd: Dp = 16.dp,
    val errorIcon: Dp = 16.dp,
    val errorIconGap: Dp = 6.dp,
    /** Status line: 14 / 20 sp (13 sp single-line), 6 dp above (2 dp single-line), gaps 6 / 16 dp. */
    val statusFontSize: TextUnit = 14.sp,
    val statusSingleLineFontSize: TextUnit = 13.sp,
    val statusLineHeight: TextUnit = 20.sp,
    val statusTop: Dp = 6.dp,
    val statusSingleLineTop: Dp = 2.dp,
    val statusGap: Dp = 6.dp,
    val statusRowGap: Dp = 16.dp,
    /** Result chip: 24 dp, 8 dp padding, 6 dp corners, 12 sp medium 0.5 tracking, 4 dp after "Returns". */
    val chipHeight: Dp = 24.dp,
    val chipPadding: Dp = 8.dp,
    val chipCorner: Dp = 6.dp,
    val chipFontSize: TextUnit = 12.sp,
    val chipTracking: TextUnit = 0.5.sp,
    val chipGap: Dp = 4.dp,
    /** 4 dp between the field, the error line and the status line. */
    val spacing: Dp = 4.dp,
    /** Suggestions menu (ui-code-field.md "Suggestions menu"). */
    val menuMinWidth: Dp = 240.dp,
    val menuMaxWidth: Dp = 380.dp,
    val menuMaxHeight: Dp = 320.dp,
    val menuMaxHeightFraction: Float = 0.6f,
    val menuGroupGap: Dp = 2.dp,
    val menuOuterCorner: Dp = 16.dp,
    val menuInnerCorner: Dp = 8.dp,
    val menuGroupVerticalPadding: Dp = 2.dp,
    val menuGroupHorizontalPadding: Dp = 4.dp,
    val menuElevation: Dp = 3.dp,
    val menuStartFromCaret: Dp = 16.dp,
    val menuBelowLine: Dp = 6.dp,
    val menuWindowMargin: Dp = 8.dp,
    val sectionFontSize: TextUnit = 12.sp,
    val sectionLineHeight: TextUnit = 16.sp,
    val sectionTracking: TextUnit = 0.5.sp,
    val sectionPaddingTop: Dp = 10.dp,
    val sectionPaddingHorizontal: Dp = 16.dp,
    val sectionPaddingBottom: Dp = 6.dp,
    val sectionAlpha: Float = 0.8f,
    val itemMinHeight: Dp = 40.dp,
    val itemHorizontalPadding: Dp = 16.dp,
    val itemGap: Dp = 12.dp,
    val itemCorner: Dp = 4.dp,
    val itemEndCorner: Dp = 12.dp,
    val itemIcon: Dp = 20.dp,
    val itemFontSize: TextUnit = 13.sp,
    val detailFontSize: TextUnit = 12.sp,
    val detailAlpha: Float = 0.75f,
    val detailMaxWidth: Dp = 180.dp,
    val itemActiveAlpha: Float = 0.08f,
)
