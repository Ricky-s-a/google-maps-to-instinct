package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Internal integration tests for [ConnectIqGarminRouteSender]
 * (issue #41): the real sender state machine and [TransferSequencer]
 * run against a fake Connect IQ SDK layer ([FakeConnectIqGateway])
 * and a fake scheduler/clock over virtual time, so the glue between
 * sequencing decisions and SDK calls (initialize -> device/app
 * lookup -> register -> open -> paced chunk sends -> ACK handling ->
 * unregister/shutdown) is verified without a watch.
 *
 * SDK callbacks are driven explicitly by each test; timers only fire
 * when the test advances virtual time.
 */
class GarminRouteSenderTest {

    @Test
    fun pipelinesChunksWithPacingAndSucceedsWithoutAck() {
        val harness = SenderHarness()
        // 500 route points -> 1006 payload ints -> 3 chunks.
        harness.send(
            pointCount = 500,
            priorTimings = listOf(PhaseTiming("resolve", 300)),
        )
        assertEquals(listOf("Connecting to watch..."), harness.results)
        assertEquals(listOf("initialize"), harness.gateway.calls)

        // SDK takes 0.5 s to become ready (connect phase).
        harness.scheduler.advanceBy(500)
        harness.readyAndSelectInstalled()
        val gateway = harness.gateway
        assertEquals(
            listOf(
                "initialize",
                "getConnectedDevices",
                "getApplicationInfo",
                "registerForDeviceEvents",
                "registerForAppEvents",
                "openApplication",
            ),
            gateway.calls,
        )
        // Watch app UUID from watch/manifest.xml, queried on the
        // connected device.
        assertEquals(1, gateway.applicationInfoRequests.size)
        assertEquals(
            "49055b3ce6bf4255b08d3799a5cb1a7b",
            gateway.applicationInfoRequests[0].applicationId,
        )
        assertSame(
            gateway.scriptedConnectedDevices[0],
            gateway.applicationInfoRequests[0].device,
        )
        assertEquals(
            "Opening Maps Route on Instinct 2X...",
            harness.results.last(),
        )

        harness.openPrompt()
        assertEquals(listOf(0), gateway.sentChunkIndices)
        // Chunk header: version, transferId, index, totalChunks,
        // totalInts, activityCode (Walk = 1).
        assertEquals(
            listOf(3, FIRST_TRANSFER_ID, 0, 3, 1006, 1),
            gateway.sentMessages[0].message.subList(0, 6),
        )
        assertSame(gateway.scriptedConnectedDevices[0], gateway.sentMessages[0].device)
        assertEquals("Sending route to watch... 1/3", harness.results.last())

        // Pipelining (issue #47): chunk 1 is issued one pacing
        // delay after chunk 0 started, without waiting for chunk
        // 0's delivery callback.
        harness.respondSend(0)
        harness.scheduler.advanceBy(TransferSequencer.PACING_MS - 1)
        assertEquals(listOf(0), gateway.sentChunkIndices)
        harness.scheduler.advanceBy(1)
        assertEquals(listOf(0, 1), gateway.sentChunkIndices)
        assertEquals(
            listOf(3, FIRST_TRANSFER_ID, 1, 3, 1006, 1),
            gateway.sentMessages[1].message.subList(0, 6),
        )

        harness.respondSend(1)
        harness.scheduler.advanceBy(TransferSequencer.PACING_MS)
        assertEquals(listOf(0, 1, 2), gateway.sentChunkIndices)
        harness.respondSend(2)
        assertEquals("Confirming with watch...", harness.results.last())

        // No ACK ever arrives (issue #24): unconfirmed success after
        // the grace period, not before.
        harness.scheduler.advanceBy(TransferSequencer.ACK_GRACE_MS - 1)
        assertTrue(harness.results.none { it.startsWith("Route sent") })
        harness.scheduler.advanceBy(1)
        val finalMessage = harness.results.last()
        assertTrue(
            finalMessage,
            finalMessage.startsWith("Route sent to watch: 500 points,"),
        )
        assertTrue(
            finalMessage,
            finalMessage.contains(
                "no roads found nearby, recording: Walk, " +
                    "auto-reroute off (no reroute key) " +
                    "(watch display unconfirmed; if nothing appears, update the watch app first and share again).",
            ),
        )
        assertEquals(
            "Timing: resolve 0.3s, connect 0.5s, send (3 chunks) 0.3s, " +
                "ack wait 1.0s, total 1.8s",
            finalMessage.lines()[1],
        )
        assertEquals(
            listOf(
                "Connecting to watch...",
                "Opening Maps Route on Instinct 2X...",
                "Sending route to watch... 1/3",
                "Sending route to watch... 2/3",
                "Sending route to watch... 3/3",
                "Confirming with watch...",
            ),
            harness.results.dropLast(1),
        )
        // Cleanup unregisters app then device events, then shuts down.
        assertEquals(
            listOf(
                "sendMessage",
                "unregisterForApplicationEvents",
                "unregisterForDeviceEvents",
                "shutdown",
            ),
            gateway.calls.takeLast(4),
        )
        assertEquals(1, gateway.shutdownCount)
        assertSame(
            gateway.registeredDevices[0],
            gateway.unregisteredDevices[0],
        )
        assertSame(gateway.registeredApps[0], gateway.unregisteredApps[0].second)

        // Nothing else happens afterwards.
        val resultCount = harness.results.size
        harness.scheduler.advanceBy(10_000)
        assertEquals(resultCount, harness.results.size)
        assertEquals(listOf(0, 1, 2), gateway.sentChunkIndices)
    }

    @Test
    fun completeAckDuringGraceConfirmsSuccessEarly() {
        val harness = SenderHarness()
        harness.send(pointCount = 250) // 2 chunks
        harness.driveToFirstChunk()
        harness.respondSend(0)
        harness.scheduler.advanceBy(TransferSequencer.PACING_MS)
        harness.respondSend(1)
        assertEquals("Confirming with watch...", harness.results.last())

        // A non-SUCCESS message status and a malformed ACK payload
        // are both ignored.
        harness.ack(
            chunkIndex = 1,
            nextExpectedIndex = 2,
            complete = true,
            status = ConnectIqMessageStatus.FAILURE_UNKNOWN,
        )
        harness.gateway.appEventListener!!.onMessageReceived(
            listOf("not an ack"),
            ConnectIqMessageStatus.SUCCESS,
        )
        harness.scheduler.pump()
        assertTrue(harness.results.none { it.startsWith("Route sent") })

        harness.ack(chunkIndex = 1, nextExpectedIndex = 2, complete = true)
        val finalMessage = harness.results.last()
        assertTrue(
            finalMessage,
            finalMessage.contains("(confirmed by watch)."),
        )
        // Confirmed immediately: no grace wait in the timing summary.
        assertTrue(finalMessage, finalMessage.contains("ack wait 0.0s"))
        assertEquals(1, harness.gateway.shutdownCount)

        // The cancelled grace timer does not report a second result.
        val resultCount = harness.results.size
        harness.scheduler.advanceBy(10_000)
        assertEquals(resultCount, harness.results.size)
    }

    @Test
    fun completeAckWhileChunkInFlightFinishesConfirmed() {
        val harness = SenderHarness()
        harness.send(pointCount = 2) // 1 chunk
        harness.driveToFirstChunk()
        harness.ack(chunkIndex = 0, nextExpectedIndex = 1, complete = true)
        assertTrue(
            harness.results.last(),
            harness.results.last().contains("(confirmed by watch)."),
        )
        // The late send-status callback must not resurrect anything.
        harness.respondSend(0)
        harness.scheduler.advanceBy(10_000)
        assertEquals(listOf(0), harness.gateway.sentChunkIndices)
        assertEquals(1, harness.gateway.shutdownCount)
    }

    @Test
    fun ackReportingMissingChunkDuringGraceResendsOnlyThatChunk() {
        val harness = SenderHarness()
        harness.send(pointCount = 500) // 3 chunks
        harness.driveToFirstChunk()
        harness.respondSend(0)
        harness.scheduler.advanceBy(TransferSequencer.PACING_MS)
        harness.respondSend(1)
        harness.scheduler.advanceBy(TransferSequencer.PACING_MS)
        harness.respondSend(2)
        assertEquals("Confirming with watch...", harness.results.last())

        // Watch is missing chunk 1; chunk 2 is buffered there
        // (issue #47), so only chunk 1 is re-sent, after pacing.
        harness.ack(chunkIndex = 2, nextExpectedIndex = 1)
        assertEquals(listOf(0, 1, 2), harness.gateway.sentChunkIndices)
        harness.scheduler.advanceBy(TransferSequencer.PACING_MS)
        assertEquals(listOf(0, 1, 2, 1), harness.gateway.sentChunkIndices)
        harness.respondSend(3)
        harness.ack(chunkIndex = 2, nextExpectedIndex = 3, complete = true)
        assertTrue(
            harness.results.last(),
            harness.results.last().contains("(confirmed by watch)."),
        )
    }

    @Test
    fun ackReportingMissingChunkWhileInFlightQueuesResend() {
        val harness = SenderHarness()
        harness.send(pointCount = 500) // 3 chunks
        harness.driveToFirstChunk()
        harness.respondSend(0)
        harness.scheduler.advanceBy(TransferSequencer.PACING_MS)
        assertEquals(listOf(0, 1), harness.gateway.sentChunkIndices)

        // Chunk 1 is in flight but the watch still misses chunk 0:
        // a re-send of chunk 0 is queued alongside the pipelined
        // chunk 2 (the receiver buffers out-of-order chunks).
        harness.ack(chunkIndex = 1, nextExpectedIndex = 0)
        assertEquals(listOf(0, 1), harness.gateway.sentChunkIndices)
        harness.scheduler.advanceBy(TransferSequencer.PACING_MS)
        assertEquals(listOf(0, 1, 2, 0), harness.gateway.sentChunkIndices)
    }

    @Test
    fun normalAndStaleAcksDoNotDisturbPacingTimer() {
        val harness = SenderHarness()
        harness.send(pointCount = 250) // 2 chunks
        harness.driveToFirstChunk()
        harness.respondSend(0)
        harness.scheduler.advanceBy(50)
        // Normal progress ACK, plus a complete ACK for another
        // (superseded) transfer: neither may reset the pacing timer
        // or finish this transfer.
        harness.ack(chunkIndex = 0, nextExpectedIndex = 1)
        harness.ack(
            chunkIndex = 1,
            nextExpectedIndex = 2,
            complete = true,
            transferId = FIRST_TRANSFER_ID + 999,
        )
        harness.scheduler.advanceBy(TransferSequencer.PACING_MS - 51)
        assertEquals(listOf(0), harness.gateway.sentChunkIndices)
        harness.scheduler.advanceBy(1)
        assertEquals(listOf(0, 1), harness.gateway.sentChunkIndices)

        harness.respondSend(1)
        harness.scheduler.advanceBy(TransferSequencer.ACK_GRACE_MS)
        assertTrue(
            harness.results.last(),
            harness.results.last()
                .contains("(watch display unconfirmed; if nothing appears, update the watch app first and share again)."),
        )
    }

    @Test
    fun validationFailureAckFailsAndCancelsPacing() {
        val harness = SenderHarness()
        harness.send(pointCount = 250) // 2 chunks
        harness.driveToFirstChunk()
        harness.respondSend(0)
        harness.ack(chunkIndex = 0, nextExpectedIndex = -1)
        assertTrue(
            harness.results.last(),
            harness.results.last().startsWith(
                "Watch could not assemble the route; please share again.",
            ),
        )
        harness.scheduler.advanceBy(10_000)
        assertEquals(listOf(0), harness.gateway.sentChunkIndices)
        assertEquals(1, harness.gateway.shutdownCount)
    }

    @Test
    fun surroundingMapSendsRouteLessPayload() {
        val harness = SenderHarness()
        harness.sendSurroundingMap()
        harness.driveToFirstChunk()
        // Chunk header activity code 0; stream starts with
        // routePointCount 0 and the 400 m coverage radius.
        val message = harness.gateway.sentMessages[0].message
        assertEquals(0, message[5])
        assertEquals(0, message[6])
        assertEquals(400, message[9])
        assertEquals("Sending map to watch... 1/1", harness.results.last())
        harness.respondSend(0)
        harness.scheduler.advanceBy(TransferSequencer.ACK_GRACE_MS)
        assertTrue(
            harness.results.last(),
            harness.results.last().startsWith(
                "Surrounding map sent to watch:",
            ),
        )
        assertTrue(harness.results.last().contains("no route, no recording"))
    }

    @Test
    fun retryableSendStatusRetriesSameChunkAfterDelay() {
        val harness = SenderHarness()
        harness.send(pointCount = 250) // 2 chunks
        harness.driveToFirstChunk()
        harness.respondSend(
            0,
            ConnectIqMessageStatus.FAILURE_DURING_TRANSFER,
        )
        assertEquals(listOf(0), harness.gateway.sentChunkIndices)
        // Chunk 1 pipelines out during the retry delay (issue #47).
        harness.scheduler.advanceBy(TransferSequencer.RETRY_DELAY_MS - 1)
        assertEquals(listOf(0, 1), harness.gateway.sentChunkIndices)
        harness.scheduler.advanceBy(1)
        // Same chunk resent after the retry delay.
        assertEquals(listOf(0, 1, 0), harness.gateway.sentChunkIndices)
        assertEquals(
            harness.gateway.sentMessages[0].message,
            harness.gateway.sentMessages[2].message,
        )
        assertEquals("Sending route to watch... 1/2", harness.results.last())

        harness.respondSend(1)
        harness.respondSend(2)
        harness.scheduler.advanceBy(TransferSequencer.ACK_GRACE_MS)
        assertTrue(harness.results.last().startsWith("Route sent to watch:"))
    }

    @Test
    fun retryableSendStatusExhaustsAttemptsAndFails() {
        val harness = SenderHarness()
        harness.send(pointCount = 2) // 1 chunk
        harness.driveToFirstChunk()
        repeat(TransferSequencer.MAX_ATTEMPTS_PER_CHUNK) { attempt ->
            harness.respondSend(
                attempt,
                ConnectIqMessageStatus.FAILURE_DEVICE_NOT_CONNECTED,
            )
            harness.scheduler.advanceBy(TransferSequencer.RETRY_DELAY_MS)
        }
        assertEquals(listOf(0, 0, 0), harness.gateway.sentChunkIndices)
        assertTrue(
            harness.results.last(),
            harness.results.last().startsWith(
                "Sending to the watch failed " +
                    "(FAILURE_DEVICE_NOT_CONNECTED). " +
                    "Check the watch connection and share again.",
            ),
        )
        harness.scheduler.advanceBy(10_000)
        assertEquals(listOf(0, 0, 0), harness.gateway.sentChunkIndices)
        assertEquals(1, harness.gateway.shutdownCount)
    }

    @Test
    fun nonRetryableSendStatusesFailImmediatelyWithoutRetry() {
        val statuses = listOf(
            ConnectIqMessageStatus.FAILURE_MESSAGE_TOO_LARGE,
            ConnectIqMessageStatus.FAILURE_INVALID_FORMAT,
            ConnectIqMessageStatus.FAILURE_UNSUPPORTED_TYPE,
            ConnectIqMessageStatus.FAILURE_INVALID_DEVICE,
        )
        for (status in statuses) {
            val harness = SenderHarness()
            harness.send(pointCount = 2)
            harness.driveToFirstChunk()
            harness.respondSend(0, status)
            assertTrue(
                "$status: ${harness.results.last()}",
                harness.results.last().startsWith(
                    "Watch rejected the route message ($status).",
                ),
            )
            harness.scheduler.advanceBy(10_000)
            assertEquals("$status", listOf(0), harness.gateway.sentChunkIndices)
            assertEquals("$status", 1, harness.gateway.shutdownCount)
        }
    }

    @Test
    fun sendMessageThrowingServiceUnavailableRetries() {
        val harness = SenderHarness()
        harness.configureGateway = { gateway ->
            gateway.sendErrors +=
                ConnectIqServiceUnavailableException("service down")
        }
        harness.send(pointCount = 250) // 2 chunks
        harness.driveToFirstChunk()
        // First attempt threw synchronously; chunk 1 pipelines out
        // and chunk 0 is retried after the delay (issue #47).
        assertEquals(listOf(0), harness.gateway.sentChunkIndices)
        assertTrue(harness.results.none { it.startsWith("Garmin Connect") })
        harness.scheduler.advanceBy(TransferSequencer.RETRY_DELAY_MS)
        assertEquals(listOf(0, 1, 0), harness.gateway.sentChunkIndices)

        harness.respondSend(1)
        harness.respondSend(2)
        harness.scheduler.advanceBy(TransferSequencer.ACK_GRACE_MS)
        assertTrue(harness.results.last().startsWith("Route sent to watch:"))
    }

    @Test
    fun sendMessageThrowingInvalidStateFailsImmediately() {
        val harness = SenderHarness()
        harness.configureGateway = { gateway ->
            gateway.sendErrors +=
                ConnectIqInvalidStateException("not ready")
        }
        harness.send(pointCount = 2)
        harness.driveToFirstChunk()
        assertTrue(
            harness.results.last(),
            harness.results.last().startsWith(
                "Garmin connection is not ready (not ready).",
            ),
        )
        harness.scheduler.advanceBy(10_000)
        assertEquals(listOf(0), harness.gateway.sentChunkIndices)
        assertEquals(1, harness.gateway.shutdownCount)
    }

    @Test
    fun sendStatusTimeoutRetriesAndLateStatusIsIgnored() {
        val harness = SenderHarness()
        harness.send(pointCount = 2) // 1 chunk
        harness.driveToFirstChunk()
        // First chunk gets the longer 30 s send-status timeout.
        harness.scheduler.advanceBy(29_999)
        assertEquals(listOf(0), harness.gateway.sentChunkIndices)
        harness.scheduler.advanceBy(1)
        // Timeout counts as a retryable failure: resend after the
        // retry delay, and a late status for the timed-out attempt
        // (nothing in flight now) is ignored.
        harness.respondSend(0)
        assertEquals(listOf(0), harness.gateway.sentChunkIndices)
        harness.scheduler.advanceBy(TransferSequencer.RETRY_DELAY_MS)
        assertEquals(listOf(0, 0), harness.gateway.sentChunkIndices)

        harness.respondSend(1)
        harness.scheduler.advanceBy(TransferSequencer.ACK_GRACE_MS)
        assertTrue(harness.results.last().startsWith("Route sent to watch:"))
    }

    @Test
    fun noConnectedWatchDistinguishesPairedFromUnpaired() {
        val device = FakeConnectIqDevice("Instinct 2X")
        val cases = listOf(
            // Paired but not connected.
            Triple(
                listOf<ConnectIqDeviceHandle>(device),
                null as Exception?,
                "Watch is paired but not connected. " +
                    "Bring it near the phone and try again.",
            ),
            // Nothing paired at all.
            Triple(
                emptyList(),
                null,
                "No Garmin watch is paired in Garmin Connect Mobile.",
            ),
            // Known-device lookup itself fails: treated as unpaired.
            Triple(
                emptyList(),
                ConnectIqServiceUnavailableException("down"),
                "No Garmin watch is paired in Garmin Connect Mobile.",
            ),
        )
        for ((knownDevices, knownError, expected) in cases) {
            val harness = SenderHarness()
            harness.configureGateway = { gateway ->
                gateway.scriptedConnectedDevices = emptyList()
                gateway.scriptedKnownDevices = knownDevices
                gateway.knownDevicesError = knownError
            }
            harness.send(pointCount = 2)
            harness.ready()
            assertTrue(
                harness.results.last(),
                harness.results.last().startsWith(expected),
            )
            assertEquals(
                listOf(
                    "initialize",
                    "getConnectedDevices",
                    "getKnownDevices",
                    "shutdown",
                ),
                harness.gateway.calls,
            )
            assertTrue(harness.gateway.sentMessages.isEmpty())
        }
    }

    @Test
    fun initializeErrorReportsGarminConnectMobileProblem() {
        val cases = listOf(
            ConnectIqSdkErrorStatus.GCM_NOT_INSTALLED to
                "Garmin Connect Mobile is not installed; " +
                "it is required to reach the watch.",
            ConnectIqSdkErrorStatus.GCM_UPGRADE_NEEDED to
                "Garmin Connect Mobile needs an upgrade " +
                "before it can reach the watch.",
            ConnectIqSdkErrorStatus.SERVICE_ERROR to
                "Could not connect to Garmin Connect Mobile (SERVICE_ERROR).",
        )
        for ((status, expected) in cases) {
            val harness = SenderHarness()
            harness.send(pointCount = 2)
            harness.gateway.sdkListener!!.onInitializeError(status)
            harness.scheduler.pump()
            assertTrue(
                "$status: ${harness.results.last()}",
                harness.results.last().startsWith(expected),
            )
            assertEquals(
                "$status",
                listOf("initialize", "shutdown"),
                harness.gateway.calls,
            )
            val resultCount = harness.results.size
            harness.scheduler.advanceBy(20_000)
            assertEquals("$status", resultCount, harness.results.size)
        }
    }

    @Test
    fun initializeThrowingRuntimeExceptionFails() {
        val harness = SenderHarness()
        harness.configureGateway = { gateway ->
            gateway.initializeError = RuntimeException("boom")
        }
        harness.send(pointCount = 2)
        assertEquals(
            listOf("Connecting to watch..."),
            harness.results.dropLast(1),
        )
        assertTrue(
            harness.results.last(),
            harness.results.last().startsWith(
                "Could not start Garmin connection (boom).",
            ),
        )
        assertEquals(1, harness.gateway.shutdownCount)
        val resultCount = harness.results.size
        harness.scheduler.advanceBy(20_000)
        assertEquals(resultCount, harness.results.size)
    }

    @Test
    fun initTimeoutFailsAndLateReadyIsIgnored() {
        val harness = SenderHarness()
        harness.send(pointCount = 2)
        harness.scheduler.advanceBy(14_999)
        assertEquals(listOf("Connecting to watch..."), harness.results)
        harness.scheduler.advanceBy(1)
        assertTrue(
            harness.results.last(),
            harness.results.last().startsWith(
                "Garmin Connect Mobile did not respond. " +
                    "Check that it is installed and the watch is connected.",
            ),
        )
        assertEquals(1, harness.gateway.shutdownCount)

        harness.ready()
        assertTrue("getConnectedDevices" !in harness.gateway.calls)
        val resultCount = harness.results.size
        harness.scheduler.advanceBy(10_000)
        assertEquals(resultCount, harness.results.size)
    }

    @Test
    fun getConnectedDevicesThrowingReportsError() {
        val cases = listOf(
            ConnectIqInvalidStateException("nope") to
                "Garmin connection is not ready (nope).",
            ConnectIqServiceUnavailableException("down") to
                "Garmin Connect Mobile service is unavailable. " +
                "Open Garmin Connect Mobile and try again.",
        )
        for ((error, expected) in cases) {
            val harness = SenderHarness()
            harness.configureGateway = { gateway ->
                gateway.connectedDevicesError = error
            }
            harness.send(pointCount = 2)
            harness.ready()
            assertTrue(
                harness.results.last(),
                harness.results.last().startsWith(expected),
            )
            assertTrue(harness.gateway.applicationInfoRequests.isEmpty())
            assertEquals(1, harness.gateway.shutdownCount)
        }
    }

    @Test
    fun appNotInstalledOnAnyCandidateFails() {
        for (status in listOf(
            ConnectIqAppStatus.NOT_INSTALLED,
            ConnectIqAppStatus.NOT_SUPPORTED,
        )) {
            val deviceA = FakeConnectIqDevice("Watch A")
            val deviceB = FakeConnectIqDevice("Watch B")
            val harness = SenderHarness()
            harness.configureGateway = { gateway ->
                gateway.scriptedConnectedDevices = listOf(deviceA, deviceB)
            }
            harness.send(pointCount = 2)
            harness.ready()
            // First candidate: SDK reports the app as not installed.
            harness.gateway.applicationInfoRequests[0].listener
                .onApplicationNotInstalled(
                    harness.gateway.applicationInfoRequests[0].applicationId,
                )
            harness.scheduler.pump()
            assertEquals(2, harness.gateway.applicationInfoRequests.size)
            assertSame(
                deviceB,
                harness.gateway.applicationInfoRequests[1].device,
            )
            // Second candidate: app info with a not-installed status.
            harness.selectInstalled(status = status)
            assertTrue(
                "$status: ${harness.results.last()}",
                harness.results.last().startsWith(
                    "Maps Route is not installed on the connected watch. " +
                        "Copy route.prg to GARMIN/APPS/ over USB first.",
                ),
            )
            assertTrue(harness.gateway.registeredDevices.isEmpty())
            assertTrue(harness.gateway.sentMessages.isEmpty())
            assertEquals(1, harness.gateway.shutdownCount)
        }
    }

    @Test
    fun unknownAppStatusIsFallbackAfterOtherCandidatesChecked() {
        val deviceA = FakeConnectIqDevice("Watch A")
        val deviceB = FakeConnectIqDevice("Watch B")
        val harness = SenderHarness()
        harness.configureGateway = { gateway ->
            gateway.scriptedConnectedDevices = listOf(deviceA, deviceB)
        }
        harness.send(pointCount = 2)
        harness.ready()
        harness.selectInstalled(status = ConnectIqAppStatus.UNKNOWN)
        // Still checking the next candidate before using the fallback.
        assertEquals(2, harness.gateway.applicationInfoRequests.size)
        assertTrue(harness.gateway.registeredDevices.isEmpty())
        harness.selectInstalled(status = ConnectIqAppStatus.NOT_INSTALLED)
        assertSame(deviceA, harness.gateway.openedDevice)
        harness.openPrompt()
        assertEquals(listOf(0), harness.gateway.sentChunkIndices)
        assertSame(deviceA, harness.gateway.sentMessages[0].device)
    }

    @Test
    fun installedAppOnLaterCandidatePreferredOverUnknownFallback() {
        val deviceA = FakeConnectIqDevice("Watch A")
        val deviceB = FakeConnectIqDevice("Watch B")
        val harness = SenderHarness()
        harness.configureGateway = { gateway ->
            gateway.scriptedConnectedDevices = listOf(deviceA, deviceB)
        }
        harness.send(pointCount = 2)
        harness.ready()
        harness.selectInstalled(status = ConnectIqAppStatus.UNKNOWN)
        harness.selectInstalled(status = ConnectIqAppStatus.INSTALLED)
        assertSame(deviceB, harness.gateway.openedDevice)
        harness.openPrompt()
        assertSame(deviceB, harness.gateway.sentMessages[0].device)
    }

    @Test
    fun appInfoTimeoutMovesToNextCandidateAndLateReplyIgnored() {
        val deviceA = FakeConnectIqDevice("Watch A")
        val deviceB = FakeConnectIqDevice("Watch B")
        val harness = SenderHarness()
        harness.configureGateway = { gateway ->
            gateway.scriptedConnectedDevices = listOf(deviceA, deviceB)
        }
        harness.send(pointCount = 2)
        harness.ready()
        assertEquals(1, harness.gateway.applicationInfoRequests.size)
        harness.scheduler.advanceBy(9_999)
        assertEquals(1, harness.gateway.applicationInfoRequests.size)
        harness.scheduler.advanceBy(1)
        assertEquals(2, harness.gateway.applicationInfoRequests.size)
        assertSame(deviceB, harness.gateway.applicationInfoRequests[1].device)

        harness.selectInstalled(status = ConnectIqAppStatus.INSTALLED)
        assertSame(deviceB, harness.gateway.openedDevice)
        // Late reply from the timed-out candidate changes nothing.
        harness.gateway.applicationInfoRequests[0].listener
            .onApplicationInfoReceived(
                FakeConnectIqApp(ConnectIqAppStatus.INSTALLED),
            )
        harness.scheduler.pump()
        assertEquals(
            1,
            harness.gateway.calls.count { it == "openApplication" },
        )
        harness.openPrompt()
        assertEquals(listOf(0), harness.gateway.sentChunkIndices)
        assertSame(deviceB, harness.gateway.sentMessages[0].device)
    }

    @Test
    fun appInfoThrowingReportsError() {
        val cases = listOf(
            ConnectIqInvalidStateException("nope") to
                "Garmin connection is not ready (nope).",
            ConnectIqServiceUnavailableException("down") to
                "Garmin Connect Mobile service is unavailable. " +
                "Open Garmin Connect Mobile and try again.",
        )
        for ((error, expected) in cases) {
            val harness = SenderHarness()
            harness.configureGateway = { gateway ->
                gateway.applicationInfoError = error
            }
            harness.send(pointCount = 2)
            harness.ready()
            assertTrue(
                harness.results.last(),
                harness.results.last().startsWith(expected),
            )
            assertTrue(harness.gateway.registeredDevices.isEmpty())
            assertTrue(harness.gateway.sentMessages.isEmpty())
            assertEquals(1, harness.gateway.shutdownCount)
        }
    }

    @Test
    fun registerEventsThrowingFailsBeforeOpen() {
        val deviceErrorHarness = SenderHarness()
        deviceErrorHarness.configureGateway = { gateway ->
            gateway.registerDeviceError =
                ConnectIqServiceUnavailableException("down")
        }
        deviceErrorHarness.send(pointCount = 2)
        deviceErrorHarness.readyAndSelectInstalled()
        assertTrue(
            deviceErrorHarness.results.last(),
            deviceErrorHarness.results.last().startsWith(
                "Garmin Connect Mobile service is unavailable.",
            ),
        )
        assertTrue("openApplication" !in deviceErrorHarness.gateway.calls)
        assertTrue(deviceErrorHarness.gateway.sentMessages.isEmpty())

        val appErrorHarness = SenderHarness()
        appErrorHarness.configureGateway = { gateway ->
            gateway.registerAppError =
                ConnectIqInvalidStateException("reg")
        }
        appErrorHarness.send(pointCount = 2)
        appErrorHarness.readyAndSelectInstalled()
        assertTrue(
            appErrorHarness.results.last(),
            appErrorHarness.results.last().startsWith(
                "Garmin connection is not ready (reg).",
            ),
        )
        // Device events were registered before app events failed.
        assertEquals(1, appErrorHarness.gateway.registeredDevices.size)
        assertTrue("openApplication" !in appErrorHarness.gateway.calls)
        assertTrue(appErrorHarness.gateway.sentMessages.isEmpty())
    }

    @Test
    fun openApplicationNotInstalledFailsWithoutSending() {
        val harness = SenderHarness()
        harness.send(pointCount = 2)
        harness.readyAndSelectInstalled()
        harness.openPrompt(
            status = ConnectIqOpenApplicationStatus.APP_IS_NOT_INSTALLED,
        )
        assertTrue(
            harness.results.last(),
            harness.results.last().startsWith(
                "Maps Route is not installed on the watch. " +
                    "Copy route.prg to GARMIN/APPS/ over USB first.",
            ),
        )
        harness.scheduler.advanceBy(10_000)
        assertTrue(harness.gateway.sentMessages.isEmpty())
        assertEquals(1, harness.gateway.shutdownCount)
        assertEquals(1, harness.gateway.unregisteredDevices.size)
    }

    @Test
    fun openTimeoutProceedsAndLateOpenResponseDoesNotResend() {
        val harness = SenderHarness()
        harness.send(pointCount = 2)
        harness.readyAndSelectInstalled()
        harness.scheduler.advanceBy(4_999)
        assertTrue(harness.gateway.sentMessages.isEmpty())
        harness.scheduler.advanceBy(1)
        assertEquals(listOf(0), harness.gateway.sentChunkIndices)
        // Late open response must not send chunk 0 again.
        harness.openPrompt()
        assertEquals(listOf(0), harness.gateway.sentChunkIndices)

        harness.respondSend(0)
        harness.scheduler.advanceBy(TransferSequencer.ACK_GRACE_MS)
        assertTrue(harness.results.last().startsWith("Route sent to watch:"))
    }

    @Test
    fun openThrowingInvalidStateStillProceedsToSend() {
        val harness = SenderHarness()
        harness.configureGateway = { gateway ->
            gateway.openError = ConnectIqInvalidStateException("x")
        }
        harness.send(pointCount = 2)
        harness.readyAndSelectInstalled()
        assertEquals(listOf(0), harness.gateway.sentChunkIndices)
        harness.respondSend(0)
        harness.scheduler.advanceBy(TransferSequencer.ACK_GRACE_MS)
        assertTrue(harness.results.last().startsWith("Route sent to watch:"))
    }

    @Test
    fun openThrowingServiceUnavailableFails() {
        val harness = SenderHarness()
        harness.configureGateway = { gateway ->
            gateway.openError =
                ConnectIqServiceUnavailableException("down")
        }
        harness.send(pointCount = 2)
        harness.readyAndSelectInstalled()
        assertTrue(
            harness.results.last(),
            harness.results.last().startsWith(
                "Garmin Connect Mobile service is unavailable. " +
                    "Open Garmin Connect Mobile and try again.",
            ),
        )
        harness.scheduler.advanceBy(10_000)
        assertTrue(harness.gateway.sentMessages.isEmpty())
        assertEquals(1, harness.gateway.shutdownCount)
    }

    @Test
    fun deviceDisconnectDuringTransferFails() {
        for (status in listOf(
            ConnectIqDeviceStatus.NOT_CONNECTED,
            ConnectIqDeviceStatus.NOT_PAIRED,
        )) {
            val harness = SenderHarness()
            harness.send(pointCount = 250) // 2 chunks
            harness.driveToFirstChunk()
            // A CONNECTED event is not a failure.
            harness.gateway.deviceEventListener!!.onDeviceStatusChanged(
                ConnectIqDeviceStatus.CONNECTED,
            )
            harness.scheduler.pump()
            assertTrue(
                harness.results.none {
                    it.startsWith("Watch disconnected")
                },
            )
            harness.gateway.deviceEventListener!!.onDeviceStatusChanged(status)
            harness.scheduler.pump()
            assertTrue(
                "$status: ${harness.results.last()}",
                harness.results.last().startsWith(
                    "Watch disconnected during transfer.",
                ),
            )
            // Late send status and timers change nothing.
            harness.respondSend(0)
            harness.scheduler.advanceBy(10_000)
            assertEquals(listOf(0), harness.gateway.sentChunkIndices)
            assertEquals(1, harness.gateway.shutdownCount)
            assertEquals(1, harness.gateway.unregisteredDevices.size)
        }
    }

    @Test
    fun supersedingSendStartsPendingAfterSdkShutdownCallback() {
        val harness = SenderHarness()
        harness.send(pointCount = 250) // transfer A, 2 chunks
        harness.driveToFirstChunk()
        val gatewayA = harness.gateway

        val resultsB = mutableListOf<String>()
        harness.send(pointCount = 2, sink = resultsB) // transfer B
        // A is shut down with a superseded result; B has not started
        // (no new gateway, no Connecting message) yet.
        assertTrue(
            harness.results.last(),
            harness.results.last().startsWith(
                "Route send superseded by a newer share.",
            ),
        )
        assertEquals(1, gatewayA.shutdownCount)
        assertEquals(1, gatewayA.unregisteredDevices.size)
        assertEquals(1, harness.gateways.size)
        assertTrue(resultsB.isEmpty())

        // The SDK shutdown callback starts the pending transfer.
        gatewayA.sdkListener!!.onSdkShutDown()
        harness.scheduler.pump()
        assertEquals(2, harness.gateways.size)
        assertEquals(listOf("Connecting to watch..."), resultsB)
        val gatewayB = harness.gateway
        assertEquals(listOf("initialize"), gatewayB.calls)

        // A late send-status callback from A does not affect B.
        harness.respondSend(0, gateway = gatewayA)
        assertTrue(gatewayB.sentMessages.isEmpty())

        harness.driveToFirstChunk(gatewayB)
        assertEquals(listOf(0), gatewayB.sentChunkIndices)
        // B got the next transfer id in its chunk header.
        assertEquals(
            FIRST_TRANSFER_ID + 1,
            gatewayB.sentMessages[0].message[1],
        )
        harness.respondSend(0, gateway = gatewayB)
        harness.scheduler.advanceBy(TransferSequencer.ACK_GRACE_MS)
        assertTrue(resultsB.last().startsWith("Route sent to watch:"))
        assertEquals(1, gatewayB.shutdownCount)
    }

    @Test
    fun pendingStartsViaFallbackTimerWhenShutdownCallbackMissing() {
        val harness = SenderHarness()
        harness.send(pointCount = 250) // transfer A
        harness.driveToFirstChunk()
        val resultsB = mutableListOf<String>()
        harness.send(pointCount = 2, sink = resultsB) // transfer B
        assertEquals(1, harness.gateways.size)
        assertTrue(resultsB.isEmpty())

        // No onSdkShutDown callback: the 1 s fallback timer in
        // finishLocked still starts the pending transfer.
        harness.scheduler.advanceBy(999)
        assertEquals(1, harness.gateways.size)
        harness.scheduler.advanceBy(1)
        assertEquals(2, harness.gateways.size)
        assertEquals(listOf("Connecting to watch..."), resultsB)

        harness.driveToFirstChunk()
        harness.respondSend(0)
        harness.scheduler.advanceBy(TransferSequencer.ACK_GRACE_MS)
        assertTrue(resultsB.last().startsWith("Route sent to watch:"))
    }

    @Test
    fun cancelRunningTransferStopsWithoutFinalCallback() {
        val harness = SenderHarness()
        harness.send(pointCount = 250) // 2 chunks
        harness.driveToFirstChunk()
        val resultCount = harness.results.size
        harness.sender.cancel()
        harness.scheduler.pump()
        // No final callback, but the SDK is cleaned up.
        assertEquals(resultCount, harness.results.size)
        assertEquals(1, harness.gateway.shutdownCount)
        assertEquals(1, harness.gateway.unregisteredDevices.size)
        assertEquals(1, harness.gateway.unregisteredApps.size)

        harness.respondSend(0)
        harness.ack(chunkIndex = 0, nextExpectedIndex = 2, complete = true)
        harness.scheduler.advanceBy(60_000)
        assertEquals(resultCount, harness.results.size)
        assertEquals(listOf(0), harness.gateway.sentChunkIndices)
    }

    @Test
    fun cancelAlsoDropsPendingTransfer() {
        val harness = SenderHarness()
        harness.send(pointCount = 250) // transfer A
        harness.driveToFirstChunk()
        val gatewayA = harness.gateway
        val resultsB = mutableListOf<String>()
        harness.send(pointCount = 2, sink = resultsB) // pending B

        harness.sender.cancel()
        harness.scheduler.pump()
        gatewayA.sdkListener!!.onSdkShutDown()
        harness.scheduler.advanceBy(10_000)
        // B never starts and gets no callback.
        assertEquals(1, harness.gateways.size)
        assertTrue(resultsB.isEmpty())
    }

    @Test
    fun encodeFailureReportsErrorWithoutTouchingSdk() {
        val harness = SenderHarness()
        harness.send(pointCount = 1) // route needs at least 2 points
        assertEquals(
            listOf(
                "Error: could not encode route " +
                    "(route needs at least 2 points)",
            ),
            harness.results,
        )
        assertTrue(harness.gateways.isEmpty())
    }

    @Test
    fun cleanupFailuresDoNotChangeResult() {
        val shutdownErrors = listOf<Exception>(
            RuntimeException("shutdown"),
            ConnectIqInvalidStateException("already down"),
            ConnectIqServiceUnavailableException("service down"),
        )
        for (shutdownError in shutdownErrors) {
            val harness = SenderHarness()
            harness.configureGateway = { gateway ->
                gateway.unregisterAppError = RuntimeException("app cleanup")
                gateway.unregisterDeviceError =
                    ConnectIqInvalidStateException("device cleanup")
                gateway.shutdownError = shutdownError
            }
            harness.send(pointCount = 2)
            harness.driveToFirstChunk()
            harness.respondSend(0)
            harness.scheduler.advanceBy(TransferSequencer.ACK_GRACE_MS)
            assertTrue(
                "$shutdownError: ${harness.results.last()}",
                harness.results.last().startsWith("Route sent to watch:"),
            )
            // Every cleanup step was still attempted, in order.
            assertEquals(
                "$shutdownError",
                listOf(
                    "unregisterForApplicationEvents",
                    "unregisterForDeviceEvents",
                    "shutdown",
                ),
                harness.gateway.calls.takeLast(3),
            )
            assertEquals("$shutdownError", 1, harness.gateway.shutdownCount)
        }
    }

    @Test
    fun roadUnderlayAndActivityReflectedInSuccessMessage() {
        val withRoads = SenderHarness()
        withRoads.send(
            pointCount = 2,
            activityType = ActivityType.NONE,
            roads = listOf(
                RoadWay("residential", routePoints(3)),
            ),
        )
        withRoads.driveToFirstChunk()
        withRoads.respondSend(0)
        withRoads.scheduler.advanceBy(TransferSequencer.ACK_GRACE_MS)
        assertTrue(
            withRoads.results.last(),
            withRoads.results.last().contains(
                "1 roads (3 points), no recording, " +
                    "auto-reroute off (no reroute key) " +
                    "(watch display unconfirmed; if nothing appears, update the watch app first and share again).",
            ),
        )

        val underlayFailed = SenderHarness()
        underlayFailed.send(
            pointCount = 2,
            activityType = ActivityType.RUN,
            underlayFailure = "timeout",
        )
        underlayFailed.driveToFirstChunk()
        underlayFailed.respondSend(0)
        underlayFailed.scheduler.advanceBy(TransferSequencer.ACK_GRACE_MS)
        assertTrue(
            underlayFailed.results.last(),
            underlayFailed.results.last().contains(
                "no road underlay: timeout, recording: Run, " +
                    "auto-reroute off (no reroute key) " +
                    "(watch display unconfirmed; if nothing appears, update the watch app first and share again).",
            ),
        )
    }

    @Test
    fun rerouteKeyMessagePrecedesChunksAndReportsReady() {
        val harness = SenderHarness(
            rerouteApiKey = "DUMMY-REROUTE-KEY-0123456789",
        )
        harness.send(pointCount = 10) // single chunk
        harness.driveToFirstChunk()
        val gateway = harness.gateway
        // Key message first, bound to the transfer, then the
        // route chunk. The key travels as character codes.
        assertEquals(2, gateway.sentMessages.size)
        assertEquals(
            listOf(4, 1, FIRST_TRANSFER_ID) +
                "DUMMY-REROUTE-KEY-0123456789".map { it.code },
            gateway.sentMessages[0].message,
        )
        assertEquals(
            listOf(3, FIRST_TRANSFER_ID, 0),
            gateway.sentMessages[1].message.subList(0, 3),
        )
        harness.respondSend(1)
        harness.scheduler.advanceBy(TransferSequencer.ACK_GRACE_MS)
        val finalMessage = harness.results.last()
        assertTrue(
            finalMessage,
            finalMessage.contains("auto-reroute ready"),
        )
        // The key itself never appears in status text.
        assertTrue(
            finalMessage,
            "DUMMY" !in finalMessage,
        )
    }

    @Test
    fun rerouteKeySendFailureDoesNotFailTransfer() {
        val harness = SenderHarness(
            rerouteApiKey = "DUMMY-REROUTE-KEY-0123456789",
        )
        harness.configureGateway = { gateway ->
            // First sendMessage (the key) throws; chunks flow.
            gateway.sendErrors +=
                ConnectIqServiceUnavailableException("down")
        }
        harness.send(pointCount = 10)
        harness.driveToFirstChunk()
        val gateway = harness.gateway
        assertEquals(2, gateway.sentMessages.size)
        harness.respondSend(1)
        harness.scheduler.advanceBy(TransferSequencer.ACK_GRACE_MS)
        assertTrue(
            harness.results.last(),
            harness.results.last().startsWith("Route sent to watch:"),
        )
    }

    @Test
    fun sentAtMessagePrecedesChunks() {
        // Issue #64: the share time, bound to the transfer,
        // is queued ahead of the chunks so the watch can
        // refuse to auto-record a stale queued route.
        val harness = SenderHarness(
            wallClockEpochSec = 1_700_000_000L,
        )
        harness.send(pointCount = 10) // single chunk
        harness.driveToFirstChunk()
        val gateway = harness.gateway
        assertEquals(2, gateway.sentMessages.size)
        assertEquals(
            listOf(5, 1, FIRST_TRANSFER_ID, 1_700_000_000),
            gateway.sentMessages[0].message,
        )
        assertEquals(
            listOf(3, FIRST_TRANSFER_ID, 0),
            gateway.sentMessages[1].message.subList(0, 3),
        )
        harness.respondSend(1)
        harness.scheduler.advanceBy(TransferSequencer.ACK_GRACE_MS)
        assertTrue(
            harness.results.last(),
            harness.results.last().startsWith("Route sent to watch:"),
        )
    }

    @Test
    fun sentAtSendFailureDoesNotFailTransfer() {
        val harness = SenderHarness(
            wallClockEpochSec = 1_700_000_000L,
        )
        harness.configureGateway = { gateway ->
            // First sendMessage (the sent time) throws; the
            // route still arrives as unknown-age.
            gateway.sendErrors +=
                ConnectIqServiceUnavailableException("down")
        }
        harness.send(pointCount = 10)
        harness.driveToFirstChunk()
        val gateway = harness.gateway
        assertEquals(2, gateway.sentMessages.size)
        harness.respondSend(1)
        harness.scheduler.advanceBy(TransferSequencer.ACK_GRACE_MS)
        assertTrue(
            harness.results.last(),
            harness.results.last().startsWith("Route sent to watch:"),
        )
    }

    @Test
    fun surroundingMapSendsNoRerouteKey() {
        val harness = SenderHarness(
            rerouteApiKey = "DUMMY-REROUTE-KEY-0123456789",
        )
        harness.sendSurroundingMap()
        harness.driveToFirstChunk()
        val gateway = harness.gateway
        assertTrue(
            gateway.sentMessages.none { it.message[0] == 4 },
        )
    }

    @Test
    fun routeFirstThenUnderlayUpdateCompletesInOrder() {
        // Issue #65: the route transfer completes on its own
        // (underlay pending, not "no roads"), reports success
        // through onComplete, and only then does the version 5
        // underlay follow-up go out, with no recording request
        // and no reroute key of its own.
        val harness = SenderHarness(
            rerouteApiKey = "DUMMY-REROUTE-KEY-0123456789",
        )
        harness.sendRouteFirst(pointCount = 3)
        harness.driveToFirstChunk()
        val routeGateway = harness.gateway
        // Key message first, then the single route chunk (v3).
        assertEquals(2, routeGateway.sentMessages.size)
        assertEquals(
            RoutePayload.ROAD_ONLY_VERSION,
            routeGateway.sentMessages[1].message[0],
        )
        harness.respondSend(1, gateway = routeGateway)
        harness.ack(
            chunkIndex = 0, nextExpectedIndex = 1, complete = true,
            gateway = routeGateway,
        )
        val routeFinal = harness.results.last()
        assertTrue(routeFinal, routeFinal.startsWith("Route sent to watch:"))
        assertTrue(routeFinal, routeFinal.contains("road underlay pending"))
        assertTrue(routeFinal, !routeFinal.contains("no roads found"))
        assertEquals(1, harness.completions.size)
        assertEquals(true, harness.completions[0].success)
        assertEquals(routeFinal, harness.completions[0].message)

        harness.sendUnderlay(pointCount = 3)
        harness.driveToFirstChunk()
        val underlayGateway = harness.gateway
        // Exactly one message: the v5 chunk, activity code 0,
        // no reroute-key message (type 4) ahead of it.
        assertEquals(1, underlayGateway.sentMessages.size)
        val header = underlayGateway.sentMessages[0].message
        assertEquals(RoutePayload.UNDERLAY_UPDATE_VERSION, header[0])
        assertEquals(FIRST_TRANSFER_ID + 1, header[1])
        assertEquals(0, header[5])
        assertEquals(
            "Sending road underlay to watch... 1/1",
            harness.results.last(),
        )
        harness.respondSend(0, gateway = underlayGateway)
        harness.ack(
            chunkIndex = 0, nextExpectedIndex = 1, complete = true,
            transferId = FIRST_TRANSFER_ID + 1,
            gateway = underlayGateway,
            version = RoutePayload.UNDERLAY_UPDATE_VERSION,
        )
        val underlayFinal = harness.results.last()
        assertTrue(
            underlayFinal,
            underlayFinal.startsWith("Road underlay sent to watch:"),
        )
        assertTrue(underlayFinal, underlayFinal.contains("1 roads (2 points)"))
        assertEquals(2, harness.completions.size)
        assertEquals(true, harness.completions[1].success)
    }
}

private const val FIRST_TRANSFER_ID = 42
private const val START_MS = 100_000L

private fun routePoints(count: Int): List<GeoPoint> =
    (0 until count).map { index ->
        GeoPoint(35.0 + index * 0.0001, 139.0 + index * 0.0001)
    }

private class FakeTime(var nowMs: Long)

/**
 * Virtual-time [TransferScheduler]: posted tasks run only when the
 * test pumps or advances time, in (time, insertion) order, including
 * tasks posted by tasks that just ran.
 */
private class FakeScheduler(
    private val time: FakeTime,
) : TransferScheduler {

    private class ScheduledTask(
        val atMs: Long,
        val sequence: Long,
        val run: () -> Unit,
    ) {
        var cancelled: Boolean = false
    }

    private val tasks = mutableListOf<ScheduledTask>()
    private var nextSequence = 0L

    override fun post(task: () -> Unit) {
        enqueue(time.nowMs, task)
    }

    override fun postDelayed(
        delayMs: Long,
        task: () -> Unit,
    ): TransferScheduler.Cancellable {
        val scheduled = enqueue(time.nowMs + delayMs, task)
        return TransferScheduler.Cancellable { scheduled.cancelled = true }
    }

    private fun enqueue(atMs: Long, task: () -> Unit): ScheduledTask {
        val scheduled = ScheduledTask(atMs, nextSequence++, task)
        tasks += scheduled
        return scheduled
    }

    /** Runs every task due at the current virtual time. */
    fun pump() = advanceBy(0)

    fun advanceBy(ms: Long) {
        require(ms >= 0) { "cannot advance backwards: $ms" }
        val targetMs = time.nowMs + ms
        while (true) {
            val next = tasks
                .filter { !it.cancelled && it.atMs <= targetMs }
                .minWithOrNull(
                    compareBy<ScheduledTask>({ it.atMs }, { it.sequence }),
                )
                ?: break
            tasks.remove(next)
            time.nowMs = next.atMs
            next.run()
        }
        time.nowMs = targetMs
    }
}

private class FakeConnectIqDevice(
    override val friendlyName: String?,
) : ConnectIqDeviceHandle

private class FakeConnectIqApp(
    override val status: ConnectIqAppStatus,
) : ConnectIqAppHandle

/**
 * Fake Connect IQ SDK layer: records every call (in [calls], plus
 * structured records below), captures the listeners so tests can
 * fire SDK callbacks explicitly, and throws scripted errors from
 * individual calls. It never calls back on its own.
 */
private class FakeConnectIqGateway : ConnectIqGateway {

    val calls = mutableListOf<String>()

    /** Returned by getConnectedDevices unless an error is scripted. */
    var scriptedConnectedDevices: List<ConnectIqDeviceHandle> =
        listOf(FakeConnectIqDevice("Instinct 2X"))

    /** Returned by getKnownDevices unless an error is scripted. */
    var scriptedKnownDevices: List<ConnectIqDeviceHandle> =
        scriptedConnectedDevices

    var initializeError: RuntimeException? = null
    var connectedDevicesError: Exception? = null
    var knownDevicesError: Exception? = null
    var applicationInfoError: Exception? = null
    var registerDeviceError: Exception? = null
    var registerAppError: Exception? = null
    var openError: Exception? = null
    /** Errors thrown by successive sendMessage calls; null = success. */
    val sendErrors = ArrayDeque<Exception?>()
    var unregisterAppError: Exception? = null
    var unregisterDeviceError: Exception? = null
    var shutdownError: Exception? = null

    var sdkListener: ConnectIqGateway.SdkListener? = null
        private set

    data class ApplicationInfoRequest(
        val applicationId: String,
        val device: ConnectIqDeviceHandle,
        val listener: ConnectIqGateway.ApplicationInfoListener,
    )

    val applicationInfoRequests = mutableListOf<ApplicationInfoRequest>()
    val registeredDevices = mutableListOf<ConnectIqDeviceHandle>()
    val registeredApps = mutableListOf<ConnectIqAppHandle>()
    var deviceEventListener: ConnectIqGateway.DeviceEventListener? = null
        private set
    var appEventListener: ConnectIqGateway.ApplicationEventListener? = null
        private set
    var openedDevice: ConnectIqDeviceHandle? = null
        private set
    var openedApp: ConnectIqAppHandle? = null
        private set
    var openListener: ConnectIqGateway.OpenApplicationListener? = null
        private set

    data class SentMessage(
        val device: ConnectIqDeviceHandle,
        val app: ConnectIqAppHandle,
        val message: List<Any>,
        /** Null when the send call itself threw. */
        val listener: ConnectIqGateway.SendMessageListener?,
    )

    val sentMessages = mutableListOf<SentMessage>()
    val sentChunkIndices: List<Int>
        get() = sentMessages.map { it.message[2] as Int }

    val unregisteredApps =
        mutableListOf<Pair<ConnectIqDeviceHandle, ConnectIqAppHandle>>()
    val unregisteredDevices = mutableListOf<ConnectIqDeviceHandle>()
    var shutdownCount = 0
        private set

    override fun initialize(listener: ConnectIqGateway.SdkListener) {
        calls += "initialize"
        sdkListener = listener
        initializeError?.let { throw it }
    }

    override fun shutdown() {
        calls += "shutdown"
        shutdownCount += 1
        shutdownError?.let { throw it }
    }

    override fun getConnectedDevices(): List<ConnectIqDeviceHandle> {
        calls += "getConnectedDevices"
        connectedDevicesError?.let { throw it }
        return scriptedConnectedDevices
    }

    override fun getKnownDevices(): List<ConnectIqDeviceHandle> {
        calls += "getKnownDevices"
        knownDevicesError?.let { throw it }
        return scriptedKnownDevices
    }

    override fun getApplicationInfo(
        applicationId: String,
        device: ConnectIqDeviceHandle,
        listener: ConnectIqGateway.ApplicationInfoListener,
    ) {
        calls += "getApplicationInfo"
        applicationInfoRequests +=
            ApplicationInfoRequest(applicationId, device, listener)
        applicationInfoError?.let { throw it }
    }

    override fun registerForDeviceEvents(
        device: ConnectIqDeviceHandle,
        listener: ConnectIqGateway.DeviceEventListener,
    ) {
        calls += "registerForDeviceEvents"
        registeredDevices += device
        deviceEventListener = listener
        registerDeviceError?.let { throw it }
    }

    override fun registerForAppEvents(
        device: ConnectIqDeviceHandle,
        app: ConnectIqAppHandle,
        listener: ConnectIqGateway.ApplicationEventListener,
    ) {
        calls += "registerForAppEvents"
        registeredApps += app
        appEventListener = listener
        registerAppError?.let { throw it }
    }

    override fun openApplication(
        device: ConnectIqDeviceHandle,
        app: ConnectIqAppHandle,
        listener: ConnectIqGateway.OpenApplicationListener,
    ) {
        calls += "openApplication"
        openedDevice = device
        openedApp = app
        openListener = listener
        openError?.let { throw it }
    }

    override fun sendMessage(
        device: ConnectIqDeviceHandle,
        app: ConnectIqAppHandle,
        message: List<Any>,
        listener: ConnectIqGateway.SendMessageListener,
    ) {
        calls += "sendMessage"
        val error = if (sendErrors.isEmpty()) {
            null
        } else {
            sendErrors.removeFirst()
        }
        sentMessages += SentMessage(
            device,
            app,
            message,
            if (error == null) listener else null,
        )
        error?.let { throw it }
    }

    override fun unregisterForApplicationEvents(
        device: ConnectIqDeviceHandle,
        app: ConnectIqAppHandle,
    ) {
        calls += "unregisterForApplicationEvents"
        unregisteredApps += device to app
        unregisterAppError?.let { throw it }
    }

    override fun unregisterForDeviceEvents(
        device: ConnectIqDeviceHandle,
    ) {
        calls += "unregisterForDeviceEvents"
        unregisteredDevices += device
        unregisterDeviceError?.let { throw it }
    }
}

/**
 * Wires the real sender to a [FakeConnectIqGateway] factory, virtual
 * time and sequential transfer ids, and provides drivers for the
 * common SDK callback steps. Each send creates a fresh gateway, as
 * in production.
 */
private class SenderHarness(
    rerouteApiKey: String = "",
    // 0 encodes to no sent-time message, keeping the older
    // tests' message sequences unchanged; issue #64 tests
    // pass a fixed epoch.
    wallClockEpochSec: Long = 0L,
) {

    val time = FakeTime(START_MS)
    val scheduler = FakeScheduler(time)
    val gateways = mutableListOf<FakeConnectIqGateway>()
    /** Applied to each gateway as it is created. */
    var configureGateway: (FakeConnectIqGateway) -> Unit = {}
    private var nextTransferId = FIRST_TRANSFER_ID

    val sender = ConnectIqGarminRouteSender(
        RouteSenderDependencies(
            gatewayFactory = {
                FakeConnectIqGateway().also { gateway ->
                    configureGateway(gateway)
                    gateways += gateway
                }
            },
            scheduler = scheduler,
            clock = { time.nowMs },
            transferIdProvider = { nextTransferId++ },
            rerouteApiKey = rerouteApiKey,
            wallClockEpochSec = { wallClockEpochSec },
        ),
    )

    val results = mutableListOf<String>()
    val completions = mutableListOf<SendCompletion>()
    val gateway: FakeConnectIqGateway
        get() = gateways.last()

    fun send(
        pointCount: Int,
        activityType: ActivityType = ActivityType.WALK,
        roads: List<RoadWay> = emptyList(),
        underlayFailure: String? = null,
        priorTimings: List<PhaseTiming> = emptyList(),
        sink: MutableList<String>? = null,
    ) {
        val points = routePoints(pointCount)
        val target = sink ?: results
        sender.send(
            Route(points, 12_345.0, 3_600.0),
            points,
            roads,
            underlayFailure,
            activityType,
            priorTimings,
            time.nowMs,
        ) { message -> target += message }
        scheduler.pump()
    }

    /** Route-first send (issue #65): no roads, underlay pending. */
    fun sendRouteFirst(pointCount: Int) {
        val points = routePoints(pointCount)
        sender.send(
            Route(points, 12_345.0, 3_600.0),
            points,
            emptyList(),
            underlayFailure = null,
            activityType = ActivityType.WALK,
            priorTimings = emptyList(),
            shareStartedAtMs = time.nowMs,
            underlayPending = true,
            onComplete = { completions += it },
        ) { message -> results += message }
        scheduler.pump()
    }

    /** Road-underlay follow-up for the same route (issue #65). */
    fun sendUnderlay(pointCount: Int) {
        val points = routePoints(pointCount)
        sender.sendUnderlayUpdate(
            Route(points, 12_345.0, 3_600.0),
            points,
            listOf(
                RoadWay(
                    "residential",
                    listOf(
                        GeoPoint(35.0001, 139.0001),
                        GeoPoint(35.0002, 139.0002),
                    ),
                ),
            ),
            priorTimings = listOf(PhaseTiming("roads", 2_000)),
            shareStartedAtMs = time.nowMs,
            onComplete = { completions += it },
        ) { message -> results += message }
        scheduler.pump()
    }

    fun sendSurroundingMap() {
        sender.sendSurroundingMap(
            GeoPoint(35.7638, 139.8698),
            listOf(
                RoadWay(
                    "residential",
                    listOf(
                        GeoPoint(35.7625, 139.8690),
                        GeoPoint(35.7660, 139.8693),
                    ),
                ),
            ),
            radiusMeters = 400,
            underlayFailure = null,
            priorTimings = emptyList(),
            shareStartedAtMs = time.nowMs,
        ) { message -> results += message }
        scheduler.pump()
    }

    /** Fires the SDK-ready callback. */
    fun ready(gateway: FakeConnectIqGateway? = null) {
        (gateway ?: this.gateway).sdkListener!!.onSdkReady()
        scheduler.pump()
    }

    /** Answers the latest application-info request. */
    fun selectInstalled(
        gateway: FakeConnectIqGateway? = null,
        status: ConnectIqAppStatus = ConnectIqAppStatus.INSTALLED,
    ) {
        val target = gateway ?: this.gateway
        target.applicationInfoRequests.last().listener
            .onApplicationInfoReceived(FakeConnectIqApp(status))
        scheduler.pump()
    }

    fun readyAndSelectInstalled(gateway: FakeConnectIqGateway? = null) {
        ready(gateway)
        selectInstalled(gateway)
    }

    /** Answers the open-application prompt. */
    fun openPrompt(
        gateway: FakeConnectIqGateway? = null,
        status: ConnectIqOpenApplicationStatus =
            ConnectIqOpenApplicationStatus.PROMPT_SHOWN_ON_DEVICE,
    ) {
        (gateway ?: this.gateway).openListener!!
            .onOpenApplicationResponse(status)
        scheduler.pump()
    }

    /** Drives a fresh transfer to its first chunk send. */
    fun driveToFirstChunk(gateway: FakeConnectIqGateway? = null) {
        readyAndSelectInstalled(gateway)
        openPrompt(gateway)
    }

    /** Fires the send-status callback for send attempt [attemptIndex]. */
    fun respondSend(
        attemptIndex: Int,
        status: ConnectIqMessageStatus = ConnectIqMessageStatus.SUCCESS,
        gateway: FakeConnectIqGateway? = null,
    ) {
        val target = gateway ?: this.gateway
        target.sentMessages[attemptIndex].listener!!.onMessageStatus(status)
        scheduler.pump()
    }

    /** Delivers a watch acknowledgement message to the sender. */
    fun ack(
        chunkIndex: Int,
        nextExpectedIndex: Int,
        complete: Boolean = false,
        transferId: Int = FIRST_TRANSFER_ID,
        status: ConnectIqMessageStatus = ConnectIqMessageStatus.SUCCESS,
        gateway: FakeConnectIqGateway? = null,
        version: Int = RoutePayload.VERSION,
    ) {
        val target = gateway ?: this.gateway
        target.appEventListener!!.onMessageReceived(
            listOf(
                version,
                transferId,
                chunkIndex,
                nextExpectedIndex,
                if (complete) 1 else 0,
            ),
            status,
        )
        scheduler.pump()
    }
}
