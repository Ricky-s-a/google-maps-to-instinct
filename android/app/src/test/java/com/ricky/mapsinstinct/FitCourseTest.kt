package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class FitCourseTest {

    private val points = listOf(
        GeoPoint(35.681236, 139.767125),
        GeoPoint(35.682000, 139.768000),
        GeoPoint(35.683500, 139.769500),
    )

    @Test
    fun headerAndCrcAreValid() {
        val fit = FitCourse.buildFitCourse(
            "1222-2345 Route 0.7km", points, 1_767_000_000L,
        )
        assertEquals(14, fit[0].toInt())
        assertEquals(".FIT", String(fit, 8, 4, Charsets.US_ASCII))
        val bodySize = readUint32(fit, 4)
        assertEquals(fit.size.toLong(), 14L + bodySize + 2L)
        val headerCrc = readUint16(fit, 12)
        assertEquals(headerCrc, FitCourse.crc16(fit, 0, 12))
        val bodyCrc = readUint16(fit, 14 + bodySize.toInt())
        assertEquals(bodyCrc, FitCourse.crc16(fit, 14, bodySize.toInt()))
    }

    @Test
    fun containsCourseNameAndRecords() {
        val fit = FitCourse.buildFitCourse(
            "1222-2345 Route 0.7km", points, 1_767_000_000L,
        )
        val text = String(fit, Charsets.ISO_8859_1)
        assertTrue(text.contains("1222-2345 Route 0.7km"))
        // One record data message (local type 5) per point.
        val recordHeaders = fit.count { it.toInt() == 5 }
        assertTrue(recordHeaders >= points.size)
    }

    @Test
    fun serialNumberDiffersPerCourse() {
        // A fixed file_id serial can make the device treat a
        // new course as already imported.
        val a = FitCourse.buildFitCourse("a", points, 1_767_000_000L)
        val b = FitCourse.buildFitCourse("a", points, 1_767_000_600L)
        assertTrue(!a.contentEquals(b))
        val text = String(a, Charsets.ISO_8859_1)
        assertTrue(text.contains("Start"))
        assertTrue(text.contains("End"))
    }

    @Test
    fun semicirclesConvertKnownValues() {
        assertEquals(0, FitCourse.semicircles(0.0))
        assertEquals(1073741824, FitCourse.semicircles(90.0))
        assertEquals(-1073741824, FitCourse.semicircles(-90.0))
    }

    @Test
    fun cumulativeDistancesIncrease() {
        val distances = FitCourse.cumulativeDistances(points)
        assertEquals(0.0, distances[0], 0.001)
        assertTrue(distances[1] > 50.0)
        assertTrue(distances[2] > distances[1])
    }

    @Test
    fun rejectsTooFewPoints() {
        try {
            FitCourse.buildFitCourse("x", listOf(points[0]), 0L)
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun rejectsInvalidCoordinates() {
        try {
            FitCourse.buildFitCourse(
                "x",
                listOf(GeoPoint(Double.NaN, 139.0), points[1]),
                1_767_000_000L,
            )
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun explicitSerialDistinguishesSameSecondCourses() {
        val a = FitCourse.buildFitCourse(
            "a", points, 1_767_000_000L, serialNumber = 1L,
        )
        val b = FitCourse.buildFitCourse(
            "a", points, 1_767_000_000L, serialNumber = 2L,
        )
        assertTrue(!a.contentEquals(b))
    }

    @Test
    fun longNameIsTruncated() {
        val fit = FitCourse.buildFitCourse(
            "1234567890123456789012345678901234567890",
            points,
            1_767_000_000L,
        )
        val text = String(fit, Charsets.ISO_8859_1)
        assertTrue(text.contains("1234567890123456789012345678901"))
    }

    private fun readUint16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun readUint32(bytes: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 3 downTo 0) {
            value = (value shl 8) or (bytes[offset + i].toLong() and 0xFF)
        }
        return value
    }
}
