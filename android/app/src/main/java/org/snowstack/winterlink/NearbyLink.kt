package org.snowstack.winterlink

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import com.google.android.gms.tasks.Task

enum class Phase { IDLE, HOSTING, SEARCHING, CONNECTING, VERIFYING, CONNECTED, RECONNECTING }

data class Peer(val id: String, val name: String)

data class LinkState(
    val phase: Phase = Phase.IDLE,
    val peers: List<Peer> = emptyList(),
    val peerName: String = "",
    val code: String = "",
    val reconnecting: Boolean = false
)

/** The one-to-one transport boundary. Tests replace only this part of the app. */
internal interface RiderRadio {
    fun host()
    fun join()
    fun connect(id: String)
    fun respond(accept: Boolean)
    fun send(text: String, onFailure: () -> Unit)
    fun stop()
}

/** Callbacks run on the main thread. The app requests permissions before starting. */
internal class NearbyLink(
    private val context: Context,
    private val onState: (LinkState) -> Unit,
    private val onMessage: (String) -> Unit,
    private val onError: (String) -> Unit
) : RiderRadio {
    private val ui = Handler(Looper.getMainLooper())
    private val client by lazy { Nearby.getConnectionsClient(context.applicationContext) }
    private val serviceId = context.packageName
    private val strategy = Strategy.P2P_POINT_TO_POINT
    private var state = LinkState()
    private var endpoint: String? = null
    private var confirmed = false
    private var session = 0L
    private var asHost = false
    private var retryDelayMs = 1_000L
    private val pending = mutableMapOf<Long, () -> Unit>()
    private val pairingTimeout = Runnable { finish("Pairing timed out. Start again on both phones.") }
    private val recoveryTimeout = Runnable {
        if (state.reconnecting) {
            finish("Could not reconnect in 60 seconds. Check Bluetooth and Wi-Fi, then host and join again.")
        }
    }
    private val retry = Runnable {
        if (state.phase == Phase.RECONNECTING) startRadio(reconnecting = true)
    }

    private fun main(action: () -> Unit) {
        if (Looper.myLooper() == ui.looper) action() else ui.post { action() }
    }

    // A callback from an earlier pairing must never change the new session.
    private fun current(token: Long, action: () -> Unit) = main {
        if (token == session) action()
    }

    private fun publish(next: LinkState) {
        ui.removeCallbacks(pairingTimeout)
        if (!next.reconnecting && (next.phase == Phase.CONNECTING || next.phase == Phase.VERIFYING)) {
            ui.postDelayed(pairingTimeout, 60_000L)
        }
        state = next
        onState(next)
    }

    // Invalidate the previous SDK callbacks before stopping any radio operations.
    private fun releaseRadio(): List<() -> Unit> {
        session++
        ui.removeCallbacks(pairingTimeout)
        val outstanding = pending.values.toList()
        pending.clear()
        endpoint = null
        confirmed = false
        if (state.phase != Phase.IDLE) {
            // Permission revocation may cause cleanup calls to fail independently.
            runCatching { client.stopDiscovery() }
            runCatching { client.stopAdvertising() }
            runCatching { client.stopAllEndpoints() }
        }
        return outstanding
    }

    private fun cancelRecovery() {
        ui.removeCallbacks(retry)
        ui.removeCallbacks(recoveryTimeout)
    }

    private fun finish(reason: String? = null) {
        cancelRecovery()
        val outstanding = releaseRadio()
        publish(LinkState())
        outstanding.forEach { it() }
        if (reason != null) onError(reason)
    }

    // Resume only the old role. Never reuse an endpoint, pairing digits or consent.
    // A successful scan/advertisement runs continuously. Only failed attempts back off.
    private fun recover() {
        if (state.phase != Phase.CONNECTED && !state.reconnecting) return
        if (!state.reconnecting) {
            retryDelayMs = 1_000L
            // One deadline for the entire recovery, including any new verification.
            ui.postDelayed(recoveryTimeout, 60_000L)
        }
        val outstanding = releaseRadio()
        ui.removeCallbacks(retry)
        ui.postDelayed(retry, retryDelayMs)
        retryDelayMs = (retryDelayMs * 2).coerceAtMost(8_000L)
        publish(LinkState(phase = Phase.RECONNECTING, reconnecting = true))
        outstanding.forEach { it() }
    }

    private fun failed(message: String, status: Int?) {
        when {
            status != null && status in PERMISSION_ERRORS -> finish(PERMISSIONS_MESSAGE)
            status == ConnectionsStatusCodes.STATUS_CONNECTION_REJECTED ->
                finish("Pairing declined. Start again only if both riders agree.")
            state.reconnecting -> {
                recover()
                onError("Connection interrupted. Retrying nearby discovery. Check Bluetooth and Wi-Fi.")
            }
            else -> finish(message)
        }
    }

    private fun startTask(token: Long, message: String, start: () -> Task<Void>) {
        if (token != session) return
        try {
            start().addOnCompleteListener { task ->
                if (!task.isSuccessful) current(token) {
                    val cause = task.exception
                    if (cause is SecurityException) finish(PERMISSIONS_MESSAGE)
                    else failed(message, (cause as? ApiException)?.statusCode)
                }
            }
        } catch (_: SecurityException) {
            finish(PERMISSIONS_MESSAGE)
        } catch (_: RuntimeException) {
            failed(message, null)
        }
    }

    override fun host() = begin(host = true)
    override fun join() = begin(host = false)

    private fun begin(host: Boolean) = main {
        if (state.phase != Phase.IDLE) finish()
        asHost = host
        startRadio(reconnecting = false)
    }

    private fun startRadio(reconnecting: Boolean) {
        val token = ++session
        val phase = if (asHost) Phase.HOSTING else Phase.SEARCHING
        publish(LinkState(phase = phase, reconnecting = reconnecting))
        if (asHost) {
            startTask(token, "Could not host. Check Bluetooth and Wi-Fi.") {
                val options = AdvertisingOptions.Builder().setStrategy(strategy).build()
                client.startAdvertising("Rider A", serviceId, connections(token), options)
            }
        } else {
            startTask(token, "Could not search. Check Bluetooth and Wi-Fi.") {
                val options = DiscoveryOptions.Builder().setStrategy(strategy).build()
                client.startDiscovery(serviceId, discovery(token), options)
            }
        }
    }

    private fun discovery(token: Long) = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(id: String, info: DiscoveredEndpointInfo) = current(token) {
            if (state.phase != Phase.SEARCHING) return@current
            val peer = Peer(id, info.endpointName.orEmpty().take(40).ifBlank { "Rider A" })
            publish(state.copy(peers = state.peers.filterNot { it.id == id } + peer))
        }

        override fun onEndpointLost(id: String) = current(token) {
            if (state.phase == Phase.SEARCHING) {
                publish(state.copy(peers = state.peers.filterNot { it.id == id }))
            }
        }
    }

    override fun connect(id: String) = main {
        if (state.phase != Phase.SEARCHING) return@main
        val peer = state.peers.find { it.id == id } ?: return@main
        val token = session
        endpoint = id
        publish(state.copy(phase = Phase.CONNECTING, peers = emptyList(), peerName = peer.name))
        startTask(token, "Could not reach that rider. Try again.") {
            client.stopDiscovery()
            client.requestConnection("Rider B", id, connections(token))
        }
    }

    private fun connections(token: Long) = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(id: String, info: ConnectionInfo) = current(token) {
            if (state.phase == Phase.HOSTING) endpoint = id
            if (endpoint != id) {
                runCatching { client.rejectConnection(id) }
                return@current
            }
            if (confirmed || state.phase !in listOf(Phase.HOSTING, Phase.CONNECTING)) return@current
            val digits = info.authenticationDigits
            if (digits.isNullOrBlank()) {
                runCatching { client.rejectConnection(id) }
                finish("No pairing code. Reconnect and compare the codes.")
                return@current
            }
            val name = info.endpointName.orEmpty().take(40).ifBlank { "Nearby rider" }
            publish(state.copy(phase = Phase.VERIFYING, peerName = name, code = digits))
        }

        override fun onConnectionResult(id: String, result: ConnectionResolution) = current(token) {
            if (id != endpoint) return@current
            if (!result.status.isSuccess) {
                failed("Pairing unsuccessful. Try again on both phones.", result.status.statusCode)
                return@current
            }
            if (!confirmed) {
                finish("Pairing was not confirmed. Start again and compare the codes.")
                return@current
            }
            cancelRecovery()
            runCatching { client.stopAdvertising() }
            publish(state.copy(phase = Phase.CONNECTED, code = "", reconnecting = false))
        }

        override fun onDisconnected(id: String) = current(token) {
            if (id != endpoint) return@current
            if (state.phase == Phase.CONNECTED || state.reconnecting) recover()
            else finish("Rider disconnected before pairing. Host and join again.")
        }
    }

    // Call with true only after the user has compared the digits on both phones.
    override fun respond(accept: Boolean) = main {
        if (state.phase != Phase.VERIFYING) return@main
        val id = endpoint ?: return@main
        if (!accept) {
            runCatching { client.rejectConnection(id) }
            finish("Pairing declined. No connection was made.")
            return@main
        }
        confirmed = true
        val token = session
        publish(state.copy(phase = Phase.CONNECTING, code = ""))
        startTask(token, "Could not confirm pairing. Try again.") {
            client.acceptConnection(id, payloads(token))
        }
    }

    override fun send(text: String, onFailure: () -> Unit) = main {
        val id = endpoint
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (id == null || state.phase != Phase.CONNECTED || text.isBlank() || bytes.size > MAX_BYTES) {
            onFailure()
            return@main
        }
        val token = session
        val payload = Payload.fromBytes(bytes)
        val key = payload.id
        pending[key] = onFailure
        try {
            // Task success only means that Nearby queued the bytes for transfer.
            client.sendPayload(id, payload).addOnCompleteListener { task ->
                if (!task.isSuccessful) current(token) {
                    val cause = task.exception
                    val status = (cause as? ApiException)?.statusCode
                    when {
                        cause is SecurityException || (status != null && status in PERMISSION_ERRORS) ->
                            finish(PERMISSIONS_MESSAGE)
                        status == ConnectionsStatusCodes.STATUS_NOT_CONNECTED_TO_ENDPOINT -> recover()
                        else -> pending.remove(key)?.invoke()
                    }
                }
            }
        } catch (_: SecurityException) {
            finish(PERMISSIONS_MESSAGE)
        } catch (_: RuntimeException) {
            pending.remove(key)?.invoke()
        }
    }

    private fun payloads(token: Long) = object : PayloadCallback() {
        override fun onPayloadReceived(id: String, payload: Payload) {
            if (payload.type != Payload.Type.BYTES) {
                runCatching { payload.close() }
                return
            }
            val bytes = payload.asBytes() ?: return
            current(token) {
                if (id != endpoint || state.phase != Phase.CONNECTED) return@current
                if (bytes.size !in 1..MAX_BYTES) return@current
                val text = runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }.getOrNull()
                if (!text.isNullOrBlank()) onMessage(text)
            }
        }

        override fun onPayloadTransferUpdate(id: String, update: PayloadTransferUpdate) = current(token) {
            if (id != endpoint) return@current
            when (update.status) {
                PayloadTransferUpdate.Status.SUCCESS -> pending.remove(update.payloadId)
                PayloadTransferUpdate.Status.FAILURE,
                PayloadTransferUpdate.Status.CANCELED -> pending.remove(update.payloadId)?.invoke()
                else -> Unit // Still transferring.
            }
        }
    }

    override fun stop() = main { finish() }

    private companion object {
        const val MAX_BYTES = 4096
        const val PERMISSIONS_MESSAGE = "Nearby permissions are missing. Allow them, then host or join again."
        val PERMISSION_ERRORS = setOf(
            ConnectionsStatusCodes.MISSING_PERMISSION_ACCESS_COARSE_LOCATION,
            ConnectionsStatusCodes.MISSING_PERMISSION_ACCESS_FINE_LOCATION,
            ConnectionsStatusCodes.MISSING_PERMISSION_ACCESS_WIFI_STATE,
            ConnectionsStatusCodes.MISSING_PERMISSION_CHANGE_WIFI_STATE,
            ConnectionsStatusCodes.MISSING_PERMISSION_BLUETOOTH,
            ConnectionsStatusCodes.MISSING_PERMISSION_BLUETOOTH_ADMIN,
            ConnectionsStatusCodes.MISSING_PERMISSION_BLUETOOTH_SCAN,
            ConnectionsStatusCodes.MISSING_PERMISSION_BLUETOOTH_CONNECT,
            ConnectionsStatusCodes.MISSING_PERMISSION_BLUETOOTH_ADVERTISE,
            ConnectionsStatusCodes.MISSING_PERMISSION_NEARBY_WIFI_DEVICES
        )
    }
}
