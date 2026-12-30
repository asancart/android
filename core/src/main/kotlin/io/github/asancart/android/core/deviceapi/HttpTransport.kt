package io.github.asancart.android.core.deviceapi

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** One HTTP exchange. Blocking; [HttpDeviceApi] calls it off the main thread. */
fun interface HttpTransport {
    /**
     * Throws [IOException] when the target can't be reached or the connection breaks. A
     * [NotConnectedException] says that no connection came up, so the target got nothing of the request.
     */
    fun execute(request: HttpRequest): HttpResponse
}

/** [headers] may hold the Device credential, so [toString] leaves them and the body out (REQ-OPS-003). */
class HttpRequest(val method: String, val url: String, val headers: Map<String, String>, val body: ByteArray?) {
    override fun toString(): String = "HttpRequest($method $url)"
}

/** Header names are lower case. */
class HttpResponse(val status: Int, val headers: Map<String, String>, val body: ByteArray) {
    fun header(name: String): String? = headers[name.lowercase()]

    val text: String get() = body.toString(Charsets.UTF_8)
}

/**
 * [HttpTransport] over [HttpURLConnection], on the JVM and on Android, with no library and no Google
 * services (REQ-APP-041). Redirects are not followed, so a credential never goes to another address
 * than the target's (a `3xx` is answered as an error). Nothing is cached.
 *
 * Every call ends within [callTimeoutMs] (T4.28, my call: 60 s): the timeouts of [HttpURLConnection]
 * bound connecting and each wait for a byte, not the whole exchange, so a target that sends one byte
 * now and then could hold a call, and the Pair or removal waiting on it, for as long as it likes. The
 * exchange runs on its own thread and the caller waits for it until the deadline; past it the call
 * throws [CallTimeoutException], which [HttpDeviceApi] answers as unreachable, and the connection is
 * closed aside. The caller never waits on the connection itself: on the JVM, closing it can wait
 * behind a read in progress or behind the JDK's keep-alive cleaner draining the rest of the body. The
 * exchange's own thread reads no more of the body after the deadline either.
 */
class UrlConnectionTransport(
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 30_000,
    private val maxBodyBytes: Int = 8 * 1024 * 1024,
    private val callTimeoutMs: Long = 60_000,
) : HttpTransport {
    override fun execute(request: HttpRequest): HttpResponse {
        val deadlineAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(callTimeoutMs)
        val c = URI(request.url).toURL().openConnection() as HttpURLConnection
        val connected = AtomicBoolean(false)
        val exchange = FutureTask { exchange(c, request, deadlineAt, connected) }
        EXCHANGES.execute(exchange)
        try {
            return exchange.get(callTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            closeAside(c)
            throw CallTimeoutException(callTimeoutMs).let { if (connected.get()) it else NotConnectedException(it) }
        } catch (e: InterruptedException) {
            closeAside(c)
            Thread.currentThread().interrupt()
            throw InterruptedIOException("call interrupted")
        } catch (e: ExecutionException) {
            val cause = e.cause ?: e
            throw if (connected.get() || cause !is Exception) cause else NotConnectedException(cause)
        }
    }

    private fun exchange(c: HttpURLConnection, request: HttpRequest, deadlineAt: Long, connected: AtomicBoolean): HttpResponse {
        try {
            c.requestMethod = request.method
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.connectTimeout = connectTimeoutMs
            c.readTimeout = readTimeoutMs
            for ((k, v) in request.headers) c.setRequestProperty(k, v)
            val body = request.body
            if (body != null) {
                c.doOutput = true
                c.setFixedLengthStreamingMode(body.size)
            }
            // Name lookup, TCP and TLS. From here on the target may have got the request, whatever happens.
            c.connect()
            connected.set(true)
            if (body != null) c.outputStream.use { it.write(body) }
            val status = c.responseCode
            val stream = if (status >= 400) c.errorStream else runCatching { c.inputStream }.getOrNull()
            val bytes = stream?.use { readCapped(it, deadlineAt) } ?: ByteArray(0)
            val headers = c.headerFields.orEmpty()
                .filterKeys { it != null }
                .mapNotNull { (k, v) -> v.lastOrNull()?.let { k.lowercase() to it } }
                .toMap()
            return HttpResponse(status, headers, bytes)
        } finally {
            c.disconnect()
        }
    }

    /** Internal for its test (T4.37): what the exchange's own thread does once the caller has given up. */
    internal fun readCapped(input: InputStream, deadlineAt: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (true) {
            // The caller has had its CallTimeoutException; reading on would only keep this thread busy.
            if (System.nanoTime() - deadlineAt > 0) throw CallTimeoutException(callTimeoutMs)
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > maxBodyBytes) throw IOException("response body over $maxBodyBytes bytes")
        }
        return out.toByteArray()
    }

    private companion object {
        /** Exchanges run here, on daemon threads, so a call the caller gave up on never keeps the app from ending. */
        val EXCHANGES: ExecutorService = Executors.newCachedThreadPool { r -> Thread(r, "device-api-call").apply { isDaemon = true } }

        /** Its own thread: closing can wait for a read in progress (see the class comment). */
        fun closeAside(c: HttpURLConnection) {
            thread(isDaemon = true, name = "device-api-close") { c.disconnect() }
        }
    }
}

/** A Device API exchange that ran past its overall deadline ([UrlConnectionTransport]). */
class CallTimeoutException(deadlineMs: Long) : SocketTimeoutException("call over its $deadlineMs ms deadline")

/**
 * No connection to the target came up ([cause] says why), so it got nothing of the request. A one-time
 * pairing code sent that way is still unused (T4.22).
 */
class NotConnectedException(override val cause: Exception) : IOException(cause.javaClass.simpleName)
