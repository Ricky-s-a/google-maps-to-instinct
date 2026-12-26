package com.ricky.mapsinstinct

import android.app.Activity
import android.os.Handler
import android.os.Looper
import java.lang.ref.WeakReference

/**
 * Tells the watch app that a course file is waiting on the
 * local HTTP server (issue #53, plan B).
 *
 * Message format (a plain list, distinct from the route-chunk
 * lists whose first element is a protocol version number):
 *   ["course", port, token, courseName]
 * The watch then downloads http://127.0.0.1:port/token/course.fit
 * through Garmin Connect Mobile and offers Press Start.
 *
 * Flow mirrors the route sender's opening moves: initialize
 * SDK -> first connected device with the app installed -> open
 * the app -> send the message. Unlike the chunk transfer there
 * is no sequencing to verify, so this stays a small state
 * machine over [ConnectIqGateway]; failures are reported once
 * through [onResult] and the caller offers the plan A fallback.
 */
class CourseWatchNotifier(activity: Activity) {

    private val appContext = activity.applicationContext
    private val activityRef = WeakReference(activity)
    private val handler = Handler(Looper.getMainLooper())

    @Volatile private var finished = false
    private var gateway: ConnectIqGateway? = null
    private var timeout: Runnable? = null

    fun notifyCourse(
        port: Int,
        token: String,
        courseName: String,
        onResult: (String?) -> Unit,
    ) {
        finished = false
        val gateway = SdkConnectIqGateway(appContext, activityRef)
        this.gateway = gateway

        fun finish(error: String?) {
            if (finished) return
            finished = true
            timeout?.let { handler.removeCallbacks(it) }
            runCatching { gateway.shutdown() }
            handler.post { onResult(error) }
        }

        timeout = Runnable {
            finish("Timed out talking to the watch through Garmin Connect Mobile.")
        }.also { handler.postDelayed(it, TIMEOUT_MS) }

        try {
            gateway.initialize(object : ConnectIqGateway.SdkListener {
                override fun onSdkReady() {
                    val devices = runCatching { gateway.getConnectedDevices() }
                        .getOrDefault(emptyList())
                    if (devices.isEmpty()) {
                        finish(
                            "No Garmin watch is connected in Garmin " +
                                "Connect Mobile.",
                        )
                        return
                    }
                    queryDevice(gateway, devices, 0, port, token, courseName, ::finish)
                }

                override fun onInitializeError(
                    status: ConnectIqSdkErrorStatus,
                ) {
                    finish("Garmin Connect Mobile is unavailable ($status).")
                }

                override fun onSdkShutDown() {}
            })
        } catch (e: Exception) {
            finish("Garmin connection failed (${e.message}).")
        }
    }

    fun cancel() {
        finished = true
        timeout?.let { handler.removeCallbacks(it) }
        runCatching { gateway?.shutdown() }
    }

    private fun queryDevice(
        gateway: ConnectIqGateway,
        devices: List<ConnectIqDeviceHandle>,
        index: Int,
        port: Int,
        token: String,
        courseName: String,
        finish: (String?) -> Unit,
    ) {
        if (finished) return
        if (index >= devices.size) {
            finish(
                "Maps Route is not installed on the connected watch. " +
                    "Copy route.prg to GARMIN/APPS/ over USB first.",
            )
            return
        }
        val device = devices[index]
        try {
            gateway.getApplicationInfo(
                WATCH_APP_ID,
                device,
                object : ConnectIqGateway.ApplicationInfoListener {
                    override fun onApplicationInfoReceived(
                        app: ConnectIqAppHandle,
                    ) {
                        if (app.status == ConnectIqAppStatus.INSTALLED ||
                            app.status == ConnectIqAppStatus.UNKNOWN
                        ) {
                            openAndSend(
                                gateway, device, app,
                                port, token, courseName, finish,
                            )
                        } else {
                            queryDevice(
                                gateway, devices, index + 1,
                                port, token, courseName, finish,
                            )
                        }
                    }

                    override fun onApplicationNotInstalled(
                        applicationId: String,
                    ) {
                        queryDevice(
                            gateway, devices, index + 1,
                            port, token, courseName, finish,
                        )
                    }
                },
            )
        } catch (e: Exception) {
            finish("Garmin connection failed (${e.message}).")
        }
    }

    private fun openAndSend(
        gateway: ConnectIqGateway,
        device: ConnectIqDeviceHandle,
        app: ConnectIqAppHandle,
        port: Int,
        token: String,
        courseName: String,
        finish: (String?) -> Unit,
    ) {
        var sent = false
        fun send() {
            if (sent || finished) return
            sent = true
            try {
                gateway.sendMessage(
                    device,
                    app,
                    listOf<Any>("course", port, token, courseName),
                    object : ConnectIqGateway.SendMessageListener {
                        override fun onMessageStatus(
                            status: ConnectIqMessageStatus,
                        ) {
                            if (status == ConnectIqMessageStatus.SUCCESS) {
                                finish(null)
                            } else {
                                finish(
                                    "Watch rejected the course " +
                                        "notification ($status).",
                                )
                            }
                        }
                    },
                )
            } catch (e: Exception) {
                finish("Garmin connection failed (${e.message}).")
            }
        }
        // Prompt the watch to open Maps Route; the message is
        // queued in the app mailbox even if the prompt is not
        // accepted immediately, so send regardless of the open
        // response (same reasoning as the route sender).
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
                            finish(
                                "Maps Route is not installed on the watch.",
                            )
                        } else {
                            send()
                        }
                    }
                },
            )
            handler.postDelayed({ send() }, OPEN_FALLBACK_MS)
        } catch (e: Exception) {
            send()
        }
    }

    companion object {
        /** Watch app UUID from watch/manifest.xml (no dashes). */
        const val WATCH_APP_ID = "49055b3ce6bf4255b08d3799a5cb1a7b"
        private const val TIMEOUT_MS = 30_000L
        private const val OPEN_FALLBACK_MS = 5_000L
    }
}
