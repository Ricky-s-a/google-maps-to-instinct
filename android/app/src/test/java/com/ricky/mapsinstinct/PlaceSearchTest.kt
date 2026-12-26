package com.ricky.mapsinstinct

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PlaceSearchTest {

    // Synthetic recorded-style fixture: invented names/addresses,
    // no real account or personal location data.
    private val fixture = """
        {"places": [
          {"displayName": {"text": "Example Station", "languageCode": "ja"},
           "formattedAddress": "1 Example Town, Tokyo",
           "location": {"latitude": 35.714167, "longitude": 139.777222}},
          {"displayName": {"text": "Example Station", "languageCode": "ja"},
           "formattedAddress": "9 Other Town, Osaka",
           "location": {"latitude": 34.702485, "longitude": 135.495951}},
          {"displayName": {"text": "No Location Shop"},
           "formattedAddress": "Nowhere"},
          {"formattedAddress": "No Name",
           "location": {"latitude": 35.0, "longitude": 139.0}}
        ]}
    """.trimIndent()

    @Test fun parsesCandidatesSkippingIncompletePlaces() {
        val candidates = GooglePlaceSearch.parseResponse(fixture)
        assertEquals(2, candidates.size)
        assertEquals("Example Station", candidates[0].name)
        assertEquals("1 Example Town, Tokyo", candidates[0].address)
        assertEquals(GeoPoint(35.714167, 139.777222), candidates[0].point)
        // Same name, different town: both stay as separate
        // candidates for the user to tell apart by address/distance.
        assertEquals("9 Other Town, Osaka", candidates[1].address)
    }

    @Test fun emptyPlacesParsesToEmpty() {
        assertEquals(emptyList<PlaceCandidate>(), GooglePlaceSearch.parseResponse("{}"))
        assertEquals(
            emptyList<PlaceCandidate>(),
            GooglePlaceSearch.parseResponse("""{"places": []}"""),
        )
    }

    @Test fun requestBodyCarriesQueryBiasAndLimit() {
        val body = JSONObject(
            GooglePlaceSearch.buildRequestBody(
                "  Example Station  ",
                GeoPoint(35.68, 139.76),
                languageCode = "ja",
            ),
        )
        assertEquals("Example Station", body.getString("textQuery"))
        assertEquals("ja", body.getString("languageCode"))
        assertEquals(10, body.getInt("maxResultCount"))
        val circle = body.getJSONObject("locationBias").getJSONObject("circle")
        val center = circle.getJSONObject("center")
        assertEquals(35.68, center.getDouble("latitude"), 0.0)
        assertEquals(139.76, center.getDouble("longitude"), 0.0)
        assertEquals(50_000.0, circle.getDouble("radius"), 0.0)
    }

    @Test fun requestBodyOmitsBiasWhenUnknown() {
        val body = JSONObject(
            GooglePlaceSearch.buildRequestBody("Example", null, "en"),
        )
        assertTrue(!body.has("locationBias"))
    }

    @Test fun missingApiKeyFailsWithSetupHint() {
        try {
            GooglePlaceSearch(apiKey = "").search("Example Station")
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("secrets.properties"))
        }
    }

    @Test fun httpErrorsTellUserWhatToDo() {
        assertTrue(GooglePlaceSearch.httpErrorMessage(403).contains("Places API"))
        assertTrue(GooglePlaceSearch.httpErrorMessage(429).contains("quota"))
        assertTrue(GooglePlaceSearch.httpErrorMessage(503).contains("temporarily"))
    }

    @Test fun confirmationTextShowsNameAddressDistanceAndCoordinates() {
        val candidate = PlaceCandidate(
            "Example Station",
            "1 Example Town, Tokyo",
            GeoPoint(35.714167, 139.777222),
        )
        val text = candidate.confirmationText(GeoPoint(35.681236, 139.767125))
        assertTrue(text.contains("Example Station"))
        assertTrue(text.contains("1 Example Town, Tokyo"))
        assertTrue(text.contains("km away"))
        assertTrue(text.contains("35.714167, 139.777222"))
        // Without a known location the distance line is omitted,
        // never invented.
        assertTrue(!candidate.confirmationText(null).contains("away"))
    }

    @Test fun formatDistanceScales() {
        assertEquals("250 m", PlaceCandidate.formatDistance(250.0))
        assertEquals("1.5 km", PlaceCandidate.formatDistance(1_500.0))
        assertEquals("42 km", PlaceCandidate.formatDistance(42_000.0))
    }
}
