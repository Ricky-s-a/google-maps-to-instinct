package com.ricky.mapsinstinct

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

data class Route(val points: List<GeoPoint>, val distanceMeters: Double, val durationSeconds: Double)

/**
 * Walking route from the Google Routes API (Compute Routes).
 *
 * The API key is supplied by the caller from BuildConfig, which Gradle
 * fills from the gitignored android/secrets.properties. Never hard-code
 * or commit the key. Free tier is 10,000 requests/month, which is far
 * above personal use (one request per shared destination, no retries).
 */
class GoogleRoutesRouter(
    private val apiKey: String,
    private val endpoint: String = "https://routes.googleapis.com/directions/v2:computeRoutes",
) {
    /**
     * Blocking; call from a background thread. [intermediates] are
     * ordered multi-stop waypoints (issue #110) the route must pass
     * through; the result is still one route line to [to].
     */
    fun fetchRoute(
        from: GeoPoint,
        to: GeoPoint,
        travelMode: String = "WALK",
        intermediates: List<GeoPoint> = emptyList(),
    ): Route {
        check(apiKey.isNotBlank()) {
            "Google Routes API key is not set. Copy android/secrets.properties.example " +
                "to android/secrets.properties and fill in GOOGLE_ROUTES_API_KEY."
        }
        val conn = URL(endpoint).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 10_000
        conn.readTimeout = 15_000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("X-Goog-Api-Key", apiKey)
        conn.setRequestProperty(
            "X-Goog-FieldMask",
            "routes.distanceMeters,routes.duration,routes.polyline.encodedPolyline",
        )
        try {
            conn.outputStream.use {
                it.write(buildRequestBody(from, to, travelMode, intermediates).toByteArray())
            }
            val code = conn.responseCode
            if (code != 200) {
                // Do not surface the raw API error body: it does not tell
                // the user what to do next.
                error(httpErrorMessage(code))
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            return parseResponse(body)
        } catch (e: IOException) {
            throw IllegalStateException(
                "Network error while computing the route. " +
                    "Check the phone connection and share again.",
                e,
            )
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        fun buildRequestBody(
            from: GeoPoint,
            to: GeoPoint,
            travelMode: String = "WALK",
            intermediates: List<GeoPoint> = emptyList(),
        ): String {
            require(travelMode in setOf("WALK", "BICYCLE", "DRIVE")) {
                "Unsupported Routes travel mode: $travelMode"
            }
            require(intermediates.size <= DestinationExtractor.MAX_INTERMEDIATES) {
                "Too many intermediate stops: ${intermediates.size}"
            }
            fun waypoint(point: GeoPoint) = JSONObject().put(
                "location",
                JSONObject().put(
                    "latLng",
                    JSONObject()
                        .put("latitude", point.lat)
                        .put("longitude", point.lon),
                ),
            )
            val body = JSONObject()
                .put("origin", waypoint(from))
                .put("destination", waypoint(to))
            if (intermediates.isNotEmpty()) {
                // Ordered stops (issue #110): the Routes API keeps
                // this order (no waypoint optimization), so the
                // shared stop sequence is preserved.
                val stops = org.json.JSONArray()
                intermediates.forEach { stops.put(waypoint(it)) }
                body.put("intermediates", stops)
            }
            return body
                .put("travelMode", travelMode)
                .put("polylineQuality", "HIGH_QUALITY")
                .put("units", "METRIC")
                .toString()
        }

        fun parseResponse(json: String): Route {
            try {
                val routes = JSONObject(json).optJSONArray("routes")
                check(routes != null && routes.length() > 0) {
                    "Google Routes API returned no route for this destination"
                }
                val route = routes.getJSONObject(0)
                // distanceMeters/duration are omitted for a zero-length
                // route; treat that as already arrived instead of
                // leaking a JSON exception to the status line.
                val distanceMeters = route.optDouble("distanceMeters", 0.0)
                val duration = route.optString("duration", "0s")
                val encoded = route.optJSONObject("polyline")
                    ?.optString("encodedPolyline")
                    .orEmpty()
                check(encoded.isNotEmpty() || distanceMeters == 0.0) {
                    "Google Routes API returned a route without a path"
                }
                return Route(
                    points = if (encoded.isEmpty()) {
                        emptyList()
                    } else {
                        decodePolyline(encoded)
                    },
                    distanceMeters = distanceMeters,
                    durationSeconds = parseDurationSeconds(duration),
                )
            } catch (e: JSONException) {
                throw IllegalStateException(
                    "Google Routes API returned an unreadable response. Share again.",
                    e,
                )
            }
        }

        fun httpErrorMessage(code: Int): String = when (code) {
            400 -> "Google Routes API rejected the destination. " +
                "Share the place again from Google Maps."
            401, 403 -> "Google Routes API key was rejected. " +
                "Check the API key and its restrictions."
            429 -> "Google Routes API quota was exceeded. Wait and share again."
            in 500..599 -> "Google Routes API is temporarily unavailable. " +
                "Wait and share again."
            else -> "Google Routes API failed (HTTP $code). Share again."
        }

        /** Routes API durations look like "3600s" (possibly fractional). */
        fun parseDurationSeconds(duration: String): Double =
            duration.removeSuffix("s").toDouble()

        /** Decodes a Google encoded polyline into points. */
        fun decodePolyline(encoded: String): List<GeoPoint> {
            val points = mutableListOf<GeoPoint>()
            var index = 0
            var latE5 = 0
            var lonE5 = 0
            fun nextDelta(): Int {
                var result = 0
                var shift = 0
                while (true) {
                    check(index < encoded.length) { "Truncated encoded polyline" }
                    val byte = encoded[index++].code - 63
                    result = result or ((byte and 0x1f) shl shift)
                    shift += 5
                    if (byte < 0x20) break
                }
                return if (result and 1 != 0) (result shr 1).inv() else result shr 1
            }
            while (index < encoded.length) {
                latE5 += nextDelta()
                lonE5 += nextDelta()
                points.add(GeoPoint(lat = latE5 / 1e5, lon = lonE5 / 1e5))
            }
            return points
        }
    }
}
