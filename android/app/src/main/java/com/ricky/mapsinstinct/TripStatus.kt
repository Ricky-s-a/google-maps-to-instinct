package com.ricky.mapsinstinct

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt

/** What the most recent phone -> watch transfer carried (#140). */
enum class TripKind(val label: String) {
    ROUTE("ルート"),
    GPX("GPXルート"),
    SURROUNDING_MAP("周辺地図"),
}

/**
 * Transfer state shown on the trip status card (issue #140).
 * Acknowledgements are only a bonus signal (issue #24), so a
 * mailbox-delivered transfer without a complete ACK is its own
 * state: sent, but the watch display is unconfirmed.
 */
enum class TripTransferState {
    /** Chunks are still being sent. */
    PENDING,

    /** Every chunk was delivered; no complete ACK came back. */
    SENT_UNCONFIRMED,

    /** A complete watch acknowledgement arrived. */
    COMPLETE,

    /** The transfer failed before completion. */
    FAILED,
}

/**
 * The most recent trip sent to the watch, kept so the entry
 * screen can show its status card and a map preview of the sent
 * range (issue #140). Road lines are the OSM underlay that was
 * actually sent, capped at the watch point budget; the route
 * line is empty for a surrounding map.
 */
data class TripSnapshot(
    val kind: TripKind,
    val sentAtMs: Long,
    val state: TripTransferState,
    val routePoints: List<GeoPoint>,
    val roads: List<RoadWay>,
    /** Route length, or 0 for a surrounding map. */
    val distanceMeters: Double,
    /** Coverage half-side for a surrounding map, else 0. */
    val radiusMeters: Int,
) {
    val hasRoute: Boolean get() = routePoints.size >= 2

    /** Widest extent of the sent data, in metres (0 when empty). */
    fun extentMeters(): Int {
        val points = routePoints + roads.flatMap { it.points }
        if (points.isEmpty()) return radiusMeters * 2
        val centerLat = points.map { it.lat }.average()
        val metersPerDegLon = 111_320.0 * cos(Math.toRadians(centerLat))
        val width = (points.maxOf { it.lon } - points.minOf { it.lon }) *
            metersPerDegLon
        val height = (points.maxOf { it.lat } - points.minOf { it.lat }) *
            111_320.0
        return max(width, height).roundToInt()
    }

    /** One-line summary under the card title. */
    fun summaryText(): String {
        val range = when {
            kind == TripKind.SURROUNDING_MAP && radiusMeters > 0 ->
                "ルートなし・約${formatKm(radiusMeters * 2.0)}四方"
            distanceMeters > 0 ->
                "${kind.label}・${formatKm(distanceMeters)}"
            else -> kind.label
        }
        return range
    }

    fun withState(newState: TripTransferState): TripSnapshot =
        copy(state = newState)

    /**
     * Compact single-string form for SharedPreferences. Points
     * travel as microdegree ints; road kinds keep their layer
     * code so the preview can shade layers like the watch.
     */
    fun encode(): String {
        fun pointsText(points: List<GeoPoint>): String =
            points.joinToString(";") {
                "${(it.lat * 1e6).roundToInt()},${(it.lon * 1e6).roundToInt()}"
            }
        val roadsText = roads.joinToString("|") { road ->
            "${road.kind.code}:${pointsText(road.points)}"
        }
        return listOf(
            "v1",
            kind.name,
            sentAtMs.toString(),
            state.name,
            distanceMeters.roundToInt().toString(),
            radiusMeters.toString(),
            pointsText(routePoints),
            roadsText,
        ).joinToString("\n")
    }

    companion object {
        fun decode(text: String?): TripSnapshot? {
            if (text.isNullOrBlank()) return null
            return try {
                val parts = text.split("\n")
                if (parts.size < 8 || parts[0] != "v1") return null
                fun parsePoints(raw: String): List<GeoPoint> =
                    if (raw.isBlank()) {
                        emptyList()
                    } else {
                        raw.split(";").map { pair ->
                            val (lat, lon) = pair.split(",")
                            GeoPoint(lat.toInt() / 1e6, lon.toInt() / 1e6)
                        }
                    }
                val roads = if (parts[7].isBlank()) {
                    emptyList()
                } else {
                    parts[7].split("|").map { raw ->
                        val kindCode = raw.substringBefore(":").toInt()
                        val kind = LayerKind.entries
                            .firstOrNull { it.code == kindCode }
                            ?: LayerKind.ROAD
                        RoadWay(
                            highway = "",
                            points = parsePoints(raw.substringAfter(":")),
                            kind = kind,
                        )
                    }
                }
                TripSnapshot(
                    kind = TripKind.valueOf(parts[1]),
                    sentAtMs = parts[2].toLong(),
                    state = TripTransferState.valueOf(parts[3]),
                    routePoints = parsePoints(parts[6]),
                    roads = roads,
                    distanceMeters = parts[4].toDouble(),
                    radiusMeters = parts[5].toInt(),
                )
            } catch (e: Exception) {
                // A corrupt or newer-format snapshot must not
                // break the entry screen; show the empty card.
                null
            }
        }
    }
}

private fun formatKm(meters: Double): String =
    if (meters >= 1000) {
        String.format(java.util.Locale.US, "%.1f km", meters / 1000)
    } else {
        "${meters.roundToInt()} m"
    }

/** Relative send time for the card header, e.g. たった今 / 12分前. */
internal fun tripAgeText(sentAtMs: Long, nowMs: Long): String {
    val ageMs = (nowMs - sentAtMs).coerceAtLeast(0)
    val minutes = ageMs / 60_000
    return when {
        minutes < 1 -> "たった今"
        minutes < 60 -> "${minutes}分前"
        minutes < 60 * 24 -> "${minutes / 60}時間前"
        else -> "${minutes / (60 * 24)}日前"
    }
}

/**
 * Maps a sender result message to the card state. The sender
 * reports progress ("Confirming with watch...") and exactly one
 * final message; success text carries whether a complete ACK
 * confirmed the watch display (issue #24).
 */
internal fun classifyTransferMessage(
    message: String,
): TripTransferState = when {
    message.contains("confirmed by watch") ->
        TripTransferState.COMPLETE
    message.contains("watch display unconfirmed") ->
        TripTransferState.SENT_UNCONFIRMED
    message.startsWith("Confirming") -> TripTransferState.PENDING
    message.startsWith("Error") -> TripTransferState.FAILED
    message.contains("sent to watch") ->
        TripTransferState.SENT_UNCONFIRMED
    else -> TripTransferState.FAILED
}

/** Banner headline + guidance for each transfer state. */
internal fun tripStateText(state: TripTransferState): Pair<String, String> =
    when (state) {
        TripTransferState.PENDING ->
            "時計へ送信中" to
                "スマホと時計を近づけたまま、少し待ってください。"
        TripTransferState.SENT_UNCONFIRMED ->
            "まだ時計で確認できていません" to
                "時計でアプリを開いてください。表示されれば完了です。"
        TripTransferState.COMPLETE ->
            "時計に入りました" to
                "明るい範囲は、時計でそのまま使えます。"
        TripTransferState.FAILED ->
            "送信できませんでした" to
                "時計でアプリを開き、スマホを近づけて送り直してください。"
    }
