package com.ricky.mapsinstinct

import java.util.concurrent.atomic.AtomicInteger

/**
 * Identifies the latest share so work from an older share cannot send
 * a route or update the status after a newer share arrives (issue #59).
 */
class ShareGenerationGate {
    private val generation = AtomicInteger(0)

    /** Starts work for a new share and returns its generation. */
    fun next(): Int = generation.incrementAndGet()

    /** Invalidates all work started so far without starting new work. */
    fun invalidate(): Int = generation.incrementAndGet()

    fun isCurrent(candidate: Int): Boolean = generation.get() == candidate
}
