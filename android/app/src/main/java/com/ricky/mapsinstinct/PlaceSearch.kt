package com.ricky.mapsinstinct

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/** One place-search candidate the user confirms before sending (#105). */
data class PlaceCandidate(
    val name: String,
    val address: String,
    val point: GeoPoint,
) {
    /**
     * Confirmation label: name, address and (when the current
     * location is known) straight-line distance, so a same-named
     * place in another town is recognisable before anything is sent.
     */
    fun confirmationText(from: GeoPoint?): String {
        val lines = mutableListOf(name)
        if (address.isNotBlank()) lines.add(address)
        if (from != null) {
            lines.add("${formatDistance(from.distanceMetersTo(point))} away")
        }
        lines.add(
            String.format(
                Locale.US, "%.6f, %.6f", point.lat, point.lon,
            ),
        )
        return lines.joinToString("\n")
    }

    companion object {
        fun formatDistance(meters: Double): String = when {
            meters < 1_000.0 -> "${meters.toInt()} m"
            meters < 10_000.0 ->
                String.format(Locale.US, "%.1f km", meters / 1_000.0)
            else -> "${(meters / 1_000.0).toInt()} km"
        }
    }
}

/**
 * In-app place search via the Google Places API (New) Text Search
 * (issue #105), the in-app entry point next to Google Maps sharing.
 *
 * The same user-owned API key as routing is used (BuildConfig, from
 * the gitignored secrets file; never hard-code it). The key's Cloud
 * project must have Places API (New) enabled and the key
 * restriction must allow it, otherwise the search fails with a
 * setup hint instead of guessing. Results are shown as candidates
 * for explicit confirmation and are not persisted anywhere.
 *
 * Only the fields the confirmation UI needs are requested
 * (display name, formatted address, location), which also keeps
 * the billed SKU as low as this use allows.
 */
class GooglePlaceSearch(
    private val apiKey: String,
    private val endpoint: String =
        "https://places.googleapis.com/v1/places:searchText",
) {
    /** Blocking; call from a background thread. */
    fun search(query: String, bias: GeoPoint? = null): List<PlaceCandidate> {
        check(apiKey.isNotBlank()) {
            "Google API key is not set. Copy " +
                "android/secrets.properties.example to " +
                "android/secrets.properties and fill in " +
                "GOOGLE_ROUTES_API_KEY."
        }
        require(query.isNotBlank()) { "Search query is empty" }
        val conn = URL(endpoint).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 10_000
        conn.readTimeout = 15_000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("X-Goog-Api-Key", apiKey)
        conn.setRequestProperty("X-Goog-FieldMask", FIELD_MASK)
        try {
            conn.outputStream.use {
                it.write(buildRequestBody(query, bias).toByteArray())
            }
            val code = conn.responseCode
            if (code != 200) {
                error(httpErrorMessage(code))
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            return parseResponse(body)
        } catch (e: IOException) {
            throw IllegalStateException(
                "Network error while searching places. " +
                    "Check the phone connection and search again.",
                e,
            )
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        const val FIELD_MASK =
            "places.displayName,places.formattedAddress,places.location"
        const val MAX_CANDIDATES = 10

        /** Search bias radius around the current location, metres. */
        const val BIAS_RADIUS_METERS = 50_000.0

        fun buildRequestBody(
            query: String,
            bias: GeoPoint? = null,
            languageCode: String = Locale.getDefault().language,
        ): String {
            val body = JSONObject()
                .put("textQuery", query.trim())
                .put("maxResultCount", MAX_CANDIDATES)
            if (languageCode.isNotBlank()) {
                body.put("languageCode", languageCode)
            }
            if (bias != null) {
                // Bias, not restriction: an explicitly named far-away
                // place must still be findable, it just ranks below
                // nearby same-named candidates.
                body.put(
                    "locationBias",
                    JSONObject().put(
                        "circle",
                        JSONObject()
                            .put(
                                "center",
                                JSONObject()
                                    .put("latitude", bias.lat)
                                    .put("longitude", bias.lon),
                            )
                            .put("radius", BIAS_RADIUS_METERS),
                    ),
                )
            }
            return body.toString()
        }

        fun parseResponse(json: String): List<PlaceCandidate> {
            try {
                val places = JSONObject(json).optJSONArray("places")
                    ?: return emptyList()
                val candidates = mutableListOf<PlaceCandidate>()
                for (i in 0 until places.length()) {
                    val place = places.optJSONObject(i) ?: continue
                    val name = place.optJSONObject("displayName")
                        ?.optString("text").orEmpty()
                    val location = place.optJSONObject("location")
                        ?: continue
                    if (name.isBlank() ||
                        !location.has("latitude") ||
                        !location.has("longitude")
                    ) {
                        continue
                    }
                    val point = runCatching {
                        GeoPoint(
                            location.getDouble("latitude"),
                            location.getDouble("longitude"),
                        )
                    }.getOrNull() ?: continue
                    candidates.add(
                        PlaceCandidate(
                            name = name,
                            address = place.optString("formattedAddress"),
                            point = point,
                        ),
                    )
                }
                return candidates.distinct().take(MAX_CANDIDATES)
            } catch (e: JSONException) {
                throw IllegalStateException(
                    "Place search returned an unreadable response. " +
                        "Search again.",
                    e,
                )
            }
        }

        fun httpErrorMessage(code: Int): String = when (code) {
            400 -> "Place search rejected the query. " +
                "Try a station, shop or address name."
            401, 403 -> "Place search was rejected. Enable Places " +
                "API (New) for the API key and allow it in the key " +
                "restrictions."
            429 -> "Place search quota was exceeded. Wait and search again."
            in 500..599 -> "Place search is temporarily unavailable. " +
                "Wait and search again."
            else -> "Place search failed (HTTP $code). Search again."
        }
    }
}
