package io.github.asancart.android.core.deviceapi

import io.github.asancart.android.core.profile.ApiTarget
import io.github.asancart.android.core.profile.InMemoryCredentialStore
import io.github.asancart.android.core.profile.InMemoryProfileRepository
import io.github.asancart.android.core.profile.ProfileConnections
import io.github.asancart.android.core.profile.Removal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * T4.28 (qa-40): a target that sends its answer one byte now and then never trips the read timeout,
 * so only the transport's overall deadline ends the call, and with it the Pair or removal lock. The
 * caller gets its answer at the deadline even when closing the connection would wait (see
 * [UrlConnectionTransport]).
 */
class CallDeadlineTest {
    /** Answers every request with a 200 whose body comes one space every 200 ms, for 20 s. */
    private class DripServer : Closeable {
        private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        private val held = CopyOnWriteArrayList<Socket>()

        init {
            thread(isDaemon = true, name = "drip-accept") {
                while (!socket.isClosed) {
                    val s = runCatching { socket.accept() }.getOrNull() ?: break
                    held += s
                    thread(isDaemon = true, name = "drip") {
                        runCatching {
                            // Read the request's head (up to CR LF CR LF); a Pair body fits the socket buffer unread.
                            val input = s.getInputStream()
                            var window = 0
                            while (window != 0x0d0a0d0a) {
                                val b = input.read()
                                if (b < 0) return@thread
                                window = (window shl 8) or b
                            }
                            val o = s.getOutputStream()
                            o.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 100000\r\n\r\n".toByteArray())
                            o.flush()
                            // 20 s of drip, then the connection closes: a call with no deadline would end there.
                            repeat(100) {
                                o.write(' '.code)
                                o.flush()
                                Thread.sleep(200)
                            }
                            s.close()
                        }
                    }
                }
            }
        }

        val baseUrl: String get() = "http://127.0.0.1:${socket.localPort}"

        /** Connections taken so far. */
        val connections: Int get() = held.size

        override fun close() {
            held.forEach { runCatching { it.close() } }
            socket.close()
        }
    }

    private fun transport() = UrlConnectionTransport(readTimeoutMs = 1_000, callTimeoutMs = 1_500)

    @Test
    fun `a target that drips its answer can't hold a call past the deadline`() = runTest {
        DripServer().use { drip ->
            val api = HttpDeviceApi(drip.baseUrl, "dvc_test_credential", "ua", transport = transport())
            val t0 = System.nanoTime()
            val r = api.cards()
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertEquals(ApiResult.Unreachable("CallTimeoutException"), r)
            assertTrue(ms in 1_400..6_000, "call ended after $ms ms")
        }
    }

    @Test
    fun `nor can a target that takes the request and never answers, whatever the read timeout`() = runTest {
        // The kernel completes the connection from the backlog; nothing ever reads or answers.
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { silent ->
            val api = HttpDeviceApi(
                "http://127.0.0.1:${silent.localPort}",
                "dvc_test_credential",
                "ua",
                transport = UrlConnectionTransport(readTimeoutMs = 30_000, callTimeoutMs = 1_500),
            )
            val t0 = System.nanoTime()
            val r = api.cards()
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertEquals(ApiResult.Unreachable("CallTimeoutException"), r)
            assertTrue(ms in 1_400..6_000, "call ended after $ms ms")
        }
    }

    @Test
    fun `nor the Pair lock, so a removal waiting behind a dripping Pair goes on after the deadline`() = runTest {
        DripServer().use { drip ->
            val repo = InMemoryProfileRepository(ApiTarget.platform(drip.baseUrl))
            val c = ProfileConnections(repo, InMemoryCredentialStore(), { t, cred -> HttpDeviceApi(t.baseUrl, cred, "ua", transport = transport()) }, "0.1.0", { "main" })
            val a = repo.ensureDefaultProfile("a")
            repo.add("b", ApiTarget.platform(drip.baseUrl))
            val t0 = System.nanoTime()
            val pair = async { c.pair(a.id, "AAAA-AAAA", "n") }
            // The removal only once the Pair holds the lock and its call is open.
            withContext(Dispatchers.Default) { while (drip.connections == 0) Thread.sleep(10) }
            val removal = async { c.remove(a.id, evenIfUnpairFails = false) }
            assertEquals(ApiResult.Unreachable("CallTimeoutException"), pair.await())
            assertIs<Removal.Removed>(removal.await())
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertTrue(ms < 6_000, "pair and removal took $ms ms")
        }
    }

    @Test
    fun `an answer within the deadline is read whole`() = runTest {
        StandInServer().use { server ->
            server.answer(200, """{"cards":[],"banks":[]}""")
            val api = HttpDeviceApi(server.baseUrl, "dvc_test_credential", "ua", transport = transport())
            assertIs<ApiResult.Ok<CardsResponse>>(api.cards())
            // The next call is not cut by the first call's deadline, which was called off.
            Thread.sleep(1_600)
            assertIs<ApiResult.Ok<CardsResponse>>(api.cards())
        }
    }
}
