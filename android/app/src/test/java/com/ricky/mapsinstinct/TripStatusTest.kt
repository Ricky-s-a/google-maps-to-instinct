package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Trip status card model (issue #140). */
class TripStatusTest {

    private fun sampleTrip(
        state: TripTransferState = TripTransferState.COMPLETE,
    ): TripSnapshot = TripSnapshot(
        kind = TripKind.ROUTE,
        sentAtMs = 1_700_000_000_000L,
        state = state,
        routePoints = listOf(
            GeoPoint(35.770000, 139.910000),
            GeoPoint(35.775000, 139.915000),
            GeoPoint(35.780000, 139.920000),
        ),
        roads = listOf(
            RoadWay(
                highway = "residential",
                points = listOf(
                    GeoPoint(35.769000, 139.909000),
                    GeoPoint(35.781000, 139.921000),
                ),
            ),
            RoadWay(
                highway = "",
                points = listOf(
                    GeoPoint(35.772000, 139.912000),
                    GeoPoint(35.778000, 139.918000),
                ),
                kind = LayerKind.CONTOUR,
            ),
        ),
        distanceMeters = 1_450.0,
        radiusMeters = 0,
    )

    @Test
    fun snapshotSurvivesEncodeDecode() {
        val trip = sampleTrip()
        val decoded = TripSnapshot.decode(trip.encode())
        assertEquals(trip.kind, decoded?.kind)
        assertEquals(trip.sentAtMs, decoded?.sentAtMs)
        assertEquals(trip.state, decoded?.state)
        assertEquals(trip.routePoints, decoded?.routePoints)
        assertEquals(2, decoded?.roads?.size)
        assertEquals(LayerKind.CONTOUR, decoded?.roads?.get(1)?.kind)
        assertEquals(1450.0, decoded?.distanceMeters ?: 0.0, 0.001)
    }

    @Test
    fun corruptSnapshotDecodesToNull() {
        assertNull(TripSnapshot.decode(null))
        assertNull(TripSnapshot.decode(""))
        assertNull(TripSnapshot.decode("garbage"))
        assertNull(TripSnapshot.decode("v9\nROUTE"))
    }

    @Test
    fun surroundingSummaryShowsRangeWithoutRoute() {
        val trip = TripSnapshot(
            kind = TripKind.SURROUNDING_MAP,
            sentAtMs = 0L,
            state = TripTransferState.SENT_UNCONFIRMED,
            routePoints = emptyList(),
            roads = emptyList(),
            distanceMeters = 0.0,
            radiusMeters = 800,
        )
        assertTrue(trip.summaryText().contains("ルートなし"))
        assertTrue(trip.summaryText().contains("1.6 km"))
        assertEquals(1600, trip.extentMeters())
    }

    @Test
    fun transferMessagesClassifyByAckConfirmation() {
        assertEquals(
            TripTransferState.COMPLETE,
            classifyTransferMessage(
                "Route sent to watch: 10 points (confirmed by watch).",
            ),
        )
        assertEquals(
            TripTransferState.SENT_UNCONFIRMED,
            classifyTransferMessage(
                "Route sent to watch: 10 points " +
                    "(watch display unconfirmed; if nothing appears...)",
            ),
        )
        assertEquals(
            TripTransferState.PENDING,
            classifyTransferMessage("Confirming with watch..."),
        )
        assertEquals(
            TripTransferState.FAILED,
            classifyTransferMessage("Error: no device"),
        )
    }

    @Test
    fun ageTextIsRelative() {
        val now = 1_700_000_000_000L
        assertEquals("たった今", tripAgeText(now - 30_000, now))
        assertEquals("12分前", tripAgeText(now - 12 * 60_000, now))
        assertEquals("3時間前", tripAgeText(now - 3 * 3_600_000, now))
        assertEquals("2日前", tripAgeText(now - 2 * 86_400_000, now))
    }

    @Test
    fun everyStateHasHeadlineAndGuidance() {
        for (state in TripTransferState.entries) {
            val (headline, guidance) = tripStateText(state)
            assertTrue(headline.isNotBlank())
            assertTrue(guidance.isNotBlank())
        }
    }
}
