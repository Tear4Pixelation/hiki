package io.hiki.app.data

import io.hiki.app.sidebar.PageId
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** The desktop settings file: survives a restart, tolerates a missing or unreadable file. */
class PropertiesFileStorageTest {
    @Test
    fun settingsSurviveARestart() {
        val directory = Files.createTempDirectory("hiki-settings-test").toFile()
        try {
            val file = File(directory, PropertiesFileStorage.FILE_NAME)
            val settings = PersistedSidebarLocalSettings(PropertiesFileStorage(file))
            settings.setRailWidthDp(300f)
            settings.setPageExpanded(PageId("0190a7c2-0000-7000-8000-000000000001"), true)
            LocalPinnedPages(PropertiesFileStorage(file)).setPinned(PageId("0190a7c2-0000-7000-8000-000000000002"), true)

            val restarted = PropertiesFileStorage(file)
            assertEquals(300f, PersistedSidebarLocalSettings(restarted).railWidthDp.value)
            assertEquals(
                setOf(PageId("0190a7c2-0000-7000-8000-000000000001")),
                PersistedSidebarLocalSettings(restarted).expandedPageIds.value,
            )
            assertEquals(listOf(PageId("0190a7c2-0000-7000-8000-000000000002")), LocalPinnedPages(restarted).pinnedPageIds.value)
            assertFalse(File(directory, "${PropertiesFileStorage.FILE_NAME}.tmp").exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun aMissingFileReadsAsEmpty() {
        val storage = PropertiesFileStorage(File("/nonexistent-hiki-directory/${PropertiesFileStorage.FILE_NAME}"))
        assertNull(storage.read(LocalSettingKeys.RAIL_WIDTH_DP))
        // Writing to an unwritable place is dropped, not thrown.
        storage.write(LocalSettingKeys.RAIL_WIDTH_DP, "300.0")
    }
}
