package io.hiki.server

import io.ktor.server.application.Application
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** How long the server must be without HTTP calls before memory from the last burst is released. */
val MEMORY_RELEASE_IDLE_TIME: Duration = 2.seconds

/**
 * Calls [releaseUnusedMemory] once after each burst of HTTP calls, as soon as [idleTime] passed without a call.
 * Kotlin/Native's GC otherwise runs only every 10 s when idle and keeps half-used allocator pages until then.
 * Costs nothing while idle (one counter check per [idleTime]) and runs at most once per burst.
 */
fun Application.installMemoryReleaser(idleTime: Duration = MEMORY_RELEASE_IDLE_TIME, release: () -> Unit) {
    val activity = CallActivity()
    install(createApplicationPlugin("CallActivity") { onCall { activity.callCount++ } })
    launch {
        var countAtLastCheck = activity.callCount
        var countAtLastRelease = countAtLastCheck
        while (isActive) {
            delay(idleTime)
            val currentCount = activity.callCount
            if (currentCount == countAtLastCheck && currentCount != countAtLastRelease) {
                withContext(Dispatchers.IO) { release() }
                countAtLastRelease = currentCount
            }
            countAtLastCheck = currentCount
        }
    }
}

/** Calls seen so far. Unsynchronized increments may lose counts; only "changed or not" matters here. */
private class CallActivity {
    @Volatile
    var callCount = 0L
}
