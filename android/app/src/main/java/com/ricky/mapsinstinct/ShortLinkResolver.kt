package com.ricky.mapsinstinct

import java.net.URL

/**
 * Resolves a Google Maps short link (maps.app.goo.gl / goo.gl/maps) to a
 * destination coordinate by following its redirect chain.
 *
 * A short link can redirect more than once before reaching the final Maps
 * URL, so redirects are followed in a loop bounded by [MAX_REDIRECTS] (and
 * stopped early on a cycle). Relative `Location` values are resolved
 * against the current URL. If the final URL carries no coordinate — e.g. a
 * place-name query such as `?q=Tokyo+Station` — [resolveRoute] fails with
 * null; the caller can take the final URL from [resolveFinalUrl], extract
 * the destination name, and resolve it through a candidate search the
 * user confirms (issue #58). A name is never guessed into a coordinate.
 *
 * [fetchRedirect] returns the `Location` header for a URL, or null when the
 * response is not a redirect. It is injected so the chain logic can be unit
 * tested without network access.
 */
object ShortLinkResolver {

    const val MAX_REDIRECTS = 5

    fun resolve(startUrl: String, fetchRedirect: (String) -> String?): GeoPoint? =
        resolveRoute(startUrl, fetchRedirect)?.destination

    /** Like [resolve], keeping ordered multi-stop intermediates (#110). */
    fun resolveRoute(
        startUrl: String,
        fetchRedirect: (String) -> String?,
    ): SharedRoute? {
        var current = startUrl
        val visited = mutableSetOf<String>()
        var redirectsFollowed = 0
        while (true) {
            DestinationExtractor.extractRoute(current)?.let { return it }
            if (!visited.add(current)) return null
            if (redirectsFollowed >= MAX_REDIRECTS) return null
            val location = fetchRedirect(current) ?: return null
            current = runCatching { URL(URL(current), location).toString() }
                .getOrNull() ?: return null
            redirectsFollowed++
        }
    }

    /**
     * Follows the redirect chain to the final URL (the first URL
     * that does not redirect), bounded and cycle-checked like
     * [resolveRoute]. Returns null when the chain cycles or runs
     * past [MAX_REDIRECTS]. Unlike [resolveRoute] this does not
     * stop at an intermediate URL carrying a coordinate: the
     * final URL is what the share actually points at, and the
     * caller re-runs coordinate and name extraction on it.
     */
    fun resolveFinalUrl(
        startUrl: String,
        fetchRedirect: (String) -> String?,
    ): String? {
        var current = startUrl
        val visited = mutableSetOf<String>()
        var redirectsFollowed = 0
        while (true) {
            if (!visited.add(current)) return null
            val location = fetchRedirect(current) ?: return current
            if (redirectsFollowed >= MAX_REDIRECTS) return null
            current = runCatching { URL(URL(current), location).toString() }
                .getOrNull() ?: return null
            redirectsFollowed++
        }
    }
}
