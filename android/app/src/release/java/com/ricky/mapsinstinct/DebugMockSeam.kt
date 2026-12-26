package com.ricky.mapsinstinct

import android.app.Activity
import android.content.Intent

/**
 * Release stub for the debug mock injection seam (issue #100).
 *
 * Same API as the debug source set, but it never injects: every
 * share takes the production path (real location, real Routes
 * and Overpass calls, WIRELESS Connect IQ transport). The mock
 * extra keys, recorded-response handling and file sender exist
 * only in the debug source set and are not compiled into a
 * release build; CI scans the release dex to keep it that way.
 */
internal object DebugMockSeam {

    fun fromIntent(intent: Intent?): MockInjection? = null

    fun createSender(
        activity: Activity,
        mock: MockInjection,
    ): GarminRouteSender = ConnectIqGarminRouteSender(activity)
}
