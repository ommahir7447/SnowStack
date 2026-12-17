package org.snowstack.winterlink

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction

// The room key is local to this device. Never put a peer identifier on the wire.
@Entity(
    tableName = "chat_messages",
    indices = [Index(value = ["roomKey", "id"], unique = true)]
)
internal data class StoredMessage(
    val roomKey: String,
    @Embedded val message: ChatMessage,
    @PrimaryKey(autoGenerate = true) val arrival: Long = 0
)

@Dao
internal abstract class ChatDao {
    @Query("SELECT * FROM chat_messages WHERE roomKey = :room ORDER BY arrival")
    abstract suspend fun load(room: String): List<StoredMessage>

    @Query("SELECT EXISTS(SELECT 1 FROM chat_messages WHERE roomKey = :room)")
    abstract suspend fun hasMessages(room: String): Boolean

    @Query("DELETE FROM chat_messages WHERE roomKey = :room")
    abstract suspend fun clear(room: String)

    @Query("SELECT * FROM chat_messages WHERE roomKey = :room AND id = :id")
    protected abstract suspend fun find(room: String, id: String): StoredMessage?

    @Insert
    protected abstract suspend fun insert(row: StoredMessage)

    @Query("UPDATE chat_messages SET confirmed = 1 WHERE arrival = :arrival")
    protected abstract suspend fun confirm(arrival: Long)

    // A retry must keep the original arrival position and any prior receipt.
    @Transaction
    open suspend fun save(room: String, message: ChatMessage) {
        val previous = find(room, message.id)
        if (previous == null) {
            insert(StoredMessage(room, message))
            return
        }
        val merged = previous.message.mergeReceipt(message)
        if (merged.confirmed && !previous.message.confirmed) confirm(previous.arrival)
    }
}

@Database(entities = [StoredMessage::class], version = 1, exportSchema = false)
internal abstract class ChatDatabase : RoomDatabase() {
    abstract fun messages(): ChatDao
}

/** Device-local Room history. Keep a single instance for the ViewModel's lifetime. */
class ChatStorage(context: Context) {
    private val db = Room.databaseBuilder(
        context.applicationContext, ChatDatabase::class.java, "winterlink.db"
    ).build()
    private val dao = db.messages()

    suspend fun load(room: String): List<ChatMessage> =
        dao.load(room).map { it.message }

    /** Await the transaction before transmitting an ACK. A thrown error means no ACK. */
    suspend fun save(room: String, message: ChatMessage) {
        require(room.isNotBlank()) { "Missing room key" }
        message.validateForStorage()
        dao.save(room, message)
    }

    suspend fun clear(room: String) = dao.clear(room)

    suspend fun hasMessages(room: String): Boolean = dao.hasMessages(room)

    fun close() = db.close()
}
