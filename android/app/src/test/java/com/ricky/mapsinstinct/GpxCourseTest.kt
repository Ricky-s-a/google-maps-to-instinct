package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GpxCourseTest {

    private val points = listOf(
        GeoPoint(35.7649, 139.8563),
        GeoPoint(35.7655, 139.8570),
        GeoPoint(35.7660, 139.8581),
    )

    @Test
    fun `builds GPX 1_1 track with all points`() {
        val gpx = GpxCourse.buildGpx("1222-2345 Route", points)
        assertTrue(gpx.startsWith("""<?xml version="1.0" encoding="UTF-8"?>"""))
        assertTrue(gpx.contains("""<gpx version="1.1""""))
        assertTrue(gpx.contains("""xmlns="http://www.topografix.com/GPX/1/1""""))
        assertEquals(3, Regex("<trkpt ").findAll(gpx).count())
        assertTrue(gpx.contains("<trk>"))
        assertTrue(gpx.contains("<trkseg>"))
        assertTrue(gpx.trimEnd().endsWith("</gpx>"))
    }

    @Test
    fun `coordinates keep 7 decimal places with dot separator`() {
        val gpx = GpxCourse.buildGpx(
            "x",
            listOf(GeoPoint(35.0, 139.5), GeoPoint(-33.8688, 151.2093)),
        )
        assertTrue(gpx.contains("""lat="35.0000000" lon="139.5000000""""))
        assertTrue(gpx.contains("""lat="-33.8688000" lon="151.2093000""""))
    }

    @Test
    fun `name is XML-escaped in metadata and track`() {
        val gpx = GpxCourse.buildGpx("""A & B <C> "D" 'E'""", points)
        assertFalse(gpx.contains("A & B"))
        assertEquals(
            2,
            Regex("A &amp; B &lt;C&gt; &quot;D&quot; &apos;E&apos;")
                .findAll(gpx).count(),
        )
    }

    @Test
    fun `metadata time included only when given`() {
        val withTime = GpxCourse.buildGpx("x", points, "2026-12-22T23:41:00Z")
        assertTrue(withTime.contains("<time>2026-12-22T23:41:00Z</time>"))
        val withoutTime = GpxCourse.buildGpx("x", points)
        assertFalse(withoutTime.contains("<time>"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `empty route is rejected`() {
        GpxCourse.buildGpx("x", emptyList())
    }

    @Test(expected = IllegalArgumentException::class)
    fun `single point route is rejected`() {
        GpxCourse.buildGpx("x", listOf(GeoPoint(35.0, 139.0)))
    }

    @Test
    fun `file name puts unique prefix first for 15-char distinction`() {
        val name = GpxCourse.fileName("1222-2345", "Route 0.7km")
        assertEquals("1222-2345-Route-0-7km.gpx", name)
        assertTrue(name.take(15).startsWith("1222-2345"))
    }

    @Test
    fun `file name sanitizes unsafe characters`() {
        assertEquals(
            "1222-2345-a-b-c.gpx",
            GpxCourse.fileName("1222-2345", "a/b:c"),
        )
        assertEquals("course.gpx", GpxCourse.fileName("", "///"))
    }

    @Test
    fun `file name stem is length-capped`() {
        val name = GpxCourse.fileName("1222-2345", "x".repeat(200))
        assertTrue(name.length <= 64)
        assertTrue(name.endsWith(".gpx"))
    }
}
