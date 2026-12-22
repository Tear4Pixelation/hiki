package io.hiki.server.admin

import io.hiki.server.admin.backups.BackupInfo
import io.hiki.server.admin.backups.Backups
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully

/**
 * The only ways the admin panel writes to a client (listed in `OutgoingPathsTest`): pages made by [AdminFrame] from the
 * panel's metadata (names, ids, counts, sizes, times; never page titles or text, A30), and a backup's `.tar` for a
 * re-authenticated server admin (A33's download: the whole server's files, by design). Redirects and the 404/403 pages
 * use the identity helpers.
 */
internal suspend fun ApplicationCall.respondAdminPage(frame: FrameInfo, document: AdminDocument, status: HttpStatusCode = HttpStatusCode.OK) {
    response.header("Content-Security-Policy", adminPagePolicy())
    response.header("X-Frame-Options", "DENY")
    response.header("X-Content-Type-Options", "nosniff")
    response.header("Referrer-Policy", "same-origin")
    response.header(HttpHeaders.CacheControl, "no-store")
    respondText(AdminFrame.render(frame, document), ContentType.Text.Html.withParameter("charset", "utf-8"), status)
}

/** Streams [backup] as `hiki-backup-<id>.tar` (attachment, `no-store`, its exact length). */
internal suspend fun ApplicationCall.respondBackupArchive(backups: Backups, backup: BackupInfo) {
    response.header(HttpHeaders.ContentDisposition, ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, "hiki-backup-${backup.id}.tar").toString())
    response.header(HttpHeaders.CacheControl, "no-store")
    response.header("X-Content-Type-Options", "nosniff")
    respond(BackupArchiveBody(backups, backup))
}

private class BackupArchiveBody(private val backups: Backups, private val backup: BackupInfo) : OutgoingContent.WriteChannelContent() {
    override val contentType: ContentType = ContentType("application", "x-tar")
    override val contentLength: Long = backups.archiveSize(backup)
    override val status: HttpStatusCode = HttpStatusCode.OK

    override suspend fun writeTo(channel: ByteWriteChannel) {
        backups.writeArchive(backup) { bytes, length -> channel.writeFully(bytes, 0, length) }
        channel.flush()
    }
}
