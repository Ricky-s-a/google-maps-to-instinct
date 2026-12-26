package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Place confirmation segment + sheet text logic (issue #150). */
class PlaceConfirmTest {

    @Test fun segmentModesMapToRoutesModesAndActivities() {
        assertEquals("WALK", PlaceTravelMode.WALK.routesTravelMode)
        assertEquals("BICYCLE", PlaceTravelMode.BIKE.routesTravelMode)
        assertEquals("DRIVE", PlaceTravelMode.MOTO.routesTravelMode)
        // The picker pre-selection must route the same way the
        // preview did, or the sent route would differ silently.
        for (mode in PlaceTravelMode.entries) {
            assertEquals(
                mode.routesTravelMode,
                mode.defaultActivity.routesTravelMode,
            )
        }
        assertEquals(ActivityType.WALK, PlaceTravelMode.WALK.defaultActivity)
        assertEquals(
            ActivityType.CYCLING, PlaceTravelMode.BIKE.defaultActivity,
        )
        assertEquals(
            ActivityType.MOTORBIKE, PlaceTravelMode.MOTO.defaultActivity,
        )
    }

    @Test fun segmentFollowsRememberedActivity() {
        assertEquals(
            PlaceTravelMode.BIKE,
            PlaceTravelMode.fromActivity(ActivityType.CYCLING),
        )
        assertEquals(
            PlaceTravelMode.MOTO,
            PlaceTravelMode.fromActivity(ActivityType.MOTORBIKE),
        )
        // Every walking-mode activity starts on the walk segment;
        // the picker still offers run/hike/etc. at send time.
        for (activity in listOf(
            ActivityType.WALK,
            ActivityType.RUN,
            ActivityType.TRAIL_RUN,
            ActivityType.HIKE,
            ActivityType.MOUNTAINEERING,
            ActivityType.NONE,
        )) {
            assertEquals(
                activity.name,
                PlaceTravelMode.WALK,
                PlaceTravelMode.fromActivity(activity),
            )
        }
    }

    @Test fun durationFormatting() {
        assertEquals("約1分未満", formatPlaceDuration(20.0))
        assertEquals("約15分", formatPlaceDuration(900.0))
        assertEquals("約55分", formatPlaceDuration(3_300.0))
        assertEquals("約1時間", formatPlaceDuration(3_600.0))
        assertEquals("約1時間5分", formatPlaceDuration(3_900.0))
    }

    @Test fun routeSummaryShowsDistanceAndDuration() {
        val route = Route(
            points = listOf(GeoPoint(35.68, 139.76), GeoPoint(35.71, 139.77)),
            distanceMeters = 4_200.0,
            durationSeconds = 3_300.0,
        )
        assertEquals("4.2 km・約55分", placeRouteSummary(route))
    }

    @Test fun previewSummaryWithoutOriginOrRouteExplainsItself() {
        val destination = GeoPoint(35.714167, 139.777222)
        val noOrigin = PlacePreview(
            PlaceTravelMode.WALK, null, null, emptyList(),
        )
        assertTrue(
            noOrigin.summaryText(destination).contains("現在地"),
        )
        val failed = PlacePreview(
            PlaceTravelMode.BIKE,
            GeoPoint(35.681236, 139.767125),
            null,
            emptyList(),
            failureReason = "synthetic failure",
        )
        val text = failed.summaryText(destination)
        assertTrue(text, text.contains("直線で"))
        assertTrue(text, text.contains("km"))
        assertTrue(text, text.contains("ルートを表示できませんでした"))
    }
}
