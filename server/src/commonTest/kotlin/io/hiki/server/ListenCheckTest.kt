package io.hiki.server

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.awaitClosed
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.server.application.Application
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.utils.io.readByte
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `hiki-server` on a taken port: one clear line instead of a stack trace (the native server aborted with exit 134). */
class ListenCheckTest {
    @Test
    fun aTakenPortIsOneClearLineAndAFreeOneNoProblem() = runBlocking {
        SelectorManager(Dispatchers.IO).use { selector ->
            val occupant = aSocket(selector).tcp().bind("127.0.0.1", 0)
            val port = (occupant.localAddress as InetSocketAddress).port
            try {
                assertEquals(
                    "Port $port is already in use. Is another Hiki server running? Set HIKI_PORT to use another port.",
                    listenProblem("127.0.0.1", port),
                )
            } finally {
                occupant.close()
                occupant.awaitClosed()
            }
            // Released: the check binds and releases it again, so the server can take it right after.
            assertNull(listenProblem("127.0.0.1", port))
            assertNull(listenProblem("127.0.0.1", port))
        }
    }

    @Test
    fun portsWithLingeringClosedConnectionsAreFreeButARealListenerIsNot() = runBlocking {
        SelectorManager(Dispatchers.IO).use { selector ->
            // The previous server's listener (bound like the real one) accepted a connection and closed its side
            // first: that connection lingers in FIN-WAIT-2 (then TIME_WAIT) while the client keeps its own end open.
            val previous = aSocket(selector).tcp().bind("127.0.0.1", 0) { reuseAddress = reusesListenAddress }
            val port = (previous.localAddress as InetSocketAddress).port
            val client = aSocket(selector).tcp().connect("127.0.0.1", port)
            val accepted = previous.accept()
            assertEquals(portInUseMessage(port), listenProblem("127.0.0.1", port), "still listening")
            accepted.close()
            accepted.awaitClosed()
            previous.close()
            previous.awaitClosed()
            try {
                assertNull(listenProblem("127.0.0.1", port), "nothing listens, only a closed connection lingers")
            } finally {
                client.close()
                client.awaitClosed()
            }
        }
    }

    @Test
    fun aRestartedServerFindsItsPortFreeWhileTheOldConnectionsLinger() = runBlocking {
        SelectorManager(Dispatchers.IO).use { selector ->
            val module: Application.() -> Unit = {
                routing { get("/") { call.respondText("ok") } }
            }
            val first = hikiEngine("127.0.0.1", 0, module)
            first.startSuspend(wait = false)
            val port = first.engine.resolvedConnectors().first().port
            // A browser's keep-alive connection, still open while the server stops (`systemctl restart`).
            val client = aSocket(selector).tcp().connect("127.0.0.1", port)
            try {
                client.openWriteChannel(autoFlush = true).writeStringUtf8("GET / HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n")
                client.openReadChannel().readByte()
                assertEquals(portInUseMessage(port), listenProblem("127.0.0.1", port), "a running server holds its port")
                first.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 5_000)
                assertNull(listenProblem("127.0.0.1", port), "the stopped server's connections don't count")
                val second = hikiEngine("127.0.0.1", port, module)
                try {
                    second.startSuspend(wait = false)
                    assertEquals(port, second.engine.resolvedConnectors().first().port)
                    assertEquals(portInUseMessage(port), listenProblem("127.0.0.1", port), "the restarted server holds it again")
                } finally {
                    second.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 5_000)
                }
            } finally {
                client.close()
                client.awaitClosed()
            }
        }
    }

    @Test
    fun anAddressThatIsNotThisMachinesIsReportedWithoutAStackTrace() = runBlocking {
        // TEST-NET-1 (RFC 5737): never assigned to a local interface.
        val problem = listenProblem("192.0.2.1", 18_799)!!
        assertTrue(problem.startsWith("Hiki can't listen on 192.0.2.1:18799 ("), problem)
        assertTrue(problem.endsWith("Check HIKI_HOST and HIKI_PORT."), problem)
        assertFalse('\n' in problem)
    }

    @Test
    fun addressInUseIsFoundInTheCauseChain() {
        assertTrue(isAddressInUse(IllegalStateException("cancelled", RuntimeException("EADDRINUSE (98): Address already in use"))))
        assertTrue(isAddressInUse(RuntimeException("Address already in use")))
        assertFalse(isAddressInUse(RuntimeException("Permission denied")))
    }
}
