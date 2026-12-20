package com.ricky.mapsinstinct

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class Route(val points: List<GeoPoint>, val distanceMeters: Double, val durationSeconds: Double)

/**
 * Walking route from the OSRM public server (free, no key).
 * Personal-use frequency only; do not hammer the public endpoint.
 */
class OsrmRouter(
    private val baseUrl: String = "https://router.project-osrm.org",
    private val profile: String = "foot",
) {
    fun buildUrl(from: GeoPoint, to: GeoPoint): String =
        "$baseUrl/route/v1/$profile/${from.lon},${from.lat};${to.lon},${to.lat}" +
            "?overview=full&geometries=geojson&steps=false"

    /** Blocking; call from a background thread. */
    fun fetchRoute(from: GeoPoint, to: GeoPoint): Route {
        val conn = URL(buildUrl(from, to)).openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 15_000
        conn.setRequestProperty("User-Agent", "google-maps-to-instinct/0.1")
        try {
            check(conn.responseCode == 200) { "OSRM HTTP ${conn.responseCode}" }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            return parseResponse(body)
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        fun parseResponse(json: String): Route {
            val root = JSONObject(json)
            check(root.optString("code") == "Ok") { "OSRM code=${root.optString("code")}" }
            val route = root.getJSONArray("routes").getJSONObject(0)
            val coords = route.getJSONObject("geometry").getJSONArray("coordinates")
            val points = (0 until coords.length()).map { i ->
                val pair = coords.getJSONArray(i)
                GeoPoint(lat = pair.getDouble(1), lon = pair.getDouble(0))
            }
            return Route(points, route.getDouble("distance"), route.getDouble("duration"))
        }
    }
}
