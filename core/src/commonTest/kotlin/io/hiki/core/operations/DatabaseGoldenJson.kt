package io.hiki.core.operations

import io.hiki.core.databases.BlockFormulaTarget
import io.hiki.core.databases.DatabaseField
import io.hiki.core.databases.ViewField
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.model.BlockId
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Golden JSON of the database kinds (docs/databases.md D1.3). These strings are the wire format: a failing test means
 * the format changed, which must never happen for a released kind.
 */
object DatabaseGoldenJson {
    private val blockId = BlockId(uuid(3))
    private val slotId = ViewSlotId(uuid(12))
    private val savedViewId = io.hiki.core.databases.SavedViewId(uuid(14))

    val golden: Map<String, Pair<Change, String>> = mapOf(
        "database.set" to (
            Change.DatabaseSet(
                blockId,
                DatabaseField.View(slotId, ViewField.Column("tags")),
                JsonObject(mapOf("position" to JsonPrimitive("a0"), "width" to JsonPrimitive(140))),
            ) to
                """{"kind":"database.set","blockId":"${uuid(3)}","field":{"type":"view","slotId":"${uuid(12)}",""" +
                """"field":{"type":"column","key":"tags"}},"value":{"position":"a0","width":140}}"""
            ),
        "formula.rewrite" to (
            Change.RewriteFormula(BlockFormulaTarget.ViewQuery(blockId, slotId), "pages(Book).where(it.due < today())", "pages(Novel).where(it.due < today())") to
                """{"kind":"formula.rewrite","target":{"type":"query","blockId":"${uuid(3)}","slotId":"${uuid(12)}"},""" +
                """"from":"pages(Book).where(it.due < today())","to":"pages(Novel).where(it.due < today())"}"""
            ),
        // G22: a shareable property's rename moving the shared keys of a block's views.
        "view.renameSharedField" to (
            Change.RenameSharedField(io.hiki.core.databases.SharedFieldTarget.Block(blockId), "date", "due", "deadline") to
                """{"kind":"view.renameSharedField","target":{"type":"block","blockId":"${uuid(3)}"},""" +
                """"shareKey":"date","from":"due","to":"deadline","keep":false}"""
            ),
        // Saved views (docs/databases.md D11.2).
        "savedView.create" to (
            Change.SavedViewCreate(savedViewId, JsonObject(mapOf("name" to JsonPrimitive("Class tests"), "query" to JsonObject(mapOf("text" to JsonPrimitive("pages(Book)")))))) to
                """{"kind":"savedView.create","savedViewId":"${uuid(14)}","view":{"name":"Class tests","query":{"text":"pages(Book)"}}}"""
            ),
        "savedView.set" to (
            Change.SavedViewSet(savedViewId, ViewField.Column("tags"), JsonObject(mapOf("position" to JsonPrimitive("a0"), "width" to JsonPrimitive(140)))) to
                """{"kind":"savedView.set","savedViewId":"${uuid(14)}","field":{"type":"column","key":"tags"},"value":{"position":"a0","width":140}}"""
            ),
        "savedView.delete" to (
            Change.SavedViewDelete(savedViewId) to """{"kind":"savedView.delete","savedViewId":"${uuid(14)}"}"""
            ),
        "savedView.restore" to (
            Change.SavedViewRestore(savedViewId) to """{"kind":"savedView.restore","savedViewId":"${uuid(14)}"}"""
            ),
    )

    /** More encodings of `savedView.set` (each must decode strictly to itself). */
    val savedViewVariants: List<Pair<Change, String>> = listOf(
        Change.SavedViewSet(savedViewId, ViewField.Name, JsonPrimitive("Class tests")) to
            """{"kind":"savedView.set","savedViewId":"${uuid(14)}","field":{"type":"name"},"value":"Class tests"}""",
        Change.SavedViewSet(savedViewId, ViewField.FooterCell("title"), null) to
            """{"kind":"savedView.set","savedViewId":"${uuid(14)}","field":{"type":"footerCell","key":"title"},"value":null}""",
    )

    /** More encodings of `formula.rewrite` targets (G23; each must decode strictly to itself). */
    val rewriteVariants: List<Pair<Change, String>> = listOf(
        Change.RewriteFormula(BlockFormulaTarget.FooterFormula(blockId, slotId, "s:number:grade"), "rows.avg(it.grade)", "rows.avg(it.mark)") to
            """{"kind":"formula.rewrite","target":{"type":"footer","blockId":"${uuid(3)}","slotId":"${uuid(12)}","key":"s:number:grade"},""" +
            """"from":"rows.avg(it.grade)","to":"rows.avg(it.mark)"}""",
        Change.RewriteFormula(BlockFormulaTarget.Inline(blockId), " this.grade ", " this.mark ") to
            """{"kind":"formula.rewrite","target":{"type":"inline","blockId":"${uuid(3)}"},"from":" this.grade ","to":" this.mark "}""",
        // D11: a saved view's query and footer.
        Change.RewriteFormula(io.hiki.core.databases.SavedViewFormulaTarget.Query(savedViewId), "pages(Book)", "pages(Novel)") to
            """{"kind":"formula.rewrite","target":{"type":"savedQuery","savedViewId":"${uuid(14)}"},"from":"pages(Book)","to":"pages(Novel)"}""",
        Change.RewriteFormula(io.hiki.core.databases.SavedViewFormulaTarget.FooterFormula(savedViewId, "s:number:grade"), "rows.avg(it.grade)", "rows.avg(it.mark)") to
            """{"kind":"formula.rewrite","target":{"type":"savedFooter","savedViewId":"${uuid(14)}","key":"s:number:grade"},""" +
            """"from":"rows.avg(it.grade)","to":"rows.avg(it.mark)"}""",
    )

    /** More encodings of `view.renameSharedField` (G22; each must decode strictly to itself). */
    val sharedFieldRenameVariants: List<Pair<Change, String>> = listOf(
        Change.RenameSharedField(io.hiki.core.databases.SharedFieldTarget.SavedView(savedViewId), "text", "owner", "lead", keep = true) to
            """{"kind":"view.renameSharedField","target":{"type":"savedView","savedViewId":"${uuid(14)}"},""" +
            """"shareKey":"text","from":"owner","to":"lead","keep":true}""",
    )

    /** More encodings of `database.set` fields and values (each must decode strictly to itself). */
    val variants: List<Pair<Change, String>> = listOf(
        Change.DatabaseSet(blockId, DatabaseField.Height, JsonObject(mapOf("type" to JsonPrimitive("fixed"), "px" to JsonPrimitive(300)))) to
            """{"kind":"database.set","blockId":"${uuid(3)}","field":{"type":"height"},"value":{"type":"fixed","px":300}}""",
        Change.DatabaseSet(blockId, DatabaseField.SlotDeleted(slotId), JsonPrimitive(true)) to
            """{"kind":"database.set","blockId":"${uuid(3)}","field":{"type":"slotDeleted","slotId":"${uuid(12)}"},"value":true}""",
        Change.DatabaseSet(blockId, DatabaseField.View(slotId, ViewField.FooterCell("title")), null) to
            """{"kind":"database.set","blockId":"${uuid(3)}","field":{"type":"view","slotId":"${uuid(12)}","field":{"type":"footerCell","key":"title"}},"value":null}""",
        Change.DatabaseSet(blockId, DatabaseField.View(slotId, ViewField.Name), JsonPrimitive("Class tests")) to
            """{"kind":"database.set","blockId":"${uuid(3)}","field":{"type":"view","slotId":"${uuid(12)}","field":{"type":"name"}},"value":"Class tests"}""",
    )
}
