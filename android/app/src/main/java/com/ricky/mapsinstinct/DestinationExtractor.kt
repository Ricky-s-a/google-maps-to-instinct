package com.ricky.mapsinstinct

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * A shared route: the final [destination] plus any ordered
 * [intermediates] (multi-stop waypoints, issue #110) the route must
 * pass through, in share order. The origin is deliberately absent:
 * routing always starts from the phone's current location.
 */
data class SharedRoute(
    val destination: GeoPoint,
    val intermediates: List<GeoPoint> = emptyList(),
)

/**
 * Extracts a destination coordinate (and, for multi-stop directions
 * shares, the ordered intermediate stops) from text shared by
 * Google Maps.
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
 *  - directions: `/maps/dir/<origin>/<stop>.../<destination>` segments
 *    (an empty first segment means the origin was omitted, so every
 *    following segment is a stop), or explicit `destination=` / `daddr=`
 *    coordinate query parameters with optional `waypoints=` coordinates
 *    or a legacy `daddr=<stop>+to:<destination>` chain
 *  - search: coordinate search segment or `query=` / `q=` coordinate
 *  - place: coordinate place segment or the `!3d...!4d...` place data
 *  - generic Maps URL: `query=` / `q=` coordinate, or a bare viewport URL
 *  - one bare coordinate pair in text without a Maps URL
 *
 * Multi-stop shares (issue #110) keep the stop order. Every stop and
 * the destination must be an exact coordinate: a name-only or
 * ambiguous stop fails the whole extraction instead of silently
 * dropping the stop or guessing its location (name resolution with
 * user confirmation is issue #58). The watch receives the result as
 * one route line through the stops; no separate waypoint markers or
 * arrival detection are added to the wire protocol.
 *
 * Short links (maps.app.goo.gl / goo.gl/maps) contain no coordinate; the
 * caller must resolve the redirect first (see [findShortLink]) and re-run
 * extraction on the resolved URL. Place names and addresses are never
 * turned into coordinates here: [extractNameQuery] only extracts the
 * single destination name/address string (issue #58), and the caller
 * resolves it through a candidate search the user confirms before
 * anything is routed or sent.
 */
object DestinationExtractor {

    /** Google Routes API accepts at most 25 intermediate waypoints. */
    const val MAX_INTERMEDIATES = 25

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

    /** Destination only; null when the share is ambiguous or name-only. */
    fun extract(sharedText: String): GeoPoint? = extractRoute(sharedText)?.destination

    /** Destination plus ordered intermediate stops (issue #110). */
    fun extractRoute(sharedText: String): SharedRoute? {
        val text = sharedText.trim()
        val urls = urlPattern.findAll(text)
            .map { it.value.trimEnd('.', ',', ')', ']', '」', '）') }
            .toList()

        if (urls.size > 1) {
            // Repeated copies of the same route are harmless; two
            // different routes in one share are ambiguous.
            val extracted = urls.map { extractRouteFromUrl(it) }
            if (extracted.any { it == null } &&
                urls.any { !shortLinkPattern.matches(it) }
            ) {
                return null
            }
            return extracted.filterNotNull().distinct().singleOrNull()
        }

        if (urls.size == 1) {
            extractRouteFromUrl(urls.single())?.let { return it }
            // A coordinate written next to a short link can be the pin the
            // link points at. Do not use surrounding text to override an
            // ambiguous directions/search/place URL, though: that text may
            // contain the origin instead.
            return if (shortLinkPattern.matches(urls.single())) {
                extractStandaloneCoordinate(text.replace(urls.single(), " "))
                    ?.let { SharedRoute(it) }
            } else {
                null
            }
        }

        return extractStandaloneCoordinate(text)?.let { SharedRoute(it) }
    }

    fun findShortLink(sharedText: String): String? =
        shortLinkPattern.find(sharedText)?.value?.trimEnd('.', ',', ')')

    /** Longest name/address query accepted for candidate search. */
    const val MAX_NAME_QUERY_CHARS = 200

    // Full/short plus code over its own alphabet; a plain
    // word+word place name must not match this.
    private val plusCodePattern = Regex(
        """[23456789CFGHJMPQRVWX]{4,8}\+[23456789CFGHJMPQRVWX]{2,3}""",
    )

    /**
     * The single destination name/address in a name-only share
     * (issue #58), or null when there is none or it is ambiguous.
     *
     * This is only the search string for a candidate lookup; it is
     * never a coordinate and must not be routed to without the
     * user confirming a resolved candidate (name, address,
     * distance, coordinates). Supported shapes mirror the
     * coordinate extractor: a place/search segment, `query=` /
     * `q=`, a single directions destination, `destination=` /
     * `daddr=`, or bare shared text with no URL (a station, shop
     * or address shared on its own). Text around a URL is not
     * guessed from: it may name the origin instead. A multi-stop
     * share with any name-only stop returns null (each stop must
     * still be shared as a coordinate pin), as do waypoint
     * parameters, an origin-only URL, a bare viewport (that is a
     * coordinate share), and a short link (resolve it first, then
     * re-run this on the final URL).
     */
    fun extractNameQuery(sharedText: String): String? {
        val text = sharedText.trim()
        if (text.isEmpty()) return null
        val urls = urlPattern.findAll(text)
            .map { it.value.trimEnd('.', ',', ')', ']', '」', '）') }
            .toList()
        if (urls.size > 1) {
            // Repeated copies of the same name are harmless; two
            // different destinations (or a short link mixed in,
            // whose target is still unknown) are ambiguous.
            if (urls.any { shortLinkPattern.matches(it) }) return null
            val queries = urls.map { extractNameQueryFromUrl(it) }
            if (queries.any { it == null }) return null
            return queries.filterNotNull().distinct().singleOrNull()
        }
        if (urls.size == 1) return extractNameQueryFromUrl(urls.single())
        // Bare text: the whole share is the query. A coordinate
        // pair in it is a coordinate share (or an ambiguous pair),
        // never a name to search for.
        if (barePattern.containsMatchIn(text)) return null
        return normalizeNameQuery(text)
    }

    private fun extractNameQueryFromUrl(url: String): String? {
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

        val explicitDestination = listOfNotNull(query["destination"], query["daddr"])
            .flatten()
            .takeIf { it.isNotEmpty() }
        if (explicitDestination != null) {
            // Waypoints or a stop chain would need every stop
            // confirmed; that stays fail-closed for now.
            if (!query["waypoints"].isNullOrEmpty() ||
                !query["waypoint_place_ids"].isNullOrEmpty()
            ) {
                return null
            }
            val values = explicitDestination.distinct()
            if (values.size != 1) return null
            val chain = values.single().split("+to:")
            if (chain.size != 1) return null
            return normalizeNameQuery(chain.single())
        }
        if (!query["waypoints"].isNullOrEmpty() ||
            !query["waypoint_place_ids"].isNullOrEmpty()
        ) {
            return null
        }

        val mode = if (mapsIndex >= 0) segments.getOrNull(mapsIndex + 1) else null
        val afterMode = if (mapsIndex >= 0) segments.drop(mapsIndex + 2) else emptyList()
        return when {
            mode == "dir" -> {
                val places = afterMode
                    .takeWhile { !it.startsWith("@") && !it.startsWith("data=") }
                if (places.isEmpty()) return null
                val stops = when {
                    places.first().isEmpty() -> places.drop(1)
                    places.size == 1 -> places
                    else -> places.drop(1)
                }
                // Only a single destination name is confirmable
                // here; named intermediates stay fail-closed.
                if (stops.size != 1) null else normalizeNameQuery(stops.single())
            }
            mode == "search" -> {
                val searchTerm = (query["query"] ?: query["q"])?.firstOrNull()
                if (searchTerm != null) {
                    normalizeNameQuery(searchTerm)
                } else {
                    afterMode.firstOrNull { it.isNotEmpty() }
                        ?.let { normalizeNameQuery(it) }
                }
            }
            mode == "place" -> afterMode.firstOrNull { it.isNotEmpty() }
                ?.let { normalizeNameQuery(it) }
            else -> (query["query"] ?: query["q"])?.firstOrNull()
                ?.let { normalizeNameQuery(it) }
        }
    }

    /**
     * Cleans one already-decoded name/address string into a
     * search query, or null when it cannot be one: empty, a
     * viewport/data segment, an exact coordinate (that share
     * needs no name resolution), a URL, over-long, or without
     * any letter or digit. `+` becomes a space (Google encodes
     * place-name spaces that way), except in a plus code, whose
     * `+` is part of the code; the confirmation step is what
     * makes either reading safe.
     */
    private fun normalizeNameQuery(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_NAME_QUERY_CHARS) {
            return null
        }
        if (trimmed.startsWith("@") || trimmed.startsWith("data=") ||
            trimmed.contains("://") ||
            coordinatePattern.matches(trimmed)
        ) {
            return null
        }
        val spaced = if (plusCodePattern.matches(trimmed)) {
            trimmed
        } else {
            trimmed.replace('+', ' ')
        }
        val collapsed = spaced.replace(Regex("""\s+"""), " ").trim()
        if (collapsed.isEmpty() ||
            collapsed.none { it.isLetterOrDigit() } ||
            collapsed.any { it.isISOControl() }
        ) {
            return null
        }
        return collapsed
    }

    private fun extractRouteFromUrl(url: String): SharedRoute? {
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
            return extractExplicitRoute(explicitDestination, query)
        }
        // Waypoints without an explicit destination cannot be attached
        // to a path destination unambiguously; fail closed.
        if (!query["waypoints"].isNullOrEmpty() ||
            !query["waypoint_place_ids"].isNullOrEmpty()
        ) {
            return null
        }

        val mode = if (mapsIndex >= 0) segments.getOrNull(mapsIndex + 1) else null
        val afterMode = if (mapsIndex >= 0) segments.drop(mapsIndex + 2) else emptyList()

        val destination = when {
            mode == "dir" -> return extractDirectionsRoute(afterMode)
            mode == "search" -> extractSearchDestination(afterMode, query)
            mode == "place" -> extractPlaceDestination(afterMode)
            else -> extractGenericDestination(mode, query)
        }
        return destination?.let { SharedRoute(it) }
    }

    /**
     * `destination=` / `daddr=` plus optional `waypoints=a|b|c`
     * (Google Maps URLs API) or a legacy `daddr=<stop>+to:<dest>`
     * chain. Both stop encodings at once would make the order
     * ambiguous, and place-id-only waypoints carry no coordinate, so
     * either fails closed.
     */
    private fun extractExplicitRoute(
        explicitDestination: List<String>,
        query: Map<String, List<String>>,
    ): SharedRoute? {
        if (!query["waypoint_place_ids"].isNullOrEmpty()) return null
        val waypointValues = query["waypoints"].orEmpty()
            .flatMap { it.split('|') }
            .filter { it.isNotEmpty() }

        // A single daddr value may carry the whole stop chain.
        val chains = explicitDestination.map { value ->
            value.split("+to:").map { it.trim() }
        }
        if (chains.any { chain -> chain.any { it.isEmpty() } }) return null
        if (waypointValues.isNotEmpty() && chains.any { it.size > 1 }) return null

        val routes = chains.map { chain ->
            val stops = waypointValues + chain
            val points = stops.map { exactCoordinate(it) }
            if (points.any { it == null }) return null
            val resolved = points.filterNotNull()
            SharedRoute(
                destination = resolved.last(),
                intermediates = resolved.dropLast(1),
            )
        }.distinct()
        val route = routes.singleOrNull() ?: return null
        return route.takeIf { it.intermediates.size <= MAX_INTERMEDIATES }
    }

    private fun extractDirectionsRoute(segmentsAfterDir: List<String>): SharedRoute? {
        val places = segmentsAfterDir
            .takeWhile { !it.startsWith("@") && !it.startsWith("data=") }
        if (places.isEmpty()) return null
        // Segment layout: <origin>/<stop>.../<destination>, where an
        // empty first segment means the origin was omitted and every
        // following segment is a stop. A single segment is the
        // destination alone. The origin segment itself is ignored
        // (routing starts from the current location), so it may be a
        // name; every stop and the destination must be an exact
        // coordinate, in order, or the whole share fails instead of
        // dropping or guessing a stop.
        val stops = when {
            places.first().isEmpty() -> places.drop(1)
            places.size == 1 -> places
            else -> places.drop(1)
        }
        if (stops.isEmpty() || stops.any { it.isEmpty() }) return null
        val points = stops.map { exactCoordinate(it) }
        if (points.any { it == null }) return null
        val resolved = points.filterNotNull()
        val intermediates = resolved.dropLast(1)
        if (intermediates.size > MAX_INTERMEDIATES) return null
        return SharedRoute(destination = resolved.last(), intermediates = intermediates)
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
