package com.ricky.mapsinstinct

/**
 * Pure sequencing logic for sending payload chunks to the watch
 * (issue #24).
 *
 * The watch acknowledgement cannot be relied on: Garmin Connect
 * Mobile has a known bug where watch -> phone
 * `Communications.transmit` messages never reach the companion app,
 * even though phone -> watch delivery works. The sender therefore
 * does not stop-and-wait on acknowledgements. Instead it sends the
 * chunks strictly in order, paced, and treats a `sendMessage`
 * SUCCESS (delivery to the watch app mailbox) for every chunk as
 * success. The watch receiver reassembles sequentially and
 * deduplicates by chunk index, so in-order mailbox delivery is
 * enough for it to display the route.
 *
 * Acknowledgements are still used when they do arrive:
 * - a complete acknowledgement finishes the transfer as
 *   watch-confirmed (early, without waiting out the grace period);
 * - an acknowledgement reporting a missing earlier chunk rewinds
 *   the sender to that chunk (later chunks were rejected by the
 *   receiver, which does not buffer out-of-order chunks);
 * - a validation-failure acknowledgement fails the transfer.
 *
 * After the last chunk is delivered, the sender waits
 * [ACK_GRACE_MS] for a possible complete acknowledgement before
 * reporting (unconfirmed) success, so environments where ACKs work
 * still show confirmation. No acknowledgement within the grace
 * period is not an error.
 *
 * This class is deliberately free of Android / Connect IQ types so
 * the sequencing can be unit-tested. The caller executes the
 * returned [Action]s: [Action.Send] after its delay (calling
 * [onSendStarted] when the send actually starts), [Action.WaitGrace]
 * by scheduling [onGraceTimeout], and the terminal actions by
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

    /** Next chunk index to send (== totalChunks once all delivered). */
    var nextIndex: Int = 0
        private set

    /** Chunk currently being sent, or -1 between sends. */
    var inFlightIndex: Int = -1
        private set

    var totalSends: Int = 0
        private set

    var finished: Boolean = false
        private set

    /** Consecutive failed attempts for the current chunk. */
    private var attempt: Int = 0

    /** Highest chunkIndex an acknowledgement has been seen for. */
    private var lastAckChunkIndex: Int = -1

    /**
     * Rewind requested by an acknowledgement that arrived while a
     * (doomed, out-of-order) chunk was still in flight.
     */
    private var pendingRewind: Int? = null

    fun start(): Action {
        if (finished) return Action.None
        return Action.Send(0, 0)
    }

    /**
     * Records that sending chunk [index] has actually started.
     * Returns a terminal [Action.Fail] if the total-send budget is
     * exhausted (guards against acknowledgement rewind loops), else
     * [Action.None].
     */
    fun onSendStarted(index: Int): Action {
        if (finished) return Action.None
        totalSends += 1
        if (totalSends > totalChunks * MAX_SENDS_PER_CHUNK + MAX_SENDS_SLACK) {
            return fail("Watch transfer did not converge; please share again.")
        }
        inFlightIndex = index
        nextIndex = index
        return Action.None
    }

    /** `sendMessage` reported SUCCESS (mailbox delivery) for [index]. */
    fun onDeliverySuccess(index: Int): Action {
        if (finished || inFlightIndex != index) return Action.None
        inFlightIndex = -1
        attempt = 0
        val rewind = pendingRewind
        pendingRewind = null
        if (rewind != null && rewind <= index) {
            // The watch told us (via ACK) that it is missing an
            // earlier chunk; everything from there on was rejected
            // as out-of-order, so resend from the missing chunk.
            nextIndex = rewind
            return Action.Send(rewind, PACING_MS)
        }
        nextIndex = index + 1
        return if (nextIndex < totalChunks) {
            Action.Send(nextIndex, PACING_MS)
        } else {
            Action.WaitGrace(ACK_GRACE_MS)
        }
    }

    /**
     * `sendMessage` failed for [index]. Non-[retryable] failures
     * (message too large, invalid format/device) fail immediately;
     * retryable ones resend the same chunk up to
     * [MAX_ATTEMPTS_PER_CHUNK] total attempts. A send-status timeout
     * is reported through here as retryable: the chunk may still
     * have been delivered, but the receiver deduplicates by index.
     */
    fun onDeliveryFailure(index: Int, retryable: Boolean, message: String): Action {
        if (finished || inFlightIndex != index) return Action.None
        inFlightIndex = -1
        if (!retryable) return fail(message)
        attempt += 1
        if (attempt >= MAX_ATTEMPTS_PER_CHUNK) return fail(message)
        return Action.Send(index, RETRY_DELAY_MS)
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
        val highestSent = maxOf(inFlightIndex, nextIndex - 1)
        // An acknowledgement for an older chunk than the latest one
        // sent describes the receiver state before that chunk was
        // processed; acting on it would rewind over chunks that are
        // already on their way. Only the latest chunk's
        // acknowledgement can prove a chunk is really missing.
        if (ack.chunkIndex < highestSent) return Action.None
        // Normal progress: the watch expects the chunk we are about
        // to send (or the one already in flight). Nothing to change.
        if (missing > highestSent) return Action.None
        if (missing == inFlightIndex) return Action.None
        if (missing == nextIndex && inFlightIndex < 0) return Action.None
        // The watch is missing chunk `missing`, which we already
        // sent once. Chunks after it were rejected out-of-order.
        if (inFlightIndex >= 0) {
            pendingRewind = minOf(pendingRewind ?: missing, missing)
            return Action.None
        }
        attempt = 0
        nextIndex = missing
        return Action.Send(missing, PACING_MS)
    }

    /** The post-delivery acknowledgement grace period elapsed. */
    fun onGraceTimeout(): Action {
        if (finished) return Action.None
        if (inFlightIndex >= 0 || nextIndex < totalChunks) return Action.None
        finished = true
        return Action.FinishSuccess(watchConfirmed = false)
    }

    private fun fail(message: String): Action {
        finished = true
        return Action.Fail(message)
    }

    companion object {
        /**
         * Pause between a chunk's mailbox delivery and sending the
         * next one. `sendMessage` SUCCESS only proves Garmin Connect
         * Mobile accepted the message; the watch still has to drain
         * its mailbox and run the receiver, which rejects (does not
         * buffer) out-of-order chunks. Each chunk is 245 ints
         * (~1 KB serialized). 400 ms (the original value) made
         * pacing alone cost ~7 s on a maximal payload; 150 ms
         * still leaves the watch ample time to drain one message
         * before the next arrives and cuts that to ~2.7 s
         * (issue #35; verify on a real watch that no chunk is
         * dropped or reordered).
         */
        const val PACING_MS = 150L

        /**
         * Wait after the final chunk for a complete ACK (bonus).
         * ACKs are known not to arrive in the current Garmin
         * Connect Mobile (issue #24), so this wait was a fixed
         * 3 s tax on every share before the success text showed;
         * 1 s still lets a working ACK confirm and lets a
         * missing-chunk ACK rewind, at a third of the cost.
         */
        const val ACK_GRACE_MS = 1_000L

        const val RETRY_DELAY_MS = 1_000L
        const val MAX_ATTEMPTS_PER_CHUNK = 3
        const val MAX_SENDS_PER_CHUNK = 4
        const val MAX_SENDS_SLACK = 10
    }
}
