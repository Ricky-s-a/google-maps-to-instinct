package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class CourseServerTest {

    @Test
    fun servesFitThenGpxWithTokenAndStops() {
        val served = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        var servedKind: String? = null
        val server = CourseServer(
            fitBytes = byteArrayOf(1, 2, 3),
            gpxBytes = "<gpx/>".toByteArray(),
            timeoutMs = 10_000,
            onServed = {
                servedKind = it
                served.countDown()
            },
            onStopped = { stopped.countDown() },
        )
        val port = server.start()
        assertTrue(port > 0)
        assertEquals(32, server.token.length)

        val wrong = URL("http://127.0.0.1:$port/wrong/course.fit")
            .openConnection() as HttpURLConnection
        assertEquals(404, wrong.responseCode)
        wrong.disconnect()

        // makeWebRequest params arrive as ?type=FIT.
        val conn = URL(
            "http://127.0.0.1:$port/${server.token}/course.fit?type=FIT",
        )
            .openConnection() as HttpURLConnection
        assertEquals(200, conn.responseCode)
        assertEquals("application/fit", conn.contentType)
        assertTrue(conn.inputStream.readBytes().contentEquals(byteArrayOf(1, 2, 3)))
        conn.disconnect()

        assertTrue(served.await(5, TimeUnit.SECONDS))
        assertEquals("FIT", servedKind)

        // The GPX retry after a FIT download must also be
        // served; the server stops after the second download.
        val gpx = URL("http://127.0.0.1:$port/${server.token}/course.gpx")
            .openConnection() as HttpURLConnection
        assertEquals(200, gpx.responseCode)
        assertEquals("<gpx/>", String(gpx.inputStream.readBytes()))
        gpx.disconnect()

        assertTrue(stopped.await(5, TimeUnit.SECONDS))
        assertEquals(2, server.servedCount)
    }

    @Test
    fun servesGpxWithToken() {
        val server = CourseServer(
            fitBytes = byteArrayOf(1),
            gpxBytes = "<gpx/>".toByteArray(),
            timeoutMs = 10_000,
        )
        val port = server.start()
        val conn = URL("http://127.0.0.1:$port/${server.token}/course.gpx")
            .openConnection() as HttpURLConnection
        assertEquals(200, conn.responseCode)
        assertEquals("<gpx/>", String(conn.inputStream.readBytes()))
        conn.disconnect()
        server.stop()
    }

    @Test
    fun duplicateDownloadOfSameKindIsRejected() {
        val server = CourseServer(
            fitBytes = byteArrayOf(1),
            gpxBytes = "<gpx/>".toByteArray(),
            timeoutMs = 10_000,
        )
        val port = server.start()
        fun get(path: String): Int {
            val conn = URL("http://127.0.0.1:$port/${server.token}/$path")
                .openConnection() as HttpURLConnection
            val code = conn.responseCode
            conn.disconnect()
            return code
        }
        assertEquals(200, get("course.fit"))
        assertEquals(410, get("course.fit"))
        // The GPX fallback is still available after a duplicate FIT.
        assertEquals(200, get("course.gpx"))
        server.stop()
    }

    @Test
    fun tokensAreRandom() {
        assertTrue(CourseServer.randomToken() != CourseServer.randomToken())
    }
}
