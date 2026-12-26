package com.ricky.mapsinstinct

/**
 * Detailed-map layers (issue #112), selected on the phone and
 * generated there; only the selected result is sent to the watch
 * (the watch never holds every layer, and switching layers means
 * a re-send -- the UI says so). Google-derived data stays limited
 * to the route line and destination: every layer here comes from
 * OpenStreetMap or from elevation tiles.
 *
 * [code] is the wire value in protocol version 4 (see
 * [RoutePayload]); [drawOrder] is the stacking order on the
 * monochrome watch screen, bottom first: contours, forest/water
 * outlines, waterways, roads/trails, rail/lifts/cliffs, point
 * markers, then the route line and current position on top.
 * Layers are told apart by line style (solid / dashed / dotted /
 * marker shape), never by colour.
 */
enum class LayerKind(
    val code: Int,
    val drawOrder: Int,
    /** Lower survives the shared point budget first. */
    val budgetPriority: Int,
) {
    ROAD(0, 3, 2),
    CONTOUR(1, 0, 5),
    FOREST_WATER_OUTLINE(2, 1, 6),
    WATERWAY(3, 2, 4),
    RAILWAY(4, 4, 3),
    LIFT(5, 4, 7),
    CLIFF(6, 4, 8),
    PEAK(7, 5, 0),
    HUT(8, 5, 0),
    DRINKING_WATER(9, 5, 1),
    ;

    val isPoint: Boolean
        get() = this == PEAK || this == HUT || this == DRINKING_WATER

    companion object {
        fun fromCode(code: Int): LayerKind? =
            entries.firstOrNull { it.code == code }
    }
}

/** User-selectable layer groups shown in the Android UI. */
enum class MapLayer(val label: String, val kinds: Set<LayerKind>) {
    ROADS("Roads & trails", setOf(LayerKind.ROAD)),
    CONTOURS("Contours", setOf(LayerKind.CONTOUR)),
    RAILWAY("Railway", setOf(LayerKind.RAILWAY)),
    WATERWAYS("Rivers & streams", setOf(LayerKind.WATERWAY)),
    FOREST_WATER(
        "Forest & water outline",
        setOf(LayerKind.FOREST_WATER_OUTLINE),
    ),
    POINTS(
        "Peaks, huts & water",
        setOf(LayerKind.PEAK, LayerKind.HUT, LayerKind.DRINKING_WATER),
    ),
    CLIFFS("Cliffs", setOf(LayerKind.CLIFF)),
    LIFTS("Lifts", setOf(LayerKind.LIFT)),
    ;

    companion object {
        /** The pre-#112 display: road underlay only. */
        val DEFAULT: Set<MapLayer> = setOf(ROADS)

        /** Stable persistence form (enum names, comma separated). */
        fun encode(selection: Set<MapLayer>): String =
            entries.filter { it in selection }.joinToString(",") { it.name }

        /** Unknown names are dropped; empty means no layers. */
        fun decode(encoded: String?): Set<MapLayer> {
            if (encoded == null) return DEFAULT
            if (encoded.isBlank()) return emptySet()
            val names = encoded.split(",").map { it.trim() }.toSet()
            return entries.filter { it.name in names }.toSet()
        }

        fun kindsOf(selection: Set<MapLayer>): Set<LayerKind> =
            selection.flatMap { it.kinds }.toSet()
    }
}

/**
 * Shared point budget for every layer together (issue #111:
 * 600 points / at most 3 chunks by default; watch memory is not
 * the limit, transfer time and 300-400 drawn segments are).
 * Long lines are split before capping so one long contour is
 * thinned instead of dropped whole, point markers and roads
 * survive before contours/forest, and the result is returned in
 * draw order.
 */
object LayerBudget {
    const val MAX_TOTAL_POINTS = 600
    const val MAX_POINTS_PER_LINE = 60

    fun apply(
        lines: List<RoadWay>,
        maxTotalPoints: Int = MAX_TOTAL_POINTS,
    ): List<RoadWay> {
        val split = lines.flatMap { splitLine(it) }
            .filter { it.points.size >= if (it.kind.isPoint) 1 else 2 }
        val byPriority = split.indices.sortedWith(
            // Stable within a kind: callers order roads by class
            // and contours longest-first before the budget.
            compareBy({ split[it].kind.budgetPriority }, { it }),
        )
        val kept = mutableSetOf<Int>()
        var used = 0
        for (index in byPriority) {
            val size = split[index].points.size
            if (used + size <= maxTotalPoints) {
                kept.add(index)
                used += size
            }
        }
        return split.filterIndexed { index, _ -> index in kept }
            .sortedWith(
                compareBy({ it.kind.drawOrder }, { it.kind.code }),
            )
    }

    /** Splits a long line into overlapping-at-the-joint pieces. */
    fun splitLine(line: RoadWay): List<RoadWay> {
        if (line.kind.isPoint || line.points.size <= MAX_POINTS_PER_LINE) {
            return listOf(line)
        }
        val pieces = mutableListOf<RoadWay>()
        var start = 0
        while (start < line.points.size - 1) {
            val end = minOf(start + MAX_POINTS_PER_LINE, line.points.size)
            pieces.add(line.copy(points = line.points.subList(start, end)))
            if (end == line.points.size) break
            // Next piece starts at this piece's last point so the
            // drawn line has no gap at the joint.
            start = end - 1
        }
        return pieces
    }
}

/**
 * Attribution shown on the phone (issue #112; the watch shows the
 * short "(c)OSM"). Google attribution for the route itself
 * follows the #68 policy; the route line is the only
 * Google-derived part of the display.
 */
object MapAttribution {
    const val TEXT =
        "Map data (c) OpenStreetMap contributors (ODbL). " +
            "Contours: Geospatial Information Authority of Japan " +
            "(GSI) elevation tiles, processed for display " +
            "(https://maps.gsi.go.jp/development/ichiran.html); " +
            "outside Japan, Terrain Tiles on AWS " +
            "(https://registry.opendata.aws/terrain-tiles/), " +
            "processed for display. " +
            "Route and destination: Google."
}
