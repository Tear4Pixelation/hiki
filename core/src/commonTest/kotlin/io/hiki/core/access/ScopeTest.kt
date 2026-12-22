package io.hiki.core.access

import io.hiki.core.databases.SavedViewId
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.EntityKind
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.Row
import io.hiki.core.model.SavedView
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.TypeMembership
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.model.descriptionPageIdOf
import io.hiki.core.ordering.FractionalIndex
import kotlin.test.Test
import kotlin.test.assertEquals

/** docs/accounts.md A15: `scopeOf` for every row kind (one case per [EntityKind], so a new kind fails here too). */
class ScopeTest {
    private val position = FractionalIndex("a0")
    private val book = TypeId("00000000-0000-7000-9000-000000000001")
    private val pageId = PageId("00000000-0000-7000-8000-000000000001")
    private val descriptionPage = descriptionPageIdOf(book)
    private val propertyId = PropertyId("00000000-0000-7000-9100-000000000001")
    private val path = ValuePath.of(PathSegment.Property(propertyId))
    private val descriptions: (PageId) -> TypeId? = { if (it == descriptionPage) book else null }

    private fun iteration(onPage: PageId) = io.hiki.core.model.PageIterationRow(
        io.hiki.core.iterations.IterationId("00000000-0000-7000-c000-000000000001"), onPage, io.hiki.core.iterations.IterationKind.Manual,
        "First draft", io.hiki.core.comments.CommentAuthorRef.Person("ana"), 0,
    )

    private val rowsByKind: Map<EntityKind, List<Pair<Row, Scope>>> = listOf(
        Page(pageId, null, position, "P") to Scope.Page(pageId),
        Page(descriptionPage, null, position, "", descriptionOf = book) to Scope.Type(book),
        Block(BlockId("00000000-0000-7000-8000-000000000010"), pageId, position, "x") to Scope.Page(pageId),
        Block(BlockId("00000000-0000-7000-8000-000000000011"), descriptionPage, position, "x") to Scope.Type(book),
        TypeDefinition(book, "Book") to Scope.Type(book),
        PropertyDefinition(propertyId, book, "Title", ValueType.Text, position = position) to Scope.Type(book),
        TypeMembership(pageId, book) to Scope.Page(pageId),
        // A16 "Property access per share" (2026-11-21): values and preview overrides in the page's values scope,
        // the tags with the page, description pages' values with their type.
        PropertyValueRow(pageId, path, PropertyValue.Text("x")) to Scope.PageValues(pageId),
        PropertyValueRow(pageId, io.hiki.core.properties.ReservedProperties.TAGS_PATH, PropertyValue.ListValue) to Scope.Page(pageId),
        PropertyValueRow(descriptionPage, path, PropertyValue.Text("x")) to Scope.Type(book),
        PagePreviewOverride(pageId, path, true) to Scope.PageValues(pageId),
        SavedView(SavedViewId("00000000-0000-7000-a000-000000000001"), "{}") to
            Scope.SavedView(SavedViewId("00000000-0000-7000-a000-000000000001")),
        // docs/comments.md §8: comments are side data of their page.
        io.hiki.core.model.CommentThreadRow(
            io.hiki.core.comments.ThreadId("00000000-0000-7000-b000-000000000001"), pageId, io.hiki.core.notifications.CommentLevel.Page,
            io.hiki.core.comments.CommentId("00000000-0000-7000-b000-000000000002"), io.hiki.core.comments.CommentAuthorRef.Person("ana"), 0,
        ) to Scope.Page(pageId),
        io.hiki.core.model.CommentRow(
            io.hiki.core.comments.CommentId("00000000-0000-7000-b000-000000000002"), io.hiki.core.comments.ThreadId("00000000-0000-7000-b000-000000000001"),
            pageId, io.hiki.core.comments.CommentAuthorRef.Person("ana"), "Hi", 0,
        ) to Scope.Page(pageId),
        // docs/iterations.md §13: an iteration's row (metadata only) goes with its page; contents are redacted at read time.
        iteration(pageId) to Scope.Page(pageId),
        iteration(descriptionPage) to Scope.Type(book),
    ).groupBy { it.first.entityKind }

    @Test
    fun everyRowKindHasAScope() {
        assertEquals(EntityKind.entries.toSet(), rowsByKind.keys, "a row kind without a ScopeTest case")
        for ((_, cases) in rowsByKind) {
            for ((row, scope) in cases) assertEquals(scope, scopeOf(row, descriptions), "$row")
        }
    }
}
