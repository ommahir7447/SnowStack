package org.snowstack.winterlink

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageLogTest {
    private val a = MessageLog("A")
    private val b = MessageLog("B")
    private val id = "aa7c1141-2c5c-4900-8b69-c9fc9f6c6829"
    private val sample = """{"v":1,"tripId":"snow-01","id":"$id","author":"A","text":"Gate 2","createdAtMs":1797476400000}"""

    private fun invalid(action: () -> Unit) {
        assertThrows(IllegalArgumentException::class.java) { action() }
    }

    @Test fun wireMatchesTheCloudContractAndRoundTrips() {
        val text = "  Meet / at \"Gate 2\" \\ ચા ☕ 🧣  "
        val wire = a.compose(text)
        val msg = a.messages.single()
        val body = JSONObject(wire)
        assertEquals(6, body.length())
        assertEquals(1, body.getInt("v"))
        assertEquals("snow-01", body.getString("tripId"))
        assertEquals("A", body.getString("author"))
        assertEquals(msg.id, body.getString("id"))
        assertEquals(text, body.getString("text"))
        assertEquals(msg.createdAtMs, body.getLong("createdAtMs"))
        assertTrue(msg.createdAtMs > 0)
        assertFalse(msg.confirmed)
        val ack = requireNotNull(b.receive(wire))
        assertEquals(msg, b.messages.single())
        assertEquals(1, JSONObject(ack).length())
        assertEquals(msg.id, JSONObject(ack).getString("ack"))
        assertNull(a.receive(ack))
        assertEquals(msg.copy(confirmed = true), a.messages.single())
        assertFalse(b.messages.single().confirmed)
        assertNull(b.receive(requireNotNull(a.receive(b.compose("On my way")))))
        assertTrue(b.messages.last().confirmed)
    }

    @Test fun lostAckAndReplayNeverDuplicateARow() {
        val wire = a.compose("Gate 2")
        val id = a.messages.single().id
        val firstAck = requireNotNull(b.receive(wire))
        assertEquals(wire, a.retry(id))
        val repeatedAck = requireNotNull(b.receive(a.retry(id)))
        assertEquals(firstAck, repeatedAck)
        assertEquals(1, b.messages.size)
        assertNull(a.receive(repeatedAck))
        assertNull(a.receive(firstAck))
        invalid { a.retry(id) }
        invalid { b.retry(id) }
        invalid { a.retry("unknown") }
        assertEquals(1, a.messages.size)
    }

    @Test fun unsolicitedAckAndAckForIncomingAreIgnored() {
        val pending = b.compose("Waiting")
        val ownId = b.messages.single().id
        val unsolicited = """{"ack":"$id"}"""
        assertNull(b.receive(unsolicited))
        b.receive(sample)
        assertNull(b.receive(unsolicited))
        assertEquals(pending, b.retry(ownId))
        assertTrue(b.messages.none { it.confirmed })
        assertEquals(2, b.messages.size)
    }

    @Test fun onlyTheMatchingMessageChangesAndOldSnapshotsStayIntact() {
        a.compose("First")
        val second = a.compose("Second")
        val before = a.messages
        a.receive(requireNotNull(b.receive(second)))
        a.compose("Third")
        assertEquals(listOf(false, true, false), a.messages.map { it.confirmed })
        assertEquals(listOf("First", "Second"), before.map { it.text })
        assertTrue(before.none { it.confirmed })
        assertThrows(UnsupportedOperationException::class.java) {
            (before as MutableList<ChatMessage>).clear()
        }
    }

    @Test fun reorderedFieldsAndOlderTimestampsKeepArrivalOrder() {
        val ack = b.receive(sample)
        val reordered = """ { "author":"A", "id":"$id", "v":1, "createdAtMs":1797476400000, "tripId":"snow-01", "text":"Gate\u00202" } """
        assertEquals(ack, b.receive(reordered))
        b.receive(sample.replace(id, "bb7c1141-2c5c-4900-8b69-c9fc9f6c6829").replace("1797476400000", "1"))
        assertEquals(listOf(1797476400000L, 1L), b.messages.map { it.createdAtMs })
    }

    @Test fun rejectConflictsAndSpoofedSenderWithoutMutation() {
        invalid { MessageLog("C") }
        invalid { a.receive(sample) }
        val ack = b.receive(sample)
        val before = b.messages
        invalid { b.receive(sample.replace("Gate 2", "Gate 3")) }
        invalid { b.receive(sample.replace("1797476400000", "2")) }
        invalid { b.receive(sample.replace("\"A\"", "\"C\"")) }
        assertEquals(before, b.messages)
        assertEquals(ack, b.receive(sample))
        val outgoing = b.compose("From B")
        invalid { b.receive(JSONObject(outgoing).put("author", "A").toString()) }
        assertEquals(outgoing, b.retry(b.messages.last().id))
    }

    @Test fun textLimitsApplyInBothDirections() {
        for (bad in listOf("", "  ", "\uFEFF", "x".repeat(241), "a\nb", "\t1", "x\u0000", "x\u007f", "x\u0081", "\uD800")) {
            invalid { a.compose(bad) }
            invalid { b.receive(JSONObject(sample).put("text", bad).toString()) }
        }
        assertTrue(a.messages.isEmpty())
        assertTrue(b.messages.isEmpty())
        val max = "🧣".repeat(120)
        b.receive(a.compose(max))
        assertEquals(max, b.messages.single().text)
    }

    @Test fun rejectBadFieldTypesIdsTimestampsAndTrips() {
        val changes = listOf(
            "v" to 2, "v" to "1", "tripId" to "elsewhere", "author" to 1,
            "text" to true, "text" to JSONObject.NULL, "id" to id.uppercase(),
            "id" to id.replace("-4900", "-3900"), "id" to id.replace("-8b69", "-7b69"),
            "createdAtMs" to "1", "createdAtMs" to 1.5, "createdAtMs" to -1,
            "createdAtMs" to 0, "createdAtMs" to 8640000000000001L, "extra" to true
        )
        for ((key, value) in changes) {
            invalid { b.receive(JSONObject(sample).put(key, value).toString()) }
        }
        invalid { b.receive(JSONObject(sample).apply { remove("text") }.toString()) }
        assertTrue(b.messages.isEmpty())
    }

    @Test fun rejectMalformedFramesAndMixedAcks() {
        for (bad in listOf(
            "", "[]", "{}", "null", "{abc", sample + "x", sample + sample,
            sample.replace("\"text\"", "\"id\""), sample.replace("\"id\"", "id"),
            sample.replace("\"A\"", "'A'"), sample.replace("Gate 2", "raw\nline"),
            sample + " ".repeat(4096), """{"ack":"bad"}""", """{"ack":12}""",
            """{"ack":"$id","id":"$id"}""", JSONObject(sample).put("ack", id).toString()
        )) invalid { b.receive(bad) }
        assertTrue(b.messages.isEmpty())
    }

    @Test fun restartPreservesPendingWireAndSkipsConfirmedOrIncomingRows() {
        val pendingWire = a.compose("Still waiting 🧣")
        val confirmedWire = a.compose("Received")
        a.receive(requireNotNull(b.receive(confirmedWire)))
        a.receive(b.compose("On my way"))
        val (pending, confirmed, incoming) = a.messages
        val reopened = MessageLog("A", a.messages)
        assertEquals(a.messages, reopened.messages)
        assertEquals(pendingWire, reopened.retry(pending.id))
        invalid { reopened.retry(confirmed.id) }
        invalid { reopened.retry(incoming.id) }
        reopened.receive(requireNotNull(b.receive(reopened.retry(pending.id))))
        assertTrue(reopened.messages.first().confirmed)
        invalid { reopened.retry(pending.id) }
    }

    @Test fun restorationCollapsesOnlyIdenticalRowsAndNeverLosesReceipts() {
        val ack = b.receive(sample)
        val row = b.messages.single()
        val delivered = row.copy(confirmed = true)
        val initial = listOf(row, delivered, row)
        val sender = MessageLog("A", initial)
        assertEquals(listOf(delivered), sender.messages)
        invalid { sender.retry(row.id) }
        val receiver = MessageLog("B", initial)
        assertEquals(ack, receiver.receive(sample))
        assertEquals(listOf(delivered), receiver.messages)
        invalid { MessageLog("A", listOf(row, delivered.copy(text = "Changed"))) }
    }

    @Test fun invalidHistoryIsRejectedBeforeAnyRetry() {
        val row = ChatMessage(id, "A", "Here", 7)
        for (bad in listOf(
            row.copy(id = "wrong"), row.copy(author = "C"), row.copy(text = " "),
            row.copy(createdAtMs = 0), row.copy(createdAtMs = 8640000000000001L)
        )) invalid { MessageLog("B", listOf(bad)) }
    }
}
