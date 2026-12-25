package io.hiki.server.admin

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Every icon name the admin pages pass as a literal is in the generated [AdminIcons] set. A missing one throws while the
 * page renders: `/admin/people` answered 500 in production for an organization with a guest, because the guest row's
 * "Pages" menu item used `description`, which generate-admin-icons.py never generated (the same for `event_busy`).
 */
class AdminIconsCoverageTest {
    private val iconLiteral = Regex("""(?:\bicon|\biconLead|\biconHtml)\(\s*"([a-z0-9_]+)"|\b(?:iconName|icon|lead)\s*=\s*"([a-z0-9_]+)"""")

    /** `addCheck(NAME, "label", "icon"`: a scheduled job's icon, shown on Scheduled jobs. */
    private val checkIcon = Regex("""\badd(?:Personal)?Check\(\s*[^",]+,\s*"[^"]*",\s*"([a-z0-9_]+)"""")

    @Test
    fun everyLiteralAdminIconIsGenerated() {
        val sources = File("src/commonMain/kotlin/io/hiki/server/admin").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue(sources.isNotEmpty(), "no server sources found from ${File(".").absolutePath}")
        val used = sources.flatMap { file ->
            iconLiteral.findAll(file.readText()).map { match -> (match.groupValues[1].ifEmpty { match.groupValues[2] }) to file.name }
        }
        val jobs = File("src/commonMain/kotlin/io/hiki/server").walkTopDown().filter { it.isFile && it.extension == "kt" }.flatMap { file ->
            val text = file.readText()
            (checkIcon.findAll(text) + Regex("""\biconName\s*=\s*"([a-z0-9_]+)"""").findAll(text).filter { "SystemJob(" in text }).map { it.groupValues[1] to file.name }
        }.toList()
        assertTrue(jobs.any { it.first == "person_remove" }, "the scan found no check's icon; did addCheck change?")
        assertTrue(used.any { it.first == "person_off" }, "the icon scan found nothing it should; did the call shapes change?")
        val missing = (used + jobs).filter { (name, _) -> name !in AdminIcons.paths }.distinct()
        if (missing.isNotEmpty()) {
            fail("admin icons not generated (add them to server/scripts/generate-admin-icons.py and rerun it): " +
                missing.joinToString { (name, file) -> "$name in $file" })
        }
    }
}
