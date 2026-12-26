package com.ricky.mapsinstinct

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class GoogleRoutesRouterTest {

    @Test fun missingApiKeyFailsWithSetupHint() {
        try {
            GoogleRoutesRouter(apiKey = "").fetchRoute(GeoPoint(35.0, 139.0), GeoPoint(35.1, 139.1))
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("secrets.properties"))
        }
    }

    @Test fun requestBodyCarriesWalkModeAndLatLng() {
        val body = JSONObject(
            GoogleRoutesRouter.buildRequestBody(GeoPoint(35.0, 139.0), GeoPoint(35.1, 139.1)),
        )
        assertEquals("WALK", body.getString("travelMode"))
        val origin = body.getJSONObject("origin").getJSONObject("location").getJSONObject("latLng")
        assertEquals(35.0, origin.getDouble("latitude"), 0.0)
        assertEquals(139.0, origin.getDouble("longitude"), 0.0)
        val destination =
            body.getJSONObject("destination").getJSONObject("location").getJSONObject("latLng")
        assertEquals(35.1, destination.getDouble("latitude"), 0.0)
        assertEquals(139.1, destination.getDouble("longitude"), 0.0)
    }

    @Test fun parsesRouteResponse() {
        // Encoded polyline from Google's documentation example:
        // (38.5, -120.2), (40.7, -120.95), (43.252, -126.453)
        val json = """
            {"routes": [{
              "distanceMeters": 12345,
              "duration": "3600s",
              "polyline": {"encodedPolyline": "_p~iF~ps|U_ulLnnqC_mqNvxq`@"}
            }]}
        """.trimIndent()
        val route = GoogleRoutesRouter.parseResponse(json)
        assertEquals(12345.0, route.distanceMeters, 0.0)
        assertEquals(3600.0, route.durationSeconds, 0.0)
        assertEquals(3, route.points.size)
        assertEquals(38.5, route.points[0].lat, 1e-9)
        assertEquals(-120.2, route.points[0].lon, 1e-9)
        assertEquals(40.7, route.points[1].lat, 1e-9)
        assertEquals(-120.95, route.points[1].lon, 1e-9)
        assertEquals(43.252, route.points[2].lat, 1e-9)
        assertEquals(-126.453, route.points[2].lon, 1e-9)
    }

    @Test fun requestBodyCarriesBicycleMode() {
        val body = JSONObject(
            GoogleRoutesRouter.buildRequestBody(
                GeoPoint(35.0, 139.0), GeoPoint(35.1, 139.1), "BICYCLE",
            ),
        )
        assertEquals("BICYCLE", body.getString("travelMode"))
    }

    @Test fun zeroLengthRouteOmitsDistanceAndDuration() {
        val route = GoogleRoutesRouter.parseResponse(
            """{"routes": [{"polyline": {"encodedPolyline": ""}}]}""",
        )
        assertEquals(0.0, route.distanceMeters, 0.0)
        assertEquals(0.0, route.durationSeconds, 0.0)
        assertTrue(route.points.isEmpty())
    }

    @Test fun httpErrorsTellUserWhatToDo() {
        assertTrue(GoogleRoutesRouter.httpErrorMessage(403).contains("API key"))
        assertTrue(GoogleRoutesRouter.httpErrorMessage(429).contains("quota"))
        assertTrue(GoogleRoutesRouter.httpErrorMessage(503).contains("temporarily"))
    }

    @Test fun emptyRoutesFails() {
        try {
            GoogleRoutesRouter.parseResponse("""{"routes": []}""")
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("no route"))
        }
    }

    @Test fun requestBodyCarriesOrderedIntermediates() {
        val body = JSONObject(
            GoogleRoutesRouter.buildRequestBody(
                GeoPoint(35.0, 139.0),
                GeoPoint(35.3, 139.3),
                "WALK",
                listOf(GeoPoint(35.1, 139.1), GeoPoint(35.2, 139.2)),
            ),
        )
        val stops = body.getJSONArray("intermediates")
        assertEquals(2, stops.length())
        val first = stops.getJSONObject(0)
            .getJSONObject("location").getJSONObject("latLng")
        assertEquals(35.1, first.getDouble("latitude"), 0.0)
        assertEquals(139.1, first.getDouble("longitude"), 0.0)
        val second = stops.getJSONObject(1)
            .getJSONObject("location").getJSONObject("latLng")
        assertEquals(35.2, second.getDouble("latitude"), 0.0)
        assertEquals(139.2, second.getDouble("longitude"), 0.0)
        // Destination stays the final stop, not an intermediate.
        val destination = body.getJSONObject("destination")
            .getJSONObject("location").getJSONObject("latLng")
        assertEquals(35.3, destination.getDouble("latitude"), 0.0)
    }

    @Test fun requestBodyOmitsIntermediatesWhenNone() {
        val body = JSONObject(
            GoogleRoutesRouter.buildRequestBody(
                GeoPoint(35.0, 139.0), GeoPoint(35.1, 139.1),
            ),
        )
        assertTrue(!body.has("intermediates"))
    }

    @Test fun requestBodyCarriesDriveModeForMotorbike() {
        val body = JSONObject(
            GoogleRoutesRouter.buildRequestBody(
                GeoPoint(35.0, 139.0), GeoPoint(35.1, 139.1), "DRIVE",
            ),
        )
        assertEquals("DRIVE", body.getString("travelMode"))
    }
}
