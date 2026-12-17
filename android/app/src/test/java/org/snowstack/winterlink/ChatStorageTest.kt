package org.snowstack.winterlink

import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class ChatStorageTest {
    private lateinit var app: Application
    private lateinit var store: ChatStorage
    private val room = "direct:A:54f69b2e-5623-46b3-8681-6e9edc46e461"
    private val first = ChatMessage("aa7c1141-2c5c-4900-8b69-c9fc9f6c6829", "A", "Gate 2", 90)
    private val second = ChatMessage("bb7c1141-2c5c-4900-8b69-c9fc9f6c6829", "B", "Coming", 10)

    @Before fun open() {
        app = RuntimeEnvironment.getApplication()
        store = ChatStorage(app)
    }

    private fun reopen() {
        store.close()
        store = ChatStorage(app)
    }

    @After fun close() {
        store.close()
    }

    @Test fun reopenKeepsArrivalOrderAndMonotonicReceipts() = runBlocking(Dispatchers.IO) {
        assertFalse(store.hasMessages(room))
        store.save(room, first)
        store.save(room, second)
        store.save(room, first)
        store.save(room, first.copy(confirmed = true))
        store.save(room, first)
        reopen()
        assertTrue(store.hasMessages(room))
        assertEquals(listOf(first.copy(confirmed = true), second), store.load(room))
    }

    @Test fun conflictingReplaysCannotChangeContentOrReceipt() = runBlocking(Dispatchers.IO) {
        store.save(room, first)
        for (bad in listOf(
            first.copy(text = "Different"), first.copy(author = "B"), first.copy(createdAtMs = 5)
        )) {
            try {
                store.save(room, bad.copy(confirmed = true))
                fail("Expected conflicting ID to be rejected")
            } catch (_: IllegalArgumentException) {
                // The transaction must leave the original unconfirmed row untouched.
            }
        }
        reopen()
        assertEquals(listOf(first), store.load(room))
    }

    @Test fun clearOnlyRemovesTheChosenRoom() = runBlocking(Dispatchers.IO) {
        val other = "direct:B:54f69b2e-5623-46b3-8681-6e9edc46e461"
        store.save(room, first)
        store.save(other, first.copy(author = "B"))
        store.save("practice", first.copy(text = "Practice"))
        store.clear(room)
        store.clear(room)
        reopen()
        assertFalse(store.hasMessages(room))
        assertTrue(store.load(room).isEmpty())
        assertEquals(listOf(first.copy(author = "B")), store.load(other))
        assertEquals(listOf(first.copy(text = "Practice")), store.load("practice"))
    }

    @Test fun lostReceiptCanBeRecoveredAfterBothPhonesRestart() = runBlocking(Dispatchers.IO) {
        // Model the two separate device databases as separate room keys.
        val receiverRoom = "direct:B:02f0643a-f573-4b69-b6b2-6dbb1b36f115"
        val a = MessageLog("A")
        val b = MessageLog("B")
        val original = a.compose("Waiting at the tea stall ☕")
        store.save(room, a.messages.single())
        val lost = requireNotNull(b.receive(original))
        store.save(receiverRoom, b.messages.single())
        reopen()
        val sender = MessageLog("A", store.load(room))
        val receiver = MessageLog("B", store.load(receiverRoom))
        val wire = sender.retry(sender.messages.single().id)
        assertEquals(original, wire)
        val ack = requireNotNull(receiver.receive(wire))
        store.save(receiverRoom, receiver.messages.single())
        assertEquals(lost, ack)
        sender.receive(ack)
        store.save(room, sender.messages.single())
        reopen()
        assertTrue(store.load(room).single().confirmed)
        assertEquals(b.messages, store.load(receiverRoom))
    }
}
