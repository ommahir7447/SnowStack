package org.snowstack.winterlink

import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PracticeTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private class Owner : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }
    private var owner = Owner()
    private fun open(): TripViewModel {
        val model = ViewModelProvider(owner, ViewModelProvider.AndroidViewModelFactory(app))[TripViewModel::class.java]
        model.practice()
        await { model.practicing && !model.loading }
        return model
    }

    @After fun dispose() { owner.viewModelStore.clear() }

    private fun await(ok: () -> Boolean) {
        repeat(1000) {
            shadowOf(Looper.getMainLooper()).idle()
            if (ok()) return
            Thread.sleep(8)
        }
        fail("Timed out waiting for the foreground chat")
    }

    @Test fun pauseRestartReconnectAndReply() {
        var screen = open()
        assertEquals("A", screen.me)
        screen.toggleSignal()
        await { screen.paused }
        var saved = false
        screen.send("Fog delay. Meet at Gate 2.") { saved = true }
        await { saved && !screen.saving }
        assertEquals(1, screen.pendingCount)
        val id = screen.messages.single().id
        screen.swap()
        await { screen.me == "B" }
        assertTrue(screen.messages.isEmpty())
        screen.swap()
        await { screen.me == "A" }
        dispose()
        owner = Owner()
        screen = open()
        assertTrue(screen.paused)
        assertEquals(id,screen.messages.single().id)
        assertFalse(screen.messages.single().confirmed)
        screen.toggleSignal()
        await { screen.pendingCount == 0 }
        assertTrue(screen.messages.single().confirmed)
        screen.swap()
        await { screen.me == "B" }
        assertEquals(id, screen.messages.single().id)
        screen.send("Coming!") {}
        await { !screen.saving && screen.messages.size == 2 }
        screen.swap()
        await { screen.me == "A" }
        assertEquals(listOf("Fog delay. Meet at Gate 2.", "Coming!"), screen.messages.map { it.text })
        assertEquals(Phase.IDLE, screen.state.phase)
        screen.clearLocal()
        await { !screen.loading && !screen.inChat }
        screen = open()
        assertTrue(screen.messages.isEmpty())
        screen.swap()
        await { screen.me == "B" }
        assertTrue(screen.messages.isEmpty())
    }

    @Test fun lostReceiptAfterWriteIsSafeAndPracticeCannotOpenRealOutbox() = runBlocking(Dispatchers.IO) {
        val db = ChatStorage(app)
        try {
            val a = Mailbox.open(db,"practice:A","A")
            val b = Mailbox.open(db,"practice:B","B")
            val real = Mailbox.open(db,"direct:A:other","A")
            real.enqueue("Separate")
            val id = a.enqueue("Retry me").id
            b.receive(a.wire(id)) // Simulate receipt lost before A receives it.
            assertEquals(1,a.pending.size)
            Mailbox.relay(a,b)
            Mailbox.relay(a,b)
            assertEquals(1,db.load("practice:B").size)
            assertEquals(0,a.pending.size)
            try {
                Mailbox.relay(real,b)
                fail("Practice must reject a direct chat")
            } catch (_: IllegalArgumentException) {
                assertEquals(1, real.pending.size)
            }
            assertEquals(1,b.messages.size)
        } finally { db.close() }
    }
}
