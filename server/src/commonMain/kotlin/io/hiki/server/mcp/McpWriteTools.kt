package io.hiki.server.mcp

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValueKind
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.CompoundEdits
import io.hiki.core.operations.OperationLimits
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.PropertyEntry
import io.hiki.core.properties.canonicalDateTimeOrNull
import io.hiki.core.properties.isDateText
import io.hiki.core.properties.isNumberText
import io.hiki.core.properties.planNewPageOfTypes
import io.hiki.core.properties.planSetValue
import io.hiki.core.properties.tagProblem
import io.hiki.core.properties.valueProblem
import io.hiki.core.sql.SqlStateView
import io.hiki.server.Principal
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `create_page`, `append_to_page`, `update_page` and `set_properties` (research/mcp-practices.md §4): each builds core
 * changes (`page.create`, `block.create` / `editText` / `delete`, `value.set` / `value.delete`) and pushes them through
 * the writer as the agent ([McpTools.push]), so the writer authorizes them like any client's. No change deletes for
 * good: removed blocks are soft-deleted (restorable from the page's history), and no tool deletes or moves pages.
 *
 * **Versions.** A page's version stands for the last write to its own rows ([McpHandles.version]); `update_page` needs
 * the version the agent read and refuses a stale one with the current one. (Between that check and the write another
 * client may still write: its edits and the agent's then meet as any two devices' do, with the text conflict rule.)
 */
internal class McpWriteTools(private val tools: McpTools) {
    private val places get() = tools.places
    private val handles get() = tools.handles

    private fun conflict(current: String): JsonObject = McpResults.error(
        "The page changed since you read it (current version: $current). Re-read it with read_page and apply your change to its current content.",
    )

    // ---- create_page ----

    suspend fun createPage(agent: Principal.Agent, arguments: McpArguments, target: McpTarget): JsonObject {
        val parent = arguments.nested("parent", setOf("page_id", "workspace_id")) ?: emptyMap()
        val title = arguments.requiredString("title").trim()
        val markdown = arguments.string("markdown").orEmpty()
        val requestId = arguments.string("request_id")
        val typeNames = arguments.stringList("types", McpToolCatalog.MAX_TYPES_PER_CALL).orEmpty()
        val parentInput = parent["page_id"]
        val workspaceInput = parent["workspace_id"]
        if ((parentInput == null) == (workspaceInput == null)) {
            return McpResults.error("parent needs exactly one of page_id (create a subpage) or workspace_id (create a top-level page).")
        }
        if (title.isEmpty() || title.length > OperationLimits.MAX_TITLE_LENGTH || title.any { it.isISOControl() }) {
            return McpResults.error("title must be 1 to ${OperationLimits.MAX_TITLE_LENGTH} characters on one line.")
        }
        if (requestId != null && (requestId.isBlank() || requestId.length > McpToolCatalog.MAX_REQUEST_ID_LENGTH)) {
            return McpResults.error("request_id must be 1 to ${McpToolCatalog.MAX_REQUEST_ID_LENGTH} characters.")
        }
        val texts = when (val parsed = McpMarkdown.parse(markdown)) {
            is McpMarkdown.Parsed.Refused -> return McpResults.error(parsed.message)
            is McpMarkdown.Parsed.Blocks -> parsed.texts
        }
        val pageId = requestId?.let { handles.requestPageId(agent.agentId, it) } ?: PageId.generate()
        target.pageId = pageId.value
        // A retry of an earlier request: the page it created, wherever it is.
        if (requestId != null) existingCreation(agent, pageId, target)?.let { return it }

        if (parentInput != null) {
            val parentId = McpPlaces.pageIdIn(parentInput) ?: return McpResults.error("parent.page_id must be a page id (a UUID) or a link containing one.")
            val outcome = places.withPage(agent, parentId) { place, view, _ ->
                target.workspaceId = place.workspaceId
                if (!place.policy.capabilitiesOn(parentId).createSubpages) {
                    return@withPage McpResults.error("You can read that page but not create pages under it (your access there is view only). Pick a page you can edit; get_access lists them.")
                }
                // docs/comments.md §9: the new page inherits its parent's access, so a mention must reach people there.
                tools.commentTools.mentionRefusal(place, view, parentId, texts.joinToString("\n"))?.let { return@withPage McpResults.error(it) }
                // The new page inherits its parent's access: types need the property rights there (A16).
                if (typeNames.isNotEmpty()) tools.typeTools.pageTypesRefusal(place, parentId)?.let { return@withPage McpResults.error(it) }
                create(agent, place, view, pageId, parentId, title, texts, typeNames)
            }
            return when (outcome) {
                is InPlace.Done -> outcome.value
                InPlace.Missing -> McpResults.pageNotFound(parentInput)
                InPlace.Busy -> McpResults.busy
            }
        }
        val workspaceId = workspaceInput!!
        target.workspaceId = workspaceId
        val outcome = places.inWorkspace(agent, workspaceId) { place ->
            if (!place.policy.canCreateTopLevel) {
                return@inWorkspace McpResults.error("You may not create top-level pages in this workspace. Create the page under a page you can edit (parent.page_id); get_access lists them.")
            }
            place.service.readState { view, _ -> create(agent, place, view, pageId, null, title, texts, typeNames) }
        }
        return when (outcome) {
            is InPlace.Done -> outcome.value
            InPlace.Missing -> McpResults.error("Workspace ${workspaceId.take(64)} not found, or you have no access there. get_access lists your workspaces.")
            InPlace.Busy -> McpResults.busy
        }
    }

    /** The answer to a repeated `request_id`: the page it created (if the agent still sees it), else null to create. */
    private suspend fun existingCreation(agent: Principal.Agent, pageId: PageId, target: McpTarget): JsonObject? {
        for (workspaceId in places.workspaceIdsOf(agent)) {
            val outcome = places.inWorkspace(agent, workspaceId) { place ->
                if (!place.service.accessSnapshot.tree.exists(pageId)) return@inWorkspace null
                target.workspaceId = workspaceId
                place.service.readState { view, _ ->
                    val page = view.page(pageId)
                    if (!place.isReadable(view, page)) {
                        return@readState McpResults.error("This request_id already created a page, which you can't read any more (it was moved, trashed or unshared). Use a new request_id to create another.")
                    }
                    val blockIds = McpPlaces.liveBlocks(view, pageId).map { it.id.value }
                    val version = handles.version(workspaceId, pageId, place.service.pageSequence(pageId))
                    createdResult(place, pageId, page!!.title, version, blockIds, alreadyExisted = true)
                }
            }
            if (outcome is InPlace.Done && outcome.value != null) return outcome.value
        }
        return null
    }

    private suspend fun create(
        agent: Principal.Agent,
        place: McpPlace,
        view: SqlStateView,
        pageId: PageId,
        parentId: PageId?,
        title: String,
        texts: List<String>,
        typeNames: List<String>,
    ): JsonObject {
        val lastSibling = view.childPages(parentId).filter { !it.isTypeDescription }.maxOfOrNull { it.position }
        val changes = ArrayList<Change>()
        val pageCreate = Change.PageCreate(pageId, parentId, FractionalIndex.between(lastSibling, null), title)
        val typeNamesShown = ArrayList<String>()
        if (typeNames.isEmpty()) {
            changes += pageCreate
        } else {
            val (typeIds, registry) = tools.typeTools.resolveForPage(place, view, typeNames)
                ?: return McpResults.error(tools.typeTools.unresolved(place, view, typeNames))
            changes += planNewPageOfTypes(pageCreate, typeIds, registry)
            typeIds.mapNotNullTo(typeNamesShown) { registry.type(it)?.name }
        }
        val blockIds = texts.map { BlockId.generate() }
        val positions = if (texts.isEmpty()) emptyList() else FractionalIndex.nBetween(null, null, texts.size)
        texts.forEachIndexed { index, text -> changes += Change.BlockCreate(blockIds[index], pageId, positions[index], text) }
        return when (val pushed = tools.push(agent, place, changes)) {
            is McpTools.Pushed.Refused -> McpResults.error(pushed.message + if (pushed.partly) " Part of the page was created; read it before retrying." else "")
            McpTools.Pushed.Applied -> {
                val version = handles.version(place.workspaceId, pageId, place.service.pageSequence(pageId))
                createdResult(place, pageId, title, version, blockIds.map { it.value }, alreadyExisted = false, types = typeNamesShown)
            }
        }
    }

    private fun createdResult(
        place: McpPlace,
        pageId: PageId,
        title: String,
        version: String,
        blockIds: List<String>,
        alreadyExisted: Boolean,
        types: List<String> = emptyList(),
    ): JsonObject {
        val markdown = buildString {
            append(if (alreadyExisted) "This request_id already created the page \"$title\"; nothing new was created.\n" else "Created the page \"$title\" with ${blockIds.size} block${if (blockIds.size == 1) "" else "s"}.\n")
            append("- page_id: ${pageId.value}\n- workspace_id: ${place.workspaceId}\n- version: $version\n")
            if (types.isNotEmpty()) append("- types: ${types.joinToString { "\"$it\"" }}\n")
        }
        return McpResults.structured(markdown, buildJsonObject {
            put("page_id", pageId.value)
            put("workspace_id", place.workspaceId)
            put("title", title)
            put("version", version)
            put("block_ids", JsonArray(blockIds.map(::JsonPrimitive)))
            put("already_existed", alreadyExisted)
            if (types.isNotEmpty()) put("types", JsonArray(types.map(::JsonPrimitive)))
        })
    }

    // ---- append_to_page ----

    suspend fun appendToPage(agent: Principal.Agent, arguments: McpArguments, target: McpTarget): JsonObject {
        val input = arguments.requiredString("page_id")
        val markdown = arguments.requiredString("markdown")
        val afterBlock = arguments.string("after_block_id")
        val expected = arguments.string("expected_version")
        val pageId = McpPlaces.pageIdIn(input) ?: return McpResults.error("page_id must be a page id (a UUID) or a link containing one.")
        target.pageId = pageId.value
        val texts = when (val parsed = McpMarkdown.parse(markdown)) {
            is McpMarkdown.Parsed.Refused -> return McpResults.error(parsed.message)
            is McpMarkdown.Parsed.Blocks -> parsed.texts
        }
        if (texts.isEmpty()) return McpResults.error("markdown is empty: there is nothing to append.")
        val canvasArgument = arguments.obj("canvas")
        val outcome = places.withPage(agent, pageId) { place, view, page ->
            target.workspaceId = place.workspaceId
            if (!place.policy.canEdit(pageId)) return@withPage McpResults.error(McpTools.rejectionMessage(io.hiki.core.operations.RejectionReason.ReadOnly))
            tools.commentTools.mentionRefusal(place, view, pageId, texts.joinToString("\n"), tools.commentTools.mentionedOnPage(view, pageId))
                ?.let { return@withPage McpResults.error(it) }
            val current = handles.version(place.workspaceId, pageId, place.service.pageSequence(pageId))
            if (expected != null && expected != current) return@withPage conflict(current)
            val blocks = McpPlaces.liveBlocks(view, pageId)
            val anchorIndex = when (afterBlock) {
                null -> blocks.lastIndex
                else -> blocks.indexOfFirst { it.id.value == afterBlock.trim() }.takeIf { it >= 0 }
                    ?: return@withPage McpResults.error("after_block_id ${afterBlock.take(64)} is not a block of this page. Read the page with include_block_ids: true for its block ids.")
            }
            val before = blocks.getOrNull(anchorIndex)?.position
            val after = blocks.getOrNull(anchorIndex + 1)?.position
            val positions = FractionalIndex.nBetween(before, after, texts.size)
            val blockIds = texts.map { BlockId.generate() }
            val created = texts.mapIndexed { index, text -> Change.BlockCreate(blockIds[index], pageId, positions[index], text) }
            // docs/canvas.md §7.4: on a canvas the blocks become one new text card, at `canvas` or right of the content.
            val placements = if (page.isCanvas) {
                canvasCardPlacement(view.blocksOfPage(pageId), canvasArgument, blockIds) ?: return@withPage McpResults.error(
                    "canvas needs numbers x and y within ±1,000,000, and frame (optional) the id of a frame item of this page.",
                )
            } else {
                if (canvasArgument != null) return@withPage McpResults.error("canvas is only for canvas pages; this page is a document.")
                emptyList()
            }
            val changes = created + placements
            when (val pushed = tools.push(agent, place, changes)) {
                is McpTools.Pushed.Refused -> McpResults.error(pushed.message)
                McpTools.Pushed.Applied -> {
                    val version = handles.version(place.workspaceId, pageId, place.service.pageSequence(pageId))
                    McpResults.structured(
                        "Appended ${texts.size} block${if (texts.size == 1) "" else "s"} to the page.\n- page_id: ${pageId.value}\n- version: $version\n",
                        buildJsonObject {
                            put("page_id", pageId.value)
                            put("version", version)
                            put("block_ids", JsonArray(blockIds.map { JsonPrimitive(it.value) }))
                        },
                    )
                }
            }
        }
        return when (outcome) {
            is InPlace.Done -> outcome.value
            InPlace.Missing -> McpResults.pageNotFound(input)
            InPlace.Busy -> McpResults.busy
        }
    }

    /**
     * The placements of a new card made of [blockIds] (head first, the rest members): at [argument]'s x, y (and frame),
     * else right of the content where the "Unplaced" lane starts. Null when the argument is invalid.
     */
    internal fun canvasCardPlacement(blocks: List<Block>, argument: kotlinx.serialization.json.JsonObject?, blockIds: List<BlockId>): List<Change>? {
        val scene = io.hiki.core.canvas.CanvasScene(blocks)
        val at = if (argument != null) {
            fun number(name: String): Double? = (argument[name] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toDoubleOrNull()
            val x = number("x") ?: return null
            val y = number("y") ?: return null
            val frameText = (argument["frame"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val frame = frameText?.let { text ->
                scene.frames.firstOrNull { it.id.value == text.trim() }?.id ?: return null
            }
            if (kotlin.math.abs(x) > io.hiki.core.canvas.CanvasLimits.MAX_COORDINATE || kotlin.math.abs(y) > io.hiki.core.canvas.CanvasLimits.MAX_COORDINATE) return null
            io.hiki.core.canvas.CanvasAt(frame, x, y)
        } else {
            val rects = scene.layout()
            val bounds = scene.items.filter { !it.isUnplaced }.mapNotNull { rects[it.id] }.reduceOrNull(io.hiki.core.canvas.PlaneRect::union)
            io.hiki.core.canvas.CanvasAt(null, bounds?.let { it.right + io.hiki.core.canvas.CanvasDefaults.UNPLACED_MARGIN } ?: 0.0, bounds?.y ?: 0.0)
        }
        val head = io.hiki.core.canvas.CanvasPlacement.Item(
            io.hiki.core.canvas.ItemKind.Text, at, null, FractionalIndex.between(scene.topZ, null),
        )
        return listOf(io.hiki.core.canvas.CanvasPlanners.placementChange(blockIds.first(), head)) +
            blockIds.drop(1).map { io.hiki.core.canvas.CanvasPlanners.placementChange(it, io.hiki.core.canvas.CanvasPlacement.Member(blockIds.first())) }
    }

    // ---- update_page ----

    /** The blocks of a range after an edit, with the changes from before. */
    private class BlockPlan(val changes: List<Change>, val edited: List<Pair<Block, String>>, val added: List<Block>, val deleted: List<Block>)

    suspend fun updatePage(agent: Principal.Agent, arguments: McpArguments, target: McpTarget): JsonObject {
        val input = arguments.requiredString("page_id")
        val expected = arguments.requiredString("expected_version")
        val operation = arguments.requiredString("operation")
        val blockIdsInput = arguments.stringList("block_ids", McpToolCatalog.MAX_BLOCK_IDS)
        val markdown = arguments.string("markdown")
        val dryRun = arguments.boolean("dry_run") ?: false
        if (operation !in setOf("replace_all", "replace_blocks", "delete_blocks")) {
            throw McpProtocolException(McpErrorCodes.INVALID_PARAMS, "Invalid arguments for update_page: 'operation' must be replace_all, replace_blocks or delete_blocks.")
        }
        val pageId = McpPlaces.pageIdIn(input) ?: return McpResults.error("page_id must be a page id (a UUID) or a link containing one.")
        target.pageId = pageId.value
        when (operation) {
            "replace_all" -> if (markdown == null) return McpResults.error("replace_all needs markdown: the page's whole new body (an empty string empties the page).")
            "replace_blocks" -> if (markdown == null || blockIdsInput == null) return McpResults.error("replace_blocks needs block_ids (consecutive blocks from read_page with include_block_ids: true) and markdown to put in their place.")
            else -> {
                if (blockIdsInput == null) return McpResults.error("delete_blocks needs block_ids (from read_page with include_block_ids: true).")
                if (markdown != null) return McpResults.error("delete_blocks takes no markdown; use replace_blocks to put something in their place.")
            }
        }
        val texts = when (val parsed = McpMarkdown.parse(markdown.orEmpty())) {
            is McpMarkdown.Parsed.Refused -> return McpResults.error(parsed.message)
            is McpMarkdown.Parsed.Blocks -> parsed.texts
        }
        val outcome = places.withPage(agent, pageId) { place, view, _ ->
            target.workspaceId = place.workspaceId
            if (!place.policy.canEdit(pageId)) return@withPage McpResults.error(McpTools.rejectionMessage(io.hiki.core.operations.RejectionReason.ReadOnly))
            tools.commentTools.mentionRefusal(place, view, pageId, texts.joinToString("\n"), tools.commentTools.mentionedOnPage(view, pageId))
                ?.let { return@withPage McpResults.error(it) }
            val current = handles.version(place.workspaceId, pageId, place.service.pageSequence(pageId))
            if (expected.trim() != current) return@withPage conflict(current)
            val blocks = McpPlaces.liveBlocks(view, pageId)
            val plan = when (operation) {
                "replace_all" -> {
                    if (blocks.any(McpMarkdown::isDatabase)) {
                        return@withPage McpResults.error("This page has database blocks, which replace_all would remove. Use replace_blocks or delete_blocks on the other blocks instead.")
                    }
                    planReplace(blocks, 0, blocks.size, texts, pageId)
                }
                else -> {
                    val wanted = blockIdsInput!!.map { it.trim() }
                    val indexes = wanted.map { id -> blocks.indexOfFirst { it.id.value == id } }
                    val missing = wanted.filterIndexed { index, _ -> indexes[index] < 0 }
                    if (missing.isNotEmpty()) {
                        return@withPage McpResults.error("Not blocks of this page: ${missing.take(5).joinToString { it.take(64) }}. Read the page with include_block_ids: true for its current block ids.")
                    }
                    val sorted = indexes.distinct().sorted()
                    if (operation == "delete_blocks") {
                        val doomed = sorted.map { blocks[it] }
                        BlockPlan(doomed.map { Change.BlockDelete(it.id) }, emptyList(), emptyList(), doomed)
                    } else {
                        if (sorted.last() - sorted.first() + 1 != sorted.size) {
                            return@withPage McpResults.error("replace_blocks needs consecutive blocks (no gaps between them in the page). Pass a run of neighbouring block ids, or make several calls.")
                        }
                        if (sorted.any { McpMarkdown.isDatabase(blocks[it]) }) {
                            return@withPage McpResults.error("Database blocks can't be replaced through MCP. Leave them out of block_ids.")
                        }
                        planReplace(blocks, sorted.first(), sorted.last() + 1, texts, pageId)
                    }
                }
            }
            val summary = summary(plan)
            if (dryRun) {
                return@withPage McpResults.structured(
                    "Dry run, nothing was written. This would $summary\n${details(plan)}",
                    updateStructured(pageId, current, dryRun = true, plan),
                )
            }
            if (plan.changes.isEmpty()) {
                return@withPage McpResults.structured("Nothing to change: the page already reads like that.\n- version: $current\n", updateStructured(pageId, current, dryRun = false, plan))
            }
            // Decision 6 (docs/iterations.md): more than 10 blocks replaced or deleted saves an "Agent" iteration first.
            tools.iterationTools.saveBeforeBulkEdit(agent, place, pageId, plan.edited.size + plan.deleted.size)
                ?.let { return@withPage McpResults.error(it) }
            when (val pushed = tools.push(agent, place, plan.changes)) {
                is McpTools.Pushed.Refused -> McpResults.error(pushed.message + if (pushed.partly) " Part of the change was written; read the page before retrying." else "")
                McpTools.Pushed.Applied -> {
                    val version = handles.version(place.workspaceId, pageId, place.service.pageSequence(pageId))
                    McpResults.structured(
                        "Done: ${summary.replaceFirstChar { it.uppercase() }}\n- page_id: ${pageId.value}\n- version: $version\nRemoved and replaced text stays restorable from the page's history.\n",
                        updateStructured(pageId, version, dryRun = false, plan),
                    )
                }
            }
        }
        return when (outcome) {
            is InPlace.Done -> outcome.value
            InPlace.Missing -> McpResults.pageNotFound(input)
            InPlace.Busy -> McpResults.busy
        }
    }

    /**
     * Replaces `blocks[from until to]` with [texts]: blocks whose text stays are kept (a longest common subsequence),
     * blocks between them are edited in place pairwise, the rest deleted or created between their neighbours.
     */
    private fun planReplace(blocks: List<Block>, from: Int, to: Int, texts: List<String>, pageId: PageId): BlockPlan {
        val old = blocks.subList(from, to)
        val kept = commonSubsequence(old.map { it.text }, texts)
        val after = ArrayList<Block>()
        val edited = ArrayList<Pair<Block, String>>()
        val added = ArrayList<Block>()
        val deleted = ArrayList<Block>()
        var previousPosition = blocks.getOrNull(from - 1)?.position
        val endPosition = blocks.getOrNull(to)?.position
        var oldIndex = 0
        var newIndex = 0
        for ((keptOld, keptNew) in kept + listOf(old.size to texts.size)) {
            val oldGap = old.subList(oldIndex, keptOld)
            val newGap = texts.subList(newIndex, keptNew)
            val paired = minOf(oldGap.size, newGap.size)
            for (i in 0 until paired) {
                after += oldGap[i].copy(text = newGap[i])
                edited += oldGap[i] to newGap[i]
                previousPosition = oldGap[i].position
            }
            deleted += oldGap.drop(paired)
            val extra = newGap.drop(paired)
            if (extra.isNotEmpty()) {
                val nextPosition = old.getOrNull(keptOld)?.position ?: endPosition
                val positions = FractionalIndex.nBetween(previousPosition, nextPosition, extra.size)
                extra.forEachIndexed { index, text ->
                    val block = Block(BlockId.generate(), pageId, positions[index], text)
                    after += block
                    added += block
                }
                previousPosition = positions.last()
            }
            if (keptOld < old.size) {
                after += old[keptOld]
                previousPosition = old[keptOld].position
            }
            oldIndex = keptOld + 1
            newIndex = keptNew + 1
        }
        return BlockPlan(CompoundEdits.changesBetween(old, after), edited, added, deleted)
    }

    /** Index pairs of a longest common subsequence of [left] and [right] (none for very long inputs: memory stays bounded). */
    private fun commonSubsequence(left: List<String>, right: List<String>): List<Pair<Int, Int>> {
        if (left.isEmpty() || right.isEmpty() || left.size.toLong() * right.size > MAX_DIFF_CELLS) return emptyList()
        val columns = right.size + 1
        val lengths = IntArray((left.size + 1) * columns)
        for (i in left.indices.reversed()) {
            for (j in right.indices.reversed()) {
                lengths[i * columns + j] = if (left[i] == right[j]) lengths[(i + 1) * columns + j + 1] + 1 else maxOf(lengths[(i + 1) * columns + j], lengths[i * columns + j + 1])
            }
        }
        val pairs = ArrayList<Pair<Int, Int>>()
        var i = 0
        var j = 0
        while (i < left.size && j < right.size) {
            when {
                left[i] == right[j] -> pairs += i++ to j++
                lengths[(i + 1) * columns + j] >= lengths[i * columns + j + 1] -> i++
                else -> j++
            }
        }
        return pairs
    }

    private fun summary(plan: BlockPlan): String =
        "edit ${plan.edited.size}, add ${plan.added.size} and delete ${plan.deleted.size} block(s)."

    private fun details(plan: BlockPlan): String = buildString {
        var lines = 0
        fun line(text: String) {
            if (lines++ < MAX_DETAIL_LINES) append(text).append('\n')
        }
        for ((block, text) in plan.edited) line("~ edit ${block.id.value}: \"${McpMarkdown.preview(block.text)}\" → \"${McpMarkdown.preview(text)}\"")
        for (block in plan.added) line("+ add: \"${McpMarkdown.preview(block.text)}\"")
        for (block in plan.deleted) line("- delete ${block.id.value}: \"${McpMarkdown.preview(McpMarkdown.blockText(block))}\"")
        if (lines > MAX_DETAIL_LINES) append("… and ${lines - MAX_DETAIL_LINES} more.\n")
    }

    private fun updateStructured(pageId: PageId, version: String, dryRun: Boolean, plan: BlockPlan): JsonObject = buildJsonObject {
        put("page_id", pageId.value)
        put("version", version)
        put("dry_run", dryRun)
        put("edited", plan.edited.size)
        put("added", plan.added.size)
        put("deleted", plan.deleted.size)
        put("block_ids", JsonArray(if (dryRun) emptyList() else plan.added.map { JsonPrimitive(it.id.value) }))
    }

    // ---- set_properties ----

    suspend fun setProperties(agent: Principal.Agent, arguments: McpArguments, target: McpTarget): JsonObject {
        val input = arguments.requiredString("page_id")
        val properties = arguments.objectValue("properties")
            ?: throw McpProtocolException(McpErrorCodes.INVALID_PARAMS, "Invalid arguments for set_properties: 'properties' must be an object (required).")
        val expected = arguments.string("expected_version")
        if (properties.isEmpty()) return McpResults.error("properties is empty: name at least one property to set.")
        if (properties.size > McpToolCatalog.MAX_PROPERTIES) return McpResults.error("At most ${McpToolCatalog.MAX_PROPERTIES} properties per call.")
        for ((name, value) in properties) {
            if (value !is JsonPrimitive && value != JsonNull) {
                throw McpProtocolException(McpErrorCodes.INVALID_PARAMS, "Invalid arguments for set_properties: the value of '${name.take(40)}' must be a string, number, boolean or null.")
            }
        }
        val pageId = McpPlaces.pageIdIn(input) ?: return McpResults.error("page_id must be a page id (a UUID) or a link containing one.")
        target.pageId = pageId.value
        val outcome = places.withPage(agent, pageId) { place, view, _ ->
            target.workspaceId = place.workspaceId
            if (!place.policy.canEdit(pageId)) return@withPage McpResults.error(McpTools.rejectionMessage(io.hiki.core.operations.RejectionReason.ReadOnly))
            // Property access per share (accounts.md A16, 2026-11-21): capped at the owner's; the push would be refused too.
            if (!place.policy.canEditPropertyValues(pageId)) {
                return@withPage McpResults.error("Your access to this page doesn't include changing its properties (property values are read-only or hidden for you).")
            }
            val current = handles.version(place.workspaceId, pageId, place.service.pageSequence(pageId))
            if (expected != null && expected != current) return@withPage conflict(current)
            val visible = McpReadTools.visibleProperties(place, view, pageId)
            val rows = view.valuesOfPage(pageId)
            val warnings = ArrayList<String>()
            val changes = ArrayList<Change>()
            val written = ArrayList<PropertyEntry>()
            for ((name, value) in properties) {
                val entry = visible.entries.firstOrNull { it.name == name } ?: visible.entries.singleOrNull { it.name.equals(name, ignoreCase = true) }
                if (entry == null) {
                    val suggestion = closest(name, visible.entries.map { it.name })
                    warnings += "Property '${name.take(60)}' not found on this page" + (suggestion?.let { "; did you mean '$it'?" } ?: ".") + " set_properties doesn't create properties: add them to a type with add_to_type, or give the page a type with set_page_types."
                    continue
                }
                if (entry.computed) {
                    warnings += "'${entry.name}' is computed from a formula and can't be set."
                    continue
                }
                if (value == JsonNull) {
                    val row = entry.row
                    if (row != null && !row.deleted && !entry.virtualGroup) changes += Change.ValueDelete(pageId, entry.path)
                    written += entry
                    continue
                }
                when (val converted = convert(entry, value as JsonPrimitive)) {
                    is Converted.Value -> {
                        changes += planSetValue(pageId, entry.path, converted.value, rows)
                        written += entry
                    }
                    is Converted.Problem -> warnings += "'${entry.name}': ${converted.message}"
                }
            }
            if (changes.isEmpty()) {
                return@withPage if (written.isEmpty()) {
                    McpResults.error("Nothing was set.\n" + warnings.joinToString("\n") { "- $it" })
                } else {
                    propertiesResult(pageId, current, written.map { it.name to (if (it.row == null || it.row!!.deleted) null else McpReadTools.displayValue(it)) }, warnings)
                }
            }
            when (val pushed = tools.push(agent, place, changes)) {
                is McpTools.Pushed.Refused -> McpResults.error(pushed.message)
                McpTools.Pushed.Applied -> {
                    val version = handles.version(place.workspaceId, pageId, place.service.pageSequence(pageId))
                    // The values as they are now (read again after the write).
                    val after = place.service.readState { fresh, _ -> McpReadTools.visibleProperties(place, fresh, pageId) }
                    val values = written.map { entry ->
                        val now = after.entries.firstOrNull { it.path == entry.path }
                        entry.name to now?.takeIf { it.row != null && !it.row!!.deleted }?.let(McpReadTools::displayValue)
                    }
                    propertiesResult(pageId, version, values, warnings)
                }
            }
        }
        return when (outcome) {
            is InPlace.Done -> outcome.value
            InPlace.Missing -> McpResults.pageNotFound(input)
            InPlace.Busy -> McpResults.busy
        }
    }

    private fun propertiesResult(pageId: PageId, version: String, values: List<Pair<String, String?>>, warnings: List<String>): JsonObject {
        val markdown = buildString {
            append("Properties of page ${pageId.value} (version $version):\n")
            for ((name, value) in values) append("- $name: ${value ?: "(cleared)"}\n")
            if (warnings.isNotEmpty()) {
                append("Warnings:\n")
                for (warning in warnings) append("- $warning\n")
            }
        }
        return McpResults.structured(markdown, buildJsonObject {
            put("page_id", pageId.value)
            put("version", version)
            put("properties", JsonObject(values.associate { (name, value) -> name to (value?.let(::JsonPrimitive) ?: JsonNull) }))
            put("warnings", JsonArray(warnings.map(::JsonPrimitive)))
        })
    }

    private sealed interface Converted {
        data class Value(val value: PropertyValue) : Converted

        data class Problem(val message: String) : Converted
    }

    /** [input] as a value of [entry]'s type, or what is wrong with it. */
    private fun convert(entry: PropertyEntry, input: JsonPrimitive): Converted {
        val text = input.content
        val valueType = entry.valueType ?: kindType(entry.row?.value?.valueKind)
        val value: PropertyValue = when (valueType) {
            null, ValueType.Text -> PropertyValue.Text(text)
            ValueType.Number -> {
                val number = text.trim()
                if (!isNumberText(number)) return Converted.Problem("expects a number, such as 42 or 3.5.")
                PropertyValue.Number(number)
            }
            ValueType.Checkbox -> PropertyValue.Checkbox(
                (if (input.isString) text.trim().lowercase().toBooleanStrictOrNull() else input.booleanOrNull)
                    ?: return Converted.Problem("expects true or false."),
            )
            ValueType.Date -> {
                val date = text.trim()
                if (!isDateText(date)) return Converted.Problem("expects a date as YYYY-MM-DD.")
                PropertyValue.Date(date)
            }
            ValueType.DateTime -> PropertyValue.DateTime(canonicalDateTimeOrNull(text.trim()) ?: return Converted.Problem("expects a date and time such as 2026-12-01T09:30:00Z."))
            is ValueType.Select -> {
                val choice = valueType.choices.firstOrNull { it.label == text } ?: valueType.choices.singleOrNull { it.label.equals(text.trim(), ignoreCase = true) }
                    ?: return Converted.Problem("'${text.take(60)}' is not one of its options: ${valueType.choices.joinToString { it.label }}.")
                PropertyValue.Select(choice.id)
            }
            ValueType.Tag -> {
                tagProblem(text.trim())?.let { return Converted.Problem(it) }
                PropertyValue.Tag(text.trim())
            }
            is ValueType.ListOf, is ValueType.TypeRef, ValueType.Group, ValueType.Computed ->
                return Converted.Problem("is a ${describe(valueType)}, which can't be set through MCP yet.")
        }
        valueProblem(value)?.let { return Converted.Problem(it) }
        return Converted.Value(value)
    }

    private fun kindType(kind: ValueKind?): ValueType? = when (kind) {
        ValueKind.Number -> ValueType.Number
        ValueKind.Checkbox -> ValueType.Checkbox
        ValueKind.Date -> ValueType.Date
        ValueKind.DateTime -> ValueType.DateTime
        ValueKind.Tag -> ValueType.Tag
        ValueKind.Group -> ValueType.Group
        ValueKind.List -> ValueType.ListOf(ValueType.Text)
        else -> null
    }

    private fun describe(valueType: ValueType): String = when (valueType) {
        is ValueType.ListOf -> "list"
        is ValueType.TypeRef -> "embedded item"
        ValueType.Group -> "group"
        ValueType.Computed -> "computed property"
        else -> "property"
    }

    /** The name in [candidates] closest to [name] (case-insensitive edit distance at most 3), if any. */
    private fun closest(name: String, candidates: List<String>): String? {
        val lowered = name.lowercase()
        return candidates.map { it to editDistance(lowered, it.lowercase()) }.filter { it.second <= 3 }.minByOrNull { it.second }?.first
    }

    private fun editDistance(left: String, right: String): Int {
        if (left.length > 64 || right.length > 64) return Int.MAX_VALUE
        var previous = IntArray(right.length + 1) { it }
        for (i in 1..left.length) {
            val current = IntArray(right.length + 1)
            current[0] = i
            for (j in 1..right.length) {
                val substitution = previous[j - 1] + if (left[i - 1] == right[j - 1]) 0 else 1
                current[j] = minOf(previous[j] + 1, current[j - 1] + 1, substitution)
            }
            previous = current
        }
        return previous[right.length]
    }

    companion object {
        private const val MAX_DIFF_CELLS = 1_000_000L
        private const val MAX_DETAIL_LINES = 40
    }
}
