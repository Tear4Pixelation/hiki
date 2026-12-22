package io.hiki.app

import io.hiki.storage.accounts.ServerHealth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WebStartModeTest {
    @Test
    fun answeredModeWinsOverTheRememberedOne() {
        assertEquals(ServerHealth.MODE_HOSTED, webStartMode(HealthProbe.Answered(ServerHealth.MODE_HOSTED), ServerHealth.MODE_LOCAL))
    }

    @Test
    fun offlineStartUsesTheRememberedModeSoTheWorkspaceDatabaseOpens() {
        assertEquals(ServerHealth.MODE_HOSTED, webStartMode(HealthProbe.Unreachable, ServerHealth.MODE_HOSTED))
    }

    @Test
    fun offlineWithoutARememberedModeStartsLocalOnly() {
        assertNull(webStartMode(HealthProbe.Unreachable, rememberedMode = null))
    }

    @Test
    fun anOriginThatIsNotHikiStartsLocalOnlyWhateverWasRemembered() {
        assertNull(webStartMode(HealthProbe.NotHiki, ServerHealth.MODE_HOSTED))
    }
}
