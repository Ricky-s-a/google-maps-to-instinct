package com.ricky.mapsinstinct

/**
 * Pure sequencing logic for sending payload chunks to the watch
 * (issues #24, #47).
 *
 * The watch acknowledgement cannot be relied on: Garmin Connect
 * Mobile has a known bug where watch -> phone
 * `Communications.transmit` messages never reach the companion app,
 * even though phone -> watch delivery works. The sender therefore
 * does not stop-and-wait on acknowledgements, and since issue #47
 * it does not stop-and-wait on `sendMessage` SUCCESS either: on a
 * real watch each chunk's SUCCESS callback took ~3.6 s (9 chunks,
 * 32.7 s of send time), so waiting for it before sending the next
 * chunk made the round-trip latency, not the data volume, the
 * bottleneck. Instead up to [WINDOW_SIZE] chunks are in flight at
 * once, paced by [PACING_MS] between send starts, and mailbox
 * delivery (SUCCESS) of every chunk is still what counts as
 * success. The watch receiver buffers out-of-order chunks and
 * deduplicates by chunk index (issue #47), so pipelined delivery
 * in any order reassembles correctly.
 *
 * Acknowledgements are still used when they do arrive:
 * - a complete acknowledgement finishes the transfer as
 *   watch-confirmed (early, without waiting out the grace period);
 * - an acknowledgement reporting a missing chunk queues a re-send
 *   of just that chunk (later chunks are buffered by the receiver,
 *   so they do not need re-sending);
 * - a validation-failure acknowledgement fails the transfer.
 *
 * After every chunk is delivered, the sender waits [ACK_GRACE_MS]
 * for a possible complete acknowledgement before reporting
 * (unconfirmed) success, so environments where ACKs work still
 * show confirmation. No acknowledgement within the grace period is
 * not an error.
 *
 * This class is deliberately free of Android / Connect IQ types so
 * the sequencing can be unit-tested. The caller executes the
 * returned [Action]s: [Action.Send] after its delay (calling
 * [onSendStarted] when the send actually starts, which may return
 * the next pipelined [Action.Send]), [Action.WaitGrace] by
 * scheduling [onGraceTimeout], and the terminal actions by
 * reporting the result.
 */
class TransferSequencer(
    private val transferId: Int,
    private val totalChunks: Int,
) {
    sealed interface Action {
        /** Send chunk [index] after [delayMs]. */
        data class Send(val index: Int, val delayMs: Long) : Action

        /** All chunks delivered; wait [delayMs] for a possible ACK. */
        data class WaitGrace(val delayMs: Long) : Action

        /** Terminal success; [watchConfirmed] if a complete ACK arrived. */
        data class FinishSuccess(val watchConfirmed: Boolean) : Action

        /** Terminal failure with a user-facing [message]. */
        data class Fail(val message: String) : Action

        /** Nothing to do; keep waiting for the next event. */
        data object None : Action
    }

    /** Next never-sent chunk index (== totalChunks once all started). */
    var nextIndex: Int = 0
        private set

    var totalSends: Int = 0
        private set

    var finished: Boolean = false
        private set

    /** Chunks whose send is scheduled but has not started yet. */
    private val scheduled = mutableSetOf<Int>()

    /** Chunks sent and waiting for their send-status callback. */
    private val inFlight = mutableSetOf<Int>()

    /** Chunks with a SUCCESS (mailbox delivery) callback. */
    private val delivered = mutableSetOf<Int>()

    /** Chunks queued for re-send (failure retry / ACK-reported gap). */
    private val resendQueue = ArrayDeque<Int>()

    /** Failed attempts per chunk, for the retry cap. */
    private val attempts = IntArray(totalChunks)

    /** Highest chunkIndex an acknowledgement has been seen for. */
    private var lastAckChunkIndex: Int = -1

    /** True while [index] is waiting for its send-status callback. */
    fun isInFlight(index: Int): Boolean = index in inFlight

    fun start(): Action {
        if (finished) return Action.None
        return nextSendAction(delayMs = 0) ?: Action.None
    }

    /**
     * Records that sending chunk [index] has actually started.
     * Returns the next pipelined [Action.Send] if the window has
     * room, a terminal [Action.Fail] if the total-send budget is
     * exhausted (guards against acknowledgement rewind loops), else
     * [Action.None].
     */
    fun onSendStarted(index: Int): Action {
        if (finished) return Action.None
        scheduled.remove(index)
        totalSends += 1
        if (totalSends > totalChunks * MAX_SENDS_PER_CHUNK + MAX_SENDS_SLACK) {
            return fail("Watch transfer did not converge; please share again.")
        }
        inFlight.add(index)
        return nextSendAction(delayMs = PACING_MS) ?: Action.None
    }

    /** `sendMessage` reported SUCCESS (mailbox delivery) for [index]. */
    fun onDeliverySuccess(index: Int): Action {
        if (finished || !inFlight.remove(index)) return Action.None
        delivered.add(index)
        attempts[index] = 0
        if (delivered.size >= totalChunks && resendQueue.isEmpty()) {
            return Action.WaitGrace(ACK_GRACE_MS)
        }
        // Only issue a new send here if the pacing chain has run
        // dry (window was full); otherwise the already-scheduled
        // send will issue the next one when it starts, keeping
        // send starts one pacing delay apart.
        if (scheduled.isNotEmpty()) return Action.None
        return nextSendAction(delayMs = PACING_MS) ?: Action.None
    }

    /**
     * `sendMessage` failed for [index]. Non-[retryable] failures
     * (message too large, invalid format/device) fail immediately;
     * retryable ones queue a re-send of the same chunk up to
     * [MAX_ATTEMPTS_PER_CHUNK] total attempts. A send-status timeout
     * is reported through here as retryable: the chunk may still
     * have been delivered, but the receiver deduplicates by index.
     * Other in-flight chunks keep going either way.
     */
    fun onDeliveryFailure(index: Int, retryable: Boolean, message: String): Action {
        if (finished || !inFlight.remove(index)) return Action.None
        if (!retryable) return fail(message)
        attempts[index] += 1
        if (attempts[index] >= MAX_ATTEMPTS_PER_CHUNK) return fail(message)
        queueResend(index)
        return nextSendAction(delayMs = RETRY_DELAY_MS) ?: Action.None
    }

    /** A watch acknowledgement arrived (bonus signal; see class doc). */
    fun onAck(ack: RoutePayload.WatchAck): Action {
        if (finished || ack.transferId != transferId) return Action.None
        if (ack.nextExpectedIndex < 0) {
            return fail("Watch could not assemble the route; please share again.")
        }
        if (ack.complete && ack.nextExpectedIndex >= totalChunks) {
            finished = true
            return Action.FinishSuccess(watchConfirmed = true)
        }
        if (ack.chunkIndex < lastAckChunkIndex) return Action.None
        lastAckChunkIndex = ack.chunkIndex
        val missing = ack.nextExpectedIndex
        if (missing >= totalChunks) return Action.None
        // Normal progress, or the missing chunk is already on its
        // way: nothing to change. A stale ACK for an older chunk
        // also lands here, because by the time it arrives the chunk
        // it calls missing has usually been delivered already; if
        // it truly is missing, queueing one duplicate re-send is
        // harmless (the receiver deduplicates).
        if (missing in inFlight || missing in scheduled) return Action.None
        if (missing >= nextIndex && missing !in delivered) return Action.None
        // The watch is missing a chunk we already delivered to the
        // mailbox. Later chunks are buffered by the receiver, so
        // re-sending just this one is enough.
        delivered.remove(missing)
        queueResend(missing)
        return nextSendAction(delayMs = PACING_MS) ?: Action.None
    }

    /** The post-delivery acknowledgement grace period elapsed. */
    fun onGraceTimeout(): Action {
        if (finished) return Action.None
        if (delivered.size < totalChunks || resendQueue.isNotEmpty() ||
            inFlight.isNotEmpty() || scheduled.isNotEmpty()
        ) {
            return Action.None
        }
        finished = true
        return Action.FinishSuccess(watchConfirmed = false)
    }

    private fun queueResend(index: Int) {
        if (index !in resendQueue && index !in scheduled && index !in inFlight) {
            resendQueue.addLast(index)
        }
    }

    /**
     * Issues the next [Action.Send] if the in-flight window has
     * room: queued re-sends first, then never-sent chunks in order.
     */
    private fun nextSendAction(delayMs: Long): Action.Send? {
        if (finished) return null
        if (scheduled.size + inFlight.size >= WINDOW_SIZE) return null
        val index = when {
            resendQueue.isNotEmpty() -> resendQueue.removeFirst()
            nextIndex < totalChunks -> nextIndex++
            else -> return null
        }
        scheduled.add(index)
        return Action.Send(index, delayMs)
    }

    private fun fail(message: String): Action {
        finished = true
        return Action.Fail(message)
    }

    companion object {
        /**
         * Chunks allowed in flight (scheduled + sent) at once
         * (issue #47). The receiver buffers out-of-order chunks,
         * so the window only needs to stay small enough not to
         * flood Garmin Connect Mobile's mailbox queue; 4 covers a
         * typical 3-5 chunk transfer in one wave.
         */
        const val WINDOW_SIZE = 4

        /**
         * Pause between send starts. With pipelining this no
         * longer gates on the ~3.6 s SUCCESS round-trip; it just
         * spreads the sendMessage calls so Garmin Connect Mobile
         * can queue them in order.
         */
        const val PACING_MS = 150L

        /**
         * Wait after the final chunk for a complete ACK (bonus).
         * ACKs are known not to arrive in the current Garmin
         * Connect Mobile (issue #24), so this wait was a fixed
         * 3 s tax on every share before the success text showed;
         * 1 s still lets a working ACK confirm and lets a
         * missing-chunk ACK queue a re-send, at a third of the cost.
         */
        const val ACK_GRACE_MS = 1_000L

        const val RETRY_DELAY_MS = 1_000L
        const val MAX_ATTEMPTS_PER_CHUNK = 3
        const val MAX_SENDS_PER_CHUNK = 4
        const val MAX_SENDS_SLACK = 10
    }
}
