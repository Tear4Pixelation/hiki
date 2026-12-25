package io.hiki.app.spelling

import io.hiki.core.find.FindUnitKey
import io.hiki.core.markdown.TextRange
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A text of the page to check: [key] as the find bar names it, [text] as stored (raw). */
data class SpellBlock(val key: FindUnitKey, val text: String) {
    internal val kind: SpellTextKind
        get() = when (key) {
            FindUnitKey.Title, is FindUnitKey.ImageCaption -> SpellTextKind.Plain
            is FindUnitKey.TableCell -> SpellTextKind.Cell
            is FindUnitKey.Block, is FindUnitKey.Embedded -> SpellTextKind.Block
        }
}

/** The collapsed caret: a raw [offset] in the text of [key]. */
data class SpellCaret(val key: FindUnitKey, val offset: Int)

/**
 * The checking of one open page ([SpellChecking.openPage]). The UI calls [update] with every change of the page, the
 * visible part or the caret, and draws [issues] of each block. Main thread only; nothing here blocks it.
 *
 * What is on the screen is checked first, then the rest of the page block by block, with a pause while the user types.
 */
class SpellCheckSession internal constructor(
    private val checking: SpellChecking,
    private val scope: CoroutineScope,
    readOnly: Boolean,
    private val onClose: (SpellCheckSession) -> Unit,
) {
    private class BlockState(val key: FindUnitKey, val kind: SpellTextKind, var text: String) {
        /** Edited less than [TYPING_PAUSE_MILLIS] ago: not checked yet. */
        var isBeingEdited = false
        var checkable: CheckableText? = null

        // Which language is it?
        var detectedText: String? = null

        /** The text [clearLanguage] and [writtenIn] were decided for. */
        var decidedText: String? = null

        /** The one of the user's languages it is clearly written in. */
        var clearLanguage: String? = null

        /** The one of all languages it is clearly written in. */
        var writtenIn: String? = null
        var proseLength = 0

        /** The language to check it in; null: not checked. */
        var language: String? = null

        // What was found?
        var checkedText: String? = null
        var checkedLanguage: String? = null
        var checkedCode: String? = null
        var found: List<PageSpellIssue> = emptyList()

        fun forgetCheck() {
            checkedText = null
            checkedLanguage = null
            checkedCode = null
            found = emptyList()
        }
    }

    /** The word being typed: from an edit in it until the caret moves without one. */
    private class TypedWord(val key: FindUnitKey, val range: TextRange)

    private var lastBlocks: List<SpellBlock> = emptyList()
    private var blocks: Map<FindUnitKey, BlockState> = emptyMap()
    private var visible: Set<FindUnitKey> = emptySet()
    private var caret: SpellCaret? = null
    private var typedWord: TypedWord? = null
    private val shownIssues = HashMap<FindUnitKey, MutableStateFlow<List<PageSpellIssue>>>()
    private val ignoredWords = HashSet<String>()
    private val ignoredMatches = HashSet<Pair<String, String>>()

    private var isReadOnly = readOnly
    private var isClosed = false
    private var worker: Job? = null
    private var typingPause: Job? = null

    /** The block the [worker] is at. */
    private var current: BlockState? = null
    private var isPlanOutdated = false

    /** Whether the user typed less than [TYPING_PAUSE_MILLIS] ago: only the screen is worked on. */
    private var isTyping = false

    /** Whether the caret got to its place without an edit. */
    private var isCaretMoved = false
    private var lastIssueId = 0L
    private var isPageListOutdated = false
    private var pageListUpdate: Job? = null
    private val mutablePageIssues = MutableStateFlow<List<PageSpellEntry>>(emptyList())
    private val mutableIsChecking = MutableStateFlow(false)
    private val mutableCaretIssue = MutableStateFlow<PageSpellEntry?>(null)

    /** The languages this page is written in, by the rule for new languages. */
    private var pageLanguages: List<String> = emptyList()

    private val config: SpellConfig get() = checking.config
    private val isActive: Boolean get() = !isClosed && !isReadOnly && config.enabled

    // region For the UI

    /** The issues to draw in the text of [key], in order. The same flow for as long as the page is open. */
    fun issues(key: FindUnitKey): StateFlow<List<PageSpellIssue>> = flowOf(key).asStateFlow()

    /** The shown issues of the whole page in order, as far as it is checked. */
    val pageIssues: StateFlow<List<PageSpellEntry>> = mutablePageIssues.asStateFlow()

    /** Whether parts of the page still wait for their check. */
    val isChecking: StateFlow<Boolean> = mutableIsChecking.asStateFlow()

    /**
     * The issue the caret is in or at an end of. Null right after typing: only a caret that moved there without an
     * edit counts. While there is one, the page offers its corrections (the Fixes chip).
     */
    val caretIssue: StateFlow<PageSpellEntry?> = mutableCaretIssue.asStateFlow()

    /**
     * The first issue at or after [caret] (null: the start of the page), from the start again after the last one. The
     * one the caret is in or at the end of comes last, so the caret belongs at the end of the issue it was moved to.
     */
    fun nextIssue(caret: SpellCaret?): PageSpellEntry? {
        val entries = shownEntries()
        val caretBlock = blocks.keys.indexOf(caret?.key ?: return entries.firstOrNull())
        val order = blocks.keys.withIndex().associate { (index, key) -> key to index }
        return entries.firstOrNull { entry ->
            val block = order.getValue(entry.key)
            block > caretBlock || (block == caretBlock && entry.issue.start >= caret.offset)
        } ?: entries.firstOrNull()
    }

    /**
     * The page as it is now: all its [blocks] in order with their raw texts, the keys of those on the screen, and the
     * caret (null: none, or a selection). Text and caret must be of the same moment. Cheap when little changed, most
     * of all when unchanged [SpellBlock]s are the same objects as before.
     */
    fun update(blocks: List<SpellBlock>, visible: Set<FindUnitKey>, caret: SpellCaret?) {
        if (isClosed) return
        val isPageChanged = blocks !== lastBlocks
        val changes = if (isPageChanged) updateBlocks(blocks) else emptyMap()
        val isViewChanged = visible != this.visible
        this.visible = visible
        updateCaret(caret, changes)
        if (changes.isNotEmpty()) {
            awaitTypingPause(isOwnEdit = caret != null && caret.key in changes)
        } else if (isViewChanged || isPageChanged) {
            work()
        }
        updatePageList()
    }

    /** Whether the page can't be edited (now): then nothing is checked or shown. */
    fun setReadOnly(readOnly: Boolean) {
        if (isReadOnly == readOnly) return
        isReadOnly = readOnly
        if (isActive) work() else stop()
        updatePageList()
    }

    /** The shown issue at or directly before the raw [offset], the shortest one first. */
    fun issueAt(key: FindUnitKey, offset: Int): PageSpellIssue? = shownIssues[key]?.value.orEmpty().closestTo(offset)

    /** Like [issueAt], also for the word being typed, whose issue isn't shown yet: for a user who asks for its corrections. */
    fun correctableAt(key: FindUnitKey, offset: Int): PageSpellIssue? {
        val block = blocks[key]?.takeIf { isActive } ?: return null
        return block.found.filter(::isAccepted).closestTo(offset)
    }

    /** The issue with [id] in the text of [key] as it is now, or null if it is gone. */
    fun currentIssue(key: FindUnitKey, id: Long): PageSpellIssue? {
        val block = blocks[key]?.takeIf { isActive } ?: return null
        return block.found.firstOrNull { it.id == id && isAccepted(it) }
    }

    /** Whether the text of [key] still waits for its check, so what is known of it may be incomplete. */
    fun isWaiting(key: FindUnitKey): Boolean {
        val block = blocks[key]?.takeIf { isActive } ?: return false
        return block.isBeingEdited || needsCheck(block)
    }

    private fun List<PageSpellIssue>.closestTo(offset: Int): PageSpellIssue? =
        filter { offset in it.start..it.end }.minWithOrNull(compareBy({ offset == it.end }, { it.end - it.start }, { it.kind }))

    /**
     * The raw edit that writes [replacement] in place of [issue] and keeps the formatting around it. Null if the issue
     * is gone, because its text changed since.
     */
    fun correct(key: FindUnitKey, issue: PageSpellIssue, replacement: String): SpellEdit? {
        val block = blocks[key] ?: return null
        val now = block.found.firstOrNull { it.id == issue.id } ?: return null
        return SpellCorrection.edit(block.text, now.start, now.end, replacement, block.kind)
    }

    /** "Ignore": this word (or this rule at this text) on this page until it is closed. */
    fun ignore(issue: PageSpellIssue) {
        when (issue.kind) {
            SpellIssueKind.Spelling -> ignoredWords += normalizedWord(issue.word)
            SpellIssueKind.Grammar -> ignoredMatches += issue.rule to issue.word
        }
        blocks.values.forEach(::show)
        updatePageList()
    }

    /** "Add to dictionary". */
    fun addToDictionary(issue: PageSpellIssue) = checking.dictionary.addWord(issue.word)

    /** "Turn off this rule". */
    fun turnOffRule(issue: PageSpellIssue) = checking.dictionary.turnOffRule(issue.rule, issue.message)

    /** The page was closed or another one opened. */
    fun close() {
        if (isClosed) return
        isClosed = true
        stop()
        updatePageList()
        onClose(this)
    }

    // endregion

    // region Changes

    /** Takes over [next]; returns the changed part of each edited text. */
    private fun updateBlocks(next: List<SpellBlock>): Map<FindUnitKey, TextRange> {
        val former = lastBlocks
        lastBlocks = next
        val changes = HashMap<FindUnitKey, TextRange>()
        var deleted: Set<FindUnitKey> = emptySet()
        // Typing changes one text and no keys: the states stay as they are then.
        if (former.size != next.size || next.indices.any { next[it] !== former[it] && next[it].key != former[it].key }) {
            val states = LinkedHashMap<FindUnitKey, BlockState>()
            for (block in next) states[block.key] = blocks[block.key] ?: BlockState(block.key, block.kind, block.text)
            deleted = blocks.keys - states.keys
            blocks = states
            deleted.forEach { key -> shownIssues[key]?.value = emptyList() }
            isPageListOutdated = true
        }
        for (i in next.indices) {
            val block = next[i]
            if (former.getOrNull(i) === block) continue
            val state = blocks.getValue(block.key)
            if (state.text == block.text) continue
            changes[block.key] = changedRange(state.text, block.text)
            state.found = state.found.movedBy(state.text, block.text)
            state.text = block.text
            state.checkable = null
            state.isBeingEdited = isActive
            show(state)
        }
        isPlanOutdated = true
        val outdated = current
        if (outdated != null && (outdated.key in deleted || outdated.key in changes)) worker?.cancel()
        return changes
    }

    private fun updateCaret(next: SpellCaret?, changes: Map<FindUnitKey, TextRange>) {
        val formerWord = typedWord
        val isMoved = next != caret
        caret = next
        val text = next?.let { blocks[it.key]?.text }
        if (next == null || text == null) {
            typedWord = null
            isCaretMoved = false
        } else {
            val word = wordAround(text, next.offset)
            val change = changes[next.key]
            // Another person's edit elsewhere in the block moves the caret too, but isn't typing.
            val isTyped = change != null && change.start <= word.end && change.end >= word.start
            typedWord = when {
                isTyped -> TypedWord(next.key, word)
                formerWord?.key == next.key && (change != null || !isMoved) -> TypedWord(next.key, word)
                else -> null
            }
            if (isTyped) checking.languages.userTyped()
            if (isTyped) isCaretMoved = false else if (isMoved && change == null) isCaretMoved = true
        }
        if (typedWord == null && formerWord == null) return
        setOfNotNull(formerWord?.key, typedWord?.key).forEach { key -> blocks[key]?.let(::show) }
    }

    /** Checks the edited blocks after a pause. Each of the user's own edits prolongs it, those of others don't. */
    private fun awaitTypingPause(isOwnEdit: Boolean) {
        if (!isActive || (isTyping && !isOwnEdit)) return
        typingPause?.cancel()
        isTyping = true
        mutableIsChecking.value = true
        typingPause = scope.launch {
            delay(TYPING_PAUSE_MILLIS)
            isTyping = false
            blocks.values.forEach { it.isBeingEdited = false }
            work()
        }
    }

    internal fun configChanged(previous: SpellConfig) {
        if (!isActive) {
            stop()
            updatePageList()
            return
        }
        val areLanguagesChanged = config.mine != previous.mine
        if (areLanguagesChanged || config.ready != previous.ready || config.findsLanguages != previous.findsLanguages) {
            for (block in blocks.values) {
                if (areLanguagesChanged) {
                    block.decidedText = null
                    block.clearLanguage = null
                }
                // Without the engine's files nothing could be detected.
                if (areLanguagesChanged || config.findsLanguages != previous.findsLanguages || block.decidedText == null) block.detectedText = null
                val checkedLanguage = block.checkedLanguage
                if (checkedLanguage != null && (checkedLanguage !in config.mine || checkedLanguage !in config.ready)) block.forgetCheck()
            }
            restart()
        }
        blocks.values.forEach(::show)
        updatePageList()
        work()
    }

    /** [language] has newer data: its texts are checked again, and what was found stays until then. */
    internal fun languageUpdated(language: String) {
        blocks.values.filter { it.checkedLanguage == language }.forEach { it.checkedText = null }
        // Not work(): a check that is running may still answer with the old data.
        restart()
    }

    /** Stops all work and shows nothing; what is known about the languages stays. */
    private fun stop() {
        worker?.cancel()
        typingPause?.cancel()
        isTyping = false
        mutableIsChecking.value = false
        isPageListOutdated = true
        for (block in blocks.values) {
            block.isBeingEdited = false
            block.forgetCheck()
        }
        shownIssues.values.forEach { it.value = emptyList() }
        pageLanguages = emptyList()
        checking.languages.pageWrittenIn(this, emptyList())
    }

    internal suspend fun awaitStopped() {
        worker?.cancelAndJoin()
    }

    // endregion

    // region Showing

    private fun flowOf(key: FindUnitKey) = shownIssues.getOrPut(key) { MutableStateFlow(emptyList()) }

    private fun show(block: BlockState) {
        if (block.found.isEmpty() && block.key !in shownIssues) return
        val flow = flowOf(block.key)
        val shown = if (isActive) block.found.filter { isShown(block, it) } else emptyList()
        if (flow.value == shown) return
        flow.value = shown
        isPageListOutdated = true
    }

    private fun shownEntries(): List<PageSpellEntry> =
        blocks.keys.flatMap { key -> shownIssues[key]?.value.orEmpty().map { PageSpellEntry(key, it) } }

    /** Brings [pageIssues] and [caretIssue] up to date. */
    private fun updatePageList() {
        if (isPageListOutdated) {
            isPageListOutdated = false
            mutablePageIssues.value = shownEntries()
        }
        val at = caret?.takeIf { isCaretMoved }
        mutableCaretIssue.value = at?.let { issueAt(it.key, it.offset) }?.let { PageSpellEntry(at.key, it) }
    }

    /** The same for the checks, which find something in many blocks one after another. */
    private fun updatePageListSoon() {
        if (pageListUpdate?.isActive == true) return
        pageListUpdate = scope.launch {
            delay(PAGE_LIST_MILLIS)
            updatePageList()
        }
    }

    private fun isShown(block: BlockState, issue: PageSpellIssue): Boolean {
        val typed = typedWord
        if (typed != null && typed.key == block.key && issue.start < typed.range.end && typed.range.start < issue.end) return false
        return isAccepted(issue)
    }

    /** Whether the settings, the dictionary and "Ignore" leave [issue]. */
    private fun isAccepted(issue: PageSpellIssue): Boolean {
        if (issue.rule in config.disabledRules) return false
        return when (issue.kind) {
            SpellIssueKind.Spelling -> config.spelling && !config.words.acceptWord(issue.word, issue.startsSentence) &&
                !ignoredWords.acceptWord(issue.word, issue.startsSentence)
            SpellIssueKind.Grammar -> config.grammar && (issue.rule to issue.word) !in ignoredMatches
        }
    }

    // endregion

    // region Work

    /** Goes on with what is left to do, in the order of the page as it is now. */
    private fun work() {
        if (!isActive) return
        isPlanOutdated = true
        if (worker?.isActive != true) restart()
    }

    private fun restart() {
        if (!isActive) return
        val former = worker
        former?.cancel()
        worker = scope.launch {
            former?.join()
            while (true) {
                val steps = nextSteps()
                if (steps.isEmpty()) break
                mutableIsChecking.value = true
                for (step in steps) {
                    if (isPlanOutdated) break
                    try {
                        step()
                    } finally {
                        current = null
                    }
                }
            }
            updatePageList()
            if (!isTyping) mutableIsChecking.value = false
        }
    }

    private val detects: Boolean get() = config.mine.size > 1 || config.findsLanguages

    /**
     * The most urgent steps, or none if everything is done. A visible block whose language is unclear waits until the
     * whole page is detected, since the nearest clear block decides.
     */
    private fun nextSteps(): List<suspend () -> Unit> {
        isPlanOutdated = false
        findPageLanguages()
        resolveLanguages()
        val settled = blocks.values.filter { !it.isBeingEdited }.sortedBy { it.key != caret?.key }
        val (onScreen, offScreen) = settled.partition { it.key in visible }
        fun detection(among: List<BlockState>) =
            if (detects) among.filter { it.detectedText != it.text }.map<BlockState, suspend () -> Unit> { { detect(it) } } else emptyList()
        fun check(among: List<BlockState>) = among.filter(::needsCheck).map<BlockState, suspend () -> Unit> { { check(it) } }
        return detection(onScreen)
            .ifEmpty { check(onScreen.filter { config.mine.size == 1 || it.clearLanguage != null }) }
            .ifEmpty { if (isTyping) emptyList() else detection(offScreen).map(::unhurried) }
            .ifEmpty { check(onScreen) }
            .ifEmpty { if (isTyping) emptyList() else check(offScreen).map(::unhurried) }
    }

    /** [step] and then a moment for the rest of the app: a long page takes thousands of steps. */
    private fun unhurried(step: suspend () -> Unit): suspend () -> Unit = {
        step()
        delay(OFF_SCREEN_PAUSE_MILLIS)
    }

    private fun needsCheck(block: BlockState): Boolean {
        val language = block.language ?: return false
        return language in config.ready && (block.checkedText != block.text || block.checkedCode != config.checkCodes[language])
    }

    /**
     * Languages with three clear blocks or 300 characters; a quoted sentence isn't enough. But one is, if it is most of
     * the page and nothing is in the user's languages: a page that was just begun.
     */
    private fun findPageLanguages() {
        val written = if (config.findsLanguages) blocks.values.filter { it.writtenIn != null }.groupBy { it.writtenIn!! } else emptyMap()
        val isMine = blocks.values.any { it.clearLanguage != null || it.writtenIn in config.mine }
        val isBegunIn = if (isMine || blocks.values.any { it.detectedText == null }) {
            null
        } else {
            val pageLength = blocks.values.sumOf { it.proseLength }
            written.entries.firstOrNull { (_, among) -> among.sumOf { it.proseLength } * 2 > pageLength }?.key
        }
        pageLanguages = written
            .filter { (language, among) ->
                val length = among.sumOf { it.proseLength }
                among.size >= CLEAR_BLOCKS_OF_A_PAGE_LANGUAGE || length >= LENGTH_OF_A_PAGE_LANGUAGE || (isBegunIn == language && length >= LENGTH_OF_A_BEGUN_PAGE)
            }
            .entries.sortedByDescending { (_, among) -> among.sumOf { it.proseLength } }.map { it.key }
        checking.languages.pageWrittenIn(this, pageLanguages)
    }

    private fun resolveLanguages() {
        val mine = config.mine
        val ordered = blocks.values.toList()
        val clearAt = ordered.indices.filter { ordered[it].clearLanguage in mine }
        var following = 0
        ordered.forEachIndexed { index, block ->
            while (following < clearAt.size && clearAt[following] < index) following++
            val writtenIn = block.writtenIn
            val language = when {
                // Clearly in a language that isn't the user's: checked as another one, every word is wrong.
                writtenIn != null && writtenIn !in mine -> null
                mine.size <= 1 -> mine.firstOrNull()
                block.clearLanguage in mine -> block.clearLanguage
                else -> {
                    val before = clearAt.getOrNull(following - 1)
                    val after = clearAt.getOrNull(following)
                    val nearest = if (before == null || (after != null && after - index < index - before)) after else before
                    nearest?.let { ordered[it].clearLanguage } ?: mine.first()
                }
            }
            block.language = language
            if (language == null && block.checkedText != null) {
                block.forgetCheck()
                show(block)
            }
        }
    }

    private suspend fun detect(block: BlockState) {
        current = block
        val text = block.text
        val decidedText = block.decidedText
        // Only a text that became another one is looked at again: typing never makes the language go back and forth.
        val isDecided = decidedText != null && isMostlySame(decidedText, text)
        val prose = checkableOf(block).proseText
        val hasWords = prose.any { it.isLetter() }
        val writtenIn = if (isDecided || !hasWords || !config.findsLanguages) null else engineDetect(prose, allLanguages())
        val mine = config.mine
        val clear = when {
            isDecided || !hasWords || mine.size < 2 -> null
            writtenIn in mine -> writtenIn
            else -> engineDetect(prose, mine.toSet())?.takeIf { it in mine }
        }
        if (block.text != text) return
        block.detectedText = text
        block.proseLength = prose.length
        // Off the screen the check may be long in coming: not kept for thousands of blocks.
        if (block.key !in visible) block.checkable = null
        when {
            !hasWords -> {
                block.decidedText = null
                block.clearLanguage = null
                block.writtenIn = null
            }
            clear != null || writtenIn != null -> {
                block.decidedText = text
                block.clearLanguage = clear ?: block.clearLanguage
                block.writtenIn = writtenIn
            }
        }
    }

    private fun allLanguages(): Set<String> =
        checking.engine.languages.map { it.code }.filterTo(LinkedHashSet()) { it !in UNDETECTABLE_LANGUAGES || it in config.mine } + OTHER_LANGUAGE

    private suspend fun engineDetect(prose: String, candidates: Set<String>): String? = try {
        checking.engine.detect(prose, candidates)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private suspend fun check(block: BlockState) {
        current = block
        val text = block.text
        val language = block.language ?: return
        val checkCode = config.checkCodes[language] ?: return
        val checkable = checkableOf(block)
        val issues = when {
            checkable.proseText.isEmpty() -> emptyList()
            else -> checking.cache.get(checkable.text, language, checkCode) ?: engineCheck(checkable.text, language, checkCode)
        }
        val found = if (issues.isEmpty()) emptyList() else withContext(checking.workDispatcher) { checkable.toPageIssues(issues, checkCode) }
        if (block.text != text) return
        block.checkedText = text
        block.checkedLanguage = language
        block.checkedCode = checkCode
        block.found = found.withIdsOf(block.found) { ++lastIssueId }
        block.checkable = null
        show(block)
        updatePageListSoon()
    }

    private suspend fun engineCheck(text: String, language: String, checkCode: String): List<SpellIssue> {
        val issues = try {
            checking.engine.check(text, checkCode)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Not kept: the text is checked again when the page is opened next time.
            return emptyList()
        }
        // A language removed meanwhile gives an empty list, which says nothing about the text.
        if (checking.engine.states.value[language] != SpellLanguageState.Ready) return emptyList()
        checking.cache.put(text, language, checkCode, issues)
        return issues
    }

    private suspend fun checkableOf(block: BlockState): CheckableText {
        block.checkable?.let { return it }
        val text = block.text
        val checkable = withContext(checking.workDispatcher) { CheckableText.of(text, block.kind) }
        if (block.text == text) block.checkable = checkable
        return checkable
    }

    // endregion

    private companion object {
        const val TYPING_PAUSE_MILLIS = 300L
        const val PAGE_LIST_MILLIS = 100L
        const val OFF_SCREEN_PAUSE_MILLIS = 1L
        const val CLEAR_BLOCKS_OF_A_PAGE_LANGUAGE = 3
        const val LENGTH_OF_A_PAGE_LANGUAGE = 300
        const val LENGTH_OF_A_BEGUN_PAGE = 40
    }
}
