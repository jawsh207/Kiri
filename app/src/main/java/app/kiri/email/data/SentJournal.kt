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
    fun clear(accountId: String)
}

class PrefsSentJournal(context: Context) : SentJournal {
    private val prefs = context.applicationContext.getSharedPreferences("kiri_sent", Context.MODE_PRIVATE)

    @Synchronized
    override fun add(record: SentRecord) {
        prefs.edit().putString(key(record), "${record.messageToken}|${record.dateMillis}").commit()
    }

    @Synchronized
    override fun entries(accountId: String): List<SentRecord> = prefs.all.mapNotNull { (key, value) ->
        if (!key.startsWith("$accountId|") || value !is String) return@mapNotNull null
        val date = value.substringAfter('|').toLongOrNull() ?: return@mapNotNull null
        SentRecord(accountId, key.substringAfter('|'), value.substringBefore('|'), date)
    }

    @Synchronized
    override fun remove(record: SentRecord) {
        prefs.edit().remove(key(record)).commit()
    }

    @Synchronized
    override fun clear(accountId: String) {
        val edit = prefs.edit()
        for (key in prefs.all.keys) if (key.startsWith("$accountId|")) edit.remove(key)
        edit.commit()
    }

    private fun key(record: SentRecord) = "${record.accountId}|${record.draftId}"
}
