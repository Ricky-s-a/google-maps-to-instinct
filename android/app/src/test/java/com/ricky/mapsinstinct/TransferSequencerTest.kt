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

    /**
     * Starts the chunk [action] asks for and returns the next
     * pipelined send the sequencer issues (issue #47: the next
     * chunk is issued at send start, without waiting for the
     * delivery callback).
     */
    private fun start(
        sequencer: TransferSequencer,
        action: TransferSequencer.Action,
    ): TransferSequencer.Action {
        val send = action as TransferSequencer.Action.Send
        return sequencer.onSendStarted(send.index)
    }

    @Test
    fun pipelinesChunksWithoutWaitingForDeliveryCallbacks() {
        val sequencer = TransferSequencer(TRANSFER_ID, totalChunks = 4)
        var action = sequencer.start()
        assertEquals(TransferSequencer.Action.Send(0, 0), action)
        // Each send start immediately issues the next chunk after
        // the pacing delay; no SUCCESS callback has arrived yet.
        for (index in 0 until 3) {
            action = start(sequencer, action)
            assertEquals(
                TransferSequencer.Action.Send(index + 1, TransferSequencer.PACING_MS),
                action,
            )
        }
        // All 4 chunks are in flight / scheduled (window full).
        assertEquals(TransferSequencer.Action.None, start(sequencer, action))
        // Deliveries may complete in any order.
        assertEquals(TransferSequencer.Action.None, sequencer.onDeliverySuccess(2))
        assertEquals(TransferSequencer.Action.None, sequencer.onDeliverySuccess(0))
        assertEquals(TransferSequencer.Action.None, sequencer.onDeliverySuccess(3))
        assertEquals(
            TransferSequencer.Action.WaitGrace(TransferSequencer.ACK_GRACE_MS),
            sequencer.onDeliverySuccess(1),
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
    fun windowLimitsInFlightChunks() {
        val sequencer = TransferSequencer(
            TRANSFER_ID,
            totalChunks = TransferSequencer.WINDOW_SIZE + 2,
        )
        var action = sequencer.start()
        repeat(TransferSequencer.WINDOW_SIZE) {
            action = start(sequencer, action)
        }
        // Window is full: the last start issued nothing new beyond
        // the window, and chunk WINDOW_SIZE is only issued once a
        // delivery frees a slot.
        assertEquals(TransferSequencer.Action.None, action)
        assertEquals(
            TransferSequencer.Action.Send(
                TransferSequencer.WINDOW_SIZE,
                TransferSequencer.PACING_MS,
            ),
            sequencer.onDeliverySuccess(0),
        )
    }

    @Test
    fun completeAckDuringGraceConfirmsSuccessEarly() {
        val sequencer = TransferSequencer(TRANSFER_ID, totalChunks = 2)
        var action = sequencer.start()
        action = start(sequencer, action)
        assertEquals(TransferSequencer.Action.None, start(sequencer, action))
        assertEquals(TransferSequencer.Action.None, sequencer.onDeliverySuccess(0))
        action = sequencer.onDeliverySuccess(1)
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
        assertEquals(TransferSequencer.Action.None, start(sequencer, retry))
        assertTrue(
            sequencer.onDeliverySuccess(0) is TransferSequencer.Action.WaitGrace,
        )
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
            // Pipelined sends of chunks 1 and 2 are issued alongside;
            // this test only drives chunk 0's failures.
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
    fun ackReportingMissingChunkDuringGraceResendsOnlyThatChunk() {
        val sequencer = TransferSequencer(TRANSFER_ID, totalChunks = 3)
        var action = sequencer.start()
        repeat(3) { action = start(sequencer, action) }
        assertEquals(TransferSequencer.Action.None, action)
        repeat(3) { sequencer.onDeliverySuccess(it) }
        // Chunk 1 never reached the receiver; chunk 2 is buffered
        // there (issue #47), so only chunk 1 is re-sent.
        assertEquals(
            TransferSequencer.Action.Send(1, TransferSequencer.PACING_MS),
            sequencer.onAck(ack(chunkIndex = 2, nextExpectedIndex = 1)),
        )
        assertEquals(
            TransferSequencer.Action.None,
            start(sequencer, TransferSequencer.Action.Send(1, 0)),
        )
        assertTrue(
            sequencer.onDeliverySuccess(1) is TransferSequencer.Action.WaitGrace,
        )
        assertEquals(
            TransferSequencer.Action.FinishSuccess(watchConfirmed = true),
            sequencer.onAck(ack(chunkIndex = 2, nextExpectedIndex = 3, complete = true)),
        )
    }

    @Test
    fun ackReportingMissingChunkWhileOthersInFlightQueuesResend() {
        val sequencer = TransferSequencer(TRANSFER_ID, totalChunks = 3)
        var action = sequencer.start()
        action = start(sequencer, action) // chunk 0 in flight, 1 scheduled
        assertEquals(TransferSequencer.Action.None, sequencer.onDeliverySuccess(0))
        action = start(sequencer, action) // chunk 1 in flight, 2 scheduled
        // Watch says it is still missing chunk 0. The re-send is
        // queued behind the pipelined sends and issued as soon as
        // the window has room.
        assertEquals(
            TransferSequencer.Action.Send(0, TransferSequencer.PACING_MS),
            sequencer.onAck(ack(chunkIndex = 1, nextExpectedIndex = 0)),
        )
    }

    @Test
    fun normalAndStaleAcksDoNotDisturbPipelining() {
        val sequencer = TransferSequencer(TRANSFER_ID, totalChunks = 3)
        var action = sequencer.start()
        action = start(sequencer, action)
        assertEquals(TransferSequencer.Action.None, sequencer.onDeliverySuccess(0))
        // Normal progress ACK for chunk 0.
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
        action = start(sequencer, action)
        assertEquals(TransferSequencer.Action.None, start(sequencer, action))
        assertEquals(TransferSequencer.Action.None, sequencer.onDeliverySuccess(1))
        assertTrue(
            sequencer.onDeliverySuccess(2) is TransferSequencer.Action.WaitGrace,
        )
    }

    @Test
    fun validationFailureAckFailsTransfer() {
        val sequencer = TransferSequencer(TRANSFER_ID, totalChunks = 2)
        start(sequencer, sequencer.start())
        val failure = sequencer.onAck(ack(chunkIndex = 0, nextExpectedIndex = -1))
        assertTrue(failure is TransferSequencer.Action.Fail)
        assertTrue(sequencer.finished)
    }

    @Test
    fun ackResendLoopIsBoundedByTotalSendBudget() {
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
