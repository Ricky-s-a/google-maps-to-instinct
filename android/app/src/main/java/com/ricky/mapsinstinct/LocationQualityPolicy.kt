package com.ricky.mapsinstinct

/**
 * Whether a location fix is precise enough to use as a route origin.
 *
 * Precise permission alone does not guarantee a precise fix: indoors or
 * just after reboot the reported accuracy can be hundreds of metres,
 * which would silently start the route from the wrong street.
 */
object LocationQualityPolicy {
    const val MAX_ACCURACY_METERS = 100f

    fun isUsable(hasAccuracy: Boolean, accuracyMeters: Float): Boolean =
        hasAccuracy && accuracyMeters.isFinite() &&
            accuracyMeters in 0f..MAX_ACCURACY_METERS

    fun inaccurateMessage(accuracyMeters: Float?): String {
        val detail = accuracyMeters?.let { " (about ${it.toInt()} m)" } ?: ""
        return "Current location is too inaccurate$detail. " +
            "Move outdoors or wait for GPS, then share again."
    }
}
