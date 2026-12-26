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
 * Simple map preview of the most recent trip (issue #140):
 * the OSM road lines that were sent to the watch, drawn on a
 * bright panel inside a dimmer surround so the range available
 * on the watch is visible at a glance. The route line, when
 * present, is drawn thick on top with start/goal dots.
 *
 * This is a schematic of the sent data only; it does not fetch
 * map tiles and shows nothing outside the sent range.
 */
class TripMapPreviewView(context: Context) : View(context) {

    var snapshot: TripSnapshot? = null
        set(value) {
            field = value
            contentDescription = value?.let {
                "送信範囲の地図プレビュー。${it.summaryText()}"
            } ?: "送信範囲の地図プレビュー。まだ送信していません"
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
        val height = (width * 0.52f).toInt().coerceAtLeast(1)
        setMeasuredDimension(width, height)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val density = resources.displayMetrics.density
        val corner = 20f * density
        // Dim surround: outside the sent range.
        dimPaint.color = 0xFFD8D8D8.toInt()
        canvas.drawRoundRect(
            RectF(0f, 0f, width.toFloat(), height.toFloat()),
            corner, corner, dimPaint,
        )
        // Bright panel: the range sent to the watch.
        val insetX = width * 0.10f
        val insetY = height * 0.10f
        val panel = RectF(insetX, insetY, width - insetX, height - insetY)
        brightPaint.color = 0xFFFFFFFF.toInt()
        canvas.drawRoundRect(panel, corner, corner, brightPaint)

        val trip = snapshot ?: return
        val allPoints = trip.routePoints + trip.roads.flatMap { it.points }
        if (allPoints.isEmpty()) return

        val centerLat = allPoints.map { it.lat }.average()
        val metersPerDegLon = 111_320.0 * cos(Math.toRadians(centerLat))
        fun xMeters(point: GeoPoint): Double = point.lon * metersPerDegLon
        fun yMeters(point: GeoPoint): Double = point.lat * 111_320.0
        val minX = allPoints.minOf { xMeters(it) }
        val maxX = allPoints.maxOf { xMeters(it) }
        val minY = allPoints.minOf { yMeters(it) }
        val maxY = allPoints.maxOf { yMeters(it) }
        val spanX = max(maxX - minX, 1.0)
        val spanY = max(maxY - minY, 1.0)
        val pad = 14f * density
        val scale = min(
            (panel.width() - pad * 2) / spanX,
            (panel.height() - pad * 2) / spanY,
        ).toFloat()
        val originX = panel.centerX() - ((minX + maxX) / 2 * scale).toFloat()
        val originY = panel.centerY() + ((minY + maxY) / 2 * scale).toFloat()
        fun px(point: GeoPoint): Float =
            originX + (xMeters(point) * scale).toFloat()
        fun py(point: GeoPoint): Float =
            originY - (yMeters(point) * scale).toFloat()

        canvas.save()
        val clip = Path().apply {
            addRoundRect(panel, corner, corner, Path.Direction.CW)
        }
        canvas.clipPath(clip)

        for (road in trip.roads) {
            if (road.points.size < 2) {
                road.points.firstOrNull()?.let { point ->
                    dotPaint.color = 0xFF666666.toInt()
                    canvas.drawCircle(
                        px(point), py(point), 2.5f * density, dotPaint,
                    )
                }
                continue
            }
            roadPaint.color = when (road.kind) {
                LayerKind.CONTOUR -> 0xFFB08968.toInt()
                LayerKind.WATERWAY,
                LayerKind.FOREST_WATER_OUTLINE,
                -> 0xFF7FB3D5.toInt()
                LayerKind.RAILWAY, LayerKind.LIFT -> 0xFF999999.toInt()
                else -> 0xFF444444.toInt()
            }
            roadPaint.strokeWidth = 1.4f * density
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

        if (trip.hasRoute) {
            routePaint.color = 0xFF1A56DB.toInt()
            routePaint.strokeWidth = 4f * density
            val path = Path()
            trip.routePoints.forEachIndexed { index, point ->
                if (index == 0) {
                    path.moveTo(px(point), py(point))
                } else {
                    path.lineTo(px(point), py(point))
                }
            }
            canvas.drawPath(path, routePaint)
            dotPaint.color = 0xFF1A56DB.toInt()
            canvas.drawCircle(
                px(trip.routePoints.first()),
                py(trip.routePoints.first()),
                5f * density, dotPaint,
            )
            dotPaint.color = 0xFFD64545.toInt()
            canvas.drawCircle(
                px(trip.routePoints.last()),
                py(trip.routePoints.last()),
                5f * density, dotPaint,
            )
        }
        canvas.restore()
    }
}
