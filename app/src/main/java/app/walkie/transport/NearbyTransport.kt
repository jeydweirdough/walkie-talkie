package app.walkie.transport

import android.content.Context
import android.util.Log
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.tasks.Task
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Nearby Connections transport. Works fully offline over Bluetooth / BLE / Wi-Fi P2P.
 *
 * P2P_STAR is chosen so the advertiser can later act as the temporary group coordinator
 * (hub) while keeping high-bandwidth Wi-Fi upgrades available.
 */
class NearbyTransport(context: Context) : Transport {

    private val client = Nearby.getConnectionsClient(context.applicationContext)
    private val channel = Channel<TransportEvent>(Channel.UNLIMITED)
    override val events: Flow<TransportEvent> = channel.receiveAsFlow()

    private fun emit(event: TransportEvent) {
        if (event !is TransportEvent.Received) Log.d(TAG, "event $event")
        channel.trySend(event)
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            if (payload.type == Payload.Type.BYTES) {
                payload.asBytes()?.let { emit(TransportEvent.Received(endpointId, it)) }
            }
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) = Unit
    }

    private val lifecycleCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
            emit(
                TransportEvent.ConnectionRequested(
                    endpointId = endpointId,
                    name = info.endpointName,
                    authToken = info.rawAuthenticationToken ?: info.authenticationDigits.toByteArray(),
                    incoming = info.isIncomingConnection,
                )
            )
        }

        override fun onConnectionResult(endpointId: String, resolution: ConnectionResolution) {
            val status = resolution.status
            emit(
                if (status.isSuccess) TransportEvent.Connected(endpointId)
                else TransportEvent.ConnectionFailed(endpointId, "status ${status.statusCode} ${status.statusMessage.orEmpty()}")
            )
        }

        override fun onDisconnected(endpointId: String) = emit(TransportEvent.Disconnected(endpointId))
    }

    private val discoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            if (info.serviceId == SERVICE_ID) emit(TransportEvent.EndpointFound(endpointId, info.endpointName))
        }

        override fun onEndpointLost(endpointId: String) = emit(TransportEvent.EndpointLost(endpointId))
    }

    override suspend fun startAdvertising(localName: String) {
        val options = AdvertisingOptions.Builder().setStrategy(STRATEGY).build()
        client.startAdvertising(localName, SERVICE_ID, lifecycleCallback, options).await()
    }

    override suspend fun startDiscovery() {
        val options = DiscoveryOptions.Builder().setStrategy(STRATEGY).build()
        client.startDiscovery(SERVICE_ID, discoveryCallback, options).await()
    }

    override fun stopAdvertising() = client.stopAdvertising()
    override fun stopDiscovery() = client.stopDiscovery()

    override suspend fun requestConnection(localName: String, endpointId: String) {
        client.requestConnection(localName, endpointId, lifecycleCallback).await()
    }

    override suspend fun acceptConnection(endpointId: String) {
        client.acceptConnection(endpointId, payloadCallback).await()
    }

    override suspend fun rejectConnection(endpointId: String) {
        client.rejectConnection(endpointId).await()
    }

    override fun send(endpointId: String, bytes: ByteArray) {
        client.sendPayload(endpointId, Payload.fromBytes(bytes))
            .addOnFailureListener { Log.w(TAG, "send to $endpointId failed: ${it.message}") }
    }

    override fun disconnect(endpointId: String) = client.disconnectFromEndpoint(endpointId)

    override fun stopAll() {
        client.stopAdvertising()
        client.stopDiscovery()
        client.stopAllEndpoints()
    }

    private companion object {
        const val TAG = "WT.Nearby"
        const val SERVICE_ID = "app.walkie.link.v1"
        val STRATEGY: Strategy = Strategy.P2P_STAR
    }
}

/** Tiny Task -> coroutine adapter (avoids pulling in kotlinx-coroutines-play-services). */
private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { cont.resume(it) }
    addOnFailureListener { cont.resumeWithException(it.toTransportException()) }
    addOnCanceledListener { cont.cancel() }
}

/** Maps Nearby status codes to plain-language, actionable errors. */
internal fun Throwable.toTransportException(): TransportException {
    if (this is TransportException) return this
    val api = this as? ApiException ?: return TransportException(TransportException.Reason.OTHER, message ?: "Unknown error", this)
    val code = api.statusCode
    val name = ConnectionsStatusCodes.getStatusCodeString(code)
    return when {
        code == ConnectionsStatusCodes.STATUS_ALREADY_ADVERTISING || code == ConnectionsStatusCodes.STATUS_ALREADY_DISCOVERING ->
            TransportException(TransportException.Reason.ALREADY_ACTIVE, "Already running", api)

        code == ConnectionsStatusCodes.STATUS_RADIO_ERROR ->
            TransportException(
                TransportException.Reason.RADIO,
                "Bluetooth or Wi-Fi isn't ready. Turn both on (no network needed) — if they are on, switch them off and on again.",
                api,
            )

        name.startsWith("MISSING_PERMISSION") ->
            TransportException(
                TransportException.Reason.PERMISSION,
                "Permission needed: ${name.removePrefix("MISSING_PERMISSION_").replace('_', ' ').lowercase()}.",
                api,
            )

        code == ConnectionsStatusCodes.STATUS_ENDPOINT_IO_ERROR || code == ConnectionsStatusCodes.STATUS_ENDPOINT_UNKNOWN ->
            TransportException(TransportException.Reason.OTHER, "The other phone is out of reach. Move closer and try again.", api)

        else -> TransportException(TransportException.Reason.OTHER, "Nearby error $code ($name)", api)
    }
}
