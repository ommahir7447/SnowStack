package org.snowstack.winterlink

import java.util.Collections
import java.util.UUID
import org.json.JSONException
import org.json.JSONObject

data class ChatMessage(
    val id: String,
    val author: String,
    val text: String,
    val createdAtMs: Long,
    val confirmed: Boolean = false
)

/** One timeline. A confirmed message has a receipt from the other rider. */
class MessageLog(val me: String, initial: List<ChatMessage> = emptyList()) {
    // Keep insertion order even if the two phones disagree on the current time.
    private val rows = linkedMapOf<String, ChatMessage>()
    private val pending = mutableMapOf<String, String>()

    init {
        require(me == "A" || me == "B") { "Choose A or B" }
        for (msg in initial) {
            msg.validateForStorage()
            rows[msg.id] = rows[msg.id]?.mergeReceipt(msg) ?: msg
        }
        for (msg in rows.values) {
            if (msg.author == me && !msg.confirmed) pending[msg.id] = msg.encode()
        }
    }

    val messages: List<ChatMessage>
        @Synchronized get() = Collections.unmodifiableList(ArrayList(rows.values))

    @Synchronized
    fun compose(text: String): String {
        validateText(text)
        val msg = ChatMessage(UUID.randomUUID().toString(), me, text, System.currentTimeMillis())
        val wire = msg.encode()
        rows[msg.id] = msg
        pending[msg.id] = wire
        return wire
    }

    /** Resend exactly the original bytes after UTF-8 encoding, including ID and timestamp. */
    @Synchronized
    fun retry(id: String): String =
        requireNotNull(pending[id]) { "Only pending outgoing messages can be retried" }

    /** Return an ACK to transmit, or null for an ACK. No ACK ever produces another ACK. */
    @Synchronized
    fun receive(wire: String): String? {
        val obj = decode(wire)
        if (obj.has("ack")) {
            require(obj.length() == 1) { "Unexpected ACK fields" }
            val id = obj.readId("ack")
            val own = rows[id]
            if (own != null && own.author == me && pending.remove(id) != null) {
                rows[id] = own.copy(confirmed = true)
            }
            return null
        }

        val version = obj.opt("v")
        require(obj.length() == 6 && (version == 1 || version == 1L) && obj.opt("tripId") == TRIP) {
            "Unexpected message fields, version or trip"
        }
        val id = obj.readId("id")
        val author = if (me == "A") "B" else "A"
        require(obj.opt("author") == author) { "Unexpected sender" }
        val text = requireNotNull(obj.opt("text") as? String) { "Missing message text" }
        validateText(text)
        val time = obj.opt("createdAtMs")
        require(time is Long || time is Int) { "Expected an integer timestamp" }
        val ms = (time as Number).toLong()
        require(ms in 1L..8640000000000000L) { "Invalid timestamp" }
        val incoming = ChatMessage(id, author, text, ms)
        rows[id] = rows[id]?.mergeReceipt(incoming) ?: incoming
        // An identical retry may mean the first ACK was lost.
        return JSONObject().put("ack", id).toString()
    }
}

private const val TRIP = "snow-01"
private val uuidV4 = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")

// A retry regenerates the same six fields. Confirmation belongs to local storage only.
private fun ChatMessage.encode(): String = JSONObject()
    .put("v", 1).put("tripId", TRIP).put("id", id)
    .put("author", author).put("text", text).put("createdAtMs", createdAtMs)
    .toString()

internal fun ChatMessage.validateForStorage() {
    require(uuidV4.matches(id)) { "Expected a lowercase UUID v4" }
    require(author == "A" || author == "B") { "Unexpected sender" }
    require(createdAtMs in 1L..8640000000000000L) { "Invalid timestamp" }
    validateText(text)
}

/** Identity, content and timestamp are immutable. Delivery can only advance. */
internal fun ChatMessage.mergeReceipt(other: ChatMessage): ChatMessage {
    require(this == other.copy(confirmed = confirmed)) { "Conflicting message ID" }
    return if (other.confirmed) other else this
}

private fun JSONObject.readId(key: String): String {
    val id = requireNotNull(opt(key) as? String) { "Missing ID" }
    require(uuidV4.matches(id)) { "Expected a lowercase UUID v4" }
    return id
}

private fun validateText(text: String) {
    require(text.length in 1..240 && text.any { !it.isWhitespace() && it != '\uFEFF' }) {
        "Enter a message of 1 to 240 characters"
    }
    require(text.none { it.isISOControl() }) { "Control characters are not allowed" }
    require(text.indices.all { i ->
        when {
            text[i].isHighSurrogate() -> text.getOrNull(i + 1)?.isLowSurrogate() == true
            text[i].isLowSurrogate() -> text.getOrNull(i - 1)?.isHighSurrogate() == true
            else -> true
        }
    }) { "Invalid UTF-16" }
}

// Android's JSONObject also accepts unquoted names, trailing garbage and repeated keys.
// Limit the wire grammar to one or six flat fields, then let JSONObject decode escapes.
private const val space = """[ \t\r\n]*"""
private const val quoted = """"(?:[^"\\\x00-\x1f]++|\\(?:["\\/bfnrt]|u[0-9a-fA-F]{4}))*+""""
private const val field = """$space$quoted$space:$space(?:$quoted|0|[1-9][0-9]*)$space"""
private val frame = Regex("""$space\{$field((?:,$field){5})?\}$space""")

private fun decode(wire: String): JSONObject {
    require(wire.length in 1..4096) { "Invalid frame size" }
    val match = requireNotNull(frame.matchEntire(wire)) { "Malformed frame" }
    val obj = try {
        JSONObject(wire)
    } catch (e: JSONException) {
        throw IllegalArgumentException("Invalid JSON", e)
    }
    val count = if (match.groups[1] == null) 1 else 6
    require(obj.length() == count) { "Repeated field" }
    return obj
}
