package com.ricky.mapsinstinct

import android.app.Activity
import android.content.Context
import com.garmin.android.connectiq.ConnectIQ
import com.garmin.android.connectiq.IQApp
import com.garmin.android.connectiq.IQDevice
import com.garmin.android.connectiq.exception.InvalidStateException
import com.garmin.android.connectiq.exception.ServiceUnavailableException
import java.lang.ref.WeakReference

/**
 * Thin seam over the Connect IQ Mobile SDK calls the route sender
 * makes (issue #41).
 *
 * [ConnectIqGarminRouteSender] holds all sequencing / state-machine
 * logic and talks only to this interface, so unit tests can fake the
 * SDK layer and verify the glue between [TransferSequencer] decisions
 * and SDK calls without a watch or Garmin Connect Mobile. The real
 * implementation is [SdkConnectIqGateway]; it forwards every call to
 * the SDK unchanged and only translates SDK types (devices, apps,
 * status enums, checked exceptions) into the mirror types below.
 *
 * Enum entry names intentionally match the SDK's, because several
 * user-facing messages interpolate the status (e.g. "Watch rejected
 * the route message (FAILURE_MESSAGE_TOO_LARGE).").
 *
 * One gateway instance serves one transfer: the sender creates a
 * fresh one per send through a factory, mirroring how it used to call
 * `ConnectIQ.getInstance` at the start of every transfer.
 */
internal interface ConnectIqGateway {

    fun initialize(listener: SdkListener)

    fun shutdown()

    /** Connected devices; empty when none (never null). */
    fun getConnectedDevices(): List<ConnectIqDeviceHandle>

    /** Paired devices, connected or not; empty when none. */
    fun getKnownDevices(): List<ConnectIqDeviceHandle>

    fun getApplicationInfo(
        applicationId: String,
        device: ConnectIqDeviceHandle,
        listener: ApplicationInfoListener,
    )

    fun registerForDeviceEvents(
        device: ConnectIqDeviceHandle,
        listener: DeviceEventListener,
    )

    fun registerForAppEvents(
        device: ConnectIqDeviceHandle,
        app: ConnectIqAppHandle,
        listener: ApplicationEventListener,
    )

    fun openApplication(
        device: ConnectIqDeviceHandle,
        app: ConnectIqAppHandle,
        listener: OpenApplicationListener,
    )

    fun sendMessage(
        device: ConnectIqDeviceHandle,
        app: ConnectIqAppHandle,
        message: List<Any>,
        listener: SendMessageListener,
    )

    fun unregisterForApplicationEvents(
        device: ConnectIqDeviceHandle,
        app: ConnectIqAppHandle,
    )

    fun unregisterForDeviceEvents(device: ConnectIqDeviceHandle)

    interface SdkListener {
        fun onSdkReady()
        fun onInitializeError(status: ConnectIqSdkErrorStatus)
        fun onSdkShutDown()
    }

    interface ApplicationInfoListener {
        fun onApplicationInfoReceived(app: ConnectIqAppHandle)
        fun onApplicationNotInstalled(applicationId: String)
    }

    interface DeviceEventListener {
        fun onDeviceStatusChanged(status: ConnectIqDeviceStatus)
    }

    interface ApplicationEventListener {
        fun onMessageReceived(
            messageData: List<Any>,
            status: ConnectIqMessageStatus,
        )
    }

    interface OpenApplicationListener {
        fun onOpenApplicationResponse(status: ConnectIqOpenApplicationStatus)
    }

    interface SendMessageListener {
        fun onMessageStatus(status: ConnectIqMessageStatus)
    }
}

/**
 * Opaque device reference. Identity matters: the sender compares the
 * candidate it queried with the current candidate by reference to
 * drop stale application-info callbacks.
 */
internal interface ConnectIqDeviceHandle {
    val friendlyName: String?
}

/** Opaque watch-app reference with its install [status]. */
internal interface ConnectIqAppHandle {
    val status: ConnectIqAppStatus
}

/** Mirror of the SDK's `IQSdkErrorStatus`. */
internal enum class ConnectIqSdkErrorStatus {
    GCM_NOT_INSTALLED,
    GCM_UPGRADE_NEEDED,
    SERVICE_ERROR,
}

/** Mirror of the SDK's `IQApp.IQAppStatus`. */
internal enum class ConnectIqAppStatus {
    UNKNOWN,
    INSTALLED,
    NOT_INSTALLED,
    NOT_SUPPORTED,
}

/** Mirror of the SDK's `IQDevice.IQDeviceStatus`. */
internal enum class ConnectIqDeviceStatus {
    NOT_PAIRED,
    NOT_CONNECTED,
    CONNECTED,
    UNKNOWN,
}

/** Mirror of the SDK's `IQOpenApplicationStatus`. */
internal enum class ConnectIqOpenApplicationStatus {
    PROMPT_SHOWN_ON_DEVICE,
    PROMPT_NOT_SHOWN_ON_DEVICE,
    APP_IS_NOT_INSTALLED,
    APP_IS_ALREADY_RUNNING,
    UNKNOWN_FAILURE,
}

/** Mirror of the SDK's `IQMessageStatus`. */
internal enum class ConnectIqMessageStatus {
    SUCCESS,
    FAILURE_UNKNOWN,
    FAILURE_INVALID_FORMAT,
    FAILURE_MESSAGE_TOO_LARGE,
    FAILURE_UNSUPPORTED_TYPE,
    FAILURE_DURING_TRANSFER,
    FAILURE_INVALID_DEVICE,
    FAILURE_DEVICE_NOT_CONNECTED,
}

/** Mirror of the SDK's `InvalidStateException`, message preserved. */
internal class ConnectIqInvalidStateException(message: String?) :
    Exception(message)

/** Mirror of the SDK's `ServiceUnavailableException`, message preserved. */
internal class ConnectIqServiceUnavailableException(message: String?) :
    Exception(message)

/**
 * Real [ConnectIqGateway] over the Connect IQ Mobile SDK. Obtains the
 * SDK instance eagerly, exactly where the sender used to call
 * `ConnectIQ.getInstance` when a transfer started. The activity is
 * held weakly (as before): SDK initialize/shutdown prefer the live
 * activity and fall back to the application context.
 */
internal class SdkConnectIqGateway(
    private val appContext: Context,
    private val activityRef: WeakReference<Activity>,
    // WIRELESS is the production transport (via Garmin Connect
    // Mobile). TETHERED is only ever passed by the debug mock
    // seam to talk to the Connect IQ simulator (issue #100).
    connectType: ConnectIQ.IQConnectType =
        ConnectIQ.IQConnectType.WIRELESS,
) : ConnectIqGateway {

    private val connectIQ: ConnectIQ =
        ConnectIQ.getInstance(appContext, connectType)

    private class SdkDevice(val device: IQDevice) : ConnectIqDeviceHandle {
        override val friendlyName: String?
            get() = device.friendlyName
    }

    private class SdkApp(val app: IQApp) : ConnectIqAppHandle {
        override val status: ConnectIqAppStatus = app.status.toGatewayStatus()
    }

    private fun ConnectIqDeviceHandle.unwrap(): IQDevice =
        (this as SdkDevice).device

    private fun ConnectIqAppHandle.unwrap(): IQApp =
        (this as SdkApp).app

    override fun initialize(listener: ConnectIqGateway.SdkListener) {
        connectIQ.initialize(
            activityRef.get() ?: appContext,
            activityRef.get() != null,
            object : ConnectIQ.ConnectIQListener {
                override fun onSdkReady() = listener.onSdkReady()

                override fun onInitializeError(
                    status: ConnectIQ.IQSdkErrorStatus,
                ) = listener.onInitializeError(status.toGatewayStatus())

                override fun onSdkShutDown() = listener.onSdkShutDown()
            },
        )
    }

    override fun shutdown() = translatingSdkExceptions {
        connectIQ.shutdown(activityRef.get() ?: appContext)
    }

    override fun getConnectedDevices(): List<ConnectIqDeviceHandle> =
        translatingSdkExceptions {
            connectIQ.getConnectedDevices().orEmpty().map { SdkDevice(it) }
        }

    override fun getKnownDevices(): List<ConnectIqDeviceHandle> =
        translatingSdkExceptions {
            connectIQ.getKnownDevices().orEmpty().map { SdkDevice(it) }
        }

    override fun getApplicationInfo(
        applicationId: String,
        device: ConnectIqDeviceHandle,
        listener: ConnectIqGateway.ApplicationInfoListener,
    ) = translatingSdkExceptions {
        connectIQ.getApplicationInfo(
            applicationId,
            device.unwrap(),
            object : ConnectIQ.IQApplicationInfoListener {
                override fun onApplicationInfoReceived(app: IQApp) =
                    listener.onApplicationInfoReceived(SdkApp(app))

                override fun onApplicationNotInstalled(
                    applicationId: String,
                ) = listener.onApplicationNotInstalled(applicationId)
            },
        )
    }

    override fun registerForDeviceEvents(
        device: ConnectIqDeviceHandle,
        listener: ConnectIqGateway.DeviceEventListener,
    ) = translatingSdkExceptions {
        connectIQ.registerForDeviceEvents(
            device.unwrap(),
            object : ConnectIQ.IQDeviceEventListener {
                override fun onDeviceStatusChanged(
                    changedDevice: IQDevice,
                    status: IQDevice.IQDeviceStatus,
                ) = listener.onDeviceStatusChanged(status.toGatewayStatus())
            },
        )
    }

    override fun registerForAppEvents(
        device: ConnectIqDeviceHandle,
        app: ConnectIqAppHandle,
        listener: ConnectIqGateway.ApplicationEventListener,
    ) = translatingSdkExceptions {
        connectIQ.registerForAppEvents(
            device.unwrap(),
            app.unwrap(),
            object : ConnectIQ.IQApplicationEventListener {
                override fun onMessageReceived(
                    fromDevice: IQDevice,
                    fromApp: IQApp,
                    messageData: List<Any>,
                    status: ConnectIQ.IQMessageStatus,
                ) = listener.onMessageReceived(
                    messageData,
                    status.toGatewayStatus(),
                )
            },
        )
    }

    override fun openApplication(
        device: ConnectIqDeviceHandle,
        app: ConnectIqAppHandle,
        listener: ConnectIqGateway.OpenApplicationListener,
    ) = translatingSdkExceptions {
        connectIQ.openApplication(
            device.unwrap(),
            app.unwrap(),
            object : ConnectIQ.IQOpenApplicationListener {
                override fun onOpenApplicationResponse(
                    respondedDevice: IQDevice,
                    respondedApp: IQApp,
                    status: ConnectIQ.IQOpenApplicationStatus,
                ) = listener.onOpenApplicationResponse(
                    status.toGatewayStatus(),
                )
            },
        )
    }

    override fun sendMessage(
        device: ConnectIqDeviceHandle,
        app: ConnectIqAppHandle,
        message: List<Any>,
        listener: ConnectIqGateway.SendMessageListener,
    ) = translatingSdkExceptions {
        connectIQ.sendMessage(
            device.unwrap(),
            app.unwrap(),
            message,
            object : ConnectIQ.IQSendMessageListener {
                override fun onMessageStatus(
                    sentDevice: IQDevice,
                    sentApp: IQApp,
                    status: ConnectIQ.IQMessageStatus,
                ) = listener.onMessageStatus(status.toGatewayStatus())
            },
        )
    }

    override fun unregisterForApplicationEvents(
        device: ConnectIqDeviceHandle,
        app: ConnectIqAppHandle,
    ) = translatingSdkExceptions {
        connectIQ.unregisterForApplicationEvents(
            device.unwrap(),
            app.unwrap(),
        )
    }

    override fun unregisterForDeviceEvents(
        device: ConnectIqDeviceHandle,
    ) = translatingSdkExceptions {
        connectIQ.unregisterForDeviceEvents(device.unwrap())
    }

    /**
     * Translates the SDK's checked exceptions into their mirror types
     * so the sender (and its tests) never reference SDK exception
     * classes. Runtime exceptions pass through unchanged, as before.
     */
    private inline fun <T> translatingSdkExceptions(block: () -> T): T =
        try {
            block()
        } catch (e: InvalidStateException) {
            throw ConnectIqInvalidStateException(e.message)
        } catch (e: ServiceUnavailableException) {
            throw ConnectIqServiceUnavailableException(e.message)
        }
}

private fun ConnectIQ.IQSdkErrorStatus.toGatewayStatus():
    ConnectIqSdkErrorStatus = when (this) {
    ConnectIQ.IQSdkErrorStatus.GCM_NOT_INSTALLED ->
        ConnectIqSdkErrorStatus.GCM_NOT_INSTALLED
    ConnectIQ.IQSdkErrorStatus.GCM_UPGRADE_NEEDED ->
        ConnectIqSdkErrorStatus.GCM_UPGRADE_NEEDED
    ConnectIQ.IQSdkErrorStatus.SERVICE_ERROR ->
        ConnectIqSdkErrorStatus.SERVICE_ERROR
}

private fun IQApp.IQAppStatus.toGatewayStatus(): ConnectIqAppStatus =
    when (this) {
        IQApp.IQAppStatus.UNKNOWN -> ConnectIqAppStatus.UNKNOWN
        IQApp.IQAppStatus.INSTALLED -> ConnectIqAppStatus.INSTALLED
        IQApp.IQAppStatus.NOT_INSTALLED -> ConnectIqAppStatus.NOT_INSTALLED
        IQApp.IQAppStatus.NOT_SUPPORTED -> ConnectIqAppStatus.NOT_SUPPORTED
    }

private fun IQDevice.IQDeviceStatus.toGatewayStatus():
    ConnectIqDeviceStatus = when (this) {
    IQDevice.IQDeviceStatus.NOT_PAIRED -> ConnectIqDeviceStatus.NOT_PAIRED
    IQDevice.IQDeviceStatus.NOT_CONNECTED ->
        ConnectIqDeviceStatus.NOT_CONNECTED
    IQDevice.IQDeviceStatus.CONNECTED -> ConnectIqDeviceStatus.CONNECTED
    IQDevice.IQDeviceStatus.UNKNOWN -> ConnectIqDeviceStatus.UNKNOWN
}

private fun ConnectIQ.IQOpenApplicationStatus.toGatewayStatus():
    ConnectIqOpenApplicationStatus = when (this) {
    ConnectIQ.IQOpenApplicationStatus.PROMPT_SHOWN_ON_DEVICE ->
        ConnectIqOpenApplicationStatus.PROMPT_SHOWN_ON_DEVICE
    ConnectIQ.IQOpenApplicationStatus.PROMPT_NOT_SHOWN_ON_DEVICE ->
        ConnectIqOpenApplicationStatus.PROMPT_NOT_SHOWN_ON_DEVICE
    ConnectIQ.IQOpenApplicationStatus.APP_IS_NOT_INSTALLED ->
        ConnectIqOpenApplicationStatus.APP_IS_NOT_INSTALLED
    ConnectIQ.IQOpenApplicationStatus.APP_IS_ALREADY_RUNNING ->
        ConnectIqOpenApplicationStatus.APP_IS_ALREADY_RUNNING
    ConnectIQ.IQOpenApplicationStatus.UNKNOWN_FAILURE ->
        ConnectIqOpenApplicationStatus.UNKNOWN_FAILURE
}

private fun ConnectIQ.IQMessageStatus.toGatewayStatus():
    ConnectIqMessageStatus = when (this) {
    ConnectIQ.IQMessageStatus.SUCCESS -> ConnectIqMessageStatus.SUCCESS
    ConnectIQ.IQMessageStatus.FAILURE_UNKNOWN ->
        ConnectIqMessageStatus.FAILURE_UNKNOWN
    ConnectIQ.IQMessageStatus.FAILURE_INVALID_FORMAT ->
        ConnectIqMessageStatus.FAILURE_INVALID_FORMAT
    ConnectIQ.IQMessageStatus.FAILURE_MESSAGE_TOO_LARGE ->
        ConnectIqMessageStatus.FAILURE_MESSAGE_TOO_LARGE
    ConnectIQ.IQMessageStatus.FAILURE_UNSUPPORTED_TYPE ->
        ConnectIqMessageStatus.FAILURE_UNSUPPORTED_TYPE
    ConnectIQ.IQMessageStatus.FAILURE_DURING_TRANSFER ->
        ConnectIqMessageStatus.FAILURE_DURING_TRANSFER
    ConnectIQ.IQMessageStatus.FAILURE_INVALID_DEVICE ->
        ConnectIqMessageStatus.FAILURE_INVALID_DEVICE
    ConnectIQ.IQMessageStatus.FAILURE_DEVICE_NOT_CONNECTED ->
        ConnectIqMessageStatus.FAILURE_DEVICE_NOT_CONNECTED
}
