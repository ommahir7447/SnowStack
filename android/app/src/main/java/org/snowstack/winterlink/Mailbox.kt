package org.snowstack.winterlink

/**
 * The caller serializes changes. Never publish new state or acknowledge a frame
 * until its Room transaction succeeds. The old log survives a failed write.
 */
class Mailbox private constructor(
    private val db: ChatStorage,
    val room: String,
    val me: String,
    private var log: MessageLog
) {
    val messages get() = log.messages
    val pending get() = messages.filter { it.author == me && !it.confirmed }

    suspend fun enqueue(text: String): ChatMessage {
        val next = MessageLog(me, messages)
        next.compose(text)
        val row = next.messages.last()
        db.save(room, row)
        log = next
        return row
    }

    fun wire(id: String) = log.retry(id)

    suspend fun receive(wire: String): String? {
        val before = messages.associateBy { it.id }
        val next = MessageLog(me, before.values.toList())
        val receipt = next.receive(wire)
        val changed = next.messages.filter { it != before[it.id] }
        check(changed.size <= 1)
        changed.singleOrNull()?.let { db.save(room, it) }
        log = next
        return receipt
    }

    companion object {
        suspend fun open(db: ChatStorage, room: String, me: String) =
            Mailbox(db, room, me, MessageLog(me, db.load(room)))

        /** Simulate bytes crossing between independent local stores. */
        suspend fun relay(source: Mailbox, peer: Mailbox) {
            require(source.room == "practice:" + source.me && peer.room == "practice:" + peer.me)
            require(source.me != peer.me)
            for (row in source.pending) {
                val ack = requireNotNull(peer.receive(source.wire(row.id)))
                source.receive(ack)
            }
        }
    }
}
