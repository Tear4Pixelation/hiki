package io.hiki.server.access

import io.hiki.core.checks.CheckActionRequest
import io.hiki.core.checks.CheckActions
import io.hiki.core.checks.CheckNames
import io.hiki.core.checks.ChecksApi
import io.hiki.core.files.FileApi
import io.hiki.core.files.FileEntry
import io.hiki.core.files.FileErrors
import io.hiki.core.files.FileId
import io.hiki.core.files.FileIds
import io.hiki.core.files.FileInfo
import io.hiki.core.files.FileList
import io.hiki.core.files.FileNamesAnswer
import io.hiki.core.files.FileRules
import io.hiki.core.files.FileStates
import io.hiki.core.markdown.FileLinkSyntax
import io.hiki.core.markdown.ImageMarkdown
import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.OrgAccess
import io.hiki.core.access.OrgId
import io.hiki.core.access.Subject
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.newUuidV7
import io.hiki.core.notifications.InboxWireItem
import io.hiki.core.notifications.NotificationKind
import io.hiki.core.operations.Change
import io.hiki.core.operations.HikiJson
import io.hiki.core.sync.SyncApi
import io.hiki.server.TestDevice
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.browser
import io.hiki.server.accounts.signInThroughLogin
import io.hiki.server.createBlock
import io.hiki.server.createPage
import io.hiki.server.files.FileStore
import io.hiki.server.files.attachmentHeader
import io.hiki.server.workspaces.OrganizationWorkspaceCreation
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import io.hiki.core.files.PendingFile
import io.hiki.server.accounts.TEST_HOST
import io.hiki.server.accounts.TEST_ORIGIN
import io.hiki.storage.SyncCredentials
import io.hiki.storage.SyncTransportException
import io.hiki.storage.files.Download
import io.hiki.storage.files.FileRefusedException
import io.hiki.storage.files.HttpFileTransport
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.defaultRequest
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * Files of any type on a hosted server (docs/files.md §4–§6) through the real routes: who may see, rename, keep and
 * delete a file, that nobody learns of files, names or pages they can't see, tombstones, the `files-unused` check, and
 * moves between workspaces. The people are [HostedCanaryFixture]'s: `admin` (Full on the workspace), `maria` (Editor, sees
 * `open` but not `hidden`), `gina` (a guest with View on `shared`), `felix` (not in the workspace).
 */
class FilesTest {
    private class Upload(val id: FileId, val nonce: ByteArray, val bytes: ByteArray)

    private var counter = 0

    private fun file(content: String = "content ${counter++}"): Upload = upload(content.encodeToByteArray())

    private fun upload(bytes: ByteArray): Upload {
        val nonce = FileIds.newNonce()
        return Upload(FileIds.derive(nonce, bytes), nonce, bytes)
    }

    private fun png(width: Int, height: Int): ByteArray =
        ByteArrayOutputStream().also { ImageIO.write(BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", it) }.toByteArray()

    private fun path(workspaceId: String, id: FileId, page: PageId? = null, suffix: String = ""): String =
        FileApi.filePath(workspaceId, id) + suffix + page?.let { "?${FileApi.PAGE_PARAMETER}=${it.value}" }.orEmpty()

    private suspend fun Browser.put(workspaceId: String, file: Upload, page: PageId?, name: String? = "notes.txt"): HttpResponse =
        request(HttpMethod.Put, path(workspaceId, file.id, page)) {
            header(FileApi.NONCE_HEADER, FileIds.nonceHex(file.nonce))
            if (name != null) header(FileApi.NAME_HEADER, FileApi.encodeName(name))
            setBody(file.bytes)
        }

    private suspend fun Browser.putOk(workspaceId: String, file: Upload, page: PageId?, name: String? = "notes.txt") =
        assertEquals(HttpStatusCode.Created, put(workspaceId, file, page, name).status, lastBody)

    private suspend fun Browser.rename(workspaceId: String, id: FileId, name: String): HttpStatusCode =
        json(HttpMethod.Post, FileApi.renamePath(workspaceId, id), """{"name":${Json.encodeToString(name)}}""").status

    private suspend fun Browser.keep(workspaceId: String, id: FileId): HttpStatusCode = request(HttpMethod.Post, FileApi.keepPath(workspaceId, id)).status

    private suspend fun Browser.deleteFile(workspaceId: String, id: FileId): HttpStatusCode = request(HttpMethod.Delete, path(workspaceId, id)).status

    private suspend fun Browser.read(workspaceId: String, id: FileId, page: PageId? = null): HttpStatusCode = request(HttpMethod.Get, path(workspaceId, id, page)).status

    private suspend fun Browser.list(workspaceId: String): FileList {
        assertEquals(HttpStatusCode.OK, request(HttpMethod.Get, FileApi.listPath(workspaceId)).status, lastBody)
        return HikiJson.client.decodeFromString(FileList.serializer(), lastBody)
    }

    private suspend fun Browser.entry(workspaceId: String, id: FileId): FileEntry? = list(workspaceId).files.firstOrNull { it.id == id.value }

    private suspend fun Browser.names(workspaceId: String, page: PageId, vararg ids: String): HttpStatusCode =
        json(HttpMethod.Post, FileApi.namesPath(workspaceId), """{"pageId":"${page.value}","ids":[${ids.joinToString { "\"$it\"" }}]}""").status

    private fun Browser.namesAnswer(): Map<String, FileInfo> = HikiJson.client.decodeFromString(FileNamesAnswer.serializer(), lastBody).files.associateBy { it.id }

    private suspend fun Browser.show(workspaceId: String, page: PageId, vararg files: Upload): BlockId {
        val block = BlockId.generate()
        val text = files.joinToString(" and ") { FileLinkSyntax.write(it.id, "chip") }
        assertEquals(HttpStatusCode.OK, push(workspaceId, TestDevice(), createBlock(block, page, text, key = "a5${counter++}V")).status, lastBody)
        assertFalse("rejected" in lastBody, lastBody)
        return block
    }

    @Test
    fun whoSeesRenamesAndDeletesAFile() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val pages = fixture.canaryWorkspace

        // Uploading on Files: a role of Editor or higher; a guest and an outsider don't.
        val onFiles = file()
        fixture.maria.putOk(workspace, onFiles, page = null, name = "../Hike plan?.txt")
        assertEquals(HttpStatusCode.Forbidden, fixture.gina.put(workspace, file(), null).status)
        assertEquals(HttpStatusCode.NotFound, fixture.felix.put(workspace, file(), null).status)

        // On no page: every member sees it, its uploader and the Admins change it; a guest hears nothing.
        val mine = assertNotNull(fixture.maria.entry(workspace, onFiles.id))
        assertEquals("Hike plan_.txt", mine.name)
        assertTrue(mine.onFilesHome && mine.mayRename && mine.mayDelete && !mine.warn && mine.unusedSince != null, "$mine")
        assertEquals("application/octet-stream", mine.mimeType)
        assertTrue(fixture.admin.entry(workspace, onFiles.id)!!.mayDelete)
        assertTrue(fixture.maria.list(workspace).mayUpload)
        assertFalse(fixture.gina.list(workspace).mayUpload)
        assertNull(fixture.gina.entry(workspace, onFiles.id))
        val adminsOwn = file()
        fixture.admin.putOk(workspace, adminsOwn, null)
        val seenByMaria = assertNotNull(fixture.maria.entry(workspace, adminsOwn.id))
        assertFalse(seenByMaria.mayRename || seenByMaria.mayDelete, "a member sees another's file on Files, no more: $seenByMaria")
        assertEquals(HttpStatusCode.OK, fixture.maria.read(workspace, adminsOwn.id))
        assertEquals(HttpStatusCode.Forbidden, fixture.maria.rename(workspace, adminsOwn.id, "mine.txt"))
        assertTrue(FileErrors.FILE_FORBIDDEN in fixture.maria.lastBody)
        assertEquals(HttpStatusCode.Forbidden, fixture.maria.keep(workspace, adminsOwn.id))
        assertEquals(HttpStatusCode.Forbidden, fixture.maria.deleteFile(workspace, adminsOwn.id))

        // On a page: an Editor has Full there while "editors may share" is on, so she may do both.
        val everywhereFull = fixture.maria.show(workspace, pages.open, onFiles)
        assertTrue(fixture.maria.entry(workspace, onFiles.id)!!.let { it.mayRename && it.mayDelete })
        fixture.maria.push(workspace, TestDevice(), Change.BlockDelete(everywhereFull))
        fixture.workspaces.registry.withWorkspace(workspace) { workspaceOpen ->
            fixture.workspaces.applyAccessCommands(
                workspaceOpen, "u:${fixture.adminId.value}",
                listOf(AccessCommand.SetEntry(pages.open, Subject.WorkspaceMembers, AccessLevel.Edit)),
            )
        }

        // On a page maria edits: she renames it, but deleting needs Full there, also for its uploader.
        fixture.maria.show(workspace, pages.open, onFiles)
        val onPage = assertNotNull(fixture.maria.entry(workspace, onFiles.id))
        assertEquals(listOf(pages.open.value), onPage.pageIds)
        assertTrue(onPage.mayRename && !onPage.mayDelete && !onPage.onOtherPages && onPage.unusedSince == null, "$onPage")
        assertEquals(HttpStatusCode.OK, fixture.maria.rename(workspace, onFiles.id, "Hike.txt"), fixture.maria.lastBody)
        assertEquals("Hike.txt", HikiJson.client.decodeFromString(FileEntry.serializer(), fixture.maria.lastBody).name)
        assertEquals(HttpStatusCode.UnprocessableEntity, fixture.maria.rename(workspace, onFiles.id, " .. "))
        assertTrue(FileErrors.FILE_NAME_INVALID in fixture.maria.lastBody)
        assertEquals(HttpStatusCode.Forbidden, fixture.maria.deleteFile(workspace, onFiles.id))

        // Also on a page she can't open: neither, and she is told only that there is one.
        fixture.admin.show(workspace, pages.hidden, onFiles)
        val alsoHidden = assertNotNull(fixture.maria.entry(workspace, onFiles.id))
        assertEquals(listOf(pages.open.value), alsoHidden.pageIds)
        assertTrue(alsoHidden.onOtherPages && !alsoHidden.mayRename && !alsoHidden.mayDelete, "$alsoHidden")
        assertFalse(pages.hidden.value in fixture.maria.lastBody)
        assertEquals(HttpStatusCode.Forbidden, fixture.maria.rename(workspace, onFiles.id, "Again.txt"))
        assertFalse(pages.hidden.value in fixture.maria.lastBody)
        val adminsView = fixture.admin.entry(workspace, onFiles.id)!!
        assertEquals(setOf(pages.open.value, pages.hidden.value), adminsView.pageIds.toSet())
        assertTrue(adminsView.mayDelete && adminsView.mayRename)

        // A guest sees and downloads what the page they were given shows, and changes nothing.
        val forGina = file()
        fixture.admin.putOk(workspace, forGina, pages.shared, "for gina.pdf")
        fixture.admin.show(workspace, pages.shared, forGina)
        val ginasList = fixture.gina.list(workspace).files
        assertEquals(listOf(forGina.id.value), ginasList.map { it.id })
        assertEquals(pages.shared.value, ginasList.single().homePageId)
        assertFalse(ginasList.single().let { it.mayRename || it.mayDelete || it.onOtherPages })
        assertEquals(HttpStatusCode.OK, fixture.gina.read(workspace, forGina.id))
        assertEquals(HttpStatusCode.Forbidden, fixture.gina.deleteFile(workspace, forGina.id))
        assertEquals(HttpStatusCode.OK, fixture.admin.deleteFile(workspace, forGina.id).let { if (it == HttpStatusCode.NoContent) HttpStatusCode.OK else it })
    }

    @Test
    fun aFileOutOfSightReadsLikeOneThatDoesNotExist() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val pages = fixture.canaryWorkspace
        val secret = file()
        fixture.admin.putOk(workspace, secret, pages.hidden, "CANARY-salaries.xlsx")
        fixture.admin.show(workspace, pages.hidden, secret)
        val unknown = file()
        for (person in listOf(fixture.maria, fixture.gina, fixture.felix)) {
            val answers = listOf(secret.id, unknown.id).map { id ->
                buildList {
                    add(person.read(workspace, id) to person.lastBody)
                    add(person.request(HttpMethod.Get, path(workspace, id, suffix = "/info")).status to person.lastBody)
                    add(person.read(workspace, id, pages.hidden) to person.lastBody)
                    add(person.read(workspace, id, pages.open) to person.lastBody)
                    add(person.rename(workspace, id, "x.txt") to person.lastBody)
                    add(person.rename(workspace, id, "..") to person.lastBody)
                    add(person.keep(workspace, id) to person.lastBody)
                    add(person.deleteFile(workspace, id) to person.lastBody)
                    add(person.names(workspace, pages.hidden, id.value) to person.lastBody)
                }
            }
            assertEquals(answers[1], answers[0], "the same answers for a hidden and an unknown file")
            assertTrue(answers[0].all { (status, _) -> status == HttpStatusCode.NotFound }, "${answers[0]}")
            person.request(HttpMethod.Get, FileApi.listPath(workspace))
            for (trace in listOf("CANARY-salaries", secret.id.value, pages.hidden.value)) assertFalse(trace in person.lastBody, trace)
            assertEquals(HttpStatusCode.NotFound, person.request(HttpMethod.Get, path(fixture.workspaceB, secret.id)).status)
        }
        // A page maria sees that doesn't show the file: its name isn't among the page's.
        assertEquals(HttpStatusCode.OK, fixture.maria.names(workspace, pages.open, secret.id.value, unknown.id.value))
        assertEquals(emptyMap(), fixture.maria.namesAnswer())

        // The uploader who lost the workspace: nothing, although the file is hers and on no page.
        val marias = file()
        fixture.maria.putOk(workspace, marias, null)
        assertEquals(HttpStatusCode.OK, fixture.maria.read(workspace, marias.id))
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, "${SyncApi.workspaceMembersPath(workspace)}/${fixture.mariaId.value}").status.let { if (it.value in 200..299) HttpStatusCode.OK else it }, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.NotFound, fixture.maria.read(workspace, marias.id))
        assertEquals(HttpStatusCode.NotFound, fixture.maria.deleteFile(workspace, marias.id))
    }

    @Test
    fun anyTypeUpTo20MegabytesIsStoredAndServedInert() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val open = fixture.canaryWorkspace.open
        suspend fun check(file: Upload, name: String, mimeType: String) {
            fixture.maria.putOk(workspace, file, open, name)
            assertEquals(mimeType, HikiJson.client.decodeFromString(FileInfo.serializer(), fixture.maria.lastBody).mimeType, name)
            val served = fixture.maria.request(HttpMethod.Get, path(workspace, file.id, open))
            assertEquals(mimeType, served.headers[HttpHeaders.ContentType], name)
            assertEquals("nosniff", served.headers["X-Content-Type-Options"])
            assertTrue(served.headers["Content-Security-Policy"]!!.let { it.startsWith("default-src 'none'") && "sandbox" in it })
            assertEquals(attachmentHeader(name), served.headers[HttpHeaders.ContentDisposition])
            assertContentEquals(file.bytes, served.readRawBytes(), name)
        }
        check(upload("%PDF-1.7".encodeToByteArray()), "report.pdf", "application/octet-stream")
        check(upload("<html><script>alert(1)</script></html>".encodeToByteArray()), "page.html", "application/octet-stream")
        check(upload("""<svg xmlns="http://www.w3.org/2000/svg" onload="alert(1)"/>""".encodeToByteArray()), "unsafe.svg", "application/octet-stream")
        check(upload(png(10, 10) + ByteArray(11_000_000)), "big.png", "application/octet-stream")
        check(upload(png(10, 10)), "Übersicht \"1\".png".replace('"', '_'), "image/png")
        check(upload(ByteArray(FileRules.MAX_UPLOAD_BYTES.toInt()) { 7 }), "exactly.bin", "application/octet-stream")
        assertEquals(HttpStatusCode.PayloadTooLarge, fixture.maria.put(workspace, upload(ByteArray(FileRules.MAX_UPLOAD_BYTES.toInt() + 1)), open).status)
        assertTrue(FileErrors.FILE_TOO_LARGE in fixture.maria.lastBody, fixture.maria.lastBody)
        assertEquals(HttpStatusCode.BadRequest, fixture.maria.put(workspace, upload(ByteArray(0)), open).status)
        assertEquals("""attachment; filename="_a_.txt"; filename*=UTF-8''%C3%BCa%22.txt""", attachmentHeader("üa\".txt"))
    }

    @Test
    fun aDeletedFileStaysAsItsNameOnly() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val open = fixture.canaryWorkspace.open
        val file = file()
        fixture.maria.putOk(workspace, file, open, "plan.txt")
        // A page in the trash counts: maria can't rename a file that is also on a trashed page she can't edit.
        val trashed = PageId.generate()
        val device = TestDevice()
        fixture.admin.push(workspace, device, createPage(trashed, "Trashed", parentId = fixture.canaryWorkspace.hidden, key = "a7"))
        fixture.admin.show(workspace, trashed, file)
        fixture.maria.show(workspace, open, file)
        fixture.admin.push(workspace, device, Change.PageDelete(trashed))
        val beside = assertNotNull(fixture.maria.entry(workspace, file.id))
        assertTrue(beside.onOtherPages && !beside.mayRename, "$beside")
        assertEquals(listOf(open.value), fixture.admin.entry(workspace, file.id)!!.pageIds, "none in the trash")

        socketAs(fixture.maria) {
            send(Frame.Text("""{"subscribe":{"workspaces":["$workspace"]}}"""))
            textsWithin(kotlin.time.Duration.parse("1s"))
            assertEquals(HttpStatusCode.OK, fixture.admin.rename(workspace, file.id, "Plan 2.txt"))
            val nudges = textsWithin(kotlin.time.Duration.parse("2s"))
            assertTrue(nudges.any { """"files":{"workspaceId":"$workspace"}""" in it }, "$nudges")
            assertFalse(nudges.any { file.id.value in it }, "no ids")
        }
        assertEquals(HttpStatusCode.OK, fixture.maria.names(workspace, open, file.id.value))
        assertEquals("Plan 2.txt", fixture.maria.namesAnswer().getValue(file.id.value).name)

        assertEquals(HttpStatusCode.NoContent, fixture.admin.deleteFile(workspace, file.id), fixture.admin.lastBody)
        assertEquals(HttpStatusCode.Gone, fixture.maria.read(workspace, file.id, open))
        assertEquals(HttpStatusCode.OK, fixture.maria.request(HttpMethod.Get, path(workspace, file.id, open, "/info")).status)
        assertEquals(HttpStatusCode.OK, fixture.maria.names(workspace, open, file.id.value))
        val gone = fixture.maria.namesAnswer().getValue(file.id.value)
        assertEquals(FileStates.DELETED to "Plan 2.txt", gone.state to gone.name)
        assertEquals("", gone.nonce)
        assertNull(fixture.admin.entry(workspace, file.id))
        assertEquals(HttpStatusCode.Gone, fixture.maria.put(workspace, file, open).status)
        assertTrue(FileErrors.FILE_DELETED in fixture.maria.lastBody)
        assertEquals(HttpStatusCode.Gone, fixture.admin.rename(workspace, file.id, "back.txt"))
        val store = FileStore(fixture.open(workspace).service) { fixture.server.clock.now().toEpochMilliseconds() }
        assertNull(store.bytes(store.file(file.id)!!), "the bytes are gone")
        // Someone who never saw it learns nothing from the tombstone.
        assertEquals(HttpStatusCode.NotFound, fixture.gina.deleteFile(workspace, file.id))
    }

    private suspend fun Browser.fileItems(): List<InboxWireItem> {
        assertEquals(HttpStatusCode.OK, request(HttpMethod.Get, io.hiki.core.notifications.InboxApi.PATH).status, lastBody)
        return HikiJson.client.decodeFromString(io.hiki.core.notifications.InboxDelta.serializer(), lastBody).items.filter { it.kind == NotificationKind.FileCheck.name }
    }

    private suspend fun Browser.checkAction(workspaceId: String, id: FileId, action: String): HttpStatusCode = json(
        HttpMethod.Post, ChecksApi.ACTION_PATH,
        Json.encodeToString(CheckActionRequest.serializer(), CheckActionRequest(CheckNames.FILES_UNUSED, CheckNames.fileSubject(workspaceId, id.value), action)),
    ).status

    @Test
    fun theUploaderHearsOfAFileOnNoPageForAWeek() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val open = fixture.canaryWorkspace.open
        val checks = fixture.accounts.checks
        // Sessions end after a week without use.
        suspend fun signInAgain() {
            for ((browser, username) in listOf(fixture.maria to "maria", fixture.admin to "admin")) {
                assertEquals(HttpStatusCode.SeeOther, signInThroughLogin(browser, username).status, browser.lastBody)
            }
        }
        val (kept, deleted, usedAgain, onPage) = List(4) { file() }
        for ((name, file) in mapOf("kept.txt" to kept, "deleted.txt" to deleted, "again.txt" to usedAgain, "used.txt" to onPage)) fixture.maria.putOk(workspace, file, null, name)
        fixture.maria.show(workspace, open, onPage)
        assertEquals(0, checks.run(CheckNames.FILES_UNUSED))
        fixture.server.clock.advance(6.days)
        assertEquals(0, checks.run(CheckNames.FILES_UNUSED), "six days")
        fixture.server.clock.advance(2.days)
        assertEquals(3, checks.run(CheckNames.FILES_UNUSED))
        signInAgain()
        assertEquals(setOf("kept.txt", "deleted.txt", "again.txt"), fixture.maria.fileItems().map { it.check!!.subjectName }.toSet())
        assertEquals(emptyList(), fixture.admin.fileItems(), "only the uploader")
        assertTrue(checks.findingsFor(OrgId(fixture.orgId)).none { it.check == CheckNames.FILES_UNUSED }, "a name is content: not on Organization › Checks")
        assertTrue(fixture.maria.entry(workspace, kept.id)!!.warn && fixture.admin.entry(workspace, kept.id)!!.warn)

        // The current name shows; on a page again it is gone from the Inbox at once, and the item can't delete it.
        assertEquals(HttpStatusCode.OK, fixture.maria.rename(workspace, kept.id, "renamed.txt"))
        val block = fixture.maria.show(workspace, open, usedAgain)
        assertEquals(setOf("renamed.txt", "deleted.txt"), fixture.maria.fileItems().map { it.check!!.subjectName }.toSet())
        assertEquals(HttpStatusCode.NotFound, fixture.maria.checkAction(workspace, usedAgain.id, CheckActions.DELETE))
        assertEquals(HttpStatusCode.OK, fixture.maria.read(workspace, usedAgain.id))

        // Nobody else acts on it; Keep and Delete do what the routes do and take the item away.
        assertEquals(HttpStatusCode.NotFound, fixture.admin.checkAction(workspace, kept.id, CheckActions.DELETE))
        assertEquals(HttpStatusCode.NotFound, fixture.maria.checkAction(workspace, kept.id, CheckActions.NEVER_ASK))
        assertEquals(HttpStatusCode.NoContent, fixture.maria.checkAction(workspace, kept.id, CheckActions.KEEP))
        assertEquals(HttpStatusCode.NoContent, fixture.maria.checkAction(workspace, deleted.id, CheckActions.DELETE))
        assertEquals(emptyList(), fixture.maria.fileItems())
        assertFalse(fixture.admin.entry(workspace, kept.id)!!.warn, "kept for everyone")
        assertNull(fixture.admin.entry(workspace, deleted.id))
        assertEquals(0, checks.run(CheckNames.FILES_UNUSED))

        // Taken off the page: a new week counts from then. Kept: silent for 90 days.
        assertEquals(HttpStatusCode.OK, fixture.maria.push(workspace, TestDevice(), Change.BlockDelete(block)).status)
        assertEquals(0, checks.run(CheckNames.FILES_UNUSED))
        fixture.server.clock.advance(8.days)
        assertEquals(1, checks.run(CheckNames.FILES_UNUSED))
        fixture.server.clock.advance(85.days)
        assertEquals(2, checks.run(CheckNames.FILES_UNUSED))
        // An uploader who lost the workspace gets nothing, and the finding goes.
        fixture.workspaces.registry.withWorkspace(workspace) { workspaceOpen ->
            fixture.workspaces.applyAccessCommands(workspaceOpen, "u:${fixture.adminId.value}", listOf(AccessCommand.RemoveMember(fixture.mariaId)))
        }
        assertEquals(0, checks.run(CheckNames.FILES_UNUSED))
    }

    @Test
    fun filesMoveWithTheirPagesNamesAndTombstones() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val source = fixture.workspaceA
        val root = PageId.generate()
        val child = PageId.generate()
        fixture.admin.push(source, TestDevice(), createPage(root, "Plans", key = "a8"), createPage(child, "Child", parentId = root))
        val uploadedHere = file()
        val alsoElsewhere = file()
        val fromFiles = file()
        val gone = file()
        fixture.admin.putOk(source, uploadedHere, child, "here.csv")
        fixture.admin.putOk(source, alsoElsewhere, child, "both.csv")
        fixture.maria.putOk(source, fromFiles, null, "files.csv")
        fixture.admin.putOk(source, gone, child, "gone.csv")
        fixture.admin.show(source, child, uploadedHere, alsoElsewhere, fromFiles, gone)
        fixture.admin.show(source, fixture.canaryWorkspace.open, alsoElsewhere)
        assertEquals(HttpStatusCode.NoContent, fixture.admin.deleteFile(source, gone.id))
        val created = fixture.workspaces.createForOrganization("u:${fixture.adminId.value}", OrgId(fixture.orgId), "Move target", OrgAccess.Closed)
        val target = (created as OrganizationWorkspaceCreation.Created).workspace.id

        suspend fun moveOrCopy(mode: String): Pair<String, PageId> {
            val body = """{"mode":"$mode","roots":["${root.value}"],"destination":{"workspaceId":"$target"}}"""
            val movesPath = "${SyncApi.WORKSPACE_PREFIX}/$source/moves"
            assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, "$movesPath/preview", body).status, fixture.admin.lastBody)
            val token = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["planToken"]!!.jsonPrimitive.content
            assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, movesPath, body.replaceFirst("{", "{\"planToken\":\"$token\",")).status, fixture.admin.lastBody)
            val result = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject
            return result["moveId"]!!.jsonPrimitive.content to PageId(result["rootIds"]!!.jsonArray.single().jsonPrimitive.content)
        }

        val (moveId, _) = moveOrCopy("move")
        val there = fixture.admin.list(target).files.associateBy { it.name }
        assertEquals(setOf("here.csv", "both.csv", "files.csv"), there.keys)
        assertTrue(there.values.all { it.homePageId == child.value && it.pageIds == listOf(child.value) && !it.onFilesHome }, "$there")
        assertEquals(fixture.mariaId.value, there.getValue("files.csv").uploaderUserId, "the uploader stays")
        assertEquals(HttpStatusCode.OK, fixture.admin.names(target, child, gone.id.value))
        assertEquals("gone.csv" to FileStates.DELETED, fixture.admin.namesAnswer().getValue(gone.id.value).let { it.name to it.state })
        assertContentEquals(uploadedHere.bytes, fixture.admin.request(HttpMethod.Get, path(target, uploadedHere.id)).readRawBytes())
        // The source keeps only what still stands there: a file on another page, and one uploaded on Files.
        assertEquals(setOf("both.csv", "files.csv"), fixture.admin.list(source).files.map { it.name }.toSet())

        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Post, "/api/v1/moves/$moveId/undo").status, fixture.admin.lastBody)
        assertEquals(setOf("here.csv", "both.csv", "files.csv"), fixture.admin.list(source).files.map { it.name }.toSet(), "Undo brings them back")
        assertEquals(emptyList(), fixture.admin.list(target).files)

        val (_, copyRoot) = moveOrCopy("copy")
        val copies = fixture.admin.list(target).files
        assertEquals(setOf("here.csv", "both.csv", "files.csv"), copies.map { it.name }.toSet())
        assertTrue(copies.all { it.uploaderUserId == fixture.adminId.value && it.homePageId != child.value }, "$copies")
        assertTrue(copyRoot != root)
        assertEquals(3, fixture.admin.list(source).files.size, "a copy leaves the source alone")
    }

    @Test
    fun aLinkHolderKeepsOnlyThePageRoutes() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        val file = file()
        fixture.admin.putOk(workspace, file, shared, "linked.txt")
        fixture.admin.show(workspace, shared, file)
        fixture.admin.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspace/links", """{"target":{"kind":"page","id":"${shared.value}"},"audience":"anyone","level":"edit"}""")
        val token = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["url"]!!.jsonPrimitive.content.substringAfterLast("/s/")
        val visitor = browser("198.51.100.7")
        assertEquals(HttpStatusCode.SeeOther, visitor.get("/s/$token").status)
        assertEquals(HttpStatusCode.OK, visitor.read(workspace, file.id, shared), visitor.lastBody)
        assertEquals(HttpStatusCode.NotFound, visitor.read(workspace, file.id), "never without a page")
        assertEquals(HttpStatusCode.NotFound, visitor.request(HttpMethod.Get, path(workspace, file.id, suffix = "/info")).status)
        val own = file()
        assertEquals(HttpStatusCode.NotFound, visitor.put(workspace, own, null).status)
        assertEquals(HttpStatusCode.Created, visitor.put(workspace, own, shared).status, visitor.lastBody)
        assertNull(HikiJson.client.decodeFromString(FileInfo.serializer(), visitor.lastBody).uploaderUserId)
        for (status in listOf(
            visitor.request(HttpMethod.Get, FileApi.listPath(workspace)).status, visitor.names(workspace, shared, file.id.value),
            visitor.rename(workspace, own.id, "x.txt"), visitor.keep(workspace, own.id), visitor.deleteFile(workspace, own.id),
        )) assertFalse(status.value in 200..299, "$status")
        assertEquals("linked.txt", fixture.admin.entry(workspace, file.id)!!.name)
    }

    /** The apps' [HttpFileTransport] against this server, and what it makes of a link session. */
    @Test
    fun theHttpFileTransportSpeaksEveryFileRoute() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        fun transportOf(browser: Browser) = HttpFileTransport(
            "http://localhost", SyncCredentials.BrowserSession(), workspace,
            createClient {
                install(HttpTimeout)
                defaultRequest {
                    header(HttpHeaders.Host, TEST_HOST)
                    header(HttpHeaders.Origin, TEST_ORIGIN)
                    header("X-Forwarded-For", browser.address)
                    header(HttpHeaders.Cookie, browser.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
                }
            },
        )
        suspend fun refusal(request: suspend () -> Unit): String = assertFailsWith<FileRefusedException> { request() }.code
        val admin = transportOf(fixture.admin)
        val gina = transportOf(fixture.gina)

        val report = file()
        assertEquals("Übersicht ✓.pdf", admin.upload(report.id, report.nonce, null, report.bytes, "Übersicht ✓.pdf").name)
        assertEquals(listOf(report.id.value), admin.list().files.map { it.id })
        assertTrue(admin.list().mayUpload)
        assertContentEquals(report.bytes, assertIs<Download.Bytes>(admin.download(report.id, null, null)).bytes)
        assertEquals(Download.NotFound, gina.download(report.id, null, null))
        assertEquals("notFound", refusal { gina.rename(report.id, "x") })
        assertEquals("Plan.pdf", admin.rename(report.id, "Plan.pdf").name)
        assertFalse(admin.keep(report.id).warn)

        // Named by a page: a declaration without a size, then the names of its chips.
        val onPage = file()
        fixture.admin.show(workspace, shared, onPage, report)
        admin.declarePending(onPage.id, shared, PendingFile("application/octet-stream", 0, 0, onPage.bytes.size.toLong()))
        assertEquals(mapOf(onPage.id.value to FileStates.PENDING, report.id.value to FileStates.READY), gina.names(shared, listOf(onPage.id, report.id)).associate { it.id to it.state })
        admin.upload(onPage.id, onPage.nonce, shared, onPage.bytes, "Notes.txt")
        assertEquals("Notes.txt", gina.names(shared, listOf(onPage.id)).single().name)
        assertEquals(FileErrors.FILE_FORBIDDEN, refusal { gina.delete(onPage.id) })

        // A link session has the page's files one by one only.
        fixture.admin.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspace/links", """{"target":{"kind":"page","id":"${shared.value}"},"audience":"anyone","level":"view"}""")
        val token = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["url"]!!.jsonPrimitive.content.substringAfterLast("/s/")
        val visitor = browser("198.51.100.7").also { it.get("/s/$token") }
        assertFailsWith<SyncTransportException.Unauthorized> { transportOf(visitor).names(shared, listOf(onPage.id)) }
        assertEquals("Notes.txt", transportOf(visitor).info(onPage.id, shared)!!.name)

        admin.delete(onPage.id)
        assertEquals(Download.Deleted, gina.download(onPage.id, shared, null))
        assertEquals(FileStates.DELETED, gina.names(shared, listOf(onPage.id)).single().state)
        assertEquals(FileErrors.FILE_DELETED, refusal { admin.upload(onPage.id, onPage.nonce, shared, onPage.bytes, "Notes.txt") })
    }

    /** Nothing stored goes by itself, whatever is full or purged; only uploads that never came are dropped. */
    @Test
    fun theSweepNeverDeletesAStoredFile() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val open = fixture.canaryWorkspace.open
        val page = PageId.generate()
        val file = file()
        val never = file()
        val device = TestDevice()
        fixture.maria.push(workspace, device, createPage(page, "Pictures", parentId = open, key = "a5"))
        fixture.maria.putOk(workspace, file, page, "photo.txt")
        fixture.maria.show(workspace, page, file)
        assertEquals(HttpStatusCode.NoContent, fixture.maria.json(HttpMethod.Put, path(workspace, never.id, page, "/pending"), """{"mimeType":"","width":0,"height":0,"byteSize":9}""").status)
        val store = FileStore(fixture.open(workspace).service) { fixture.server.clock.now().toEpochMilliseconds() }
        assertEquals(0, store.track())
        assertNull(store.file(file.id)!!.unreferencedSince)
        // Its page is purged: the file stays, without a home, for its uploader and the Admins.
        fixture.admin.push(workspace, TestDevice(), Change.PageDelete(page))
        assertEquals(HttpStatusCode.OK, fixture.admin.push(workspace, TestDevice(), Change.PagePurge(page)).status)
        assertEquals(1, store.track(0, 0), "the declaration without bytes")
        assertNull(store.file(never.id))
        assertTrue(store.file(file.id)!!.isReady)
        fixture.server.clock.advance(400.days)
        assertEquals(0, store.track())
        val facts = store.facts(store.file(file.id)!!)
        assertNull(facts.home)
        val gate = fixture.open(workspace).service.gateFor("u:${fixture.mariaId.value}")
        assertTrue(gate.fileUse(facts).let { it.isUploader && !it.onPages && !it.viewOnHome })
    }
}
