package com.ricky.mapsinstinct

/**
 * Sends a simplified route (plus the road underlay) to the watch app.
 *
 * The Connect IQ Mobile SDK for Android is on Maven Central
 * (com.garmin.connectiq:ciq-companion-app-sdk; not yet declared in
 * app/build.gradle.kts, see the note there),
 * and all traffic goes through Garmin Connect Mobile on the phone.
 * The concrete sender is NOT wired yet: it needs the watch app's UUID from
 * watch/manifest.xml and on-device verification. Until then this stub reports
 * the payload size so the share -> route flow can be tested end to end.
 */
interface GarminRouteSender {
    fun send(
        route: Route,
        simplified: List<GeoPoint>,
        roads: List<RoadWay>,
        onResult: (String) -> Unit,
    )
}

class StubGarminRouteSender : GarminRouteSender {
    override fun send(
        route: Route,
        simplified: List<GeoPoint>,
        roads: List<RoadWay>,
        onResult: (String) -> Unit,
    ) {
        val underlay = if (roads.isEmpty()) {
            "no road underlay"
        } else {
            "${roads.size} roads (${roads.sumOf { it.points.size }} points)"
        }
        onResult(
            "Route ready: ${simplified.size} points, " +
                "${(route.distanceMeters / 1000).format(1)} km, $underlay. " +
                "Watch send is not wired yet (stub)."
        )
    }

    private fun Double.format(digits: Int) = "%.${digits}f".format(this)
}
