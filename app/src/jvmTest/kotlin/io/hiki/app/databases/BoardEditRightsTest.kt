package io.hiki.app.databases

import io.hiki.core.databases.FieldKind
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewKind
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.ordering.FractionalIndex
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A board column drag needs the type's edit right when it moves the choice, the host page's when it changes only the view. */
class BoardEditRightsTest {
    private val typeId = TypeId.generate()
    private val hostPage = PageId.generate()
    private val choices = listOf(SelectChoice(ChoiceId.generate(), "Todo"), SelectChoice(ChoiceId.generate(), "Done"))
    private val field = CatalogueField(
        ref = FieldRef.Title,
        name = "status",
        kind = FieldKind.Select,
        typeId = typeId,
        definition = PropertyDefinition(PropertyId.generate(), typeId, "status", ValueType.Select(choices), position = FractionalIndex.nBetween(null, null, 1)[0]),
        choices = choices,
    )
    private val followingChoices = ViewConfig(name = "Board", kind = ViewKind.Board)
    private val ownOrder = followingChoices.copy(boardColumnOrder = choices.map { it.id }.reversed())

    private fun rights(page: Boolean, type: Boolean) = object : BoardEditRights {
        override fun canEditPage(pageId: PageId) = page
        override fun canEditType(typeId: TypeId) = type
    }

    @Test
    fun aBoardFollowingTheChoiceOrderNeedsTheTypeEditRight() {
        assertTrue(boardColumnDragAllowed(rights(page = false, type = true), followingChoices, field, hostPage))
        assertFalse(boardColumnDragAllowed(rights(page = true, type = false), followingChoices, field, hostPage))
    }

    @Test
    fun aBoardWithItsOwnOrderNeedsTheHostPageEditRight() {
        assertTrue(boardColumnDragAllowed(rights(page = true, type = false), ownOrder, field, hostPage))
        assertFalse(boardColumnDragAllowed(rights(page = false, type = true), ownOrder, field, hostPage))
    }

    @Test
    fun withoutRestrictionsEveryBoardMayBeDragged() {
        assertTrue(boardColumnDragAllowed(BoardEditRights.Unrestricted, followingChoices, field, hostPage))
        assertTrue(boardColumnDragAllowed(BoardEditRights.Unrestricted, ownOrder, field, hostPage))
    }
}
