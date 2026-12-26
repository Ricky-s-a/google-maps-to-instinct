package com.ricky.mapsinstinct

import android.graphics.BitmapFactory
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.tan

/**
 * Contour lines generated on the phone (issue #112, measured in
 * #111): elevation tiles -> marching squares -> chaining ->
 * simplification (10 m tolerance) -> the shared layer budget.
 * Japan uses the GSI `dem_png` tiles first; elsewhere the
 * Terrain Tiles (terrarium) on AWS are the fallback. Both are
 * key-less and need no own server (ADR-0006).
 *
 * Only the display box (at most [MAX_EXTENT_METERS] across,
 * centred on the map/route centre) is generated, never a whole
 * tile: at Takao an 800 m box with a 20 m interval measured
 * 455 points (GSI) / 302 (terrarium), inside the 600-point
 * budget shared with the other layers.
 */
class ContourGenerator(
    // Injectable for tests: returns 256x256 ARGB pixels of one
    // tile, or throws. Production decodes the PNG tile.
    private val tilePixels: (url: String) -> IntArray =
        { url -> fetchTilePixels(url) },
) {

    data class ContourResult(
        val lines: List<RoadWay>,
        /** Short reason when no contours could be generated. */
        val failureReason: String?,
        val intervalMeters: Int = 0,
        val sourceName: String = "",
    )

    /**
     * Contours for the box of [extentMeters] across centred on
     * [center]. Blocking; call from a background thread. Never
     * throws: a tile failure degrades to no contours so the
     * route/map itself is never lost.
     */
    fun fetchContours(center: GeoPoint, extentMeters: Double): ContourResult {
        val extent = extentMeters.coerceIn(200.0, MAX_EXTENT_METERS)
        val source = sourceFor(center)
        return try {
            val grid = elevationGrid(center, extent, source)
                ?: return ContourResult(
                    emptyList(), "elevation tile unavailable",
                    sourceName = source.sourceName,
                )
            val lines = contoursFromGrid(
                grid.elevations, grid.cellMeters, center, extent,
            )
            ContourResult(
                lines.lines, null, lines.intervalMeters, source.sourceName,
            )
        } catch (e: Exception) {
            ContourResult(
                emptyList(),
                if (e is IOException) "elevation tile network error"
                else "contour generation failed",
                sourceName = source.sourceName,
            )
        }
    }

    private data class Grid(
        val elevations: Array<DoubleArray>,
        val cellMeters: Double,
    )

    /**
     * Assembles the elevation grid covering the display box from
     * the 1-4 zoom-[ZOOM] tiles it overlaps, cropped to the box.
     */
    private fun elevationGrid(
        center: GeoPoint,
        extentMeters: Double,
        source: TileSource,
    ): Grid? {
        val halfLat = (extentMeters / 2.0) / METERS_PER_DEG_LAT
        val metersPerDegLon = METERS_PER_DEG_LAT *
            cos(Math.toRadians(center.lat)).coerceAtLeast(0.01)
        val halfLon = (extentMeters / 2.0) / metersPerDegLon
        val northWest = tileFraction(
            center.lat + halfLat, center.lon - halfLon, ZOOM,
        )
        val southEast = tileFraction(
            center.lat - halfLat, center.lon + halfLon, ZOOM,
        )
        val tileX0 = floor(northWest.first).toInt()
        val tileX1 = floor(southEast.first).toInt()
        val tileY0 = floor(northWest.second).toInt()
        val tileY1 = floor(southEast.second).toInt()
        if (tileX1 - tileX0 > 1 || tileY1 - tileY0 > 1) return null

        // Pixel window of the box inside the assembled tiles.
        val px0 = ((northWest.first - tileX0) * TILE_PIXELS).toInt()
        val px1 = ceil((southEast.first - tileX0) * TILE_PIXELS).toInt()
        val py0 = ((northWest.second - tileY0) * TILE_PIXELS).toInt()
        val py1 = ceil((southEast.second - tileY0) * TILE_PIXELS).toInt()
        val width = px1 - px0
        val height = py1 - py0
        if (width < 2 || height < 2) return null

        val elevations = Array(height) { DoubleArray(width) { Double.NaN } }
        for (tileY in tileY0..tileY1) {
            for (tileX in tileX0..tileX1) {
                val pixels = tilePixels(source.url(ZOOM, tileX, tileY))
                if (pixels.size != TILE_PIXELS * TILE_PIXELS) return null
                for (y in 0 until TILE_PIXELS) {
                    val gy = (tileY - tileY0) * TILE_PIXELS + y - py0
                    if (gy !in 0 until height) continue
                    for (x in 0 until TILE_PIXELS) {
                        val gx = (tileX - tileX0) * TILE_PIXELS + x - px0
                        if (gx !in 0 until width) continue
                        elevations[gy][gx] =
                            source.elevation(pixels[y * TILE_PIXELS + x])
                    }
                }
            }
        }
        // Ground size of one tile pixel at this latitude/zoom.
        val tileMeters = EARTH_CIRCUMFERENCE_METERS *
            cos(Math.toRadians(center.lat)) / (1 shl ZOOM)
        return Grid(elevations, tileMeters / TILE_PIXELS)
    }

    data class GeneratedContours(
        val lines: List<RoadWay>,
        val intervalMeters: Int,
    )

    companion object {
        const val ZOOM = 14
        const val TILE_PIXELS = 256
        const val MAX_EXTENT_METERS = 1_600.0
        const val SIMPLIFY_TOLERANCE_METERS = 10.0
        private const val METERS_PER_DEG_LAT = 111_320.0
        private const val EARTH_CIRCUMFERENCE_METERS = 40_075_016.686

        enum class TileSource(val sourceName: String) {
            GSI("GSI dem_png"),
            TERRARIUM("Terrain Tiles"),
            ;

            fun url(zoom: Int, x: Int, y: Int): String = when (this) {
                GSI -> "https://cyberjapandata.gsi.go.jp/xyz/" +
                    "dem_png/$zoom/$x/$y.png"
                TERRARIUM -> "https://s3.amazonaws.com/" +
                    "elevation-tiles-prod/terrarium/$zoom/$x/$y.png"
            }

            /** Decodes one ARGB pixel to elevation meters. */
            fun elevation(argb: Int): Double {
                val r = (argb shr 16) and 0xFF
                val g = (argb shr 8) and 0xFF
                val b = argb and 0xFF
                return when (this) {
                    // GSI dem_png: 24-bit fixed point, 0.01 m unit;
                    // 2^23 is nodata (sea etc.), treated as 0 m.
                    GSI -> {
                        val value = r * 65_536 + g * 256 + b
                        when {
                            value == 1 shl 23 -> 0.0
                            value > 1 shl 23 ->
                                (value - (1 shl 24)) * 0.01
                            else -> value * 0.01
                        }
                    }
                    TERRARIUM -> r * 256.0 + g + b / 256.0 - 32_768.0
                }
            }
        }

        /** GSI covers Japan; terrarium is the fallback elsewhere. */
        fun sourceFor(center: GeoPoint): TileSource =
            if (center.lat in 20.0..46.5 && center.lon in 122.0..154.5) {
                TileSource.GSI
            } else {
                TileSource.TERRARIUM
            }

        /** Web-mercator tile coordinates as fractions at [zoom]. */
        fun tileFraction(
            lat: Double,
            lon: Double,
            zoom: Int,
        ): Pair<Double, Double> {
            val scale = (1 shl zoom).toDouble()
            val x = (lon + 180.0) / 360.0 * scale
            val latRad = Math.toRadians(lat.coerceIn(-85.05, 85.05))
            val y = (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) /
                Math.PI) / 2.0 * scale
            return x to y
        }

        /**
         * Adaptive interval (#111): 20 m by default, 50 m for
         * large relief or a wide box, 10 m only for a narrow box
         * with modest relief. Flat ground yields no contours at
         * any interval, which is correct.
         */
        fun intervalFor(reliefMeters: Double, extentMeters: Double): Int =
            when {
                extentMeters > 1_200.0 || reliefMeters > 400.0 -> 50
                extentMeters <= 600.0 && reliefMeters <= 200.0 -> 10
                else -> 20
            }

        /**
         * Marching-squares contours of an elevation grid
         * (row 0 = north), chained into polylines, simplified,
         * and returned as [LayerKind.CONTOUR] ways around
         * [center]. Pure: tests feed synthetic terrain.
         */
        fun contoursFromGrid(
            elevations: Array<DoubleArray>,
            cellMeters: Double,
            center: GeoPoint,
            extentMeters: Double,
        ): GeneratedContours {
            val height = elevations.size
            val width = if (height == 0) 0 else elevations[0].size
            if (width < 2 || height < 2 || cellMeters <= 0.0) {
                return GeneratedContours(emptyList(), 0)
            }
            var lo = Double.POSITIVE_INFINITY
            var hi = Double.NEGATIVE_INFINITY
            for (row in elevations) {
                for (value in row) {
                    if (value.isNaN()) continue
                    lo = min(lo, value)
                    hi = max(hi, value)
                }
            }
            if (!lo.isFinite() || hi <= lo) {
                return GeneratedContours(emptyList(), 0)
            }
            val interval = intervalFor(hi - lo, extentMeters)
            val segments = mutableListOf<Pair<PointM, PointM>>()
            var level = ceil(lo / interval) * interval
            while (level <= hi) {
                for (y in 0 until height - 1) {
                    for (x in 0 until width - 1) {
                        addCellSegments(
                            elevations, x, y, level, cellMeters,
                            width, height, segments,
                        )
                    }
                }
                level += interval
            }
            val metersPerDegLon = METERS_PER_DEG_LAT *
                cos(Math.toRadians(center.lat)).coerceAtLeast(0.01)
            val lines = chainSegments(segments).mapNotNull { line ->
                val geo = line.map { point ->
                    GeoPoint(
                        center.lat + point.y / METERS_PER_DEG_LAT,
                        center.lon + point.x / metersPerDegLon,
                    )
                }
                val simplified = PolylineSimplifier.simplify(
                    geo, SIMPLIFY_TOLERANCE_METERS,
                    LayerBudget.MAX_POINTS_PER_LINE * 4,
                )
                if (simplified.size < 2) {
                    null
                } else {
                    RoadWay(
                        highway = "",
                        points = simplified,
                        kind = LayerKind.CONTOUR,
                    )
                }
            }
            return GeneratedContours(lines, interval)
        }

        private data class PointM(val x: Double, val y: Double)

        private fun addCellSegments(
            grid: Array<DoubleArray>,
            x: Int,
            y: Int,
            level: Double,
            cellMeters: Double,
            width: Int,
            height: Int,
            out: MutableList<Pair<PointM, PointM>>,
        ) {
            // Corners clockwise from north-west; NaN (nodata)
            // corners never cross, so contours stop at the edge
            // of the data instead of inventing a coastline cliff.
            val corners = arrayOf(
                Triple(x, y, grid[y][x]),
                Triple(x + 1, y, grid[y][x + 1]),
                Triple(x + 1, y + 1, grid[y + 1][x + 1]),
                Triple(x, y + 1, grid[y + 1][x]),
            )
            val crossings = mutableListOf<PointM>()
            for (i in 0 until 4) {
                val (x0, y0, v0) = corners[i]
                val (x1, y1, v1) = corners[(i + 1) % 4]
                if (v0.isNaN() || v1.isNaN()) continue
                if ((v0 < level && level <= v1) ||
                    (v1 < level && level <= v0)
                ) {
                    val t = (level - v0) / (v1 - v0)
                    val px = x0 + t * (x1 - x0)
                    val py = y0 + t * (y1 - y0)
                    crossings.add(
                        PointM(
                            (px - width / 2.0) * cellMeters,
                            (height / 2.0 - py) * cellMeters,
                        ),
                    )
                }
            }
            // Two crossings: one segment. Four (saddle): pair in
            // edge order, good enough at watch resolution.
            var i = 0
            while (i + 1 < crossings.size) {
                out.add(crossings[i] to crossings[i + 1])
                i += 2
            }
        }

        /** Joins segments sharing endpoints into polylines. */
        private fun chainSegments(
            segments: List<Pair<PointM, PointM>>,
        ): List<List<PointM>> {
            fun key(point: PointM): Pair<Long, Long> =
                Math.round(point.x) to Math.round(point.y)
            val byEndpoint = mutableMapOf<Pair<Long, Long>, MutableList<Int>>()
            segments.forEachIndexed { index, (a, b) ->
                byEndpoint.getOrPut(key(a)) { mutableListOf() }.add(index)
                byEndpoint.getOrPut(key(b)) { mutableListOf() }.add(index)
            }
            val used = BooleanArray(segments.size)
            val lines = mutableListOf<List<PointM>>()
            for (index in segments.indices) {
                if (used[index]) continue
                used[index] = true
                val line = ArrayDeque<PointM>()
                line.addLast(segments[index].first)
                line.addLast(segments[index].second)
                for (atHead in listOf(false, true)) {
                    while (true) {
                        val end = if (atHead) line.first() else line.last()
                        val next = byEndpoint[key(end)]
                            ?.firstOrNull { !used[it] } ?: break
                        used[next] = true
                        val (a, b) = segments[next]
                        val far = if (key(a) == key(end)) b else a
                        if (atHead) line.addFirst(far) else line.addLast(far)
                    }
                }
                if (line.size >= 2) lines.add(line.toList())
            }
            // Longest first: major contours survive the budget.
            return lines.sortedByDescending { it.size }
        }

        private fun fetchTilePixels(url: String): IntArray {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 5_000
            conn.readTimeout = 10_000
            conn.setRequestProperty("User-Agent", OverpassRoads.USER_AGENT)
            try {
                if (conn.responseCode != 200) {
                    throw IOException("HTTP ${conn.responseCode}")
                }
                val bitmap = conn.inputStream.use {
                    BitmapFactory.decodeStream(it)
                } ?: throw IOException("undecodable tile")
                if (bitmap.width != TILE_PIXELS ||
                    bitmap.height != TILE_PIXELS
                ) {
                    throw IOException("unexpected tile size")
                }
                val pixels = IntArray(TILE_PIXELS * TILE_PIXELS)
                bitmap.getPixels(
                    pixels, 0, TILE_PIXELS, 0, 0,
                    TILE_PIXELS, TILE_PIXELS,
                )
                return pixels
            } finally {
                conn.disconnect()
            }
        }
    }
}
