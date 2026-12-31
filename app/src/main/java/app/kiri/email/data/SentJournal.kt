package app.kiri.email.data

import android.content.Context

/**
 * A message that the mail server accepted, but whose draft is not yet moved to Sent.
 * [messageToken] is the random part of its Message-ID, without the mail domain.
 */
data class SentRecord(val accountId: String, val draftId: String, val messageToken: String, val dateMillis: Long)

/**
 * Remembers accepted messages until the database has caught up. App lock can close the database
 * while a message is on its way, and Android can stop the app; without this note the draft would
 * stay and look unsent. It lives outside the encrypted database because it must be writable while
 * Kiri is locked, so it holds only random ids and a time, never an address or any mail text.
 */
interface SentJournal {
    fun add(record: SentRecord)
    fun entries(accountId: String): List<SentRecord>
    fun remove(record: SentRecord)

    /**
     * Notes that the server is about to have the whole message. When Kiri is stopped before the answer,
     * this is what tells that the message may have arrived.
     */
    fun addUnanswered(record: SentRecord)
    fun unanswered(accountId: String): List<SentRecord>
    fun removeUnanswered(record: SentRecord)
    fun clear(accountId: String)
}

class PrefsSentJournal(context: Context) : SentJournal {
    private val prefs = context.applicationContext.getSharedPreferences("kiri_sent", Context.MODE_PRIVATE)

    override fun add(record: SentRecord) = put(key(record), record)

    override fun entries(accountId: String): List<SentRecord> = read(accountId, "")

    override fun remove(record: SentRecord) = drop(key(record))

    override fun addUnanswered(record: SentRecord) = put(UNANSWERED + key(record), record)

    override fun unanswered(accountId: String): List<SentRecord> = read(accountId, UNANSWERED)

    override fun removeUnanswered(record: SentRecord) = drop(UNANSWERED + key(record))

    @Synchronized
    private fun put(key: String, record: SentRecord) {
        prefs.edit().putString(key, "${record.messageToken}|${record.dateMillis}").commit()
    }

    @Synchronized
    private fun drop(key: String) {
        if (prefs.contains(key)) prefs.edit().remove(key).commit()
    }

    @Synchronized
    private fun read(accountId: String, kind: String): List<SentRecord> = prefs.all.mapNotNull { (key, value) ->
        if (!key.startsWith("$kind$accountId|") || value !is String) return@mapNotNull null
        val date = value.substringAfter('|').toLongOrNull() ?: return@mapNotNull null
        SentRecord(accountId, key.substringAfter('|'), value.substringBefore('|'), date)
    }

    @Synchronized
    override fun clear(accountId: String) {
        val edit = prefs.edit()
        for (key in prefs.all.keys) if (key.removePrefix(UNANSWERED).startsWith("$accountId|")) edit.remove(key)
        edit.commit()
    }

    private fun key(record: SentRecord) = "${record.accountId}|${record.draftId}"

    private companion object {
        /** In front of the key of a message whose answer has not come. No account id starts with it. */
        const val UNANSWERED = "?"
    }
}
