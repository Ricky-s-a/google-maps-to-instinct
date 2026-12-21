package com.ricky.mapsinstinct

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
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
        onResult: (String) -> Unit,
    )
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
 * open the app -> send the payload chunks stop-and-wait (see
 * [RoutePayload] for the wire format) -> shut the SDK down.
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
        val onResult: (String) -> Unit,
    ) {
        var connectIQ: ConnectIQ? = null
        var candidates: List<IQDevice> = emptyList()
        var candidateIndex: Int = 0
        var fallbackDevice: IQDevice? = null
        var fallbackApp: IQApp? = null
        var device: IQDevice? = null
        var app: IQApp? = null
        var chunkIndex: Int = 0
        var attempt: Int = 0
        var totalSends: Int = 0
        var timeout: Runnable? = null
        var finished: Boolean = false
    }

    override fun send(
        route: Route,
        simplified: List<GeoPoint>,
        roads: List<RoadWay>,
        onResult: (String) -> Unit,
    ) {
        val transfer = try {
            val transferId =
                ((System.currentTimeMillis() and 0x7fff_ffffL).toInt()).coerceAtLeast(1)
            Transfer(route, RoutePayload.encode(route, simplified, roads, transferId), onResult)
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
     * failed open response does not block sending; the first chunk
     * simply gets a longer acknowledgement timeout while the user
     * accepts the prompt.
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
                transfer.chunkIndex = 0
                transfer.attempt = 0
                sendChunkLocked(transfer)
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

    private fun sendChunkLocked(transfer: Transfer) {
        val connectIQ = transfer.connectIQ ?: return
        val device = transfer.device ?: return
        val app = transfer.app ?: return
        val chunks = transfer.encoded.chunks
        if (transfer.chunkIndex >= chunks.size) return
        transfer.attempt += 1
        transfer.totalSends += 1
        if (transfer.totalSends > chunks.size * MAX_SENDS_PER_CHUNK + MAX_SENDS_SLACK) {
            failLocked(transfer, "Watch transfer did not converge; please share again.")
            return
        }
        val index = transfer.chunkIndex
        postResult(
            transfer.onResult,
            "Sending route to watch... ${index + 1}/${chunks.size}",
        )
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
                            if (transfer.chunkIndex != index) return
                            when (status) {
                                ConnectIQ.IQMessageStatus.SUCCESS -> {
                                    // Delivered to the mailbox; now wait for
                                    // the watch app itself to acknowledge.
                                    val timeout = if (index == 0) {
                                        FIRST_ACK_TIMEOUT_MS
                                    } else {
                                        ACK_TIMEOUT_MS
                                    }
                                    scheduleTimeoutLocked(transfer, timeout) {
                                        retryOrFailLocked(
                                            transfer,
                                            "Watch did not acknowledge the route. " +
                                                "Open Maps Route on the watch and share again.",
                                        )
                                    }
                                }
                                ConnectIQ.IQMessageStatus.FAILURE_MESSAGE_TOO_LARGE,
                                ConnectIQ.IQMessageStatus.FAILURE_INVALID_FORMAT,
                                ConnectIQ.IQMessageStatus.FAILURE_UNSUPPORTED_TYPE,
                                ConnectIQ.IQMessageStatus.FAILURE_INVALID_DEVICE,
                                -> failLocked(
                                    transfer,
                                    "Watch rejected the route message ($status).",
                                )
                                else -> retryOrFailLocked(
                                    transfer,
                                    "Sending to the watch failed ($status). " +
                                        "Check the watch connection and share again.",
                                )
                            }
                        }
                    }
                },
            )
        } catch (e: InvalidStateException) {
            failLocked(transfer, "Garmin connection is not ready (${e.message}).")
        } catch (e: ServiceUnavailableException) {
            retryOrFailLocked(
                transfer,
                "Garmin Connect Mobile service is unavailable. " +
                    "Open Garmin Connect Mobile and try again.",
            )
        }
    }

    private fun onAckLocked(transfer: Transfer, ack: RoutePayload.WatchAck) {
        if (ack.transferId != transfer.encoded.transferId) return
        if (!ack.complete && ack.chunkIndex < transfer.chunkIndex
            && ack.nextExpectedIndex == transfer.chunkIndex) return
        val totalChunks = transfer.encoded.chunks.size
        when {
            ack.nextExpectedIndex < 0 -> failLocked(
                transfer,
                "Watch could not assemble the route; please share again.",
            )
            ack.complete && ack.nextExpectedIndex >= totalChunks -> {
                val encoded = transfer.encoded
                val underlay = if (encoded.roadCount == 0) {
                    "no road underlay"
                } else {
                    "${encoded.roadCount} roads (${encoded.roadPointCount} points)"
                }
                finishLocked(
                    transfer,
                    "Route sent to watch: ${encoded.routePointCount} points, " +
                        "${(transfer.route.distanceMeters / 1000).format(1)} km, $underlay.",
                )
            }
            ack.nextExpectedIndex > transfer.chunkIndex -> {
                cancelTimeoutLocked(transfer)
                transfer.chunkIndex = minOf(ack.nextExpectedIndex, totalChunks)
                transfer.attempt = 0
                if (transfer.chunkIndex < totalChunks) sendChunkLocked(transfer)
            }
            ack.nextExpectedIndex <= transfer.chunkIndex -> {
                // The watch is missing an earlier chunk (or this is a
                // duplicate acknowledgement); resend from where it is.
                cancelTimeoutLocked(transfer)
                transfer.chunkIndex = ack.nextExpectedIndex
                transfer.attempt = 0
                sendChunkLocked(transfer)
            }
        }
    }

    private fun retryOrFailLocked(transfer: Transfer, failureMessage: String) {
        if (transfer.attempt >= MAX_ATTEMPTS_PER_CHUNK) {
            failLocked(transfer, failureMessage)
            return
        }
        scheduleTimeoutLocked(transfer, RETRY_DELAY_MS) { sendChunkLocked(transfer) }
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
        postResult(transfer.onResult, message)
        // If shutdown does not call back (e.g. init never completed),
        // still start a pending transfer shortly after.
        handler.postDelayed({ synchronized(lock) { startPendingLocked() } }, 1_000)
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
        const val FIRST_ACK_TIMEOUT_MS = 30_000L
        const val ACK_TIMEOUT_MS = 15_000L
        const val RETRY_DELAY_MS = 1_000L
        const val MAX_ATTEMPTS_PER_CHUNK = 3
        const val MAX_SENDS_PER_CHUNK = 4
        const val MAX_SENDS_SLACK = 10
    }
}
