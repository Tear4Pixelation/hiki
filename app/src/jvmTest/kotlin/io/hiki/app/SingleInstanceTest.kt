package io.hiki.app

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** One app instance per data directory: the second is turned away (it then exits), the first keeps running. */
class SingleInstanceTest {
    @Test
    fun theSecondClaimOnADataDirectoryIsRefused() {
        val dataDirectory = Files.createTempDirectory("hiki-single-instance-test").toFile()
        try {
            assertTrue(SingleInstance.claim(dataDirectory), "the first instance runs")
            assertTrue(SingleInstance.socketFileFor(dataDirectory).exists(), "the first instance listens for focus requests")
            // In one JVM the second tryLock fails as OverlappingFileLockException; across processes tryLock gives null.
            assertFalse(SingleInstance.claim(dataDirectory), "a second instance on the same data directory exits")
        } finally {
            dataDirectory.deleteRecursively()
        }
    }
}
