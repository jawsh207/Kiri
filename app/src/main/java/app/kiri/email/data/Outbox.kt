package app.kiri.email.data

import app.kiri.email.mail.MailErrorKind
import java.util.UUID

/** What the Outbox holds now. A message is waiting unless it is being sent or has [failed]. */
data class OutboxStatus(
    val ids: List<String> = emptyList(),
    val sending: Set<String> = emptySet(),
    val failed: Map<String, MailErrorKind> = emptyMap(),
) {
    val waiting: Int get() = ids.count { it !in failed && it !in sending }

    /** True while a message is waiting or on its way, so the background job is still needed. */
    val unfinished: Boolean get() = ids.any { it !in failed }
}

/** How one pass over the Outbox went. [failed] is the last refusal that needs the user. */
data class OutboxResult(val sent: Int, val failed: MailErrorKind?, val waiting: Boolean)

/** The plain rules of the Outbox, kept apart from the phone and the network so they can be tested. */
object OutboxRules {
    /** How long a server may keep saying "try later" before Kiri asks the user. */
    const val MAX_BUSY_MS = 2L * 24 * 60 * 60 * 1000

    /**
     * True when a message should stay in the queue after [kind]. Being offline can last any time,
     * so it never fails a message. When the server took the whole message but its answer was lost,
     * trying again could deliver it twice, so that is up to the user. Anything else would only fail again until the user acts.
     */
    fun keepsWaiting(kind: MailErrorKind, queuedAt: Long, now: Long): Boolean = when (kind) {
        MailErrorKind.Network -> true
        MailErrorKind.TryLater -> now - queuedAt < MAX_BUSY_MS
        else -> false
    }

    /**
     * The random part of the Message-ID. It is the same for every try of one queued message, so a
     * mail server can spot a repeat when the connection dropped before its answer arrived. A
     * message that was edited and queued again has a new [queuedAt], and so a new ID.
     */
    fun messageToken(id: String, queuedAt: Long): String =
        UUID.nameUUIDFromBytes("$id|$queuedAt".toByteArray(Charsets.UTF_8)).toString()

    /** One line per failed message, for the small key/value table. */
    fun encodeFailures(failed: Map<String, MailErrorKind>): String =
        failed.entries.joinToString("\n") { "${it.key}|${it.value.name}" }

    /** Reads [encodeFailures] back. Lines that cannot be read are left out. */
    fun decodeFailures(text: String): Map<String, MailErrorKind> =
        text.split('\n').mapNotNull { line ->
            val id = line.substringBefore('|')
            val kind = MailErrorKind.entries.firstOrNull { it.name == line.substringAfter('|', "") }
            if (id.isEmpty() || kind == null) null else id to kind
        }.toMap()
}

/**
 * When Kiri next tries to upload a draft by itself after that failed. [dateMillis] is the version that was
 * tried: a newer one starts again. [refused] means that the server had it and did not take it.
 */
data class DraftWait(val dateMillis: Long, val tries: Int, val until: Long, val refused: Boolean)

/** The plain rules for uploading drafts again. Without them, each sync would send a big one once more. */
object DraftRules {
    private const val FIRST_WAIT_MS = 15L * 60 * 1000
    private const val MAX_WAIT_MS = 4L * 60 * 60 * 1000
    private const val REFUSED_WAIT_MS = 24L * 60 * 60 * 1000

    /** The next wait after a failed upload, or null when the draft is small and trying again costs nothing. */
    fun after(before: DraftWait?, dateMillis: Long, refused: Boolean, hasFiles: Boolean, now: Long): DraftWait? {
        if (!refused && !hasFiles) return null
        val tries = (before?.takeIf { it.dateMillis == dateMillis }?.tries ?: 0) + 1
        val wait = if (refused) REFUSED_WAIT_MS else (FIRST_WAIT_MS shl (tries - 1).coerceAtMost(8)).coerceAtMost(MAX_WAIT_MS)
        return DraftWait(dateMillis, tries, now + wait, refused)
    }

    /** True when the version of [dateMillis] still has to wait. A clock that was set back does not hold it up. */
    fun mustWait(wait: DraftWait?, dateMillis: Long, now: Long): Boolean =
        wait != null && wait.dateMillis == dateMillis && now < wait.until && wait.until - now <= REFUSED_WAIT_MS

    fun encode(waits: Map<String, DraftWait>): String =
        waits.entries.joinToString("\n") { (id, wait) -> "$id|${wait.dateMillis}|${wait.tries}|${wait.until}|${wait.refused}" }

    fun decode(text: String): Map<String, DraftWait> = text.split('\n').mapNotNull { line ->
        val parts = line.split('|')
        if (parts.size != 5) return@mapNotNull null
        val date = parts[1].toLongOrNull() ?: return@mapNotNull null
        val tries = parts[2].toIntOrNull() ?: return@mapNotNull null
        val until = parts[3].toLongOrNull() ?: return@mapNotNull null
        parts[0] to DraftWait(date, tries, until, parts[4] == "true")
    }.toMap()
}

/**
 * Which messages of a folder could not be loaded ahead. [doubtful] ones were asked for when the connection
 * broke, and [left] ones are not asked for again until the user opens them.
 */
data class LoadNotes(val doubtful: Set<Long> = emptySet(), val left: Set<Long> = emptySet()) {
    /** Splits [uids] into groups for one command each. A doubtful one goes alone, after the others. */
    fun groups(uids: List<Long>, size: Int): List<List<Long>> =
        uids.filter { it !in doubtful }.chunked(size) + uids.filter { it in doubtful }.map { listOf(it) }

    /** The connection broke while [group] was loaded. */
    fun broke(group: List<Long>): LoadNotes =
        if (group.size == 1) copy(doubtful = doubtful - group.toSet(), left = left + group) else copy(doubtful = doubtful + group)

    /** The server answered for [group]. What is not in [got] it cannot give. */
    fun loaded(group: List<Long>, got: Set<Long>): LoadNotes = copy(doubtful = doubtful - group.toSet(), left = left + (group - got))

    companion object {
        private const val MAX_NOTES = 300

        fun encode(notes: LoadNotes): String = listOf(notes.doubtful, notes.left).joinToString("|") { set -> set.sorted().takeLast(MAX_NOTES).joinToString(",") }

        fun decode(text: String): LoadNotes {
            val parts = text.split('|').map { part -> part.split(',').mapNotNull { it.toLongOrNull() }.toSet() }
            return LoadNotes(parts.getOrElse(0) { emptySet() }, parts.getOrElse(1) { emptySet() })
        }
    }
}
