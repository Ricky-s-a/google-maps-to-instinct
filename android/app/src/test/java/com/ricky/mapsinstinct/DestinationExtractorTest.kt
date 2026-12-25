package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DestinationExtractorTest {

    private val tokyoStation = GeoPoint(35.681236, 139.767125)
    private val skytree = GeoPoint(35.710063, 139.810700)

    @Test fun extractsPlaceDataSegment() {
        val text = "Tokyo Station https://www.google.com/maps/place/Tokyo/@35.68,139.76,17z/data=!3d35.681236!4d139.767125"
        assertEquals(tokyoStation, DestinationExtractor.extract(text))
    }

    @Test fun extractsPlaceCoordinateSegmentInsteadOfViewport() {
        val text = "https://www.google.com/maps/place/35.681236,139.767125/@35.695,139.780,14z"
        assertEquals(tokyoStation, DestinationExtractor.extract(text))
    }

    @Test fun placeNameWithOnlyViewportIsAmbiguous() {
        val text = "https://www.google.com/maps/place/Tokyo+Station/@35.681236,139.767125,17z"
        assertNull(DestinationExtractor.extract(text))
    }

    @Test fun placeWithMultipleDistinctDataCoordinatesIsAmbiguous() {
        val text = "https://www.google.com/maps/place/Tokyo/@35.68,139.76,17z/" +
            "data=!3d35.681236!4d139.767125!3d35.710063!4d139.810700"
        assertNull(DestinationExtractor.extract(text))
    }

    @Test fun extractsQueryCoordinate() {
        val text = "https://www.google.com/maps/search/?api=1&query=35.681236%2C139.767125"
        assertEquals(tokyoStation, DestinationExtractor.extract(text))
    }

    @Test fun extractsSearchCoordinateSegmentInsteadOfViewport() {
        val text = "https://www.google.com/maps/search/35.681236,139.767125/@35.695,139.780,14z"
        assertEquals(tokyoStation, DestinationExtractor.extract(text))
    }

    @Test fun searchNameDoesNotFallBackToViewportOrData() {
        val text = "https://www.google.com/maps/search/Tokyo+Station/@35.695,139.780,14z/" +
            "data=!3d35.681236!4d139.767125"
        assertNull(DestinationExtractor.extract(text))
    }

    @Test fun searchQueryNameDoesNotFallBackToViewport() {
        val text = "https://www.google.com/maps/search/?api=1&query=Tokyo+Station/@35.681236,139.767125,17z"
        assertNull(DestinationExtractor.extract(text))
    }

    @Test fun extractsLastDirectionsPlaceInsteadOfOriginAndViewport() {
        val text = "https://www.google.com/maps/dir/35.681236,139.767125/" +
            "35.710063,139.810700/@35.695,139.780,14z"
        assertEquals(skytree, DestinationExtractor.extract(text))
    }

    @Test fun extractsEncodedDirectionsDestination() {
        val text = "https://www.google.com/maps/dir/Tokyo+Station/" +
            "35.710063%2C139.810700/@35.695,139.780,14z"
        assertEquals(skytree, DestinationExtractor.extract(text))
    }

    @Test fun extractsDirectionsDestinationWhenOriginIsOmitted() {
        val text = "https://www.google.com/maps/dir//35.710063,139.810700/@35.695,139.780,14z"
        assertEquals(skytree, DestinationExtractor.extract(text))
    }

    @Test fun directionsNameDestinationDoesNotFallBackToOriginViewportOrData() {
        val text = "https://www.google.com/maps/dir/35.681236,139.767125/Tokyo+Skytree/" +
            "@35.695,139.780,14z/data=!3d35.710063!4d139.810700"
        assertNull(DestinationExtractor.extract(text))
    }

    @Test fun extractsExplicitDirectionsDestinationQuery() {
        val text = "https://www.google.com/maps/dir/?api=1" +
            "&origin=35.681236,139.767125&destination=35.710063,139.810700"
        assertEquals(skytree, DestinationExtractor.extract(text))
    }

    @Test fun directionsOriginQueryAloneIsNotDestination() {
        val text = "https://www.google.com/maps/dir/?api=1&origin=35.681236,139.767125"
        assertNull(DestinationExtractor.extract(text))
    }

    @Test fun invalidDirectionsDestinationDoesNotFallBackToViewport() {
        val text = "https://www.google.com/maps/dir/Tokyo+Station/999.123456,139.810700/" +
            "@35.710063,139.810700,14z"
        assertNull(DestinationExtractor.extract(text))
    }

    @Test fun extractsViewportCoordinateFromBareMapUrl() {
        val text = "https://www.google.com/maps/@35.681236,139.767125,17z"
        assertEquals(tokyoStation, DestinationExtractor.extract(text))
    }

    @Test fun genericQueryNameDoesNotFallBackToViewport() {
        val text = "https://www.google.com/maps/@35.681236,139.767125,17z?q=Tokyo+Station"
        assertNull(DestinationExtractor.extract(text))
    }

    @Test fun extractsBareCoordinatePair() {
        assertEquals(tokyoStation, DestinationExtractor.extract("35.681236, 139.767125"))
    }

    @Test fun multipleBareCoordinatePairsAreAmbiguous() {
        assertNull(
            DestinationExtractor.extract(
                "35.681236,139.767125 to 35.710063,139.810700",
            ),
        )
    }

    @Test fun shortLinkHasNoCoordinateButIsFound() {
        val text = "Tokyo Station https://maps.app.goo.gl/abc123XYZ"
        assertNull(DestinationExtractor.extract(text))
        assertEquals("https://maps.app.goo.gl/abc123XYZ", DestinationExtractor.findShortLink(text))
    }

    @Test fun rejectsOutOfRange() {
        assertNull(DestinationExtractor.extract("999.123456, 139.767125"))
    }

    @Test fun extractsBareThreeDecimalCoordinate() {
        assertEquals(
            GeoPoint(35.681, 139.767),
            DestinationExtractor.extract("meet at 35.681,139.767"),
        )
    }

}
