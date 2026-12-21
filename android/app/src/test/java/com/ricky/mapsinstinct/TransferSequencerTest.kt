package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferSequencerTest {

    private fun ack(
        chunkIndex: Int,
        nextExpectedIndex: Int,
        complete: Boolean = false,
        transferId: Int = TRANSFER_ID,
    ) = RoutePayload.WatchAck(transferId, chunkIndex, nextExpectedIndex, complete)

    /** Drives one successful send of the chunk [action] asks for. */
    private fun deliver(
        sequencer: TransferSequencer,
        action: TransferSequencer.Action,
    ): TransferSequencer.Action {
        val send = action as TransferSequencer.Action.Send
        assertEquals(TransferSequencer.Action.None, sequencer.onSendStarted(send.index))
        return sequencer.onDeliverySuccess(send.index)
    }

    @Test
    fun sendsChunksInOrderWithPacingAndSucceedsWithoutAnyAck() {
        val sequencer = TransferSequencer(TRANSFER_ID, totalChunks = 4)
        var action = sequencer.start()
        assertEquals(TransferSequencer.Action.Send(0, 0), action)
        for (index in 0 until 3) {
            action = deliver(sequencer, action)
            assertEquals(
                TransferSequencer.Action.Send(index + 1, TransferSequencer.PACING_MS),
                action,
            )
        }
        action = deliver(sequencer, action)
        assertEquals(
            TransferSequencer.Action.WaitGrace(TransferSequencer.ACK_GRACE_MS),
            action,
        )
        // No acknowledgement ever arrives (issue #24): still success,
        // just unconfirmed.
        assertEquals(
            TransferSequencer.Action.FinishSuccess(watchConfirmed = false),
            sequencer.onGraceTimeout(),
        )
        assertTrue(sequencer.finished)
        assertEquals(4, sequencer.totalSends)
    }

    @Test
    fun completeAckDuringGraceConfirmsSuccessEarly() {
        val sequencer = TransferSequencer(TRANSFER_ID, totalChunks = 2)
        var action = deliver(sequencer, sequencer.start())
        action = deliver(sequencer, action)
        assertTrue(action is TransferSequencer.Action.WaitGrace)
        assertEquals(
            TransferSequencer.Action.FinishSuccess(watchConfirmed = true),
            sequencer.onAck(ack(chunkIndex = 1, nextExpectedIndex = 2, complete = true)),
        )
        // The grace timer firing afterwards is a no-op.
        assertEquals(TransferSequencer.Action.None, sequencer.onGraceTimeout())
    }

    @Test
    fun completeAckWhileSendInFlightFinishesConfirmed() {
        val sequencer = TransferSequencer(TRANSFER_ID, totalChunks = 1)
        val send = sequencer.start() as TransferSequencer.Action.Send
        sequencer.onSendStarted(send.index)
        assertEquals(
            TransferSequencer.Action.FinishSuccess(watchConfirmed = true),
            sequencer.onAck(ack(chunkIndex = 0, nextExpectedIndex = 1, complete = true)),
        )
        // A late delivery callback must not resurrect the transfer.
        assertEquals(TransferSequencer.Action.None, sequencer.onDeliverySuccess(0))
    }

    @Test
    fun retryableDeliveryFailureResendsSameChunkThenSucceeds() {
        val sequencer = TransferSequencer(TRANSFER_ID, totalChunks = 1)
        val send = sequencer.start() as TransferSequencer.Action.Send
        sequencer.onSendStarted(send.index)
        // Also covers the send-status timeout path, which the caller
        // reports as a retryable failure.
        val retry = sequencer.onDeliveryFailure(0, retryable = true, message = "boom")
        assertEquals(
            TransferSequencer.Action.Send(0, TransferSequencer.RETRY_DELAY_MS),
            retry,
        )
        val action = deliver(sequencer, retry)
        assertTrue(action is TransferSequencer.Action.WaitGrace)
        assertEquals(
            TransferSequencer.Action.FinishSuccess(watchConfirmed = false),
            sequencer.onGraceTimeout(),
        )
        assertEquals(2, sequencer.totalSends)
    }

    @Test
    fun deliveryFailureExhaustsAttemptsAndFails() {
        val sequencer = TransferSequencer(TRANSFER_ID, totalChunks = 3)
        var action = sequencer.start()
        repeat(TransferSequencer.MAX_ATTEMPTS_PER_CHUNK) { attempt ->
            val send = action as TransferSequencer.Action.Send
            sequencer.onSendStarted(send.index)
            action = sequencer.onDeliveryFailure(0, retryable = true, message = "nope")
            if (attempt < TransferSequencer.MAX_ATTEMPTS_PER_CHUNK - 1) {
                assertTrue(action is TransferSequencer.Action.Send)
            }
        }
        assertEquals(TransferSequencer.Action.Fail("nope"), action)
        assertTrue(sequencer.finished)
    }

    @Test
    fun nonRetryableDeliveryFailureFailsImmediately() {
        val sequencer = TransferSequencer(TRANSFER_ID, totalChunks = 3)
        val send = sequencer.start() as TransferSequencer.Action.Send
        sequencer.onSendStarted(send.index)
        assertEquals(
            TransferSequencer.Action.Fail("too large"),
            sequencer.onDeliveryFailure(0, retryable = false, message = "too large"),
        )
    }

    @Test
    fun ackReportingMissingChunkRewindsDuringGrace() {
        val sequencer = TransferSequencer(TRANSFER_ID, totalChunks = 3)
        var action = sequencer.start()
        repeat(3) { action = deliver(sequencer, action) }
        assertTrue(action is TransferSequencer.Action.WaitGrace)
        // Chunk 1 never reached the receiver; chunk 2 was rejected
        // as out-of-order. The final chunk's ACK proves it.
        assertEquals(
            TransferSequencer.Action.Send(1, TransferSequencer.PACING_MS),
            sequencer.onAck(ack(chunkIndex = 2, nextExpectedIndex = 1)),
        )
        action = deliver(sequencer, TransferSequencer.Action.Send(1, 0))
        assertEquals(
            TransferSequencer.Action.Send(2, TransferSequencer.PACING_MS),
            action,
        )
        action = deliver(sequencer, action)
        assertTrue(action is TransferSequencer.Action.WaitGrace)
        assertEquals(
            TransferSequencer.Action.FinishSuccess(watchConfirmed = true),
            sequencer.onAck(ack(chunkIndex = 2, nextExpectedIndex = 3, complete = true)),
        )
    }

    @Test
    fun ackReportingMissingChunkWhileInFlightRewindsAfterDelivery() {
        val sequencer = TransferSequencer(TRANSFER_ID, totalChunks = 3)
        var action = sequencer.start()
        action = deliver(sequencer, action) // chunk 0 delivered
        val send = action as TransferSequencer.Action.Send
        sequencer.onSendStarted(send.index) // chunk 1 in flight
        // Watch says it is still missing chunk 0, so chunk 1 will be
        // rejected; rewind once its delivery resolves.
        assertEquals(
            TransferSequencer.Action.None,
            sequencer.onAck(ack(chunkIndex = 1, nextExpectedIndex = 0)),
        )
        assertEquals(
            TransferSequencer.Action.Send(0, TransferSequencer.PACING_MS),
            sequencer.onDeliverySuccess(1),
        )
    }

    @Test
    fun normalAndStaleAcksDoNotDisturbPacing() {
        val sequencer = TransferSequencer(TRANSFER_ID, totalChunks = 3)
        var action = deliver(sequencer, sequencer.start()) // chunk 0 done, pacing
        // Normal progress ACK for chunk 0.
        assertEquals(
            TransferSequencer.Action.None,
            sequencer.onAck(ack(chunkIndex = 0, nextExpectedIndex = 1)),
        )
        action = deliver(sequencer, action) // chunk 1 done, pacing
        // Delayed ACK for chunk 0 must not rewind over chunk 1.
        assertEquals(
            TransferSequencer.Action.None,
            sequencer.onAck(ack(chunkIndex = 0, nextExpectedIndex = 1)),
        )
        // ACK for another transfer (superseded share) is ignored.
        assertEquals(
            TransferSequencer.Action.None,
            sequencer.onAck(
                ack(chunkIndex = 2, nextExpectedIndex = 3, complete = true, transferId = 999),
            ),
        )
        action = deliver(sequencer, action)
        assertTrue(action is TransferSequencer.Action.WaitGrace)
    }

    @Test
    fun validationFailureAckFailsTransfer() {
        val sequencer = TransferSequencer(TRANSFER_ID, totalChunks = 2)
        deliver(sequencer, sequencer.start())
        val failure = sequencer.onAck(ack(chunkIndex = 0, nextExpectedIndex = -1))
        assertTrue(failure is TransferSequencer.Action.Fail)
        assertTrue(sequencer.finished)
    }

    @Test
    fun ackRewindLoopIsBoundedByTotalSendBudget() {
        val sequencer = TransferSequencer(TRANSFER_ID, totalChunks = 1)
        var action: TransferSequencer.Action = sequencer.start()
        var guard = 0
        while (action !is TransferSequencer.Action.Fail && guard < 100) {
            guard += 1
            when (action) {
                is TransferSequencer.Action.Send -> {
                    val started = sequencer.onSendStarted(action.index)
                    action = if (started is TransferSequencer.Action.Fail) {
                        started
                    } else {
                        sequencer.onDeliverySuccess(action.index)
                    }
                }
                is TransferSequencer.Action.WaitGrace ->
                    // Watch keeps claiming chunk 0 is missing.
                    action = sequencer.onAck(ack(chunkIndex = 0, nextExpectedIndex = 0))
                else -> break
            }
        }
        assertTrue(action is TransferSequencer.Action.Fail)
        assertTrue(sequencer.finished)
    }

    private companion object {
        const val TRANSFER_ID = 42
    }
}
