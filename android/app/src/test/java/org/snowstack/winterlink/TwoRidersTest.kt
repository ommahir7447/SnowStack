package org.snowstack.winterlink

import android.os.Handler
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Only Nearby transport and Android Keystore are replaced. Real proof, queue, Room and receipts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class TwoRidersTest {
    private val main = Handler(Looper.getMainLooper())
    private val owners = mutableListOf<ViewModelStoreOwner>()

    private inner class Radio : RiderRadio {
        lateinit var change: (LinkState) -> Unit
        lateinit var receive: (String) -> Unit
        lateinit var peer: Radio
        var accepted = false
        var online = false
        var holdHello = false
        var lateHello: String? = null
        val sent = mutableListOf<String>()
        val received = mutableListOf<String>()
        override fun host() { main.post { change(LinkState(Phase.HOSTING)) } }
        override fun join() {
            main.post { change(LinkState(Phase.SEARCHING, peers = listOf(Peer("host", "A")))) }
        }
        override fun connect(id: String) {
            assertEquals("host", id)
            main.post {
                change(LinkState(Phase.VERIFYING, code = "7391"))
                peer.change(LinkState(Phase.VERIFYING, code = "7391"))
            }
        }
        override fun respond(accept: Boolean) {
            assertTrue(accept)
            accepted = true
            main.post { change(LinkState(Phase.CONNECTING)) }
            if (peer.accepted) main.post {
                online = true
                peer.online = true
                change(LinkState(Phase.CONNECTED))
                peer.change(LinkState(Phase.CONNECTED))
            }
        }
        override fun send(text: String, onFailure: () -> Unit) {
            sent.add(text)
            if (holdHello && text.startsWith("WL2|H|")) {
                holdHello = false
                lateHello = text
                return
            }
            val target = peer
            main.post {
                if (online && target.online && target.peer === this) {
                    target.received.add(text)
                    target.receive(text)
                } else onFailure()
            }
        }
        override fun stop() {
            online = false
            accepted = false
            main.post { change(LinkState()) }
        }
    }

    private inner class Rider : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
        val radio = Radio()
        private val keys = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val vm = ViewModelProvider(this, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                TripViewModel(RuntimeEnvironment.getApplication(), { state, bytes, _ ->
                    radio.change = state
                    radio.receive = bytes
                    radio
                }, { keys }) as T
        })[TripViewModel::class.java]
        init { owners.add(this) }
    }

    @After fun dispose() {
        owners.forEach { it.viewModelStore.clear() }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun await(label: String, check: () -> Boolean) {
        val loop = shadowOf(Looper.getMainLooper())
        repeat(1200) {
            loop.idleFor(15, TimeUnit.MILLISECONDS)
            if (check()) return
            Thread.sleep(5)
        }
        fail("Timed out waiting for " + label)
    }

    private fun pair(a: Rider, b: Rider) {
        a.radio.peer = b.radio
        b.radio.peer = a.radio
        a.vm.start(true)
        b.vm.start(false)
        await("discovery") { a.vm.state.phase == Phase.HOSTING && b.vm.state.peers.isNotEmpty() }
        b.vm.connect(b.vm.state.peers.single().id)
        await("pairing digits") { listOf(a,b).all { it.vm.state.phase == Phase.VERIFYING } }
        assertEquals(a.vm.state.code, b.vm.state.code)
        a.vm.confirm(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(a.vm.online || b.vm.online)
        b.vm.confirm(true)
    }

    private fun queueOffline(a: Rider, b: Rider): ChatMessage {
        // Drop B's first hello. Its proof can reach A before its hello.
        b.radio.holdHello = true
        pair(a, b)
        await("both authenticated") { a.vm.online && b.vm.online }
        assertTrue(a.radio.received.first().startsWith("WL2|P|"))
        assertNotNull(b.radio.lateHello)
        assertEquals("A", a.vm.me)
        assertEquals("B", b.vm.me)
        assertFalse(a.vm.practicing || b.vm.practicing)
        val late = requireNotNull(b.radio.lateHello)
        b.radio.send(late) { fail("Late hello failed") }
        await("late hello") { a.radio.received.contains(late) }
        a.vm.stopRadio()
        b.vm.stopRadio()
        await("radio stop") { listOf(a,b).all { it.vm.state.phase == Phase.IDLE && !it.vm.online } }
        var saved = false
        a.vm.send("Meet at Gate 2") { saved = true }
        await("offline queue") { saved && !a.vm.saving && a.vm.pendingCount == 1 }
        assertTrue(b.vm.messages.isEmpty())
        assertTrue(a.radio.sent.all { it.startsWith("WL2|") })
        return a.vm.messages.single()
    }

    @Test fun sameRidersReconnectAndDrainTheQueueOnce() {
        val a = Rider()
        val b = Rider()
        val outgoing = queueOffline(a,b)
        val room = a.vm.roomKey
        pair(a,b)
        await("receipt") { a.vm.online && b.vm.online && a.vm.pendingCount == 0 }
        assertEquals(room, a.vm.roomKey)
        assertEquals(listOf(outgoing.copy(confirmed = true)), a.vm.messages)
        assertEquals(listOf(outgoing), b.vm.messages)
        shadowOf(Looper.getMainLooper()).idleFor(23, TimeUnit.SECONDS)
        assertEquals(1, b.radio.received.count { !it.startsWith("WL2|") })
        assertEquals(1, b.vm.messages.size)
    }

    @Test fun differentDeviceWithSameRoleCannotReceiveTheOldQueue() {
        val a = Rider()
        val original = Rider()
        val pending = queueOffline(a, original)
        val originalRoom = a.vm.roomKey
        val replacement = Rider()
        pair(a, replacement)
        await("identity mismatch") { a.vm.state.phase == Phase.IDLE && a.vm.error != null }
        assertTrue(a.vm.error.orEmpty().contains("different phone"))
        assertFalse(a.vm.online)
        assertEquals(originalRoom, a.vm.roomKey)
        assertEquals(listOf(pending), a.vm.messages)
        assertEquals(1, a.vm.pendingCount)
        assertTrue(replacement.vm.messages.isEmpty())
        assertTrue(replacement.radio.received.all { it.startsWith("WL2|") })
        assertTrue(a.radio.sent.all { it.startsWith("WL2|") })
    }
}
