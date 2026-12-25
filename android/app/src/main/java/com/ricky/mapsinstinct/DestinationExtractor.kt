package com.ricky.mapsinstinct

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Extracts a destination coordinate from text shared by Google Maps.
 *
 * The extractor is deliberately fail-closed: a coordinate is returned only
 * when its position in the URL identifies it as the destination. In
 * particular, the `@latitude,longitude` map viewport is never used as a
 * fallback for directions, search, or place URLs, because the viewport can
 * be panned away from the destination (or centred between origin and
 * destination). A bare `/maps/@latitude,longitude,...` URL is the one
 * exception: there the shared map centre itself is the only location in
 * the URL.
 *
 * Supported shapes:
 *  - directions: last `/maps/dir/.../<destination>` segment, or an explicit
 *    `destination=` / `daddr=` coordinate query parameter
 *  - search: coordinate search segment or `query=` / `q=` coordinate
 *  - place: coordinate place segment or the `!3d...!4d...` place data
 *  - generic Maps URL: `query=` / `q=` coordinate, or a bare viewport URL
 *  - one bare coordinate pair in text without a Maps URL
 *
 * Short links (maps.app.goo.gl / goo.gl/maps) contain no coordinate; the
 * caller must resolve the redirect first (see [findShortLink]) and re-run
 * extraction on the resolved URL. Place names and addresses are not guessed
 * here; resolving those needs a separate, confirmed lookup.
 */
object DestinationExtractor {

    private val urlPattern = Regex("""https?://\S+""")
    private val coordinatePattern =
        Regex("""\s*(-?\d{1,3}(?:\.\d+)?)\s*,\s*(-?\d{1,3}(?:\.\d+)?)\s*""")
    private val barePattern =
        Regex("""(?<![\d.-])(-?\d{1,3}\.\d{3,})\s*,\s*(-?\d{1,3}\.\d{3,})(?![\d.])""")
    private val dataPattern = Regex("""!3d(-?\d{1,3}(?:\.\d+)?)!4d(-?\d{1,3}(?:\.\d+)?)""")
    private val viewportPattern =
        Regex("""@(-?\d{1,3}(?:\.\d+)?),(-?\d{1,3}(?:\.\d+)?)(?:,|/|$)""")
    private val shortLinkPattern = Regex("""https?://(?:maps\.app\.goo\.gl|goo\.gl/maps)/\S+""")
    private val googleHostPattern = Regex("""(?:www\.|maps\.)?google\.[a-z]+(?:\.[a-z]+)?""")

    fun extract(sharedText: String): GeoPoint? {
        val text = sharedText.trim()
        val urls = urlPattern.findAll(text)
            .map { it.value.trimEnd('.', ',', ')', ']', '」', '）') }
            .toList()

        if (urls.size > 1) {
            // Repeated copies of the same destination are harmless; two
            // different destinations in one share are ambiguous.
            val extracted = urls.map { extractFromUrl(it) }
            if (extracted.any { it == null } &&
                urls.any { !shortLinkPattern.matches(it) }
            ) {
                return null
            }
            return extracted.filterNotNull().distinct().singleOrNull()
        }

        if (urls.size == 1) {
            extractFromUrl(urls.single())?.let { return it }
            // A coordinate written next to a short link can be the pin the
            // link points at. Do not use surrounding text to override an
            // ambiguous directions/search/place URL, though: that text may
            // contain the origin instead.
            return if (shortLinkPattern.matches(urls.single())) {
                extractStandaloneCoordinate(text.replace(urls.single(), " "))
            } else {
                null
            }
        }

        return extractStandaloneCoordinate(text)
    }

    fun findShortLink(sharedText: String): String? =
        shortLinkPattern.find(sharedText)?.value?.trimEnd('.', ',', ')')

    private fun extractFromUrl(url: String): GeoPoint? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val host = uri.host?.lowercase() ?: return null
        if (host == "maps.app.goo.gl" || host == "goo.gl") return null
        if (!googleHostPattern.matches(host)) return null

        val segments = (uri.rawPath ?: "")
            .split('/')
            .map { decode(it) }
        val mapsIndex = segments.indexOf("maps")
        if (mapsIndex < 0 && !host.startsWith("maps.")) return null

        val query = parseQuery(uri.rawQuery)

        // An explicit destination parameter is authoritative in every URL
        // shape. If it contains a name/address or an invalid coordinate,
        // fail instead of falling back to origin/viewport coordinates.
        val explicitDestination = listOfNotNull(query["destination"], query["daddr"])
            .flatten()
            .takeIf { it.isNotEmpty() }
        if (explicitDestination != null) {
            val destinations = explicitDestination.mapNotNull { exactCoordinate(it) }.distinct()
            return if (explicitDestination.all { coordinatePattern.matches(it) }) {
                destinations.singleOrNull()
            } else {
                null
            }
        }

        val mode = if (mapsIndex >= 0) segments.getOrNull(mapsIndex + 1) else null
        val afterMode = if (mapsIndex >= 0) segments.drop(mapsIndex + 2) else emptyList()

        return when {
            mode == "dir" -> extractDirectionsDestination(afterMode)
            mode == "search" -> extractSearchDestination(afterMode, query)
            mode == "place" -> extractPlaceDestination(afterMode)
            else -> extractGenericDestination(mode, query)
        }
    }

    private fun extractDirectionsDestination(segmentsAfterDir: List<String>): GeoPoint? {
        val places = segmentsAfterDir
            .takeWhile { !it.startsWith("@") && !it.startsWith("data=") }
            .filter { it.isNotEmpty() }
        val destination = places.lastOrNull() ?: return null
        // Only the last place can be the destination. If it is a name or
        // address, do not substitute an earlier origin coordinate, the
        // viewport, or coordinates buried in the data segment.
        return exactCoordinate(destination)
    }

    private fun extractSearchDestination(
        segmentsAfterSearch: List<String>,
        query: Map<String, List<String>>,
    ): GeoPoint? {
        val searchTerm = (query["query"] ?: query["q"])?.firstOrNull()
        if (searchTerm != null) return exactCoordinate(searchTerm)

        val segment = segmentsAfterSearch.firstOrNull { it.isNotEmpty() }
            ?.takeUnless { it.startsWith("@") || it.startsWith("data=") }
            ?: return null
        return exactCoordinate(segment)
    }

    private fun extractPlaceDestination(segmentsAfterPlace: List<String>): GeoPoint? {
        val place = segmentsAfterPlace.firstOrNull { it.isNotEmpty() } ?: return null
        if (coordinatePattern.matches(place)) return exactCoordinate(place)

        val dataSegment = segmentsAfterPlace.firstOrNull { it.startsWith("data=") }
            ?: return null
        val destinations = dataPattern.findAll(dataSegment)
            .mapNotNull { pointOrNull(it) }
            .distinct()
            .toList()
        // A place URL should identify one place. Multiple distinct data
        // coordinates are ambiguous, and the viewport is not a fallback.
        return destinations.singleOrNull()
    }

    private fun extractGenericDestination(
        mode: String?,
        query: Map<String, List<String>>,
    ): GeoPoint? {
        val searchTerm = (query["query"] ?: query["q"])?.firstOrNull()
        if (searchTerm != null) return exactCoordinate(searchTerm)

        if (mode != null && mode.startsWith("@")) {
            return viewportPattern.find(mode)?.let { pointOrNull(it) }
        }
        return null
    }

    private fun extractStandaloneCoordinate(text: String): GeoPoint? {
        val destinations = barePattern.findAll(text)
            .mapNotNull { pointOrNull(it) }
            .distinct()
            .toList()
        return destinations.singleOrNull()
    }

    private fun parseQuery(rawQuery: String?): Map<String, List<String>> {
        if (rawQuery.isNullOrEmpty()) return emptyMap()
        return rawQuery.split('&')
            .filter { it.isNotEmpty() }
            .groupBy(
                keySelector = { decode(it.substringBefore('=')) },
                valueTransform = { decode(it.substringAfter('=', "")) },
            )
    }

    private fun exactCoordinate(value: String): GeoPoint? {
        val match = coordinatePattern.matchEntire(value) ?: return null
        return pointOrNull(match)
    }

    private fun pointOrNull(match: MatchResult): GeoPoint? {
        val lat = match.groupValues[1].toDoubleOrNull() ?: return null
        val lon = match.groupValues[2].toDoubleOrNull() ?: return null
        return runCatching { GeoPoint(lat, lon) }.getOrNull()
    }

    private fun decode(value: String): String =
        runCatching {
            URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8.name())
        }.getOrDefault(value)
}
