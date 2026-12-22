package io.hiki.core.text

import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId

/**
 * Moving characters **with their ids** between two blocks' text CRDTs (docs/rtc-r5.md §5, R5.4): what `block.split` and
 * `block.merge` apply. Pure: every replica that moves the same items of the same states gets the same states.
 *
 * - **What moves:** every item (visible and deleted) of the source from a sequence position to its end: after the
 *   character `after` for a split, all of them for a merge. The moved items **stay in the source as tombstones**, so
 *   old apps' deltas and comments still find their ids there, and undo can put them back (revive in place).
 * - **Qualification (§5.3):** seed ids and `~diff` ids are unique per block only, so moved items of those replicas are
 *   renamed with their source block: `seed` → `seed:<tag>`, `<device>~diff` → `<device>~diff:<tag>` ([qualified]); the
 *   tag is the block id's 16 bytes in base64url (22 characters), so a qualified name stays within the 64 characters
 *   an older app accepts in a `block.delete`'s `seen`. Device ids and already qualified ids move unchanged.
 * - **Append:** when the target holds none of the moved ids, the items are appended after its last item. A moved item
 *   whose left origin stays behind (or is the block start) takes the target's last item as left origin; a right origin
 *   that stays behind is dropped (the block end). Origins inside the moved items keep pointing at them, so a late insert
 *   between two moved characters integrates in the target exactly where it would have in the source.
 * - **Revive in place:** when the target holds some of the moved ids (as tombstones: the block they came from), those
 *   items take back their positions there (a visible moved item makes its tombstone visible again; a qualified name
 *   whose base id is there is unqualified); moved items the target doesn't hold are placed right after the previous
 *   revived item (before the first one if they lead), with their sequence neighbours as origins. That makes merge the
 *   exact inverse of split and vice versa.
 *
 * States are rebuilt with runs merged as far as their origins allow (same characters, same origins, canonical runs).
 */
object TextMoves {
    private const val DIFF_SUFFIX = "~diff"
    private const val QUALIFIER = ':'

    /** True for a replica whose ids are unique per block only: the seed and `~diff` replicas (§5.3). */
    fun isBlockLocal(replica: DeviceId): Boolean = replica == BlockText.SEED_REPLICA || replica.value.endsWith(DIFF_SUFFIX)

    /** The short name of [blockId] used in qualified replicas: its UUID's 16 bytes as unpadded base64url. */
    fun blockTag(blockId: BlockId): String {
        val hex = blockId.value.lowercase().filter { it != '-' }
        if (hex.length != 32 || hex.any { it !in '0'..'9' && it !in 'a'..'f' }) return blockId.value
        val bytes = IntArray(16) { i -> hex.substring(2 * i, 2 * i + 2).toInt(16) }
        return buildString(22) {
            var i = 0
            while (i < 16) {
                val first = bytes[i]
                val second = if (i + 1 < 16) bytes[i + 1] else 0
                val third = if (i + 2 < 16) bytes[i + 2] else 0
                val group = (first shl 16) or (second shl 8) or third
                val characters = when (16 - i) {
                    1 -> 2
                    2 -> 3
                    else -> 4
                }
                for (k in 0 until characters) append(BASE64_URL[(group shr (18 - 6 * k)) and 0x3F])
                i += 3
            }
        }
    }

    /** [replica] (block-local, [isBlockLocal]) qualified with its source block [sourceBlock]. */
    fun qualified(replica: DeviceId, sourceBlock: BlockId): DeviceId = DeviceId(replica.value + QUALIFIER + blockTag(sourceBlock))

    /** The block-local replica [replica] was qualified from, if it was qualified with [block]; else null. */
    fun baseIn(replica: DeviceId, block: BlockId): DeviceId? {
        val suffix = QUALIFIER + blockTag(block)
        if (!replica.value.endsWith(suffix)) return null
        return DeviceId(replica.value.removeSuffix(suffix)).takeIf(::isBlockLocal)
    }

    /** The block a qualified [replica] names ([blockTag] read back), or null when it isn't qualified with a block id. */
    fun sourceBlockOf(replica: DeviceId): BlockId? {
        val at = replica.value.lastIndexOf(QUALIFIER)
        if (at < 0 || !isBlockLocal(DeviceId(replica.value.substring(0, at)))) return null
        val tag = replica.value.substring(at + 1)
        if (tag.length != 22 || tag.any { BASE64_URL.indexOf(it) < 0 }) return null
        val bits = tag.map { BASE64_URL.indexOf(it) }
        val bytes = IntArray(16)
        var buffer = 0
        var count = 0
        var index = 0
        for (value in bits) {
            buffer = (buffer shl 6) or value
            count += 6
            if (count >= 8 && index < 16) {
                count -= 8
                bytes[index++] = (buffer shr count) and 0xFF
            }
        }
        val hex = bytes.joinToString("") { it.toString(16).padStart(2, '0') }
        return BlockId("${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20)}")
    }

    /** [replica] without a qualification (`seed:<tag>` → `seed`, `<device>~diff:<tag>` → `<device>~diff`). */
    fun unqualifiedName(replica: DeviceId): DeviceId {
        val at = replica.value.indexOf(QUALIFIER)
        return if (at < 0) replica else DeviceId(replica.value.substring(0, at))
    }

    /** What a move did. */
    class Moved(
        /** The source, the moved items now tombstones. */
        val source: BlockText,
        /** The target, holding the moved items (revived or appended). */
        val target: BlockText,
        /** The moved source ids, as ranges, and the name each has in the target. */
        val ranges: List<MovedRange>,
        /** True when the target held some of the moved ids (revive in place); false: appended. */
        val revived: Boolean,
        /** False when every moved item was a tombstone already: the source's text and items are as before. */
        val sourceChanged: Boolean,
        /** False when the target gained nothing (no item added, none revived): its text and items are as before. */
        val targetChanged: Boolean,
        /**
         * Visible moved characters whose id the target already shows (never for ids that are unique per workspace:
         * device ids since the R2 hardening, qualified ids). The text would be lost, so apply refuses such a move.
         */
        val collisions: Int = 0,
    )

    /** Source ids `clock until clock + length` of [replica] now named [toReplica] (same clocks) in the target. */
    data class MovedRange(val replica: DeviceId, val clock: Long, val length: Int, val toReplica: DeviceId)

    /**
     * `block.split`: moves every item of [source] (block [sourceBlock]) after character [after] (null: all of them) into
     * [target] (block [targetBlock]: an empty state for a new block, or a deleted block's state to revive into). Null when
     * [after] isn't in [source].
     */
    fun split(source: BlockText, sourceBlock: BlockId, after: CharId?, target: BlockText, targetBlock: BlockId): Moved? {
        val from = if (after == null) 0 else (source.sequenceIndexOf(after) ?: return null) + 1
        return move(source, sourceBlock, from, target, targetBlock)
    }

    /** `block.merge`: moves every item of [source] (block [sourceBlock]) into [target] (block [targetBlock]). */
    fun merge(source: BlockText, sourceBlock: BlockId, target: BlockText, targetBlock: BlockId): Moved =
        move(source, sourceBlock, 0, target, targetBlock)

    /**
     * The name a source id has after a move into [targetAfter] (block [targetBlock]) from [sourceBlock]: qualified when
     * block-local, unqualified when its base id is in the target (revived), else unchanged.
     */
    fun targetIdOf(id: CharId, sourceBlock: BlockId, targetAfter: BlockText, targetBlock: BlockId): CharId {
        if (isBlockLocal(id.replica)) return CharId(qualified(id.replica, sourceBlock), id.clock)
        val base = baseIn(id.replica, targetBlock)
        if (base != null && targetAfter.contains(CharId(base, id.clock))) return CharId(base, id.clock)
        return id
    }

    private fun move(source: BlockText, sourceBlock: BlockId, from: Int, target: BlockText, targetBlock: BlockId): Moved {
        require(sourceBlock != targetBlock) { "a block can't move into itself" }
        val sourceItems = source.items()
        val targetItems = target.items()
        val targetIndex = HashMap<CharId, Int>(targetItems.size * 2)
        targetItems.forEachIndexed { index, item -> targetIndex[item.id] = index }
        val moved = sourceItems.subList(from.coerceIn(0, sourceItems.size), sourceItems.size)
        val movedIds = HashSet<CharId>(moved.size * 2)
        for (item in moved) movedIds += item.id
        fun mapped(id: CharId): CharId {
            if (isBlockLocal(id.replica)) return CharId(qualified(id.replica, sourceBlock), id.clock)
            val base = baseIn(id.replica, targetBlock)
            if (base != null && CharId(base, id.clock) in targetIndex) return CharId(base, id.clock)
            return id
        }
        val mappedIds = moved.map { mapped(it.id) }
        val existing = BooleanArray(moved.size) { mappedIds[it] in targetIndex }
        val revived = existing.any { it }
        val sourceChanged = moved.any { it.content != null }
        var targetChanged = false
        var collisions = 0
        val result: List<Item>
        if (!revived) {
            targetChanged = moved.isNotEmpty()
            val lastTarget = targetItems.lastOrNull()?.id
            val appended = moved.mapIndexed { i, item ->
                val left = item.left?.takeIf { it in movedIds }?.let(::mapped) ?: lastTarget
                val right = item.right?.takeIf { it in movedIds }?.let(::mapped)
                Item(mappedIds[i].replica, mappedIds[i].clock, left, right, item.content)
            }
            result = targetItems + appended
        } else {
            val leading = ArrayList<Item>()
            val following = HashMap<Int, ArrayList<Item>>()
            val placed = HashSet<Item>()
            var anchor = -1
            var firstExisting = -1
            for (i in moved.indices) {
                val id = mappedIds[i]
                if (existing[i]) {
                    val targetPosition = targetIndex.getValue(id)
                    val content = moved[i].content
                    if (content != null && targetItems[targetPosition].content == null) {
                        targetItems[targetPosition].content = content
                        targetChanged = true
                    } else if (content != null) {
                        collisions++
                    }
                    anchor = targetPosition
                    if (firstExisting < 0) firstExisting = targetPosition
                } else {
                    val item = Item(id.replica, id.clock, null, null, moved[i].content)
                    placed += item
                    targetChanged = true
                    if (anchor < 0) leading += item else following.getOrPut(anchor) { ArrayList() } += item
                }
            }
            val combined = ArrayList<Item>(targetItems.size + placed.size)
            for (position in targetItems.indices) {
                if (position == firstExisting) combined.addAll(leading)
                combined += targetItems[position]
                following[position]?.let { combined.addAll(it) }
            }
            for ((index, item) in combined.withIndex()) {
                if (item in placed) item.left = combined.getOrNull(index - 1)?.id
            }
            result = combined
        }
        for (item in moved) item.content = null
        val newSource = stateFrom(source.seedVersion, source.replicaIds, sourceItems)
        val newTarget = stateFrom(target.seedVersion, target.replicaIds, result)
        return Moved(newSource, newTarget, rangesOf(moved, mappedIds), revived, sourceChanged, targetChanged, collisions)
    }

    private fun rangesOf(moved: List<Item>, mappedIds: List<CharId>): List<MovedRange> {
        val ranges = ArrayList<MovedRange>()
        for ((i, item) in moved.withIndex()) {
            val toReplica = mappedIds[i].replica
            val last = ranges.lastOrNull()
            if (last != null && last.replica == item.replica && last.toReplica == toReplica && last.clock + last.length == item.clock) {
                ranges[ranges.size - 1] = last.copy(length = last.length + 1)
            } else {
                ranges += MovedRange(item.replica, item.clock, 1, toReplica)
            }
        }
        return ranges
    }

    /** One character of a state with its own origins (implicit ones of a run made explicit). */
    internal class Item(val replica: DeviceId, val clock: Long, var left: CharId?, var right: CharId?, var content: Char?) {
        val id: CharId get() = CharId(replica, clock)
    }

    internal fun BlockText.items(): ArrayList<Item> {
        val list = ArrayList<Item>()
        for (run in runs) {
            val name = replicas[run.replica]
            val right = if (run.rightReplica == BlockText.NONE) null else CharId(replicas[run.rightReplica], run.rightClock)
            val firstLeft = if (run.leftReplica == BlockText.NONE) null else CharId(replicas[run.leftReplica], run.leftClock)
            val content = run.content
            for (offset in 0 until run.length) {
                val left = if (offset == 0) firstLeft else CharId(name, run.clock + offset - 1)
                list += Item(name, run.clock + offset, left, right, content?.get(offset))
            }
        }
        return list
    }

    /** A state of [items] in this order, the replica table [table] first, runs merged as far as their origins allow. */
    internal fun stateFrom(seedVersion: Long, table: List<DeviceId>, items: List<Item>): BlockText {
        val names = ArrayList(table)
        val indexOf = HashMap<String, Int>()
        names.forEachIndexed { index, name -> if (name.value !in indexOf) indexOf[name.value] = index }
        fun index(replica: DeviceId): Int = indexOf.getOrPut(replica.value) { names += replica; names.size - 1 }
        for (item in items) index(item.replica)
        val runs = ArrayList<Run>()
        for (item in items) {
            val replica = index(item.replica)
            val left = item.left
            val right = item.right
            val leftReplica = left?.let { index(it.replica) } ?: BlockText.NONE
            val rightReplica = right?.let { index(it.replica) } ?: BlockText.NONE
            val last = runs.lastOrNull()
            val continues = last != null && last.replica == replica && last.clock + last.length == item.clock &&
                leftReplica == replica && left!!.clock == item.clock - 1 &&
                last.rightReplica == rightReplica && (rightReplica == BlockText.NONE || last.rightClock == right!!.clock) &&
                (last.content == null) == (item.content == null)
            if (continues) {
                last!!.length++
                item.content?.let { last.content!!.append(it) }
            } else {
                runs += Run(
                    replica = replica,
                    clock = item.clock,
                    length = 1,
                    leftReplica = leftReplica,
                    leftClock = left?.clock ?: 0,
                    rightReplica = rightReplica,
                    rightClock = right?.clock ?: 0,
                    content = item.content?.let { StringBuilder().append(it) },
                )
            }
        }
        val state = BlockText.empty(seedVersion, names)
        state.installRuns(runs)
        return state
    }

    private const val BASE64_URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
}
