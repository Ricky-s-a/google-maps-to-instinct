package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DestinationExtractorTest {

    private val tokyoStation = GeoPoint(35.681236, 139.767125)
    private val skytree = GeoPoint(35.710063, 139.810700)
    private val ueno = GeoPoint(35.714167, 139.777222)
    private val asakusa = GeoPoint(35.714722, 139.796667)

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

    // --- Multi-stop shares (issue #110) ---

    @Test fun extractsOrderedIntermediatesFromDirectionsPath() {
        val text = "https://www.google.com/maps/dir/35.681236,139.767125/" +
            "35.714167,139.777222/35.714722,139.796667/" +
            "35.710063,139.810700/@35.70,139.79,13z"
        val route = DestinationExtractor.extractRoute(text)
        assertEquals(skytree, route?.destination)
        assertEquals(listOf(ueno, asakusa), route?.intermediates)
        // extract() still reports the final destination, not a stop.
        assertEquals(skytree, DestinationExtractor.extract(text))
    }

    @Test fun extractsIntermediatesWhenOriginIsOmitted() {
        // Empty first segment: the next segment is a stop, not the
        // origin, so it must not be dropped.
        val text = "https://www.google.com/maps/dir//35.714167,139.777222/" +
            "35.710063,139.810700/@35.70,139.79,13z"
        val route = DestinationExtractor.extractRoute(text)
        assertEquals(skytree, route?.destination)
        assertEquals(listOf(ueno), route?.intermediates)
    }

    @Test fun namedOriginWithCoordinateStopsIsAccepted() {
        val text = "https://www.google.com/maps/dir/Tokyo+Station/" +
            "35.714167,139.777222/35.710063,139.810700/@35.70,139.79,13z"
        val route = DestinationExtractor.extractRoute(text)
        assertEquals(skytree, route?.destination)
        assertEquals(listOf(ueno), route?.intermediates)
    }

    @Test fun nameOnlyIntermediateFailsClosed() {
        // A named stop must not be dropped (routing straight to the
        // destination) or guessed: the whole share fails (#58 owns
        // confirmed name resolution).
        val text = "https://www.google.com/maps/dir/35.681236,139.767125/" +
            "Ueno+Station/35.710063,139.810700/@35.70,139.79,13z"
        assertNull(DestinationExtractor.extractRoute(text))
        assertNull(DestinationExtractor.extract(text))
    }

    @Test fun nameOnlyDestinationAfterCoordinateStopFailsClosed() {
        val text = "https://www.google.com/maps/dir/35.681236,139.767125/" +
            "35.714167,139.777222/Tokyo+Skytree/@35.70,139.79,13z"
        assertNull(DestinationExtractor.extractRoute(text))
    }

    @Test fun extractsWaypointsQueryInOrder() {
        val text = "https://www.google.com/maps/dir/?api=1" +
            "&origin=35.681236,139.767125" +
            "&waypoints=35.714167,139.777222%7C35.714722,139.796667" +
            "&destination=35.710063,139.810700"
        val route = DestinationExtractor.extractRoute(text)
        assertEquals(skytree, route?.destination)
        assertEquals(listOf(ueno, asakusa), route?.intermediates)
    }

    @Test fun nameOnlyWaypointQueryFailsClosed() {
        val text = "https://www.google.com/maps/dir/?api=1" +
            "&waypoints=Ueno+Station&destination=35.710063,139.810700"
        assertNull(DestinationExtractor.extractRoute(text))
    }

    @Test fun waypointPlaceIdsOnlyFailsClosed() {
        val text = "https://www.google.com/maps/dir/?api=1" +
            "&waypoint_place_ids=ChIJexample&destination=35.710063,139.810700"
        assertNull(DestinationExtractor.extractRoute(text))
    }

    @Test fun extractsLegacyDaddrStopChain() {
        val text = "https://www.google.com/maps/dir/?saddr=35.681236,139.767125" +
            "&daddr=35.714167,139.777222+to:35.710063,139.810700"
        val route = DestinationExtractor.extractRoute(text)
        assertEquals(skytree, route?.destination)
        assertEquals(listOf(ueno), route?.intermediates)
    }

    @Test fun waypointsWithoutDestinationFailsClosed() {
        val text = "https://www.google.com/maps/dir/35.681236,139.767125/" +
            "35.710063,139.810700?waypoints=35.714167,139.777222"
        assertNull(DestinationExtractor.extractRoute(text))
    }

    @Test fun tooManyIntermediatesFailsClosed() {
        val stops = (1..26).joinToString("/") { "35.71$it,139.79$it" }
        val text = "https://www.google.com/maps/dir/35.681236,139.767125/" +
            "$stops/35.710063,139.810700/@35.70,139.79,13z"
        assertNull(DestinationExtractor.extractRoute(text))
    }

    @Test fun singleDestinationHasNoIntermediates() {
        val route = DestinationExtractor.extractRoute(
            "https://www.google.com/maps/dir/35.681236,139.767125/" +
                "35.710063,139.810700/@35.695,139.780,14z",
        )
        assertEquals(skytree, route?.destination)
        assertEquals(emptyList<GeoPoint>(), route?.intermediates)
    }

    // --- Name-only shares (issue #58) ---
    // extractNameQuery only yields the search string; a candidate
    // must still be confirmed before anything is routed or sent.

    @Test fun nameQueryFromPlaceSegmentIgnoresViewport() {
        val text = "https://www.google.com/maps/place/Example+Station/" +
            "@35.681236,139.767125,17z"
        assertNull(DestinationExtractor.extract(text))
        assertEquals(
            "Example Station",
            DestinationExtractor.extractNameQuery(text),
        )
    }

    @Test fun nameQueryFromSearchSegmentAndQueryParam() {
        assertEquals(
            "Example Station",
            DestinationExtractor.extractNameQuery(
                "https://www.google.com/maps/search/Example+Station/" +
                    "@35.695,139.780,14z",
            ),
        )
        assertEquals(
            "Example Station",
            DestinationExtractor.extractNameQuery(
                "https://www.google.com/maps/search/?api=1" +
                    "&query=Example+Station",
            ),
        )
        assertEquals(
            "Example Station",
            DestinationExtractor.extractNameQuery(
                "https://www.google.com/maps/@35.681236,139.767125,17z" +
                    "?q=Example+Station",
            ),
        )
    }

    @Test fun nameQueryFromSingleDirectionsDestination() {
        // Named origin is ignored; only the destination is searched.
        assertEquals(
            "Example Skytree",
            DestinationExtractor.extractNameQuery(
                "https://www.google.com/maps/dir/Example+Station/" +
                    "Example+Skytree/@35.695,139.780,14z",
            ),
        )
        assertEquals(
            "Example Skytree",
            DestinationExtractor.extractNameQuery(
                "https://www.google.com/maps/dir//Example+Skytree",
            ),
        )
        assertEquals(
            "Example Skytree",
            DestinationExtractor.extractNameQuery(
                "https://www.google.com/maps/dir/?api=1" +
                    "&origin=35.681236,139.767125" +
                    "&destination=Example+Skytree",
            ),
        )
    }

    @Test fun nameQueryFromBareSharedText() {
        assertEquals(
            "Example Station",
            DestinationExtractor.extractNameQuery("Example Station"),
        )
        // Name plus address lines collapse into one query.
        assertEquals(
            "Example Shop 1 Example Town",
            DestinationExtractor.extractNameQuery(
                "Example Shop\n1 Example Town",
            ),
        )
    }

    @Test fun nameQueryKeepsPlusCodePlus() {
        assertEquals(
            "8Q7XMP2M+2F",
            DestinationExtractor.extractNameQuery(
                "https://www.google.com/maps/place/8Q7XMP2M%2B2F",
            ),
        )
    }

    @Test fun nameQueryRejectsCoordinateShares() {
        // Coordinate shares need no name resolution and must keep
        // going straight to the picker.
        assertNull(
            DestinationExtractor.extractNameQuery(
                "https://www.google.com/maps/place/35.681236,139.767125",
            ),
        )
        assertNull(
            DestinationExtractor.extractNameQuery(
                "https://www.google.com/maps/@35.681236,139.767125,17z",
            ),
        )
        assertNull(
            DestinationExtractor.extractNameQuery("35.681236, 139.767125"),
        )
    }

    @Test fun nameQueryRejectsMultiStopNameStops() {
        // Named intermediates / a named destination after a stop
        // stay fail-closed: each stop must be a coordinate pin.
        assertNull(
            DestinationExtractor.extractNameQuery(
                "https://www.google.com/maps/dir/35.681236,139.767125/" +
                    "Example+Station/35.710063,139.810700",
            ),
        )
        assertNull(
            DestinationExtractor.extractNameQuery(
                "https://www.google.com/maps/dir/35.681236,139.767125/" +
                    "35.714167,139.777222/Example+Skytree",
            ),
        )
        assertNull(
            DestinationExtractor.extractNameQuery(
                "https://www.google.com/maps/dir/?api=1" +
                    "&waypoints=Example+Station" +
                    "&destination=Example+Skytree",
            ),
        )
        assertNull(
            DestinationExtractor.extractNameQuery(
                "https://www.google.com/maps/dir/?api=1" +
                    "&daddr=Example+Station+to:Example+Skytree",
            ),
        )
    }

    @Test fun nameQueryRejectsAmbiguousOrForeignShares() {
        // Origin only: no destination to search for.
        assertNull(
            DestinationExtractor.extractNameQuery(
                "https://www.google.com/maps/dir/?api=1" +
                    "&origin=Example+Station",
            ),
        )
        // Short link: resolve first, do not guess from around it.
        assertNull(
            DestinationExtractor.extractNameQuery(
                "Example Station https://maps.app.goo.gl/abc123XYZ",
            ),
        )
        // Non-Google host and two different destinations.
        assertNull(
            DestinationExtractor.extractNameQuery(
                "https://example.com/maps/place/Example+Station",
            ),
        )
        assertNull(
            DestinationExtractor.extractNameQuery(
                "https://www.google.com/maps/place/Example+Station " +
                    "https://www.google.com/maps/place/Other+Station",
            ),
        )
        assertNull(DestinationExtractor.extractNameQuery(""))
        assertNull(DestinationExtractor.extractNameQuery("   "))
    }
}
