package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Collections

class OverpassRoadsTest {

    @Test fun boundingBoxPadsRouteExtent() {
        val route = listOf(GeoPoint(35.7600, 139.8700), GeoPoint(35.7700, 139.8800))
        val box = OverpassRoads.boundingBox(route, paddingMeters = 250.0)
        // 250 m of latitude is about 0.002246 degrees.
        assertEquals(35.7600 - 0.002246, box.south, 0.0001)
        assertEquals(35.7700 + 0.002246, box.north, 0.0001)
        assertTrue(box.west < 139.8700)
        assertTrue(box.east > 139.8800)
        // Longitude padding is wider in degrees than latitude padding in Tokyo.
        assertTrue(139.8700 - box.west > 35.7600 - box.south)
    }

    @Test fun buildQueryIsCorridorUnionOverSegmentBoxes() {
        // ~2.2 km diagonal route: split into segment boxes, one union query.
        val route = listOf(
            GeoPoint(35.7600, 139.8700),
            GeoPoint(35.7675, 139.8775),
            GeoPoint(35.7750, 139.8850),
        )
        val query = OverpassRoads.buildQuery(route)
        assertTrue(query.startsWith("[out:json][timeout:15];(way[\"highway\"~\"^("))
        assertTrue(query.endsWith(");out geom qt;"))
        // More than one segment term, each south,west,north,east.
        assertTrue(query.split("way[").size > 2)
        assertTrue(query.contains("(35.755508,139.864"))
        // Short routes drop service/path but keep footway (issue #21).
        assertFalse(query.contains("service"))
        assertFalse(query.contains("|path"))
        assertTrue(query.contains("footway"))
        assertTrue(query.contains("residential"))
    }

    @Test fun highwayClassesByRouteLength() {
        val short = OverpassRoads.highwayClassesForRouteLength(1_000.0)
        assertTrue("residential" in short)
        assertTrue("footway" in short)
        assertFalse("service" in short)
        assertFalse("path" in short)

        val medium = OverpassRoads.highwayClassesForRouteLength(5_000.0)
        assertTrue("residential" in medium)
        assertFalse("footway" in medium)

        // Long routes still keep residential streets along the corridor;
        // the old bounding-box rule dropped them past 6 km.
        val long = OverpassRoads.highwayClassesForRouteLength(15_000.0)
        assertEquals(
            listOf(
                "motorway", "trunk", "primary", "secondary", "tertiary",
                "unclassified", "residential",
            ),
            long,
        )
    }

    @Test fun segmentBoxesSplitLongRouteAndCapCount() {
        // ~11 km straight north: about one box per kilometre.
        val route = (0..10).map { GeoPoint(35.7000 + it * 0.01, 139.8700) }
        val boxes = OverpassRoads.segmentBoxes(route)
        assertTrue(boxes.size in 8..12)
        // Corridor covers the whole route extent.
        assertTrue(boxes.first().south < 35.7000)
        assertTrue(boxes.last().north > 35.8000)
        // Consecutive boxes overlap (shared boundary point + padding).
        for (i in 1 until boxes.size) {
            assertTrue(boxes[i].south <= boxes[i - 1].north)
        }

        // ~110 km: capped at MAX_SEGMENTS union terms.
        val veryLong = (0..100).map { GeoPoint(35.0000 + it * 0.01, 139.8700) }
        assertTrue(
            OverpassRoads.segmentBoxes(veryLong).size <= OverpassRoads.MAX_SEGMENTS,
        )
    }

    @Test fun failureReasonDistinguishesTimeoutHttpAndNetwork() {
        assertEquals(
            "Overpass timeout",
            OverpassRoads.failureReason(SocketTimeoutException()),
        )
        assertEquals(
            "Overpass error (HTTP 502)",
            OverpassRoads.failureReason(OverpassRoads.OverpassHttpException(502)),
        )
        assertEquals("network error", OverpassRoads.failureReason(IOException("boom")))
        // Raw exception messages never reach the status text: this is
        // the exact leak from the 2026-12-21 real-device report.
        assertEquals(
            "unknown error",
            OverpassRoads.failureReason(
                RuntimeException(
                    "Value <?xml of type java.lang.String cannot be " +
                        "converted to JSONObject",
                ),
            ),
        )
    }

    // The XML/HTML error page Overpass mirrors serve with HTTP 200
    // when their database is broken (seen on the real device and
    // reproduced against overpass.kumi.systems on 2026-12-21).
    private val xmlRuntimeError = """
        <?xml version="1.0" encoding="UTF-8"?>
        <!DOCTYPE html PUBLIC "-//W3C//DTD XHTML 1.0 Strict//EN"
            "http://www.w3.org/TR/xhtml1/DTD/xhtml1-strict.dtd">
        <html xmlns="http://www.w3.org/1999/xhtml" xml:lang="en" lang="en">
        <head><title>OSM3S Response</title></head>
        <body>
        <p><strong style="color:#FF0000">Error</strong>: runtime error:
        open64: 2 No such file or directory /opt/osm/db//osm3s_osm_base</p>
        </body></html>
    """.trimIndent()

    private val oneRoadJson = """
        {"version":0.6,"elements":[
          {"type":"way","id":2,"tags":{"highway":"residential"},
           "geometry":[{"lat":35.7600,"lon":139.8700},
                       {"lat":35.7610,"lon":139.8710}]}
        ]}
    """.trimIndent()

    @Test fun parseResponseRejectsXmlErrorPage() {
        try {
            OverpassRoads.parseResponse(xmlRuntimeError)
            fail("XML error page must be a failed attempt, not empty roads")
        } catch (e: OverpassRoads.OverpassResponseException) {
            assertEquals("Overpass server error", e.reason)
        }
    }

    @Test fun parseResponseRejectsRemarkRuntimeError() {
        // Server-side query timeout: JSON body, failure in "remark".
        val json = """{"version":0.6,"remark":"runtime error: Query """ +
            """timed out in \"query\" at line 1 after 15 seconds.","elements":[]}"""
        try {
            OverpassRoads.parseResponse(json)
            fail("remark runtime error must be a failed attempt")
        } catch (e: OverpassRoads.OverpassResponseException) {
            assertEquals("Overpass timeout", e.reason)
        }
    }

    @Test fun xmlErrorOnFirstEndpointRetriesMirror() {
        val tried = mutableListOf<String>()
        val result = OverpassRoads(
            endpoints = listOf("https://main.example/api", "https://mirror.example/api"),
            queryPoster = { endpoint, _, _ ->
                tried.add(endpoint)
                if (endpoint.contains("main")) xmlRuntimeError else oneRoadJson
            },
        ).fetchRoadsResult(listOf(GeoPoint(35.76, 139.87), GeoPoint(35.765, 139.875)))
        assertEquals(
            listOf("https://main.example/api", "https://mirror.example/api"),
            tried,
        )
        assertEquals(null, result.failureReason)
        assertEquals(1, result.roads.size)
    }

    @Test fun xmlErrorOnEveryEndpointShowsFriendlyReason() {
        val result = OverpassRoads(
            endpoints = listOf("https://a.example/api", "https://b.example/api"),
            queryPoster = { _, _, _ -> xmlRuntimeError },
        ).fetchRoadsResult(listOf(GeoPoint(35.76, 139.87), GeoPoint(35.765, 139.875)))
        assertEquals(emptyList<RoadWay>(), result.roads)
        assertEquals("Overpass server error", result.failureReason)
        assertEquals(
            "no road underlay: Overpass server error",
            underlayStatus(0, 0, result.failureReason),
        )
    }

    @Test fun fetchFailureIsReportedNotSwallowed() {
        // Nothing listens on 127.0.0.1:1, so every endpoint fails fast.
        val result = OverpassRoads(
            endpoints = listOf("http://127.0.0.1:1/a", "http://127.0.0.1:1/b"),
        ).fetchRoadsResult(listOf(GeoPoint(35.76, 139.87), GeoPoint(35.77, 139.88)))
        assertEquals(emptyList<RoadWay>(), result.roads)
        assertEquals("network error", result.failureReason)
    }

    @Test fun underlayStatusDistinguishesFetchedEmptyAndFailed() {
        assertEquals("12 roads (340 points)", underlayStatus(12, 340, null))
        assertEquals("no roads found nearby", underlayStatus(0, 0, null))
        assertEquals(
            "no road underlay: Overpass timeout",
            underlayStatus(0, 0, "Overpass timeout"),
        )
        assertEquals(
            "no road underlay: Overpass error (HTTP 502)",
            underlayStatus(0, 0, "Overpass error (HTTP 502)"),
        )
    }

    @Test fun parseResponseReadsWayGeometryAndSkipsOtherElements() {
        val json = """
            {"version":0.6,"elements":[
              {"type":"node","id":1,"lat":35.76,"lon":139.87},
              {"type":"way","id":2,"tags":{"highway":"residential"},
               "geometry":[{"lat":35.7600,"lon":139.8700},
                           {"lat":35.7610,"lon":139.8710},
                           {"lat":35.7620,"lon":139.8700}]},
              {"type":"way","id":3,"tags":{"highway":"primary"},
               "geometry":[{"lat":35.7630,"lon":139.8720},
                           {"lat":35.7640,"lon":139.8730}]},
              {"type":"way","id":4,"tags":{"highway":"footway"},
               "geometry":[{"lat":35.7650,"lon":139.8740}]},
              {"type":"way","id":5,"tags":{"highway":"path"}}
            ]}
        """.trimIndent()
        val roads = OverpassRoads.parseResponse(json)
        assertEquals(2, roads.size)
        assertEquals("residential", roads[0].highway)
        assertEquals(3, roads[0].points.size)
        assertEquals(GeoPoint(35.7600, 139.8700), roads[0].points[0])
        assertEquals("primary", roads[1].highway)
        assertEquals(2, roads[1].points.size)
    }

    @Test fun parseResponseWithoutElementsIsEmpty() {
        assertEquals(emptyList<RoadWay>(), OverpassRoads.parseResponse("""{"elements":[]}"""))
        assertEquals(emptyList<RoadWay>(), OverpassRoads.parseResponse("""{}"""))
    }

    @Test fun simplifyRoadsDropsCollinearPoints() {
        val straight = RoadWay(
            "residential",
            (0..10).map { GeoPoint(35.7600 + it * 0.001, 139.8700) },
        )
        val simplified = OverpassRoads.simplifyRoads(listOf(straight))
        assertEquals(1, simplified.size)
        assertEquals(2, simplified[0].points.size)
        assertEquals(straight.points.first(), simplified[0].points.first())
        assertEquals(straight.points.last(), simplified[0].points.last())
    }

    @Test fun simplifyRoadsKeepsMajorRoadsWithinPointBudget() {
        fun zigzag(highway: String, baseLat: Double): RoadWay = RoadWay(
            highway,
            (0..19).map {
                GeoPoint(baseLat + it * 0.001, 139.8700 + if (it % 2 == 0) 0.0 else 0.001)
            },
        )
        // Minor roads listed first; the primary road must still survive.
        val roads = listOf(
            zigzag("footway", 35.760),
            zigzag("residential", 35.790),
            zigzag("primary", 35.820),
        )
        val kept = OverpassRoads.simplifyRoads(roads, maxTotalPoints = 25)
        assertTrue(kept.sumOf { it.points.size } <= 25)
        assertTrue(kept.any { it.highway == "primary" })
        // Original response order is preserved among the kept roads.
        assertEquals(kept.map { it.highway }.sortedBy { roads.indexOfFirst { r -> r.highway == it } },
            kept.map { it.highway })
    }

    @Test fun triesEndpointsInOrderAndStopsAtFirstSuccess() {
        val tried = mutableListOf<String>()
        val result = OverpassRoads(
            endpoints = listOf(
                "https://a.example/api", "https://b.example/api",
                "https://c.example/api", "https://d.example/api",
            ),
            queryPoster = { endpoint, _, _ ->
                tried.add(endpoint)
                if (endpoint.contains("c.example")) {
                    oneRoadJson
                } else {
                    throw IOException("down")
                }
            },
        ).fetchRoadsResult(listOf(GeoPoint(35.76, 139.87), GeoPoint(35.765, 139.875)))
        // a and b fail, c succeeds, d is never asked.
        assertEquals(
            listOf(
                "https://a.example/api", "https://b.example/api",
                "https://c.example/api",
            ),
            tried,
        )
        assertEquals(null, result.failureReason)
        assertEquals(1, result.roads.size)
    }

    @Test fun allEndpointsFailingShowsFriendlyReason() {
        val tried = mutableListOf<String>()
        val result = OverpassRoads(
            endpoints = listOf(
                "https://a.example/api", "https://b.example/api",
                "https://c.example/api", "https://d.example/api",
            ),
            queryPoster = { endpoint, _, _ ->
                tried.add(endpoint)
                throw OverpassRoads.OverpassHttpException(502)
            },
        ).fetchRoadsResult(listOf(GeoPoint(35.76, 139.87), GeoPoint(35.765, 139.875)))
        assertEquals(4, tried.size)
        assertEquals(emptyList<RoadWay>(), result.roads)
        assertEquals("Overpass error (HTTP 502)", result.failureReason)
    }

    @Test fun attemptBudgetsShareTheTotalBudget() {
        // Every endpoint hangs for its full attempt budget; the
        // whole fetch must stay within TOTAL_BUDGET_MS instead of
        // stacking full timeouts (issue #35).
        var fakeNowMs = 0L
        val budgets = Collections.synchronizedList(mutableListOf<Long>())
        val queries = Collections.synchronizedList(mutableListOf<String>())
        val result = OverpassRoads(
            endpoints = listOf(
                "https://a.example/api", "https://b.example/api",
                "https://c.example/api", "https://d.example/api",
            ),
            queryPoster = { _, query, timeoutMs ->
                budgets.add(timeoutMs)
                queries.add(query)
                fakeNowMs += timeoutMs
                throw SocketTimeoutException()
            },
            nowMs = { fakeNowMs },
        ).fetchRoadsResult(listOf(GeoPoint(35.76, 139.87), GeoPoint(35.765, 139.875)))
        assertTrue(budgets.all { it <= OverpassRoads.MAX_ATTEMPT_BUDGET_MS })
        assertTrue(fakeNowMs <= OverpassRoads.TOTAL_BUDGET_MS)
        // 24 s total, 12 s per attempt: two hanging attempts use
        // the budget; no third attempt starts.
        assertEquals(listOf(12_000L, 12_000L), budgets.toList())
        // The server-side timeout follows the attempt budget.
        assertTrue(queries.all { it.startsWith("[out:json][timeout:12];") })
        assertEquals("Overpass timeout", result.failureReason)
        assertEquals(2, result.attempts.size)
    }

    @Test fun fastFailureLeavesMoreBudgetForLaterEndpoints() {
        var fakeNowMs = 0L
        val budgets = Collections.synchronizedList(mutableListOf<Long>())
        OverpassRoads(
            endpoints = listOf(
                "https://a.example/api", "https://b.example/api",
                "https://c.example/api", "https://d.example/api",
            ),
            queryPoster = { endpoint, _, timeoutMs ->
                budgets.add(timeoutMs)
                // First endpoint fails fast (502 after 1 s); the rest hang.
                fakeNowMs += if (endpoint.contains("a.example")) 1_000L else timeoutMs
                throw IOException("down")
            },
            nowMs = { fakeNowMs },
        ).fetchRoadsResult(listOf(GeoPoint(35.76, 139.87), GeoPoint(35.765, 139.875)))
        assertEquals(12_000L, budgets[0])
        assertEquals(12_000L, budgets[1])
        assertTrue(fakeNowMs <= OverpassRoads.TOTAL_BUDGET_MS)
    }

    @Test fun fastSuccessCostsExactlyOneRequest() {
        val tried = Collections.synchronizedList(mutableListOf<String>())
        val result = OverpassRoads(
            endpoints = listOf(
                "https://a.example/api", "https://b.example/api",
            ),
            queryPoster = { endpoint, _, _ ->
                tried.add(endpoint)
                oneRoadJson
            },
        ).fetchRoadsResult(listOf(GeoPoint(35.76, 139.87), GeoPoint(35.765, 139.875)))
        assertEquals(listOf("https://a.example/api"), tried.toList())
        assertEquals(1, result.attempts.size)
        assertEquals("ok", result.attempts[0].outcome)
        assertEquals("a.example", result.attempts[0].endpointHost)
    }

    @Test fun slowAttemptIsHedgedByNextMirror() {
        // The first mirror hangs; after the hedge delay the second
        // mirror is asked alongside it and its success wins without
        // waiting for the first attempt (issue #35).
        val tried = Collections.synchronizedList(mutableListOf<String>())
        val startedAtMs = System.currentTimeMillis()
        val result = OverpassRoads(
            endpoints = listOf(
                "https://slow.example/api", "https://fast.example/api",
                "https://c.example/api",
            ),
            queryPoster = { endpoint, _, _ ->
                tried.add(endpoint)
                if (endpoint.contains("slow.example")) {
                    Thread.sleep(2_000)
                    throw IOException("too late")
                }
                oneRoadJson
            },
            hedgeDelayMs = 50,
        ).fetchRoadsResult(listOf(GeoPoint(35.76, 139.87), GeoPoint(35.765, 139.875)))
        val elapsedMs = System.currentTimeMillis() - startedAtMs
        assertEquals(null, result.failureReason)
        assertEquals(1, result.roads.size)
        assertTrue(elapsedMs < 1_500)
        assertEquals(
            listOf("https://slow.example/api", "https://fast.example/api"),
            tried.toList(),
        )
        assertTrue(result.attempts.any { it.outcome == "abandoned" })
        assertTrue(result.attempts.any { it.outcome == "ok" })
    }

    @Test fun defaultEndpointsAreTheCheckedPublicInstances() {
        assertEquals(
            listOf(
                "https://overpass-api.de/api/interpreter",
                "https://overpass.private.coffee/api/interpreter",
                "https://overpass.openstreetmap.fr/api/interpreter",
                "https://maps.mail.ru/osm/tools/overpass/api/interpreter",
            ),
            OverpassRoads.DEFAULT_ENDPOINTS,
        )
    }

    @Test fun surroundingMapQueryIncludesTrailsInOneBox() {
        var capturedQuery: String? = null
        val result = OverpassRoads(
            endpoints = listOf("https://overpass.example/api"),
            queryPoster = { _, query, _ ->
                capturedQuery = query
                oneRoadJson
            },
        ).fetchSurroundingRoadsResult(GeoPoint(35.7638, 139.8698))
        assertEquals(null, result.failureReason)
        assertEquals(1, result.roads.size)
        val query = capturedQuery!!
        // One box term only, trails included, service excluded.
        assertEquals(2, query.split("way[").size)
        assertTrue(query, query.contains("path"))
        assertTrue(query, query.contains("track"))
        assertTrue(query, query.contains("steps"))
        assertFalse(query.contains("service"))
        // 800 m half-side (issue #113, doubled): south is about
        // 0.007186 degrees below the center.
        assertTrue(query, query.contains("35.7566"))
    }

    // Issue #113 wide-map LOD: detail band near the route keeps
    // every class at fine tolerance; the wide band keeps only
    // the major-road skeleton, thinned harder, within the same
    // 600-point budget (issue #111).
    private fun zigzagRoad(
        highway: String,
        baseLat: Double,
        baseLon: Double = 139.8700,
        count: Int = 20,
    ): RoadWay = RoadWay(
        highway,
        (0 until count).map {
            GeoPoint(baseLat + it * 0.001, baseLon + if (it % 2 == 0) 0.0 else 0.001)
        },
    )

    @Test fun wideBandDropsMinorClassesButDetailBandKeepsThem() {
        val center = GeoPoint(35.7600, 139.8700)
        // ~0 m from center (detail) vs ~700 m north (wide band
        // of the 800 m surrounding map).
        val nearFootway = zigzagRoad("footway", 35.7590)
        val farFootway = zigzagRoad("footway", 35.7663)
        val farPrimary = zigzagRoad("primary", 35.7663, baseLon = 139.8800)
        val kept = OverpassRoads.simplifyRoadsLod(
            listOf(nearFootway, farFootway, farPrimary),
            focusPoints = listOf(center),
            detailRadiusMeters = OverpassRoads.SURROUNDING_DETAIL_RADIUS_METERS,
        )
        assertEquals(listOf("footway", "primary"), kept.map { it.highway })
        assertEquals(800.0, OverpassRoads.SURROUNDING_RADIUS_METERS, 0.0)
        assertEquals(500.0, OverpassRoads.DEFAULT_PADDING_METERS, 0.0)
    }

    @Test fun wideBandShareSurvivesDetailFloodWithinBudget() {
        val center = GeoPoint(35.7600, 139.8700)
        // Detail band alone could fill far more than 600 points.
        val detailFlood = (0 until 40).map {
            zigzagRoad("residential", 35.7590, baseLon = 139.8650 + it * 0.0002)
        }
        val wideSkeleton = (0 until 10).map {
            zigzagRoad("primary", 35.7663, baseLon = 139.8600 + it * 0.002)
        }
        val kept = OverpassRoads.simplifyRoadsLod(
            detailFlood + wideSkeleton,
            focusPoints = listOf(center),
            detailRadiusMeters = OverpassRoads.SURROUNDING_DETAIL_RADIUS_METERS,
        )
        val total = kept.sumOf { it.points.size }
        assertTrue("total $total over budget", total <= OverpassRoads.MAX_TOTAL_POINTS)
        // The wide skeleton is present despite the detail flood:
        // wide zoom does not go blank around a dense center.
        assertTrue(kept.any { it.highway == "primary" })
        val widePoints = kept.filter { it.highway == "primary" }
            .sumOf { it.points.size }
        assertTrue(
            "wide share $widePoints",
            widePoints <= OverpassRoads.WIDE_POINT_BUDGET +
                OverpassRoads.MAX_POINTS_PER_WAY,
        )
        // Surrounding-map transfer stays within 3 chunks at the
        // full 600-point budget (480 ints/chunk, issue #111).
        val encoded = RoutePayload.encodeSurroundingMap(
            center, kept, radiusMeters = 800, transferId = 1,
        )
        assertTrue(
            "chunks ${encoded.chunks.size}",
            encoded.chunks.size <= 3,
        )
        assertTrue(encoded.roadPointCount <= 600)
    }

    @Test fun detailBandUsesLeftoverWhenWideBandIsSparse() {
        val center = GeoPoint(35.7600, 139.8700)
        // No wide roads at all: detail may use the whole budget,
        // so near-zoom detail is not capped at its 400 share.
        val detailOnly = (0 until 40).map {
            zigzagRoad("residential", 35.7590, baseLon = 139.8650 + it * 0.0002)
        }
        val kept = OverpassRoads.simplifyRoadsLod(
            detailOnly,
            focusPoints = listOf(center),
            detailRadiusMeters = OverpassRoads.SURROUNDING_DETAIL_RADIUS_METERS,
        )
        val total = kept.sumOf { it.points.size }
        assertTrue("total $total", total > OverpassRoads.DETAIL_POINT_BUDGET)
        assertTrue(total <= OverpassRoads.MAX_TOTAL_POINTS)
    }

    @Test fun routeCorridorDetailBandFollowsRouteLine() {
        val route = listOf(GeoPoint(35.7600, 139.8700), GeoPoint(35.7700, 139.8700))
        // Footway 100 m east of the route midpoint: detail band.
        // Footway 450 m east: wide band, dropped as minor.
        // Primary 450 m east: wide skeleton, kept.
        fun eastRoad(highway: String, lonOffset: Double) = RoadWay(
            highway,
            (0..10).map { GeoPoint(35.7600 + it * 0.001, 139.8700 + lonOffset) },
        )
        val kept = OverpassRoads.simplifyRoadsLod(
            listOf(
                eastRoad("footway", 0.0011),
                eastRoad("footway", 0.0050),
                eastRoad("primary", 0.0050),
            ),
            focusPoints = route,
            detailRadiusMeters = OverpassRoads.DETAIL_CORRIDOR_METERS,
        )
        assertEquals(listOf("footway", "primary"), kept.map { it.highway })
    }

    // Issue #152: the phone preview must not inherit the
    // watch's 600-point budget. A dense urban box holds
    // thousands of points; the preview budget keeps them,
    // while the watch budget still caps at 600.
    @Test fun previewBudgetKeepsDenseUrbanRoads() {
        val center = GeoPoint(35.7600, 139.8700)
        val dense = (0 until 200).map {
            zigzagRoad(
                if (it % 3 == 0) "footway" else "residential",
                35.7520 + (it % 20) * 0.0008,
                baseLon = 139.8600 + (it / 20) * 0.0018,
            )
        }
        val watch = OverpassRoads.simplifyRoadsLod(
            dense,
            focusPoints = listOf(center),
            detailRadiusMeters = OverpassRoads.PREVIEW_PADDING_METERS,
        )
        assertTrue(
            watch.sumOf { it.points.size } <=
                OverpassRoads.MAX_TOTAL_POINTS,
        )
        val preview = OverpassRoads.simplifyRoadsLod(
            dense,
            focusPoints = listOf(center),
            detailRadiusMeters = OverpassRoads.PREVIEW_PADDING_METERS,
            maxTotalPoints = OverpassRoads.PREVIEW_POINT_BUDGET,
        )
        val previewPoints = preview.sumOf { it.points.size }
        assertTrue(
            "preview points $previewPoints",
            previewPoints > OverpassRoads.MAX_TOTAL_POINTS * 4,
        )
        assertTrue(
            previewPoints <= OverpassRoads.PREVIEW_POINT_BUDGET,
        )
        // Minor classes survive in the preview corridor.
        assertTrue(preview.any { it.highway == "footway" })
    }

    @Test fun previewQueryIncludesMinorClassesAndWidePadding() {
        var capturedQuery: String? = null
        val route = listOf(
            GeoPoint(35.7600, 139.8700),
            GeoPoint(35.7900, 139.8750),
        )
        OverpassRoads(
            endpoints = listOf("https://example.invalid/api"),
            queryPoster = { _, query, _ ->
                capturedQuery = query
                "{\"elements\":[]}"
            },
        ).fetchRoadsResult(
            route,
            paddingMeters = OverpassRoads.PREVIEW_PADDING_METERS,
            highwayClasses = OverpassRoads.PREVIEW_HIGHWAY_CLASSES,
            detailRadiusMeters = OverpassRoads.PREVIEW_PADDING_METERS,
            maxTotalPoints = OverpassRoads.PREVIEW_POINT_BUDGET,
        )
        val query = capturedQuery!!
        // A >3 km route drops these classes for the watch;
        // the preview keeps them (issue #152).
        for (minor in listOf(
            "living_street", "pedestrian", "cycleway",
            "footway", "path",
        )) {
            assertTrue("$minor missing from $query", query.contains(minor))
        }
        assertFalse(query.contains("service"))
        assertTrue(OverpassRoads.PREVIEW_POINT_BUDGET > 600)
        assertTrue(
            OverpassRoads.PREVIEW_PADDING_METERS >
                OverpassRoads.DEFAULT_PADDING_METERS,
        )
    }
}
