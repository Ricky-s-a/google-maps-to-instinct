package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Test

class LocationPermissionPolicyTest {

    private val fine = "android.permission.ACCESS_FINE_LOCATION"
    private val coarse = "android.permission.ACCESS_COARSE_LOCATION"
    private val granted = 0
    private val denied = -1

    @Test fun preciseWhenFineGranted() {
        assertEquals(
            LocationPermissionState.PRECISE,
            LocationPermissionPolicy.evaluate(fineGranted = true, coarseGranted = true),
        )
        assertEquals(
            LocationPermissionState.PRECISE,
            LocationPermissionPolicy.evaluate(fineGranted = true, coarseGranted = false),
        )
    }

    @Test fun approximateWhenOnlyCoarseGranted() {
        assertEquals(
            LocationPermissionState.APPROXIMATE,
            LocationPermissionPolicy.evaluate(fineGranted = false, coarseGranted = true),
        )
    }

    @Test fun deniedWhenNeitherGranted() {
        assertEquals(
            LocationPermissionState.DENIED,
            LocationPermissionPolicy.evaluate(fineGranted = false, coarseGranted = false),
        )
    }

    @Test fun grantResultsAreMatchedByPermissionName() {
        assertEquals(
            LocationPermissionState.APPROXIMATE,
            LocationPermissionPolicy.fromGrantResults(
                permissions = arrayOf(coarse, fine),
                grantResults = intArrayOf(granted, denied),
                finePermission = fine,
                coarsePermission = coarse,
                grantedValue = granted,
            ),
        )
        assertEquals(
            LocationPermissionState.PRECISE,
            LocationPermissionPolicy.fromGrantResults(
                permissions = arrayOf(coarse, fine),
                grantResults = intArrayOf(granted, granted),
                finePermission = fine,
                coarsePermission = coarse,
                grantedValue = granted,
            ),
        )
    }

    @Test fun emptyGrantResultsAreDenied() {
        assertEquals(
            LocationPermissionState.DENIED,
            LocationPermissionPolicy.fromGrantResults(
                permissions = emptyArray(),
                grantResults = intArrayOf(),
                finePermission = fine,
                coarsePermission = coarse,
                grantedValue = granted,
            ),
        )
    }
}
