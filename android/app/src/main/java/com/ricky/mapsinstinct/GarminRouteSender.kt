package com.ricky.mapsinstinct

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.garmin.android.connectiq.ConnectIQ
import com.garmin.android.connectiq.IQApp
import com.garmin.android.connectiq.IQDevice
import com.garmin.android.connectiq.exception.InvalidStateException
import com.garmin.android.connectiq.exception.ServiceUnavailableException
import java.lang.ref.WeakReference

/**
 * Sends a simplified route (plus the road underlay) to the watch app.
 * [onResult] receives progress updates and exactly one final message
 * (success or failure), always on the main thread.
 */
interface GarminRouteSender {
    fun send(
        route: Route,
        simplified: List<GeoPoint>,
        roads: List<RoadWay>,
        /** Why the road underlay is missing, or null when it was fetched. */
        underlayFailure: String?,
        /** Activity the watch records while navigating (issue #23). */
        activityType: ActivityType,
        /** Phases measured before sending (issue #35). */
        priorTimings: List<PhaseTiming> = emptyList(),
        /** Monotonic start of the whole share, for the total. */
        shareStartedAtMs: Long = SystemClock.elapsedRealtime(),
        onResult: (String) -> Unit,
    )
}

/**
 * Recording part of the final status text (issue #23). The watch
 * starts recording when the route arrives; a re-share during an
 * active recording keeps the running session instead (see
 * ActivityRecorder.mc), which the phone cannot observe, so the text
 * only states what was requested.
 */
internal fun recordingStatus(activityType: ActivityType): String =
    if (activityType == ActivityType.NONE) {
        "no recording"
    } else {
        "recording: ${activityType.label}"
    }

/**
 * Underlay part of the final status text. Distinguishes a fetched
 * underlay, a successful fetch with no roads nearby, and a failed
 * fetch with its reason (issue #21).
 */
internal fun underlayStatus(
    roadCount: Int,
    roadPointCount: Int,
    underlayFailure: String?,
): String = when {
    roadCount > 0 -> "$roadCount roads ($roadPointCount points)"
    underlayFailure != null -> "no road underlay: $underlayFailure"
    else -> "no roads found nearby"
}

/**
 * Real sender over the Connect IQ Mobile SDK for Android. All traffic
 * goes through Garmin Connect Mobile on the phone, so that app must be
 * installed and the watch paired with it. The watch app is identified
 * by the UUID in watch/manifest.xml; a sideloaded build counts as
 * installed.
 *
 * Flow: initialize SDK -> find a connected device with the watch app
 * installed -> register for acknowledgements -> prompt the watch to
 * open the app -> send the payload chunks in order, paced (see
 * [RoutePayload] for the wire format and [TransferSequencer] for
 * why acknowledgements are only a bonus signal, issue #24) -> shut
 * the SDK down.
 *
 * Only one transfer runs at a time; a new send supersedes the old one.
 */
class ConnectIqGarminRouteSender(activity: Activity) : GarminRouteSender {

    private val appContext: Context = activity.applicationContext
    private val activityRef = WeakReference(activity)
    private val handler = Handler(Looper.getMainLooper())
    private val lock = Any()

    private var active: Transfer? = null
    private var pending: Transfer? = null

    private class Transfer(
        val route: Route,
        val encoded: RoutePayload.EncodedTransfer,
        val underlayFailure: String?,
        val priorTimings: List<PhaseTiming>,
        val shareStartedAtMs: Long,
        val onResult: (String) -> Unit,
    ) {
        // Timing marks (issue #35), monotonic milliseconds.
        val sendCalledAtMs: Long = SystemClock.elapsedRealtime()
        var firstChunkAtMs: Long = 0L
        var graceStartedAtMs: Long = 0L
        var connectIQ: ConnectIQ? = null
        var candidates: List<IQDevice> = emptyList()
        var candidateIndex: Int = 0
        var fallbackDevice: IQDevice? = null
        var fallbackApp: IQApp? = null
        var device: IQDevice? = null
        var app: IQApp? = null
        val sequencer = TransferSequencer(encoded.transferId, encoded.chunks.size)
        var timeout: Runnable? = null
        var finished: Boolean = false
    }

    override fun send(
        route: Route,
        simplified: List<GeoPoint>,
        roads: List<RoadWay>,
        underlayFailure: String?,
        activityType: ActivityType,
        priorTimings: List<PhaseTiming>,
        shareStartedAtMs: Long,
        onResult: (String) -> Unit,
    ) {
        val transfer = try {
            val transferId =
                ((System.currentTimeMillis() and 0x7fff_ffffL).toInt()).coerceAtLeast(1)
            Transfer(
                route,
                RoutePayload.encode(route, simplified, roads, transferId, activityType),
                underlayFailure,
                priorTimings,
                shareStartedAtMs,
                onResult,
            )
        } catch (e: Exception) {
            postResult(onResult, "Error: could not encode route (${e.message})")
            return
        }
        synchronized(lock) {
            if (active == null) {
                active = transfer
                startLocked(transfer)
            } else {
                // Supersede the running transfer; it is shut down and the
                // new one starts from finishLocked via the pending slot.
                pending?.let {
                    postResult(it.onResult, "Route send superseded by a newer share.")
                }
                pending = transfer
                val old = active
                active = null
                if (old != null) finishLocked(old, "Route send superseded by a newer share.")
            }
        }
    }

    /** Cancels any running or pending transfer without a final callback. */
    fun cancel() {
        synchronized(lock) {
            pending = null
            val old = active
            active = null
            if (old != null) {
                old.finished = true
                cancelTimeoutLocked(old)
                shutdownLocked(old)
            }
        }
    }

    // -- SDK lifecycle ---------------------------------------------------

    private fun startLocked(transfer: Transfer) {
        postResult(transfer.onResult, "Connecting to watch...")
        val connectIQ = ConnectIQ.getInstance(appContext, ConnectIQ.IQConnectType.WIRELESS)
        transfer.connectIQ = connectIQ
        scheduleTimeoutLocked(transfer, INIT_TIMEOUT_MS) {
            failLocked(transfer, "Garmin Connect Mobile did not respond. " +
                "Check that it is installed and the watch is connected.")
        }
        try {
            connectIQ.initialize(
                activityRef.get() ?: appContext,
                activityRef.get() != null,
                object : ConnectIQ.ConnectIQListener {
                    override fun onSdkReady() {
                        synchronized(lock) {
                            if (!isActiveLocked(transfer)) return
                            cancelTimeoutLocked(transfer)
                            findDeviceLocked(transfer)
                        }
                    }

                    override fun onInitializeError(status: ConnectIQ.IQSdkErrorStatus) {
                        synchronized(lock) {
                            if (!isActiveLocked(transfer)) return
                            failLocked(
                                transfer,
                                when (status) {
                                    ConnectIQ.IQSdkErrorStatus.GCM_NOT_INSTALLED ->
                                        "Garmin Connect Mobile is not installed; " +
                                            "it is required to reach the watch."
                                    ConnectIQ.IQSdkErrorStatus.GCM_UPGRADE_NEEDED ->
                                        "Garmin Connect Mobile needs an upgrade " +
                                            "before it can reach the watch."
                                    else ->
                                        "Could not connect to Garmin Connect Mobile ($status)."
                                },
                            )
                        }
                    }

                    override fun onSdkShutDown() {
                        synchronized(lock) { startPendingLocked() }
                    }
                },
            )
        } catch (e: RuntimeException) {
            failLocked(transfer, "Could not start Garmin connection (${e.message}).")
        }
    }

    private fun findDeviceLocked(transfer: Transfer) {
        val connectIQ = transfer.connectIQ ?: return
        val connected = try {
            connectIQ.getConnectedDevices().orEmpty()
        } catch (e: InvalidStateException) {
            failLocked(transfer, "Garmin connection is not ready (${e.message}).")
            return
        } catch (e: ServiceUnavailableException) {
            failLocked(transfer, "Garmin Connect Mobile service is unavailable. " +
                "Open Garmin Connect Mobile and try again.")
            return
        }
        if (connected.isEmpty()) {
            val known = runCatching { connectIQ.getKnownDevices().orEmpty() }
                .getOrDefault(emptyList())
            failLocked(
                transfer,
                if (known.isEmpty()) {
                    "No Garmin watch is paired in Garmin Connect Mobile."
                } else {
                    "Watch is paired but not connected. " +
                        "Bring it near the phone and try again."
                },
            )
            return
        }
        transfer.candidates = connected
        transfer.candidateIndex = 0
        queryCandidateLocked(transfer)
    }

    /** Asks each connected device in turn whether our app is installed. */
    private fun queryCandidateLocked(transfer: Transfer) {
        val connectIQ = transfer.connectIQ ?: return
        if (transfer.candidateIndex >= transfer.candidates.size) {
            val fallbackDevice = transfer.fallbackDevice
            val fallbackApp = transfer.fallbackApp
            if (fallbackDevice != null && fallbackApp != null) {
                selectDeviceLocked(transfer, fallbackDevice, fallbackApp)
            } else {
                failLocked(
                    transfer,
                    "Maps Route is not installed on the connected watch. " +
                        "Copy route.prg to GARMIN/APPS/ over USB first.",
                )
            }
            return
        }
        val device = transfer.candidates[transfer.candidateIndex]
        scheduleTimeoutLocked(transfer, APP_INFO_TIMEOUT_MS) {
            transfer.candidateIndex += 1
            queryCandidateLocked(transfer)
        }
        try {
            connectIQ.getApplicationInfo(
                WATCH_APP_ID,
                device,
                object : ConnectIQ.IQApplicationInfoListener {
                    override fun onApplicationInfoReceived(app: IQApp) {
                        synchronized(lock) {
                            if (!isActiveLocked(transfer)) return
                            if (transfer.candidates.getOrNull(
                                    transfer.candidateIndex) !== device) return
                            cancelTimeoutLocked(transfer)
                            when (app.status) {
                                IQApp.IQAppStatus.INSTALLED ->
                                    selectDeviceLocked(transfer, device, app)
                                IQApp.IQAppStatus.UNKNOWN -> {
                                    if (transfer.fallbackDevice == null) {
                                        transfer.fallbackDevice = device
                                        transfer.fallbackApp = app
                                    }
                                    transfer.candidateIndex += 1
                                    queryCandidateLocked(transfer)
                                }
                                else -> {
                                    transfer.candidateIndex += 1
                                    queryCandidateLocked(transfer)
                                }
                            }
                        }
                    }

                    override fun onApplicationNotInstalled(applicationId: String) {
                        synchronized(lock) {
                            if (!isActiveLocked(transfer)) return
                            if (transfer.candidates.getOrNull(
                                    transfer.candidateIndex) !== device) return
                            cancelTimeoutLocked(transfer)
                            transfer.candidateIndex += 1
                            queryCandidateLocked(transfer)
                        }
                    }
                },
            )
        } catch (e: InvalidStateException) {
            failLocked(transfer, "Garmin connection is not ready (${e.message}).")
        } catch (e: ServiceUnavailableException) {
            failLocked(transfer, "Garmin Connect Mobile service is unavailable. " +
                "Open Garmin Connect Mobile and try again.")
        }
    }

    private fun selectDeviceLocked(transfer: Transfer, device: IQDevice, app: IQApp) {
        val connectIQ = transfer.connectIQ ?: return
        transfer.device = device
        transfer.app = app
        try {
            connectIQ.registerForDeviceEvents(
                device,
                object : ConnectIQ.IQDeviceEventListener {
                    override fun onDeviceStatusChanged(
                        changedDevice: IQDevice,
                        status: IQDevice.IQDeviceStatus,
                    ) {
                        synchronized(lock) {
                            if (!isActiveLocked(transfer)) return
                            if (status == IQDevice.IQDeviceStatus.NOT_CONNECTED ||
                                status == IQDevice.IQDeviceStatus.NOT_PAIRED
                            ) {
                                failLocked(transfer, "Watch disconnected during transfer.")
                            }
                        }
                    }
                },
            )
            connectIQ.registerForAppEvents(
                device,
                app,
                object : ConnectIQ.IQApplicationEventListener {
                    override fun onMessageReceived(
                        fromDevice: IQDevice,
                        fromApp: IQApp,
                        messageData: List<Any>,
                        status: ConnectIQ.IQMessageStatus,
                    ) {
                        if (status != ConnectIQ.IQMessageStatus.SUCCESS) return
                        val ack = RoutePayload.parseAck(messageData) ?: return
                        synchronized(lock) {
                            if (isActiveLocked(transfer)) onAckLocked(transfer, ack)
                        }
                    }
                },
            )
        } catch (e: InvalidStateException) {
            failLocked(transfer, "Garmin connection is not ready (${e.message}).")
            return
        } catch (e: ServiceUnavailableException) {
            failLocked(transfer, "Garmin Connect Mobile service is unavailable. " +
                "Open Garmin Connect Mobile and try again.")
            return
        }
        openWatchAppLocked(transfer)
    }

    /**
     * Prompts the watch to open Maps Route. Messages persist in the
     * app mailbox even if it is not running yet, so a missing or
     * failed open response does not block sending; queued chunks are
     * delivered when the user accepts the prompt / opens the app.
     */
    private fun openWatchAppLocked(transfer: Transfer) {
        val connectIQ = transfer.connectIQ ?: return
        val device = transfer.device ?: return
        val app = transfer.app ?: return
        postResult(
            transfer.onResult,
            "Opening Maps Route on ${device.friendlyName ?: "watch"}...",
        )
        var proceeded = false
        fun proceed() {
            synchronized(lock) {
                if (proceeded || !isActiveLocked(transfer)) return
                proceeded = true
                cancelTimeoutLocked(transfer)
                executeActionLocked(transfer, transfer.sequencer.start())
            }
        }
        scheduleTimeoutLocked(transfer, OPEN_TIMEOUT_MS) { proceed() }
        try {
            connectIQ.openApplication(
                device,
                app,
                object : ConnectIQ.IQOpenApplicationListener {
                    override fun onOpenApplicationResponse(
                        respondedDevice: IQDevice,
                        respondedApp: IQApp,
                        status: ConnectIQ.IQOpenApplicationStatus,
                    ) {
                        if (status ==
                            ConnectIQ.IQOpenApplicationStatus.APP_IS_NOT_INSTALLED
                        ) {
                            synchronized(lock) {
                                if (!proceeded && isActiveLocked(transfer)) {
                                    failLocked(
                                        transfer,
                                        "Maps Route is not installed on the watch. " +
                                            "Copy route.prg to GARMIN/APPS/ over USB first.",
                                    )
                                }
                            }
                        } else {
                            proceed()
                        }
                    }
                },
            )
        } catch (e: InvalidStateException) {
            proceed()
        } catch (e: ServiceUnavailableException) {
            failLocked(transfer, "Garmin Connect Mobile service is unavailable. " +
                "Open Garmin Connect Mobile and try again.")
        }
    }

    // -- Chunk transfer ----------------------------------------------------
    //
    // Sequencing decisions live in TransferSequencer (unit-tested,
    // issue #24): chunks are sent strictly in order with pacing, a
    // sendMessage SUCCESS (mailbox delivery) advances to the next
    // chunk, and watch acknowledgements are only a bonus signal
    // (confirmation / missing-chunk rewind), never a requirement.

    private fun executeActionLocked(
        transfer: Transfer,
        action: TransferSequencer.Action,
    ) {
        when (action) {
            is TransferSequencer.Action.Send ->
                scheduleTimeoutLocked(transfer, action.delayMs) {
                    sendChunkLocked(transfer, action.index)
                }
            is TransferSequencer.Action.WaitGrace -> {
                transfer.graceStartedAtMs = SystemClock.elapsedRealtime()
                postResult(transfer.onResult, "Confirming with watch...")
                scheduleTimeoutLocked(transfer, action.delayMs) {
                    executeActionLocked(transfer, transfer.sequencer.onGraceTimeout())
                }
            }
            is TransferSequencer.Action.FinishSuccess ->
                finishLocked(transfer, successMessage(transfer, action.watchConfirmed))
            is TransferSequencer.Action.Fail -> finishLocked(transfer, action.message)
            TransferSequencer.Action.None -> Unit
        }
    }

    private fun successMessage(transfer: Transfer, watchConfirmed: Boolean): String {
        val encoded = transfer.encoded
        val underlay = underlayStatus(
            encoded.roadCount, encoded.roadPointCount, transfer.underlayFailure,
        )
        val confirmation = if (watchConfirmed) {
            "confirmed by watch"
        } else {
            // Delivery to the mailbox succeeded for every chunk, but
            // no acknowledgement came back (known Garmin Connect
            // Mobile bug, issue #24). That is still success; the
            // route shows when Maps Route is open on the watch.
            "watch acknowledgement not received"
        }
        return "Route sent to watch: ${encoded.routePointCount} points, " +
            "${(transfer.route.distanceMeters / 1000).format(1)} km, " +
            "$underlay, ${recordingStatus(encoded.activityType)} " +
            "($confirmation)."
    }

    private fun sendChunkLocked(transfer: Transfer, index: Int) {
        val connectIQ = transfer.connectIQ ?: return
        val device = transfer.device ?: return
        val app = transfer.app ?: return
        val chunks = transfer.encoded.chunks
        if (index !in chunks.indices) return
        val budgetAction = transfer.sequencer.onSendStarted(index)
        if (budgetAction is TransferSequencer.Action.Fail) {
            executeActionLocked(transfer, budgetAction)
            return
        }
        if (transfer.firstChunkAtMs == 0L) {
            transfer.firstChunkAtMs = SystemClock.elapsedRealtime()
        }
        postResult(
            transfer.onResult,
            "Sending route to watch... ${index + 1}/${chunks.size}",
        )
        // If the send-status callback itself never arrives, treat it
        // as a retryable failure; the receiver deduplicates by index
        // if the chunk was in fact delivered. The first chunk gets
        // longer, as Garmin Connect Mobile may still be waking up /
        // showing the open-app prompt.
        scheduleTimeoutLocked(
            transfer,
            if (index == 0) FIRST_SEND_STATUS_TIMEOUT_MS else SEND_STATUS_TIMEOUT_MS,
        ) {
            executeActionLocked(
                transfer,
                transfer.sequencer.onDeliveryFailure(
                    index,
                    retryable = true,
                    message = "Sending to the watch timed out. " +
                        "Check the watch connection and share again.",
                ),
            )
        }
        try {
            connectIQ.sendMessage(
                device,
                app,
                chunks[index],
                object : ConnectIQ.IQSendMessageListener {
                    override fun onMessageStatus(
                        sentDevice: IQDevice,
                        sentApp: IQApp,
                        status: ConnectIQ.IQMessageStatus,
                    ) {
                        synchronized(lock) {
                            if (!isActiveLocked(transfer)) return
                            if (transfer.sequencer.inFlightIndex != index) return
                            cancelTimeoutLocked(transfer)
                            val action = when (status) {
                                ConnectIQ.IQMessageStatus.SUCCESS ->
                                    // Delivered to the watch app mailbox.
                                    // Advance without waiting for the
                                    // watch acknowledgement (issue #24).
                                    transfer.sequencer.onDeliverySuccess(index)
                                ConnectIQ.IQMessageStatus.FAILURE_MESSAGE_TOO_LARGE,
                                ConnectIQ.IQMessageStatus.FAILURE_INVALID_FORMAT,
                                ConnectIQ.IQMessageStatus.FAILURE_UNSUPPORTED_TYPE,
                                ConnectIQ.IQMessageStatus.FAILURE_INVALID_DEVICE,
                                -> transfer.sequencer.onDeliveryFailure(
                                    index,
                                    retryable = false,
                                    message =
                                        "Watch rejected the route message ($status).",
                                )
                                else -> transfer.sequencer.onDeliveryFailure(
                                    index,
                                    retryable = true,
                                    message = "Sending to the watch failed ($status). " +
                                        "Check the watch connection and share again.",
                                )
                            }
                            executeActionLocked(transfer, action)
                        }
                    }
                },
            )
        } catch (e: InvalidStateException) {
            failLocked(transfer, "Garmin connection is not ready (${e.message}).")
        } catch (e: ServiceUnavailableException) {
            cancelTimeoutLocked(transfer)
            executeActionLocked(
                transfer,
                transfer.sequencer.onDeliveryFailure(
                    index,
                    retryable = true,
                    message = "Garmin Connect Mobile service is unavailable. " +
                        "Open Garmin Connect Mobile and try again.",
                ),
            )
        }
    }

    private fun onAckLocked(transfer: Transfer, ack: RoutePayload.WatchAck) {
        // Acknowledgements are a bonus signal only (issue #24). A
        // None action must not disturb the pacing/grace timer that
        // is already scheduled, which executeActionLocked preserves.
        executeActionLocked(transfer, transfer.sequencer.onAck(ack))
    }

    // -- Completion --------------------------------------------------------

    private fun isActiveLocked(transfer: Transfer): Boolean =
        active === transfer && !transfer.finished

    private fun failLocked(transfer: Transfer, message: String) {
        finishLocked(transfer, message)
    }

    private fun finishLocked(transfer: Transfer, message: String) {
        if (transfer.finished) return
        transfer.finished = true
        cancelTimeoutLocked(transfer)
        if (active === transfer) active = null
        shutdownLocked(transfer)
        postResult(transfer.onResult, message + "\n" + timingSummary(transfer))
        // If shutdown does not call back (e.g. init never completed),
        // still start a pending transfer shortly after.
        handler.postDelayed({ synchronized(lock) { startPendingLocked() } }, 1_000)
    }

    /**
     * Phase timings for the final status (issue #35): the phases
     * measured before sending, plus connect (SDK init, device and
     * app lookup, open prompt), send (first chunk to last mailbox
     * delivery) and ack wait (grace actually waited; 0 when a
     * complete ACK finished the transfer early).
     */
    private fun timingSummary(transfer: Transfer): String {
        val nowMs = SystemClock.elapsedRealtime()
        val phases = transfer.priorTimings.toMutableList()
        if (transfer.firstChunkAtMs > 0L) {
            phases.add(
                PhaseTiming(
                    "connect",
                    transfer.firstChunkAtMs - transfer.sendCalledAtMs,
                ),
            )
            val sendEndMs = if (transfer.graceStartedAtMs > 0L) {
                transfer.graceStartedAtMs
            } else {
                nowMs
            }
            phases.add(
                PhaseTiming(
                    "send (${transfer.encoded.chunks.size} chunks)",
                    sendEndMs - transfer.firstChunkAtMs,
                ),
            )
            phases.add(
                PhaseTiming(
                    "ack wait",
                    if (transfer.graceStartedAtMs > 0L) {
                        nowMs - transfer.graceStartedAtMs
                    } else {
                        0L
                    },
                ),
            )
        }
        return formatTimingSummary(phases, nowMs - transfer.shareStartedAtMs)
    }

    private fun startPendingLocked() {
        if (active != null) return
        val next = pending ?: return
        pending = null
        active = next
        startLocked(next)
    }

    private fun shutdownLocked(transfer: Transfer) {
        val connectIQ = transfer.connectIQ ?: return
        val device = transfer.device
        val app = transfer.app
        try {
            if (device != null && app != null) {
                runCatching { connectIQ.unregisterForApplicationEvents(device, app) }
            }
            if (device != null) {
                runCatching { connectIQ.unregisterForDeviceEvents(device) }
            }
            connectIQ.shutdown(activityRef.get() ?: appContext)
        } catch (e: InvalidStateException) {
            // Already shut down; nothing to release.
        } catch (e: RuntimeException) {
            // Best-effort cleanup; the transfer result is already decided.
        }
    }

    private fun scheduleTimeoutLocked(
        transfer: Transfer,
        delayMs: Long,
        action: () -> Unit,
    ) {
        cancelTimeoutLocked(transfer)
        val runnable = Runnable {
            synchronized(lock) {
                if (isActiveLocked(transfer)) action()
            }
        }
        transfer.timeout = runnable
        handler.postDelayed(runnable, delayMs)
    }

    private fun cancelTimeoutLocked(transfer: Transfer) {
        transfer.timeout?.let { handler.removeCallbacks(it) }
        transfer.timeout = null
    }

    private fun postResult(onResult: (String) -> Unit, message: String) {
        handler.post { onResult(message) }
    }

    private fun Double.format(digits: Int) = "%.${digits}f".format(this)

    private companion object {
        /** Watch app UUID from watch/manifest.xml (no dashes). */
        const val WATCH_APP_ID = "49055b3ce6bf4255b08d3799a5cb1a7b"

        const val INIT_TIMEOUT_MS = 15_000L
        const val APP_INFO_TIMEOUT_MS = 10_000L
        const val OPEN_TIMEOUT_MS = 5_000L
        const val FIRST_SEND_STATUS_TIMEOUT_MS = 30_000L
        const val SEND_STATUS_TIMEOUT_MS = 15_000L
    }
}
