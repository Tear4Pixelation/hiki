package io.hiki.server.access

import io.hiki.core.databases.BoardOptions
import io.hiki.core.databases.ColumnConfig
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.GroupHeaderConfig
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewKind
import io.hiki.core.databases.fieldKey
import io.hiki.core.databases.parseFieldKey
import io.hiki.core.databases.planCreateSavedView
import io.hiki.core.model.BlockId
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.PropertyId
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.model.descriptionPageIdOf
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.sync.SyncApi
import io.hiki.server.TestDevice
import io.hiki.server.accounts.browser
import io.hiki.server.createBlock
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Template links (A26, ui-share.md §2) on [HostedCanaryFixture]: the gate opens them for signed-in holders without
 * keeping them, the holder imports the template into a workspace of theirs where they may create types, and nothing of
 * the source workspace beyond the template reaches them. The share dialog's "Add to workspace" is open to anyone who
 * sees the type (2026-11-24) and carries the description page and self-contained saved views when asked.
 */
class TemplateLinkTest {
    private fun String.json() = Json.parseToJsonElement(this).jsonObject

    @Test
    fun aSignedInHolderOpensATemplateLinkAndImportsItIntoTheirOwnWorkspaceOnly() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val base = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}"
        val type = fixture.canaryWorkspace.visibleType
        fixture.admin.get("$base/types/${type.value}/share")
        val dialog = fixture.admin.lastBody.json()
        val typeName = dialog["name"]!!.jsonPrimitive.content
        // The type uses the value type through a property: the dialog offers it (it was always empty before).
        val dependency = dialog["dependsOn"]!!.jsonArray.single().jsonObject["typeId"]!!.jsonPrimitive.content
        assertEquals(fixture.canaryWorkspace.valueType.value, dependency)

        // An Anyone template link without dependencies.
        val created = fixture.admin.json(HttpMethod.Post, "$base/links", """{"target":{"kind":"typeTemplate","id":"${type.value}"},"audience":"anyone","templateOptions":{"dependencies":[]}}""")
        assertEquals(HttpStatusCode.Created, created.status, fixture.admin.lastBody)
        val body = fixture.admin.lastBody.json()
        val token = body["url"]!!.jsonPrimitive.content.substringAfterLast("/s/")
        val linkId = body["link"]!!.jsonObject["linkId"]!!.jsonPrimitive.content

        // Signed out: even an Anyone template needs sign-in (no anonymous session, nothing to import into).
        val visitor = browser("198.51.100.81")
        val anonymous = visitor.get("/s/$token")
        assertEquals(HttpStatusCode.SeeOther, anonymous.status)
        assertTrue(anonymous.headers[HttpHeaders.Location].orEmpty().startsWith("/login"), anonymous.headers[HttpHeaders.Location])
        assertEquals(HttpStatusCode.Unauthorized, visitor.get("/api/v1/templates/$linkId/preview").status)

        // The root cause of the bug: this was the generic 404 page. Now the import screen, and the link isn't kept.
        val felix = fixture.felix
        val opened = felix.get("/s/$token")
        assertEquals(HttpStatusCode.SeeOther, opened.status, felix.lastBody)
        assertEquals("/s/l/$linkId", opened.headers[HttpHeaders.Location])
        assertEquals(HttpStatusCode.OK, felix.get("/s/l/$linkId").status)
        assertEquals(HttpStatusCode.OK, felix.get("/api/v1/link-session?linkId=$linkId").status, felix.lastBody)
        val session = felix.lastBody
        assertEquals("typeTemplate", session.json()["target"]!!.jsonObject["kind"]!!.jsonPrimitive.content)
        assertFalse(fixture.workspaceA in session, "the source workspace's id: $session")
        assertFalse(fixture.workspaceA in felix.workspaceIds(), "a template link never makes its holder a guest of the source")
        felix.get("/api/v1/shared-with-me")
        assertFalse(linkId in felix.lastBody, "a template link isn't kept")

        // The preview: names and counts; the property that uses the value type is left out.
        assertEquals(HttpStatusCode.OK, felix.get("/api/v1/templates/$linkId/preview").status, felix.lastBody)
        val preview = felix.lastBody.json()
        assertEquals(typeName, preview["types"]!!.jsonArray.single().jsonObject["name"]!!.jsonPrimitive.content)
        assertTrue(preview["omittedProperties"]!!.jsonPrimitive.content.toInt() >= 1)
        assertFalse(type.value in felix.lastBody, "no source ids in the preview")

        // Targets: Felix's own workspace, never one he isn't a member of.
        felix.get("/api/v1/templates/targets")
        val targets = felix.lastBody.json()["targets"]!!.jsonArray.map { it.jsonObject["workspaceId"]!!.jsonPrimitive.content }
        assertTrue(fixture.workspaceB in targets, felix.lastBody)
        assertFalse(fixture.workspaceA in targets)

        // Into a workspace that isn't his: 404, as if it didn't exist. Into his own: the copy.
        assertEquals(HttpStatusCode.NotFound, felix.json(HttpMethod.Post, "/api/v1/templates/$linkId/import", """{"workspaceId":"${fixture.workspaceA}"}""").status)
        assertEquals(HttpStatusCode.OK, felix.json(HttpMethod.Post, "/api/v1/templates/$linkId/import", """{"workspaceId":"${fixture.workspaceB}"}""").status, felix.lastBody)
        val imported = felix.lastBody.json()
        assertEquals(typeName, imported["types"]!!.jsonArray.single().jsonObject["name"]!!.jsonPrimitive.content)
        assertTrue(typeName in fixture.open(fixture.workspaceB).service.liveTypeNames())
        assertFalse(fixture.open(fixture.workspaceB).service.typeNames(listOf(fixture.canaryWorkspace.valueType)).isNotEmpty())
        // Again: "<name> 2".
        felix.json(HttpMethod.Post, "/api/v1/templates/$linkId/import", """{"workspaceId":"${fixture.workspaceB}"}""")
        assertEquals("$typeName 2", felix.lastBody.json()["types"]!!.jsonArray.single().jsonObject["name"]!!.jsonPrimitive.content)

        // Gina (a guest of A, with her own workspace) may not import into A either.
        fixture.gina.get("/s/$token")
        assertEquals(HttpStatusCode.NotFound, fixture.gina.json(HttpMethod.Post, "/api/v1/templates/$linkId/import", """{"workspaceId":"${fixture.workspaceA}"}""").status)

        // Revoked: the preview and the import are 404.
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, "$base/links/$linkId").status, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.NotFound, felix.get("/api/v1/templates/$linkId/preview").status)
        assertEquals(HttpStatusCode.NotFound, felix.json(HttpMethod.Post, "/api/v1/templates/$linkId/import", """{"workspaceId":"${fixture.workspaceB}"}""").status)
        assertEquals(HttpStatusCode.NotFound, felix.get("/s/$token").status)
    }

    @Test
    fun aPasswordedTemplateLinkNeedsThisSessionsUnlock() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val base = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}"
        val type = fixture.canaryWorkspace.visibleType
        fixture.admin.json(HttpMethod.Post, "$base/links", """{"target":{"kind":"typeTemplate","id":"${type.value}"},"audience":"signedIn","password":"correct horse battery"}""")
        val body = fixture.admin.lastBody.json()
        val linkId = body["link"]!!.jsonObject["linkId"]!!.jsonPrimitive.content
        val token = body["url"]!!.jsonPrimitive.content.substringAfterLast("/s/")
        val felix = fixture.felix
        assertEquals(HttpStatusCode.OK, felix.get("/s/$token").status, "the password gate")
        assertEquals(HttpStatusCode.NotFound, felix.get("/api/v1/templates/$linkId/preview").status, "not unlocked yet")
        assertEquals(HttpStatusCode.NotFound, felix.get("/s/l/$linkId").status)
    }

    @Test
    fun anyoneWhoSeesTheTypeAddsItWithItsDescriptionAndSelfContainedSavedViews() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val base = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}"
        val recipe = TypeId.generate()
        val ingredient = TypeId.generate()
        val course = PropertyId.generate()
        val starter = ChoiceId.generate()
        val byCourse = SavedViewId.generate()
        val mixed = SavedViewId.generate()
        val courseColumn = FieldRef.Property(recipe, listOf(course)).fieldKey
        val pushed = fixture.admin.push(
            fixture.workspaceA,
            TestDevice(),
            Change.TypeCreate(recipe, "Recipe"),
            Change.PropertyCreate(course, recipe, "course", ValueType.Select(listOf(SelectChoice(starter, "Starter"))), mayBeEmpty = true, position = FractionalIndex("a0")),
            Change.TypeCreate(ingredient, "Ingredient"),
            Change.TypeCreateDescription(recipe, descriptionPageIdOf(recipe)),
            createBlock(BlockId.generate(), descriptionPageIdOf(recipe), "Simmer slowly."),
            planCreateSavedView(byCourse, ViewConfig("By course", query = StoredCode("pages(Recipe).group(it.course)"), columns = mapOf(courseColumn to ColumnConfig(FractionalIndex("a0"), 120)))),
            planCreateSavedView(mixed, ViewConfig("With ingredients", query = StoredCode("pages(Recipe, Ingredient)"))),
        )
        assertEquals(HttpStatusCode.OK, pushed.status, fixture.admin.lastBody)
        assertFalse("rejected" in fixture.admin.lastBody.lowercase(), fixture.admin.lastBody)

        // Maria is an Editor of A, not an Admin: the dialog shows what travels; she can't make template links.
        val maria = fixture.maria
        assertEquals(HttpStatusCode.OK, maria.get("$base/types/${recipe.value}/share").status, maria.lastBody)
        val dialog = maria.lastBody.json()
        assertEquals(false, dialog["canShare"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(true, dialog["hasDescription"]!!.jsonPrimitive.content.toBoolean())
        val rows = dialog["templateSavedViews"]!!.jsonArray.associate { it.jsonObject["name"]!!.jsonPrimitive.content to it.jsonObject }
        assertEquals(setOf("By course", "With ingredients"), rows.keys, maria.lastBody)
        assertEquals(false, rows.getValue("By course")["usesOtherTypes"]?.jsonPrimitive?.content?.toBoolean() ?: false)
        assertEquals(true, rows.getValue("With ingredients")["usesOtherTypes"]!!.jsonPrimitive.content.toBoolean())
        val linkRefused = maria.json(HttpMethod.Post, "$base/links", """{"target":{"kind":"typeTemplate","id":"${recipe.value}"},"audience":"anyone"}""")
        assertTrue(linkRefused.status == HttpStatusCode.Forbidden || linkRefused.status == HttpStatusCode.NotFound, "${linkRefused.status}")

        // She adds it to a workspace of hers where she may create types: the type, its description, the one view.
        maria.workspaceIds()
        maria.get("/api/v1/templates/targets")
        val target = maria.lastBody.json()["targets"]!!.jsonArray.map { it.jsonObject["workspaceId"]!!.jsonPrimitive.content }.first()
        val path = "$base/types/${recipe.value}/template/import"
        val added = maria.json(HttpMethod.Post, path, """{"workspaceId":"$target","options":{"description":true,"savedViews":true,"dependencies":[]}}""")
        assertEquals(HttpStatusCode.OK, added.status, maria.lastBody)
        val answer = maria.lastBody.json()
        assertEquals(1, answer["savedViews"]!!.jsonPrimitive.content.toInt(), maria.lastBody)
        assertEquals(1, answer["savedViewsLeftOut"]!!.jsonPrimitive.content.toInt(), maria.lastBody)
        assertEquals(true, answer["description"]!!.jsonPrimitive.content.toBoolean())
        val created = answer["types"]!!.jsonArray.single().jsonObject
        val newType = TypeId(created["typeId"]!!.jsonPrimitive.content)
        val newName = created["name"]!!.jsonPrimitive.content
        val service = fixture.open(target).service
        val (views, description) = service.readState { view, _ ->
            view.allSavedViews().filter { !it.deleted }.mapNotNull { it.view } to view.blocksOfPage(descriptionPageIdOf(newType)).map { it.text }
        }
        assertEquals(listOf("Simmer slowly."), description)
        val copied = views.single { it.name == "By course" && newType.value in it.columns.keys.joinToString() }
        // Its column names the new type and property; a renamed type ("Recipe 2" in A) is renamed in the query too.
        assertFalse(recipe.value in copied.columns.keys.joinToString() || course.value in copied.columns.keys.joinToString())
        if (newName != "Recipe") assertTrue(newName in copied.query.text, copied.query.text) else assertEquals("pages(Recipe).group(it.course)", copied.query.text)
        assertFalse(views.any { it.name == "With ingredients" && target != fixture.workspaceA })

        // With the switches off: only the type.
        maria.json(HttpMethod.Post, path, """{"workspaceId":"$target","options":{"description":false,"savedViews":false,"dependencies":[]}}""")
        val plain = maria.lastBody.json()
        assertEquals(0, plain["savedViews"]?.jsonPrimitive?.content?.toInt() ?: 0, maria.lastBody)
        assertEquals(false, plain["description"]?.jsonPrimitive?.content?.toBoolean() ?: false)
    }

    @Test
    fun aCopiedBoardViewGroupsAndHeadsByTheCopiedType() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val base = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}"
        val recipe = TypeId.generate()
        val course = PropertyId.generate()
        val starter = ChoiceId.generate()
        val servings = PropertyId.generate()
        val courseField = FieldRef.Property(recipe, listOf(course))
        val courseColumn = courseField.fieldKey
        val board = ViewConfig(
            "By course",
            kind = ViewKind.Board,
            query = StoredCode("pages(Recipe)"),
            columns = mapOf(courseColumn to ColumnConfig(FractionalIndex("a0"), 120)),
            groupHeader = GroupHeaderConfig.Fields(listOf(courseField)),
            board = BoardOptions(columns = courseColumn),
        )
        val pushed = fixture.admin.push(
            fixture.workspaceA,
            TestDevice(),
            Change.TypeCreate(recipe, "Recipe"),
            Change.PropertyCreate(course, recipe, "course", ValueType.Select(listOf(SelectChoice(starter, "Starter"))), mayBeEmpty = true, position = FractionalIndex("a0")),
            Change.PropertySetPreview(course, true),
            Change.PropertySetPreviewName(course, "Course"),
            Change.PropertyCreate(servings, recipe, "servings", ValueType.Computed, position = FractionalIndex("a1")),
            Change.PropertySetFormula(servings, StoredCode("1 + 2")),
            Change.TypeCreateDescription(recipe, descriptionPageIdOf(recipe)),
            createBlock(BlockId.generate(), descriptionPageIdOf(recipe), "Simmer slowly."),
            planCreateSavedView(SavedViewId.generate(), board),
        )
        assertEquals(HttpStatusCode.OK, pushed.status, fixture.admin.lastBody)
        assertFalse("rejected" in fixture.admin.lastBody.lowercase(), fixture.admin.lastBody)

        // Into another workspace (Maria's own): a board's grouping and the group header named A's type and property,
        // which the target doesn't have; hronopik.de 2026-11-25 answered 409 "refused" (the first operation: notFound).
        val maria = fixture.maria
        maria.workspaceIds()
        maria.get("/api/v1/templates/targets")
        val target = maria.lastBody.json()["targets"]!!.jsonArray.map { it.jsonObject["workspaceId"]!!.jsonPrimitive.content }.first { it != fixture.workspaceA }
        val added = maria.json(HttpMethod.Post, "$base/types/${recipe.value}/template/import", """{"workspaceId":"$target","options":{"description":true,"savedViews":true,"dependencies":[]}}""")
        assertEquals(HttpStatusCode.OK, added.status, maria.lastBody)
        val newType = TypeId(maria.lastBody.json()["types"]!!.jsonArray.single().jsonObject["typeId"]!!.jsonPrimitive.content)
        val copied = fixture.open(target).service.readState { view, _ -> view.allSavedViews().filter { !it.deleted }.mapNotNull { it.view }.single() }
        val grouping = assertNotNull(copied.board?.columns?.let(::parseFieldKey) as? FieldRef.Property, copied.toString())
        assertEquals(newType, grouping.typeId)
        val header = assertNotNull(copied.groupHeader as? GroupHeaderConfig.Fields, copied.toString()).fields.single() as FieldRef.Property
        assertEquals(grouping, header)
    }

    @Test
    fun theShareDialogImportStaysWithinWhatTheCallerSees() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val type = fixture.canaryWorkspace.visibleType
        val path = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}/types/${type.value}/template/import"
        // Gina can't see the hidden type: 404.
        val hidden = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}/types/${fixture.canaryWorkspace.hiddenType.value}/template/import"
        assertEquals(HttpStatusCode.NotFound, fixture.gina.json(HttpMethod.Post, hidden, """{"workspaceId":"${fixture.workspaceA}"}""").status)
        // The admin, with the used dependency and a forged one the type doesn't use: two types, never the hidden one.
        val options = """{"dependencies":["${fixture.canaryWorkspace.valueType.value}","${fixture.canaryWorkspace.hiddenType.value}"]}"""
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, path, """{"workspaceId":"${fixture.workspaceA}","options":$options}""").status, fixture.admin.lastBody)
        val types = fixture.admin.lastBody.json()["types"]!!.jsonArray
        assertEquals(2, types.size, fixture.admin.lastBody)
        // Into a workspace the admin isn't in (Felix's): 404.
        assertEquals(HttpStatusCode.NotFound, fixture.admin.json(HttpMethod.Post, path, """{"workspaceId":"${fixture.workspaceB}"}""").status)
    }
}
