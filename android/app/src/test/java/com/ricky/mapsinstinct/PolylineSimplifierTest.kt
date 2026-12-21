package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PolylineSimplifierTest {

    @Test fun keepsEndpointsAndDropsCollinearPoints() {
        val points = (0..10).map { GeoPoint(35.0 + it * 0.001, 139.0) }
        val result = PolylineSimplifier.simplify(points, toleranceMeters = 10.0)
        assertEquals(listOf(points.first(), points.last()), result)
    }

    @Test fun keepsSharpTurn() {
        val points = listOf(GeoPoint(35.0, 139.0), GeoPoint(35.01, 139.0), GeoPoint(35.01, 139.01))
        assertEquals(points, PolylineSimplifier.simplify(points, toleranceMeters = 10.0))
    }

    @Test fun respectsMaxPoints() {
        val points = (0..500).map { GeoPoint(35.0 + it * 0.0001, 139.0 + (it % 2) * 0.001) }
        val result = PolylineSimplifier.simplify(points, toleranceMeters = 1.0, maxPoints = 50)
        assertTrue(result.size <= 50)
        assertEquals(points.first(), result.first())
        assertEquals(points.last(), result.last())
    }
}
