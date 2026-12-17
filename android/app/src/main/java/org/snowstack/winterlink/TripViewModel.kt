package org.snowstack.winterlink

import android.app.Application
import androidx.core.content.edit
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** All writes and transport callbacks pass through the same ordered mailbox. */
class TripViewModel internal constructor(
    application: Application,
    makeRadio: ((LinkState) -> Unit, (String) -> Unit, (String) -> Unit) -> RiderRadio,
    private val identity: () -> java.security.KeyPair
) : AndroidViewModel(application) {
    constructor(application: Application) : this(
        application,
        { state, message, error -> NearbyLink(application, state, message, error) },
        ::loadPeerKey
    )
    var state by mutableStateOf(LinkState())
        private set
    var messages by mutableStateOf(emptyList<ChatMessage>())
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var saving by mutableStateOf(false)
        private set
    var loading by mutableStateOf(false)
        private set
    var paused by mutableStateOf(false)
        private set
    private val db = ChatStorage(application)
    private val prefs = application.getSharedPreferences("trip_prefs", 0)
    var savedRooms by mutableStateOf(prefs.getStringSet("rooms", emptySet()).orEmpty().sorted())
        private set
    private var active by mutableStateOf<Mailbox?>(null)
    private var partner: Mailbox? = null
    private var role = "A"
    private var proof: PeerProof? = null
    private var verified by mutableStateOf(false)
    private var proofTimer: Job? = null
    private val retries = mutableMapOf<String,Job>()
    private val serial = Mutex()
    private var epoch = 0L
    private var selection = 0L
    private val nearby = makeRadio(::linkChanged, ::receive, ::report)

    val me get() = active?.me ?: role
    val roomKey get() = active?.room
    val practicing get() = roomKey?.startsWith("practice:") == true
    val inChat get() = active != null
    val online get() = if (practicing) !paused else verified && state.phase == Phase.CONNECTED
    val pendingCount get() = messages.count { it.author == me && !it.confirmed }

    fun report(reason: String?) { error = reason }

    private fun action(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                serial.withLock { block() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                report("Couldn’t finish saving on this phone. Check storage and try again.")
            }
        }
    }

    private fun invalidate() {
        epoch++
        verified = false
        proofTimer?.cancel()
        proofTimer = null
        proof = null
        retries.values.forEach { it.cancel() }
        retries.clear()
    }

    fun close() {
        selection++
        nearby.stop()
        invalidate()
        active = null
        partner = null
        loading = false
        messages = emptyList()
        report(null)
    }

    fun stopRadio() {
        nearby.stop()
        invalidate()
        report(null)
    }

    fun start(host: Boolean) {
        if (practicing || loading || (inChat && host != (me == "A"))) return
        role = if (host) "A" else "B"
        report(null)
        if (host) nearby.host() else nearby.join()
    }

    fun connect(id: String) = nearby.connect(id)
    fun confirm(accepted: Boolean) = nearby.respond(accepted)

    private fun linkChanged(next: LinkState) {
        val previous = state.phase
        state = next
        if (previous == Phase.CONNECTED && next.phase != Phase.CONNECTED) invalidate()
        if (next.phase != Phase.CONNECTED || previous == Phase.CONNECTED) return
        invalidate()
        val token = epoch
        report(null)
        action {
            if (epoch != token) return@action
            try {
                val check = withContext(Dispatchers.IO) { PeerProof(role, identity()) }
                if (epoch != token) return@action
                proof = check
                control(check.hello())
                proofTimer = viewModelScope.launch {
                    repeat(10) {
                        delay(2000L)
                        serial.withLock {
                            if (token != epoch || verified) return@launch
                            check.tick().forEach(::control)
                        }
                    }
                    if (epoch == token && !verified) failPair("Couldn’t verify the other phone. Update both apps and reconnect.")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (epoch == token) failPair("Couldn’t access this phone’s pairing key. Unlock and try again.")
            }
        }
    }

    private fun control(frame: String) {
        nearby.send(frame) { /* The handshake timer resends lost controls. */ }
    }

    private fun failPair(reason: String) {
        stopRadio()
        report(reason)
    }

    private suspend fun negotiate(token: Long, wire: String) {
        val check = proof ?: return
        val responses = try {
            withContext(Dispatchers.IO) { check.accept(wire) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (epoch == token) failPair("Device verification failed. Compare codes on both phones and retry.")
            return
        }
        if (epoch != token) return
        val key = check.peerId?.let { "direct:$role:$it" }
        if (key != null && active != null && active?.room != key) {
            failPair("This is a different phone. Your queued messages stayed here. Return home to start a new chat.")
            return
        }
        responses.forEach(::control)
        if (!check.ready || verified || key == null) return
        val next = active ?: Mailbox.open(db, key, role)
        if (epoch != token) return
        active = next
        savedRooms = listOf(key) + (savedRooms - key)
        prefs.edit { putStringSet("rooms", savedRooms.toSet()) }
        proofTimer?.cancel()
        verified = true
        messages = next.messages
        report(null)
        next.pending.forEach { deliver(next, it.id) }
    }

    private fun receive(wire: String) {
        val token = epoch
        action {
            if (token != epoch || state.phase != Phase.CONNECTED) return@action
            if (wire.startsWith("WL2|")) {
                negotiate(token, wire)
                return@action
            }
            if (!verified) return@action
            val box = active ?: return@action
            val ack = try {
                box.receive(wire)
            } catch (_: IllegalArgumentException) {
                report("Invalid message ignored. Check both app versions.")
                return@action
            }
            if (box !== active) return@action
            messages = box.messages
            if (epoch != token) return@action
            if (ack != null) {
                nearby.send(ack) { if (epoch == token) report("Saved here. Waiting to return a receipt.") }
            } else {
                val outstanding = box.pending.map { it.id }.toSet()
                (retries.keys - outstanding).forEach { retries.remove(it)?.cancel() }
                if (outstanding.isEmpty()) report(null)
            }
        }
    }

    /** First transmission plus three bounded retries. A later pairing restarts this cycle. */
    private fun deliver(box: Mailbox, id: String) {
        if (box !== active || !verified || practicing) return
        val token = epoch
        retries.remove(id)?.cancel()
        fun attempt() {
            nearby.send(box.wire(id)) {
                if (token == epoch && box.pending.any { it.id == id }) report("No receipt yet. Your message is queued.")
            }
        }
        attempt()
        retries[id] = viewModelScope.launch {
            for (wait in listOf(3000L, 6000L, 12000L)) {
                delay(wait)
                serial.withLock {
                    if (token != epoch || !verified || box !== active || box.pending.none { it.id == id }) return@launch
                    attempt()
                }
            }
            retries.remove(id)
        }
    }

    fun openSaved(room: String) {
        if (room !in savedRooms || state.phase != Phase.IDLE || loading) return
        val token = ++selection
        role = room.substringAfter(':').substringBefore(':')
        loading = true
        report(null)
        action {
            try {
                val box = Mailbox.open(db, room, role)
                if (selection != token) return@action
                active = box
                messages = box.messages
            } finally {
                if (selection == token) loading = false
            }
        }
    }

    fun practice() {
        if (loading || state.phase != Phase.IDLE) return
        val token = ++selection
        report(null)
        loading = true
        action {
            try {
                val a = Mailbox.open(db, "practice:A", "A")
                val b = Mailbox.open(db, "practice:B", "B")
                if (selection != token) return@action
                val asB = prefs.getBoolean("practiceB", false)
                paused = prefs.getBoolean("paused", false)
                active = if (asB) b else a
                partner = if (asB) a else b
                messages = active!!.messages
                simulate()
            } finally {
                if (selection == token) loading = false
            }
        }
    }

    private suspend fun simulate() {
        val here = active ?: return
        val there = partner ?: return
        if (!practicing || paused) return
        try {
            Mailbox.relay(here, there)
            Mailbox.relay(there, here)
        } finally {
            if (here === active) messages = here.messages
        }
    }

    fun toggleSignal() {
        val token = selection
        action {
            if (selection != token || !practicing) return@action
            paused = !paused
            prefs.edit { putBoolean("paused", paused) }
            report(null)
            simulate()
        }
    }

    fun swap() {
        val token = selection
        action {
            if (selection != token || !practicing) return@action
            val other = partner ?: return@action
            partner = active
            active = other
            prefs.edit { putBoolean("practiceB", me == "B") }
            messages = other.messages
            report(null)
        }
    }

    fun send(text: String, onSaved: () -> Unit) {
        val box = active ?: return
        if (saving || loading) return
        saving = true
        action {
            try {
                val row = try { box.enqueue(text.trim()) }
                catch (_: IllegalArgumentException) {
                    report("Enter a single line of 1 to 240 characters.")
                    return@action
                }
                if (box !== active) return@action
                messages = box.messages
                onSaved()
                report(null)
                if (practicing) simulate() else if (verified) deliver(box, row.id)
            } finally {
                saving = false
            }
        }
    }

    fun resend(id: String) {
        val box = active ?: return
        action {
            if (box !== active || !online || box.pending.none { it.id == id }) return@action
            if (practicing) simulate() else deliver(box,id)
        }
    }

    fun clearLocal() {
        val box = active ?: return
        val practice = practicing
        close()
        loading = true
        action {
            try {
                db.clear(box.room)
                if (practice) {
                    db.clear(if (box.me == "A") "practice:B" else "practice:A")
                    prefs.edit { remove("paused").remove("practiceB") }
                } else {
                    savedRooms = savedRooms - box.room
                    prefs.edit { putStringSet("rooms", savedRooms.toSet()) }
                }
            } finally { loading = false }
        }
    }

    override fun onCleared() {
        nearby.stop()
        invalidate()
        db.close()
        super.onCleared()
    }
}
