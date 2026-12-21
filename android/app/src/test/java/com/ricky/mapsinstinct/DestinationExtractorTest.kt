package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DestinationExtractorTest {

    @Test fun extractsPlaceDataSegment() {
        val text = "Tokyo Station https://www.google.com/maps/place/Tokyo/@35.68,139.76,17z/data=!3d35.681236!4d139.767125"
        assertEquals(GeoPoint(35.681236, 139.767125), DestinationExtractor.extract(text))
    }

    @Test fun extractsQueryCoordinate() {
        val text = "https://www.google.com/maps/search/?api=1&query=35.681236%2C139.767125"
        assertEquals(GeoPoint(35.681236, 139.767125), DestinationExtractor.extract(text))
    }

    @Test fun extractsViewportCoordinate() {
        val text = "https://www.google.com/maps/@35.681236,139.767125,17z"
        assertEquals(GeoPoint(35.681236, 139.767125), DestinationExtractor.extract(text))
    }

    @Test fun extractsBareCoordinatePair() {
        assertEquals(GeoPoint(35.681236, 139.767125), DestinationExtractor.extract("35.681236, 139.767125"))
    }

    @Test fun shortLinkHasNoCoordinateButIsFound() {
        val text = "Tokyo Station https://maps.app.goo.gl/abc123XYZ"
        assertNull(DestinationExtractor.extract(text))
        assertEquals("https://maps.app.goo.gl/abc123XYZ", DestinationExtractor.findShortLink(text))
    }

    @Test fun rejectsOutOfRange() {
        assertNull(DestinationExtractor.extract("999.123456, 139.767125"))
    }
}
