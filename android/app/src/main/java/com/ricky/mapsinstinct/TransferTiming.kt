package com.ricky.mapsinstinct

import java.util.Locale

/** One measured phase of a share -> watch transfer (issue #35). */
data class PhaseTiming(val name: String, val elapsedMs: Long)

/**
 * Formats phase timings for the final status text, e.g.
 * "Timing: resolve 0.3s, route 0.8s, roads 2.1s, connect 0.5s,
 * send 1.2s (8 chunks), ack wait 1.0s, total 5.9s".
 * Pure and unit-tested; callers measure with a monotonic clock.
 */
fun formatTimingSummary(phases: List<PhaseTiming>, totalMs: Long): String {
    val parts = phases.map { "${it.name} ${formatSeconds(it.elapsedMs)}" } +
        "total ${formatSeconds(totalMs)}"
    return "Timing: " + parts.joinToString(", ")
}

fun formatSeconds(elapsedMs: Long): String =
    String.format(Locale.US, "%.1fs", elapsedMs.coerceAtLeast(0L) / 1000.0)
