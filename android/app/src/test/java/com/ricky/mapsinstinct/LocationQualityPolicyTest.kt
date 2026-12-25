package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationQualityPolicyTest {
    @Test fun accurateFixIsUsable() {
        assertTrue(LocationQualityPolicy.isUsable(true, 10f))
        assertTrue(LocationQualityPolicy.isUsable(true, 100f))
    }

    @Test fun inaccurateOrUnknownFixIsNotUsable() {
        assertFalse(LocationQualityPolicy.isUsable(true, 100.1f))
        assertFalse(LocationQualityPolicy.isUsable(false, 10f))
        assertFalse(LocationQualityPolicy.isUsable(true, Float.NaN))
    }

    @Test fun messageTellsUserWhatToDo() {
        val message = LocationQualityPolicy.inaccurateMessage(250f)
        assertTrue(message.contains("250 m"))
        assertTrue(message.contains("share again"))
    }

    @Test fun geoPointDistance() {
        val a = GeoPoint(35.681236, 139.767125)
        assertEquals(0.0, a.distanceMetersTo(a), 0.001)
        val b = GeoPoint(35.682236, 139.767125)
        assertTrue(a.distanceMetersTo(b) in 100.0..120.0)
    }
}
