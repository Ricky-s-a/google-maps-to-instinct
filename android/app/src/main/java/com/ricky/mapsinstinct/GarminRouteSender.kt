package com.ricky.mapsinstinct

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.garmin.android.connectiq.ConnectIQ
import java.lang.ref.WeakReference

/**
 * Final outcome of one transfer, for callers that chain a second
 * transfer after the first (issue #65). [message] is the same
 * final text [GarminRouteSender.send]'s onResult receives.
 */
data class SendCompletion(val success: Boolean, val message: String)

/**
 * Sends a simplified route (plus the road underlay) to the watch app.
 * [onResult] receives progress updates and exactly one final message
 * (success or failure), always on the main thread. The optional
 * onComplete receives that final outcome once, after the final
 * onResult, so a caller can chain the road-underlay follow-up
 * (issue #65) without parsing progress text.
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
        /**
         * True when this route goes first and its road underlay
         * follows separately (issue #65); the final message then
         * says the underlay is pending instead of claiming no
         * roads were found.
         */
        underlayPending: Boolean = false,
        onComplete: ((SendCompletion) -> Unit)? = null,
        onResult: (String) -> Unit,
    )

    /**
     * Sends the road underlay for a route already sent on its own
     * (issue #65), as a protocol version 5 follow-up the watch
     * merges only into that exact route. Default implementations
     * report an error; the real sender and the debug file sender
     * override this.
     */
    fun sendUnderlayUpdate(
        route: Route,
        simplified: List<GeoPoint>,
        roads: List<RoadWay>,
        priorTimings: List<PhaseTiming> = emptyList(),
        shareStartedAtMs: Long = SystemClock.elapsedRealtime(),
        onComplete: ((SendCompletion) -> Unit)? = null,
        onResult: (String) -> Unit,
    ) {
        val message =
            "Error: road underlay follow-up is not supported by this sender."
        onResult(message)
        onComplete?.invoke(SendCompletion(false, message))
    }

    /**
     * Sends a route-less surrounding map (issue #107). Default
     * implementations report an error; the real sender and the
     * debug file sender override this.
     */
    fun sendSurroundingMap(
        center: GeoPoint,
        roads: List<RoadWay>,
        radiusMeters: Int,
        underlayFailure: String?,
        priorTimings: List<PhaseTiming> = emptyList(),
        shareStartedAtMs: Long = SystemClock.elapsedRealtime(),
        onComplete: ((SendCompletion) -> Unit)? = null,
        onResult: (String) -> Unit,
    ) {
        val message =
            "Error: surrounding map is not supported by this sender."
        onResult(message)
        onComplete?.invoke(SendCompletion(false, message))
    }

    /** Cancels any running transfer without a final callback. */
    fun cancel() {}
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
    hasLayers: Boolean = false,
): String = when {
    roadCount > 0 && hasLayers ->
        "$roadCount map lines ($roadPointCount points)" +
            (underlayFailure?.let { "; $it" } ?: "")
    roadCount > 0 -> "$roadCount roads ($roadPointCount points)" +
        (underlayFailure?.let { "; $it" } ?: "")
    underlayFailure != null -> "no road underlay: $underlayFailure"
    else -> "no roads found nearby"
}

/**
 * Final status text for a route-first send (issue #65): the
 * route message (whose underlay part still says "road underlay
 * pending") combined with how the underlay actually ended.
 * [underlay] is the follow-up transfer outcome, or null when no
 * follow-up was sent because the fetch failed or found no roads
 * ([fetchResult] then carries the reason). A missing underlay
 * always states that the route send itself succeeded, so a road
 * failure never reads as a route failure.
 */
internal fun combineRouteFirstMessages(
    routeMessage: String,
    underlay: SendCompletion?,
    fetchResult: RoadFetchResult?,
): String = when {
    underlay != null && underlay.success ->
        routeMessage.replace(
            "road underlay pending", "road underlay sent separately",
        ) + "\n" + underlay.message
    underlay != null ->
        routeMessage.replace(
            "road underlay pending", "road underlay failed to send",
        ) + "\nRoad underlay send failed: " +
            underlay.message.lineSequence().firstOrNull().orEmpty() +
            "\nThe route send itself succeeded; only the road " +
            "underlay is missing."
    else -> {
        val replaced = routeMessage.replace(
            "road underlay pending",
            underlayStatus(0, 0, fetchResult?.failureReason),
        )
        val failure = fetchResult?.failureReason
        if (failure == null) {
            replaced
        } else {
            replaced + "\nRoad fetch failed: $failure. " +
                "The route send itself succeeded; only the road " +
                "underlay is missing."
        }
    }
}

/**
 * Scheduling seam for the sender's timers and main-thread result
 * delivery (issue #41). Production posts to the main [Handler];
 * unit tests drive a fake scheduler over virtual time so pacing,
 * grace and timeout behaviour can be verified without waiting.
 */
internal interface TransferScheduler {
    /** Runs [task] as soon as the main thread is free. */
    fun post(task: () -> Unit)

    /** Runs [task] after [delayMs] unless cancelled first. */
    fun postDelayed(delayMs: Long, task: () -> Unit): Cancellable

    fun interface Cancellable {
        fun cancel()
    }
}

/** [TransferScheduler] backed by a [Handler] (the main looper). */
private class HandlerTransferScheduler(
    private val handler: Handler,
) : TransferScheduler {
    override fun post(task: () -> Unit) {
        handler.post { task() }
    }

    override fun postDelayed(
        delayMs: Long,
        task: () -> Unit,
    ): TransferScheduler.Cancellable {
        val runnable = Runnable { task() }
        handler.postDelayed(runnable, delayMs)
        return TransferScheduler.Cancellable {
            handler.removeCallbacks(runnable)
        }
    }
}

/**
 * Injectable dependencies of [ConnectIqGarminRouteSender] (issue
 * #41): the SDK call layer behind [ConnectIqGateway], scheduling,
 * the monotonic clock used for phase timings, and transfer-id
 * generation. Production wiring is in the sender's activity
 * constructor; unit tests substitute fakes for all four.
 */
internal class RouteSenderDependencies(
    /** Creates the SDK gateway for one transfer. */
    val gatewayFactory: () -> ConnectIqGateway,
    val scheduler: TransferScheduler,
    /** Monotonic milliseconds (SystemClock.elapsedRealtime). */
    val clock: () -> Long,
    val transferIdProvider: () -> Int,
    /**
     * Dedicated auto-reroute API key provisioned to the watch
     * with each route (issues #12, #119). Empty disables
     * rerouting. Never logged.
     */
    val rerouteApiKey: String = "",
    /**
     * Wall-clock epoch seconds, stamped into the sent-time
     * message at transfer creation (issue #64) so the watch
     * can refuse to auto-record a route that sat queued in
     * its mailbox. The monotonic [clock] cannot serve this:
     * the watch compares against its own wall clock.
     */
    val wallClockEpochSec: () -> Long =
        { System.currentTimeMillis() / 1000 },
)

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
 *
 * SDK calls go through [ConnectIqGateway] so this state machine can
 * be unit-tested against a fake SDK layer (issue #41).
 */
class ConnectIqGarminRouteSender internal constructor(
    dependencies: RouteSenderDependencies,
) : GarminRouteSender {

    constructor(
        activity: Activity,
        connectType: ConnectIQ.IQConnectType =
            ConnectIQ.IQConnectType.WIRELESS,
    ) : this(androidDependencies(activity, connectType))

    private val gatewayFactory = dependencies.gatewayFactory
    private val scheduler = dependencies.scheduler
    private val clock = dependencies.clock
    private val transferIdProvider = dependencies.transferIdProvider
    private val rerouteApiKey = dependencies.rerouteApiKey
    private val wallClockEpochSec = dependencies.wallClockEpochSec
    private val lock = Any()

    private var active: Transfer? = null
    private var pending: Transfer? = null

    private class Transfer(
        /** Route distance for the status text; 0 for a map. */
        val routeDistanceMeters: Double,
        /** True for a route-less surrounding map (issue #107). */
        val surroundingMap: Boolean,
        val encoded: RoutePayload.EncodedTransfer,
        val underlayFailure: String?,
        val priorTimings: List<PhaseTiming>,
        val shareStartedAtMs: Long,
        // Timing mark (issue #35), monotonic milliseconds, taken
        // when the transfer is created (after encoding).
        val sendCalledAtMs: Long,
        // Wall-clock share time for the sent-time message
        // (issue #64), captured at creation so time spent
        // waiting for the watch to open counts against the
        // route's freshness, as it should.
        val sentAtEpochSec: Long,
        val onResult: (String) -> Unit,
        /** True for a route-first send awaiting its underlay (#65). */
        val underlayPending: Boolean = false,
        /** True for the version 5 underlay follow-up itself (#65). */
        val underlayUpdate: Boolean = false,
        val onComplete: ((SendCompletion) -> Unit)? = null,
    ) {
        var firstChunkAtMs: Long = 0L
        var graceStartedAtMs: Long = 0L
        var gateway: ConnectIqGateway? = null
        var candidates: List<ConnectIqDeviceHandle> = emptyList()
        var candidateIndex: Int = 0
        var fallbackDevice: ConnectIqDeviceHandle? = null
        var fallbackApp: ConnectIqAppHandle? = null
        var device: ConnectIqDeviceHandle? = null
        var app: ConnectIqAppHandle? = null
        val sequencer = TransferSequencer(encoded.transferId, encoded.chunks.size)
        // Set when the reroute key message was handed to the
        // gateway for this transfer (issue #12); only drives
        // the final status text.
        var rerouteKeySent: Boolean = false
        var timeout: TransferScheduler.Cancellable? = null

        // Pipelined sends (issue #47) need one timer per scheduled
        // chunk and one send-status timeout per in-flight chunk;
        // the single [timeout] slot above only covers the
        // connect/open/grace phases.
        val scheduledSends = mutableMapOf<Int, TransferScheduler.Cancellable>()
        val chunkTimeouts = mutableMapOf<Int, TransferScheduler.Cancellable>()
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
        underlayPending: Boolean,
        onComplete: ((SendCompletion) -> Unit)?,
        onResult: (String) -> Unit,
    ) {
        val encoded = try {
            RoutePayload.encode(
                route, simplified, roads, transferIdProvider(), activityType,
            )
        } catch (e: Exception) {
            val message = "Error: could not encode route (${e.message})"
            postResult(onResult, message)
            postCompletion(onComplete, SendCompletion(false, message))
            return
        }
        startTransfer(
            Transfer(
                route.distanceMeters,
                false,
                encoded,
                underlayFailure,
                priorTimings,
                shareStartedAtMs,
                clock(),
                wallClockEpochSec(),
                onResult,
                underlayPending = underlayPending,
                onComplete = onComplete,
            ),
        )
    }

    override fun sendUnderlayUpdate(
        route: Route,
        simplified: List<GeoPoint>,
        roads: List<RoadWay>,
        priorTimings: List<PhaseTiming>,
        shareStartedAtMs: Long,
        onComplete: ((SendCompletion) -> Unit)?,
        onResult: (String) -> Unit,
    ) {
        val encoded = try {
            RoutePayload.encodeUnderlayUpdate(
                route, simplified, roads, transferIdProvider(),
            )
        } catch (e: Exception) {
            val message =
                "Error: could not encode road underlay (${e.message})"
            postResult(onResult, message)
            postCompletion(onComplete, SendCompletion(false, message))
            return
        }
        startTransfer(
            Transfer(
                route.distanceMeters,
                false,
                encoded,
                underlayFailure = null,
                priorTimings = priorTimings,
                shareStartedAtMs = shareStartedAtMs,
                sendCalledAtMs = clock(),
                // No sent-time message for the follow-up: it
                // must not re-judge the route freshness (#64).
                sentAtEpochSec = 0L,
                onResult = onResult,
                underlayUpdate = true,
                onComplete = onComplete,
            ),
        )
    }

    override fun sendSurroundingMap(
        center: GeoPoint,
        roads: List<RoadWay>,
        radiusMeters: Int,
        underlayFailure: String?,
        priorTimings: List<PhaseTiming>,
        shareStartedAtMs: Long,
        onComplete: ((SendCompletion) -> Unit)?,
        onResult: (String) -> Unit,
    ) {
        val encoded = try {
            RoutePayload.encodeSurroundingMap(
                center, roads, radiusMeters, transferIdProvider(),
            )
        } catch (e: Exception) {
            val message = "Error: could not encode map (${e.message})"
            postResult(onResult, message)
            postCompletion(onComplete, SendCompletion(false, message))
            return
        }
        startTransfer(
            Transfer(
                0.0,
                true,
                encoded,
                underlayFailure,
                priorTimings,
                shareStartedAtMs,
                clock(),
                wallClockEpochSec(),
                onResult,
                onComplete = onComplete,
            ),
        )
    }

    private fun startTransfer(transfer: Transfer) {
        val onResult = transfer.onResult
        synchronized(lock) {
            if (active == null) {
                active = transfer
                startLocked(transfer)
            } else {
                // Supersede the running transfer; it is shut down and the
                // new one starts from finishLocked via the pending slot.
                pending?.let {
                    val message =
                        "Route send superseded by a newer share."
                    postResult(it.onResult, message)
                    postCompletion(
                        it.onComplete, SendCompletion(false, message),
                    )
                }
                pending = transfer
                val old = active
                active = null
                if (old != null) finishLocked(old, "Route send superseded by a newer share.")
            }
        }
    }

    /** Cancels any running or pending transfer without a final callback. */
    override fun cancel() {
        synchronized(lock) {
            pending = null
            val old = active
            active = null
            if (old != null) {
                old.finished = true
                cancelTimeoutLocked(old)
                old.scheduledSends.values.forEach { it.cancel() }
                old.scheduledSends.clear()
                old.chunkTimeouts.values.forEach { it.cancel() }
                old.chunkTimeouts.clear()
                shutdownLocked(old)
            }
        }
    }

    // -- SDK lifecycle ---------------------------------------------------

    private fun startLocked(transfer: Transfer) {
        postResult(transfer.onResult, "Connecting to watch...")
        val gateway = gatewayFactory()
        transfer.gateway = gateway
        scheduleTimeoutLocked(transfer, INIT_TIMEOUT_MS) {
            failLocked(transfer, "Garmin Connect Mobile did not respond. " +
                "Check that it is installed and the watch is connected.")
        }
        try {
            gateway.initialize(
                object : ConnectIqGateway.SdkListener {
                    override fun onSdkReady() {
                        synchronized(lock) {
                            if (!isActiveLocked(transfer)) return
                            cancelTimeoutLocked(transfer)
                            findDeviceLocked(transfer)
                        }
                    }

                    override fun onInitializeError(
                        status: ConnectIqSdkErrorStatus,
                    ) {
                        synchronized(lock) {
                            if (!isActiveLocked(transfer)) return
                            failLocked(
                                transfer,
                                when (status) {
                                    ConnectIqSdkErrorStatus.GCM_NOT_INSTALLED ->
                                        "Garmin Connect Mobile is not installed; " +
                                            "it is required to reach the watch."
                                    ConnectIqSdkErrorStatus.GCM_UPGRADE_NEEDED ->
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
        val gateway = transfer.gateway ?: return
        val connected = try {
            gateway.getConnectedDevices()
        } catch (e: ConnectIqInvalidStateException) {
            failLocked(transfer, "Garmin connection is not ready (${e.message}).")
            return
        } catch (e: ConnectIqServiceUnavailableException) {
            failLocked(transfer, "Garmin Connect Mobile service is unavailable. " +
                "Open Garmin Connect Mobile and try again.")
            return
        }
        if (connected.isEmpty()) {
            val known = runCatching { gateway.getKnownDevices() }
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
        val gateway = transfer.gateway ?: return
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
            gateway.getApplicationInfo(
                WATCH_APP_ID,
                device,
                object : ConnectIqGateway.ApplicationInfoListener {
                    override fun onApplicationInfoReceived(
                        app: ConnectIqAppHandle,
                    ) {
                        synchronized(lock) {
                            if (!isActiveLocked(transfer)) return
                            if (transfer.candidates.getOrNull(
                                    transfer.candidateIndex) !== device) return
                            cancelTimeoutLocked(transfer)
                            when (app.status) {
                                ConnectIqAppStatus.INSTALLED ->
                                    selectDeviceLocked(transfer, device, app)
                                ConnectIqAppStatus.UNKNOWN -> {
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

                    override fun onApplicationNotInstalled(
                        applicationId: String,
                    ) {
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
        } catch (e: ConnectIqInvalidStateException) {
            failLocked(transfer, "Garmin connection is not ready (${e.message}).")
        } catch (e: ConnectIqServiceUnavailableException) {
            failLocked(transfer, "Garmin Connect Mobile service is unavailable. " +
                "Open Garmin Connect Mobile and try again.")
        }
    }

    private fun selectDeviceLocked(
        transfer: Transfer,
        device: ConnectIqDeviceHandle,
        app: ConnectIqAppHandle,
    ) {
        val gateway = transfer.gateway ?: return
        transfer.device = device
        transfer.app = app
        try {
            gateway.registerForDeviceEvents(
                device,
                object : ConnectIqGateway.DeviceEventListener {
                    override fun onDeviceStatusChanged(
                        status: ConnectIqDeviceStatus,
                    ) {
                        synchronized(lock) {
                            if (!isActiveLocked(transfer)) return
                            if (status == ConnectIqDeviceStatus.NOT_CONNECTED ||
                                status == ConnectIqDeviceStatus.NOT_PAIRED
                            ) {
                                failLocked(transfer, "Watch disconnected during transfer.")
                            }
                        }
                    }
                },
            )
            gateway.registerForAppEvents(
                device,
                app,
                object : ConnectIqGateway.ApplicationEventListener {
                    override fun onMessageReceived(
                        messageData: List<Any>,
                        status: ConnectIqMessageStatus,
                    ) {
                        if (status != ConnectIqMessageStatus.SUCCESS) return
                        val ack = RoutePayload.parseAck(messageData) ?: return
                        synchronized(lock) {
                            if (isActiveLocked(transfer)) onAckLocked(transfer, ack)
                        }
                    }
                },
            )
        } catch (e: ConnectIqInvalidStateException) {
            failLocked(transfer, "Garmin connection is not ready (${e.message}).")
            return
        } catch (e: ConnectIqServiceUnavailableException) {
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
        val gateway = transfer.gateway ?: return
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
                sendSentAtLocked(transfer)
                sendRerouteKeyLocked(transfer)
                executeActionLocked(transfer, transfer.sequencer.start())
            }
        }
        scheduleTimeoutLocked(transfer, OPEN_TIMEOUT_MS) { proceed() }
        try {
            gateway.openApplication(
                device,
                app,
                object : ConnectIqGateway.OpenApplicationListener {
                    override fun onOpenApplicationResponse(
                        status: ConnectIqOpenApplicationStatus,
                    ) {
                        if (status ==
                            ConnectIqOpenApplicationStatus.APP_IS_NOT_INSTALLED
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
        } catch (e: ConnectIqInvalidStateException) {
            proceed()
        } catch (e: ConnectIqServiceUnavailableException) {
            failLocked(transfer, "Garmin Connect Mobile service is unavailable. " +
                "Open Garmin Connect Mobile and try again.")
        }
    }

    // -- Chunk transfer ----------------------------------------------------
    //
    // Sequencing decisions live in TransferSequencer (unit-tested,
    // issues #24, #47): chunks are pipelined with pacing instead of
    // waiting for each sendMessage SUCCESS (a ~3.6 s round-trip per
    // chunk on a real watch), mailbox delivery of every chunk is
    // success, and watch acknowledgements are only a bonus signal
    // (confirmation / missing-chunk re-send), never a requirement.

    private fun executeActionLocked(
        transfer: Transfer,
        action: TransferSequencer.Action,
    ) {
        when (action) {
            is TransferSequencer.Action.Send -> {
                // One timer per scheduled chunk: several pipelined
                // sends can be pending at once (issue #47), so this
                // must not go through the single timeout slot.
                transfer.scheduledSends[action.index]?.cancel()
                transfer.scheduledSends[action.index] =
                    scheduler.postDelayed(action.delayMs) {
                        synchronized(lock) {
                            transfer.scheduledSends.remove(action.index)
                            if (isActiveLocked(transfer)) {
                                sendChunkLocked(transfer, action.index)
                            }
                        }
                    }
            }
            is TransferSequencer.Action.WaitGrace -> {
                transfer.graceStartedAtMs = clock()
                postResult(transfer.onResult, "Confirming with watch...")
                scheduleTimeoutLocked(transfer, action.delayMs) {
                    executeActionLocked(transfer, transfer.sequencer.onGraceTimeout())
                }
            }
            is TransferSequencer.Action.FinishSuccess -> finishLocked(
                transfer,
                successMessage(transfer, action.watchConfirmed),
                success = true,
            )
            is TransferSequencer.Action.Fail -> finishLocked(transfer, action.message)
            TransferSequencer.Action.None -> Unit
        }
    }

    /**
     * Provisions the dedicated auto-reroute key to the watch
     * (issues #12, #119), queued in the mailbox ahead of the
     * route chunks and bound to this transfer id. Fire and
     * forget: if the message is lost or rejected, the route
     * still arrives and only rerouting stays disabled, so a
     * failure here must never fail the transfer. Route
     * transfers only; a surrounding map has no rerouting and
     * clears any held key on the watch by completing without
     * one. The key itself is never logged.
     */
    private fun sendRerouteKeyLocked(transfer: Transfer) {
        // An underlay follow-up (#65) carries no key: the key
        // provisioned with the route itself stays bound to that
        // route on the watch, untouched by the follow-up.
        if (transfer.surroundingMap || transfer.underlayUpdate) return
        val message = RerouteKeyMessage.encode(
            transfer.encoded.transferId, rerouteApiKey,
        ) ?: return
        val gateway = transfer.gateway ?: return
        val device = transfer.device ?: return
        val app = transfer.app ?: return
        try {
            gateway.sendMessage(
                device,
                app,
                message,
                object : ConnectIqGateway.SendMessageListener {
                    override fun onMessageStatus(
                        status: ConnectIqMessageStatus,
                    ) {
                        // Delivery is a bonus, like chunk
                        // acknowledgements (issue #24): the
                        // watch applies the key when the bound
                        // transfer completes, whenever the
                        // message arrives.
                    }
                },
            )
            transfer.rerouteKeySent = true
        } catch (e: ConnectIqInvalidStateException) {
            // Rerouting stays disabled for this route.
        } catch (e: ConnectIqServiceUnavailableException) {
            // Rerouting stays disabled for this route.
        }
    }

    /**
     * Sends the share time bound to this transfer (issue
     * #64), queued in the mailbox ahead of the route chunks.
     * Fire and forget like the reroute key: if the message
     * is lost, the route still arrives and the watch treats
     * it as unknown-age (OLD ROUTE, manual recording start)
     * instead of auto-recording, so a failure here must
     * never fail the transfer.
     */
    private fun sendSentAtLocked(transfer: Transfer) {
        val message = RouteSentAtMessage.encode(
            transfer.encoded.transferId, transfer.sentAtEpochSec,
        ) ?: return
        val gateway = transfer.gateway ?: return
        val device = transfer.device ?: return
        val app = transfer.app ?: return
        try {
            gateway.sendMessage(
                device,
                app,
                message,
                object : ConnectIqGateway.SendMessageListener {
                    override fun onMessageStatus(
                        status: ConnectIqMessageStatus,
                    ) {
                        // Delivery is a bonus; the watch also
                        // accepts the sent time after the route
                        // completes.
                    }
                },
            )
        } catch (e: ConnectIqInvalidStateException) {
            // Unknown-age on the watch; manual start remains.
        } catch (e: ConnectIqServiceUnavailableException) {
            // Unknown-age on the watch; manual start remains.
        }
    }

    private fun successMessage(transfer: Transfer, watchConfirmed: Boolean): String {
        val encoded = transfer.encoded
        val underlay = if (transfer.underlayPending) {
            // Route-first send (#65): the underlay result is not
            // known yet and must not read as "no roads found".
            "road underlay pending"
        } else {
            underlayStatus(
                encoded.roadCount, encoded.roadPointCount,
                transfer.underlayFailure,
                hasLayers = encoded.hasLayers,
            )
        }
        val confirmation = if (watchConfirmed) {
            "confirmed by watch"
        } else {
            // Delivery to the mailbox succeeded for every chunk, but
            // no acknowledgement came back (known Garmin Connect
            // Mobile bug, issue #24). That is still success; the
            // route shows when Maps Route is open on the watch.
            "watch display unconfirmed; if nothing appears, update the watch app first and share again"
        }
        if (transfer.surroundingMap) {
            return "Surrounding map sent to watch: $underlay, " +
                "no route, no recording ($confirmation). " +
                "Map data (c) OpenStreetMap contributors."
        }
        if (transfer.underlayUpdate) {
            // The watch merges this only into the identical route
            // already shown and drops it otherwise (#65), which
            // the phone cannot observe beyond the acknowledgement.
            return "Road underlay sent to watch: $underlay " +
                "($confirmation). " +
                "Map data (c) OpenStreetMap contributors."
        }
        val reroute = if (transfer.rerouteKeySent) {
            "auto-reroute ready"
        } else {
            "auto-reroute off (no reroute key)"
        }
        return "Route sent to watch: ${encoded.routePointCount} points, " +
            "${(transfer.routeDistanceMeters / 1000).format(1)} km, " +
            "$underlay, ${recordingStatus(encoded.activityType)}, " +
            "$reroute ($confirmation)."
    }

    private fun sendChunkLocked(transfer: Transfer, index: Int) {
        val gateway = transfer.gateway ?: return
        val device = transfer.device ?: return
        val app = transfer.app ?: return
        val chunks = transfer.encoded.chunks
        if (index !in chunks.indices) return
        // Starting this send issues the next pipelined send (or a
        // terminal failure if the send budget is exhausted).
        val nextAction = transfer.sequencer.onSendStarted(index)
        executeActionLocked(transfer, nextAction)
        if (nextAction is TransferSequencer.Action.Fail) return
        if (transfer.firstChunkAtMs == 0L) {
            transfer.firstChunkAtMs = clock()
        }
        postResult(
            transfer.onResult,
            when {
                transfer.surroundingMap ->
                    "Sending map to watch... ${index + 1}/${chunks.size}"
                transfer.underlayUpdate ->
                    "Sending road underlay to watch... " +
                        "${index + 1}/${chunks.size}"
                else ->
                    "Sending route to watch... ${index + 1}/${chunks.size}"
            },
        )
        // If the send-status callback itself never arrives, treat it
        // as a retryable failure; the receiver deduplicates by index
        // if the chunk was in fact delivered. The first chunk gets
        // longer, as Garmin Connect Mobile may still be waking up /
        // showing the open-app prompt.
        transfer.chunkTimeouts[index]?.cancel()
        transfer.chunkTimeouts[index] = scheduler.postDelayed(
            if (index == 0) FIRST_SEND_STATUS_TIMEOUT_MS else SEND_STATUS_TIMEOUT_MS,
        ) {
            synchronized(lock) {
                transfer.chunkTimeouts.remove(index)
                if (isActiveLocked(transfer)) {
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
            }
        }
        try {
            gateway.sendMessage(
                device,
                app,
                chunks[index],
                object : ConnectIqGateway.SendMessageListener {
                    override fun onMessageStatus(
                        status: ConnectIqMessageStatus,
                    ) {
                        synchronized(lock) {
                            if (!isActiveLocked(transfer)) return
                            if (!transfer.sequencer.isInFlight(index)) return
                            transfer.chunkTimeouts.remove(index)?.cancel()
                            val action = when (status) {
                                ConnectIqMessageStatus.SUCCESS ->
                                    // Delivered to the watch app mailbox.
                                    // Pipelined sends are already on
                                    // their way (issue #47); no waiting
                                    // for the watch acknowledgement
                                    // either (issue #24).
                                    transfer.sequencer.onDeliverySuccess(index)
                                ConnectIqMessageStatus.FAILURE_MESSAGE_TOO_LARGE,
                                ConnectIqMessageStatus.FAILURE_INVALID_FORMAT,
                                ConnectIqMessageStatus.FAILURE_UNSUPPORTED_TYPE,
                                ConnectIqMessageStatus.FAILURE_INVALID_DEVICE,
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
        } catch (e: ConnectIqInvalidStateException) {
            failLocked(transfer, "Garmin connection is not ready (${e.message}).")
        } catch (e: ConnectIqServiceUnavailableException) {
            transfer.chunkTimeouts.remove(index)?.cancel()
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

    private fun finishLocked(
        transfer: Transfer,
        message: String,
        success: Boolean = false,
    ) {
        if (transfer.finished) return
        transfer.finished = true
        cancelTimeoutLocked(transfer)
        transfer.scheduledSends.values.forEach { it.cancel() }
        transfer.scheduledSends.clear()
        transfer.chunkTimeouts.values.forEach { it.cancel() }
        transfer.chunkTimeouts.clear()
        if (active === transfer) active = null
        shutdownLocked(transfer)
        val finalMessage = message + "\n" + timingSummary(transfer)
        postResult(transfer.onResult, finalMessage)
        postCompletion(
            transfer.onComplete,
            SendCompletion(success, finalMessage),
        )
        // If shutdown does not call back (e.g. init never completed),
        // still start a pending transfer shortly after.
        scheduler.postDelayed(1_000) {
            synchronized(lock) { startPendingLocked() }
        }
    }

    /**
     * Phase timings for the final status (issue #35): the phases
     * measured before sending, plus connect (SDK init, device and
     * app lookup, open prompt), send (first chunk to last mailbox
     * delivery) and ack wait (grace actually waited; 0 when a
     * complete ACK finished the transfer early).
     */
    private fun timingSummary(transfer: Transfer): String {
        val nowMs = clock()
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
        val gateway = transfer.gateway ?: return
        val device = transfer.device
        val app = transfer.app
        try {
            if (device != null && app != null) {
                runCatching { gateway.unregisterForApplicationEvents(device, app) }
            }
            if (device != null) {
                runCatching { gateway.unregisterForDeviceEvents(device) }
            }
            gateway.shutdown()
        } catch (e: ConnectIqInvalidStateException) {
            // Already shut down; nothing to release.
        } catch (e: ConnectIqServiceUnavailableException) {
            // Best-effort cleanup; the transfer result is already decided.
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
        transfer.timeout = scheduler.postDelayed(delayMs) {
            synchronized(lock) {
                if (isActiveLocked(transfer)) action()
            }
        }
    }

    private fun cancelTimeoutLocked(transfer: Transfer) {
        transfer.timeout?.cancel()
        transfer.timeout = null
    }

    private fun postResult(onResult: (String) -> Unit, message: String) {
        scheduler.post { onResult(message) }
    }

    private fun postCompletion(
        onComplete: ((SendCompletion) -> Unit)?,
        completion: SendCompletion,
    ) {
        if (onComplete != null) {
            scheduler.post { onComplete(completion) }
        }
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

        /**
         * Production wiring: real SDK gateway (activity held weakly,
         * as before), main-looper scheduling, elapsed-realtime clock
         * and the wall-clock-derived transfer id.
         */
        fun androidDependencies(
            activity: Activity,
            connectType: ConnectIQ.IQConnectType =
                ConnectIQ.IQConnectType.WIRELESS,
        ): RouteSenderDependencies {
            val appContext = activity.applicationContext
            val activityRef = WeakReference(activity)
            return RouteSenderDependencies(
                gatewayFactory = {
                    SdkConnectIqGateway(appContext, activityRef, connectType)
                },
                scheduler = HandlerTransferScheduler(
                    Handler(Looper.getMainLooper()),
                ),
                clock = { SystemClock.elapsedRealtime() },
                transferIdProvider = {
                    ((System.currentTimeMillis() and 0x7fff_ffffL).toInt())
                        .coerceAtLeast(1)
                },
                rerouteApiKey = RerouteKeyMessage.resolveKey(
                    BuildConfig.GOOGLE_REROUTE_API_KEY,
                    BuildConfig.GOOGLE_ROUTES_API_KEY,
                ),
            )
        }
    }
}
