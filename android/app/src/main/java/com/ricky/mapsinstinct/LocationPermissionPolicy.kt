package com.ricky.mapsinstinct

/** Location precision currently granted to the app. */
enum class LocationPermissionState {
    /** Precise location is available; routing can proceed. */
    PRECISE,

    /**
     * Only approximate location is available. That is too imprecise to use
     * as a walking-route origin, so routing must not silently proceed.
     */
    APPROXIMATE,

    /** No location permission is available. */
    DENIED,
}

/**
 * Pure permission-result logic, separated from [MainActivity] so the
 * precise / approximate / denied distinction can be unit tested.
 *
 * Android requires ACCESS_FINE_LOCATION and ACCESS_COARSE_LOCATION to be
 * requested together; requesting fine alone can be ignored on some
 * Android 12 releases.
 */
object LocationPermissionPolicy {

    fun evaluate(fineGranted: Boolean, coarseGranted: Boolean): LocationPermissionState =
        when {
            fineGranted -> LocationPermissionState.PRECISE
            coarseGranted -> LocationPermissionState.APPROXIMATE
            else -> LocationPermissionState.DENIED
        }

    fun fromGrantResults(
        permissions: Array<out String>,
        grantResults: IntArray,
        finePermission: String,
        coarsePermission: String,
        grantedValue: Int,
    ): LocationPermissionState {
        val granted = permissions.indices
            .filter { index -> grantResults.getOrNull(index) == grantedValue }
            .map { index -> permissions[index] }
            .toSet()
        return evaluate(
            fineGranted = finePermission in granted,
            coarseGranted = coarsePermission in granted,
        )
    }
}
