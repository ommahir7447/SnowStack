package org.snowstack.winterlink

import android.content.Context
import android.os.Handler
import android.os.Looper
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
import com.google.android.gms.tasks.Task

enum class Phase { IDLE, HOSTING, SEARCHING, CONNECTING, VERIFYING, CONNECTED }

data class Peer(val id: String, val name: String)

data class LinkState(
    val phase: Phase = Phase.IDLE,
    val peers: List<Peer> = emptyList(),
    val peerName: String = "",
    val code: String = ""
)

/**
 * One foreground, authenticated Nearby connection. Pass an application context,
 * request the required permissions before host/join, and stop when finished.
 * State, SDK callbacks and outbound failure callbacks run on the main thread.
 */
class NearbyLink(
    private val context: Context,
    private val onState: (LinkState) -> Unit,
    private val onMessage: (String) -> Unit,
    private val onError: (String) -> Unit
) {
    private val ui = Handler(Looper.getMainLooper())
    private val client by lazy { Nearby.getConnectionsClient(context.applicationContext) }
    private val serviceId = context.packageName
    private val strategy = Strategy.P2P_POINT_TO_POINT
    private var state = LinkState()
    private var endpoint: String? = null
    private var confirmed = false
    private var session = 0L
    private val pending = mutableMapOf<Long, () -> Unit>()
    private val pairingTimeout = Runnable { finish("Pairing timed out. Start again on both phones.") }

    private fun main(action: () -> Unit) {
        if (Looper.myLooper() == ui.looper) action() else ui.post { action() }
    }

    // A callback from an earlier pairing must never change the new session.
    private fun current(token: Long, action: () -> Unit) = main {
        if (token == session) action()
    }

    private fun publish(next: LinkState) {
        ui.removeCallbacks(pairingTimeout)
        if (next.phase == Phase.CONNECTING || next.phase == Phase.VERIFYING) {
            ui.postDelayed(pairingTimeout, 60_000L)
        }
        state = next
        onState(next)
    }

    private fun finish(reason: String? = null) {
        session++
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
        publish(LinkState())
        outstanding.forEach { it() }
        if (reason != null) onError(reason)
    }

    private fun startTask(token: Long, message: String, start: () -> Task<Void>) {
        try {
            start().addOnCompleteListener { task ->
                if (!task.isSuccessful) current(token) {
                    finish(task.exception?.localizedMessage ?: message)
                }
            }
        } catch (_: SecurityException) {
            finish("Check Nearby permissions on both phones and retry.")
        } catch (_: RuntimeException) {
            finish(message)
        }
    }

    fun host() = main {
        if (state.phase != Phase.IDLE) finish()
        val token = ++session
        publish(LinkState(Phase.HOSTING))
        startTask(token, "Could not host. Check Bluetooth and Wi-Fi.") {
            val options = AdvertisingOptions.Builder().setStrategy(strategy).build()
            client.startAdvertising("Rider A", serviceId, connections(token), options)
        }
    }

    fun join() = main {
        if (state.phase != Phase.IDLE) finish()
        val token = ++session
        publish(LinkState(Phase.SEARCHING))
        startTask(token, "Could not search. Check Bluetooth and Wi-Fi.") {
            val options = DiscoveryOptions.Builder().setStrategy(strategy).build()
            client.startDiscovery(serviceId, discovery(token), options)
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

    fun connect(id: String) = main {
        if (state.phase != Phase.SEARCHING) return@main
        val peer = state.peers.find { it.id == id } ?: return@main
        val token = session
        endpoint = id
        publish(LinkState(Phase.CONNECTING, peerName = peer.name))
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
            publish(LinkState(Phase.VERIFYING, peerName = name, code = digits))
        }

        override fun onConnectionResult(id: String, result: ConnectionResolution) = current(token) {
            if (id != endpoint) return@current
            if (!confirmed || !result.status.isSuccess) {
                finish("Pairing declined or unavailable. Try again on both phones.")
                return@current
            }
            runCatching { client.stopAdvertising() }
            publish(state.copy(phase = Phase.CONNECTED, code = ""))
        }

        override fun onDisconnected(id: String) = current(token) {
            if (id == endpoint) finish("Rider disconnected. Pair again to continue.")
        }
    }

    // Call with true only after the user has compared the digits on both phones.
    fun respond(accept: Boolean) = main {
        if (state.phase != Phase.VERIFYING) return@main
        val id = endpoint ?: return@main
        if (!accept) {
            runCatching { client.rejectConnection(id) }
            finish()
            return@main
        }
        confirmed = true
        val token = session
        publish(state.copy(phase = Phase.CONNECTING, code = ""))
        startTask(token, "Could not confirm pairing. Try again.") {
            client.acceptConnection(id, payloads(token))
        }
    }

    fun send(text: String, onFailure: () -> Unit) = main {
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
                if (!task.isSuccessful) current(token) { pending.remove(key)?.invoke() }
            }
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

    fun stop() = main { finish() }

    private companion object {
        const val MAX_BYTES = 4096
    }
}
