package com.ricky.mapsinstinct

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * One-shot local HTTP server that hands a course FIT file to
 * the watch app (issue #53, plan B).
 *
 * The watch downloads through Garmin Connect Mobile, which
 * proxies makeWebRequest to this phone, so the server only
 * needs to listen on 127.0.0.1. It is never bound to an
 * external interface. The path carries a random 128-bit token
 * (sent to the watch over the Connect IQ message channel), so
 * other apps on the phone cannot guess the URL; that token is
 * the only authentication, which matches the threat model of
 * a short-lived loopback server serving a course the user just
 * created. Each format is served at most once; the server
 * stops after both FIT and GPX have been served or after
 * [timeoutMs], whichever comes first.
 */
class CourseServer(
    private val fitBytes: ByteArray,
    private val gpxBytes: ByteArray,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val onServed: (String) -> Unit = {},
    private val onStopped: () -> Unit = {},
) {
    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    private var worker: Thread? = null

    /** Random path token; the watch must present it verbatim. */
    val token: String = randomToken()

    /** Bound port, valid after [start]. */
    var port: Int = -1
        private set

    @Volatile var servedCount: Int = 0
        private set

    private val servedKinds = mutableSetOf<String>()

    fun start(): Int {
        check(!running) { "CourseServer already started" }
        val socket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        socket.soTimeout = ACCEPT_POLL_MS
        serverSocket = socket
        port = socket.localPort
        running = true
        val deadline = System.currentTimeMillis() + timeoutMs
        worker = thread(name = "course-server", isDaemon = true) {
            try {
                while (running && System.currentTimeMillis() < deadline) {
                    val client = try {
                        socket.accept()
                    } catch (e: SocketTimeoutException) {
                        continue
                    } catch (e: Exception) {
                        break
                    }
                    try {
                        handle(client)
                    } catch (e: Exception) {
                        // A malformed or stalled client must not stop
                        // the server before the watch downloads.
                        continue
                    }
                    if (servedKinds.size >= 2) break
                }
            } finally {
                running = false
                runCatching { socket.close() }
                onStopped()
            }
        }
        return port
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
    }

    fun isRunning(): Boolean = running

    private fun handle(client: Socket) {
        client.use { socket ->
            socket.soTimeout = CLIENT_TIMEOUT_MS
            val reader = BufferedReader(
                InputStreamReader(socket.getInputStream(), Charsets.US_ASCII),
            )
            val requestLine = reader.readLine() ?: return
            if (requestLine.length > MAX_REQUEST_LINE_LENGTH) return
            // Drain headers; the watch sends a plain GET. Bound the
            // work a malformed loopback client can make us do.
            var headerLines = 0
            while (headerLines < MAX_HEADER_LINES) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.length > MAX_REQUEST_LINE_LENGTH) return
                headerLines += 1
            }
            // makeWebRequest params arrive as a query string
            // (?type=FIT); routing is by path only.
            val path = (requestLine.split(" ").getOrNull(1) ?: "")
                .substringBefore('?')
            val out = socket.getOutputStream()
            val (body, contentType, kind) = when (path) {
                "/$token/course.fit" ->
                    Triple(fitBytes, "application/fit", "FIT")
                "/$token/course.gpx" ->
                    Triple(gpxBytes, "application/gpx+xml", "GPX")
                else -> {
                    val notFound = "not found".toByteArray(Charsets.US_ASCII)
                    writeResponse(out, 404, "Not Found", "text/plain", notFound)
                    return
                }
            }
            synchronized(servedKinds) {
                if (!servedKinds.add(kind)) {
                    val gone = "already served".toByteArray(Charsets.US_ASCII)
                    writeResponse(out, 410, "Gone", "text/plain", gone)
                    return
                }
                servedCount = servedKinds.size
            }
            writeResponse(out, 200, "OK", contentType, body)
            onServed(kind)
        }
    }

    private fun writeResponse(
        out: java.io.OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
    ) {
        val header = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(body)
        out.flush()
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 180_000L
        private const val ACCEPT_POLL_MS = 500
        private const val CLIENT_TIMEOUT_MS = 10_000
        private const val MAX_REQUEST_LINE_LENGTH = 2_048
        private const val MAX_HEADER_LINES = 64

        internal fun randomToken(): String {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
