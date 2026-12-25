package io.hiki.app.spelling

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** What the apps need of `manifest.json` (tools/spelling/README.md). */
@Serializable
internal data class SpellingManifest(val version: String, val languages: List<Language>) {
    @Serializable
    data class Language(
        val code: String,
        val name: String,
        val englishName: String,
        val variants: List<Variant>,
        val tokenizer: DataFile,
        val rules: DataFile,
    )

    @Serializable
    data class Variant(val code: String, val englishName: String)

    /** [brotli] is the same file compressed. The apps ship only that one. */
    @Serializable
    data class DataFile(val file: String, val brotli: Compressed)

    @Serializable
    data class Compressed(val file: String)

    fun spellLanguages(): List<SpellLanguage> = languages
        .map { language -> SpellLanguage(language.code, language.name, language.englishName, language.variants.map { SpellVariant(it.code, it.englishName) }) }
        .sortedBy { it.englishName }

    companion object {
        fun parse(json: String): SpellingManifest = spellingJson.decodeFromString(json)
    }
}

private val spellingJson = Json { ignoreUnknownKeys = true }

/** A match of the engine: [start] and [end] are UTF-16 offsets already. */
@Serializable
private data class EngineMatch(val rule: String, val start: Int, val end: Int, val message: String, val replacements: List<String>)

/** The issues in the JSON the engine returns for a text. */
internal fun parseSpellIssues(json: String): List<SpellIssue> = spellingJson.decodeFromString<List<EngineMatch>>(json).map { match ->
    val rule = stableRuleName(match.rule)
    SpellIssue(match.start, match.end, spellIssueKindOf(rule), rule, match.message, match.replacements)
}

/**
 * Rules of LanguageTool's XML files are called `CATEGORY/GROUP/NUMBER`. Only the group is stable: numbers change when
 * rules are added. The spell checkers and other rules in code have a plain name.
 */
internal fun stableRuleName(engineName: String): String = engineName.split('/').let { parts -> if (parts.size >= 2) parts[1] else engineName }

private val spellCheckerRule = Regex("(MORFOLOGIK|HUNSPELL)_RULE.*|.*_SPELLER_RULE|FR_SPELLING_RULE")

/** Rules about how single words or names are written, which are not part of a spell checker: "daß", "Georg Washintong". */
private val otherSpellingRule = Regex("OLD_SPELLING_RULE|.*_MULTITOKEN_SPELLING.*")

/** The names of the spell checkers are in `build/spelling.py` and `nlprule/src/rule/spelling` of our nlprule fork. */
internal fun spellIssueKindOf(rule: String): SpellIssueKind =
    if (spellCheckerRule.matches(rule) || otherSpellingRule.matches(rule)) SpellIssueKind.Spelling else SpellIssueKind.Grammar
