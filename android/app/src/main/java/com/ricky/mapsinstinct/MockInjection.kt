package com.ricky.mapsinstinct

/**
 * Debug-only mock injection for simulator E2E tests (issue #100).
 *
 * The values come from intent extras parsed by the debug source
 * set's DebugMockSeam; the release source set provides a stub
 * that always returns null, so no mock code, extra keys or file
 * sender exist in a release build (CI scans the release dex for
 * them). This type itself is the only mock-related code in main,
 * and [MainActivity] only branches on it when a debug build
 * supplied one.
 *
 * Every field is optional: a partial injection (for example only
 * [MockTransport.TETHERED], keeping the real location and Routes
 * call) is a supported way to drive the watch simulator from a
 * PC emulator once KVM access is available.
 */
internal enum class MockTransport {
    /** Write the generated chunks to a file for simulator replay. */
    FILE,

    /** Send via IQConnectType.TETHERED to the watch simulator. */
    TETHERED,
}

internal data class MockInjection(
    /** Injected current location; bypasses the permission flow. */
    val origin: GeoPoint? = null,
    /** Recorded Routes API response body, parsed by the real parser. */
    val routesResponseJson: String? = null,
    /**
     * Recorded Routes responses per travel mode ("BICYCLE" /
     * "DRIVE"), so the place confirmation segment switch (#150)
     * can be driven with a different route per mode. Modes not
     * present fall back to [routesResponseJson].
     */
    val routesResponseJsonByMode: Map<String, String> = emptyMap(),
    /** Recorded Overpass response body, parsed by the real parser. */
    val overpassResponseJson: String? = null,
    /** Recorded Places search response body, parsed by the real parser. */
    val placesResponseJson: String? = null,
    val transport: MockTransport = MockTransport.FILE,
) {
    /** Recorded Routes body for [travelMode], if any was injected. */
    fun routesJsonFor(travelMode: String): String? =
        routesResponseJsonByMode[travelMode] ?: routesResponseJson
}
