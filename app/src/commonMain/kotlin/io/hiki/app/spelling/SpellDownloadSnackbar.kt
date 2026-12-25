package io.hiki.app.spelling

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import io.hiki.app.ui.snackbar.HikiStandingSnackbar

/** The question about languages to download or update, or its progress (docs/ui-spelling.md "The question (web)"). */
@Composable
fun spellDownloadSnackbar(compact: Boolean): HikiStandingSnackbar? {
    val languages = LocalSpellChecking.current?.languages ?: return null
    val question by languages.question.collectAsState()
    val transfer by languages.transfer.collectAsState()
    return transfer?.let { transferSnackbar(it, languages, compact) } ?: question?.let { questionSnackbar(it, languages, compact) }
}

private fun questionSnackbar(question: SpellLanguageQuestion, languages: SpellLanguages, compact: Boolean): HikiStandingSnackbar {
    val names = spellLanguageNames(question.languages)
    return HikiStandingSnackbar(
        key = question.kind to question.languages.map { it.code },
        message = when (question.kind) {
            SpellQuestionKind.Mine -> if (compact) "Check spelling?" else "Check spelling in $names?"
            SpellQuestionKind.Found -> "Check $names too?"
            SpellQuestionKind.Update -> if (compact) "Update spelling?" else "Update spelling for $names?"
        },
        detail = spellDownloadSize(question.downloadBytes),
        secondaryActionLabel = "Not now",
        onSecondaryAction = { languages.answer(SpellLanguageAnswer.NotNow) },
        actionLabel = if (question.kind == SpellQuestionKind.Update) "Update" else "Download",
        onAction = { languages.answer(SpellLanguageAnswer.Download) },
        isCompact = compact,
        onShown = languages::questionShown,
    )
}

private fun transferSnackbar(transfer: SpellTransfer, languages: SpellLanguages, compact: Boolean): HikiStandingSnackbar {
    val names = spellLanguageNames(transfer.languages)
    return if (transfer.hasFailed) {
        HikiStandingSnackbar(
            key = "failed" to names,
            message = "Couldn’t download $names",
            secondaryActionLabel = "Later",
            onSecondaryAction = languages::dismissTransfer,
            actionLabel = "Try again",
            onAction = languages::retryTransfer,
            isCompact = compact,
        )
    } else {
        HikiStandingSnackbar(
            key = "transfer" to names,
            message = "Downloading $names",
            progress = transfer.fraction,
            actionLabel = "Cancel",
            onAction = languages::cancelTransfer,
            isCompact = compact,
        )
    }
}
