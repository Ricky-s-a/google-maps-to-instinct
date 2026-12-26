package com.ricky.mapsinstinct

/**
 * Key-provisioning message for automatic rerouting (issues
 * #12, #119; ADR-0008).
 *
 * The watch calls the Google Routes API directly when it
 * detects an off-route excursion, so it needs an API key. The
 * key is a dedicated Routes-only key (separate from the
 * companion's own route/place-search key, with its own API
 * restriction and daily quota cap), supplied through
 * `GOOGLE_REROUTE_API_KEY` in the gitignored
 * android/secrets.properties and handed to the watch in this
 * dedicated phone-app message, bound to the route transfer id
 * it belongs to. Until distribution the owner runs a single
 * key (issue #146): when no dedicated key is configured the
 * companion main key is used instead, and separating the
 * keys is revisited before distributing the app. The watch
 * keeps it in memory only; it is
 * never part of the route payload, golden fixtures or debug
 * chunk files, and must never be logged.
 *
 * Wire format: `[4, 1, transferId, charCode...]`. Route
 * chunks use versions 1-3 as their first element, so an older
 * watch app rejects a type 4 message in its version check
 * and route reception is unaffected. Character codes reuse
 * the proven List<Int> companion transport; this is not
 * encryption, it only keeps the key out of string-typed logs
 * and fixtures.
 */
internal object RerouteKeyMessage {

    const val MESSAGE_TYPE = 4
    private const val SUBTYPE_SET = 1

    // Google API key charset and a generous length bound; the
    // watch enforces the same limits and rejects anything
    // else whole rather than truncating into a wrong key.
    private val KEY_PATTERN = Regex("[A-Za-z0-9_-]{10,128}")

    /** True when [key] is usable as a reroute key. */
    fun isUsable(key: String): Boolean = KEY_PATTERN.matches(key)

    /**
     * The key to provision: the dedicated reroute key when
     * configured, otherwise the companion main key (single-key
     * operation until distribution, issue #146). Blank or
     * whitespace-only values count as unset.
     */
    fun resolveKey(rerouteKey: String, mainKey: String): String =
        rerouteKey.trim().ifEmpty { mainKey.trim() }

    /**
     * The provisioning message for [transferId], or null when
     * no usable key is configured (rerouting then stays
     * disabled on the watch).
     */
    fun encode(transferId: Int, key: String): List<Int>? {
        if (transferId <= 0 || !isUsable(key)) return null
        return listOf(MESSAGE_TYPE, SUBTYPE_SET, transferId) +
            key.map { it.code }
    }
}
