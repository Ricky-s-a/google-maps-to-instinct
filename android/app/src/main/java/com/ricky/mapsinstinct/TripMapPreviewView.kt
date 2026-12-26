package com.ricky.mapsinstinct

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

/**
 * What a [TripMapPreviewView] draws: OSM road lines, an optional
 * route line, and start / destination markers. Shared by the trip
 * status card (issue #140, sent data) and the place-search
 * confirmation screen (issue #150, preview before sending).
 */
data class MapPreviewData(
    val routePoints: List<GeoPoint> = emptyList(),
    val roads: List<RoadWay> = emptyList(),
    val startPoint: GeoPoint? = null,
    val destinationPoint: GeoPoint? = null,
    val description: String = "地図プレビュー",
) {
    val hasRoute: Boolean get() = routePoints.size >= 2
}

/**
 * Schematic map preview drawn from OSM road lines only; it does
 * not fetch map tiles and shows nothing outside the supplied
 * data. In the trip card the sent range is a bright panel inside
 * a dimmer surround so the range available on the watch is
 * visible at a glance. With [fullBleed] the map fills the whole
 * view (place confirmation, issue #150) and the route line is
 * drawn thick on top with start/goal markers.
 */
class TripMapPreviewView(context: Context) : View(context) {

    var snapshot: TripSnapshot? = null
        set(value) {
            field = value
            previewData = value?.let {
                MapPreviewData(
                    routePoints = it.routePoints,
                    roads = it.roads,
                    description = "送信範囲の地図プレビュー。${it.summaryText()}",
                )
            } ?: MapPreviewData(
                description = "送信範囲の地図プレビュー。まだ送信していません",
            )
        }

    var previewData: MapPreviewData = MapPreviewData()
        set(value) {
            field = value
            contentDescription = value.description
            invalidate()
        }

    /** True on the place confirmation screen: map fills the view. */
    var fullBleed: Boolean = false

    /**
     * Fractions of the height hidden behind the top bar / bottom
     * sheet in full-bleed mode; the route is fitted into the
     * visible band between them instead of under the sheet.
     */
    var visibleTopFraction: Float = 0f
    var visibleBottomFraction: Float = 0f
        set(value) {
            field = value
            requestLayout()
            invalidate()
        }

    private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val brightPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val roadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val routePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = if (fullBleed) {
            // Fill whatever the parent gives (the whole screen
            // behind the top bar and bottom sheet).
            MeasureSpec.getSize(heightMeasureSpec).coerceAtLeast(1)
        } else {
            (width * 0.52f).toInt().coerceAtLeast(1)
        }
        setMeasuredDimension(width, height)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val density = resources.displayMetrics.density
        val corner = if (fullBleed) 0f else 20f * density
        // Dim surround: outside the sent range (trip card only).
        dimPaint.color = if (fullBleed) {
            0xFFF2F0E9.toInt()
        } else {
            0xFFD8D8D8.toInt()
        }
        canvas.drawRoundRect(
            RectF(0f, 0f, width.toFloat(), height.toFloat()),
            corner, corner, dimPaint,
        )
        // Bright panel: the range sent to the watch. Full-bleed
        // previews use the whole view as the panel.
        val panel = if (fullBleed) {
            RectF(0f, 0f, width.toFloat(), height.toFloat())
        } else {
            val insetX = width * 0.10f
            val insetY = height * 0.10f
            RectF(insetX, insetY, width - insetX, height - insetY)
        }
        brightPaint.color = if (fullBleed) {
            0xFFF2F0E9.toInt()
        } else {
            0xFFFFFFFF.toInt()
        }
        canvas.drawRoundRect(panel, corner, corner, brightPaint)

        val data = previewData
        val markers = listOfNotNull(data.startPoint, data.destinationPoint)
        val allPoints = data.routePoints +
            data.roads.flatMap { it.points } + markers
        if (allPoints.isEmpty()) return

        // Full-bleed previews fit the route (roads may crop at
        // the edges, like a real map); the trip card fits the
        // whole sent range so its extent stays readable.
        val fitPoints = if (fullBleed && data.routePoints.size >= 2) {
            data.routePoints + markers
        } else {
            allPoints
        }
        val centerLat = fitPoints.map { it.lat }.average()
        val metersPerDegLon = 111_320.0 * cos(Math.toRadians(centerLat))
        fun xMeters(point: GeoPoint): Double = point.lon * metersPerDegLon
        fun yMeters(point: GeoPoint): Double = point.lat * 111_320.0
        val minX = fitPoints.minOf { xMeters(it) }
        val maxX = fitPoints.maxOf { xMeters(it) }
        val minY = fitPoints.minOf { yMeters(it) }
        val maxY = fitPoints.maxOf { yMeters(it) }
        // A lone destination marker still gets a readable scale
        // instead of zooming to a single point.
        val minSpan = if (fullBleed) 600.0 else 1.0
        val spanX = max(maxX - minX, minSpan)
        val spanY = max(maxY - minY, minSpan)
        val pad = (if (fullBleed) 36f else 14f) * density
        val visibleTop = panel.top + panel.height() * visibleTopFraction
        val visibleBottom =
            panel.bottom - panel.height() * visibleBottomFraction
        val visibleHeight = max(visibleBottom - visibleTop, 1f)
        val scale = min(
            (panel.width() - pad * 2) / spanX,
            (visibleHeight - pad * 2) / spanY,
        ).toFloat()
        val originX = panel.centerX() - ((minX + maxX) / 2 * scale).toFloat()
        val originY = (visibleTop + visibleBottom) / 2 +
            ((minY + maxY) / 2 * scale).toFloat()
        fun px(point: GeoPoint): Float =
            originX + (xMeters(point) * scale).toFloat()
        fun py(point: GeoPoint): Float =
            originY - (yMeters(point) * scale).toFloat()

        canvas.save()
        val clip = Path().apply {
            addRoundRect(panel, corner, corner, Path.Direction.CW)
        }
        canvas.clipPath(clip)

        // Full-bleed roads get a casing pass under a class
        // coloured fill (issue #152): pale minor streets on a
        // pale background were nearly invisible, so the preview
        // looked empty even where roads had been fetched. The
        // trip card keeps its single dark pass: it shows the
        // sparse data actually sent to the watch.
        val passes = if (fullBleed) listOf(true, false) else listOf(false)
        for (casing in passes) {
            for (road in data.roads) {
                if (road.points.size < 2) {
                    if (!casing) {
                        road.points.firstOrNull()?.let { point ->
                            dotPaint.color = 0xFF666666.toInt()
                            canvas.drawCircle(
                                px(point), py(point),
                                2.5f * density, dotPaint,
                            )
                        }
                    }
                    continue
                }
                val minor = road.highway in setOf(
                    "footway", "path", "track", "steps", "cycleway",
                )
                if (casing && minor) continue
                roadPaint.color = when {
                    casing -> 0xFFB9B2A4.toInt()
                    road.kind == LayerKind.CONTOUR ->
                        0xFFB08968.toInt()
                    road.kind == LayerKind.WATERWAY ||
                        road.kind == LayerKind.FOREST_WATER_OUTLINE ->
                        0xFF7FB3D5.toInt()
                    road.kind == LayerKind.RAILWAY ||
                        road.kind == LayerKind.LIFT ->
                        0xFF8A8A8A.toInt()
                    fullBleed -> when (road.highway) {
                        "motorway", "trunk", "primary" ->
                            0xFFF2B04A.toInt()
                        "secondary", "tertiary" ->
                            0xFFF7D08A.toInt()
                        "footway", "path", "track", "steps" ->
                            0xFFCFC6B4.toInt()
                        else -> 0xFFFFFFFF.toInt()
                    }
                    else -> 0xFF444444.toInt()
                }
                val baseWidth = if (!fullBleed) {
                    1.4f
                } else {
                    when (road.highway) {
                        "motorway", "trunk", "primary" -> 7f
                        "secondary", "tertiary" -> 5.5f
                        "unclassified", "residential" -> 4.5f
                        "living_street", "pedestrian",
                        "cycleway" -> 3.5f
                        else -> 2f
                    }
                }
                roadPaint.strokeWidth =
                    (baseWidth + if (casing) 2f else 0f) * density
                val path = Path()
                road.points.forEachIndexed { index, point ->
                    if (index == 0) {
                        path.moveTo(px(point), py(point))
                    } else {
                        path.lineTo(px(point), py(point))
                    }
                }
                canvas.drawPath(path, roadPaint)
            }
        }

        if (data.hasRoute) {
            val path = Path()
            data.routePoints.forEachIndexed { index, point ->
                if (index == 0) {
                    path.moveTo(px(point), py(point))
                } else {
                    path.lineTo(px(point), py(point))
                }
            }
            if (fullBleed) {
                // White casing so the route stays readable over
                // pale roads.
                routePaint.color = 0xFFFFFFFF.toInt()
                routePaint.strokeWidth = 9f * density
                canvas.drawPath(path, routePaint)
            }
            routePaint.color = 0xFF1A56DB.toInt()
            routePaint.strokeWidth = (if (fullBleed) 5.5f else 4f) * density
            canvas.drawPath(path, routePaint)
        }
        // Start marker: route head, or the origin when no route
        // could be computed yet.
        val start = data.routePoints.firstOrNull() ?: data.startPoint
        if (start != null) {
            drawMarker(canvas, px(start), py(start), 0xFF1A56DB.toInt(), density)
        }
        // Destination marker: route tail, or the searched place.
        val goal = data.destinationPoint ?: data.routePoints.lastOrNull()
        if (goal != null && (data.hasRoute || data.destinationPoint != null)) {
            drawMarker(canvas, px(goal), py(goal), 0xFFD64545.toInt(), density)
        }
        canvas.restore()
    }

    /** Filled dot with a white ring, readable over roads/route. */
    private fun drawMarker(
        canvas: Canvas,
        x: Float,
        y: Float,
        color: Int,
        density: Float,
    ) {
        val radius = (if (fullBleed) 8f else 5f) * density
        if (fullBleed) {
            dotPaint.color = 0xFFFFFFFF.toInt()
            canvas.drawCircle(x, y, radius + 2.5f * density, dotPaint)
        }
        dotPaint.color = color
        canvas.drawCircle(x, y, radius, dotPaint)
    }
}
