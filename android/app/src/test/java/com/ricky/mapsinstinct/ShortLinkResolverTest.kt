package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShortLinkResolverTest {

    /** Builds a fetchRedirect stub from a URL -> Location header map. */
    private fun redirects(map: Map<String, String>): (String) -> String? =
        { url -> map[url] }

    @Test fun followsMultipleRedirectsToCoordinates() {
        val fetch = redirects(
            mapOf(
                "https://maps.app.goo.gl/abc123" to
                    "https://www.google.com/maps?link=https%3A%2F%2Fmaps.app.goo.gl%2Fabc123",
                "https://www.google.com/maps?link=https%3A%2F%2Fmaps.app.goo.gl%2Fabc123" to
                    "https://www.google.com/maps/place/Tokyo+Station/" +
                    "data=!3d35.681236!4d139.767125",
            )
        )
        assertEquals(
            GeoPoint(35.681236, 139.767125),
            ShortLinkResolver.resolve("https://maps.app.goo.gl/abc123", fetch),
        )
    }

    @Test fun resolvesRelativeRedirect() {
        val fetch = redirects(
            mapOf(
                "https://www.google.com/maps?link=abc123" to
                    "/maps/place/Tokyo+Station/data=!3d35.681236!4d139.767125",
            )
        )
        assertEquals(
            GeoPoint(35.681236, 139.767125),
            ShortLinkResolver.resolve("https://www.google.com/maps?link=abc123", fetch),
        )
    }

    @Test fun finalPlaceNameQueryWithoutCoordinatesFails() {
        // Final URL is a place-name search with no coordinate anywhere:
        // resolution fails (no geocoding) instead of guessing.
        val fetch = redirects(
            mapOf(
                "https://maps.app.goo.gl/abc123" to
                    "https://www.google.com/maps/search/?api=1&query=Tokyo+Station",
            )
        )
        assertNull(ShortLinkResolver.resolve("https://maps.app.goo.gl/abc123", fetch))
    }

    @Test fun stopsAfterMaxRedirects() {
        var fetchCount = 0
        val fetch: (String) -> String? = { url ->
            fetchCount++
            "$url/next"
        }
        assertNull(ShortLinkResolver.resolve("https://maps.app.goo.gl/abc123", fetch))
        assertEquals(ShortLinkResolver.MAX_REDIRECTS, fetchCount)
    }

    @Test fun stopsOnRedirectCycle() {
        val fetch = redirects(
            mapOf(
                "https://maps.app.goo.gl/abc123" to "https://example.com/loop",
                "https://example.com/loop" to "https://maps.app.goo.gl/abc123",
            )
        )
        assertNull(ShortLinkResolver.resolve("https://maps.app.goo.gl/abc123", fetch))
    }

    @Test fun noRedirectFails() {
        assertNull(
            ShortLinkResolver.resolve("https://maps.app.goo.gl/abc123") { null }
        )
    }

    @Test fun coordinateInStartUrlNeedsNoFetch() {
        var fetched = false
        val result = ShortLinkResolver.resolve(
            "https://www.google.com/maps/@35.681236,139.767125,17z"
        ) {
            fetched = true
            null
        }
        assertEquals(GeoPoint(35.681236, 139.767125), result)
        assertEquals(false, fetched)
    }

    @Test fun resolveRouteKeepsIntermediates() {
        val fetch = redirects(
            mapOf(
                "https://maps.app.goo.gl/abc123" to
                    "https://www.google.com/maps/dir/35.681236,139.767125/" +
                    "35.714167,139.777222/35.710063,139.810700/@35.70,139.79,13z",
            )
        )
        val route = ShortLinkResolver.resolveRoute(
            "https://maps.app.goo.gl/abc123", fetch,
        )
        assertEquals(GeoPoint(35.710063, 139.810700), route?.destination)
        assertEquals(
            listOf(GeoPoint(35.714167, 139.777222)),
            route?.intermediates,
        )
    }
}
