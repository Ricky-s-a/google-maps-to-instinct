package com.ricky.mapsinstinct

import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Extracts a destination coordinate from text shared by Google Maps.
 *
 * Supported shapes (in priority order):
 *  - "...!3d35.6812!4d139.7671..."           (place data segment)
 *  - "...?q=35.6812,139.7671" / "?api=1&query=35.6812%2C139.7671"
 *  - ".../@35.6812,139.7671,17z..."          (map viewport)
 *  - "35.6812, 139.7671"                      (bare coordinate pair)
 * Short links (maps.app.goo.gl / goo.gl/maps) contain no coordinate; the caller
 * must resolve the redirect first (see [findShortLink]) and re-run extraction
 * on the resolved URL.
 */
object DestinationExtractor {

    private val atPattern = Regex("""@(-?\d{1,3}\.\d+),(-?\d{1,3}\.\d+)""")
    private val dataPattern = Regex("""!3d(-?\d{1,3}\.\d+)!4d(-?\d{1,3}\.\d+)""")
    private val queryPattern = Regex("""[?&](?:q|query|destination|daddr)=([^&\s]+)""")
    private val barePattern = Regex("""(-?\d{1,3}\.\d{4,})\s*,\s*(-?\d{1,3}\.\d{4,})""")
    private val shortLinkPattern = Regex("""https?://(?:maps\.app\.goo\.gl|goo\.gl/maps)/\S+""")

    fun extract(sharedText: String): GeoPoint? {
        val text = sharedText.trim()
        dataPattern.find(text)?.let { return pointOrNull(it) }
        queryPattern.findAll(text).forEach { match ->
            val decoded = runCatching {
                URLDecoder.decode(match.groupValues[1], StandardCharsets.UTF_8.name())
            }.getOrDefault(match.groupValues[1])
            barePattern.find(decoded)?.let { return pointOrNull(it) }
        }
        atPattern.find(text)?.let { return pointOrNull(it) }
        barePattern.find(text)?.let { return pointOrNull(it) }
        return null
    }

    fun findShortLink(sharedText: String): String? =
        shortLinkPattern.find(sharedText)?.value?.trimEnd('.', ',', ')')

    private fun pointOrNull(match: MatchResult): GeoPoint? {
        val lat = match.groupValues[1].toDoubleOrNull() ?: return null
        val lon = match.groupValues[2].toDoubleOrNull() ?: return null
        return runCatching { GeoPoint(lat, lon) }.getOrNull()
    }
}
