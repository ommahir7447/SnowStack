package org.snowstack.winterlink

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel

/** Session-only data. Two isolated in-memory riders power the labelled practice room. */
class TripViewModel(application: Application) : AndroidViewModel(application) {
    var state by mutableStateOf(LinkState())
        private set
    var practicing by mutableStateOf(false)
        private set
    var me by mutableStateOf("A")
        private set
    var messages by mutableStateOf(emptyList<ChatMessage>())
        private set
    var error by mutableStateOf<String?>(null)
        private set
    private var log = MessageLog("A")
    private var practicePeer: MessageLog? = null
    private val nearby = NearbyLink(application, { state = it }, ::receive, ::report)

    fun report(reason: String?) { error = reason }
    fun start(host: Boolean) {
        reset()
        me = if (host) "A" else "B"
        log = MessageLog(me)
        if (host) nearby.host() else nearby.join()
    }
    fun connect(id: String) = nearby.connect(id)
    fun confirm(accepted: Boolean) = nearby.respond(accepted)
    fun close() {
        nearby.stop()
        reset()
    }
    private fun reset() {
        practicing = false
        practicePeer = null
        me = "A"
        log = MessageLog(me)
        messages = emptyList()
        report(null)
    }
    fun practice() {
        close()
        practicePeer = MessageLog("B")
        practicing = true
    }
    fun swap() {
        val partner = practicePeer ?: return
        practicePeer = log
        log = partner
        me = log.me
        messages = log.messages
        report(null)
    }

    fun send(text: String): Boolean {
        if (!practicing && state.phase != Phase.CONNECTED) return false
        val wire = try {
            log.compose(text.trim())
        } catch (_: IllegalArgumentException) {
            report("Enter one line with up to 240 characters.")
            return false
        }
        transmit(wire)
        return true
    }

    fun resend(id: String) {
        if (messages.any { it.id == id && it.author == me && !it.confirmed }) {
            transmit(log.retry(id))
        }
    }

    private fun transmit(wire: String) {
        report(null)
        val other = practicePeer
        if (other != null) {
            // Use the real protocol on each side, but never turn on the radio.
            try {
                other.receive(wire)?.let { log.receive(it) }
            } catch (_: IllegalArgumentException) {
                report("Practice transfer failed. Retry the pending message.")
            }
        } else {
            nearby.send(wire) { report("No receipt yet. Retry while the phones are connected.") }
        }
        messages = log.messages
    }

    private fun receive(wire: String) {
        try {
            val ack = log.receive(wire)
            messages = log.messages
            if (ack != null) nearby.send(ack) { report("Message received, but the receipt failed.") }
        } catch (_: IllegalArgumentException) {
            report("Invalid message ignored. Check both phones have the same app version.")
        }
    }

    override fun onCleared() {
        nearby.stop()
        super.onCleared()
    }
}
